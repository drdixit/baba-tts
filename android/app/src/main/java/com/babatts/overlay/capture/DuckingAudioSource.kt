package com.babatts.overlay.capture

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.annotation.RequiresApi
import com.pedro.common.TimeUtils
import com.pedro.encoder.Frame
import com.pedro.encoder.input.audio.AudioPostProcessEffect
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.sources.MediaProjectionHandler
import com.pedro.encoder.input.sources.audio.AudioSource
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Custom RootEncoder [AudioSource] that captures game/app playback via [MediaProjection] and mixes
 * Baba TTS directly from [TtsStreamAudioBus] so TTS volume on stream/recording is independent of
 * the phone's hardware Media volume.
 *
 * - Ducking enabled (`duckingEnabled = true`): captures game/other apps excluding TTS UIDs and ducks
 *   game audio smoothly by ~10 dB while TTS is speaking with non-zero stream TTS volume.
 * - Ducking disabled (`duckingEnabled = false` or `excludeUid` fallback): captures unfiltered playback
 *   (safe against double-TTS because Baba's local `AudioTrack` sets `ALLOW_CAPTURE_BY_NONE`) and
 *   mixes direct TTS from [TtsStreamAudioBus] without ducking game audio.
 *
 * Optionally mixes microphone input at [micGain] with echo cancellation / noise suppression.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class DuckingAudioSource(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val micEnabled: Boolean,
    private val micGain: Float = AudioDuckingMixer.DEFAULT_MIC_GAIN,
    private val microphoneAudioSource: Int = MediaRecorder.AudioSource.DEFAULT,
    private val duckingEnabled: Boolean = true,
    private val onCaptureIssue: ((TtsCaptureIssue) -> Unit)? = null,
    private val onFatalError: ((String) -> Unit)? = null
) : AudioSource() {

    companion object {
        private const val TAG = "DuckingAudioSource"
        private const val MIN_AUDIO_RECORD_BUFFER_BYTES = 40_960
        private const val MAX_ENCODER_INPUT_BYTES = 8_192

        /**
         * Resolves the UIDs whose playback represents Baba TTS speech: our own UID plus installed
         * packages handling [TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE] so any fallback
         * `tts.speak()` output is excluded from game capture.
         */
        fun resolveTtsUids(context: Context): List<Int> {
            val uids = LinkedHashSet<Int>()
            uids.add(Process.myUid())

            val pm = context.packageManager
            val packages = LinkedHashSet<String>()

            TtsSpeakingState.defaultTtsEnginePackage?.takeIf { it.isNotBlank() }?.let {
                packages.add(it)
            }
            try {
                Settings.Secure.getString(context.contentResolver, "tts_default_synth")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { packages.add(it) }
            } catch (_: Exception) {
            }

            try {
                val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
                @Suppress("DEPRECATION")
                val services = pm.queryIntentServices(intent, 0)
                for (info in services) {
                    val serviceInfo = info.serviceInfo ?: continue
                    val pkg = serviceInfo.packageName
                    if (!pkg.isNullOrBlank()) {
                        packages.add(pkg)
                    } else {
                        val fallbackUid = serviceInfo.applicationInfo?.uid ?: -1
                        if (fallbackUid > 0) uids.add(fallbackUid)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to query installed TTS service packages", e)
            }

            for (pkg in packages) {
                resolvePackageUid(pm, pkg)?.let { uids.add(it) }
            }
            return uids.toList()
        }

        private fun resolvePackageUid(pm: PackageManager, packageName: String): Int? {
            return try {
                pm.getPackageUid(packageName, 0)
            } catch (_: Exception) {
                try {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(packageName, 0).uid
                } catch (e: Exception) {
                    Log.w(TAG, "Skipping unresolvable TTS package UID for $packageName", e)
                    null
                }
            }
        }
    }

    private var gameRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var micEffects: AudioPostProcessEffect? = null

    private var mixerThread: Thread? = null
    private var micReaderThread: Thread? = null

    private var chunkBytes: Int = TtsStreamAudioBus.CHUNK_BYTES
    private var bytesPerFrame: Int = 4
    private var configuredSampleRate: Int = CaptureConfig.AUDIO_SAMPLE_RATE
    private var mixer: AudioDuckingMixer = AudioDuckingMixer()
    private val captureMonitor: TtsCaptureMonitor = TtsCaptureMonitor()

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var plainMode: Boolean = !duckingEnabled

    @Volatile
    private var duckingDisabled: Boolean = !duckingEnabled

    private val fatalReported = AtomicBoolean(false)
    private var lastAudioFormat: AudioFormat? = null
    private var lastRecordBufferBytes: Int = MIN_AUDIO_RECORD_BUFFER_BYTES

    init {
        MediaProjectionHandler.mediaProjection = mediaProjection
    }

    @SuppressLint("MissingPermission")
    override fun create(
        sampleRate: Int,
        isStereo: Boolean,
        echoCanceler: Boolean,
        noiseSuppressor: Boolean
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        releaseRecords()

        val channelMask = if (isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val channels = if (isStereo) 2 else 1
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            Log.w(TAG, "AudioRecord.getMinBufferSize failed: $minBuf")
            return false
        }

        val bytesPerFrame = channels * 2
        this.bytesPerFrame = bytesPerFrame
        this.configuredSampleRate = sampleRate
        val rawChunk = ((sampleRate / 50) * bytesPerFrame).coerceIn(1024, MAX_ENCODER_INPUT_BYTES)
        chunkBytes = rawChunk - (rawChunk % bytesPerFrame)
        val recordBufferBytes = maxOf(minBuf * 2, MIN_AUDIO_RECORD_BUFFER_BYTES)

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        lastAudioFormat = audioFormat
        lastRecordBufferBytes = recordBufferBytes
        fatalReported.set(false)

        return try {
            var gameRec: AudioRecord? = null
            if (duckingEnabled) {
                val ttsUids = resolveTtsUids(context)
                Log.i(TAG, "Initializing game audio capture (excluding TTS UIDs=$ttsUids) mic=$micEnabled")
                gameRec = buildGamePlaybackRecord(ttsUids, audioFormat, recordBufferBytes)
                if (gameRec != null) {
                    plainMode = false
                    duckingDisabled = false
                } else {
                    Log.w(TAG, "UID-filtered AudioPlaybackCapture failed; falling back to plain game capture")
                    gameRec = buildPlainPlaybackRecord()
                    plainMode = true
                    duckingDisabled = true
                }
            } else {
                Log.i(TAG, "Initializing plain game audio capture (ducking off) mic=$micEnabled")
                gameRec = buildPlainPlaybackRecord()
                plainMode = true
                duckingDisabled = true
            }

            if (gameRec == null) {
                Log.w(TAG, "AudioPlaybackCapture AudioRecord failed init even in plain mode")
                releaseRecords()
                return false
            }

            var micRec: AudioRecord? = null
            var effects: AudioPostProcessEffect? = null
            if (micEnabled) {
                val createdMic = AudioRecord.Builder()
                    .setAudioSource(microphoneAudioSource)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(recordBufferBytes)
                    .build()
                if (createdMic.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "Mic AudioRecord failed init: ${createdMic.state}")
                    runCatching { createdMic.release() }
                    runCatching { gameRec.release() }
                    return false
                }
                effects = AudioPostProcessEffect(createdMic.audioSessionId).apply {
                    if (echoCanceler) enableEchoCanceler()
                    if (noiseSuppressor) enableNoiseSuppressor()
                }
                micRec = createdMic
            }

            gameRecord = gameRec
            micRecord = micRec
            micEffects = effects
            mixer = AudioDuckingMixer(
                sampleRate = sampleRate,
                channels = channels,
                micGain = micGain
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to create DuckingAudioSource", t)
            releaseRecords()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildGamePlaybackRecord(
        ttsUids: List<Int>,
        audioFormat: AudioFormat,
        recordBufferBytes: Int
    ): AudioRecord? {
        return try {
            val gameConfigBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            for (uid in ttsUids) {
                gameConfigBuilder.excludeUid(uid)
            }
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(gameConfigBuilder.build())
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(recordBufferBytes)
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec
            } else {
                Log.w(TAG, "Game AudioPlaybackCapture failed init: state=${rec.state}")
                runCatching { rec.release() }
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Game AudioPlaybackCapture threw during init", t)
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildPlainPlaybackRecord(): AudioRecord? {
        val format = lastAudioFormat ?: return null
        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(lastRecordBufferBytes)
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec
            } else {
                runCatching { rec.release() }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to build plain AudioPlaybackCapture", e)
            null
        }
    }

    override fun start(getMicrophoneData: GetMicrophoneData) {
        this.getMicrophoneData = getMicrophoneData
        if (running) return

        if (gameRecord == null) {
            if (!create(sampleRate, isStereo, echoCanceler, noiseSuppressor)) {
                throw IllegalStateException("DuckingAudioSource failed to initialize")
            }
        }

        var gameRec = gameRecord ?: throw IllegalStateException("Game AudioRecord missing")
        val micRec = micRecord

        var gameStarted = startRecordQuietly(gameRec)
        if (!gameStarted && !plainMode) {
            Log.w(TAG, "UID-filtered game AudioPlaybackCapture failed to start; falling back to plain mode")
            runCatching { gameRec.release() }
            gameRec = buildPlainPlaybackRecord()
                ?: run {
                    releaseRecords()
                    throw IllegalStateException("Failed to create plain AudioPlaybackCapture")
                }
            gameRecord = gameRec
            plainMode = true
            duckingDisabled = true
            gameStarted = startRecordQuietly(gameRec)
        }
        if (!gameStarted) {
            releaseRecords()
            throw IllegalStateException("AudioPlaybackCapture did not start recording")
        }

        val micActive = if (micRec != null) {
            try {
                micRec.startRecording()
                isRecording(micRec)
            } catch (e: Exception) {
                Log.w(TAG, "Mic AudioRecord failed to start; continuing without mic", e)
                false
            }
        } else {
            false
        }

        fatalReported.set(false)
        val initialTtsGain = TtsStreamAudioBus.streamTtsGain
        val initialDuckingActive = !duckingDisabled && TtsSpeakingState.isSpeaking() && initialTtsGain > 0f
        mixer.reset(
            initialGain = if (initialDuckingActive) mixer.duckedGain else mixer.fullGain,
            initialTtsGain = initialTtsGain
        )
        // Monitor direct TTS bus integrity against pre-gain TTS PCM (never plain-mode energy heuristic).
        captureMonitor.reset(initialDuckingDisabled = duckingDisabled, plainMode = false)
        TtsStreamAudioBus.registerConsumer(this)
        running = true

        val ringCapacity = chunkBytes * 8
        val micRing = if (micActive) PcmRingBuffer(ringCapacity) else null

        if (micActive && micRec != null && micRing != null) {
            micReaderThread = Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                readLoop(micRec, micRing, chunkBytes, "mic")
            }, "BabaDuckingMicReader").apply { start() }
        }

        mixerThread = Thread({
            // A game's render threads outrank default-priority threads; a late read here is a
            // gap in the TTS viewers hear.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            mixLoop(gameRec, micRing)
        }, "BabaDuckingAudioMixer").apply { start() }
    }

    private fun startRecordQuietly(record: AudioRecord): Boolean {
        return try {
            record.startRecording()
            isRecording(record)
        } catch (e: Exception) {
            Log.w(TAG, "AudioRecord.startRecording failed", e)
            false
        }
    }

    private fun isRecording(record: AudioRecord): Boolean {
        val ok = record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        if (!ok) Log.w(TAG, "AudioRecord reported recordingState=${record.recordingState} after start")
        return ok
    }

    /** Returns true if the loop exited due to an unexpected read error while [running] was true. */
    private fun readLoop(record: AudioRecord, ring: PcmRingBuffer, readSize: Int, label: String): Boolean {
        val temp = ByteArray(readSize)
        while (running) {
            val n = try {
                record.read(temp, 0, readSize)
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "Error reading $label AudioRecord", e)
                    return true
                }
                return false
            }
            if (n > 0) {
                ring.write(temp, 0, n)
            } else if (n < 0) {
                if (running) {
                    Log.w(TAG, "$label AudioRecord read returned $n")
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun reportFatalError(reason: String) {
        if (fatalReported.compareAndSet(false, true)) {
            onFatalError?.invoke(reason)
        }
    }

    private fun mixLoop(gameRec: AudioRecord, micRing: PcmRingBuffer?) {
        val size = chunkBytes
        val gameBuf = ByteArray(size)
        val ttsBuf = ByteArray(size)
        val micBuf = if (micRing != null) ByteArray(size) else null
        val outBuf = ByteArray(size)

        while (running) {
            val n = try {
                gameRec.read(gameBuf, 0, size)
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "Error reading game AudioRecord", e)
                    reportFatalError("Audio capture stopped unexpectedly")
                }
                break
            }
            if (n == 0) continue
            if (n < 0) {
                if (running) {
                    Log.w(TAG, "Game AudioRecord read returned $n")
                    reportFatalError("Audio capture stopped unexpectedly")
                }
                break
            }

            // Always read direct TTS PCM from the in-process bus, even when ducking is off (plainMode),
            // so stream TTS audio stays independent of the phone's Media volume.
            TtsStreamAudioBus.readPcm(ttsBuf, n)
            if (micRing != null && micBuf != null) {
                micRing.readOrZeroPad(micBuf, n)
            }

            val ttsGain = TtsStreamAudioBus.streamTtsGain
            val ttsSpeakingNow = TtsSpeakingState.isSpeaking()
            val ttsBusActiveNow = ttsSpeakingNow || TtsStreamAudioBus.hasBufferedAudio()

            // Monitor pre-gain direct PCM when the current utterance was routed via TtsStreamAudioBus;
            // pre-capture utterances started before DuckingAudioSource registered are skipped.
            if (TtsStreamAudioBus.isDirectUtteranceActive()) {
                val preGainTtsRms = TtsCaptureMonitor.calculatePcm16Rms(ttsBuf, n)
                val gameRms = TtsCaptureMonitor.calculatePcm16Rms(gameBuf, n)
                val chunkDurationMs = (n.toDouble() / bytesPerFrame) * 1000.0 / configuredSampleRate
                when (val issue = captureMonitor.onChunk(ttsSpeakingNow, preGainTtsRms, gameRms, chunkDurationMs)) {
                    TtsCaptureIssue.TTS_IN_GAME_FEED -> {
                        duckingDisabled = true
                        Log.w(TAG, "TTS audio detected in game feed (UID mismatch); ducking disabled for session")
                        onCaptureIssue?.invoke(TtsCaptureIssue.TTS_IN_GAME_FEED)
                    }
                    TtsCaptureIssue.TTS_NOT_CAPTURED, TtsCaptureIssue.TTS_UNVERIFIED -> {
                        duckingDisabled = true
                        Log.w(TAG, "Direct TTS capture check failed ($issue); ducking disabled")
                        onCaptureIssue?.invoke(issue)
                    }
                    null -> Unit
                }
            }

            val shouldDuckGame = !duckingDisabled && ttsBusActiveNow && ttsGain > 0f
            val mixedBytes = mixer.mix(
                game = gameBuf,
                tts = ttsBuf,
                mic = micBuf,
                byteCount = n,
                isTtsSpeaking = shouldDuckGame,
                out = outBuf,
                ttsGain = ttsGain
            )
            if (mixedBytes > 0) {
                val frame = Frame(outBuf.copyOf(mixedBytes), 0, mixedBytes, TimeUtils.getCurrentTimeMicro())
                getMicrophoneData?.inputPCMData(frame)
            }
        }
    }

    override fun stop() {
        running = false
        TtsStreamAudioBus.unregisterConsumer(this)
        getMicrophoneData = null

        stopRecordQuietly(gameRecord)
        stopRecordQuietly(micRecord)

        joinQuietly(micReaderThread)
        joinQuietly(mixerThread)
        micReaderThread = null
        mixerThread = null

        releaseRecords()
    }

    override fun isRunning(): Boolean = running

    override fun release() {
        stop()
    }

    private fun stopRecordQuietly(record: AudioRecord?) {
        if (record == null) return
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        } catch (_: Exception) {
        }
    }

    private fun joinQuietly(thread: Thread?) {
        if (thread == null || thread === Thread.currentThread()) return
        try {
            thread.join(250L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun releaseRecords() {
        try {
            micEffects?.release()
        } catch (_: Exception) {
        }
        micEffects = null

        for (rec in listOf(gameRecord, micRecord)) {
            if (rec != null) {
                try {
                    rec.release()
                } catch (_: Exception) {
                }
            }
        }
        gameRecord = null
        micRecord = null
    }
}
