package com.babatts.overlay.capture

import android.media.audiofx.NoiseSuppressor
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
 *   game audio smoothly by ~10 dB while TTS is speaking with non-zero stream TTS volume, or while
 *   the user talks into the microphone.
 * - Ducking disabled (`duckingEnabled = false` or `excludeUid` fallback): captures unfiltered playback
 *   (safe against double-TTS because Baba's local `AudioTrack` sets `ALLOW_CAPTURE_BY_NONE`) and
 *   mixes direct TTS from [TtsStreamAudioBus] without ducking game audio.
 *
 * Optionally mixes microphone input with echo cancellation; its volume and noise removal follow
 * [MicAudioControls] while running.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class DuckingAudioSource(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val micEnabled: Boolean,
    private val microphoneAudioSource: Int = MediaRecorder.AudioSource.DEFAULT,
    private val duckingEnabled: Boolean = true,
    private val onCaptureIssue: ((TtsCaptureIssue) -> Unit)? = null,
    private val onFatalError: ((String) -> Unit)? = null,
    /** The mic stopped by itself (not via [setMicrophoneEnabled]); capture continues without it. */
    private val onMicLost: (() -> Unit)? = null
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

    /** One opened microphone; replaced whenever the mic is toggled during a session. */
    private class MicSession(
        val record: AudioRecord,
        val effects: AudioPostProcessEffect,
        ringCapacity: Int
    ) {
        val ring = PcmRingBuffer(ringCapacity)
        /** The phone's own noise suppression; only used by the reader thread. */
        var systemSuppressor: NoiseSuppressor? = null
        @Volatile
        var alive: Boolean = false
        /** Until when ([System.nanoTime]) the game makes room because the user talks; 0 if never. */
        @Volatile
        var talkingUntilNanos: Long = 0L
        val voiceDetector = MicVoiceDetector()

        fun isTalking(): Boolean = talkingUntilNanos.let { it != 0L && System.nanoTime() - it < 0 }

        /** Once started, the reader thread owns the native objects and releases them when it ends. */
        var thread: Thread? = null

        fun releaseNative() {
            runCatching { systemSuppressor?.release() }
            systemSuppressor = null
            runCatching { effects.release() }
            runCatching { record.release() }
        }
    }

    private val micLock = Any()
    @Volatile
    private var micSession: MicSession? = null

    private var mixerThread: Thread? = null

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

            if (micEnabled) {
                val session = buildMicSession(echoCanceler)
                if (session == null) {
                    runCatching { gameRec.release() }
                    return false
                }
                micSession = session
            }

            gameRecord = gameRec
            mixer = AudioDuckingMixer(
                sampleRate = sampleRate,
                channels = channels,
                micGain = MicAudioControls.gain
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to create DuckingAudioSource", t)
            releaseRecords()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildMicSession(echoCanceler: Boolean): MicSession? {
        val format = lastAudioFormat ?: return null
        val record = try {
            AudioRecord.Builder()
                .setAudioSource(microphoneAudioSource)
                .setAudioFormat(format)
                .setBufferSizeInBytes(lastRecordBufferBytes)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Mic AudioRecord threw during init", e)
            return null
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "Mic AudioRecord failed init: ${record.state}")
            runCatching { record.release() }
            return null
        }
        val effects = AudioPostProcessEffect(record.audioSessionId)
        runCatching { if (echoCanceler) effects.enableEchoCanceler() }
        return MicSession(record, effects, chunkBytes * 8)
    }

    /** Starts recording and the reader thread. Caller holds [micLock]. */
    private fun startMicSession(session: MicSession): Boolean {
        if (!startRecordQuietly(session.record)) return false
        session.alive = true
        session.thread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            readMicLoop(session)
        }, "BabaDuckingMicReader").apply { start() }
        return true
    }

    /** Stops [session]; a reader that takes long to end still releases it. Caller holds [micLock]. */
    private fun closeMicSession(session: MicSession) {
        session.alive = false
        val reader = session.thread
        if (reader == null) {
            session.releaseNative()
            return
        }
        stopRecordQuietly(session.record)
        joinQuietly(reader)
    }

    private fun closeMic() = synchronized(micLock) {
        val session = micSession
        micSession = null
        if (session != null) closeMicSession(session)
    }

    fun isMicrophoneActive(): Boolean = micSession?.alive == true

    /**
     * Turns the microphone on or off while capture is running. The caller must already hold the
     * microphone foreground-service type. Returns whether the mic is in the requested state.
     */
    fun setMicrophoneEnabled(enabled: Boolean): Boolean = synchronized(micLock) {
        if (!enabled) {
            closeMic()
            return@synchronized true
        }
        if (!running) return@synchronized false
        if (isMicrophoneActive()) return@synchronized true
        closeMic()
        val session = buildMicSession(echoCanceler = true)
            ?: return@synchronized false
        if (!startMicSession(session)) {
            closeMicSession(session)
            return@synchronized false
        }
        micSession = session
        true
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

        fatalReported.set(false)
        val initialTtsGain = TtsStreamAudioBus.streamTtsGain
        val initialDuckingActive = !duckingDisabled && TtsSpeakingState.isSpeaking() && initialTtsGain > 0f
        mixer.reset(
            initialGain = if (initialDuckingActive) mixer.duckedGain else mixer.fullGain,
            initialTtsGain = initialTtsGain,
            initialMicGain = MicAudioControls.gain
        )
        // Monitor direct TTS bus integrity against pre-gain TTS PCM (never plain-mode energy heuristic).
        captureMonitor.reset(initialDuckingDisabled = duckingDisabled, plainMode = false)
        TtsStreamAudioBus.registerConsumer(this)

        MicAudioControls.takeLevel()
        synchronized(micLock) {
            running = true
            micSession?.let { session ->
                if (!startMicSession(session)) {
                    Log.w(TAG, "Mic AudioRecord failed to start; continuing without mic")
                    closeMic()
                    onMicLost?.invoke()
                }
            }
        }

        mixerThread = Thread({
            // A game's render threads outrank default-priority threads; a late read here is a
            // gap in the TTS viewers hear.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            mixLoop(gameRec)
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

    private fun readMicLoop(session: MicSession) {
        val temp = ByteArray(chunkBytes)
        var appliedMode: MicNoiseMode? = null
        var reducer: MicNoiseReducer? = null
        val emit = { pcm: ByteArray, length: Int -> session.ring.write(pcm, 0, length) }
        try {
            while (session.alive) {
                // Can change at any time, also in the middle of a stream.
                val mode = MicAudioControls.noiseMode
                if (mode != appliedMode) {
                    appliedMode = mode
                    reducer?.close()
                    reducer = if (mode == MicNoiseMode.STRONG) createNoiseReducer() else null
                    // If RNNoise can't run here, the phone's own suppression is better than none.
                    val useSystem = mode == MicNoiseMode.STANDARD ||
                        (mode == MicNoiseMode.STRONG && reducer == null)
                    setSystemSuppressor(session, useSystem)
                }
                val n = try {
                    session.record.read(temp, 0, temp.size)
                } catch (e: Exception) {
                    Log.w(TAG, "Error reading mic AudioRecord", e)
                    -1
                }
                if (n > 0) {
                    val active = reducer
                    if (active != null) active.process(temp, n, emit) else session.ring.write(temp, 0, n)
                    // RNNoise has no opinion on a read too short to finish one of its frames.
                    val talking = (active == null || active.lastVoice != null) &&
                        session.voiceDetector.isTalking(
                            rms = TtsCaptureMonitor.calculatePcm16Rms(temp, n),
                            blockMs = (n.toDouble() / bytesPerFrame) * 1000.0 / configuredSampleRate,
                            voice = active?.lastVoice
                        )
                    if (talking) {
                        session.talkingUntilNanos =
                            System.nanoTime() + MicVoiceDetector.HOLD_MS * 1_000_000L
                    }
                } else if (n < 0) {
                    if (session.alive) {
                        Log.w(TAG, "Mic AudioRecord read returned $n")
                        session.alive = false
                        onMicLost?.invoke()
                    }
                    return
                }
            }
        } finally {
            reducer?.close()
            session.releaseNative()
        }
    }

    private fun createNoiseReducer(): MicNoiseReducer? {
        if (configuredSampleRate != RnNoise.SAMPLE_RATE) return null
        return RnNoise.createOrNull()?.let { MicNoiseReducer(bytesPerFrame / 2, it) }
    }

    private fun setSystemSuppressor(session: MicSession, enabled: Boolean) {
        try {
            if (enabled && session.systemSuppressor == null && NoiseSuppressor.isAvailable()) {
                session.systemSuppressor = NoiseSuppressor.create(session.record.audioSessionId)
            }
            session.systemSuppressor?.setEnabled(enabled)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to change system noise suppression", e)
        }
    }

    private fun reportFatalError(reason: String) {
        if (fatalReported.compareAndSet(false, true)) {
            onFatalError?.invoke(reason)
        }
    }

    private fun mixLoop(gameRec: AudioRecord) {
        val size = chunkBytes
        val gameBuf = ByteArray(size)
        val ttsBuf = ByteArray(size)
        val micBuf = ByteArray(size)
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
            val mic = micSession?.takeIf { it.alive }
            mic?.ring?.readPrefilled(micBuf, n, size * 2)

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

            val duckForTts = !duckingDisabled && ttsBusActiveNow && ttsGain > 0f
            // If TTS may be part of the game feed, talking must not turn it down with the game, and
            // the TTS the mic picked up from the speaker must not count as talking afterwards.
            val ttsMayBeInGame = duckingDisabled && ttsSpeakingNow
            if (ttsMayBeInGame) mic?.talkingUntilNanos = 0L
            val duckForMic = duckingEnabled && !ttsMayBeInGame && mic != null && mic.isTalking() &&
                MicAudioControls.gain > 0f
            val mixedBytes = mixer.mix(
                game = gameBuf,
                tts = ttsBuf,
                mic = if (mic != null) micBuf else null,
                byteCount = n,
                duckGame = duckForTts || duckForMic,
                out = outBuf,
                ttsGain = ttsGain,
                micGain = MicAudioControls.gain
            )
            if (mic != null) MicAudioControls.reportLevel(mixer.lastMicPeak)
            if (mixedBytes > 0) {
                val frame = Frame(outBuf.copyOf(mixedBytes), 0, mixedBytes, TimeUtils.getCurrentTimeMicro())
                getMicrophoneData?.inputPCMData(frame)
            }
        }
    }

    override fun stop() {
        synchronized(micLock) { running = false }
        TtsStreamAudioBus.unregisterConsumer(this)
        getMicrophoneData = null

        stopRecordQuietly(gameRecord)
        closeMic()

        joinQuietly(mixerThread)
        mixerThread = null

        MicAudioControls.takeLevel()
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
        closeMic()
        runCatching { gameRecord?.release() }
        gameRecord = null
    }
}
