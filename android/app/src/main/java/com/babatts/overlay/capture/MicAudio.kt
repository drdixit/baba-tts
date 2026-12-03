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

    /** Called for every mixed block with the mic's peak (0..1) after volume and noise removal. */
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

    /** Calls [emit] with each finished block of interleaved PCM; the buffer is reused. */
    fun process(pcm: ByteArray, length: Int, emit: (ByteArray, Int) -> Unit) {
        val bytesPerFrame = channels * 2
        var offset = 0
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
                denoiser.process(frame)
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
