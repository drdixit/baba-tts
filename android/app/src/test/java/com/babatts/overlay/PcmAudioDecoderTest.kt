package com.babatts.overlay

import com.babatts.overlay.tts.PcmAudioDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class PcmAudioDecoderTest {

    private fun writeUint16Le(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeUint32Le(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun encodePcm16(samples: ShortArray): ByteArray {
        val out = ByteArrayOutputStream(samples.size * 2)
        for (s in samples) {
            writeUint16Le(out, s.toInt())
        }
        return out.toByteArray()
    }

    private fun decodeSample(buf: ByteArray, index: Int): Short {
        val off = index * 2
        return (((buf[off + 1].toInt()) shl 8) or (buf[off].toInt() and 0xFF)).toShort()
    }

    private fun buildWav(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        audioFormat: Int = 1,
        pcmData: ByteArray,
        includeJunkAndListChunks: Boolean = false
    ): ByteArray {
        val chunks = ByteArrayOutputStream()
        if (includeJunkAndListChunks) {
            // Odd-sized JUNK chunk (5 bytes -> padded to 6 bytes in RIFF)
            chunks.write("JUNK".toByteArray(Charsets.US_ASCII))
            writeUint32Le(chunks, 5)
            chunks.write(byteArrayOf(1, 2, 3, 4, 5, 0))
        }
        // fmt  chunk with 2 extra cbSize bytes (18 bytes total, common on Android OEM TTS)
        chunks.write("fmt ".toByteArray(Charsets.US_ASCII))
        writeUint32Le(chunks, if (includeJunkAndListChunks) 18 else 16)
        writeUint16Le(chunks, audioFormat)
        writeUint16Le(chunks, channels)
        writeUint32Le(chunks, sampleRate)
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        writeUint32Le(chunks, byteRate)
        writeUint16Le(chunks, channels * (bitsPerSample / 8))
        writeUint16Le(chunks, bitsPerSample)
        if (includeJunkAndListChunks) {
            writeUint16Le(chunks, 0)
            chunks.write("LIST".toByteArray(Charsets.US_ASCII))
            writeUint32Le(chunks, 4)
            chunks.write("INFO".toByteArray(Charsets.US_ASCII))
        }
        chunks.write("data".toByteArray(Charsets.US_ASCII))
        writeUint32Le(chunks, pcmData.size)
        chunks.write(pcmData)

        val chunkBytes = chunks.toByteArray()
        val riff = ByteArrayOutputStream(12 + chunkBytes.size)
        riff.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeUint32Le(riff, 4 + chunkBytes.size)
        riff.write("WAVE".toByteArray(Charsets.US_ASCII))
        riff.write(chunkBytes)
        return riff.toByteArray()
    }

    @Test
    fun parseWavPcmSupportsStandardAndExtraChunkHeaders() {
        val samples = shortArrayOf(1000, -1000, 2500, -2500)
        val pcm = encodePcm16(samples)

        val standardWav = buildWav(16_000, 1, 16, pcmData = pcm, includeJunkAndListChunks = false)
        val parsedStandard = PcmAudioDecoder.parseWavPcm(standardWav)
        assertNotNull(parsedStandard)
        assertEquals(16_000, parsedStandard!!.sampleRate)
        assertEquals(1, parsedStandard.channels)
        assertArrayEquals(pcm, parsedStandard.pcm16Le)

        val oemWav = buildWav(22_050, 1, 16, pcmData = pcm, includeJunkAndListChunks = true)
        val parsedOem = PcmAudioDecoder.parseWavPcm(oemWav)
        assertNotNull(parsedOem)
        assertEquals(22_050, parsedOem!!.sampleRate)
        assertEquals(1, parsedOem.channels)
        assertArrayEquals(pcm, parsedOem.pcm16Le)

        // Reject unsupported format (e.g. IEEE float format 3 or 8-bit)
        assertNull(PcmAudioDecoder.parseWavPcm(buildWav(16_000, 1, 16, audioFormat = 3, pcmData = pcm)))
        assertNull(PcmAudioDecoder.parseWavPcm(buildWav(16_000, 1, 8, pcmData = pcm)))
        assertNull(PcmAudioDecoder.parseWavPcm("NOT_A_WAV".toByteArray()))

        // Reject / safely terminate on corrupt 0xFFFFFFFF RIFF subchunk size without Int overflow
        val corruptWav = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            writeUint32Le(this, 36)
            write("WAVE".toByteArray(Charsets.US_ASCII))
            write("JUNK".toByteArray(Charsets.US_ASCII))
            writeUint32Le(this, -1) // 0xFFFFFFFF unsigned
            write(ByteArray(16))
        }.toByteArray()
        assertNull(PcmAudioDecoder.parseWavPcm(corruptWav))
    }

    @Test
    fun resampleToStereo48kHandlesIdentityMonoAndNonIntegerRates() {
        // 1. 48 kHz stereo identity
        val stereo48 = encodePcm16(shortArrayOf(1234, -5678, 9000, -9000))
        assertArrayEquals(stereo48, PcmAudioDecoder.resampleToStereo48k(stereo48, 48_000, 2))

        // 2. 48 kHz mono -> 48 kHz stereo (duplication)
        val mono48 = encodePcm16(shortArrayOf(3000, -4000))
        val upmixed = PcmAudioDecoder.resampleToStereo48k(mono48, 48_000, 1)
        assertEquals(8, upmixed.size)
        assertEquals(3000, decodeSample(upmixed, 0).toInt())
        assertEquals(3000, decodeSample(upmixed, 1).toInt())
        assertEquals(-4000, decodeSample(upmixed, 2).toInt())
        assertEquals(-4000, decodeSample(upmixed, 3).toInt())

        // 3. 16 kHz mono -> 48 kHz stereo (3x frames, stereo, linear interpolation)
        val mono16 = encodePcm16(shortArrayOf(0, 3000, 6000))
        val resampled16 = PcmAudioDecoder.resampleToStereo48k(mono16, 16_000, 1)
        assertEquals(9 * 4, resampled16.size)
        assertEquals(0, resampled16.size % 4)
        assertEquals(0, decodeSample(resampled16, 0).toInt())
        assertEquals(1000, decodeSample(resampled16, 2).toInt()) // frame 1 L (1/3 between 0 and 3000)
        assertEquals(1000, decodeSample(resampled16, 3).toInt()) // frame 1 R

        // 4. 22,050 Hz mono -> 48 kHz stereo (non-integer ratio, 4-byte aligned)
        val mono22 = encodePcm16(ShortArray(2205) { (it * 10).toShort() })
        val resampled22 = PcmAudioDecoder.resampleToStereo48k(mono22, 22_050, 1)
        assertEquals(0, resampled22.size % 4)
        assertEquals(4800 * 4, resampled22.size)
    }
}
