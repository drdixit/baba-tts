package com.babatts.overlay.capture

import com.babatts.overlay.capture.youtube.LiveProgress
import com.babatts.overlay.youtube.LiveChatSession
import com.babatts.overlay.capture.youtube.YouTubeErrorReason
import com.babatts.overlay.capture.youtube.YouTubeApiException
import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.babatts.overlay.R
import com.babatts.overlay.capture.youtube.YouTubeAuthHelper
import com.babatts.overlay.capture.youtube.YouTubeLiveApi
import com.babatts.overlay.service.FloatingOverlayService
import com.babatts.overlay.ui.MainActivity
import java.util.concurrent.Executors
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.MediaProjectionHandler
import com.pedro.encoder.input.sources.audio.AudioSource
import com.pedro.encoder.input.sources.audio.InternalAudioSource
import com.pedro.encoder.input.sources.audio.MixAudioSource
import com.pedro.encoder.input.sources.video.ScreenSource
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.pedro.encoder.input.gl.render.filters.CropFilterRender
import com.pedro.library.base.recording.RecordController
import com.pedro.library.generic.GenericStream
import com.pedro.library.util.BitrateAdapter
import com.pedro.library.view.RenderErrorCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Isolated foreground service for screen capture + internal audio (and optional mic)
 * supporting local MediaStore MP4 recording, YouTube RTMPS streaming, or both simultaneously.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L

        private const val TAG = "ScreenCaptureService"
        /** A closing camera that never reports closed is treated as closed after this long. */
        private const val CAMERA_CLOSE_FALLBACK_MS = 6_000L
        const val CHANNEL_ID = "baba_capture_channel"
        const val NOTIFICATION_ID = 2002
        private const val OVERLAY_CHECK_INTERVAL_MS = 2_000L

        const val ACTION_START = "com.babatts.overlay.capture.START"
        const val ACTION_STOP = "com.babatts.overlay.capture.STOP"
        const val ACTION_UPDATE_CAMERA = "com.babatts.overlay.capture.UPDATE_CAMERA"
        const val ACTION_UPDATE_MIC = "com.babatts.overlay.capture.UPDATE_MIC"
        const val ACTION_STATUS_CHANGED = "com.babatts.overlay.capture.STATUS_CHANGED"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_MIC_ENABLED = "extra_mic_enabled"
        const val EXTRA_MIC_REQUEST_ID = "extra_mic_request_id"
        const val EXTRA_STREAM_URL = "extra_stream_url"
        const val EXTRA_FRAME_FIT = "extra_frame_fit"
        const val EXTRA_ORIENTATION = "extra_orientation"
        const val EXTRA_QUALITY = "extra_quality"
        const val EXTRA_BITRATE = "extra_bitrate"
        const val EXTRA_DUCKING_ENABLED = "extra_ducking_enabled"
        private const val LIVE_CHECK_INTERVAL_MS = 3_000L
        private const val LIVE_CHECK_SLOW_INTERVAL_MS = 10_000L
        private const val LIVE_CHECK_WARN_AFTER_MS = 90_000L
        private const val LIVE_CHECK_MAX_INTERVAL_MS = 5L * 60L * 1000L
        private const val LIVE_CHECK_IDLE_AFTER_MS = 15L * 60L * 1000L
        private const val LIVE_CHECK_IDLE_INTERVAL_MS = 60_000L
        private const val BROADCAST_CLEANUP_RETRY_MS = 5_000L
        private const val BROADCAST_CLEANUP_MAX_MS = 60_000L

        const val EXTRA_BROADCAST_CREATED_BY_APP = "extra_broadcast_created_by_app"
        const val EXTRA_END_BROADCAST = "extra_end_broadcast"
        const val EXTRA_YOUTUBE_BROADCAST_ID = "extra_youtube_broadcast_id"
        const val EXTRA_CAMERA_ENABLED = "extra_camera_enabled"
        const val EXTRA_CAMERA_SIZE = "extra_camera_size"
        const val EXTRA_CAMERA_POS_X = "extra_camera_pos_x"
        const val EXTRA_CAMERA_POS_Y = "extra_camera_pos_y"
        const val EXTRA_CAMERA_MIRROR = "extra_camera_mirror"
        const val EXTRA_CAMERA_FACING = "extra_camera_facing"

        private val _statusFlow = MutableStateFlow(CaptureStatus())
        val statusFlow: StateFlow<CaptureStatus> = _statusFlow.asStateFlow()

        @Volatile
        var isRunning: Boolean = false
            private set

        /** Incremented on every status emission so the UI can tell a stale snapshot from a new one. */
        @Volatile
        var statusSeq: Long = 0L
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var genericStream: GenericStream? = null
    private var mediaStoreTarget: MediaStoreVideoTarget? = null
    private var activeMode: CaptureMode = CaptureMode.RECORD
    private var activeStreamUrl: String = ""
    private var activeMicEnabled: Boolean = false
    private var activeMicWarning: String? = null
    private var answeredMicRequestId: Long = 0L
    private var foregroundIncludesMic: Boolean = false
    private var duckingAudioSource: DuckingAudioSource? = null
    private var activeVideoBitrateBps: Int = CaptureConfig.VIDEO_BITRATE_BPS
    private var activeAdaptiveBitrate: Boolean = true
    private var activeFallbackNotice: String? = null
    private var activeCaptureWarning: String? = null
    private var activeCameraWarning: String? = null
    private var isOverlayOffWarningActive: Boolean = false
    private var activeFrameWidth: Int = 0
    private var activeFrameHeight: Int = 0
    private var lastCropDisplayWidth: Int = 0
    private var lastCropDisplayHeight: Int = 0
    private var lastDisplayRotationDeg: Int = -1
    private var fillCropFilter: CropFilterRender? = null
    @Volatile
    private var activeCameraEnabled: Boolean = false
    private var activeCameraSize: CameraPipSize = CaptureConfig.DEFAULT_CAMERA_SIZE
    private var activeCameraPosX: Float = CaptureConfig.DEFAULT_CAMERA_POS_X
    private var activeCameraPosY: Float = CaptureConfig.DEFAULT_CAMERA_POS_Y
    private var activeCameraMirror: Boolean = CaptureConfig.DEFAULT_CAMERA_MIRROR
    private var activeCameraFacing: CameraFacing = CameraFacing.FRONT
    /**
     * Cameras still closing in the background, across sessions. Many phones can't run two cameras
     * at once, so no camera opens while this is above zero; [cameraReopenWanted] opens it once
     * they're closed. Counted on [cameraCloseHandler], which stopping a session never clears.
     */
    private var cameraClosesInFlight = 0
    private val cameraCloseHandler = Handler(Looper.getMainLooper())
    /** The camera should open (on [activeCameraFacing]) as soon as no close is in flight. */
    private var cameraReopenWanted = false
    private var foregroundIncludesCamera: Boolean = false
    @Volatile
    private var frontCameraSession: PipCameraSession? = null
    @Volatile
    private var cameraPipFilter: CameraPipFilterRender? = null
    @Volatile
    private var cameraOpenRequestedElapsedMs: Long = 0L
    @Volatile
    private var lastCameraTeardownElapsedMs: Long = 0L
    private var displayListenerRegistered: Boolean = false
    @Volatile
    private var activeYoutubeBroadcastId: String? = null
    /** False for a broadcast the user picked: it is never deleted, and only ended on request. */
    private var activeBroadcastCreatedByApp: Boolean = false
    /** True once YouTube reports the active broadcast as live. */
    private var activeBroadcastLive: Boolean = false
    private var activeBroadcastWarning: String? = null
    /** Identifies the current [watchUntilLive] thread; changing it stops the old one. */
    @Volatile
    private var liveWatchId: Int = 0
    private var liveWatchRunning: Boolean = false
    private var streamConnected: Boolean = false
    /** Held while moving a broadcast towards live, so ending it always sees the final state. */
    private val broadcastTransitionLock = Any()
    private var sessionStartedElapsedMs: Long = 0L
    /** Stop-time YouTube calls still running; the service stays alive until they finish. */
    private val pendingBroadcastCleanups = java.util.concurrent.atomic.AtomicInteger(0)
    private var reconnectAttempt: Int = 0
    @Volatile
    private var isStopping: Boolean = false
    private var projectionCallbackRegistered: Boolean = false
    /** True while RootEncoder has a backoff reconnect scheduled; dedupes repeated failure callbacks. */
    private var reconnectPending: Boolean = false
    /** Incremented per capture session so late callbacks from a torn-down stream are ignored. */
    @Volatile
    private var sessionGeneration: Int = 0
    private val stopTransitionExecutor = Executors.newSingleThreadExecutor()
    private val youTubeLiveApi by lazy { YouTubeLiveApi() }

    private val bitrateAdapter = BitrateAdapter { adaptedBitrate ->
        if (isStopping) return@BitrateAdapter
        try {
            genericStream?.setVideoBitrateOnFly(adaptedBitrate)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to apply adapted bitrate", e)
        }
    }

    /** Session-scoped [ConnectChecker] that drops callbacks from previous sessions. */
    private inner class SessionConnectChecker(private val generation: Int) : ConnectChecker {
        private fun current() = generation == sessionGeneration
        override fun onConnectionStarted(url: String) { if (current()) handleConnectionStarted(generation) }
        override fun onConnectionSuccess() { if (current()) handleConnectionSuccess(generation) }
        override fun onConnectionFailed(reason: String) { if (current()) handleConnectionFailed(generation, reason) }
        override fun onNewBitrate(bitrate: Long) { if (current()) handleNewBitrate(generation, bitrate) }
        override fun onDisconnect() { Log.i(TAG, "Stream disconnected") }
        override fun onAuthError() { if (current()) handleAuthError(generation) }
        override fun onAuthSuccess() { Log.i(TAG, "Stream authentication succeeded") }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            mainHandler.post {
                stopCaptureInternal(errorMessage = null)
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && isRunning && !isStopping) {
                if (cameraPipFilter != null) {
                    updateCameraDisplayRotation()
                }
                if (fillCropFilter != null) {
                    updateFillCropArea()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Nothing to stop (e.g. the session failed meanwhile): keep its status on screen.
                if (isRunning || genericStream != null || mediaProjection != null) {
                    stopCaptureInternal(
                        errorMessage = null,
                        endRequested = intent.getBooleanExtra(EXTRA_END_BROADCAST, false)
                    )
                } else {
                    stopSelfIfIdle()
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_CAMERA -> {
                if (isRunning && !isStopping) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        handleUpdateCameraIntent(intent)
                    }
                } else {
                    stopSelfIfIdle()
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_MIC -> {
                if (isRunning && !isStopping) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        answeredMicRequestId = intent.getLongExtra(EXTRA_MIC_REQUEST_ID, 0L)
                        handleUpdateMic(intent.getBooleanExtra(EXTRA_MIC_ENABLED, activeMicEnabled))
                    }
                } else {
                    stopSelfIfIdle()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    emitStatus(
                        CaptureStatus(
                            state = CaptureState.ERROR,
                            message = "Screen capture with internal audio requires Android 10+"
                        )
                    )
                    // Satisfy the startForegroundService() contract before stopping (API 26-28).
                    try {
                        startForeground(NOTIFICATION_ID, buildNotification("Unsupported on this Android version"))
                    } catch (e: Exception) {
                        Log.w(TAG, "startForeground failed on unsupported API", e)
                    }
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                handleStartIntent(intent)
                return START_NOT_STICKY
            }
            else -> {
                if (!isRunning) stopSelfIfIdle()
                return START_NOT_STICKY
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun handleStartIntent(intent: Intent) {
        val requestedMic = intent.getBooleanExtra(EXTRA_MIC_ENABLED, false)
        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val useMic = requestedMic && micGranted
        val requestedCamera = intent.getBooleanExtra(EXTRA_CAMERA_ENABLED, false)
        val cameraGranted = ScreenCaptureManager.hasCameraPermission(this)
        val cameraFacing = ScreenCaptureManager.resolveCameraFacing(
            ScreenCaptureManager.cameraFacings(this),
            CameraFacing.fromPref(intent.getStringExtra(EXTRA_CAMERA_FACING))
        )
        val hasCamera = cameraFacing != null
        val useCamera = requestedCamera && cameraGranted && hasCamera
        val cameraSize = CameraPipSize.fromPref(intent.getStringExtra(EXTRA_CAMERA_SIZE))
        val cameraPosX = intent.getFloatExtra(EXTRA_CAMERA_POS_X, CaptureConfig.DEFAULT_CAMERA_POS_X).coerceIn(0f, 1f)
        val cameraPosY = intent.getFloatExtra(EXTRA_CAMERA_POS_Y, CaptureConfig.DEFAULT_CAMERA_POS_Y).coerceIn(0f, 1f)
        val cameraMirror = intent.getBooleanExtra(EXTRA_CAMERA_MIRROR, CaptureConfig.DEFAULT_CAMERA_MIRROR)
        val cameraStartWarning = when {
            requestedCamera && !cameraGranted -> getString(R.string.capture_warning_camera_permission)
            requestedCamera && !hasCamera -> getString(R.string.capture_warning_no_front_camera)
            else -> null
        }
        val mode = CaptureMode.fromPref(intent.getStringExtra(EXTRA_MODE))
        val streamUrl = intent.getStringExtra(EXTRA_STREAM_URL).orEmpty()
        val frameFit = FrameFit.fromPref(intent.getStringExtra(EXTRA_FRAME_FIT))
        val requestedOrientation = CaptureOrientation.fromPref(intent.getStringExtra(EXTRA_ORIENTATION))
        val requestedQuality = CaptureQuality.fromPref(intent.getStringExtra(EXTRA_QUALITY))
        val requestedBitrate = CaptureBitrate.fromPref(intent.getStringExtra(EXTRA_BITRATE))
        val duckingEnabled = intent.getBooleanExtra(EXTRA_DUCKING_ENABLED, true)
        TtsStreamAudioBus.setStreamVolumePercent(ScreenCaptureManager.loadStreamTtsVolume(applicationContext))
        ScreenCaptureManager.applySavedMicAudio(applicationContext)
        val youtubeBroadcastId = intent.getStringExtra(EXTRA_YOUTUBE_BROADCAST_ID)?.takeIf { it.isNotBlank() }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = IntentCompat.getParcelableExtra(
            intent,
            EXTRA_RESULT_DATA,
            Intent::class.java
        )

        if (isRunning && genericStream != null) {
            // A session is already active (e.g. a duplicate start intent); keep it running.
            Log.w(TAG, "Ignoring ACTION_START while a capture session is active")
            return
        }
        // Tear down any leftover session first so resources release cleanly before reacquiring
        // MediaProjection on Android 14+.
        if (genericStream != null || mediaProjection != null) {
            mainHandler.removeCallbacksAndMessages(null)
            cleanupResources(stopService = false)
        }
        // The service may still be alive finishing a previous broadcast transition with
        // isStopping=true; clear it so early failures below can stop this session cleanly.
        isStopping = false
        // Record the prepared broadcast before early consent/permission checks so failAndStop()
        // deletes the never-live broadcast instead of orphaning it on YouTube.
        activeYoutubeBroadcastId = youtubeBroadcastId
        activeBroadcastCreatedByApp = intent.getBooleanExtra(EXTRA_BROADCAST_CREATED_BY_APP, false)
        activeBroadcastLive = false
        cancelLiveWatch()
        streamConnected = false
        activeBroadcastWarning = null
        sessionStartedElapsedMs = 0L
        var effectiveUseCamera = useCamera
        var effectiveCameraWarning = cameraStartWarning
        foregroundIncludesCamera = useCamera
        foregroundIncludesMic = useMic

        // Android 14+ requires calling startForeground with matching types BEFORE getMediaProjection.
        // If camera FGS eligibility fails (e.g. strict while-in-use gate), retry screen-only so capture continues.
        try {
            startForegroundWithState(
                statusText = "Starting capture…",
                micEnabled = useMic,
                micGranted = micGranted,
                cameraEnabled = useCamera,
                cameraGranted = cameraGranted
            )
        } catch (cameraFgsError: Exception) {
            var foregroundEntered = false
            if (useCamera) {
                Log.w(TAG, "Camera FGS type rejected at start; falling back to screen-only", cameraFgsError)
                effectiveUseCamera = false
                foregroundIncludesCamera = false
                effectiveCameraWarning = getString(R.string.capture_warning_camera_fgs_blocked)
                try {
                    startForegroundWithState(
                        statusText = "Starting capture…",
                        micEnabled = useMic,
                        micGranted = micGranted,
                        cameraEnabled = false,
                        cameraGranted = false
                    )
                    foregroundEntered = true
                } catch (baseError: Exception) {
                    Log.e(TAG, "Unable to enter foreground for screen-only fallback", baseError)
                }
            } else {
                Log.e(TAG, "Unable to enter foreground for screen capture", cameraFgsError)
            }
            if (!foregroundEntered) {
                val orphanBroadcastId = activeYoutubeBroadcastId
                activeYoutubeBroadcastId = null
                foregroundIncludesCamera = false
                emitStatus(CaptureStatus(state = CaptureState.ERROR, message = "Unable to start screen capture"))
                if (!orphanBroadcastId.isNullOrBlank()) {
                    finishBroadcastAsync(orphanBroadcastId, activeBroadcastCreatedByApp, endRequested = false)
                }
                stopSelfIfIdle()
                return
            }
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            failAndStop("Screen capture permission was not granted")
            return
        }
        if (mode.includesStream && streamUrl.isBlank()) {
            failAndStop("YouTube stream URL is missing")
            return
        }
        if (!micGranted) {
            failAndStop(getString(R.string.capture_error_audio_permission))
            return
        }

        val generation = ++sessionGeneration
        isStopping = false
        reconnectPending = false
        isRunning = true
        activeMode = mode
        activeStreamUrl = streamUrl
        LiveChatSession.set(if (mode.includesStream) youtubeBroadcastId else null)
        activeMicEnabled = useMic
        activeMicWarning = null
        activeCameraEnabled = effectiveUseCamera
        activeCameraSize = cameraSize
        activeCameraPosX = cameraPosX
        activeCameraPosY = cameraPosY
        activeCameraMirror = cameraMirror
        activeCameraFacing = cameraFacing ?: CameraFacing.FRONT
        activeCaptureWarning = null
        activeCameraWarning = effectiveCameraWarning
        isOverlayOffWarningActive = mode.includesStream && !FloatingOverlayService.isRunning
        reconnectAttempt = 0
        acquireWakeLock()
        scheduleOverlayCheck(generation)

        updateRunningState(
            state = CaptureState.PREPARING,
            statusText = if (mode.includesStream) "Connecting to YouTube…" else "Preparing recorder…",
            attempt = 0
        )

        try {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                failAndStop("Unable to acquire MediaProjection")
                return
            }
            mediaProjection = projection
            projection.registerCallback(projectionCallback, mainHandler)
            projectionCallbackRegistered = true

            val avcCaps = findPrimaryAvcSurfaceCapabilities()
            val bitrateRange = try {
                avcCaps?.bitrateRange
            } catch (e: Exception) {
                Log.w(TAG, "Unable to query H.264 bitrate range", e)
                null
            }
            var activeQuality = CaptureConfig.resolveSupportedQuality(requestedQuality) { q ->
                isQualitySupportedByCaps(avcCaps, q, requestedOrientation)
            }
            val requestedTargetBps = requestedBitrate.effectiveBps(requestedQuality)
            var videoConfig = CaptureConfig.videoConfigForOrientation(
                requestedOrientation,
                activeQuality,
                requestedBitrate
            ).let { cfg ->
                cfg.copy(
                    bitrateBps = CaptureConfig.clampBitrateToRange(
                        cfg.bitrateBps,
                        bitrateRange?.lower,
                        bitrateRange?.upper
                    )
                )
            }
            activeAdaptiveBitrate = videoConfig.adaptiveBitrate && mode.includesStream

            val screenSource = ScreenSource(applicationContext, projection)
            val audioSource = DuckingAudioSource(
                context = applicationContext,
                mediaProjection = projection,
                micEnabled = useMic,
                duckingEnabled = duckingEnabled,
                onCaptureIssue = { issue ->
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping) return@post
                        handleDuckingCaptureIssue(issue)
                    }
                },
                onFatalError = { reason ->
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping) return@post
                        failAndStop(reason)
                    }
                },
                onMicLost = {
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping) return@post
                        // Ignore a late report if the user already turned the mic off or back on.
                        if (!activeMicEnabled || duckingAudioSource?.isMicrophoneActive() == true) return@post
                        handleMicIssue(getString(R.string.capture_warning_mic_failed))
                    }
                }
            )
            duckingAudioSource = audioSource

            val stream = GenericStream(
                applicationContext,
                SessionConnectChecker(generation),
                screenSource,
                audioSource
            )
            genericStream = stream
            stream.getGlInterface().setRenderErrorCallback(object : RenderErrorCallback {
                override fun onRenderError(error: RuntimeException) {
                    Log.e(TAG, "RootEncoder GL error", error)
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping) return@post
                        val withinCameraTeardownGrace = lastCameraTeardownElapsedMs > 0L &&
                            SystemClock.elapsedRealtime() - lastCameraTeardownElapsedMs < 2_000L
                        if (activeCameraEnabled || cameraPipFilter != null) {
                            handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_error))
                        } else if (!withinCameraTeardownGrace) {
                            failAndStop("Video encoder render error")
                        }
                    }
                }
            })

            val preparedVideo = CaptureConfig.prepareVideoWithFallback(
                orientation = requestedOrientation,
                initialQuality = activeQuality,
                requestedBitrate = requestedBitrate,
                minSupportedBps = bitrateRange?.lower,
                maxSupportedBps = bitrateRange?.upper
            ) { candidateConfig ->
                stream.getGlInterface().setForceRender(true, candidateConfig.forceRenderFps)
                tryPrepareVideo(stream, candidateConfig)
            }
            val videoPrepared = preparedVideo != null
            if (preparedVideo != null) {
                activeQuality = preparedVideo.quality
                videoConfig = preparedVideo.config
            }

            val fallbackNotice = if (videoPrepared) {
                CaptureConfig.formatFallbackNotice(
                    requested = requestedQuality,
                    actual = activeQuality,
                    requestedBitrateBps = requestedTargetBps,
                    actualBitrateBps = videoConfig.bitrateBps
                )
            } else {
                null
            }
            activeFallbackNotice = fallbackNotice
            activeVideoBitrateBps = videoConfig.bitrateBps
            if (videoPrepared && fallbackNotice != null) {
                updateRunningState(
                    state = CaptureState.PREPARING,
                    statusText = fallbackNotice,
                    attempt = 0
                )
            }

            var audioPrepared = tryPrepareAudio(stream, useMic)
            if (!audioPrepared) {
                Log.w(TAG, "DuckingAudioSource failed to initialize; falling back to unmonitored standard audio source")
                duckingAudioSource = null
                try {
                    stream.changeAudioSource(createStandardAudioSource(projection, useMic))
                    audioPrepared = tryPrepareAudio(stream, useMic)
                    if (audioPrepared) {
                        activeCaptureWarning = getString(R.string.capture_warning_unverified_tts)
                        val current = _statusFlow.value
                        updateRunningState(
                            state = if (current.state.isActive) current.state else CaptureState.PREPARING,
                            statusText = current.message,
                            attempt = current.reconnectAttempt
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Fallback audio source initialization failed", e)
                    audioPrepared = false
                }
            }
            if (!videoPrepared || !audioPrepared) {
                failAndStop("Failed to initialize video/audio encoders")
                return
            }

            activeFrameWidth = videoConfig.width
            activeFrameHeight = videoConfig.height
            if (frameFit == FrameFit.FILL) {
                applyFillCrop(stream, videoConfig.width, videoConfig.height)
            }
            ensureDisplayListenerRegistered()
            if (activeCameraEnabled) {
                startCameraPipeline(stream, generation)
            }

            if (activeAdaptiveBitrate && mode.includesStream) {
                bitrateAdapter.reset()
                bitrateAdapter.setMaxBitrate(activeVideoBitrateBps)
            }

            val recordingReadyText = withFallbackNotice(
                "${videoConfig.width}×${videoConfig.height}",
                fallbackNotice
            )
            val bothConnectingText = withFallbackNotice(
                "Recording • Connecting to YouTube…",
                fallbackNotice
            )

            if (mode.includesRecording) {
                val target = MediaStoreVideoTarget(contentResolver)
                mediaStoreTarget = target
                stream.setRecordController(target)
                stream.startRecord("mediastore", listener = object : RecordController.Listener {
                    override fun onStatusChange(status: RecordController.Status) {
                        if (status != RecordController.Status.RECORDING || isStopping) return
                        mainHandler.post {
                            if (generation != sessionGeneration || isStopping) return@post
                            if (activeMode == CaptureMode.RECORD) {
                                updateRunningState(
                                    CaptureState.RECORDING,
                                    recordingReadyText
                                )
                            } else if (activeMode == CaptureMode.BOTH &&
                                _statusFlow.value.state == CaptureState.PREPARING
                            ) {
                                updateRunningState(
                                    CaptureState.PREPARING,
                                    bothConnectingText
                                )
                            }
                        }
                    }

                    override fun onError(e: Exception?) {
                        Log.e(TAG, "Recording write error", e)
                        target.markFailed()
                        mainHandler.post {
                            if (generation != sessionGeneration || isStopping) return@post
                            failAndStop("Recording failed: ${e?.message ?: "write error"}")
                        }
                    }
                })
                if (mode == CaptureMode.RECORD) {
                    updateRunningState(
                        CaptureState.RECORDING,
                        recordingReadyText
                    )
                }
            }

            if (mode.includesStream) {
                stream.getStreamClient().setReTries(CaptureConfig.MAX_RECONNECT_ATTEMPTS)
                stream.startStream(streamUrl)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error starting screen capture", t)
            failAndStop(t.message ?: "Unable to start screen capture")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createStandardAudioSource(projection: MediaProjection, useMic: Boolean): AudioSource {
        return if (useMic) {
            MixAudioSource(projection).apply {
                microphoneVolume = MicAudioControls.gain
                MicAudioControls.fallbackGainListener = { microphoneVolume = it }
            }
        } else {
            InternalAudioSource(projection)
        }
    }

    private fun tryPrepareVideo(stream: GenericStream, videoConfig: VideoSessionConfig): Boolean {
        return try {
            stream.prepareVideo(
                width = videoConfig.width,
                height = videoConfig.height,
                bitrate = videoConfig.bitrateBps,
                fps = videoConfig.fps,
                iFrameInterval = videoConfig.iFrameIntervalSec,
                rotation = 0
            )
        } catch (e: Exception) {
            Log.w(TAG, "prepareVideo threw for ${videoConfig.width}x${videoConfig.height}@${videoConfig.fps}", e)
            false
        }
    }

    private fun tryPrepareAudio(stream: GenericStream, useMic: Boolean): Boolean {
        return try {
            stream.prepareAudio(
                sampleRate = CaptureConfig.AUDIO_SAMPLE_RATE,
                isStereo = CaptureConfig.AUDIO_IS_STEREO,
                bitrate = CaptureConfig.AUDIO_BITRATE_BPS,
                echoCanceler = useMic,
                noiseSuppressor = useMic && MicAudioControls.noiseMode != MicNoiseMode.OFF
            )
        } catch (e: Exception) {
            Log.w(TAG, "prepareAudio threw", e)
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun findPrimaryAvcSurfaceCapabilities(): android.media.MediaCodecInfo.VideoCapabilities? {
        return try {
            // Mirror RootEncoder's choice: the first H.264 encoder with Surface input, hardware
            // encoders before software ones. Checking any encoder would let a software codec's
            // wider limits approve a preset the hardware encoder then rejects.
            val avcSurfaceEncoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } &&
                    try {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
                            .contains(android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    } catch (_: Exception) {
                        false
                    }
            }
            val chosen = avcSurfaceEncoders.firstOrNull { it.isHardwareAccelerated }
                ?: avcSurfaceEncoders.firstOrNull()
                ?: return null
            chosen.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query H.264 encoder capabilities", e)
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun isQualitySupportedByCaps(
        videoCaps: android.media.MediaCodecInfo.VideoCapabilities?,
        quality: CaptureQuality,
        orientation: CaptureOrientation
    ): Boolean {
        val caps = videoCaps ?: return true
        val cfg = CaptureConfig.videoConfigForOrientation(orientation, quality)
        return try {
            // Many hardware AVC encoders advertise VideoCapabilities only in landscape (e.g.
            // 1920x1080) even when they encode portrait 1080x1920 cleanly; let prepareVideo()
            // verify the portrait surface size instead of prematurely downgrading to 720p.
            caps.areSizeAndRateSupported(cfg.width, cfg.height, cfg.fps.toDouble()) ||
                (cfg.height > cfg.width && caps.areSizeAndRateSupported(cfg.height, cfg.width, cfg.fps.toDouble()))
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query H.264 size/rate support", e)
            true
        }
    }

    private fun withFallbackNotice(statusText: String, fallbackNotice: String?): String {
        return if (fallbackNotice != null) "$fallbackNotice • $statusText" else statusText
    }

    /**
     * Android adds the black bars itself when it scales the screen into the capture surface, so
     * RootEncoder's aspect-ratio setting cannot remove them. Instead crop the centered frame-aspect
     * region of the barred picture and let the crop filter scale it up to the full frame, updating
     * dynamically on display rotation so cross-orientation starts don't lock a 4x crop.
     */
    private fun applyFillCrop(stream: GenericStream, frameWidth: Int, frameHeight: Int) {
        try {
            if (getSystemService(DisplayManager::class.java) == null) return
            activeFrameWidth = frameWidth
            activeFrameHeight = frameHeight
            lastCropDisplayWidth = 0
            lastCropDisplayHeight = 0
            val crop = CropFilterRender()
            // Keep Fill crop at index 0 so corner camera PiP filters render after edge cropping.
            stream.getGlInterface().addFilter(0, crop)
            fillCropFilter = crop
            updateFillCropArea()
            ensureDisplayListenerRegistered()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to apply fill crop; keeping black bars", e)
        }
    }

    private fun ensureDisplayListenerRegistered() {
        if (displayListenerRegistered) return
        val displayManager = getSystemService(DisplayManager::class.java) ?: return
        displayManager.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun handleUpdateCameraIntent(intent: Intent) {
        val requestedEnabled = intent.getBooleanExtra(EXTRA_CAMERA_ENABLED, activeCameraEnabled)
        activeCameraSize = CameraPipSize.fromPref(intent.getStringExtra(EXTRA_CAMERA_SIZE))
        activeCameraPosX = intent.getFloatExtra(EXTRA_CAMERA_POS_X, activeCameraPosX).coerceIn(0f, 1f)
        activeCameraPosY = intent.getFloatExtra(EXTRA_CAMERA_POS_Y, activeCameraPosY).coerceIn(0f, 1f)
        activeCameraMirror = intent.getBooleanExtra(EXTRA_CAMERA_MIRROR, activeCameraMirror)
        val requestedFacing = intent.getStringExtra(EXTRA_CAMERA_FACING)?.let { CameraFacing.fromPref(it) }
        val newFacing = requestedFacing?.let {
            ScreenCaptureManager.resolveCameraFacing(ScreenCaptureManager.cameraFacings(this), it)
        } ?: activeCameraFacing
        val facingChanged = newFacing != activeCameraFacing
        activeCameraFacing = newFacing

        val stream = genericStream ?: return
        cameraPipFilter?.let { filter ->
            updateCameraPipGeometry(filter)
            filter.setMirrorHorizontal(activeCameraMirror)
        }

        if (requestedEnabled && activeCameraEnabled && (cameraPipFilter != null || cameraReopenWanted)) {
            // A reopen that is already waiting picks up the latest lens by itself.
            if (facingChanged && cameraPipFilter != null) switchCameraLens(stream)
            return
        }

        if (!requestedEnabled) {
            activeCameraEnabled = false
            activeCameraWarning = null
            cameraReopenWanted = false
            closeCameraPipeline()
            refreshCurrentRunningState()
            return
        }

        val cameraGranted = ScreenCaptureManager.hasCameraPermission(this)
        val hasCamera = ScreenCaptureManager.hasCamera(this)
        if (!cameraGranted) {
            handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_permission))
            return
        }
        if (!hasCamera) {
            handleCameraRuntimeIssue(getString(R.string.capture_warning_no_front_camera))
            return
        }

        if (!foregroundIncludesCamera) {
            try {
                val micGranted = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                val current = _statusFlow.value
                val statusText = current.message.takeIf { current.state.isActive } ?: "Capture active"
                startForegroundWithState(
                    statusText = statusText,
                    micEnabled = foregroundIncludesMic,
                    micGranted = micGranted,
                    cameraEnabled = true,
                    cameraGranted = true
                )
                foregroundIncludesCamera = true
            } catch (e: Exception) {
                Log.w(TAG, "Unable to promote foreground service for mid-stream camera", e)
                handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_fgs_blocked))
                return
            }
        }

        activeCameraEnabled = true
        activeCameraWarning = null
        ensureDisplayListenerRegistered()
        if (cameraPipFilter == null) {
            startCameraPipeline(stream, sessionGeneration)
        } else {
            cameraPipFilter?.setCameraEnabled(true)
        }
        refreshCurrentRunningState()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun handleUpdateMic(enabled: Boolean) {
        val source = duckingAudioSource
        if (source == null) {
            // The fallback audio source fixes its microphone when capture starts.
            activeMicWarning = getString(R.string.capture_warning_mic_not_live)
            refreshCurrentRunningState()
            return
        }
        if (!enabled) {
            source.setMicrophoneEnabled(false)
            activeMicEnabled = false
            activeMicWarning = null
            refreshCurrentRunningState()
            return
        }
        if (!ScreenCaptureManager.hasMicPermission(this)) {
            handleMicIssue(getString(R.string.capture_error_audio_permission))
            return
        }
        if (!foregroundIncludesMic) {
            try {
                val current = _statusFlow.value
                startForegroundWithState(
                    statusText = current.message.takeIf { current.state.isActive } ?: "Capture active",
                    micEnabled = true,
                    micGranted = true,
                    cameraEnabled = foregroundIncludesCamera,
                    cameraGranted = ScreenCaptureManager.hasCameraPermission(this)
                )
                foregroundIncludesMic = true
            } catch (e: Exception) {
                Log.w(TAG, "Unable to promote foreground service for mid-stream mic", e)
                handleMicIssue(getString(R.string.capture_warning_mic_fgs_blocked))
                return
            }
        }
        if (source.setMicrophoneEnabled(true)) {
            activeMicEnabled = true
            activeMicWarning = null
            refreshCurrentRunningState()
        } else {
            handleMicIssue(getString(R.string.capture_warning_mic_failed))
        }
    }

    private fun handleMicIssue(warning: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            duckingAudioSource?.setMicrophoneEnabled(false)
        }
        activeMicEnabled = false
        activeMicWarning = warning
        refreshCurrentRunningState()
    }

    /**
     * Switches lens mid-stream: closes the current camera, and [startCameraPipeline] opens the
     * other one once it has fully closed. Taps meanwhile only change [activeCameraFacing].
     */
    private fun switchCameraLens(stream: GenericStream) {
        closeCameraPipeline(waitForClose = false)
        startCameraPipeline(stream, sessionGeneration)
    }

    /** Opens the camera now, or as soon as every camera that is still closing has closed. */
    private fun startCameraPipeline(stream: GenericStream, generation: Int) {
        if (generation != sessionGeneration || isStopping || !activeCameraEnabled) return
        closeCameraPipeline(waitForClose = false)
        if (cameraClosesInFlight > 0) {
            cameraReopenWanted = true
            return
        }
        cameraReopenWanted = false
        try {
            lateinit var filter: CameraPipFilterRender
            lateinit var session: PipCameraSession
            val facing = activeCameraFacing
            session = PipCameraSession(
                context = applicationContext,
                facing = facing,
                onOpened = { bufW, bufH, sensorOrientation ->
                    Log.i(TAG, "${facing.prefValue} camera opened for PiP (${bufW}x${bufH})")
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping || cameraPipFilter !== filter) return@post
                        filter.setCameraBufferInfo(bufW, bufH, sensorOrientation)
                        filter.setDisplayRotationDegrees(currentDisplayRotationDegrees())
                    }
                },
                onDisconnected = {
                    Log.w(TAG, "Camera disconnected during capture")
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping || cameraPipFilter !== filter) return@post
                        handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_disconnected))
                    }
                },
                onError = { error ->
                    Log.w(TAG, "Camera error: $error")
                    mainHandler.post {
                        if (generation != sessionGeneration || isStopping || cameraPipFilter !== filter) return@post
                        handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_error))
                    }
                }
            )
            frontCameraSession = session
            filter = CameraPipFilterRender(
                surfaceHandler = session.handler,
                onSurfaceReady = { surfaceTexture ->
                    if (generation != sessionGeneration || isStopping || !activeCameraEnabled ||
                        cameraPipFilter !== filter || frontCameraSession !== session
                    ) {
                        return@CameraPipFilterRender
                    }
                    session.start(surfaceTexture)
                },
                onGlError = {
                    if (generation != sessionGeneration || isStopping || cameraPipFilter !== filter) return@CameraPipFilterRender
                    handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_error))
                }
            )
            lastDisplayRotationDeg = currentDisplayRotationDegrees()
            filter.setDisplayRotationDegrees(lastDisplayRotationDeg)
            filter.setFrontFacing(facing == CameraFacing.FRONT)
            filter.setMirrorHorizontal(activeCameraMirror)
            updateCameraPipGeometry(filter)
            filter.setCameraEnabled(true)
            cameraOpenRequestedElapsedMs = SystemClock.elapsedRealtime()
            cameraPipFilter = filter
            stream.getGlInterface().addFilter(filter)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to attach camera PiP filter", e)
            handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_error))
        }
    }

    private fun closeCameraPipeline(waitForClose: Boolean = false) {
        if (cameraPipFilter != null || frontCameraSession != null) {
            lastCameraTeardownElapsedMs = SystemClock.elapsedRealtime()
        }
        cameraOpenRequestedElapsedMs = 0L
        val filter = cameraPipFilter
        cameraPipFilter = null
        filter?.setCameraEnabled(false)

        val session = frontCameraSession
        frontCameraSession = null
        if (session != null) {
            if (waitForClose) {
                val closedInTime = session.closeAndWait()
                if (filter != null) {
                    try {
                        genericStream?.getGlInterface()?.removeFilter(filter)
                    } catch (e: Exception) {
                        Log.w(TAG, "Error removing camera PiP filter", e)
                    }
                }
                if (!closedInTime) {
                    // Track slow HAL teardown so stopSelfIfIdle() waits for onClosed() or fallback timeout.
                    cameraClosesInFlight++
                    var finished = false
                    val finish = Runnable {
                        if (finished) return@Runnable
                        finished = true
                        onCameraCloseFinished()
                    }
                    cameraCloseHandler.postDelayed(finish, CAMERA_CLOSE_FALLBACK_MS)
                    session.closeAsync {
                        cameraCloseHandler.post {
                            cameraCloseHandler.removeCallbacks(finish)
                            finish.run()
                        }
                    }
                }
            } else {
                cameraClosesInFlight++
                val stream = genericStream
                var finished = false
                // Runs once: when the camera reports closed, or after a bounded wait if it never does.
                val finish = Runnable {
                    if (finished) return@Runnable
                    finished = true
                    // Only from the stream it was added to; a newer session has its own.
                    if (filter != null && stream != null && stream === genericStream) {
                        try {
                            stream.getGlInterface().removeFilter(filter)
                        } catch (e: Exception) {
                            Log.w(TAG, "Error removing camera PiP filter after close", e)
                        }
                    }
                    onCameraCloseFinished()
                }
                cameraCloseHandler.postDelayed(finish, CAMERA_CLOSE_FALLBACK_MS)
                // Close Camera2 HAL before removing the GL filter so SurfaceTexture isn't destroyed under an active session.
                session.closeAsync {
                    cameraCloseHandler.post {
                        cameraCloseHandler.removeCallbacks(finish)
                        finish.run()
                    }
                }
            }
        } else {
            if (waitForClose) {
                PipCameraSession.awaitPendingClose()
            }
            if (filter != null) {
                try {
                    genericStream?.getGlInterface()?.removeFilter(filter)
                } catch (e: Exception) {
                    Log.w(TAG, "Error removing camera PiP filter", e)
                }
            }
        }
    }

    private fun onCameraCloseFinished() {
        cameraClosesInFlight = (cameraClosesInFlight - 1).coerceAtLeast(0)
        if (cameraClosesInFlight > 0) return
        if (!cameraReopenWanted) {
            if (!isRunning) stopSelfIfIdle()
            return
        }
        val stream = genericStream
        if (stream == null || isStopping || !activeCameraEnabled) {
            cameraReopenWanted = false
            return
        }
        startCameraPipeline(stream, sessionGeneration)
        refreshCurrentRunningState()
    }

    private fun handleCameraRuntimeIssue(warning: String) {
        cameraReopenWanted = false
        activeCameraEnabled = false
        activeCameraWarning = warning
        closeCameraPipeline(waitForClose = false)
        refreshCurrentRunningState()
    }

    private fun refreshCurrentRunningState() {
        val current = _statusFlow.value
        if (current.state.isActive) {
            updateRunningState(current.state, current.message, current.reconnectAttempt)
        }
    }

    private fun updateCameraPipGeometry(filter: CameraPipFilterRender) {
        if (activeFrameWidth <= 0 || activeFrameHeight <= 0) return
        val rect = CaptureConfig.computeCameraPipRect(
            frameWidth = activeFrameWidth,
            frameHeight = activeFrameHeight,
            size = activeCameraSize,
            posX = activeCameraPosX,
            posY = activeCameraPosY
        )
        filter.setPipRect(rect)
    }

    private fun updateCameraDisplayRotation() {
        val filter = cameraPipFilter ?: return
        val deg = currentDisplayRotationDegrees()
        if (deg != lastDisplayRotationDeg) {
            lastDisplayRotationDeg = deg
            filter.setDisplayRotationDegrees(deg)
        }
    }

    private fun currentDisplayRotationDegrees(): Int {
        val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return 0
        return when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun updateFillCropArea() {
        val crop = fillCropFilter ?: return
        if (activeFrameWidth <= 0 || activeFrameHeight <= 0) return
        val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return
        val size = android.graphics.Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        if (size.x == lastCropDisplayWidth && size.y == lastCropDisplayHeight) return
        lastCropDisplayWidth = size.x
        lastCropDisplayHeight = size.y
        val area = CaptureConfig.fillCropAreaForSession(size.x, size.y, activeFrameWidth, activeFrameHeight)
        if (area != null) {
            crop.setCropArea(area.xPercent, area.yPercent, area.widthPercent, area.heightPercent)
        } else {
            crop.setCropArea(0f, 0f, 100f, 100f)
        }
    }

    private fun handleConnectionStarted(generation: Int) {
        mainHandler.post {
            if (generation != sessionGeneration || isStopping) return@post
            reconnectPending = false
            val text = if (reconnectAttempt > 0) {
                "Reconnecting ($reconnectAttempt/${CaptureConfig.MAX_RECONNECT_ATTEMPTS})…"
            } else if (activeMode == CaptureMode.BOTH) {
                withFallbackNotice("Recording • Connecting to YouTube…", activeFallbackNotice)
            } else {
                withFallbackNotice("Connecting to YouTube…", activeFallbackNotice)
            }
            val state = if (reconnectAttempt > 0) CaptureState.RECONNECTING else CaptureState.PREPARING
            updateRunningState(state, text, reconnectAttempt)
        }
    }

    private fun handleConnectionSuccess(generation: Int) {
        mainHandler.post {
            if (generation != sessionGeneration || isStopping) return@post
            reconnectPending = false
            reconnectAttempt = 0
            streamConnected = true
            genericStream?.getStreamClient()?.setReTries(CaptureConfig.MAX_RECONNECT_ATTEMPTS)
            if (activeAdaptiveBitrate && activeMode.includesStream) {
                bitrateAdapter.reset()
                bitrateAdapter.setMaxBitrate(activeVideoBitrateBps)
                try {
                    genericStream?.setVideoBitrateOnFly(activeVideoBitrateBps)
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to restore target bitrate on reconnect", e)
                }
            }
            val broadcastId = activeYoutubeBroadcastId
            if (broadcastId != null) {
                // YouTube is receiving video, but viewers can't see it until the broadcast starts.
                // After a reconnect it may have ended meanwhile, so ask again.
                activeBroadcastLive = false
                val wasLive = sessionStartedElapsedMs > 0L
                updateRunningState(
                    if (wasLive) CaptureState.RECONNECTING else CaptureState.PREPARING,
                    withFallbackNotice(
                        if (wasLive) "Reconnected. Checking with YouTube…"
                        else "Connected. Waiting for YouTube to start the broadcast…",
                        activeFallbackNotice
                    ),
                    0
                )
                watchUntilLive(generation, broadcastId)
            } else {
                showLive()
            }
        }
    }

    private fun showLive() {
        val destination = if (activeYoutubeBroadcastId != null) {
            "Viewers can see your screen"
        } else {
            "Sending to your stream key"
        }
        val text = if (activeMode == CaptureMode.BOTH) "$destination • Saving a copy on phone" else destination
        updateRunningState(CaptureState.LIVE, withFallbackNotice(text, activeFallbackNotice), 0)
    }

    /** Starts the broadcast if it doesn't start by itself, and waits until YouTube says it is live. */
    private fun watchUntilLive(generation: Int, broadcastId: String) {
        if (liveWatchRunning) return
        liveWatchRunning = true
        val watchId = ++liveWatchId
        val startedAt = SystemClock.elapsedRealtime()
        val shouldContinue = { generation == sessionGeneration && !isStopping && watchId == liveWatchId }
        Thread({
            var token: String? = null
            var warned = false
            var rejections = 0
            while (shouldContinue()) {
                try {
                    val current = token ?: YouTubeAuthHelper.tokenForSessionBlocking(applicationContext)
                    if (!current.isNullOrBlank()) {
                        val (progress, freshToken) = synchronized(broadcastTransitionLock) {
                            youTubeLiveApi.executeWithAuthRetry(
                                initialToken = current,
                                refreshTokenSilently = { failed ->
                                    YouTubeAuthHelper.authorizeSilentlyBlocking(applicationContext, failed)
                                }
                            ) { t -> youTubeLiveApi.advanceToLive(t, broadcastId, shouldContinue) }
                        }
                        token = freshToken
                        when (progress) {
                            LiveProgress.LIVE -> {
                                mainHandler.post { onBroadcastLive(generation, watchId) }
                                return@Thread
                            }
                            LiveProgress.ENDED -> {
                                mainHandler.post {
                                    if (shouldContinue()) failAndStop(getString(R.string.capture_error_broadcast_ended))
                                }
                                return@Thread
                            }
                            LiveProgress.WAITING -> rejections = 0
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Broadcast is not live yet", e)
                    val apiError = e as? YouTubeApiException
                    if (apiError?.reason == YouTubeErrorReason.UNAUTHORIZED) {
                        token = null
                    } else if (apiError != null && apiError.reason != YouTubeErrorReason.NETWORK) {
                        // One rejection can be a passing state; repeated ones need the user.
                        rejections++
                        if (rejections >= 2 && !warned) {
                            warned = true
                            val warning = getString(R.string.capture_warning_broadcast_rejected, apiError.message)
                            mainHandler.post { onBroadcastSlowToStart(watchId, warning) }
                        }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val slow = elapsed > LIVE_CHECK_WARN_AFTER_MS
                if (slow && !warned) {
                    warned = true
                    val warning = getString(R.string.capture_warning_broadcast_not_started)
                    mainHandler.post { onBroadcastSlowToStart(watchId, warning) }
                }
                val interval = when {
                    // Rejected changes cost API quota; back off quickly.
                    rejections > 0 -> minOf(LIVE_CHECK_MAX_INTERVAL_MS, 5_000L shl minOf(rejections, 6))
                    elapsed > LIVE_CHECK_IDLE_AFTER_MS -> LIVE_CHECK_IDLE_INTERVAL_MS
                    slow -> LIVE_CHECK_SLOW_INTERVAL_MS
                    else -> LIVE_CHECK_INTERVAL_MS
                }
                try {
                    Thread.sleep(interval)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "yt-live-watch").start()
    }

    private fun cancelLiveWatch() {
        liveWatchId++
        liveWatchRunning = false
    }

    private fun onBroadcastLive(generation: Int, watchId: Int) {
        if (generation != sessionGeneration || isStopping || watchId != liveWatchId) return
        liveWatchRunning = false
        activeBroadcastLive = true
        activeBroadcastWarning = null
        if (streamConnected) showLive()
    }

    private fun onBroadcastSlowToStart(watchId: Int, warning: String) {
        if (watchId != liveWatchId || isStopping || activeBroadcastLive) return
        activeBroadcastWarning = warning
        val current = _statusFlow.value
        updateRunningState(current.state, current.message, current.reconnectAttempt)
    }

    private fun handleNewBitrate(generation: Int, bitrate: Long) {
        // BitrateAdapter is not thread-safe; keep all access on the main thread.
        mainHandler.post {
            if (generation != sessionGeneration || isStopping || !activeAdaptiveBitrate || !activeMode.includesStream) {
                return@post
            }
            val hasCongestion = try {
                genericStream?.getStreamClient()?.hasCongestion() == true
            } catch (_: Exception) {
                false
            }
            bitrateAdapter.adaptBitrate(bitrate, hasCongestion)
        }
    }

    private fun handleConnectionFailed(generation: Int, reason: String) {
        Log.w(TAG, "Stream connection failed: $reason")
        mainHandler.post {
            if (generation != sessionGeneration || isStopping || !activeMode.includesStream) return@post
            // RootEncoder can report one drop more than once; only schedule a single retry.
            if (reconnectPending) return@post
            streamConnected = false
            // A new check starts with the next connection.
            cancelLiveWatch()
            val nextAttempt = reconnectAttempt + 1
            val delayMs = CaptureConfig.reconnectDelayMs(nextAttempt)
            val stream = genericStream
            if (delayMs != null && stream != null && stream.getStreamClient().reTry(delayMs, reason)) {
                reconnectPending = true
                reconnectAttempt = nextAttempt
                val delaySec = delayMs / 1000L
                updateRunningState(
                    state = CaptureState.RECONNECTING,
                    statusText = "Reconnecting ($nextAttempt/${CaptureConfig.MAX_RECONNECT_ATTEMPTS}) in ${delaySec}s…",
                    attempt = nextAttempt
                )
            } else if (reconnectAttempt == 0) {
                failAndStop("Stream failed: $reason")
            } else {
                failAndStop("Stream failed after $reconnectAttempt attempts: $reason")
            }
        }
    }

    private fun handleAuthError(generation: Int) {
        Log.e(TAG, "Stream authentication error")
        mainHandler.post {
            if (generation == sessionGeneration && !isStopping) {
                failAndStop("YouTube stream key rejected")
            }
        }
    }

    private fun handleDuckingCaptureIssue(issue: TtsCaptureIssue) {
        when (issue) {
            TtsCaptureIssue.TTS_IN_GAME_FEED -> {
                Log.w(TAG, "TTS audio landed in game feed (UID mismatch); ducking disabled for this session")
            }
            TtsCaptureIssue.TTS_NOT_CAPTURED, TtsCaptureIssue.TTS_UNVERIFIED -> {
                val warning = getString(
                    if (issue == TtsCaptureIssue.TTS_UNVERIFIED) {
                        R.string.capture_warning_tts_unverified
                    } else {
                        R.string.capture_warning_tts_not_captured
                    }
                )
                Log.w(TAG, warning)
                activeCaptureWarning = warning
                val current = _statusFlow.value
                val stateToEmit = if (current.state.isActive) {
                    current.state
                } else if (activeMode.includesStream) {
                    CaptureState.PREPARING
                } else {
                    CaptureState.RECORDING
                }
                val statusText = current.message.takeIf { current.state.isActive } ?: "Capture active"
                updateRunningState(stateToEmit, statusText, current.reconnectAttempt)
            }
        }
    }

    private fun scheduleOverlayCheck(generation: Int) {
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (generation != sessionGeneration || isStopping || !isRunning) return
                syncOverlayOffWarning()
                val filter = cameraPipFilter
                if (activeCameraEnabled && filter != null) {
                    val now = SystemClock.elapsedRealtime()
                    val stalledAfterFirstFrame = filter.isReceivingFrames() &&
                        filter.lastFrameElapsedMs > 0L &&
                        now - filter.lastFrameElapsedMs > 6_000L
                    val stalledBeforeFirstFrame = !filter.isReceivingFrames() &&
                        cameraOpenRequestedElapsedMs > 0L &&
                        now - cameraOpenRequestedElapsedMs > 6_000L
                    if (stalledAfterFirstFrame || stalledBeforeFirstFrame) {
                        Log.w(TAG, "Camera produced no frames for > 6s; falling back to screen-only")
                        handleCameraRuntimeIssue(getString(R.string.capture_warning_camera_error))
                    }
                }
                mainHandler.postDelayed(this, OVERLAY_CHECK_INTERVAL_MS)
            }
        }, OVERLAY_CHECK_INTERVAL_MS)
    }

    private fun syncOverlayOffWarning() {
        val overlayOff = activeMode.includesStream && !FloatingOverlayService.isRunning
        if (overlayOff == isOverlayOffWarningActive) return
        isOverlayOffWarningActive = overlayOff
        val current = _statusFlow.value
        if (current.state.isActive) {
            updateRunningState(current.state, current.message, current.reconnectAttempt)
        }
    }

    private fun effectiveWarningMessage(): String? {
        return when {
            activeBroadcastWarning != null -> activeBroadcastWarning
            isOverlayOffWarningActive -> getString(R.string.capture_warning_overlay_off_active)
            activeCaptureWarning != null -> activeCaptureWarning
            activeCameraWarning != null -> activeCameraWarning
            else -> activeMicWarning
        }
    }

    private fun updateRunningState(
        state: CaptureState,
        statusText: String,
        attempt: Int = reconnectAttempt
    ) {
        if (isStopping) return
        val warning = effectiveWarningMessage()
        if (sessionStartedElapsedMs == 0L &&
            (state == CaptureState.LIVE || state == CaptureState.RECORDING)
        ) {
            sessionStartedElapsedMs = SystemClock.elapsedRealtime()
        }
        emitStatus(
            CaptureStatus(
                state = state,
                mode = activeMode,
                message = statusText,
                reconnectAttempt = attempt,
                warningMessage = warning,
                cameraActive = activeCameraEnabled,
                cameraWarning = activeCameraWarning,
                micActive = activeMicEnabled,
                micWarning = activeMicWarning,
                micRequestId = answeredMicRequestId,
                youtubeBroadcast = activeYoutubeBroadcastId != null,
                broadcastCreatedByApp = activeBroadcastCreatedByApp,
                startedAtElapsedMs = sessionStartedElapsedMs
            )
        )
        val notificationText = if (warning != null) "$warning • $statusText" else statusText
        updateNotification(notificationText)
    }

    private fun failAndStop(reason: String) {
        stopCaptureInternal(errorMessage = reason)
    }

    private fun stopCaptureInternal(errorMessage: String?, endRequested: Boolean = false) {
        if (isStopping) return
        isStopping = true
        sessionGeneration++
        cancelLiveWatch()
        streamConnected = false
        reconnectPending = false
        mainHandler.removeCallbacksAndMessages(null)

        val broadcastIdToComplete = activeYoutubeBroadcastId
        val createdByApp = activeBroadcastCreatedByApp
        activeYoutubeBroadcastId = null
        activeBroadcastWarning = null
        sessionStartedElapsedMs = 0L
        LiveChatSession.set(null)
        activeFallbackNotice = null
        activeCaptureWarning = null
        isOverlayOffWarningActive = false

        // Don't stop the service here: a broadcast cleanup (this one or an earlier session's)
        // may still be running. stopSelfIfIdle() below stops it once everything is done.
        val savedName = cleanupResources(stopService = false)
        isRunning = false

        val finalStatus = if (!errorMessage.isNullOrBlank()) {
            CaptureStatus(
                state = CaptureState.ERROR,
                mode = null,
                message = if (savedName != null) {
                    "$errorMessage • Saved $savedName"
                } else {
                    errorMessage
                },
                savedFileName = savedName
            )
        } else {
            CaptureStatus(
                state = CaptureState.IDLE,
                mode = null,
                message = if (savedName != null) {
                    "Saved to Movies/BabaTTS/$savedName"
                } else {
                    "Ready to record or stream"
                },
                savedFileName = savedName
            )
        }
        emitStatus(finalStatus)

        if (!broadcastIdToComplete.isNullOrBlank()) {
            finishBroadcastAsync(broadcastIdToComplete, createdByApp, endRequested)
        }
        if (pendingBroadcastCleanups.get() > 0) {
            updateNotification(getString(R.string.capture_notification_finishing))
        }
        stopSelfIfIdle()
    }

    /**
     * Ends the broadcast on YouTube; see [YouTubeLiveApi.finishBroadcast]. Retries for a while;
     * the service stops itself only once every pending cleanup has finished and no new session
     * is running.
     */
    private fun finishBroadcastAsync(broadcastId: String, createdByApp: Boolean, endRequested: Boolean) {
        if (!createdByApp && !endRequested) return
        pendingBroadcastCleanups.incrementAndGet()
        try {
            stopTransitionExecutor.execute {
                try {
                    val done = finishBroadcastWithRetry(broadcastId, createdByApp, endRequested)
                    // Broadcasts the app created stop by themselves; a picked one may not.
                    if (!done && !createdByApp) mainHandler.post { onEndBroadcastFailed() }
                } finally {
                    pendingBroadcastCleanups.decrementAndGet()
                    mainHandler.post { stopSelfIfIdle() }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to schedule broadcast cleanup", e)
            pendingBroadcastCleanups.decrementAndGet()
            stopSelfIfIdle()
        }
    }

    private fun finishBroadcastWithRetry(
        broadcastId: String,
        createdByApp: Boolean,
        endRequested: Boolean
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + BROADCAST_CLEANUP_MAX_MS
        while (true) {
            try {
                val token = YouTubeAuthHelper.tokenForSessionBlocking(applicationContext)
                if (!token.isNullOrBlank()) {
                    val done = synchronized(broadcastTransitionLock) {
                        // Streaming to it again: it must not be ended any more.
                        if (broadcastId == activeYoutubeBroadcastId) return true
                        youTubeLiveApi.executeWithAuthRetry(
                            initialToken = token,
                            refreshTokenSilently = { failed ->
                                YouTubeAuthHelper.authorizeSilentlyBlocking(applicationContext, failed)
                            }
                        ) { t -> youTubeLiveApi.finishBroadcast(t, broadcastId, createdByApp, endRequested) }.first
                    }
                    if (done) return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Broadcast cleanup failed", e)
            }
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(BROADCAST_CLEANUP_RETRY_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    private fun onEndBroadcastFailed() {
        val message = getString(R.string.capture_error_end_broadcast)
        android.widget.Toast.makeText(applicationContext, message, android.widget.Toast.LENGTH_LONG).show()
        if (isRunning) return
        val saved = _statusFlow.value.savedFileName
        emitStatus(
            CaptureStatus(
                state = CaptureState.ERROR,
                message = if (saved != null) "$message • Saved $saved" else message,
                savedFileName = saved
            )
        )
    }

    private fun stopSelfIfIdle() {
        // Also waits for cameras still closing, so the next session's camera can wait for them.
        if (!isRunning && pendingBroadcastCleanups.get() == 0 && cameraClosesInFlight == 0) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun cleanupResources(stopService: Boolean): String? {
        if (displayListenerRegistered) {
            try {
                getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
            } catch (_: Exception) {
            }
            displayListenerRegistered = false
        }
        closeCameraPipeline(waitForClose = true)
        // Closes still in flight keep counting, so the next session's camera waits for them too.
        cameraReopenWanted = false
        activeCameraEnabled = false
        foregroundIncludesCamera = false
        foregroundIncludesMic = false
        activeMicEnabled = false
        activeMicWarning = null
        answeredMicRequestId = 0L
        duckingAudioSource = null
        MicAudioControls.fallbackGainListener = null
        activeCameraWarning = null
        fillCropFilter = null
        activeFrameWidth = 0
        activeFrameHeight = 0
        lastCropDisplayWidth = 0
        lastCropDisplayHeight = 0
        lastDisplayRotationDeg = -1

        var savedName: String? = null
        val stream = genericStream
        genericStream = null
        if (stream != null) {
            try {
                if (stream.isRecording) {
                    stream.stopRecord()
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaStoreTarget?.isRunning() == true) {
                    // Stopped before the first keyframe: release the muxer job and MediaMuxer too.
                    mediaStoreTarget?.stopRecord()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping record", e)
            }
            try {
                if (stream.isStreaming) {
                    stream.stopStream()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping stream", e)
            }
            try {
                stream.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing GenericStream", e)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            savedName = mediaStoreTarget?.finalizeMediaStore()
        }
        mediaStoreTarget = null

        val projection = mediaProjection
        mediaProjection = null
        if (projection != null) {
            if (projectionCallbackRegistered) {
                try {
                    projection.unregisterCallback(projectionCallback)
                } catch (_: Exception) {
                }
                projectionCallbackRegistered = false
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
            // RootEncoder keeps the projection in a static singleton; drop it so it can be GC'd.
            if (MediaProjectionHandler.mediaProjection === projection) {
                MediaProjectionHandler.mediaProjection = null
            }
        }

        releaseWakeLock()
        if (stopService) {
            stopSelfIfIdle()
        }
        return savedName
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BabaTTS:ScreenCaptureWakeLock").apply {
            setReferenceCounted(false)
            // Timeout is a safety net if cleanup is ever skipped; no stream runs this long.
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null && wl.isHeld) {
            try {
                wl.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.capture_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.capture_notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingMain = PendingIntent.getActivity(
            this,
            10,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Ending a stream is confirmed in the app; stopping a recording is immediate.
        val status = _statusFlow.value
        val streaming = isRunning && activeMode.includesStream
        val pendingStop = if (streaming) {
            PendingIntent.getActivity(
                this,
                12,
                Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_CONFIRM_END_STREAM
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this,
                11,
                Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val startedAt = status.startedAtElapsedMs.takeIf { isRunning } ?: 0L

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.baba_mascot)
            .setContentTitle(
                if (isRunning && status.state.isActive) CaptureConfig.sessionTitle(status)
                else getString(R.string.capture_notification_title)
            )
            .setShowWhen(startedAt > 0L)
            .setUsesChronometer(startedAt > 0L)
            .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - startedAt))
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setContentIntent(pendingMain)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (isStopping) return@apply
                addAction(
                    R.drawable.baba_mascot,
                    getString(if (streaming) R.string.btn_end_stream else R.string.btn_stop_recording),
                    pendingStop
                )
            }
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun startForegroundWithState(
        statusText: String,
        micEnabled: Boolean,
        micGranted: Boolean,
        cameraEnabled: Boolean = false,
        cameraGranted: Boolean = false
    ) {
        val notification = buildNotification(statusText)
        val types = CaptureConfig.computeForegroundServiceTypes(
            sdkInt = Build.VERSION.SDK_INT,
            micEnabled = micEnabled,
            micPermissionGranted = micGranted,
            cameraEnabled = cameraEnabled,
            cameraPermissionGranted = cameraGranted
        )
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
    }

    private fun updateNotification(statusText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun emitStatus(status: CaptureStatus) {
        statusSeq++
        _statusFlow.value = status
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).setPackage(packageName))
    }

    override fun onDestroy() {
        cameraCloseHandler.removeCallbacksAndMessages(null)
        // Without a session there is nothing to stop, and the last status must stay on screen.
        if (!isStopping && (isRunning || genericStream != null || mediaProjection != null)) {
            stopCaptureInternal(errorMessage = null)
        }
        stopTransitionExecutor.shutdown()
        super.onDestroy()
    }
}
