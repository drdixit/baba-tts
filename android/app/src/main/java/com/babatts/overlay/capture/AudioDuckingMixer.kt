package com.babatts.overlay.capture

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Pure 16-bit PCM stereo/mono mixer with smooth exponential attack/release gain ducking.
 * Mixes `out = game * duckGain + tts + mic * micGain`. The mic never passes [MIC_CEILING]; mic and
 * TTS come first, so when the sum would overload, only the game is turned down to fit.
 */
class AudioDuckingMixer(
    val sampleRate: Int = CaptureConfig.AUDIO_SAMPLE_RATE,
    val channels: Int = 2,
    val duckedGain: Float = DEFAULT_DUCKED_GAIN,
    val fullGain: Float = DEFAULT_FULL_GAIN,
    attackMs: Float = DEFAULT_ATTACK_MS,
    releaseMs: Float = DEFAULT_RELEASE_MS,
    val micGain: Float = DEFAULT_MIC_GAIN
) {

    companion object {
        const val DEFAULT_DUCKED_GAIN = 0.3f
        const val DEFAULT_FULL_GAIN = 1.0f
        const val DEFAULT_ATTACK_MS = 80f
        const val DEFAULT_RELEASE_MS = 400f
        const val DEFAULT_TTS_GAIN_RAMP_MS = 20f
        const val DEFAULT_MIC_GAIN = 2.0f

        /** Hard limit for the microphone: -3 dBFS. */
        const val MIC_CEILING = 23_197f
        private const val FULL_SCALE = 32_767f
        private const val LIMITER_RELEASE_MS = 150f

        // 3 time constants reach ~95% of the target gain within the nominal attack/release window.
        private const val SETTLING_TIME_CONSTANTS = 3.0
    }

    // Per-frame exponential smoothing coefficient: alpha = 1 - exp(-1 / (sampleRate * tauSec))
    private val attackCoeff: Float = computeCoeff(sampleRate, attackMs)
    private val releaseCoeff: Float = computeCoeff(sampleRate, releaseMs)
    private val ttsGainCoeff: Float = computeCoeff(sampleRate, DEFAULT_TTS_GAIN_RAMP_MS)

    var currentGain: Float = fullGain
        private set

    var currentTtsGain: Float = 1.0f
        private set

    var currentMicGain: Float = micGain
        private set

    private val limiterRelease = computeCoeff(sampleRate, LIMITER_RELEASE_MS)
    private val micLimiter = PeakLimiter(limiterRelease)
    private val voiceLimiter = PeakLimiter(limiterRelease)
    private val gameLimiter = PeakLimiter(limiterRelease)
    private val micFrame = FloatArray(channels)
    private val voiceFrame = FloatArray(channels)
    private val gameFrame = FloatArray(channels)

    /** Loudest mic sample of the last [mix] call before the limiter; 1 means it reached [MIC_CEILING]. */
    var lastMicPeak: Float = 0f
        private set

    fun reset(
        initialGain: Float = fullGain,
        initialTtsGain: Float = 1.0f,
        initialMicGain: Float = micGain
    ) {
        currentMicGain = initialMicGain.coerceAtLeast(0f)
        lastMicPeak = 0f
        micLimiter.reset()
        voiceLimiter.reset()
        gameLimiter.reset()
        currentGain = initialGain.coerceIn(0f, 1f)
        currentTtsGain = initialTtsGain.coerceIn(0f, 1f)
    }

    /**
     * Mixes [byteCount] bytes of little-endian 16-bit signed PCM from [game], [tts], and optional
     * [mic] into [out], stepping the ducking envelope and [ttsGain] smoothly per audio frame.
     * [duckGame] lowers the game, because TTS speaks or the user talks.
     * Returns the number of bytes written (even-aligned).
     */
    fun mix(
        game: ByteArray,
        tts: ByteArray,
        mic: ByteArray?,
        byteCount: Int,
        duckGame: Boolean,
        out: ByteArray,
        ttsGain: Float = 1.0f,
        micGain: Float = this.micGain
    ): Int {
        val maxAvailable = minOf(byteCount, game.size, tts.size, out.size, mic?.size ?: Int.MAX_VALUE)
        val bytesPerFrame = channels * 2
        val usableBytes = maxAvailable - (maxAvailable % bytesPerFrame)
        if (usableBytes <= 0) return 0

        val targetGain = if (duckGame) duckedGain else fullGain
        val coeff = if (targetGain < currentGain) attackCoeff else releaseCoeff
        val targetTtsGain = ttsGain.coerceIn(0f, 1f)
        val targetMicGain = micGain.coerceAtLeast(0f)
        var micPeak = 0f

        var offset = 0
        while (offset < usableBytes) {
            currentGain += (targetGain - currentGain) * coeff
            currentTtsGain += (targetTtsGain - currentTtsGain) * ttsGainCoeff
            currentMicGain += (targetMicGain - currentMicGain) * ttsGainCoeff

            var micMax = 0f
            for (c in 0 until channels) {
                val i = offset + c * 2
                micFrame[c] = if (mic != null) readPcm16(mic, i) * currentMicGain else 0f
                micMax = maxOf(micMax, abs(micFrame[c]))
            }
            if (micMax > micPeak) micPeak = micMax
            val micLimit = micLimiter.next(micMax, MIC_CEILING)

            // Mic and TTS are never turned down for the game: the game only gets the room they leave.
            var voiceMax = 0f
            for (c in 0 until channels) {
                voiceFrame[c] = micFrame[c] * micLimit + readPcm16(tts, offset + c * 2) * currentTtsGain
                voiceMax = maxOf(voiceMax, abs(voiceFrame[c]))
            }
            val voiceLimit = voiceLimiter.next(voiceMax, FULL_SCALE)

            var gameMax = 0f
            var room = FULL_SCALE
            for (c in 0 until channels) {
                voiceFrame[c] *= voiceLimit
                gameFrame[c] = readPcm16(game, offset + c * 2) * currentGain
                gameMax = maxOf(gameMax, abs(gameFrame[c]))
                room = minOf(room, FULL_SCALE - abs(voiceFrame[c]))
            }
            val gameLimit = gameLimiter.next(gameMax, room)

            for (c in 0 until channels) {
                val mixed = (voiceFrame[c] + gameFrame[c] * gameLimit)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[offset] = (mixed and 0xFF).toByte()
                out[offset + 1] = ((mixed ushr 8) and 0xFF).toByte()
                offset += 2
            }
        }
        lastMicPeak = (micPeak / MIC_CEILING).coerceAtMost(1f)
        return usableBytes
    }

    private fun readPcm16(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun computeCoeff(sampleRateHz: Int, windowMs: Float): Float {
        if (sampleRateHz <= 0 || windowMs <= 0f) return 1f
        val tauSec = (windowMs / 1000.0) / SETTLING_TIME_CONSTANTS
        val coeff = 1.0 - exp(-1.0 / (sampleRateHz * tauSec))
        return coeff.toFloat().coerceIn(0f, 1f)
    }
}

/** Peak limiter: turns down at once, so nothing passes the ceiling, and recovers smoothly. */
internal class PeakLimiter(private val releaseCoeff: Float) {
    private var gain = 1f

    fun reset() {
        gain = 1f
    }

    /** The gain for a frame whose loudest sample is [peak]. */
    fun next(peak: Float, ceiling: Float): Float {
        gain += (1f - gain) * releaseCoeff
        // Rounding can leave the ceiling a hair below zero; silence must never divide by zero.
        val limit = ceiling.coerceAtLeast(0f)
        if (peak * gain > limit) gain = limit / peak
        return gain
    }
}

/**
 * Thread-safe bounded circular byte buffer for aligning secondary [android.media.AudioRecord]
 * streams without stalling the primary mixer thread. Drops oldest bytes if overrun occurs.
 */
internal class PcmRingBuffer(private val capacityBytes: Int) {

    private val buffer = ByteArray(capacityBytes)
    private var readPos = 0
    private var writePos = 0
    private var available = 0
    private var primed = false

    @Synchronized
    fun write(src: ByteArray, offset: Int, length: Int) {
        if (length <= 0 || capacityBytes <= 0) return
        var srcOffset = offset
        var remaining = length
        if (remaining >= capacityBytes) {
            srcOffset += remaining - capacityBytes
            remaining = capacityBytes
            readPos = 0
            writePos = 0
            available = 0
        }
        val overflow = (available + remaining) - capacityBytes
        if (overflow > 0) {
            readPos = (readPos + overflow) % capacityBytes
            available -= overflow
        }

        val firstChunk = minOf(remaining, capacityBytes - writePos)
        System.arraycopy(src, srcOffset, buffer, writePos, firstChunk)
        val secondChunk = remaining - firstChunk
        if (secondChunk > 0) {
            System.arraycopy(src, srcOffset + firstChunk, buffer, 0, secondChunk)
        }
        writePos = (writePos + remaining) % capacityBytes
        available += remaining
    }

    /**
     * Reads up to [length] bytes into [dst], zero-padding any missing tail bytes if fewer than
     * [length] bytes are currently buffered.
     */
    @Synchronized
    fun readOrZeroPad(dst: ByteArray, length: Int): Int {
        val target = minOf(length, dst.size)
        if (target <= 0) return 0
        val toRead = minOf(target, available)
        if (toRead > 0) {
            val firstChunk = minOf(toRead, capacityBytes - readPos)
            System.arraycopy(buffer, readPos, dst, 0, firstChunk)
            val secondChunk = toRead - firstChunk
            if (secondChunk > 0) {
                System.arraycopy(buffer, 0, dst, firstChunk, secondChunk)
            }
            readPos = (readPos + toRead) % capacityBytes
            available -= toRead
        }
        if (toRead < target) {
            dst.fill(0, toRead, target)
        }
        return toRead
    }

    /**
     * Like [readOrZeroPad], but waits for [prefill] bytes before playing, and again after running
     * dry. One late block is then a single short pause instead of a click in every block.
     */
    @Synchronized
    fun readPrefilled(dst: ByteArray, length: Int, prefill: Int): Int {
        if (!primed) primed = available >= maxOf(prefill, length)
        if (primed && available < length) primed = false
        if (primed) return readOrZeroPad(dst, length)
        dst.fill(0, 0, minOf(length, dst.size))
        return 0
    }

    @Synchronized
    fun availableBytes(): Int = available

    @Synchronized
    fun clear() {
        primed = false
        readPos = 0
        writePos = 0
        available = 0
    }
}
