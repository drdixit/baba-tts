package com.babatts.overlay.ui

import android.Manifest
import android.accounts.Account
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import com.babatts.overlay.R
import com.babatts.overlay.capture.BroadcastPrivacy
import com.babatts.overlay.capture.CameraPipCorner
import com.babatts.overlay.capture.CameraPipSize
import com.babatts.overlay.capture.CaptureBitrate
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.CaptureMode
import com.babatts.overlay.capture.CaptureOrientation
import com.babatts.overlay.capture.CaptureQuality
import com.babatts.overlay.capture.CaptureState
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.capture.ScreenCaptureManager
import com.babatts.overlay.capture.ScreenCaptureService
import com.babatts.overlay.capture.StreamTargetResult
import com.babatts.overlay.capture.TtsStreamAudioBus
import com.babatts.overlay.capture.youtube.YouTubeApiException
import com.babatts.overlay.capture.youtube.YouTubeErrorReason
import com.babatts.overlay.capture.youtube.YouTubeAuthHelper
import com.babatts.overlay.capture.youtube.YouTubeLiveApi
import com.babatts.overlay.databinding.ActivityMainBinding
import com.babatts.overlay.service.FloatingOverlayService
import com.babatts.overlay.tts.AzureTtsClient
import com.babatts.overlay.tts.BabaSpeechEngine
import com.babatts.overlay.youtube.YouTubeChatPoller
import com.babatts.overlay.youtube.YouTubeMessageParser
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.material.card.MaterialCardView
import com.google.android.material.slider.Slider
import okhttp3.Call
import okhttp3.OkHttpClient
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val STATE_PENDING_CAPTURE_AFTER_MIC = "state_pending_capture_after_mic"
        private const val STATE_PENDING_MIC_FROM_TOGGLE = "state_pending_mic_from_toggle"
        private const val STATE_PENDING_CAPTURE_AFTER_NOTIF = "state_pending_capture_after_notif"
        private const val STATE_CAPTURE_IN_FLIGHT = "state_capture_in_flight"
        private const val STATE_CAPTURE_LAUNCH_SEQ = "state_capture_launch_seq"
        private const val STATE_PROCESS_TOKEN = "state_process_token"
        private const val STATE_YT_AUTH_PURPOSE = "state_yt_auth_purpose"
        private const val STATE_YT_AUTH_IN_FLIGHT = "state_yt_auth_in_flight"
        private const val STATE_YT_PREPARING = "state_yt_preparing"
        private const val STATE_YT_AWAITING_LAUNCHER = "state_yt_awaiting_launcher"
        private const val STATE_YT_PENDING_URL = "state_yt_pending_url"
        private const val STATE_YT_PENDING_BROADCAST = "state_yt_pending_broadcast"
        private const val STATE_AUDIO_PERM_NEEDS_SETTINGS = "state_audio_perm_needs_settings"
        private const val STATE_CAPTURE_OVERLAY_OFF_WARNING = "state_capture_overlay_off_warning"
        private const val STATE_CAPTURE_PREP_ERROR = "state_capture_prep_error"
        private const val STATE_ACTIVE_TAB = "state_active_tab"
        private const val STATE_CAPTURE_ADVANCED_EXPANDED = "state_capture_advanced_expanded"
        private const val STATE_PREVIEW_THEME_INDEX = "state_preview_theme_index"
        private const val STATE_AZURE_CONFIG_EXPANDED = "state_azure_config_expanded"

        private const val TAB_GO_LIVE = 0
        private const val TAB_VOICE = 1
        private const val TAB_OVERLAY = 2

        /** Differs after process death, so a start request saved by a dead process is not restored. */
        private val PROCESS_TOKEN: String = java.util.UUID.randomUUID().toString()

        internal fun formatAzureSummary(
            region: String,
            fallbackVoice: String,
            key: String,
            randomEnabled: Boolean,
            selectedPoolVoices: List<String>
        ): String {
            val cleanRegion = region.trim().ifEmpty { AzureTtsClient.DEFAULT_REGION }
            val cleanFallback = fallbackVoice.trim().ifEmpty { AzureTtsClient.DEFAULT_VOICE }
            val cleanPool = AzureTtsClient.sanitizeVoiceList(selectedPoolVoices)
            val keyState = if (key.isNotBlank()) "Key OK" else "No key"
            val voiceDesc = when {
                !randomEnabled -> cleanFallback
                cleanPool.isEmpty() -> "$cleanFallback (fallback)"
                cleanPool.size == 1 -> cleanPool[0]
                else -> "${cleanPool.size} random voices"
            }
            return "$cleanRegion • $voiceDesc • $keyState"
        }
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private val mainHandler = Handler(Looper.getMainLooper())
    /**
     * Posts results of YouTube API work. Unlike [mainHandler], onDestroy() never clears it, so a
     * broadcast created while the activity was closing still reaches the code that deletes it.
     */
    private val ytResultHandler = Handler(Looper.getMainLooper())

    private var previewGlassDrawable: DualKawaseGlassDrawable? = null
    private var previewThemeIndex: Int = 0
    private var askedNotificationPermission = false
    private var isUpdatingYouTubeUi = false
    private var isUpdatingVoiceUi = false
    private var isUpdatingCaptureUi = false
    private var isSliderTracking = false
    private var isUpdatingBottomNav = false
    private var activeTabIndex = TAB_GO_LIVE
    private var isCaptureAdvancedExpanded = false
    private var isAzureConfigExpanded = false
    private var lastImeVisible = false
    private var isYoutubeReceiverRegistered = false
    private var isCaptureReceiverRegistered = false
    private var pendingCaptureStartAfterMic = false
    private var pendingAudioPermFromMicToggle = false
    private var pendingCaptureFlowAfterNotification = false
    private var cameraPosX = CaptureConfig.DEFAULT_CAMERA_POS_X
    private var cameraPosY = CaptureConfig.DEFAULT_CAMERA_POS_Y
    private var lastLiveCameraUpdateMs = 0L
    private var cameraHasFrontHardware = false
    private var pendingLiveCameraSeq = -1L
    /** True from Start tap until the capture service reports a state (or the flow is cancelled). */
    private var captureLaunchInFlight = false
    /** [ScreenCaptureService.statusSeq] when the service was started; -1 while permissions are pending. */
    private var captureLaunchSeq = -1L

    private val lookupExecutor = Executors.newSingleThreadExecutor()
    private val youtubeApiExecutor = Executors.newSingleThreadExecutor()
    private val youTubeLiveApi = YouTubeLiveApi()
    private val lookupClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val lookupSeq = AtomicLong(0L)
    private val activeLookupCall = AtomicReference<Call?>(null)
    @Volatile
    private var isResolvingChannelStandalone = false
    @Volatile
    private var standaloneLookupError: Pair<String, String>? = null

    private enum class YtAuthPurpose { SIGN_IN, START_CAPTURE }

    // In-memory only: never persisted to disk.
    @Volatile
    private var ytAccessToken: String? = null
    @Volatile
    private var ytAccount: Account? = null
    private var ytAuthInFlight = false
    private var ytAuthPendingPurpose = YtAuthPurpose.SIGN_IN
    private var ytAuthErrorMessage: String? = null
    private var preparingYoutubeBroadcast = false
    private var capturePrepErrorMessage: String? = null
    private var captureOverlayOffWarning: String? = null
    private var audioPermissionNeedsSettings = false
    private var pendingYoutubeStreamUrl: String? = null
    private var pendingYoutubeBroadcastId: String? = null
    /** True while Google consent or the screen-share prompt (YouTube flow) is on screen. */
    private var ytAwaitingLauncher = false
    /** Set once a Start attempt has fallen back to re-authorization, so a 401 can't loop. */
    private var ytReauthAttempted = false

    private val youtubeStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (FloatingOverlayService.isRunning) {
                captureOverlayOffWarning = null
            }
            updateOverlayServiceStatus()
            updateYouTubeStatusUi()
            updateCaptureStatusUi()
        }
    }

    private val captureStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // The service has reported a state, so the start request is no longer in flight.
            captureLaunchInFlight = false
            val status = ScreenCaptureService.statusFlow.value
            if (!ScreenCaptureService.isRunning && !status.state.isActive) {
                captureOverlayOffWarning = null
                pendingLiveCameraSeq = -1L
            } else if (pendingLiveCameraSeq >= 0L &&
                ScreenCaptureService.statusSeq > pendingLiveCameraSeq &&
                (status.cameraActive || !status.cameraWarning.isNullOrBlank())
            ) {
                pendingLiveCameraSeq = -1L
            }
            updateCaptureStatusUi()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Service works regardless; notification shows if granted */ }

    /** Notification permission asked as the first step of the capture flow, so the Stop action shows. */
    private val captureNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (pendingCaptureFlowAfterNotification) {
            pendingCaptureFlowAfterNotification = false
            continueCaptureFlowAfterNotification()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (pendingAudioPermFromMicToggle || !granted) {
            isUpdatingCaptureUi = true
            binding.switchCaptureMic.isChecked =
                if (pendingAudioPermFromMicToggle) granted else granted && binding.switchCaptureMic.isChecked
            isUpdatingCaptureUi = false
            if (pendingAudioPermFromMicToggle) {
                ScreenCaptureManager.saveMicEnabled(this, granted)
            } else if (!granted) {
                ScreenCaptureManager.saveMicEnabled(this, false)
            }
        }
        val wasFromStartCapture = pendingCaptureStartAfterMic
        pendingAudioPermFromMicToggle = false
        pendingCaptureStartAfterMic = false

        if (granted) {
            audioPermissionNeedsSettings = false
            if (capturePrepErrorMessage == getString(R.string.capture_error_audio_permission)) {
                capturePrepErrorMessage = null
            }
            if (wasFromStartCapture) {
                launchCaptureProjectionPrompt()
            } else {
                updateCaptureStatusUi()
            }
        } else {
            val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.RECORD_AUDIO
            )
            audioPermissionNeedsSettings = !canAskAgain
            if (wasFromStartCapture) {
                captureLaunchInFlight = false
                preparingYoutubeBroadcast = false
                captureOverlayOffWarning = null
            }
            if (wasFromStartCapture || audioPermissionNeedsSettings) {
                capturePrepErrorMessage = getString(R.string.capture_error_audio_permission)
            }
            Toast.makeText(
                this,
                R.string.capture_error_audio_permission,
                Toast.LENGTH_LONG
            ).show()
            updateCaptureStatusUi()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val hasHardware = ScreenCaptureManager.peekFrontCameraAvailable(this)
        cameraHasFrontHardware = hasHardware
        val enabled = granted && hasHardware
        isUpdatingCaptureUi = true
        binding.switchCaptureCamera.isChecked = enabled
        isUpdatingCaptureUi = false
        ScreenCaptureManager.saveCameraEnabled(this, enabled)
        syncCameraStageUi(hasHardware)
        val isActiveCapture = ScreenCaptureService.isRunning || ScreenCaptureService.statusFlow.value.state.isActive
        if (!granted) {
            Toast.makeText(
                this,
                if (isActiveCapture) R.string.capture_warning_camera_permission
                else R.string.toast_camera_permission_needed,
                Toast.LENGTH_LONG
            ).show()
        } else if (!hasHardware) {
            Toast.makeText(
                this,
                R.string.capture_warning_no_front_camera,
                Toast.LENGTH_LONG
            ).show()
        }
        dispatchLiveCameraConfigIfActive()
        updateCaptureStatusUi()
    }

    private val ytAuthResolutionLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        ytAwaitingLauncher = false
        if (result.resultCode != RESULT_OK && result.data == null) {
            handleYouTubeAuthFailure("Google sign-in was cancelled")
            return@registerForActivityResult
        }
        try {
            val authResult = Identity.getAuthorizationClient(this)
                .getAuthorizationResultFromIntent(result.data)
            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                handleYouTubeAuthFailure("Google sign-in did not return an access token.")
                return@registerForActivityResult
            }
            ytAccessToken = token
            ytAccount = authResult.toGoogleSignInAccount()?.account
            onYouTubeAccessTokenAcquired(token, fromResolution = true)
        } catch (e: ApiException) {
            handleYouTubeAuthFailure(YouTubeAuthHelper.mapAuthFailureMessage(e))
        } catch (e: Exception) {
            handleYouTubeAuthFailure(YouTubeAuthHelper.mapAuthFailureMessage(e))
        }
    }

    private val captureProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        ytAwaitingLauncher = false
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            if (!ScreenCaptureManager.hasMicPermission(this)) {
                discardPreparedBroadcast(pendingYoutubeBroadcastId)
                pendingYoutubeStreamUrl = null
                pendingYoutubeBroadcastId = null
                preparingYoutubeBroadcast = false
                captureLaunchInFlight = false
                captureOverlayOffWarning = null
                capturePrepErrorMessage = getString(R.string.capture_error_audio_permission)
                val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                    this,
                    Manifest.permission.RECORD_AUDIO
                )
                audioPermissionNeedsSettings = !canAskAgain
                Toast.makeText(this, R.string.capture_error_audio_permission, Toast.LENGTH_LONG).show()
                updateCaptureStatusUi()
                return@registerForActivityResult
            }
            val mode = getSelectedCaptureMode()
            val micEnabled = binding.switchCaptureMic.isChecked && ScreenCaptureManager.hasMicPermission(this)
            var youtubeBroadcastId: String? = null
            val streamUrl = if (mode.includesStream) {
                if (ScreenCaptureManager.isYouTubeSignedIn(this)) {
                    val preparedUrl = pendingYoutubeStreamUrl
                    youtubeBroadcastId = pendingYoutubeBroadcastId
                    pendingYoutubeStreamUrl = null
                    pendingYoutubeBroadcastId = null
                    if (preparedUrl.isNullOrBlank() || youtubeBroadcastId.isNullOrBlank()) {
                        captureLaunchInFlight = false
                        preparingYoutubeBroadcast = false
                        capturePrepErrorMessage = "YouTube broadcast details expired. Tap Start Capture again."
                        updateCaptureStatusUi()
                        return@registerForActivityResult
                    }
                    preparedUrl
                } else {
                    when (val resolved = CaptureConfig.resolveStreamTarget(binding.editCaptureStreamKey.text?.toString().orEmpty())) {
                        is StreamTargetResult.Valid -> resolved.rtmpUrl
                        is StreamTargetResult.Invalid -> {
                            captureLaunchInFlight = false
                            updateCaptureStatusUi()
                            showCaptureStreamKeyError(resolved.reason)
                            return@registerForActivityResult
                        }
                    }
                }
            } else {
                ""
            }
            preparingYoutubeBroadcast = false
            val cameraAllowed = binding.switchCaptureCamera.isChecked &&
                ScreenCaptureManager.hasCameraPermission(this) &&
                ScreenCaptureManager.peekFrontCameraAvailable(this)
            val started = ScreenCaptureManager.startCapture(
                context = this,
                resultCode = result.resultCode,
                resultData = data,
                mode = mode,
                micEnabled = micEnabled,
                streamUrl = streamUrl,
                frameFit = getSelectedFrameFit(),
                orientation = getSelectedCaptureOrientation(),
                quality = getSelectedCaptureQuality(),
                bitrate = getSelectedCaptureBitrate(),
                duckingEnabled = binding.switchCaptureDucking.isChecked,
                youtubeBroadcastId = youtubeBroadcastId,
                cameraEnabled = cameraAllowed,
                cameraSize = getSelectedCameraSize(),
                cameraPosX = cameraPosX,
                cameraPosY = cameraPosY,
                cameraMirror = binding.switchCameraMirror.isChecked
            )
            if (!started) discardPreparedBroadcast(youtubeBroadcastId)
            // Stay "in flight" until the service broadcasts its first status.
            captureLaunchInFlight = started
            captureLaunchSeq = if (started) ScreenCaptureService.statusSeq else -1L
            updateCaptureStatusUi()
        } else {
            // Screen share was cancelled: remove the broadcast we created so it doesn't linger
            // on the channel as an unused "upcoming" stream.
            discardPreparedBroadcast(pendingYoutubeBroadcastId)
            pendingYoutubeStreamUrl = null
            pendingYoutubeBroadcastId = null
            preparingYoutubeBroadcast = false
            captureLaunchInFlight = false
            captureOverlayOffWarning = null
            updateCaptureStatusUi()
            Toast.makeText(this, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Restores the YouTube sign-in / Go Live flow after activity recreation in the same process.
     * A pending Google consent or screen-share launcher still delivers its result to this
     * activity, so that state is kept. Work that ran on the old activity's executor or Task
     * listener is gone; in that case reset the flow so Start is usable again (the old activity
     * deletes any broadcast it finished creating).
     */
    private fun restoreYouTubeFlowState(state: Bundle) {
        ytAuthPendingPurpose = state.getString(STATE_YT_AUTH_PURPOSE)
            ?.let { name -> YtAuthPurpose.entries.firstOrNull { it.name == name } }
            ?: YtAuthPurpose.SIGN_IN
        ytAuthInFlight = state.getBoolean(STATE_YT_AUTH_IN_FLIGHT, false)
        preparingYoutubeBroadcast = state.getBoolean(STATE_YT_PREPARING, false)
        ytAwaitingLauncher = state.getBoolean(STATE_YT_AWAITING_LAUNCHER, false)
        pendingYoutubeStreamUrl = state.getString(STATE_YT_PENDING_URL)
        pendingYoutubeBroadcastId = state.getString(STATE_YT_PENDING_BROADCAST)
        // A pending notification/mic permission prompt continues the flow when it returns, so the
        // flow is not interrupted in that case either.
        val permissionPromptPending = pendingCaptureFlowAfterNotification || pendingCaptureStartAfterMic
        if ((ytAuthInFlight || preparingYoutubeBroadcast) && !ytAwaitingLauncher && !permissionPromptPending) {
            val wasStartingCapture = preparingYoutubeBroadcast ||
                ytAuthPendingPurpose == YtAuthPurpose.START_CAPTURE
            ytAuthInFlight = false
            preparingYoutubeBroadcast = false
            if (wasStartingCapture && captureLaunchSeq < 0) {
                captureLaunchInFlight = false
                capturePrepErrorMessage = "YouTube setup was interrupted. Tap Start Capture again."
            }
        }
    }

    /** Best-effort delete of a prepared broadcast that will never be streamed to. */
    private fun discardPreparedBroadcast(broadcastId: String?) {
        if (broadcastId.isNullOrBlank()) return
        deleteBroadcastDetached(applicationContext, broadcastId, ytAccessToken)
    }

    /**
     * Deletes a broadcast on a short-lived background thread that doesn't depend on this
     * activity, so it still runs if the activity is finishing. Uses [knownToken] if present,
     * otherwise asks Google for one silently.
     */
    private fun deleteBroadcastDetached(appContext: Context, broadcastId: String, knownToken: String? = null) {
        val api = youTubeLiveApi
        Thread({
            try {
                val token = knownToken ?: YouTubeAuthHelper.authorizeSilentlyBlocking(appContext)
                if (!token.isNullOrBlank()) {
                    api.executeWithAuthRetry(
                        initialToken = token,
                        refreshTokenSilently = { failed ->
                            YouTubeAuthHelper.authorizeSilentlyBlocking(appContext, failed)
                        }
                    ) { t -> api.deleteBroadcast(t, broadcastId) }
                }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "Unable to delete unused YouTube broadcast", e)
            }
        }, "yt-broadcast-cleanup").start()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PENDING_CAPTURE_AFTER_MIC, pendingCaptureStartAfterMic)
        outState.putBoolean(STATE_PENDING_MIC_FROM_TOGGLE, pendingAudioPermFromMicToggle)
        outState.putBoolean(STATE_PENDING_CAPTURE_AFTER_NOTIF, pendingCaptureFlowAfterNotification)
        outState.putBoolean(STATE_CAPTURE_IN_FLIGHT, captureLaunchInFlight)
        outState.putLong(STATE_CAPTURE_LAUNCH_SEQ, captureLaunchSeq)
        outState.putString(STATE_PROCESS_TOKEN, PROCESS_TOKEN)
        outState.putString(STATE_YT_AUTH_PURPOSE, ytAuthPendingPurpose.name)
        outState.putBoolean(STATE_YT_AUTH_IN_FLIGHT, ytAuthInFlight)
        outState.putBoolean(STATE_YT_PREPARING, preparingYoutubeBroadcast)
        outState.putBoolean(STATE_YT_AWAITING_LAUNCHER, ytAwaitingLauncher)
        outState.putString(STATE_YT_PENDING_URL, pendingYoutubeStreamUrl)
        outState.putString(STATE_YT_PENDING_BROADCAST, pendingYoutubeBroadcastId)
        outState.putBoolean(STATE_AUDIO_PERM_NEEDS_SETTINGS, audioPermissionNeedsSettings)
        outState.putString(STATE_CAPTURE_OVERLAY_OFF_WARNING, captureOverlayOffWarning)
        outState.putString(STATE_CAPTURE_PREP_ERROR, capturePrepErrorMessage)
        outState.putInt(STATE_ACTIVE_TAB, activeTabIndex)
        outState.putBoolean(STATE_CAPTURE_ADVANCED_EXPANDED, isCaptureAdvancedExpanded)
        outState.putInt(STATE_PREVIEW_THEME_INDEX, previewThemeIndex)
        outState.putBoolean(STATE_AZURE_CONFIG_EXPANDED, isAzureConfigExpanded)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Enforce Light Mode strictly across the app controller
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)

        super.onCreate(savedInstanceState)
        savedInstanceState?.let {
            activeTabIndex = it.getInt(STATE_ACTIVE_TAB, TAB_GO_LIVE).coerceIn(TAB_GO_LIVE, TAB_OVERLAY)
            isCaptureAdvancedExpanded = it.getBoolean(STATE_CAPTURE_ADVANCED_EXPANDED, false)
            previewThemeIndex = it.getInt(STATE_PREVIEW_THEME_INDEX, 0)
            isAzureConfigExpanded = it.getBoolean(STATE_AZURE_CONFIG_EXPANDED, false)
            pendingCaptureStartAfterMic = it.getBoolean(STATE_PENDING_CAPTURE_AFTER_MIC, false)
            pendingAudioPermFromMicToggle = it.getBoolean(STATE_PENDING_MIC_FROM_TOGGLE, false)
            pendingCaptureFlowAfterNotification = it.getBoolean(STATE_PENDING_CAPTURE_AFTER_NOTIF, false)
            captureLaunchInFlight = it.getBoolean(STATE_CAPTURE_IN_FLIGHT, false)
            captureLaunchSeq = it.getLong(STATE_CAPTURE_LAUNCH_SEQ, -1L)
            audioPermissionNeedsSettings = it.getBoolean(STATE_AUDIO_PERM_NEEDS_SETTINGS, false)
            captureOverlayOffWarning = it.getString(STATE_CAPTURE_OVERLAY_OFF_WARNING)
            capturePrepErrorMessage = it.getString(STATE_CAPTURE_PREP_ERROR)
            if (it.getString(STATE_PROCESS_TOKEN) != PROCESS_TOKEN) {
                // New process: ScreenCaptureService is START_NOT_STICKY, so nothing is in flight.
                captureLaunchInFlight = false
                captureLaunchSeq = -1L
                pendingCaptureFlowAfterNotification = false
                pendingCaptureStartAfterMic = false
                pendingAudioPermFromMicToggle = false
                captureOverlayOffWarning = null
                // A broadcast prepared before the process died will never be used; delete it so
                // it doesn't sit on the channel as an "upcoming" stream.
                it.getString(STATE_YT_PENDING_BROADCAST)?.takeIf { id -> id.isNotBlank() }?.let { id ->
                    deleteBroadcastDetached(applicationContext, id)
                }
            } else {
                restoreYouTubeFlowState(it)
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyMascotCornerClip()
        applyEdgeToEdgeInsets()
        updateOverlayPreviewPlacement(resources.configuration)
        prefs = getSharedPreferences(FloatingOverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        migrateLegacySettingsIfNeeded()

        setupLivePreviewCard()
        loadSavedConfig()
        setupListeners()
        setupBottomNavigation()
        applyCaptureAdvancedVisibility()
        applyAzureConfigVisibility()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateOverlayPreviewPlacement(newConfig)
    }

    override fun onStart() {
        super.onStart()
        if (!isYoutubeReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                youtubeStatusReceiver,
                IntentFilter(FloatingOverlayService.ACTION_YOUTUBE_STATUS_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isYoutubeReceiverRegistered = true
        }
        if (!isCaptureReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                captureStatusReceiver,
                IntentFilter(ScreenCaptureService.ACTION_STATUS_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isCaptureReceiverRegistered = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (ScreenCaptureManager.hasMicPermission(this)) {
            audioPermissionNeedsSettings = false
            if (capturePrepErrorMessage == getString(R.string.capture_error_audio_permission)) {
                capturePrepErrorMessage = null
            }
        }
        val captureIdle = !ScreenCaptureService.isRunning &&
            !ScreenCaptureService.statusFlow.value.state.isActive &&
            !captureLaunchInFlight
        if (captureIdle &&
            binding.switchCaptureCamera.isChecked &&
            !ScreenCaptureManager.hasCameraPermission(this)
        ) {
            isUpdatingCaptureUi = true
            binding.switchCaptureCamera.isChecked = false
            isUpdatingCaptureUi = false
            ScreenCaptureManager.saveCameraEnabled(this, false)
        }
        if (FloatingOverlayService.isRunning) {
            captureOverlayOffWarning = null
        }
        updatePermissionStatus()
        updateOverlayServiceStatus()
        updateYouTubeStatusUi()
        updateCaptureStatusUi()
    }

    override fun onStop() {
        if (isYoutubeReceiverRegistered) {
            unregisterReceiver(youtubeStatusReceiver)
            isYoutubeReceiverRegistered = false
        }
        if (isCaptureReceiverRegistered) {
            unregisterReceiver(captureStatusReceiver)
            isCaptureReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        lookupSeq.incrementAndGet()
        activeLookupCall.getAndSet(null)?.cancel()
        lookupExecutor.shutdownNow()
        // shutdown(), not shutdownNow(): let an in-flight request finish so its result handler
        // can clean up (e.g. delete a broadcast created after the activity went away).
        youtubeApiExecutor.shutdown()
        lookupClient.dispatcher.cancelAll()
        lookupClient.connectionPool.evictAll()
        lookupClient.dispatcher.executorService.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
        binding.previewOverlayPill.background = null
        previewGlassDrawable?.callback = null
        previewGlassDrawable = null
    }

    private fun applyMascotCornerClip() {
        val radiusPx = dpToPx(9).toFloat()
        binding.imgMascot.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
                }
            }
            clipToOutline = true
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val headerBaseH = dpToPx(16)
        val headerBaseV = dpToPx(10)

        // Override Material's internal BottomNavigationView inset listener so padding is consistent.
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { nav, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            nav.setPadding(0, 0, 0, sysBars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { root, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())

            // Keep top & horizontal cutouts on the header/root; bottomNav handles nav-bar inset.
            root.setPadding(sysBars.left, 0, sysBars.right, 0)
            binding.topHeaderBar.setPaddingRelative(
                headerBaseH,
                headerBaseV + sysBars.top,
                headerBaseH,
                headerBaseV
            )

            // Hide BottomNavigationView while the soft keyboard is open so inputs stay visible.
            val wasGone = binding.bottomNav.visibility != View.VISIBLE
            binding.bottomNav.visibility = if (imeVisible) View.GONE else View.VISIBLE
            binding.bottomNavDivider.visibility = if (imeVisible) View.GONE else View.VISIBLE
            binding.tabFlipper.setPadding(0, 0, 0, if (imeVisible) imeInsets.bottom else 0)
            if (!imeVisible && wasGone) {
                ViewCompat.requestApplyInsets(binding.bottomNav)
            }
            if (imeVisible && !lastImeVisible) {
                scrollFocusedInputIntoView()
            }
            lastImeVisible = imeVisible
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun updateOverlayPreviewPlacement(config: Configuration) {
        val pinPreview = config.orientation != Configuration.ORIENTATION_LANDSCAPE &&
            config.screenHeightDp >= 600 &&
            !isInMultiWindowMode
        val card = binding.cardPreviewStage
        val targetParent: ViewGroup = if (pinPreview) {
            binding.overlayPreviewPinnedSlot
        } else {
            binding.contentTabOverlay
        }
        if (card.parent !== targetParent) {
            (card.parent as? ViewGroup)?.removeView(card)
            val lp = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = if (pinPreview) 0 else dpToPx(12)
            }
            targetParent.addView(card, 0, lp)
        }
        binding.overlayPreviewPinnedSlot.visibility = if (pinPreview) View.VISIBLE else View.GONE
        binding.contentTabOverlay.setPaddingRelative(
            dpToPx(16),
            if (pinPreview) dpToPx(4) else dpToPx(14),
            dpToPx(16),
            dpToPx(20)
        )
    }

    private fun activeTabScrollView(): ScrollView? {
        return when (activeTabIndex) {
            TAB_GO_LIVE -> binding.scrollTabLive
            TAB_VOICE -> binding.scrollTabVoice
            else -> binding.scrollTabOverlay
        }
    }

    private fun scrollViewIntoScrollContainer(scrollView: ScrollView, target: View) {
        scrollView.post {
            if (isFinishing || isDestroyed) return@post
            val rect = android.graphics.Rect()
            target.getDrawingRect(rect)
            try {
                scrollView.offsetDescendantRectToMyCoords(target, rect)
            } catch (_: IllegalArgumentException) {
                return@post
            }
            val desiredTop = (rect.top - dpToPx(16)).coerceAtLeast(0)
            val visibleBottom = scrollView.scrollY + scrollView.height - dpToPx(16)
            if (rect.bottom > visibleBottom || rect.top < scrollView.scrollY) {
                scrollView.smoothScrollTo(0, desiredTop)
            }
        }
    }

    private fun scrollFocusedInputIntoView() {
        val focused = currentFocus ?: return
        val scrollView = activeTabScrollView() ?: return
        val scrollTarget = when (focused.id) {
            R.id.edit_yt_channel_id -> binding.inputLayoutYtChannel
            R.id.edit_capture_broadcast_title -> binding.inputLayoutCaptureBroadcastTitle
            R.id.edit_capture_stream_key -> binding.inputLayoutCaptureStreamKey
            R.id.edit_azure_key -> binding.btnSaveConfig
            R.id.edit_custom_text -> binding.inputLayoutCustomText
            else -> focused
        }
        scrollViewIntoScrollContainer(scrollView, scrollTarget)
    }

    private fun showCaptureStreamKeyError(reason: String) {
        selectTab(TAB_GO_LIVE)
        binding.inputLayoutCaptureStreamKey.error = reason
        binding.editCaptureStreamKey.requestFocus()
        scrollViewIntoScrollContainer(binding.scrollTabLive, binding.inputLayoutCaptureStreamKey)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (isUpdatingBottomNav) return@setOnItemSelectedListener true
            val index = when (item.itemId) {
                R.id.nav_voice -> TAB_VOICE
                R.id.nav_overlay -> TAB_OVERLAY
                else -> TAB_GO_LIVE
            }
            selectTab(index)
            true
        }
        selectTab(activeTabIndex)
    }

    private fun selectTab(index: Int) {
        val target = index.coerceIn(TAB_GO_LIVE, TAB_OVERLAY)
        activeTabIndex = target
        if (binding.tabFlipper.displayedChild != target) {
            binding.tabFlipper.displayedChild = target
        }
        val targetMenuId = when (target) {
            TAB_VOICE -> R.id.nav_voice
            TAB_OVERLAY -> R.id.nav_overlay
            else -> R.id.nav_live
        }
        if (binding.bottomNav.selectedItemId != targetMenuId) {
            isUpdatingBottomNav = true
            binding.bottomNav.selectedItemId = targetMenuId
            isUpdatingBottomNav = false
        }
    }

    private fun applyCaptureAdvancedVisibility() {
        binding.captureAdvancedContainer.visibility =
            if (isCaptureAdvancedExpanded) View.VISIBLE else View.GONE
        binding.iconCaptureAdvancedChevron.rotation =
            if (isCaptureAdvancedExpanded) 180f else 0f
        ViewCompat.setStateDescription(
            binding.rowCaptureAdvancedToggle,
            getString(if (isCaptureAdvancedExpanded) R.string.cd_state_expanded else R.string.cd_state_collapsed)
        )
    }

    private fun applyAzureConfigVisibility() {
        binding.azureConfigContainer.visibility =
            if (isAzureConfigExpanded) View.VISIBLE else View.GONE
        binding.btnToggleAzureDetails.text = getString(
            if (isAzureConfigExpanded) R.string.btn_hide_azure else R.string.btn_configure_azure
        )
        ViewCompat.setStateDescription(
            binding.btnToggleAzureDetails,
            getString(if (isAzureConfigExpanded) R.string.cd_state_expanded else R.string.cd_state_collapsed)
        )
    }

    private fun updateCaptureAdvancedSummary() {
        binding.textCaptureAdvancedSummary.text = CaptureConfig.formatCaptureAdvancedSummary(
            orientation = getSelectedCaptureOrientation(),
            quality = getSelectedCaptureQuality(),
            bitrate = getSelectedCaptureBitrate(),
            fit = getSelectedFrameFit(),
            micEnabled = binding.switchCaptureMic.isChecked,
            duckingEnabled = binding.switchCaptureDucking.isChecked
        )
    }

    private fun updateCaptureBitrateUi() {
        val quality = getSelectedCaptureQuality()
        val bitrate = getSelectedCaptureBitrate()
        val mode = getSelectedCaptureMode()
        val effectiveMbps = CaptureConfig.formatBitrateMbps(bitrate.effectiveBps(quality))
        binding.textCaptureBitrateValue.text = CaptureConfig.formatBitrateBadge(bitrate, quality)
        binding.textCaptureBitrateHelper.text = when {
            !bitrate.isAdaptive -> getString(R.string.helper_capture_bitrate_fixed, effectiveMbps)
            mode == CaptureMode.RECORD ->
                getString(R.string.helper_capture_bitrate_auto_record, effectiveMbps, quality.shortName)
            else ->
                getString(R.string.helper_capture_bitrate_auto, effectiveMbps, quality.shortName)
        }
    }

    private fun updateHeaderSubtitle() {
        val hud = if (FloatingOverlayService.isRunning) "HUD Live" else "HUD Off"
        val capture = if (!ScreenCaptureManager.isSupportedApi()) {
            getString(R.string.capture_pill_unsupported)
        } else {
            val status = ScreenCaptureService.statusFlow.value
            val serviceActive = ScreenCaptureService.isRunning || status.state.isActive
            when {
                captureLaunchInFlight && !serviceActive -> getString(R.string.capture_pill_preparing)
                status.state == CaptureState.LIVE -> getString(R.string.capture_pill_live)
                status.state == CaptureState.RECORDING -> "Rec Active"
                status.state == CaptureState.PREPARING -> getString(R.string.capture_pill_preparing)
                status.state == CaptureState.RECONNECTING -> getString(R.string.capture_pill_reconnecting)
                !serviceActive && status.state == CaptureState.ERROR -> "Capture Error"
                else -> "Stream Off"
            }
        }
        binding.textHeaderSubtitle.text = "$hud · $capture"
    }

    private fun migrateLegacySettingsIfNeeded() {
        val legacy = getSharedPreferences("baba_settings_prefs", Context.MODE_PRIVATE)
        if (legacy.all.isEmpty()) return
        if (prefs.contains(FloatingOverlayService.PREF_FONT_SIZE) ||
            prefs.contains(FloatingOverlayService.PREF_ENGINE)
        ) {
            // Already migrated by an older version that left the file (plaintext Azure key).
            legacy.edit().clear().apply()
            return
        }
        val editor = prefs.edit()
        legacy.getString("engine", null)?.let { editor.putString(FloatingOverlayService.PREF_ENGINE, it) }
        legacy.getString("azure_region", null)?.let { editor.putString(FloatingOverlayService.PREF_AZURE_REGION, it) }
        legacy.getString("azure_voice", null)?.let { editor.putString(FloatingOverlayService.PREF_AZURE_VOICE, it) }
        legacy.getString("azure_key", null)?.let { editor.putString(FloatingOverlayService.PREF_AZURE_KEY, it) }
        legacy.getString("font_size", null)?.let { editor.putString(FloatingOverlayService.PREF_FONT_SIZE, it) }
        legacy.getString("font_style", null)?.let { editor.putString(FloatingOverlayService.PREF_FONT_STYLE, it) }
        editor.apply()
        // The old file holds the Azure key in plain text and isn't excluded from backup.
        legacy.edit().clear().apply()
    }

    private fun setupLivePreviewCard() {
        val cornerRadiusPx = dpToPx(12).toFloat()
        val glass = DualKawaseGlassDrawable(cornerRadiusPx)
        previewGlassDrawable = glass
        binding.previewOverlayPill.apply {
            background = glass
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(target: View, outline: Outline) {
                    outline.setRoundRect(0, 0, target.width, target.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }
        applyPreviewTheme(previewThemeIndex)
    }

    private fun applyPreviewTheme(index: Int) {
        val themes = DualKawaseGlassDrawable.CHAT_THEMES
        previewThemeIndex = ((index % themes.size) + themes.size) % themes.size
        val theme = themes[previewThemeIndex]
        previewGlassDrawable?.setTheme(theme)

        val sample = getString(R.string.preview_message)
        val word = "Watch"
        val start = sample.indexOf(word)
        if (start >= 0) {
            binding.previewSubtitles.setHighlightRange(start, start + word.length, theme.activeWordBg)
        }
        binding.previewThemeLabel.text = "${theme.name} · Tap to cycle"
        binding.previewStage.contentDescription = getString(R.string.cd_preview_stage, theme.name)
    }

    private fun loadSavedConfig() {
        val engine = prefs.getString(FloatingOverlayService.PREF_ENGINE, BabaSpeechEngine.ENGINE_SYSTEM)
        if (engine == BabaSpeechEngine.ENGINE_SYSTEM) {
            binding.toggleEngine.check(R.id.btn_engine_system)
            binding.azureConfigSection.visibility = View.GONE
            binding.systemTtsSection.visibility = View.VISIBLE
        } else {
            binding.toggleEngine.check(R.id.btn_engine_azure)
            binding.azureConfigSection.visibility = View.VISIBLE
            binding.systemTtsSection.visibility = View.GONE
        }

        val savedSystemLang = prefs.getString(
            FloatingOverlayService.PREF_SYSTEM_TTS_LANG,
            BabaSpeechEngine.SYSTEM_LANG_HINGLISH
        ) ?: BabaSpeechEngine.SYSTEM_LANG_HINGLISH
        updateSystemLangCardSelection(savedSystemLang)

        val region = prefs.getString(FloatingOverlayService.PREF_AZURE_REGION, AzureTtsClient.DEFAULT_REGION)
            ?: AzureTtsClient.DEFAULT_REGION
        val voice = prefs.getString(FloatingOverlayService.PREF_AZURE_VOICE, AzureTtsClient.DEFAULT_VOICE)
            ?: AzureTtsClient.DEFAULT_VOICE
        val key = prefs.getString(FloatingOverlayService.PREF_AZURE_KEY, AzureTtsClient.DEFAULT_KEY)
            ?: AzureTtsClient.DEFAULT_KEY
        val randomVoice = prefs.getBoolean(FloatingOverlayService.PREF_RANDOM_VOICE, true)
        val savedPool = AzureTtsClient.parseVoicePool(
            prefs.getString(FloatingOverlayService.PREF_AZURE_VOICES, null)
        )

        isUpdatingVoiceUi = true
        binding.switchRandomVoice.isChecked = randomVoice
        applyAzureVoicePoolSelectionToUi(savedPool, randomVoice)
        isUpdatingVoiceUi = false

        binding.editAzureRegion.setText(region)
        binding.editAzureVoice.setText(voice)
        binding.editAzureKey.setText(key)
        updateAzureSummary(region, voice, key, randomVoice, savedPool)

        val savedFontSize = prefs.getString(FloatingOverlayService.PREF_FONT_SIZE, FloatingOverlayService.FONT_SIZE_MEDIUM)
            ?: FloatingOverlayService.FONT_SIZE_MEDIUM
        val sizeBtnId = when (savedFontSize) {
            FloatingOverlayService.FONT_SIZE_SMALL -> R.id.btn_size_small
            FloatingOverlayService.FONT_SIZE_LARGE -> R.id.btn_size_large
            else -> R.id.btn_size_medium
        }
        binding.toggleFontSize.check(sizeBtnId)

        val savedFontStyle = prefs.getString(FloatingOverlayService.PREF_FONT_STYLE, FloatingOverlayService.FONT_STYLE_PLUS_JAKARTA)
            ?: FloatingOverlayService.FONT_STYLE_PLUS_JAKARTA
        updateFontStyleCardSelection(savedFontStyle)
        updateLivePreviewTypography(savedFontSize, savedFontStyle)

        val ytEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
        val ytChannel = prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "") ?: ""
        val ytMode = prefs.getString(FloatingOverlayService.PREF_YT_CHAT_MODE, YouTubeMessageParser.CHAT_MODE_LIVE)
            ?: YouTubeMessageParser.CHAT_MODE_LIVE

        isUpdatingYouTubeUi = true
        binding.switchYoutubeEnabled.isChecked = ytEnabled
        isUpdatingYouTubeUi = false
        binding.editYtChannelId.setText(ytChannel)
        val modeBtnId = if (ytMode.equals(YouTubeMessageParser.CHAT_MODE_TOP, ignoreCase = true)) {
            R.id.btn_yt_mode_top
        } else {
            R.id.btn_yt_mode_live
        }
        binding.toggleYtChatMode.check(modeBtnId)
        updateYouTubeStatusUi()
        loadCaptureCardConfig()
    }

    private fun updateSystemLangCardSelection(selectedMode: String) {
        val activeFill = ContextCompat.getColor(this, R.color.baba_primary_soft)
        val inactiveFill = ContextCompat.getColor(this, R.color.baba_surface_subtle)
        val activeStroke = ContextCompat.getColor(this, R.color.baba_primary)
        val inactiveStroke = ContextCompat.getColor(this, R.color.baba_outline_input)
        val strokeActivePx = dpToPx(2)
        val strokeInactivePx = dpToPx(1)

        val cards: List<Pair<MaterialCardView, String>> = listOf(
            binding.cardLangHinglish to BabaSpeechEngine.SYSTEM_LANG_HINGLISH,
            binding.cardLangEnIn to BabaSpeechEngine.SYSTEM_LANG_EN_IN,
            binding.cardLangHiIn to BabaSpeechEngine.SYSTEM_LANG_HI_IN,
            binding.cardLangEnUs to BabaSpeechEngine.SYSTEM_LANG_EN_US
        )
        for ((card, modeKey) in cards) {
            val isSelected = modeKey == selectedMode
            card.isSelected = isSelected
            card.setCardBackgroundColor(if (isSelected) activeFill else inactiveFill)
            card.strokeColor = if (isSelected) activeStroke else inactiveStroke
            card.strokeWidth = if (isSelected) strokeActivePx else strokeInactivePx
            ViewCompat.setStateDescription(
                card,
                getString(if (isSelected) R.string.cd_state_selected else R.string.cd_state_not_selected)
            )
        }
    }

    private fun getSelectedSystemLangMode(): String {
        return prefs.getString(
            FloatingOverlayService.PREF_SYSTEM_TTS_LANG,
            BabaSpeechEngine.SYSTEM_LANG_HINGLISH
        ) ?: BabaSpeechEngine.SYSTEM_LANG_HINGLISH
    }

    private val azureVoiceChipList by lazy {
        listOf(
            binding.chipVoiceMadhur,
            binding.chipVoiceAnanya,
            binding.chipVoiceSwara,
            binding.chipVoicePrabhat,
            binding.chipVoiceNeerja
        ).zip(AzureTtsClient.DEFAULT_VOICE_POOL)
    }

    private fun azureVoiceChips(): List<Pair<com.google.android.material.chip.Chip, String>> = azureVoiceChipList

    private fun getSelectedAzurePoolVoices(): List<String> {
        return azureVoiceChips()
            .filter { (chip, _) -> chip.isChecked }
            .map { (_, voiceId) -> voiceId }
    }

    private fun applyRandomVoiceSectionUi(randomEnabled: Boolean) {
        binding.textRandomVoiceSub.setText(
            if (randomEnabled) R.string.sub_random_voice_on else R.string.sub_random_voice_off
        )
        binding.azureVoicePoolSection.alpha = if (randomEnabled) 1.0f else 0.72f
    }

    private fun applyAzureVoicePoolSelectionToUi(selectedVoices: List<String>, randomEnabled: Boolean) {
        val selectedSet = AzureTtsClient.sanitizeVoiceList(selectedVoices).toSet()
        for ((chip, voiceId) in azureVoiceChips()) {
            chip.isChecked = voiceId in selectedSet
        }
        applyRandomVoiceSectionUi(randomEnabled)
    }

    private fun persistAndBroadcastVoicePool() {
        val randomEnabled = binding.switchRandomVoice.isChecked
        val selectedVoices = getSelectedAzurePoolVoices()
        prefs.edit()
            .putBoolean(FloatingOverlayService.PREF_RANDOM_VOICE, randomEnabled)
            .putString(
                FloatingOverlayService.PREF_AZURE_VOICES,
                AzureTtsClient.serializeVoicePool(selectedVoices)
            )
            .apply()

        applyRandomVoiceSectionUi(randomEnabled)

        val savedRegion = prefs.getString(FloatingOverlayService.PREF_AZURE_REGION, AzureTtsClient.DEFAULT_REGION)
            ?: AzureTtsClient.DEFAULT_REGION
        val savedFallbackVoice = prefs.getString(FloatingOverlayService.PREF_AZURE_VOICE, AzureTtsClient.DEFAULT_VOICE)
            ?: AzureTtsClient.DEFAULT_VOICE
        val savedKey = prefs.getString(FloatingOverlayService.PREF_AZURE_KEY, AzureTtsClient.DEFAULT_KEY)
            ?: AzureTtsClient.DEFAULT_KEY
        updateAzureSummary(savedRegion, savedFallbackVoice, savedKey, randomEnabled, selectedVoices)
        broadcastConfigUpdate(includeAzureFields = false)
    }

    private fun updateAzureSummary(
        region: String,
        voice: String,
        key: String,
        randomEnabled: Boolean = binding.switchRandomVoice.isChecked,
        selectedVoices: List<String> = getSelectedAzurePoolVoices()
    ) {
        binding.textAzureSummary.text = formatAzureSummary(
            region = region,
            fallbackVoice = voice,
            key = key,
            randomEnabled = randomEnabled,
            selectedPoolVoices = selectedVoices
        )
    }

    private fun updateFontStyleCardSelection(selectedStyle: String) {
        val activeFill = ContextCompat.getColor(this, R.color.baba_primary_soft)
        val inactiveFill = ContextCompat.getColor(this, R.color.baba_surface_subtle)
        val activeStroke = ContextCompat.getColor(this, R.color.baba_primary)
        val inactiveStroke = ContextCompat.getColor(this, R.color.baba_outline_input)
        val strokeActivePx = dpToPx(2)
        val strokeInactivePx = dpToPx(1)

        val cards: List<Pair<MaterialCardView, String>> = listOf(
            binding.cardFontPlusJakarta to FloatingOverlayService.FONT_STYLE_PLUS_JAKARTA,
            binding.cardFontInter to FloatingOverlayService.FONT_STYLE_INTER,
            binding.cardFontNunito to FloatingOverlayService.FONT_STYLE_NUNITO,
            binding.cardFontMono to FloatingOverlayService.FONT_STYLE_MONO
        )
        for ((card, styleKey) in cards) {
            val isSelected = styleKey == selectedStyle
            card.isSelected = isSelected
            card.setCardBackgroundColor(if (isSelected) activeFill else inactiveFill)
            card.strokeColor = if (isSelected) activeStroke else inactiveStroke
            card.strokeWidth = if (isSelected) strokeActivePx else strokeInactivePx
            ViewCompat.setStateDescription(
                card,
                getString(if (isSelected) R.string.cd_state_selected else R.string.cd_state_not_selected)
            )
        }
    }

    private fun updateLivePreviewTypography(size: String, style: String) {
        when (size) {
            FloatingOverlayService.FONT_SIZE_SMALL -> {
                binding.previewAuthor.textSize = 12f
                binding.previewSubtitles.textSize = 12f
            }
            FloatingOverlayService.FONT_SIZE_LARGE -> {
                binding.previewAuthor.textSize = 16f
                binding.previewSubtitles.textSize = 19f
            }
            else -> {
                binding.previewAuthor.textSize = 13f
                binding.previewSubtitles.textSize = 15f
            }
        }
        val fontResId = when (style) {
            FloatingOverlayService.FONT_STYLE_INTER -> R.font.font_inter
            FloatingOverlayService.FONT_STYLE_NUNITO -> R.font.font_nunito
            FloatingOverlayService.FONT_STYLE_MONO -> R.font.font_jetbrains_mono
            else -> R.font.font_plus_jakarta
        }
        val typeface = ResourcesCompat.getFont(this, fontResId)
        val letterSpacing = if (style == FloatingOverlayService.FONT_STYLE_MONO) 0f else 0.01f
        binding.previewAuthor.apply {
            setTypeface(typeface, Typeface.BOLD)
            this.letterSpacing = letterSpacing
        }
        binding.previewSubtitles.apply {
            setTypeface(typeface, Typeface.NORMAL)
            this.letterSpacing = letterSpacing
        }
    }

    private fun getSelectedFontSize(): String {
        return when (binding.toggleFontSize.checkedButtonId) {
            R.id.btn_size_small -> FloatingOverlayService.FONT_SIZE_SMALL
            R.id.btn_size_large -> FloatingOverlayService.FONT_SIZE_LARGE
            else -> FloatingOverlayService.FONT_SIZE_MEDIUM
        }
    }

    private fun getSelectedFontStyle(): String {
        return prefs.getString(FloatingOverlayService.PREF_FONT_STYLE, FloatingOverlayService.FONT_STYLE_PLUS_JAKARTA)
            ?: FloatingOverlayService.FONT_STYLE_PLUS_JAKARTA
    }

    private fun openOverlayPermissionSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (askedNotificationPermission || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotificationPermission = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun setupListeners() {
        binding.btnPermission.setOnClickListener {
            openOverlayPermissionSettings()
        }

        binding.previewStage.setOnClickListener {
            applyPreviewTheme(previewThemeIndex + 1)
        }

        binding.toggleEngine.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val engine = if (checkedId == R.id.btn_engine_azure) {
                binding.azureConfigSection.visibility = View.VISIBLE
                binding.systemTtsSection.visibility = View.GONE
                BabaSpeechEngine.ENGINE_AZURE
            } else {
                binding.azureConfigSection.visibility = View.GONE
                binding.systemTtsSection.visibility = View.VISIBLE
                BabaSpeechEngine.ENGINE_SYSTEM
            }
            prefs.edit().putString(FloatingOverlayService.PREF_ENGINE, engine).apply()
            broadcastConfigUpdate(includeAzureFields = false)
        }

        val langCards = listOf(
            binding.cardLangHinglish to BabaSpeechEngine.SYSTEM_LANG_HINGLISH,
            binding.cardLangEnIn to BabaSpeechEngine.SYSTEM_LANG_EN_IN,
            binding.cardLangHiIn to BabaSpeechEngine.SYSTEM_LANG_HI_IN,
            binding.cardLangEnUs to BabaSpeechEngine.SYSTEM_LANG_EN_US
        )
        for ((card, modeKey) in langCards) {
            card.setOnClickListener {
                prefs.edit().putString(FloatingOverlayService.PREF_SYSTEM_TTS_LANG, modeKey).apply()
                updateSystemLangCardSelection(modeKey)
                broadcastConfigUpdate(includeAzureFields = false)
            }
        }

        binding.btnInstallTtsVoices.setOnClickListener {
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Open Android Settings → Text-to-speech output to download voices",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnToggleAzureDetails.setOnClickListener {
            isAzureConfigExpanded = !isAzureConfigExpanded
            applyAzureConfigVisibility()
        }

        binding.switchRandomVoice.setOnCheckedChangeListener { _, _ ->
            if (isUpdatingVoiceUi) return@setOnCheckedChangeListener
            persistAndBroadcastVoicePool()
        }

        for ((chip, _) in azureVoiceChips()) {
            chip.setOnCheckedChangeListener { _, _ ->
                if (isUpdatingVoiceUi) return@setOnCheckedChangeListener
                persistAndBroadcastVoicePool()
            }
        }

        binding.btnSelectAllVoices.setOnClickListener {
            isUpdatingVoiceUi = true
            binding.switchRandomVoice.isChecked = true
            applyAzureVoicePoolSelectionToUi(AzureTtsClient.DEFAULT_VOICE_POOL, randomEnabled = true)
            isUpdatingVoiceUi = false
            persistAndBroadcastVoicePool()
        }

        binding.toggleFontSize.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val fontSize = when (checkedId) {
                R.id.btn_size_small -> FloatingOverlayService.FONT_SIZE_SMALL
                R.id.btn_size_large -> FloatingOverlayService.FONT_SIZE_LARGE
                else -> FloatingOverlayService.FONT_SIZE_MEDIUM
            }
            prefs.edit().putString(FloatingOverlayService.PREF_FONT_SIZE, fontSize).apply()
            updateLivePreviewTypography(fontSize, getSelectedFontStyle())
            broadcastConfigUpdate(includeAzureFields = false)
        }

        val fontCards = listOf(
            binding.cardFontPlusJakarta to FloatingOverlayService.FONT_STYLE_PLUS_JAKARTA,
            binding.cardFontInter to FloatingOverlayService.FONT_STYLE_INTER,
            binding.cardFontNunito to FloatingOverlayService.FONT_STYLE_NUNITO,
            binding.cardFontMono to FloatingOverlayService.FONT_STYLE_MONO
        )
        for ((card, styleKey) in fontCards) {
            card.setOnClickListener {
                prefs.edit().putString(FloatingOverlayService.PREF_FONT_STYLE, styleKey).apply()
                updateFontStyleCardSelection(styleKey)
                updateLivePreviewTypography(getSelectedFontSize(), styleKey)
                broadcastConfigUpdate(includeAzureFields = false)
            }
        }

        binding.btnSaveConfig.setOnClickListener {
            val key = binding.editAzureKey.text?.toString()?.trim().orEmpty()
            val region = binding.editAzureRegion.text?.toString()?.trim().orEmpty()
                .ifEmpty { AzureTtsClient.DEFAULT_REGION }
            val voice = binding.editAzureVoice.text?.toString()?.trim().orEmpty()
                .ifEmpty { AzureTtsClient.DEFAULT_VOICE }

            binding.editAzureRegion.setText(region)
            binding.editAzureVoice.setText(voice)

            prefs.edit()
                .putString(FloatingOverlayService.PREF_AZURE_KEY, key)
                .putString(FloatingOverlayService.PREF_AZURE_REGION, region)
                .putString(FloatingOverlayService.PREF_AZURE_VOICE, voice)
                .apply()

            updateAzureSummary(region, voice, key)
            broadcastConfigUpdate(includeAzureFields = true)
            Toast.makeText(this, "Azure Speech configuration saved!", Toast.LENGTH_SHORT).show()
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (!ensureOverlayPermissionForAction()) return@setOnClickListener

            if (FloatingOverlayService.isRunning) {
                stopOverlayService()
            } else {
                syncPendingChannelInputBeforeStart()
                requestNotificationPermissionIfNeeded()
                startOverlayService()
            }
            updateOverlayServiceStatus()
        }

        binding.btnSimGreeting.setOnClickListener {
            sendChatMessage(
                author = "BabaFan99",
                platform = "YouTube",
                text = "Hello there! Welcome to Baba TTS live streaming overlay!"
            )
        }

        binding.btnSimLong.setOnClickListener {
            sendChatMessage(
                author = "TacticalSniper",
                platform = "Twitch",
                text = "Watch out behind the blue warehouse! Two enemies are pushing the bridge from the left flank!"
            )
        }

        binding.btnSimBurst.setOnClickListener {
            if (!ensureOverlayPermissionForAction()) return@setOnClickListener
            sendChatMessage("Viewer1", "YouTube", "First blood! What a shot!")
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    sendChatMessage("LiveGamer", "TikTok", "Donated $5: Clutch this round for the chat!")
                }
            }, 600)
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    sendChatMessage("ProStreamer", "Kick", "POGGG! Baba is popping off on mobile!")
                }
            }, 1200)
        }

        binding.editCustomText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitCustomText()
                true
            } else {
                false
            }
        }

        binding.btnSpeakCustom.setOnClickListener {
            submitCustomText()
        }

        binding.switchYoutubeEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingYouTubeUi) return@setOnCheckedChangeListener
            if (isChecked) {
                applyYouTubeSettings(enable = true, startServiceIfStopped = true, showToast = true)
            } else {
                applyYouTubeSettings(enable = false, startServiceIfStopped = false, showToast = false)
            }
        }

        binding.toggleYtChatMode.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingYouTubeUi) return@addOnButtonCheckedListener
            applyYouTubeSettings(
                enable = binding.switchYoutubeEnabled.isChecked,
                startServiceIfStopped = false,
                showToast = false
            )
        }

        binding.editYtChannelId.doAfterTextChanged {
            binding.inputLayoutYtChannel.error = null
            standaloneLookupError = null
            if (!isUpdatingYouTubeUi) {
                cancelStandaloneChannelLookup()
                updateYouTubeStatusUi()
            }
        }

        binding.editYtChannelId.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard(binding.editYtChannelId)
                applyYouTubeSettings(enable = true, startServiceIfStopped = true, showToast = true)
                true
            } else {
                false
            }
        }

        binding.btnApplyYoutube.setOnClickListener {
            applyYouTubeSettings(enable = true, startServiceIfStopped = true, showToast = true)
        }

        setupCaptureCardListeners()
    }

    private fun submitCustomText() {
        val text = binding.editCustomText.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            if (sendChatMessage("CustomUser", "YouTube", text)) {
                binding.editCustomText.text?.clear()
            }
        } else {
            Toast.makeText(this, "Enter some text to speak", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hasOverlayPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun ensureOverlayPermissionForAction(): Boolean {
        if (hasOverlayPermission()) return true
        Toast.makeText(this, "Please grant Display Over Other Apps permission first!", Toast.LENGTH_SHORT).show()
        openOverlayPermissionSettings()
        return false
    }

    private fun updatePermissionStatus() {
        binding.cardPermission.visibility = if (hasOverlayPermission()) View.GONE else View.VISIBLE
    }

    private fun updateOverlayServiceStatus() {
        val running = FloatingOverlayService.isRunning
        if (running) {
            binding.textOverlayState.text = getString(R.string.hero_status_running)
            binding.btnToggleOverlay.text = getString(R.string.btn_stop_overlay)
            binding.btnToggleOverlay.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_green_soft)
            )
            binding.btnToggleOverlay.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_green)
            )
            binding.btnToggleOverlay.strokeWidth = (1.5f * resources.displayMetrics.density).roundToInt()
            binding.btnToggleOverlay.setTextColor(
                ContextCompat.getColor(this, R.color.baba_green_text)
            )
            binding.textHeaderStatus.text = getString(R.string.status_pill_live)
            binding.textHeaderStatus.setTextColor(ContextCompat.getColor(this, R.color.baba_green_text))
            binding.dotOverlayStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_green)
            )
            binding.pillOverlayStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_green_soft)
            )
        } else {
            binding.textOverlayState.text = getString(R.string.hero_status_stopped)
            binding.btnToggleOverlay.text = getString(R.string.btn_start_overlay)
            binding.btnToggleOverlay.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_accent_soft)
            )
            binding.btnToggleOverlay.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_primary_soft_border)
            )
            binding.btnToggleOverlay.strokeWidth = (1f * resources.displayMetrics.density).roundToInt()
            binding.btnToggleOverlay.setTextColor(
                ContextCompat.getColor(this, R.color.baba_accent_text)
            )
            binding.textHeaderStatus.text = getString(R.string.status_pill_idle)
            binding.textHeaderStatus.setTextColor(ContextCompat.getColor(this, R.color.baba_text_secondary))
            binding.dotOverlayStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_text_muted)
            )
            binding.pillOverlayStatus.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_surface_inset)
            )
        }
        val pillLabel = binding.textHeaderStatus.text?.toString().orEmpty()
            .ifBlank { getString(R.string.status_pill_idle) }
        binding.btnHeaderOverlayStatus.contentDescription =
            getString(R.string.cd_header_overlay_pill, pillLabel)
        updateHeaderSubtitle()
    }

    private fun getSelectedYouTubeChatMode(): String {
        return if (binding.toggleYtChatMode.checkedButtonId == R.id.btn_yt_mode_top) {
            YouTubeMessageParser.CHAT_MODE_TOP
        } else {
            YouTubeMessageParser.CHAT_MODE_LIVE
        }
    }

    private fun syncPendingChannelInputBeforeStart() {
        cancelStandaloneChannelLookup()
        standaloneLookupError = null
        binding.inputLayoutYtChannel.error = null
        val channelInput = binding.editYtChannelId.text?.toString()?.trim().orEmpty()
        if (channelInput.isNotEmpty() && !YouTubeMessageParser.looksLikeUrlInput(channelInput)) {
            val savedInput = prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "") ?: ""
            if (channelInput != savedInput) {
                val editor = prefs.edit().putString(FloatingOverlayService.PREF_YT_CHANNEL_ID, channelInput)
                if (YouTubeMessageParser.isCanonicalChannelId(channelInput)) {
                    editor.putString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, channelInput)
                    editor.putString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, channelInput)
                } else {
                    editor.remove(FloatingOverlayService.PREF_YT_RESOLVED_INPUT)
                    editor.remove(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID)
                }
                editor.apply()
            }
        }
    }

    private fun cancelStandaloneChannelLookup() {
        lookupSeq.incrementAndGet()
        activeLookupCall.getAndSet(null)?.cancel()
        isResolvingChannelStandalone = false
    }

    private fun startStandaloneChannelLookup(channelInput: String) {
        val cleanInput = channelInput.trim()
        if (cleanInput.isEmpty() ||
            YouTubeMessageParser.isCanonicalChannelId(cleanInput) ||
            YouTubeMessageParser.looksLikeUrlInput(cleanInput)
        ) {
            return
        }

        val seq = lookupSeq.incrementAndGet()
        activeLookupCall.getAndSet(null)?.cancel()
        isResolvingChannelStandalone = true
        standaloneLookupError = null
        updateYouTubeStatusUi()

        try {
            lookupExecutor.execute {
                val result = YouTubeChatPoller.lookupChannelId(
                    client = lookupClient,
                    youtubeBaseUrl = "https://www.youtube.com",
                    input = cleanInput,
                    onCallCreated = { call -> activeLookupCall.set(call) },
                    onCallFinished = { call -> activeLookupCall.compareAndSet(call, null) },
                    isCancelled = { lookupSeq.get() != seq }
                )
                mainHandler.post {
                    if (isFinishing || isDestroyed || lookupSeq.get() != seq) return@post
                    isResolvingChannelStandalone = false
                    when (result) {
                        is YouTubeChatPoller.ChannelLookupResult.Success -> {
                            prefs.edit()
                                .putString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, cleanInput)
                                .putString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, result.channelId)
                                .apply()
                            standaloneLookupError = null
                            if (binding.editYtChannelId.text?.toString()?.trim() == cleanInput) {
                                binding.inputLayoutYtChannel.error = null
                            }
                        }
                        is YouTubeChatPoller.ChannelLookupResult.NotFound -> {
                            standaloneLookupError = cleanInput to result.message
                            if (binding.editYtChannelId.text?.toString()?.trim() == cleanInput) {
                                binding.inputLayoutYtChannel.error = result.message
                            }
                        }
                        is YouTubeChatPoller.ChannelLookupResult.NetworkError -> {
                            standaloneLookupError = cleanInput to result.message
                        }
                    }
                    updateYouTubeStatusUi()
                }
            }
        } catch (_: Exception) {
            isResolvingChannelStandalone = false
        }
    }

    private fun applyYouTubeSettings(
        enable: Boolean,
        startServiceIfStopped: Boolean,
        showToast: Boolean
    ) {
        val channelInput = binding.editYtChannelId.text?.toString()?.trim().orEmpty()
        val chatMode = getSelectedYouTubeChatMode()

        binding.inputLayoutYtChannel.error = null
        standaloneLookupError = null

        if (channelInput.isEmpty()) {
            cancelStandaloneChannelLookup()
            isUpdatingYouTubeUi = true
            binding.switchYoutubeEnabled.isChecked = false
            isUpdatingYouTubeUi = false
            prefs.edit()
                .putBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
                .putString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "")
                .putString(FloatingOverlayService.PREF_YT_CHAT_MODE, chatMode)
                .remove(FloatingOverlayService.PREF_YT_RESOLVED_INPUT)
                .remove(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID)
                .apply()
            if (FloatingOverlayService.isRunning) {
                broadcastConfigUpdate(includeAzureFields = false)
            }
            if (enable) {
                selectTab(TAB_GO_LIVE)
                binding.inputLayoutYtChannel.error = "Enter a YouTube username, @handle, or Channel ID"
                binding.editYtChannelId.requestFocus()
            }
            updateYouTubeStatusUi()
            return
        }

        if (enable && YouTubeMessageParser.looksLikeUrlInput(channelInput)) {
            val savedEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
            isUpdatingYouTubeUi = true
            binding.switchYoutubeEnabled.isChecked = savedEnabled
            isUpdatingYouTubeUi = false
            selectTab(TAB_GO_LIVE)
            binding.inputLayoutYtChannel.error = "Enter a username, @handle, or UC… Channel ID (no URL)"
            binding.editYtChannelId.requestFocus()
            return
        }

        val editor = prefs.edit()
            .putString(FloatingOverlayService.PREF_YT_CHANNEL_ID, channelInput)
            .putString(FloatingOverlayService.PREF_YT_CHAT_MODE, chatMode)

        val isCanonical = YouTubeMessageParser.isCanonicalChannelId(channelInput)
        val alreadyResolved = prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, "") == channelInput &&
            !prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, "").isNullOrEmpty()

        if (isCanonical) {
            cancelStandaloneChannelLookup()
            editor.putString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, channelInput)
            editor.putString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, channelInput)
        } else if (!alreadyResolved) {
            editor.remove(FloatingOverlayService.PREF_YT_RESOLVED_INPUT)
            editor.remove(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID)
        }

        if (enable && startServiceIfStopped && !FloatingOverlayService.isRunning && !hasOverlayPermission()) {
            isUpdatingYouTubeUi = true
            binding.switchYoutubeEnabled.isChecked = false
            isUpdatingYouTubeUi = false
            editor.putBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false).apply()
            if (!isCanonical && !alreadyResolved) {
                startStandaloneChannelLookup(channelInput)
            } else {
                updateYouTubeStatusUi()
            }
            ensureOverlayPermissionForAction()
            return
        }

        isUpdatingYouTubeUi = true
        binding.switchYoutubeEnabled.isChecked = enable
        isUpdatingYouTubeUi = false
        editor.putBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, enable).apply()

        if (FloatingOverlayService.isRunning) {
            cancelStandaloneChannelLookup()
            broadcastConfigUpdate(includeAzureFields = false)
            if (!enable && !isCanonical && !alreadyResolved && !YouTubeMessageParser.looksLikeUrlInput(channelInput)) {
                startStandaloneChannelLookup(channelInput)
            }
        } else if (enable && startServiceIfStopped) {
            cancelStandaloneChannelLookup()
            requestNotificationPermissionIfNeeded()
            startOverlayService()
        } else if (!isCanonical && !alreadyResolved && !YouTubeMessageParser.looksLikeUrlInput(channelInput)) {
            startStandaloneChannelLookup(channelInput)
        }

        updateYouTubeStatusUi()
        if (showToast && enable) {
            Toast.makeText(this, "YouTube Live Chat settings saved!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateYouTubeStatusUi() {
        val enabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
        val running = FloatingOverlayService.isRunning
        val rawStatus = FloatingOverlayService.youtubeStatus
        val savedInput = prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "") ?: ""
        val currentFieldText = binding.editYtChannelId.text?.toString()?.trim().orEmpty()
        val effectiveInput = currentFieldText.ifEmpty { savedInput }
        val savedResolvedInput = prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, "") ?: ""
        val savedResolvedId = prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, "") ?: ""

        val status = if (rawStatus.channelInput == null || rawStatus.channelInput == savedInput) {
            rawStatus
        } else {
            null
        }

        val resolvedChannelId = when {
            currentFieldText.isEmpty() -> null
            status?.resolvedChannelId != null && currentFieldText == savedInput -> status.resolvedChannelId
            savedResolvedId.isNotEmpty() && savedResolvedInput == currentFieldText -> savedResolvedId
            else -> null
        }

        if (isResolvingChannelStandalone) {
            binding.textYtResolvedChannel.text = "Fetching channel ID…"
            binding.textYtResolvedChannel.setTextColor(ContextCompat.getColor(this, R.color.baba_text_secondary))
            binding.textYtResolvedChannel.visibility = View.VISIBLE
        } else if (!resolvedChannelId.isNullOrBlank() &&
            currentFieldText.isNotBlank() &&
            !YouTubeMessageParser.isCanonicalChannelId(currentFieldText)
        ) {
            binding.textYtResolvedChannel.text = "Channel ID: $resolvedChannelId"
            binding.textYtResolvedChannel.setTextColor(ContextCompat.getColor(this, R.color.baba_accent_text))
            binding.textYtResolvedChannel.visibility = View.VISIBLE
        } else {
            binding.textYtResolvedChannel.visibility = View.GONE
        }

        val standaloneErr = standaloneLookupError?.takeIf { it.first == currentFieldText }?.second
        if (status?.state == YouTubeChatPoller.State.ERROR &&
            status.channelInput == currentFieldText &&
            currentFieldText.isNotEmpty()
        ) {
            binding.inputLayoutYtChannel.error = status.summary
        } else if (standaloneErr != null && currentFieldText.isNotEmpty()) {
            binding.inputLayoutYtChannel.error = standaloneErr
        }

        val pillText: String
        val statusText: String
        val pillBgColor: Int
        val pillTextColor: Int

        if (isResolvingChannelStandalone) {
            pillText = getString(R.string.youtube_pill_connecting)
            statusText = "Fetching channel ID for ${effectiveInput}…"
            pillBgColor = R.color.baba_accent_soft
            pillTextColor = R.color.baba_accent_text
        } else if (standaloneErr != null && !running) {
            pillText = getString(R.string.youtube_pill_error)
            statusText = standaloneErr
            pillBgColor = R.color.baba_error_soft
            pillTextColor = R.color.baba_error_text
        } else if (!enabled) {
            pillText = getString(R.string.youtube_pill_off)
            statusText = getString(R.string.youtube_status_off)
            pillBgColor = R.color.baba_surface_inset
            pillTextColor = R.color.baba_text_secondary
        } else if (!running) {
            pillText = getString(R.string.youtube_pill_off)
            statusText = "Saved — start Floating Overlay to connect"
            pillBgColor = R.color.baba_accent_soft
            pillTextColor = R.color.baba_accent_text
        } else if (status == null) {
            pillText = getString(R.string.youtube_pill_connecting)
            statusText = "Connecting to $savedInput…"
            pillBgColor = R.color.baba_accent_soft
            pillTextColor = R.color.baba_accent_text
        } else {
            when (status.state) {
                YouTubeChatPoller.State.CONNECTED -> {
                    pillText = getString(R.string.youtube_pill_live)
                    statusText = status.summary
                    pillBgColor = R.color.baba_green_soft
                    pillTextColor = R.color.baba_green_text
                }
                YouTubeChatPoller.State.CONNECTING -> {
                    pillText = getString(R.string.youtube_pill_connecting)
                    statusText = status.summary
                    pillBgColor = R.color.baba_accent_soft
                    pillTextColor = R.color.baba_accent_text
                }
                YouTubeChatPoller.State.OFFLINE -> {
                    pillText = getString(R.string.youtube_pill_offline)
                    statusText = status.summary
                    pillBgColor = R.color.baba_warning_bg
                    pillTextColor = R.color.baba_warning_text
                }
                YouTubeChatPoller.State.ERROR -> {
                    pillText = getString(R.string.youtube_pill_error)
                    statusText = status.summary
                    pillBgColor = R.color.baba_error_soft
                    pillTextColor = R.color.baba_error_text
                }
                YouTubeChatPoller.State.DISABLED -> {
                    pillText = getString(R.string.youtube_pill_off)
                    statusText = status.summary
                    pillBgColor = R.color.baba_surface_inset
                    pillTextColor = R.color.baba_text_secondary
                }
            }
        }

        binding.pillYtStatus.text = pillText
        binding.pillYtStatus.setTextColor(ContextCompat.getColor(this, pillTextColor))
        binding.pillYtStatus.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, pillBgColor))
        binding.textYtStatus.text = statusText
    }

    private fun broadcastConfigUpdate(includeAzureFields: Boolean) {
        if (!FloatingOverlayService.isRunning) return

        val engine = prefs.getString(FloatingOverlayService.PREF_ENGINE, BabaSpeechEngine.ENGINE_SYSTEM)
        val fontSize = getSelectedFontSize()
        val fontStyle = getSelectedFontStyle()
        val ytEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
        val ytChannel = prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "") ?: ""
        val ytMode = prefs.getString(FloatingOverlayService.PREF_YT_CHAT_MODE, YouTubeMessageParser.CHAT_MODE_LIVE)
            ?: YouTubeMessageParser.CHAT_MODE_LIVE

        val intent = Intent(this, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_UPDATE_CONFIG
            putExtra(FloatingOverlayService.EXTRA_ENGINE, engine)
            putExtra(FloatingOverlayService.EXTRA_SYSTEM_TTS_LANG, getSelectedSystemLangMode())
            putExtra(FloatingOverlayService.EXTRA_RANDOM_VOICE, binding.switchRandomVoice.isChecked)
            putExtra(
                FloatingOverlayService.EXTRA_AZURE_VOICES,
                AzureTtsClient.serializeVoicePool(getSelectedAzurePoolVoices())
            )
            putExtra(FloatingOverlayService.EXTRA_FONT_SIZE, fontSize)
            putExtra(FloatingOverlayService.EXTRA_FONT_STYLE, fontStyle)
            putExtra(FloatingOverlayService.EXTRA_ENABLE_YOUTUBE, ytEnabled)
            putExtra(FloatingOverlayService.EXTRA_YT_CHANNEL_ID, ytChannel)
            putExtra(FloatingOverlayService.EXTRA_YT_CHAT_MODE, ytMode)
            if (includeAzureFields) {
                putExtra(FloatingOverlayService.EXTRA_KEY, binding.editAzureKey.text?.toString()?.trim().orEmpty())
                putExtra(FloatingOverlayService.EXTRA_REGION, binding.editAzureRegion.text?.toString()?.trim().orEmpty())
                putExtra(FloatingOverlayService.EXTRA_VOICE, binding.editAzureVoice.text?.toString()?.trim().orEmpty())
            }
        }
        startService(intent)
    }

    private fun startOverlayService() {
        val engine = if (binding.toggleEngine.checkedButtonId == R.id.btn_engine_azure) {
            BabaSpeechEngine.ENGINE_AZURE
        } else {
            BabaSpeechEngine.ENGINE_SYSTEM
        }
        val key = prefs.getString(FloatingOverlayService.PREF_AZURE_KEY, AzureTtsClient.DEFAULT_KEY)
            ?: AzureTtsClient.DEFAULT_KEY
        val region = prefs.getString(FloatingOverlayService.PREF_AZURE_REGION, AzureTtsClient.DEFAULT_REGION)
            ?: AzureTtsClient.DEFAULT_REGION
        val voice = prefs.getString(FloatingOverlayService.PREF_AZURE_VOICE, AzureTtsClient.DEFAULT_VOICE)
            ?: AzureTtsClient.DEFAULT_VOICE
        val randomVoice = prefs.getBoolean(FloatingOverlayService.PREF_RANDOM_VOICE, true)
        val voicePool = AzureTtsClient.serializeVoicePool(
            AzureTtsClient.parseVoicePool(prefs.getString(FloatingOverlayService.PREF_AZURE_VOICES, null))
        )
        val fontSize = getSelectedFontSize()
        val fontStyle = getSelectedFontStyle()
        val ytEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
        val ytChannel = prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "") ?: ""
        val ytMode = prefs.getString(FloatingOverlayService.PREF_YT_CHAT_MODE, YouTubeMessageParser.CHAT_MODE_LIVE)
            ?: YouTubeMessageParser.CHAT_MODE_LIVE

        val intent = Intent(this, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_START
            putExtra(FloatingOverlayService.EXTRA_ENGINE, engine)
            putExtra(FloatingOverlayService.EXTRA_SYSTEM_TTS_LANG, getSelectedSystemLangMode())
            putExtra(FloatingOverlayService.EXTRA_RANDOM_VOICE, randomVoice)
            putExtra(FloatingOverlayService.EXTRA_AZURE_VOICES, voicePool)
            putExtra(FloatingOverlayService.EXTRA_KEY, key)
            putExtra(FloatingOverlayService.EXTRA_REGION, region)
            putExtra(FloatingOverlayService.EXTRA_VOICE, voice)
            putExtra(FloatingOverlayService.EXTRA_FONT_SIZE, fontSize)
            putExtra(FloatingOverlayService.EXTRA_FONT_STYLE, fontStyle)
            putExtra(FloatingOverlayService.EXTRA_ENABLE_YOUTUBE, ytEnabled)
            putExtra(FloatingOverlayService.EXTRA_YT_CHANNEL_ID, ytChannel)
            putExtra(FloatingOverlayService.EXTRA_YT_CHAT_MODE, ytMode)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        mainHandler.postDelayed({
            updateOverlayServiceStatus()
            updateYouTubeStatusUi()
            updateCaptureStatusUi()
        }, 300)
    }

    private fun stopOverlayService() {
        val intent = Intent(this, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_STOP
        }
        try {
            startService(intent)
        } catch (_: IllegalStateException) {
            // Service may already have been stopped by the OS
        }
        mainHandler.postDelayed({
            updateOverlayServiceStatus()
            updateYouTubeStatusUi()
            updateCaptureStatusUi()
        }, 300)
    }

    private fun sendChatMessage(author: String, platform: String, text: String): Boolean {
        if (!ensureOverlayPermissionForAction()) return false
        requestNotificationPermissionIfNeeded()

        val wasRunning = FloatingOverlayService.isRunning
        if (!wasRunning) {
            startOverlayService()
        }
        val intent = Intent(this, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_ENQUEUE
            putExtra(FloatingOverlayService.EXTRA_AUTHOR, author)
            putExtra(FloatingOverlayService.EXTRA_PLATFORM, platform)
            putExtra(FloatingOverlayService.EXTRA_TEXT, text)
        }
        try {
            if (!wasRunning && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            }
        }
        Toast.makeText(this, "Speaking as @$author...", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun loadCaptureCardConfig() {
        val supported = ScreenCaptureManager.isSupportedApi()
        val savedMode = ScreenCaptureManager.loadMode(this)
        val savedOrientation = ScreenCaptureManager.loadOrientation(this)
        val savedQuality = ScreenCaptureManager.loadQuality(this)
        val savedBitrate = ScreenCaptureManager.loadBitrate(this)
        val savedKey = ScreenCaptureManager.loadStreamKey(this)
        val savedMic = ScreenCaptureManager.loadMicEnabled(this) && ScreenCaptureManager.hasMicPermission(this)
        val savedDucking = ScreenCaptureManager.loadDuckingEnabled(this)
        val savedStreamTtsVolume = ScreenCaptureManager.loadStreamTtsVolume(this)
        val savedBroadcastTitle = ScreenCaptureManager.loadBroadcastTitle(this)
        val savedPrivacy = ScreenCaptureManager.loadBroadcastPrivacy(this)
        cameraHasFrontHardware = ScreenCaptureManager.peekFrontCameraAvailable(this)
        val savedCameraEnabled = ScreenCaptureManager.loadCameraEnabled(this) &&
            cameraHasFrontHardware &&
            ScreenCaptureManager.hasCameraPermission(this)
        lookupExecutor.execute {
            val verifiedFrontCam = ScreenCaptureManager.refreshFrontCameraCache(applicationContext)
            runOnUiThread {
                if (!isDestroyed && verifiedFrontCam != cameraHasFrontHardware) {
                    cameraHasFrontHardware = verifiedFrontCam
                    if (!verifiedFrontCam && binding.switchCaptureCamera.isChecked) {
                        isUpdatingCaptureUi = true
                        binding.switchCaptureCamera.isChecked = false
                        isUpdatingCaptureUi = false
                    }
                    updateCaptureStatusUi()
                }
            }
        }
        val savedCameraSize = ScreenCaptureManager.loadCameraSize(this)
        cameraPosX = ScreenCaptureManager.loadCameraPosX(this)
        cameraPosY = ScreenCaptureManager.loadCameraPosY(this)
        val savedCameraMirror = ScreenCaptureManager.loadCameraMirror(this)

        TtsStreamAudioBus.setStreamVolumePercent(savedStreamTtsVolume)

        isUpdatingCaptureUi = true
        val modeBtnId = when (savedMode) {
            CaptureMode.LIVE -> R.id.btn_capture_mode_live
            CaptureMode.BOTH -> R.id.btn_capture_mode_both
            CaptureMode.RECORD -> R.id.btn_capture_mode_record
        }
        binding.toggleCaptureMode.check(modeBtnId)
        binding.toggleCaptureFrame.check(
            if (ScreenCaptureManager.loadFrameFit(this) == FrameFit.FILL) {
                R.id.btn_capture_frame_fill
            } else {
                R.id.btn_capture_frame_fit
            }
        )
        binding.toggleCaptureOrientation.check(
            if (savedOrientation == CaptureOrientation.HORIZONTAL) {
                R.id.btn_orientation_horizontal
            } else {
                R.id.btn_orientation_vertical
            }
        )
        val qualityBtnId = when (savedQuality) {
            CaptureQuality.Q1080P30 -> R.id.btn_quality_1080p
            CaptureQuality.Q720P30 -> R.id.btn_quality_720p
        }
        binding.toggleCaptureQuality.check(qualityBtnId)
        val bitrateBtnId = when (savedBitrate) {
            CaptureBitrate.MBPS_2 -> R.id.btn_bitrate_2m
            CaptureBitrate.MBPS_3 -> R.id.btn_bitrate_3m
            CaptureBitrate.MBPS_5 -> R.id.btn_bitrate_5m
            CaptureBitrate.MBPS_8 -> R.id.btn_bitrate_8m
            CaptureBitrate.AUTO -> R.id.btn_bitrate_auto
        }
        binding.toggleCaptureBitrate.check(bitrateBtnId)
        binding.editCaptureStreamKey.setText(savedKey)
        binding.editCaptureBroadcastTitle.setText(savedBroadcastTitle)
        val privacyBtnId = when (savedPrivacy) {
            BroadcastPrivacy.UNLISTED -> R.id.btn_privacy_unlisted
            BroadcastPrivacy.PRIVATE -> R.id.btn_privacy_private
            BroadcastPrivacy.PUBLIC -> R.id.btn_privacy_public
        }
        binding.toggleCapturePrivacy.check(privacyBtnId)
        binding.switchCaptureMic.isChecked = savedMic
        binding.switchCaptureDucking.isChecked = savedDucking
        binding.sliderStreamTtsVolume.value = savedStreamTtsVolume.toFloat()
        binding.textStreamTtsVolumeValue.text =
            getString(R.string.capture_stream_tts_volume_value, savedStreamTtsVolume)
        binding.switchCaptureCamera.isChecked = savedCameraEnabled
        val cameraSizeBtnId = when (savedCameraSize) {
            CameraPipSize.SMALL -> R.id.btn_camera_size_small
            CameraPipSize.LARGE -> R.id.btn_camera_size_large
            CameraPipSize.MEDIUM -> R.id.btn_camera_size_medium
        }
        binding.toggleCameraSize.check(cameraSizeBtnId)
        binding.switchCameraMirror.isChecked = savedCameraMirror
        isUpdatingCaptureUi = false

        if (!supported) {
            binding.toggleCaptureMode.isEnabled = false
            binding.toggleCaptureMode.alpha = 0.55f
            binding.btnCaptureModeRecord.isEnabled = false
            binding.btnCaptureModeLive.isEnabled = false
            binding.btnCaptureModeBoth.isEnabled = false
            binding.toggleCaptureFrame.isEnabled = false
            binding.toggleCaptureFrame.alpha = 0.55f
            binding.btnCaptureFrameFit.isEnabled = false
            binding.btnCaptureFrameFill.isEnabled = false
            binding.toggleCaptureOrientation.isEnabled = false
            binding.toggleCaptureOrientation.alpha = 0.55f
            binding.btnOrientationVertical.isEnabled = false
            binding.btnOrientationHorizontal.isEnabled = false
            binding.toggleCaptureQuality.isEnabled = false
            binding.toggleCaptureQuality.alpha = 0.55f
            binding.btnQuality720p.isEnabled = false
            binding.btnQuality1080p.isEnabled = false
            binding.toggleCaptureBitrate.isEnabled = false
            binding.toggleCaptureBitrate.alpha = 0.55f
            binding.btnBitrateAuto.isEnabled = false
            binding.btnBitrate2m.isEnabled = false
            binding.btnBitrate3m.isEnabled = false
            binding.btnBitrate5m.isEnabled = false
            binding.btnBitrate8m.isEnabled = false
            binding.btnCaptureYtAuth.isEnabled = false
            binding.inputLayoutCaptureBroadcastTitle.isEnabled = false
            binding.editCaptureBroadcastTitle.isEnabled = false
            binding.toggleCapturePrivacy.isEnabled = false
            binding.toggleCapturePrivacy.alpha = 0.55f
            binding.btnPrivacyPublic.isEnabled = false
            binding.btnPrivacyUnlisted.isEnabled = false
            binding.btnPrivacyPrivate.isEnabled = false
            binding.inputLayoutCaptureStreamKey.isEnabled = false
            binding.editCaptureStreamKey.isEnabled = false
            binding.switchCaptureMic.isEnabled = false
            binding.switchCaptureDucking.isEnabled = false
            binding.sliderStreamTtsVolume.isEnabled = false
            binding.switchCaptureCamera.isEnabled = false
            binding.btnToggleCapture.isEnabled = false
        }
        syncCameraStageUi()
        updateCaptureBitrateUi()
        updateCaptureAdvancedSummary()
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
    }

    private fun setupCaptureCardListeners() {
        binding.btnHeaderOverlayStatus.setOnClickListener {
            selectTab(TAB_GO_LIVE)
        }

        binding.btnHeaderCaptureStatus.setOnClickListener {
            selectTab(TAB_GO_LIVE)
        }

        binding.rowCaptureAdvancedToggle.setOnClickListener {
            isCaptureAdvancedExpanded = !isCaptureAdvancedExpanded
            applyCaptureAdvancedVisibility()
        }

        binding.toggleCaptureMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btn_capture_mode_live -> CaptureMode.LIVE
                R.id.btn_capture_mode_both -> CaptureMode.BOTH
                else -> CaptureMode.RECORD
            }
            ScreenCaptureManager.saveMode(this, mode)
            binding.inputLayoutCaptureStreamKey.error = null
            if (!audioPermissionNeedsSettings || ScreenCaptureManager.hasMicPermission(this)) {
                capturePrepErrorMessage = null
            }
            updateCaptureBitrateUi()
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }

        binding.toggleCaptureFrame.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveFrameFit(this, getSelectedFrameFit())
            updateCaptureAdvancedSummary()
        }

        binding.toggleCaptureOrientation.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveOrientation(this, getSelectedCaptureOrientation())
            syncCameraStageUi()
            updateCaptureAdvancedSummary()
            updateCaptureStatusUi()
        }

        binding.toggleCaptureQuality.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveQuality(this, getSelectedCaptureQuality())
            updateCaptureBitrateUi()
            updateCaptureAdvancedSummary()
            updateCaptureStatusUi()
        }

        binding.toggleCaptureBitrate.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveBitrate(this, getSelectedCaptureBitrate())
            updateCaptureBitrateUi()
            updateCaptureAdvancedSummary()
            updateCaptureStatusUi()
        }

        binding.btnCaptureYtAuth.setOnClickListener {
            if (!ScreenCaptureManager.isSupportedApi() || ytAuthInFlight || captureLaunchInFlight) {
                return@setOnClickListener
            }
            if (ScreenCaptureManager.isYouTubeSignedIn(this)) {
                signOutYouTube()
            } else {
                startYouTubeSignIn()
            }
        }

        binding.editCaptureBroadcastTitle.doAfterTextChanged {
            if (!isUpdatingCaptureUi) {
                ScreenCaptureManager.saveBroadcastTitle(this, it?.toString().orEmpty())
            }
        }

        binding.toggleCapturePrivacy.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveBroadcastPrivacy(this, getSelectedBroadcastPrivacy())
        }

        binding.editCaptureStreamKey.doAfterTextChanged {
            binding.inputLayoutCaptureStreamKey.error = null
            if (!isUpdatingCaptureUi) {
                ScreenCaptureManager.saveStreamKey(this, it?.toString().orEmpty())
            }
        }

        binding.switchCaptureMic.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingCaptureUi) return@setOnCheckedChangeListener
            if (isChecked && !ScreenCaptureManager.hasMicPermission(this)) {
                pendingCaptureStartAfterMic = false
                pendingAudioPermFromMicToggle = true
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                ScreenCaptureManager.saveMicEnabled(this, isChecked)
            }
            updateCaptureAdvancedSummary()
        }

        binding.switchCaptureDucking.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingCaptureUi) {
                ScreenCaptureManager.saveDuckingEnabled(this, isChecked)
                updateCaptureAdvancedSummary()
            }
        }

        binding.sliderStreamTtsVolume.addOnChangeListener { _, value, _ ->
            val percent = value.roundToInt().coerceIn(0, 100)
            binding.textStreamTtsVolumeValue.text =
                getString(R.string.capture_stream_tts_volume_value, percent)
            if (!isUpdatingCaptureUi) {
                TtsStreamAudioBus.setStreamVolumePercent(percent)
                if (!isSliderTracking) {
                    ScreenCaptureManager.saveStreamTtsVolume(this, percent)
                }
            }
        }

        binding.sliderStreamTtsVolume.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isSliderTracking = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                isSliderTracking = false
                val percent = slider.value.roundToInt().coerceIn(0, 100)
                ScreenCaptureManager.saveStreamTtsVolume(this@MainActivity, percent)
            }
        })

        binding.switchCaptureCamera.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingCaptureUi) return@setOnCheckedChangeListener
            if (isChecked && !cameraHasFrontHardware) {
                isUpdatingCaptureUi = true
                binding.switchCaptureCamera.isChecked = false
                isUpdatingCaptureUi = false
                Toast.makeText(this, R.string.capture_warning_no_front_camera, Toast.LENGTH_LONG).show()
                syncCameraStageUi()
                return@setOnCheckedChangeListener
            }
            if (isChecked && !ScreenCaptureManager.hasCameraPermission(this)) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return@setOnCheckedChangeListener
            }
            ScreenCaptureManager.saveCameraEnabled(this, isChecked)
            syncCameraStageUi()
            dispatchLiveCameraConfigIfActive()
        }

        binding.viewCameraStage.onPositionChanged = { posX, posY, isFinal ->
            cameraPosX = posX
            cameraPosY = posY
            syncCameraPositionLabelsAndPresets()
            if (isFinal) {
                ScreenCaptureManager.saveCameraPosition(this, posX, posY)
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (isFinal || now - lastLiveCameraUpdateMs >= 40L) {
                lastLiveCameraUpdateMs = now
                dispatchLiveCameraConfigIfActive()
            }
        }

        binding.btnCameraCornerTl.setOnClickListener { applyCameraCornerPreset(CameraPipCorner.TOP_LEFT) }
        binding.btnCameraCornerTr.setOnClickListener { applyCameraCornerPreset(CameraPipCorner.TOP_RIGHT) }
        binding.btnCameraCornerBl.setOnClickListener { applyCameraCornerPreset(CameraPipCorner.BOTTOM_LEFT) }
        binding.btnCameraCornerBr.setOnClickListener { applyCameraCornerPreset(CameraPipCorner.BOTTOM_RIGHT) }

        binding.toggleCameraSize.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveCameraSize(this, getSelectedCameraSize())
            syncCameraStageUi()
            dispatchLiveCameraConfigIfActive()
        }

        binding.switchCameraMirror.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingCaptureUi) return@setOnCheckedChangeListener
            ScreenCaptureManager.saveCameraMirror(this, isChecked)
            dispatchLiveCameraConfigIfActive()
        }

        binding.btnCaptureOpenSettings.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Open Android Settings → Apps → Baba TTS → Permissions",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnToggleCapture.setOnClickListener {
            if (!ScreenCaptureManager.isSupportedApi()) return@setOnClickListener
            if (captureLaunchInFlight || ytAuthInFlight) return@setOnClickListener
            val currentStatus = ScreenCaptureService.statusFlow.value
            if (ScreenCaptureService.isRunning || currentStatus.state.isActive) {
                ScreenCaptureManager.stopCapture(this)
                return@setOnClickListener
            }

            capturePrepErrorMessage = null
            val mode = getSelectedCaptureMode()
            ScreenCaptureManager.saveMode(this, mode)
            val signedIn = ScreenCaptureManager.isYouTubeSignedIn(this)

            if (mode.includesStream) {
                if (signedIn) {
                    val broadcastTitle = binding.editCaptureBroadcastTitle.text?.toString()?.trim()
                        .orEmpty()
                        .ifEmpty { YouTubeLiveApi.DEFAULT_BROADCAST_TITLE }
                    if (binding.editCaptureBroadcastTitle.text?.toString()?.trim().isNullOrEmpty()) {
                        isUpdatingCaptureUi = true
                        binding.editCaptureBroadcastTitle.setText(broadcastTitle)
                        isUpdatingCaptureUi = false
                    }
                    ScreenCaptureManager.saveBroadcastTitle(this, broadcastTitle)
                    ScreenCaptureManager.saveBroadcastPrivacy(this, getSelectedBroadcastPrivacy())
                } else {
                    val rawKey = binding.editCaptureStreamKey.text?.toString().orEmpty()
                    ScreenCaptureManager.saveStreamKey(this, rawKey)
                    when (val resolved = CaptureConfig.resolveStreamTarget(rawKey)) {
                        is StreamTargetResult.Valid -> binding.inputLayoutCaptureStreamKey.error = null
                        is StreamTargetResult.Invalid -> {
                            showCaptureStreamKeyError(resolved.reason)
                            return@setOnClickListener
                        }
                    }
                }
            }

            captureOverlayOffWarning = null
            captureLaunchInFlight = true
            preparingYoutubeBroadcast = mode.includesStream && signedIn
            updateCaptureStatusUi()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                // Ask before capture starts so the foreground notification (with Stop) is visible.
                pendingCaptureFlowAfterNotification = true
                captureNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                continueCaptureFlowAfterNotification()
            }
        }
    }

    private fun continueCaptureFlowAfterNotification() {
        // Internal audio capture (AudioPlaybackCapture) needs RECORD_AUDIO even with the mic off.
        if (!ScreenCaptureManager.hasMicPermission(this)) {
            pendingCaptureStartAfterMic = true
            pendingAudioPermFromMicToggle = false
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchCaptureProjectionPrompt()
        }
    }

    private fun getSelectedCaptureMode(): CaptureMode {
        return when (binding.toggleCaptureMode.checkedButtonId) {
            R.id.btn_capture_mode_live -> CaptureMode.LIVE
            R.id.btn_capture_mode_both -> CaptureMode.BOTH
            else -> CaptureMode.RECORD
        }
    }

    private fun getSelectedFrameFit(): FrameFit {
        return if (binding.toggleCaptureFrame.checkedButtonId == R.id.btn_capture_frame_fill) {
            FrameFit.FILL
        } else {
            FrameFit.FIT
        }
    }

    private fun getSelectedCaptureOrientation(): CaptureOrientation {
        return if (binding.toggleCaptureOrientation.checkedButtonId == R.id.btn_orientation_horizontal) {
            CaptureOrientation.HORIZONTAL
        } else {
            CaptureOrientation.VERTICAL
        }
    }

    private fun getSelectedCaptureQuality(): CaptureQuality {
        return if (binding.toggleCaptureQuality.checkedButtonId == R.id.btn_quality_1080p) {
            CaptureQuality.Q1080P30
        } else {
            CaptureQuality.Q720P30
        }
    }

    private fun getSelectedCaptureBitrate(): CaptureBitrate {
        return when (binding.toggleCaptureBitrate.checkedButtonId) {
            R.id.btn_bitrate_2m -> CaptureBitrate.MBPS_2
            R.id.btn_bitrate_3m -> CaptureBitrate.MBPS_3
            R.id.btn_bitrate_5m -> CaptureBitrate.MBPS_5
            R.id.btn_bitrate_8m -> CaptureBitrate.MBPS_8
            else -> CaptureBitrate.AUTO
        }
    }

    private fun getSelectedBroadcastPrivacy(): BroadcastPrivacy {
        return when (binding.toggleCapturePrivacy.checkedButtonId) {
            R.id.btn_privacy_unlisted -> BroadcastPrivacy.UNLISTED
            R.id.btn_privacy_private -> BroadcastPrivacy.PRIVATE
            else -> BroadcastPrivacy.PUBLIC
        }
    }

    private fun getSelectedCameraSize(): CameraPipSize {
        return when (binding.toggleCameraSize.checkedButtonId) {
            R.id.btn_camera_size_small -> CameraPipSize.SMALL
            R.id.btn_camera_size_large -> CameraPipSize.LARGE
            else -> CameraPipSize.MEDIUM
        }
    }

    private fun applyCameraCornerPreset(corner: CameraPipCorner) {
        if (isUpdatingCaptureUi) return
        cameraPosX = corner.posX
        cameraPosY = corner.posY
        ScreenCaptureManager.saveCameraPosition(this, cameraPosX, cameraPosY)
        syncCameraStageUi()
        dispatchLiveCameraConfigIfActive()
    }

    private fun syncCameraStageUi(hasFrontHardwareOverride: Boolean? = null) {
        val supported = ScreenCaptureManager.isSupportedApi()
        cameraHasFrontHardware = hasFrontHardwareOverride ?: ScreenCaptureManager.peekFrontCameraAvailable(this)
        val cameraEnabled = binding.switchCaptureCamera.isChecked && cameraHasFrontHardware && supported
        binding.cameraConfigContainer.visibility = if (cameraEnabled) View.VISIBLE else View.GONE
        binding.textCaptureCameraHelper.text = getString(
            if (cameraHasFrontHardware) R.string.helper_capture_camera_off
            else R.string.helper_capture_camera_unavailable
        )

        val size = getSelectedCameraSize()
        val orientation = getSelectedCaptureOrientation()
        binding.viewCameraStage.orientation = orientation
        binding.viewCameraStage.pipSize = size
        binding.viewCameraStage.setNormalizedPosition(cameraPosX, cameraPosY)
        syncCameraPositionLabelsAndPresets()
    }

    private fun syncCameraPositionLabelsAndPresets() {
        val size = getSelectedCameraSize()
        val corner = CaptureConfig.cornerForPosition(cameraPosX, cameraPosY)
        isUpdatingCaptureUi = true
        val targetBtnId = when (corner) {
            CameraPipCorner.TOP_LEFT -> R.id.btn_camera_corner_tl
            CameraPipCorner.TOP_RIGHT -> R.id.btn_camera_corner_tr
            CameraPipCorner.BOTTOM_LEFT -> R.id.btn_camera_corner_bl
            CameraPipCorner.BOTTOM_RIGHT -> R.id.btn_camera_corner_br
            CameraPipCorner.CUSTOM -> View.NO_ID
        }
        if (targetBtnId == View.NO_ID) {
            binding.toggleCameraCorner.clearChecked()
        } else if (binding.toggleCameraCorner.checkedButtonId != targetBtnId) {
            binding.toggleCameraCorner.check(targetBtnId)
        }
        isUpdatingCaptureUi = false

        val posLabel = if (corner == CameraPipCorner.CUSTOM) {
            "Custom (${(cameraPosX * 100).roundToInt()}%, ${(cameraPosY * 100).roundToInt()}%)"
        } else {
            corner.shortName
        }
        binding.textCameraPositionValue.text = "$posLabel · ${size.shortName}"
    }

    private fun dispatchLiveCameraConfigIfActive() {
        val status = ScreenCaptureService.statusFlow.value
        if (!ScreenCaptureService.isRunning && !status.state.isActive) {
            pendingLiveCameraSeq = -1L
            return
        }
        val allowed = binding.switchCaptureCamera.isChecked &&
            ScreenCaptureManager.hasCameraPermission(this) &&
            cameraHasFrontHardware
        pendingLiveCameraSeq = if (allowed && !status.cameraActive) ScreenCaptureService.statusSeq else -1L
        ScreenCaptureManager.updateCameraConfig(
            context = this,
            enabled = allowed,
            size = getSelectedCameraSize(),
            posX = cameraPosX,
            posY = cameraPosY,
            mirror = binding.switchCameraMirror.isChecked
        )
    }

    private fun launchCaptureProjectionPrompt() {
        if (!ScreenCaptureManager.hasMicPermission(this)) {
            captureLaunchInFlight = false
            preparingYoutubeBroadcast = false
            captureOverlayOffWarning = null
            capturePrepErrorMessage = getString(R.string.capture_error_audio_permission)
            updateCaptureStatusUi()
            return
        }
        val mode = getSelectedCaptureMode()
        if (mode.includesStream && ScreenCaptureManager.isYouTubeSignedIn(this)) {
            captureOverlayOffWarning = null
            updateCaptureStatusUi()
            ensureTokenAndPrepareYouTubeBroadcast()
        } else {
            launchProjectionPromptIntent()
        }
    }

    private fun launchProjectionPromptIntent() {
        captureOverlayOffWarning = if (!FloatingOverlayService.isRunning) {
            getString(R.string.capture_warning_overlay_off).also { msg ->
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        } else {
            null
        }
        updateCaptureStatusUi()
        captureProjectionLauncher.launch(ScreenCaptureManager.createScreenCaptureIntent(this))
    }

    private fun startYouTubeSignIn() {
        ytAuthErrorMessage = null
        ytAuthInFlight = true
        ytAuthPendingPurpose = YtAuthPurpose.SIGN_IN
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
        requestYouTubeAuthorization(YtAuthPurpose.SIGN_IN)
    }

    private fun signOutYouTube() {
        val tokenToClear = ytAccessToken
        val accountToRevoke = ytAccount
        ytAccessToken = null
        ytAccount = null
        ytAuthErrorMessage = null
        capturePrepErrorMessage = null
        pendingYoutubeStreamUrl = null
        pendingYoutubeBroadcastId = null
        ScreenCaptureManager.clearYouTubeSignIn(this)
        YouTubeAuthHelper.revokeAccessBestEffort(this, accountToRevoke, tokenToClear)
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
    }

    private fun requestYouTubeAuthorization(purpose: YtAuthPurpose) {
        ytAuthPendingPurpose = purpose
        Identity.getAuthorizationClient(this)
            .authorize(YouTubeAuthHelper.buildAuthorizationRequest())
            .addOnSuccessListener { authResult ->
                if (isFinishing || isDestroyed) return@addOnSuccessListener
                if (authResult.hasResolution()) {
                    val pendingIntent = authResult.pendingIntent
                    if (pendingIntent != null) {
                        try {
                            ytAwaitingLauncher = true
                            ytAuthResolutionLauncher.launch(
                                IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                            )
                        } catch (e: IntentSender.SendIntentException) {
                            handleYouTubeAuthFailure(YouTubeAuthHelper.mapAuthFailureMessage(e))
                        }
                    } else {
                        handleYouTubeAuthFailure("Google sign-in couldn't open the consent screen.")
                    }
                } else {
                    val token = authResult.accessToken
                    if (token.isNullOrBlank()) {
                        handleYouTubeAuthFailure("Google sign-in did not return an access token.")
                    } else {
                        ytAccessToken = token
                        ytAccount = authResult.toGoogleSignInAccount()?.account
                        onYouTubeAccessTokenAcquired(token, fromResolution = false)
                    }
                }
            }
            .addOnFailureListener { e ->
                if (isFinishing || isDestroyed) return@addOnFailureListener
                handleYouTubeAuthFailure(YouTubeAuthHelper.mapAuthFailureMessage(e))
            }
    }

    /** [fromResolution] is true when the token came from Google's consent screen. */
    private fun onYouTubeAccessTokenAcquired(token: String, fromResolution: Boolean) {
        when (ytAuthPendingPurpose) {
            YtAuthPurpose.SIGN_IN -> fetchSignedInChannelInfo(token)
            // Only suppress another consent prompt if the user just saw one; a silent cached
            // token that turns out dead may still need the consent screen once.
            YtAuthPurpose.START_CAPTURE ->
                prepareYouTubeBroadcastOnWorker(
                    token,
                    allowInteractiveReauth = !fromResolution && !ytReauthAttempted
                )
        }
    }

    private fun handleYouTubeAuthFailure(message: String) {
        ytAuthInFlight = false
        ytAwaitingLauncher = false
        if (ytAuthPendingPurpose == YtAuthPurpose.SIGN_IN) {
            ytAccessToken = null
            ytAccount = null
        }
        if (ytAuthPendingPurpose == YtAuthPurpose.START_CAPTURE) {
            preparingYoutubeBroadcast = false
            captureLaunchInFlight = false
            captureOverlayOffWarning = null
            capturePrepErrorMessage = message
        } else {
            ytAuthErrorMessage = message
        }
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
    }

    private fun fetchSignedInChannelInfo(initialToken: String) {
        try {
            youtubeApiExecutor.execute {
                try {
                    val (channel, finalToken) = youTubeLiveApi.executeWithAuthRetry(
                        initialToken = initialToken,
                        refreshTokenSilently = { failed ->
                            YouTubeAuthHelper.authorizeSilentlyBlocking(applicationContext, failed)
                        }
                    ) { token ->
                        youTubeLiveApi.fetchOwnChannel(token)
                    }
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        ytAccessToken = finalToken
                        ytAuthInFlight = false
                        ytAuthErrorMessage = null
                        ScreenCaptureManager.saveYouTubeSignIn(this, channel.id, channel.title)

                        val uiChannelText = binding.editYtChannelId.text?.toString()
                        if (YouTubeAuthHelper.fillOverlayChannelIdIfEmpty(prefs, channel.id, uiChannelText)) {
                            isUpdatingYouTubeUi = true
                            binding.editYtChannelId.setText(channel.id)
                            isUpdatingYouTubeUi = false
                            updateYouTubeStatusUi()
                            if (FloatingOverlayService.isRunning) {
                                broadcastConfigUpdate(includeAzureFields = false)
                            }
                        }

                        updateCaptureYouTubeUi()
                        updateCaptureStatusUi()
                    }
                } catch (e: Exception) {
                    val msg = (e as? YouTubeApiException)?.message
                        ?: YouTubeAuthHelper.mapAuthFailureMessage(e)
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        ytAccessToken = null
                        handleYouTubeAuthFailure(msg)
                    }
                }
            }
        } catch (_: Exception) {
            handleYouTubeAuthFailure("Unable to start YouTube sign-in request.")
        }
    }

    private fun ensureTokenAndPrepareYouTubeBroadcast() {
        ytReauthAttempted = false
        preparingYoutubeBroadcast = true
        captureLaunchInFlight = true
        capturePrepErrorMessage = null

        val cachedToken = ytAccessToken
        if (!cachedToken.isNullOrBlank()) {
            updateCaptureStatusUi()
            prepareYouTubeBroadcastOnWorker(cachedToken)
        } else {
            ytAuthInFlight = true
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
            requestYouTubeAuthorization(YtAuthPurpose.START_CAPTURE)
        }
    }

    private fun prepareYouTubeBroadcastOnWorker(initialToken: String, allowInteractiveReauth: Boolean = true) {
        val title = ScreenCaptureManager.loadBroadcastTitle(this)
        val privacy = ScreenCaptureManager.loadBroadcastPrivacy(this)
        val existingStreamId = ScreenCaptureManager.loadYouTubeLiveStreamId(this)

        try {
            youtubeApiExecutor.execute {
                try {
                    val prepared = youTubeLiveApi.prepareLiveBroadcast(
                        initialToken = initialToken,
                        refreshTokenSilently = { failed ->
                            val refreshed = YouTubeAuthHelper.authorizeSilentlyBlocking(applicationContext, failed)
                            if (!refreshed.isNullOrBlank()) {
                                ytAccessToken = refreshed
                            }
                            refreshed
                        },
                        existingStreamId = existingStreamId,
                        title = title,
                        privacyStatus = privacy,
                        onStreamCreated = { newStreamId ->
                            ScreenCaptureManager.saveYouTubeLiveStreamId(applicationContext, newStreamId)
                        }
                    )
                    ytResultHandler.post {
                        if (isFinishing || isDestroyed) {
                            // Nobody will stream to it; remove it so it doesn't linger as "upcoming".
                            deleteBroadcastDetached(applicationContext, prepared.broadcastId)
                            return@post
                        }
                        ytAuthInFlight = false
                        pendingYoutubeStreamUrl = prepared.rtmpsUrl
                        pendingYoutubeBroadcastId = prepared.broadcastId
                        ytAwaitingLauncher = true
                        launchProjectionPromptIntent()
                    }
                } catch (e: Exception) {
                    val msg = (e as? YouTubeApiException)?.message
                        ?: "Failed to create YouTube broadcast."
                    val unauthorized = (e as? YouTubeApiException)?.reason == YouTubeErrorReason.UNAUTHORIZED
                    ytResultHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        if (unauthorized) {
                            // The cached token is dead and silent refresh failed: drop it so the
                            // next attempt asks Google again (with consent UI if needed).
                            ytAccessToken = null
                            if (allowInteractiveReauth) {
                                ytReauthAttempted = true
                                ytAuthInFlight = true
                                updateCaptureYouTubeUi()
                                requestYouTubeAuthorization(YtAuthPurpose.START_CAPTURE)
                                return@post
                            }
                        }
                        ytAuthInFlight = false
                        preparingYoutubeBroadcast = false
                        captureLaunchInFlight = false
                        captureOverlayOffWarning = null
                        capturePrepErrorMessage = msg
                        updateCaptureYouTubeUi()
                        updateCaptureStatusUi()
                    }
                }
            }
        } catch (_: Exception) {
            ytAuthInFlight = false
            preparingYoutubeBroadcast = false
            captureLaunchInFlight = false
            captureOverlayOffWarning = null
            capturePrepErrorMessage = "Unable to start YouTube broadcast preparation."
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }
    }

    private fun updateCaptureYouTubeUi() {
        val signedIn = ScreenCaptureManager.isYouTubeSignedIn(this)
        val mode = getSelectedCaptureMode()
        binding.layoutCaptureStreamDestination.visibility =
            if (mode.includesStream) View.VISIBLE else View.GONE

        if (signedIn) {
            val channelTitle = ScreenCaptureManager.loadYouTubeChannelTitle(this)
                .ifBlank { ScreenCaptureManager.loadYouTubeChannelId(this) }
            binding.textCaptureYtAccount.text =
                getString(R.string.capture_yt_account_signed_in, channelTitle)
            binding.btnCaptureYtAuth.text = getString(R.string.btn_yt_sign_out)
            binding.btnCaptureYtAuth.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_card_light)
            )
            binding.btnCaptureYtAuth.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_card_border)
            )
            binding.btnCaptureYtAuth.strokeWidth = dpToPx(1)
            binding.btnCaptureYtAuth.setTextColor(
                ContextCompat.getColor(this, R.color.baba_text_primary)
            )
            binding.inputLayoutCaptureStreamKey.visibility = View.GONE
            binding.captureYtBroadcastSection.visibility =
                if (mode.includesStream) View.VISIBLE else View.GONE
        } else {
            binding.textCaptureYtAccount.text = getString(R.string.capture_yt_account_signed_out)
            binding.btnCaptureYtAuth.text = getString(
                if (ytAuthInFlight) R.string.btn_yt_signing_in else R.string.btn_yt_sign_in
            )
            binding.btnCaptureYtAuth.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_accent_soft)
            )
            binding.btnCaptureYtAuth.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_primary_soft_border)
            )
            binding.btnCaptureYtAuth.strokeWidth = dpToPx(1)
            binding.btnCaptureYtAuth.setTextColor(
                ContextCompat.getColor(this, R.color.baba_accent_text)
            )
            binding.captureYtBroadcastSection.visibility = View.GONE
            binding.inputLayoutCaptureStreamKey.visibility =
                if (mode.includesStream) View.VISIBLE else View.GONE
        }

        if (!ytAuthErrorMessage.isNullOrBlank()) {
            binding.textCaptureYtError.text = ytAuthErrorMessage
            binding.textCaptureYtError.visibility = View.VISIBLE
        } else {
            binding.textCaptureYtError.visibility = View.GONE
        }
    }

    private fun updateCaptureStatusUi() {
        if (!ScreenCaptureManager.isSupportedApi()) {
            binding.pillCaptureStatus.text = getString(R.string.capture_pill_unsupported)
            binding.pillCaptureStatus.setTextColor(ContextCompat.getColor(this, R.color.baba_warning_text))
            binding.pillCaptureStatus.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.baba_warning_bg))
            val unsupportedText = getString(R.string.capture_pill_unsupported)
            binding.pillHeaderCaptureStatus.text = unsupportedText
            binding.pillHeaderCaptureStatus.setTextColor(ContextCompat.getColor(this, R.color.baba_warning_text))
            binding.pillHeaderCaptureStatus.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.baba_warning_bg))
            binding.btnHeaderCaptureStatus.contentDescription =
                getString(R.string.cd_header_capture_pill, unsupportedText)
            binding.textCaptureStatus.text = getString(R.string.capture_status_unsupported)
            binding.btnToggleCapture.text = getString(R.string.btn_start_capture)
            updateHeaderSubtitle()
            return
        }

        val status = ScreenCaptureService.statusFlow.value
        val serviceActive = ScreenCaptureService.isRunning || status.state.isActive
        // Clear the in-flight lock once the service is active or has emitted any status since launch
        // (covers broadcasts missed while this activity was stopped, and process restarts).
        if (serviceActive ||
            (captureLaunchSeq >= 0 && ScreenCaptureService.statusSeq != captureLaunchSeq)
        ) {
            captureLaunchInFlight = false
            preparingYoutubeBroadcast = false
            captureLaunchSeq = -1L
        }
        val active = serviceActive
        val showOpenSettings = audioPermissionNeedsSettings &&
            !ScreenCaptureManager.hasMicPermission(this) &&
            !active &&
            !captureLaunchInFlight
        val prepError = when {
            active || captureLaunchInFlight -> null
            showOpenSettings -> getString(R.string.capture_error_audio_permission)
            else -> capturePrepErrorMessage
        }

        val pillText: String
        val pillBgColor: Int
        val pillTextColor: Int
        when {
            captureLaunchInFlight && !active -> {
                pillText = getString(R.string.capture_pill_preparing)
                pillBgColor = R.color.baba_accent_soft
                pillTextColor = R.color.baba_accent_text
            }
            prepError != null -> {
                pillText = getString(R.string.capture_pill_error)
                pillBgColor = R.color.baba_error_soft
                pillTextColor = R.color.baba_error_text
            }
            status.state == CaptureState.PREPARING -> {
                pillText = getString(R.string.capture_pill_preparing)
                pillBgColor = R.color.baba_accent_soft
                pillTextColor = R.color.baba_accent_text
            }
            status.state == CaptureState.RECORDING -> {
                pillText = getString(R.string.capture_pill_recording)
                pillBgColor = R.color.baba_live_soft
                pillTextColor = R.color.baba_live_text
            }
            status.state == CaptureState.LIVE -> {
                pillText = getString(R.string.capture_pill_live)
                pillBgColor = R.color.baba_live_soft
                pillTextColor = R.color.baba_live_text
            }
            status.state == CaptureState.RECONNECTING -> {
                pillText = getString(R.string.capture_pill_reconnecting)
                pillBgColor = R.color.baba_warning_bg
                pillTextColor = R.color.baba_warning_text
            }
            status.state == CaptureState.ERROR -> {
                pillText = getString(R.string.capture_pill_error)
                pillBgColor = R.color.baba_error_soft
                pillTextColor = R.color.baba_error_text
            }
            else -> {
                pillText = getString(R.string.capture_pill_off)
                pillBgColor = R.color.baba_surface_inset
                pillTextColor = R.color.baba_text_secondary
            }
        }

        binding.pillCaptureStatus.text = pillText
        binding.pillCaptureStatus.setTextColor(ContextCompat.getColor(this, pillTextColor))
        binding.pillCaptureStatus.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, pillBgColor))
        binding.pillHeaderCaptureStatus.text = pillText
        binding.pillHeaderCaptureStatus.setTextColor(ContextCompat.getColor(this, pillTextColor))
        binding.pillHeaderCaptureStatus.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, pillBgColor))
        binding.btnHeaderCaptureStatus.contentDescription =
            getString(R.string.cd_header_capture_pill, pillText)
        updateCaptureAdvancedSummary()
        updateHeaderSubtitle()
        val selectedQuality = getSelectedCaptureQuality()
        val selectedBitrate = getSelectedCaptureBitrate()
        val readyVideoConfig = CaptureConfig.videoConfigForOrientation(
            getSelectedCaptureOrientation(),
            selectedQuality,
            selectedBitrate
        )
        val readyBitrateLabel = if (selectedBitrate.isAdaptive) {
            "Auto ${CaptureConfig.formatBitrateMbps(readyVideoConfig.bitrateBps)}"
        } else {
            CaptureConfig.formatBitrateMbps(readyVideoConfig.bitrateBps)
        }
        binding.textCaptureStatus.text = when {
            captureLaunchInFlight && !active -> getString(
                if (preparingYoutubeBroadcast) R.string.capture_status_creating_broadcast
                else R.string.capture_status_starting
            )
            prepError != null -> prepError
            status.state == CaptureState.IDLE && status.savedFileName == null ->
                getString(
                    R.string.capture_status_ready,
                    readyVideoConfig.width,
                    readyVideoConfig.height,
                    readyVideoConfig.fps,
                    readyBitrateLabel
                )
            else -> status.message
        }
        val isErrorStatus = !captureLaunchInFlight &&
            (prepError != null || (!active && status.state == CaptureState.ERROR))
        binding.textCaptureStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (isErrorStatus) R.color.baba_error_text else R.color.baba_text_secondary
            )
        )

        val overlayOffActive = active && !FloatingOverlayService.isRunning
        val overlayOffActiveMsg = getString(R.string.capture_warning_overlay_off_active)
        val primaryWarning = when {
            overlayOffActive -> overlayOffActiveMsg
            !status.warningMessage.isNullOrBlank() -> {
                if (FloatingOverlayService.isRunning && status.warningMessage == overlayOffActiveMsg) {
                    null
                } else {
                    status.warningMessage
                }
            }
            captureLaunchInFlight && !FloatingOverlayService.isRunning -> captureOverlayOffWarning
            else -> null
        }
        val camWarn = status.cameraWarning?.takeIf { it.isNotBlank() && it != primaryWarning }
        val warningText = listOfNotNull(primaryWarning, camWarn).joinToString("\n")
        if (warningText.isNotBlank()) {
            binding.textCaptureWarning.text = warningText
            binding.textCaptureWarning.visibility = View.VISIBLE
        } else {
            binding.textCaptureWarning.visibility = View.GONE
        }

        binding.btnCaptureOpenSettings.visibility = if (showOpenSettings) View.VISIBLE else View.GONE

        binding.btnToggleCapture.text = getString(
            if (active) R.string.btn_stop_capture else R.string.btn_start_capture
        )
        if (active) {
            binding.btnToggleCapture.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_live)
            )
            binding.btnToggleCapture.setTextColor(
                ContextCompat.getColor(this, android.R.color.white)
            )
            binding.btnToggleCapture.strokeWidth = 0
        } else {
            binding.btnToggleCapture.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_brand_cyan)
            )
            binding.btnToggleCapture.setTextColor(
                ContextCompat.getColor(this, R.color.baba_ink)
            )
            binding.btnToggleCapture.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_ink)
            )
            binding.btnToggleCapture.strokeWidth = (1.5f * resources.displayMetrics.density).roundToInt()
        }

        val enableInputs = !active && !captureLaunchInFlight
        val controlAlpha = if (enableInputs) 1f else 0.55f
        binding.toggleCaptureMode.isEnabled = enableInputs
        binding.toggleCaptureMode.alpha = controlAlpha
        binding.btnCaptureModeRecord.isEnabled = enableInputs
        binding.btnCaptureModeLive.isEnabled = enableInputs
        binding.btnCaptureModeBoth.isEnabled = enableInputs
        binding.toggleCaptureFrame.isEnabled = enableInputs
        binding.toggleCaptureFrame.alpha = controlAlpha
        binding.btnCaptureFrameFit.isEnabled = enableInputs
        binding.btnCaptureFrameFill.isEnabled = enableInputs
        binding.toggleCaptureOrientation.isEnabled = enableInputs
        binding.toggleCaptureOrientation.alpha = controlAlpha
        binding.btnOrientationVertical.isEnabled = enableInputs
        binding.btnOrientationHorizontal.isEnabled = enableInputs
        binding.toggleCaptureQuality.isEnabled = enableInputs
        binding.toggleCaptureQuality.alpha = controlAlpha
        binding.btnQuality720p.isEnabled = enableInputs
        binding.btnQuality1080p.isEnabled = enableInputs
        binding.toggleCaptureBitrate.isEnabled = enableInputs
        binding.toggleCaptureBitrate.alpha = controlAlpha
        binding.btnBitrateAuto.isEnabled = enableInputs
        binding.btnBitrate2m.isEnabled = enableInputs
        binding.btnBitrate3m.isEnabled = enableInputs
        binding.btnBitrate5m.isEnabled = enableInputs
        binding.btnBitrate8m.isEnabled = enableInputs
        binding.btnCaptureYtAuth.isEnabled = enableInputs && !ytAuthInFlight
        binding.inputLayoutCaptureBroadcastTitle.isEnabled = enableInputs
        binding.editCaptureBroadcastTitle.isEnabled = enableInputs
        binding.toggleCapturePrivacy.isEnabled = enableInputs
        binding.toggleCapturePrivacy.alpha = controlAlpha
        binding.btnPrivacyPublic.isEnabled = enableInputs
        binding.btnPrivacyUnlisted.isEnabled = enableInputs
        binding.btnPrivacyPrivate.isEnabled = enableInputs
        binding.inputLayoutCaptureStreamKey.isEnabled = enableInputs
        binding.editCaptureStreamKey.isEnabled = enableInputs
        binding.switchCaptureMic.isEnabled = enableInputs
        binding.switchCaptureDucking.isEnabled = enableInputs
        // Stream TTS Volume & Facecam PiP controls stay adjustable live while streaming or recording.
        binding.sliderStreamTtsVolume.isEnabled = ScreenCaptureManager.isSupportedApi()
        cameraHasFrontHardware = ScreenCaptureManager.peekFrontCameraAvailable(this)
        val cameraUiEnabled = ScreenCaptureManager.isSupportedApi() &&
            cameraHasFrontHardware &&
            !captureLaunchInFlight
        val awaitingLiveRestart = pendingLiveCameraSeq >= 0L &&
            ScreenCaptureService.statusSeq <= pendingLiveCameraSeq
        if (active &&
            !awaitingLiveRestart &&
            binding.switchCaptureCamera.isChecked &&
            !status.cameraActive &&
            !status.cameraWarning.isNullOrBlank()
        ) {
            isUpdatingCaptureUi = true
            binding.switchCaptureCamera.isChecked = false
            isUpdatingCaptureUi = false
        }
        binding.switchCaptureCamera.isEnabled = cameraUiEnabled
        binding.viewCameraStage.isEnabled = cameraUiEnabled
        binding.toggleCameraCorner.isEnabled = cameraUiEnabled
        binding.btnCameraCornerTl.isEnabled = cameraUiEnabled
        binding.btnCameraCornerTr.isEnabled = cameraUiEnabled
        binding.btnCameraCornerBl.isEnabled = cameraUiEnabled
        binding.btnCameraCornerBr.isEnabled = cameraUiEnabled
        binding.toggleCameraSize.isEnabled = cameraUiEnabled
        binding.btnCameraSizeSmall.isEnabled = cameraUiEnabled
        binding.btnCameraSizeMedium.isEnabled = cameraUiEnabled
        binding.btnCameraSizeLarge.isEnabled = cameraUiEnabled
        binding.switchCameraMirror.isEnabled = cameraUiEnabled
        syncCameraStageUi(cameraHasFrontHardware)
        // While a start request is in flight, block a second tap (button stays Start/Stop otherwise).
        binding.btnToggleCapture.isEnabled = !captureLaunchInFlight && !ytAuthInFlight
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }
}
