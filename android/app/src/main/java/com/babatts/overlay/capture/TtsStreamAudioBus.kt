package com.babatts.overlay.capture

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide 48 kHz 16-bit stereo PCM audio bus bridging [com.babatts.overlay.tts.BabaSpeechEngine]
 * directly into [DuckingAudioSource] so stream/recording TTS volume is controlled independently of
 * the phone's hardware Media volume.
 */
object TtsStreamAudioBus {

    /** 20 ms at 48 kHz stereo 16-bit PCM = 960 frames * 4 bytes/frame. */
    const val CHUNK_BYTES = 3_840

    /** 1,000 ms buffer absorbs initial AudioTrack MODE_STREAM pre-fill bursts without clipping. */
    const val RING_CAPACITY_BYTES = CHUNK_BYTES * 50

    private val consumerLock = Any()

    @Volatile
    private var activeConsumer: Any? = null

    @Volatile
    var streamVolumePercent: Int = CaptureConfig.DEFAULT_STREAM_TTS_VOLUME
        private set

    @Volatile
    var streamTtsGain: Float = CaptureConfig.streamTtsGainFromPercent(CaptureConfig.DEFAULT_STREAM_TTS_VOLUME)
        private set

    private val activeGeneration = AtomicLong(0L)
    private val utteranceRoutedToBus = AtomicBoolean(false)
    private val ringBuffer = PcmRingBuffer(RING_CAPACITY_BYTES)

    fun setStreamVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        streamVolumePercent = clamped
        streamTtsGain = CaptureConfig.streamTtsGainFromPercent(clamped)
    }

    fun registerConsumer(consumer: Any) {
        synchronized(consumerLock) {
            activeConsumer = consumer
            ringBuffer.clear()
            utteranceRoutedToBus.set(false)
        }
    }

    fun unregisterConsumer(consumer: Any) {
        synchronized(consumerLock) {
            if (activeConsumer === consumer) {
                activeConsumer = null
                ringBuffer.clear()
                utteranceRoutedToBus.set(false)
            }
        }
    }

    fun hasActiveConsumer(): Boolean = activeConsumer != null

    /**
     * True once the current utterance was started on the direct PCM bus while [activeConsumer]
     * is registered, preventing false not-captured warnings for utterances started pre-capture.
     */
    fun isDirectUtteranceActive(): Boolean = hasActiveConsumer() && utteranceRoutedToBus.get()

    fun beginUtterance(generation: Long) {
        synchronized(consumerLock) {
            activeGeneration.set(generation)
            ringBuffer.clear()
            utteranceRoutedToBus.set(activeConsumer != null)
        }
    }

    fun writePcm(generation: Long, src: ByteArray, offset: Int, length: Int): Boolean {
        if (length <= 0) return false
        synchronized(consumerLock) {
            if (activeConsumer == null || !utteranceRoutedToBus.get() || activeGeneration.get() != generation) {
                return false
            }
            ringBuffer.write(src, offset, length)
            return true
        }
    }

    fun readPcm(dst: ByteArray, length: Int): Int {
        return ringBuffer.readOrZeroPad(dst, length)
    }

    fun hasBufferedAudio(): Boolean = ringBuffer.availableBytes() > 0

    fun clear() {
        synchronized(consumerLock) {
            activeGeneration.set(-1L)
            utteranceRoutedToBus.set(false)
            ringBuffer.clear()
        }
    }
}
