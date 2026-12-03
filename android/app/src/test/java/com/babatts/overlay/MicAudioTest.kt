package com.babatts.overlay

import com.babatts.overlay.capture.AudioDuckingMixer
import com.babatts.overlay.capture.FrameDenoiser
import com.babatts.overlay.capture.MicAudioControls
import com.babatts.overlay.capture.MicNoiseMode
import com.babatts.overlay.capture.MicNoiseReducer
import com.babatts.overlay.capture.PcmRingBuffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MicAudioTest {

    @After
    fun reset() {
        MicAudioControls.fallbackGainListener = null
        MicAudioControls.setVolumePercent(MicAudioControls.DEFAULT_VOLUME)
    }

    private fun pcm(vararg samples: Int) = ByteArray(samples.size * 2) { i ->
        val s = samples[i / 2]
        (if (i % 2 == 0) s else s shr 8).toByte()
    }

    private fun sample(b: ByteArray, i: Int) = (b[i * 2 + 1].toInt() shl 8) or (b[i * 2].toInt() and 0xFF)

    @Test
    fun volumeIsClampedAndReachesTheFallbackSource() {
        var heard = -1f
        MicAudioControls.fallbackGainListener = { heard = it }
        MicAudioControls.setVolumePercent(500)
        assertEquals(200, MicAudioControls.volumePercent)
        assertEquals(AudioDuckingMixer.DEFAULT_MIC_GAIN * 2f, heard, 0.001f)
        MicAudioControls.setVolumePercent(0)
        assertEquals(0f, heard, 0f)
    }

    @Test
    fun unknownNoiseModeFallsBackToStandard() {
        assertEquals(MicNoiseMode.STANDARD, MicNoiseMode.fromPref(null))
        assertEquals(MicNoiseMode.STANDARD, MicNoiseMode.fromPref("x"))
        assertEquals(MicNoiseMode.STRONG, MicNoiseMode.fromPref("strong"))
    }

    @Test
    fun reducerDownmixesAndReframesWithoutLosingSamples() {
        var frames = 0
        val reducer = MicNoiseReducer(2, object : FrameDenoiser {
            override fun process(frame: FloatArray) {
                frames++
                for (i in frame.indices) frame[i] *= 2f
            }
            override fun close() = Unit
        }, frameSamples = 4)
        val out = ArrayList<Int>()
        val emit = { b: ByteArray, n: Int -> for (i in 0 until n / 2) out.add(sample(b, i)) }
        // Six stereo frames: one block of 4 comes out now, two wait.
        val first = pcm(100, 300, -100, -300, 10, 10, 0, 0, 5, 5, 6, 6)
        reducer.process(first, first.size, emit)
        assertEquals(1, frames)
        assertEquals(listOf(400, 400, -400, -400, 20, 20, 0, 0), out)
        val second = pcm(7, 7, 30000, 30000)
        reducer.process(second, second.size, emit)
        assertEquals(listOf(10, 10, 12, 12, 14, 14, 32767, 32767), out.drop(8))
    }

    @Test
    fun reducerWritesSilenceForInvalidSamples() {
        val reducer = MicNoiseReducer(1, object : FrameDenoiser {
            override fun process(frame: FloatArray) = frame.fill(Float.NaN)
            override fun close() = Unit
        }, frameSamples = 2)
        var value = 1
        reducer.process(pcm(9, 9), 4) { b, _ -> value = sample(b, 0) }
        assertEquals(0, value)
    }

    @Test
    fun micGainChangesSmoothlyWithinARunningMixer() {
        val mixer = AudioDuckingMixer(channels = 1, micGain = 1f)
        mixer.reset()
        val n = 4_800
        val silence = ByteArray(n * 2)
        val mic = pcm(*IntArray(n) { 1_000 })
        val out = ByteArray(n * 2)
        mixer.mix(silence, silence, mic, n * 2, false, out, micGain = 2f)
        assertTrue(sample(out, 0) < 1_100)
        assertEquals(2_000, sample(out, n - 1))
        assertTrue((1 until n).all { sample(out, it) - sample(out, it - 1) in 0..20 })
        mixer.mix(silence, silence, mic, n * 2, false, out, micGain = 0f)
        assertEquals(0, sample(out, n - 1))
    }

    @Test
    fun levelKeepsTheLoudestBlockUntilRead() {
        MicAudioControls.takeLevel()
        MicAudioControls.reportLevel(0.9f)
        MicAudioControls.reportLevel(0.1f)
        assertEquals(0.9f, MicAudioControls.takeLevel(), 0f)
        assertEquals(0f, MicAudioControls.takeLevel(), 0f)
    }

    @Test
    fun ringWaitsForPrefillAndNeverPlaysPartOfABlock() {
        val ring = PcmRingBuffer(64)
        val out = ByteArray(8) { 1 }
        val data = ByteArray(8) { 7 }
        ring.write(data, 0, 8)
        assertEquals(0, ring.readPrefilled(out, 8, 16))
        assertTrue(out.all { it.toInt() == 0 })
        ring.write(data, 0, 8)
        assertEquals(8, ring.readPrefilled(out, 8, 16))
        assertEquals(8, ring.readPrefilled(out, 8, 16))
        ring.write(data, 0, 4)
        assertEquals(0, ring.readPrefilled(out, 8, 16))
        ring.write(data, 0, 8)
        assertEquals(0, ring.readPrefilled(out, 8, 16))
        ring.write(data, 0, 4)
        assertEquals(8, ring.readPrefilled(out, 8, 16))
        assertTrue(out.all { it.toInt() == 7 })
    }

    @Test
    fun loudMicIsLimitedInsteadOfHardClipped() {
        val mixer = AudioDuckingMixer(channels = 1, micGain = 4f)
        mixer.reset()
        val silence = ByteArray(8)
        val out = ByteArray(8)
        mixer.mix(silence, silence, pcm(5_000, 7_000, 10_000, -10_000), 8, false, out)
        assertEquals(20_000, sample(out, 0))
        assertTrue(sample(out, 1) in 25_000..28_000)
        assertTrue(sample(out, 2) in 30_000..32_767)
        assertEquals(-sample(out, 2), sample(out, 3))
        assertTrue(mixer.lastMicPeak > 0.9f)
    }
}
