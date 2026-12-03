package com.babatts.overlay.capture

import android.util.Log

/** Removes noise from one 10 ms mono frame in place. Not thread-safe. */
interface FrameDenoiser {
    /** Returns how likely the frame holds a voice, 0..1. */
    fun process(frame: FloatArray): Float
    fun close()
}

/** RNNoise (neural noise removal), built from app/src/main/cpp/rnnoise. 48 kHz only. */
class RnNoise private constructor(private var handle: Long) : FrameDenoiser {

    override fun process(frame: FloatArray): Float =
        if (handle != 0L) nativeProcess(handle, frame) else 0f

    override fun close() {
        nativeDestroy(handle)
        handle = 0L
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_SAMPLES = 480

        /** False if the native library can't be loaded on this phone. */
        val isAvailable: Boolean by lazy {
            try {
                System.loadLibrary("babanoise")
                true
            } catch (t: Throwable) {
                Log.w("RnNoise", "Noise removal library unavailable", t)
                false
            }
        }

        fun createOrNull(): FrameDenoiser? =
            if (!isAvailable) null else nativeCreate().takeIf { it != 0L }?.let { RnNoise(it) }

        @JvmStatic
        private external fun nativeCreate(): Long

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeProcess(handle: Long, data: FloatArray): Float
    }
}
