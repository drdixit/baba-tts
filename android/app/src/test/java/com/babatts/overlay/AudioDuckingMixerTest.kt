package com.babatts.overlay

import com.babatts.overlay.capture.AudioDuckingMixer
import com.babatts.overlay.capture.PcmRingBuffer
import com.babatts.overlay.capture.TtsSpeakingState
import com.babatts.overlay.capture.TtsStreamAudioBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDuckingMixerTest {

    private fun encodeStereoSamples(frames: Int, leftSample: Short, rightSample: Short): ByteArray {
        val out = ByteArray(frames * 4)
        for (f in 0 until frames) {
            val base = f * 4
            out[base] = (leftSample.toInt() and 0xFF).toByte()
            out[base + 1] = ((leftSample.toInt() ushr 8) and 0xFF).toByte()
            out[base + 2] = (rightSample.toInt() and 0xFF).toByte()
            out[base + 3] = ((rightSample.toInt() ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun decodeSample(buf: ByteArray, sampleIndex: Int): Short {
        val off = sampleIndex * 2
        val lo = buf[off].toInt() and 0xFF
        val hi = buf[off + 1].toInt()
        return ((hi shl 8) or lo).toShort()
    }

    @Test
    fun noDuckingPreservesGameAndAddsTtsAndScaledMicWithClippingProtection() {
        val mixer = AudioDuckingMixer(sampleRate = 48_000, channels = 2, micGain = 2.0f)
        val frames = 4
        val game = encodeStereoSamples(frames, 10_000, -10_000)
        val tts = encodeStereoSamples(frames, 5_000, -5_000)
        val mic = encodeStereoSamples(frames, 3_000, 20_000)
        val out = ByteArray(frames * 4)

        val written = mixer.mix(game, tts, mic, game.size, isTtsSpeaking = false, out = out)
        assertEquals(game.size, written)
        assertEquals(1.0f, mixer.currentGain, 0.0001f)

        // Left: 10000*1 + 5000 + 3000*2 = 21000
        assertEquals(21_000, decodeSample(out, 0).toInt())
        // Right: -10000*1 - 5000 + 20000*2 = 25000
        assertEquals(25_000, decodeSample(out, 1).toInt())

        // Clipping saturation test: 20000 + 20000 + 10000*2 = 60000 -> clamped to 32767
        val loudGame = encodeStereoSamples(1, 20_000, -25_000)
        val loudTts = encodeStereoSamples(1, 20_000, -20_000)
        val loudOut = ByteArray(4)
        mixer.mix(loudGame, loudTts, null, 4, isTtsSpeaking = false, out = loudOut)
        assertEquals(Short.MAX_VALUE, decodeSample(loudOut, 0))
        assertEquals(Short.MIN_VALUE, decodeSample(loudOut, 1))
    }

    @Test
    fun attackAndReleaseSmoothlyRampOverNominalWindowsAndPreserveStereoBalance() {
        val sampleRate = 48_000
        val mixer = AudioDuckingMixer(
            sampleRate = sampleRate,
            channels = 2,
            duckedGain = 0.3f,
            fullGain = 1.0f,
            attackMs = 80f,
            releaseMs = 400f
        )

        // 80 ms at 48 kHz = 3840 stereo frames -> process in 20 ms (960 frame) chunks
        val chunkFrames = 960
        val chunkBytes = chunkFrames * 4
        val game = encodeStereoSamples(chunkFrames, 10_000, 10_000)
        val silence = ByteArray(chunkBytes)
        val out = ByteArray(chunkBytes)

        var prevGain = mixer.currentGain
        repeat(4) { // 4 * 20 ms = 80 ms attack
            mixer.mix(game, silence, null, chunkBytes, isTtsSpeaking = true, out = out)
            assertTrue(mixer.currentGain < prevGain)
            // Every stereo frame must apply identical gain to L and R
            for (f in 0 until chunkFrames) {
                assertEquals(decodeSample(out, f * 2), decodeSample(out, f * 2 + 1))
            }
            prevGain = mixer.currentGain
        }
        // Within ~5% of target 0.3f after 80 ms
        assertEquals(0.3f, mixer.currentGain, 0.05f)
        // Mixed output is ~3000-3400 instead of 10000
        val endSample = decodeSample(out, (chunkFrames - 1) * 2).toInt()
        assertTrue(endSample in 2900..3500)

        // Now release over 400 ms (20 * 20 ms chunks)
        prevGain = mixer.currentGain
        repeat(20) {
            mixer.mix(game, silence, null, chunkBytes, isTtsSpeaking = false, out = out)
            assertTrue(mixer.currentGain > prevGain)
            prevGain = mixer.currentGain
        }
        assertEquals(1.0f, mixer.currentGain, 0.05f)
    }

    @Test
    fun pcmRingBufferHandlesWriteReadZeroPadAndOverrun() {
        val ring = PcmRingBuffer(capacityBytes = 8)
        ring.write(byteArrayOf(1, 2, 3, 4), 0, 4)

        val dst = ByteArray(6)
        val read = ring.readOrZeroPad(dst, 6)
        assertEquals(4, read)
        assertEquals(listOf<Byte>(1, 2, 3, 4, 0, 0), dst.toList())

        // Overwrite capacity (write 6 then 5 -> oldest bytes dropped, keeps last 8)
        ring.write(byteArrayOf(10, 11, 12, 13, 14, 15), 0, 6)
        ring.write(byteArrayOf(16, 17, 18, 19, 20), 0, 5)
        val dstFull = ByteArray(8)
        assertEquals(8, ring.readOrZeroPad(dstFull, 8))
        assertEquals(listOf<Byte>(13, 14, 15, 16, 17, 18, 19, 20), dstFull.toList())
    }

    @Test
    fun ttsSpeakingStateTogglesCleanly() {
        TtsSpeakingState.setSpeaking(false)
        assertFalse(TtsSpeakingState.isSpeaking())
        TtsSpeakingState.setSpeaking(true)
        assertTrue(TtsSpeakingState.isSpeaking())
        TtsSpeakingState.setSpeaking(false)
        assertFalse(TtsSpeakingState.isSpeaking())
    }

    @Test
    fun ttsGainSmoothlyScalesTtsWithoutAffectingGameOrMic() {
        val sampleRate = 48_000
        val mixer = AudioDuckingMixer(sampleRate = sampleRate, channels = 2, micGain = 1.0f)
        mixer.reset(initialGain = 1.0f, initialTtsGain = 0.0f)

        val chunkFrames = 960 // 20 ms
        val chunkBytes = chunkFrames * 4
        val game = encodeStereoSamples(chunkFrames, 2_000, 2_000)
        val tts = encodeStereoSamples(chunkFrames, 10_000, 10_000)
        val mic = encodeStereoSamples(chunkFrames, 1_000, 1_000)
        val out = ByteArray(chunkBytes)

        // With ttsGain = 0f, TTS is completely muted; game + mic = 3000
        mixer.mix(game, tts, mic, chunkBytes, isTtsSpeaking = false, out = out, ttsGain = 0.0f)
        assertEquals(3_000, decodeSample(out, 0).toInt())

        // Ramp ttsGain to 0.25f over 40 ms (2 chunks) -> game + mic (3000) + 10000*0.25 (2500) = ~5500
        repeat(3) {
            mixer.mix(game, tts, mic, chunkBytes, isTtsSpeaking = false, out = out, ttsGain = 0.25f)
        }
        assertEquals(0.25f, mixer.currentTtsGain, 0.02f)
        val endSample = decodeSample(out, (chunkFrames - 1) * 2).toInt()
        assertTrue("Expected ~5500, got $endSample", endSample in 5_300..5_700)
    }

    @Test
    fun ttsStreamAudioBusIsolatesGenerationsAndConsumers() {
        val consumerA = Any()
        val consumerB = Any()
        try {
            TtsStreamAudioBus.unregisterConsumer(consumerA)
            TtsStreamAudioBus.unregisterConsumer(consumerB)

            // No consumer -> writes are ignored
            assertFalse(TtsStreamAudioBus.hasActiveConsumer())
            TtsStreamAudioBus.beginUtterance(1L)
            assertFalse(TtsStreamAudioBus.isDirectUtteranceActive())
            assertFalse(TtsStreamAudioBus.writePcm(1L, byteArrayOf(1, 2, 3, 4), 0, 4))

            // Register consumerA and write generation 2
            TtsStreamAudioBus.registerConsumer(consumerA)
            assertTrue(TtsStreamAudioBus.hasActiveConsumer())
            assertFalse(TtsStreamAudioBus.isDirectUtteranceActive())

            TtsStreamAudioBus.beginUtterance(2L)
            assertTrue(TtsStreamAudioBus.isDirectUtteranceActive())
            assertFalse(TtsStreamAudioBus.writePcm(1L, byteArrayOf(9, 9, 9, 9), 0, 4))
            assertTrue(TtsStreamAudioBus.writePcm(2L, byteArrayOf(10, 20, 30, 40), 0, 4))
            assertTrue(TtsStreamAudioBus.hasBufferedAudio())

            val out = ByteArray(4)
            assertEquals(4, TtsStreamAudioBus.readPcm(out, 4))
            assertEquals(listOf<Byte>(10, 20, 30, 40), out.toList())
            assertFalse(TtsStreamAudioBus.hasBufferedAudio())

            // Unregistering with wrong token leaves consumerA intact
            TtsStreamAudioBus.unregisterConsumer(consumerB)
            assertTrue(TtsStreamAudioBus.hasActiveConsumer())

            // Clear flushes buffered audio and invalidates generation against late writes
            assertTrue(TtsStreamAudioBus.writePcm(2L, byteArrayOf(1, 2, 3, 4), 0, 4))
            TtsStreamAudioBus.clear()
            assertFalse(TtsStreamAudioBus.hasBufferedAudio())
            assertFalse(TtsStreamAudioBus.isDirectUtteranceActive())
            assertFalse(TtsStreamAudioBus.writePcm(2L, byteArrayOf(5, 6, 7, 8), 0, 4))

            // Volume percent clamps and applies quadratic curve
            TtsStreamAudioBus.setStreamVolumePercent(0)
            assertEquals(0, TtsStreamAudioBus.streamVolumePercent)
            assertEquals(0.0f, TtsStreamAudioBus.streamTtsGain, 0.0001f)
            TtsStreamAudioBus.setStreamVolumePercent(50)
            assertEquals(50, TtsStreamAudioBus.streamVolumePercent)
            assertEquals(0.25f, TtsStreamAudioBus.streamTtsGain, 0.0001f)
            TtsStreamAudioBus.setStreamVolumePercent(150)
            assertEquals(100, TtsStreamAudioBus.streamVolumePercent)
            assertEquals(1.0f, TtsStreamAudioBus.streamTtsGain, 0.0001f)
        } finally {
            TtsStreamAudioBus.unregisterConsumer(consumerA)
            TtsStreamAudioBus.setStreamVolumePercent(100)
        }
    }
}
