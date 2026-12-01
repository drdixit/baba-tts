package com.babatts.overlay.tts

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.babatts.overlay.capture.CaptureConfig
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/**
 * Decodes WAV (System TTS `synthesizeToFile`) and compressed audio files (Azure MP3) into
 * 48 kHz 16-bit little-endian stereo PCM for [com.babatts.overlay.capture.TtsStreamAudioBus]
 * and local `AudioTrack` playback.
 */
object PcmAudioDecoder {

    private const val TAG = "PcmAudioDecoder"
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val DECODE_WALL_TIMEOUT_MS = 15_000L
    private const val MAX_STALLED_EOS_ITERATIONS = 200

    data class ParsedWav(
        val sampleRate: Int,
        val channels: Int,
        val pcm16Le: ByteArray
    ) {
        val durationMs: Long
            get() {
                val bytesPerFrame = channels * 2
                if (sampleRate <= 0 || bytesPerFrame <= 0) return 0L
                val frames = pcm16Le.size / bytesPerFrame
                return (frames * 1000L) / sampleRate
            }
    }

    data class DecodedStereo48k(
        val pcmBytes: ByteArray,
        val durationMs: Long
    )

    /**
     * Parses a RIFF/WAVE byte payload by walking subchunks (`fmt ` and `data`) rather than assuming
     * a fixed 44-byte header, supporting OEM TTS engines that emit `LIST`, `JUNK`, or `fact` chunks.
     */
    fun parseWavPcm(wavBytes: ByteArray): ParsedWav? {
        if (wavBytes.size < 12) return null
        if (asciiTag(wavBytes, 0) != "RIFF" || asciiTag(wavBytes, 8) != "WAVE") return null

        var audioFormat = -1
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0

        var pos = 12
        while (pos + 8 <= wavBytes.size) {
            val chunkId = asciiTag(wavBytes, pos)
            val chunkSizeLong = readUint32Le(wavBytes, pos + 4)
            val payloadStart = pos + 8
            if (chunkSizeLong < 0 || payloadStart > wavBytes.size) break

            val availablePayload = wavBytes.size - payloadStart
            val clampedSize = minOf(chunkSizeLong, availablePayload.toLong()).toInt()

            when (chunkId) {
                "fmt " -> {
                    if (clampedSize >= 16) {
                        audioFormat = readUint16Le(wavBytes, payloadStart)
                        channels = readUint16Le(wavBytes, payloadStart + 2)
                        sampleRate = readUint32Le(wavBytes, payloadStart + 4).toInt()
                        bitsPerSample = readUint16Le(wavBytes, payloadStart + 14)
                    }
                }
                "data" -> {
                    dataOffset = payloadStart
                    dataSize = clampedSize
                    if (audioFormat == 1 && bitsPerSample == 16 && channels in 1..2 && sampleRate > 0) {
                        break
                    }
                }
            }

            // RIFF chunks are word-aligned (padded to an even byte boundary). Keep arithmetic in Long
            // so corrupt 0xFFFFFFFF-sized headers cannot overflow signed Int and advance unexpectedly.
            val paddedChunkSize = chunkSizeLong + (chunkSizeLong and 1L)
            val nextPos = payloadStart.toLong() + paddedChunkSize
            if (nextPos <= pos.toLong() || nextPos > wavBytes.size.toLong()) break
            pos = nextPos.toInt()
        }

        if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..2 || sampleRate <= 0) {
            return null
        }
        if (dataOffset < 0 || dataSize <= 0 || dataOffset + dataSize > wavBytes.size) {
            return null
        }
        val bytesPerFrame = channels * 2
        val alignedSize = dataSize - (dataSize % bytesPerFrame)
        if (alignedSize <= 0) return null

        val pcm = wavBytes.copyOfRange(dataOffset, dataOffset + alignedSize)
        return ParsedWav(sampleRate = sampleRate, channels = channels, pcm16Le = pcm)
    }

    /**
     * Converts 16-bit little-endian PCM from [srcSampleRate]/[srcChannels] into 48 kHz stereo PCM
     * using linear interpolation so non-integer rate ratios (e.g. 22.05 kHz -> 48 kHz) stay clean.
     */
    fun resampleToStereo48k(
        pcm16Le: ByteArray,
        srcSampleRate: Int,
        srcChannels: Int,
        targetSampleRate: Int = CaptureConfig.AUDIO_SAMPLE_RATE
    ): ByteArray {
        if (srcSampleRate <= 0 || targetSampleRate <= 0 || srcChannels !in 1..2) {
            return ByteArray(0)
        }
        val srcBytesPerFrame = srcChannels * 2
        val srcFrames = pcm16Le.size / srcBytesPerFrame
        if (srcFrames <= 0) return ByteArray(0)

        if (srcSampleRate == targetSampleRate && srcChannels == 2) {
            return pcm16Le.copyOfRange(0, srcFrames * srcBytesPerFrame)
        }

        if (srcSampleRate == targetSampleRate && srcChannels == 1) {
            val out = ByteArray(srcFrames * 4)
            var outIdx = 0
            for (f in 0 until srcFrames) {
                val lo = pcm16Le[f * 2]
                val hi = pcm16Le[f * 2 + 1]
                out[outIdx++] = lo
                out[outIdx++] = hi
                out[outIdx++] = lo
                out[outIdx++] = hi
            }
            return out
        }

        val outFrames = ((srcFrames.toLong() * targetSampleRate.toLong()) / srcSampleRate.toLong())
            .toInt()
            .coerceAtLeast(1)
        val out = ByteArray(outFrames * 4)
        val step = srcSampleRate.toDouble() / targetSampleRate.toDouble()

        for (outFrame in 0 until outFrames) {
            val srcPos = outFrame * step
            val i0 = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(srcFrames - 1)
            val frac = (srcPos - i0).toFloat()

            val left0 = readPcm16(pcm16Le, i0 * srcBytesPerFrame).toFloat()
            val left1 = readPcm16(pcm16Le, i1 * srcBytesPerFrame).toFloat()
            val leftSample = (left0 + (left1 - left0) * frac)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

            val rightSample = if (srcChannels == 2) {
                val right0 = readPcm16(pcm16Le, i0 * srcBytesPerFrame + 2).toFloat()
                val right1 = readPcm16(pcm16Le, i1 * srcBytesPerFrame + 2).toFloat()
                (right0 + (right1 - right0) * frac)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            } else {
                leftSample
            }

            val base = outFrame * 4
            out[base] = (leftSample and 0xFF).toByte()
            out[base + 1] = ((leftSample ushr 8) and 0xFF).toByte()
            out[base + 2] = (rightSample and 0xFF).toByte()
            out[base + 3] = ((rightSample ushr 8) and 0xFF).toByte()
        }
        return out
    }

    fun decodeWavFileToStereo48kPcm(file: File): DecodedStereo48k? {
        return try {
            val bytes = file.readBytes()
            val parsed = parseWavPcm(bytes) ?: return null
            val pcm48k = resampleToStereo48k(parsed.pcm16Le, parsed.sampleRate, parsed.channels)
            if (pcm48k.isEmpty()) return null
            val durationMs = ((pcm48k.size / 4L) * 1000L) / CaptureConfig.AUDIO_SAMPLE_RATE
            DecodedStereo48k(pcmBytes = pcm48k, durationMs = maxOf(durationMs, parsed.durationMs))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode WAV file ${file.name}: ${e.message}")
            null
        }
    }

    fun decodeAudioFileToStereo48kPcm(
        file: File,
        isCancelled: () -> Boolean = { false }
    ): DecodedStereo48k? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) return null

            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                16_000
            }
            var channels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            val rawPcm = ByteArrayOutputStream(32_768)
            var inputDone = false
            var outputDone = false
            var stalledEosIterations = 0
            val deadlineMs = SystemClock.elapsedRealtime() + DECODE_WALL_TIMEOUT_MS

            while (!outputDone && !isCancelled() && SystemClock.elapsedRealtime() < deadlineMs) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inputBuf = codec.getInputBuffer(inIdx)
                        val sampleSize = if (inputBuf != null) extractor.readSampleData(inputBuf, 0) else -1
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx >= 0 -> {
                        stalledEosIterations = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val chunk = ByteArray(bufferInfo.size)
                            outBuf.get(chunk)
                            rawPcm.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        stalledEosIterations = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT
                        ) {
                            Log.w(TAG, "Unsupported MediaCodec PCM encoding; falling back")
                            return null
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> {
                        stalledEosIterations++
                        if (stalledEosIterations >= MAX_STALLED_EOS_ITERATIONS) {
                            Log.w(TAG, "MediaCodec stalled waiting for EOS on ${file.name}")
                            return null
                        }
                    }
                }
            }

            if (!outputDone || isCancelled()) return null
            val decodedBytes = rawPcm.toByteArray()
            if (decodedBytes.isEmpty()) return null

            val pcm48k = resampleToStereo48k(decodedBytes, sampleRate, channels)
            if (pcm48k.isEmpty()) return null
            val durationMs = ((pcm48k.size / 4L) * 1000L) / CaptureConfig.AUDIO_SAMPLE_RATE
            DecodedStereo48k(pcmBytes = pcm48k, durationMs = durationMs)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode audio file ${file.name}: ${e.message}")
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun asciiTag(buf: ByteArray, offset: Int): String {
        if (offset + 4 > buf.size) return ""
        return String(buf, offset, 4, Charsets.US_ASCII)
    }

    private fun readUint16Le(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readUint32Le(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private fun readPcm16(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return (hi shl 8) or lo
    }
}
