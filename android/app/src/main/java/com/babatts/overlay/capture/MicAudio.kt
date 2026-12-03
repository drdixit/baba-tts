package com.babatts.overlay.capture

import kotlin.math.roundToInt

enum class MicNoiseMode(val prefValue: String) {
    OFF("off"),
    /** The phone's own noise suppression. */
    STANDARD("standard"),
    /** RNNoise. */
    STRONG("strong");

    companion object {
        val DEFAULT = STANDARD
        fun fromPref(value: String?): MicNoiseMode = entries.firstOrNull { it.prefValue == value } ?: DEFAULT
    }
}

/**
 * Microphone settings shared by the screen and the running capture. The audio threads read them
 * for every block, so a change is heard at once without restarting anything.
 */
object MicAudioControls {
    const val DEFAULT_VOLUME = 100
    const val MAX_VOLUME = 200

    @Volatile
    var volumePercent: Int = DEFAULT_VOLUME
        private set

    /** 100% is the level the app has always used. */
    val gain: Float
        get() = AudioDuckingMixer.DEFAULT_MIC_GAIN * volumePercent / 100f

    @Volatile
    var noiseMode: MicNoiseMode = MicNoiseMode.DEFAULT

    private var peakLevel = 0f

    /** Called for every mixed block with the mic's peak after volume and noise removal; 1 is the limit. */
    @Synchronized
    fun reportLevel(peak: Float) {
        if (peak > peakLevel) peakLevel = peak
    }

    /** The highest level since the last call; 0 while the mic isn't used. */
    @Synchronized
    fun takeLevel(): Float = peakLevel.also { peakLevel = 0f }

    /** Set when the running session uses the fallback audio source, which is told about changes. */
    @Volatile
    var fallbackGainListener: ((Float) -> Unit)? = null

    fun setVolumePercent(percent: Int) {
        volumePercent = percent.coerceIn(0, MAX_VOLUME)
        fallbackGainListener?.invoke(gain)
    }
}

/**
 * Feeds 16-bit PCM of any block size through a [FrameDenoiser] in 10 ms mono frames and writes
 * the result back to every channel. Waiting for a full frame adds up to 10 ms, and RNNoise
 * itself delays its output by another 10 ms or so.
 */
class MicNoiseReducer(
    private val channels: Int,
    private val denoiser: FrameDenoiser,
    private val frameSamples: Int = RnNoise.FRAME_SAMPLES
) {
    private val frame = FloatArray(frameSamples)
    private var filled = 0
    private val out = ByteArray(frameSamples * channels * 2)

    /** Highest voice likelihood of the frames finished by the last [process] call; null if none. */
    var lastVoice: Float? = null
        private set

    /** Calls [emit] with each finished block of interleaved PCM; the buffer is reused. */
    fun process(pcm: ByteArray, length: Int, emit: (ByteArray, Int) -> Unit) {
        val bytesPerFrame = channels * 2
        var offset = 0
        lastVoice = null
        while (offset + bytesPerFrame <= length) {
            var sum = 0
            for (c in 0 until channels) {
                val i = offset + c * 2
                sum += (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)
            }
            frame[filled++] = sum.toFloat() / channels
            offset += bytesPerFrame
            if (filled == frameSamples) {
                filled = 0
                lastVoice = maxOf(lastVoice ?: 0f, denoiser.process(frame))
                writeFrame()
                emit(out, out.size)
            }
        }
    }

    private fun writeFrame() {
        var o = 0
        for (value in frame) {
            val s = if (value.isNaN()) 0 else value.coerceIn(-32768f, 32767f).roundToInt()
            for (c in 0 until channels) {
                out[o++] = (s and 0xFF).toByte()
                out[o++] = ((s shr 8) and 0xFF).toByte()
            }
        }
    }

    fun close() = denoiser.close()
}

/**
 * Decides from each mic block whether the user is talking, so the game can make room. Loudness is
 * judged against the quietest recent blocks, so a fan or steady music doesn't count as talking.
 */
class MicVoiceDetector {
    private var floorNow = Double.MAX_VALUE
    private var floorBefore = 0.0 // Unknown at first: rather duck too early than miss the first words.
    private var windowMs = 0.0
    private var onsetMs = 0.0

    /** [voice] is RNNoise's likelihood when it runs; otherwise only loudness is used. */
    fun isTalking(rms: Double, blockMs: Double, voice: Float?): Boolean {
        // Digital silence says nothing about the room.
        if (rms >= 1.0) floorNow = minOf(floorNow, rms)
        windowMs += blockMs
        if (windowMs >= FLOOR_WINDOW_MS) {
            floorBefore = if (floorNow == Double.MAX_VALUE) 0.0 else floorNow
            floorNow = Double.MAX_VALUE
            windowMs = 0.0
        }
        val loud = if (voice != null) {
            voice >= VOICE_LIKELY && rms >= MIN_RMS_VOICE
        } else {
            rms >= maxOf(MIN_RMS, (minOf(floorNow, floorBefore) * FLOOR_RATIO).coerceAtMost(MAX_THRESHOLD))
        }
        // A single click or key press is shorter than this.
        onsetMs = if (loud) onsetMs + blockMs else 0.0
        return onsetMs >= ONSET_MS
    }

    companion object {
        /** How long the game stays down after the last talking block, so pauses don't pump. */
        const val HOLD_MS = 600L
        private const val MIN_RMS = 250.0
        private const val MIN_RMS_VOICE = 100.0
        private const val VOICE_LIKELY = 0.6f
        private const val FLOOR_RATIO = 2.8
        /** Normal speech is above this, however long someone talks without a pause. */
        private const val MAX_THRESHOLD = 1_500.0
        // Long enough that the pauses in speech, not the speech, set the floor.
        private const val FLOOR_WINDOW_MS = 4_000.0
        private const val ONSET_MS = 39.0
    }
}
