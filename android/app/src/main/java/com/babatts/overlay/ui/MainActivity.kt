package com.babatts.overlay.ui

import androidx.lifecycle.Lifecycle
import com.babatts.overlay.capture.RnNoise
import com.babatts.overlay.capture.MicNoiseMode
import com.babatts.overlay.capture.MicAudioControls
import com.babatts.overlay.capture.youtube.YouTubeBroadcastInfo
import com.babatts.overlay.capture.BroadcastCategory
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Outline
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.text.StaticLayout
import android.widget.TextView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.Formatter
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import com.babatts.overlay.R
import com.babatts.overlay.capture.BroadcastPrivacy
import com.babatts.overlay.capture.CameraFacing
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
import com.babatts.overlay.capture.TtsSpeakingState
import com.babatts.overlay.capture.TtsStreamAudioBus
import com.babatts.overlay.ui.preview.CompositionMath
import com.babatts.overlay.ui.preview.OverlayTextStyle
import com.babatts.overlay.ui.preview.PreviewInputs
import com.babatts.overlay.ui.preview.StreamPreviewController
import com.babatts.overlay.capture.youtube.BrowserLauncher
import com.babatts.overlay.capture.youtube.YouTubeApiException
import com.babatts.overlay.capture.youtube.YouTubeAuthHelper
import com.babatts.overlay.capture.youtube.YouTubeErrorReason
import com.babatts.overlay.capture.youtube.YouTubeLiveApi
import com.babatts.overlay.capture.youtube.YouTubeOAuth
import com.babatts.overlay.databinding.ActivityMainBinding
import com.babatts.overlay.databinding.DialogSettingsBinding
import com.babatts.overlay.databinding.DialogUpdateProgressBinding
import com.babatts.overlay.update.AppUpdater
import com.babatts.overlay.update.ReleaseInfo
import com.babatts.overlay.update.UpdateEvents
import com.babatts.overlay.update.UpdateException
import com.babatts.overlay.service.FloatingOverlayService
import com.babatts.overlay.tts.AzureTtsClient
import com.babatts.overlay.tts.BabaSpeechEngine
import com.babatts.overlay.youtube.YouTubeChatPoller
import com.babatts.overlay.youtube.YouTubeMessageParser
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.File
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
        private const val STATE_YT_BROWSER_OPEN = "state_yt_browser_open"
        private const val STATE_YT_ACTIVE_BROWSER_STATE = "state_yt_active_browser_state"
        private const val STATE_YT_PENDING_URL = "state_yt_pending_url"
        private const val STATE_YT_PENDING_BROADCAST = "state_yt_pending_broadcast"
        private const val STATE_YT_PENDING_CREATED_BY_APP = "state_yt_pending_created_by_app"
        private const val STATE_USE_EXISTING_BROADCAST = "state_use_existing_broadcast"
        private const val STATE_EXISTING_BROADCAST = "state_existing_broadcast"
        private const val STATE_CHAT_OPTIONS_EXPANDED = "state_chat_options_expanded"
        private const val STATE_AUDIO_PERM_NEEDS_SETTINGS = "state_audio_perm_needs_settings"
        private const val STATE_CAPTURE_OVERLAY_OFF_WARNING = "state_capture_overlay_off_warning"
        private const val STATE_CAPTURE_PREP_ERROR = "state_capture_prep_error"
        private const val STATE_ACTIVE_TAB = "state_active_tab"
        private const val STATE_CAPTURE_ADVANCED_EXPANDED = "state_capture_advanced_expanded"
        private const val STATE_PREVIEW_THEME_INDEX = "state_preview_theme_index"
        private const val STATE_LOOKUP_ERROR = "state_lookup_error"
        private const val STATE_YT_AUTH_ERROR = "state_yt_auth_error"
        private const val STATE_AZURE_CONFIG_EXPANDED = "state_azure_config_expanded"

        /** Opened from the capture notification: ask before ending the stream. */
        const val ACTION_CONFIRM_END_STREAM = "com.babatts.overlay.CONFIRM_END_STREAM"
        /** Google's sign-in answer, forwarded by YouTubeAuthRedirectActivity. */
        const val ACTION_YOUTUBE_AUTH_REDIRECT = "com.babatts.overlay.YOUTUBE_AUTH_REDIRECT"

        private const val TAB_GO_LIVE = 0
        private const val TAB_VOICE = 1
        private const val TAB_OVERLAY = 2

        /** Differs after process death, so a start request saved by a dead process is not restored. */
        private val PROCESS_TOKEN: String = java.util.UUID.randomUUID().toString()

        internal enum class StreamKeyChatState {
            CHAT_OFF,
            DRAFT_PENDING,
            SAVED_CUSTOM,
            SIGNED_IN_CHANNEL,
            MISSING_CHANNEL
        }

        internal data class StreamKeyChatHint(
            val state: StreamKeyChatState,
            val arg: String = ""
        )

        internal fun resolveStreamKeyChatHint(
            chatEnabled: Boolean,
            savedChannelInput: String,
            draftChannelInput: String,
            signedIn: Boolean,
            ownChannelTitle: String
        ): StreamKeyChatHint {
            val saved = savedChannelInput.trim()
            val draft = draftChannelInput.trim()
            if (!chatEnabled) return StreamKeyChatHint(StreamKeyChatState.CHAT_OFF)
            return when {
                draft.isNotEmpty() && draft != saved ->
                    StreamKeyChatHint(StreamKeyChatState.DRAFT_PENDING, draft)
                saved.isNotEmpty() ->
                    StreamKeyChatHint(StreamKeyChatState.SAVED_CUSTOM, saved)
                signedIn ->
                    StreamKeyChatHint(StreamKeyChatState.SIGNED_IN_CHANNEL, ownChannelTitle)
                else ->
                    StreamKeyChatHint(StreamKeyChatState.MISSING_CHANNEL)
            }
        }

        internal fun formatAzureSummary(region: String, key: String): String {
            val cleanRegion = region.trim().ifEmpty { AzureTtsClient.DEFAULT_REGION }
            return "$cleanRegion · ${if (key.isNotBlank()) "Key saved" else "No key"}"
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

    private lateinit var streamPreview: StreamPreviewController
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
    private var cameraHasHardware = false
    private var pendingLiveCameraSeq = -1L
    /** Id of a live mic request the service has not answered yet, or 0. */
    private var pendingMicRequestId = 0L
    /** True from Start tap until the capture service reports a state (or the flow is cancelled). */
    private var captureLaunchInFlight = false
        set(value) {
            if (field != value) {
                field = value
                if (::streamPreview.isInitialized) streamPreview.refresh()
            }
        }
    /** [ScreenCaptureService.statusSeq] when the service was started; -1 while permissions are pending. */
    private var captureLaunchSeq = -1L

    private val lookupExecutor = Executors.newSingleThreadExecutor()
    private val youtubeApiExecutor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    /** The update check or download in progress, if any. */
    @Volatile private var updater: AppUpdater? = null
    private val updateEventsListener = object : UpdateEvents.Listener {
        override fun onUpdateConfirm(intent: Intent) {
            // Installing closes the app, which would end a recording or stream started meanwhile.
            if (isCaptureActive()) {
                showUpdateMessage(getString(R.string.update_busy))
                return
            }
            try {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: RuntimeException) {
                showUpdateError(R.string.update_error_install)
            }
        }

        override fun onUpdateFailure(messageRes: Int) = showUpdateError(messageRes)
    }
    /** Shown again once the user returns from allowing installs, so they tap Update now themselves. */
    private var updateAwaitingPermission: ReleaseInfo? = null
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
    /** Google's sign-in page is open in an external browser; returning without a redirect resets UI. */
    private var ytBrowserAuthOpen = false
    /** OAuth state token of the active browser hand-off, or null once timed out / completed. */
    private var ytActiveBrowserState: String? = null
    private var ytBrowserPickerDialog: AlertDialog? = null
    private var ytAuthInFlight = false
    private var ytAuthPendingPurpose = YtAuthPurpose.SIGN_IN
    private var ytAuthErrorMessage: String? = null
    private var ytChannelSheet: BottomSheetDialog? = null
    private var preparingYoutubeBroadcast = false
    private var capturePrepErrorMessage: String? = null
    private var captureOverlayOffWarning: String? = null
    private var audioPermissionNeedsSettings = false
    private var pendingYoutubeStreamUrl: String? = null
    private var pendingYoutubeBroadcastId: String? = null
    /** Only a broadcast this app created may ever be deleted. */
    private var pendingBroadcastCreatedByApp = false
    private var useExistingBroadcast = false
    private var existingBroadcastId: String? = null
    private var existingBroadcastLabel: String? = null
    private var existingBroadcastSharedWith: String? = null
    private var loadingBroadcasts = false
    private var useStreamKey = false
    private var chatOptionsExpanded = false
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
        val hasHardware = ScreenCaptureManager.peekCameraAvailable(this)
        cameraHasHardware = hasHardware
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

    private val ytBrowserCancelRunnable = Runnable {
        if (!ytBrowserAuthOpen) return@Runnable
        // Reset UI without wiping pending OAuth state: switching briefly back from the external
        // browser must still allow a late redirect if the user finishes sign-in in the browser.
        resetYouTubeAuthFlow(
            message = getString(R.string.yt_sign_in_incomplete),
            cancelPending = false
        )
    }

    private val captureProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        ytAwaitingLauncher = false
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            if (!ScreenCaptureManager.hasMicPermission(this)) {
                discardPendingBroadcast()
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
            val createdByApp = pendingBroadcastCreatedByApp
            val micEnabled = binding.switchCaptureMic.isChecked && ScreenCaptureManager.hasMicPermission(this)
            var youtubeBroadcastId: String? = null
            val streamUrl = if (mode.includesStream) {
                if (isStreamingToSignedInChannel()) {
                    val preparedUrl = pendingYoutubeStreamUrl
                    youtubeBroadcastId = pendingYoutubeBroadcastId
                    pendingYoutubeStreamUrl = null
                    pendingYoutubeBroadcastId = null
                    pendingBroadcastCreatedByApp = false
                    if (preparedUrl.isNullOrBlank() || youtubeBroadcastId.isNullOrBlank()) {
                        captureLaunchInFlight = false
                        preparingYoutubeBroadcast = false
                        capturePrepErrorMessage = "YouTube broadcast details expired. Tap Go Live again."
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
                ScreenCaptureManager.peekCameraAvailable(this)
            streamPreview.awaitCameraReleased {
                if (isFinishing || isDestroyed) {
                    if (createdByApp) discardPreparedBroadcast(youtubeBroadcastId)
                    return@awaitCameraReleased
                }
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
                    broadcastCreatedByApp = createdByApp,
                    cameraEnabled = cameraAllowed,
                    cameraSize = getSelectedCameraSize(),
                    cameraPosX = cameraPosX,
                    cameraPosY = cameraPosY,
                    cameraMirror = binding.switchCameraMirror.isChecked,
                    cameraFacing = getSelectedCameraFacing()
                )
                if (!started) {
                    if (createdByApp) discardPreparedBroadcast(youtubeBroadcastId)
                } else {
                    if (createdByApp && youtubeBroadcastId != null) setCategoryDetached(youtubeBroadcastId)
                    if (shouldStartChatOverlayWith(mode)) startOverlayService()
                }
                // Stay "in flight" until the service broadcasts its first status.
                captureLaunchInFlight = started
                captureLaunchSeq = if (started) ScreenCaptureService.statusSeq else -1L
                updateCaptureStatusUi()
            }
        } else {
            // Screen share was cancelled: remove the broadcast we created so it doesn't linger
            // on the channel as an unused "upcoming" stream.
            discardPendingBroadcast()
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
        val incomingAuthRedirect = intent?.action == ACTION_YOUTUBE_AUTH_REDIRECT
        ytAuthPendingPurpose = state.getString(STATE_YT_AUTH_PURPOSE)
            ?.let { name -> YtAuthPurpose.entries.firstOrNull { it.name == name } }
            ?: YtAuthPurpose.SIGN_IN
        ytAuthInFlight = state.getBoolean(STATE_YT_AUTH_IN_FLIGHT, false)
        preparingYoutubeBroadcast = state.getBoolean(STATE_YT_PREPARING, false)
        ytAwaitingLauncher = state.getBoolean(STATE_YT_AWAITING_LAUNCHER, false)
        ytBrowserAuthOpen = !incomingAuthRedirect && state.getBoolean(STATE_YT_BROWSER_OPEN, false)
        ytActiveBrowserState = state.getString(STATE_YT_ACTIVE_BROWSER_STATE)
        pendingYoutubeStreamUrl = state.getString(STATE_YT_PENDING_URL)
        pendingYoutubeBroadcastId = state.getString(STATE_YT_PENDING_BROADCAST)
        pendingBroadcastCreatedByApp = state.getBoolean(STATE_YT_PENDING_CREATED_BY_APP, false)
        // A pending notification/mic permission prompt continues the flow when it returns, so the
        // flow is not interrupted in that case either.
        val permissionPromptPending = pendingCaptureFlowAfterNotification || pendingCaptureStartAfterMic
        if ((ytAuthInFlight || preparingYoutubeBroadcast) && !ytAwaitingLauncher && !incomingAuthRedirect && !permissionPromptPending) {
            val wasStartingCapture = preparingYoutubeBroadcast ||
                ytAuthPendingPurpose == YtAuthPurpose.START_CAPTURE
            ytAuthInFlight = false
            preparingYoutubeBroadcast = false
            ytActiveBrowserState = null
            if (wasStartingCapture && captureLaunchSeq < 0) {
                captureLaunchInFlight = false
                capturePrepErrorMessage = "YouTube setup was interrupted. Tap Go Live again."
            }
        }
    }

    private fun discardPendingBroadcast() {
        if (pendingBroadcastCreatedByApp) discardPreparedBroadcast(pendingYoutubeBroadcastId)
        pendingBroadcastCreatedByApp = false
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
                val token = knownToken ?: YouTubeAuthHelper.tokenForSessionBlocking(appContext)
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
        outState.putBoolean(STATE_YT_BROWSER_OPEN, ytBrowserAuthOpen)
        outState.putString(STATE_YT_ACTIVE_BROWSER_STATE, ytActiveBrowserState)
        outState.putString(STATE_YT_PENDING_URL, pendingYoutubeStreamUrl)
        outState.putString(STATE_YT_PENDING_BROADCAST, pendingYoutubeBroadcastId)
        outState.putBoolean(STATE_YT_PENDING_CREATED_BY_APP, pendingBroadcastCreatedByApp)
        outState.putBoolean(STATE_USE_EXISTING_BROADCAST, useExistingBroadcast)
        outState.putStringArray(
            STATE_EXISTING_BROADCAST,
            arrayOf(existingBroadcastId, existingBroadcastLabel, existingBroadcastSharedWith)
        )
        outState.putBoolean(STATE_CHAT_OPTIONS_EXPANDED, chatOptionsExpanded)
        outState.putBoolean(STATE_AUDIO_PERM_NEEDS_SETTINGS, audioPermissionNeedsSettings)
        outState.putString(STATE_CAPTURE_OVERLAY_OFF_WARNING, captureOverlayOffWarning)
        outState.putString(STATE_CAPTURE_PREP_ERROR, capturePrepErrorMessage)
        outState.putInt(STATE_ACTIVE_TAB, activeTabIndex)
        outState.putBoolean(STATE_CAPTURE_ADVANCED_EXPANDED, isCaptureAdvancedExpanded)
        outState.putInt(STATE_PREVIEW_THEME_INDEX, previewThemeIndex)
        outState.putBoolean(STATE_AZURE_CONFIG_EXPANDED, isAzureConfigExpanded)
        outState.putStringArray(STATE_LOOKUP_ERROR, standaloneLookupError?.let { arrayOf(it.first, it.second) })
        outState.putString(STATE_YT_AUTH_ERROR, ytAuthErrorMessage)
        if (::streamPreview.isInitialized) streamPreview.saveState(outState)
    }

    override fun attachBaseContext(newBase: Context) {
        // Before the base context is built, so the first frame already has the right theme.
        AppTheme.apply(newBase)
        super.attachBaseContext(newBase)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // After the fields get their text back: editing the channel clears its error.
        savedInstanceState.getStringArray(STATE_LOOKUP_ERROR)?.let { standaloneLookupError = it[0] to it[1] }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let {
            activeTabIndex = it.getInt(STATE_ACTIVE_TAB, TAB_GO_LIVE).coerceIn(TAB_GO_LIVE, TAB_OVERLAY)
            isCaptureAdvancedExpanded = it.getBoolean(STATE_CAPTURE_ADVANCED_EXPANDED, false)
            previewThemeIndex = it.getInt(STATE_PREVIEW_THEME_INDEX, 0)
            isAzureConfigExpanded = it.getBoolean(STATE_AZURE_CONFIG_EXPANDED, false)
            ytAuthErrorMessage = it.getString(STATE_YT_AUTH_ERROR)
            pendingCaptureStartAfterMic = it.getBoolean(STATE_PENDING_CAPTURE_AFTER_MIC, false)
            pendingAudioPermFromMicToggle = it.getBoolean(STATE_PENDING_MIC_FROM_TOGGLE, false)
            pendingCaptureFlowAfterNotification = it.getBoolean(STATE_PENDING_CAPTURE_AFTER_NOTIF, false)
            captureLaunchInFlight = it.getBoolean(STATE_CAPTURE_IN_FLIGHT, false)
            captureLaunchSeq = it.getLong(STATE_CAPTURE_LAUNCH_SEQ, -1L)
            useExistingBroadcast = it.getBoolean(STATE_USE_EXISTING_BROADCAST, false)
            it.getStringArray(STATE_EXISTING_BROADCAST)?.let { saved ->
                existingBroadcastId = saved.getOrNull(0)
                existingBroadcastLabel = saved.getOrNull(1)
                existingBroadcastSharedWith = saved.getOrNull(2)
            }
            chatOptionsExpanded = it.getBoolean(STATE_CHAT_OPTIONS_EXPANDED, false)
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
                // Never one the user picked: missing state means "not created by the app".
                if (it.getBoolean(STATE_YT_PENDING_CREATED_BY_APP, false)) {
                    it.getString(STATE_YT_PENDING_BROADCAST)?.takeIf { id -> id.isNotBlank() }?.let { id ->
                        deleteBroadcastDetached(applicationContext, id)
                    }
                }
            } else {
                restoreYouTubeFlowState(it)
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
                Configuration.UI_MODE_NIGHT_YES
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyMascotCornerClip()
        applyEdgeToEdgeInsets()
        updateOverlayPreviewPlacement(resources.configuration)
        prefs = getSharedPreferences(FloatingOverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        migrateLegacySettingsIfNeeded()
        migrateChatChannel()
        useStreamKey = ScreenCaptureManager.loadUseStreamKey(this)

        setupLivePreviewCard()
        streamPreview = createStreamPreviewController()
        streamPreview.restoreState(savedInstanceState)
        loadSavedConfig()
        setupListeners()
        setupBottomNavigation()
        applyCaptureAdvancedVisibility()
        applyAzureConfigVisibility()
        streamPreview.refresh()
        if (savedInstanceState == null) handleConfirmEndIntent(intent)
        handleYouTubeAuthRedirect(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleConfirmEndIntent(intent)
        handleYouTubeAuthRedirect(intent)
    }

    private fun handleConfirmEndIntent(intent: Intent?) {
        if (intent?.action != ACTION_CONFIRM_END_STREAM) return
        intent.action = Intent.ACTION_MAIN
        if (::streamPreview.isInitialized) streamPreview.closeFullscreen()
        selectTab(TAB_GO_LIVE)
        if (isCaptureActive()) confirmStop()
    }

    private fun isCaptureActive(): Boolean =
        ScreenCaptureService.isRunning || ScreenCaptureService.statusFlow.value.state.isActive

    /** Chat used to need a channel ID even when signed in; the signed-in channel is now implicit. */
    private fun migrateChatChannel() {
        val own = ScreenCaptureManager.signedInChannelId(this)
        if (own.isEmpty()) return
        val editor = prefs.edit()
        if (prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "") == own) clearChatChannel(editor)
        // Once: earlier versions stored "off" just because no channel ID had been typed.
        if (!prefs.getBoolean(FloatingOverlayService.PREF_YT_AUTO_CHAT_APPLIED, false)) {
            editor.putBoolean(FloatingOverlayService.PREF_YT_AUTO_CHAT_APPLIED, true)
            editor.putBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, true)
        }
        editor.apply()
    }

    private fun clearChatChannel(editor: SharedPreferences.Editor) {
        editor.putString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "")
            .remove(FloatingOverlayService.PREF_YT_RESOLVED_INPUT)
            .remove(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateOverlayPreviewPlacement(newConfig)
        if (::streamPreview.isInitialized) streamPreview.onConfigurationChanged()
    }

    override fun onStart() {
        super.onStart()
        UpdateEvents.attach(updateEventsListener)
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
        if (ytBrowserAuthOpen) {
            mainHandler.removeCallbacks(ytBrowserCancelRunnable)
            mainHandler.postDelayed(ytBrowserCancelRunnable, 250L)
        }
        updateAwaitingPermission?.let { release ->
            updateAwaitingPermission = null
            if (packageManager.canRequestPackageInstalls()) showUpdateAvailable(release)
        }
        updateMicControlsUi()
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
        useStreamKey = ScreenCaptureManager.loadUseStreamKey(this)
        updatePermissionStatus()
        updateOverlayServiceStatus()
        updateYouTubeStatusUi()
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
    }

    override fun onPause() {
        mainHandler.removeCallbacks(ytBrowserCancelRunnable)
        super.onPause()
    }

    override fun onStop() {
        UpdateEvents.detach(updateEventsListener)
        micMeterRunning = false
        mainHandler.removeCallbacks(micMeterTick)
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
        // Open dialogs would leak when the activity is rebuilt, e.g. for a theme change.
        stopDialog?.dismiss()
        stopDialog = null
        val previousOpenDialog = openDialog
        openDialog = null
        previousOpenDialog?.dismiss()
        val previousPickerDialog = ytBrowserPickerDialog
        ytBrowserPickerDialog = null
        previousPickerDialog?.dismiss()
        ytChannelSheet?.dismiss()
        ytChannelSheet = null
        mainHandler.removeCallbacks(ytBrowserCancelRunnable)
        super.onDestroy()
        lookupSeq.incrementAndGet()
        activeLookupCall.getAndSet(null)?.cancel()
        lookupExecutor.shutdownNow()
        // shutdown(), not shutdownNow(): let an in-flight request finish so its result handler
        // can clean up (e.g. delete a broadcast created after the activity went away).
        youtubeApiExecutor.shutdown()
        // A rebuilt screen must never finish an update on its own: the user taps Update again.
        updater?.cancel()
        updater = null
        updateExecutor.shutdownNow()
        lookupClient.dispatcher.cancelAll()
        // Closing a TLS socket writes to the network, which the main thread may not do.
        Thread { lookupClient.connectionPool.evictAll() }.start()
        lookupClient.dispatcher.executorService.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
        if (::streamPreview.isInitialized) streamPreview.release()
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
        capturePrepErrorMessage = null
        useStreamKey = true
        ScreenCaptureManager.saveUseStreamKey(this, true)
        updateYouTubeStatusUi()
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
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
        if (::streamPreview.isInitialized) streamPreview.refresh()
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
            fit = getSelectedFrameFit()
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
        if (::streamPreview.isInitialized) streamPreview.refresh()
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
        updateAzureSummary(region, voice, key)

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
        val inactiveStroke = ContextCompat.getColor(this, R.color.baba_control_stroke)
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
        binding.azureVoicePoolSection.visibility = if (randomEnabled) View.VISIBLE else View.GONE
        binding.azureSingleVoiceSection.visibility = if (randomEnabled) View.GONE else View.VISIBLE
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
        updateAzureSummary(savedRegion, savedFallbackVoice, savedKey)
        broadcastConfigUpdate(includeAzureFields = false)
    }

    private fun updateAzureSummary(region: String, voice: String, key: String) {
        binding.textAzureSummary.text = formatAzureSummary(region, key)
        binding.btnSingleVoice.text =
            azureVoiceChips().firstOrNull { (_, id) -> id == voice }?.first?.text ?: voice
    }

    private fun savedAzureVoice(): String =
        prefs.getString(FloatingOverlayService.PREF_AZURE_VOICE, null)?.ifBlank { null }
            ?: AzureTtsClient.DEFAULT_VOICE

    private fun pickSingleVoice() {
        val current = savedAzureVoice()
        // A custom voice ID saved in Azure settings stays selectable.
        val options = azureVoiceChips().map { (chip, id) -> id to chip.text }
            .let { known -> if (known.any { it.first == current }) known else known + (current to current) }
        openDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.label_single_voice)
            .setSingleChoiceItems(
                options.map { it.second }.toTypedArray(),
                options.indexOfFirst { it.first == current }
            ) { dialog, which ->
                val voice = options[which].first
                prefs.edit().putString(FloatingOverlayService.PREF_AZURE_VOICE, voice).apply()
                binding.editAzureVoice.setText(voice)
                binding.btnSingleVoice.text = options[which].second
                if (FloatingOverlayService.isRunning) {
                    // Only the voice: key and region may hold unsaved text.
                    startService(
                        Intent(this, FloatingOverlayService::class.java)
                            .setAction(FloatingOverlayService.ACTION_UPDATE_CONFIG)
                            .putExtra(FloatingOverlayService.EXTRA_VOICE, voice)
                    )
                }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateFontStyleCardSelection(selectedStyle: String) {
        val activeFill = ContextCompat.getColor(this, R.color.baba_primary_soft)
        val inactiveFill = ContextCompat.getColor(this, R.color.baba_surface_subtle)
        val activeStroke = ContextCompat.getColor(this, R.color.baba_primary)
        val inactiveStroke = ContextCompat.getColor(this, R.color.baba_control_stroke)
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
        OverlayTextStyle.applyTo(
            context = this,
            size = size,
            style = style,
            authorView = binding.previewAuthor,
            subtitleView = binding.previewSubtitles
        )
        if (::streamPreview.isInitialized) streamPreview.refresh()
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

        binding.previewStage.clipToOutline = true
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

        binding.btnSingleVoice.setOnClickListener { pickSingleVoice() }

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
            Toast.makeText(this, "Azure settings saved", Toast.LENGTH_SHORT).show()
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

        // Never collapse the form while the user is in it.
        binding.editYtChannelId.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && !chatOptionsExpanded) {
                chatOptionsExpanded = true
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

        binding.btnYtStartOverlay.setOnClickListener {
            // Only ever starts; a late second tap must not stop it again.
            if (!FloatingOverlayService.isRunning && !overlayStartPending) binding.btnToggleOverlay.performClick()
        }

        binding.btnYtMore.setOnClickListener {
            chatOptionsExpanded = !chatOptionsExpanded
            if (!chatOptionsExpanded) binding.inputLayoutYtChannel.error = null
            updateYouTubeStatusUi()
        }

        binding.btnYtUseMine.setOnClickListener {
            hideKeyboard(binding.editYtChannelId)
            binding.editYtChannelId.setText("")
            applyYouTubeSettings(
                enable = binding.switchYoutubeEnabled.isChecked,
                startServiceIfStopped = false,
                showToast = false
            )
        }

        binding.btnApplyYoutube.setOnClickListener {
            hideKeyboard(binding.editYtChannelId)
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
        if (::streamPreview.isInitialized) streamPreview.refresh()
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
        } else if (channelInput.isEmpty() && ScreenCaptureManager.isYouTubeSignedIn(this)) {
            prefs.edit().also { clearChatChannel(it) }.apply()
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

    private fun focusChannelInput() {
        binding.editYtChannelId.requestFocus()
        scrollViewIntoScrollContainer(binding.scrollTabLive, binding.inputLayoutYtChannel)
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

        // Empty means "my channel" when signed in.
        val usesOwnChannel = channelInput.isEmpty() && ScreenCaptureManager.isYouTubeSignedIn(this)
        if (channelInput.isEmpty() && !usesOwnChannel) {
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
                chatOptionsExpanded = true
                binding.inputLayoutYtChannel.error = "Enter a YouTube username, @handle, or Channel ID"
            }
            updateYouTubeStatusUi()
            // The field can only take focus once it is shown.
            if (enable) focusChannelInput()
            return
        }

        if (enable && YouTubeMessageParser.looksLikeUrlInput(channelInput)) {
            val savedEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
            isUpdatingYouTubeUi = true
            binding.switchYoutubeEnabled.isChecked = savedEnabled
            isUpdatingYouTubeUi = false
            selectTab(TAB_GO_LIVE)
            chatOptionsExpanded = true
            binding.inputLayoutYtChannel.error = "Enter a username, @handle, or UC… Channel ID (no URL)"
            updateYouTubeStatusUi()
            focusChannelInput()
            return
        }

        val editor = prefs.edit()
            .putString(FloatingOverlayService.PREF_YT_CHANNEL_ID, channelInput)
            .putString(FloatingOverlayService.PREF_YT_CHAT_MODE, chatMode)

        val isCanonical = usesOwnChannel || YouTubeMessageParser.isCanonicalChannelId(channelInput)
        val alreadyResolved = prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, "") == channelInput &&
            !prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, "").isNullOrEmpty()

        if (usesOwnChannel) {
            cancelStandaloneChannelLookup()
            clearChatChannel(editor)
        } else if (isCanonical) {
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
        val ownChannelId = ScreenCaptureManager.signedInChannelId(this)
        val signedIn = ownChannelId.isNotEmpty()
        val activeInput = savedInput.ifEmpty { ownChannelId }
        val effectiveInput = currentFieldText.ifEmpty { activeInput }
        val usesOwn = signedIn && savedInput.isEmpty() && currentFieldText.isEmpty()
        binding.btnYtUseMine.visibility = if (signedIn && !usesOwn) View.VISIBLE else View.GONE
        binding.inputLayoutYtChannel.hint = getString(
            if (signedIn) R.string.label_yt_channel else R.string.yt_channel_label_signed_out
        )
        val savedResolvedInput = prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_INPUT, "") ?: ""
        val savedResolvedId = prefs.getString(FloatingOverlayService.PREF_YT_RESOLVED_CHANNEL_ID, "") ?: ""

        val status = if (rawStatus.channelInput == null || rawStatus.channelInput == activeInput) {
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

        // Signed in on the own channel, an earlier "enter a channel" error no longer applies.
        if (usesOwn) binding.inputLayoutYtChannel.error = null
        val needsChannel = enabled && effectiveInput.isBlank()
        val detailsForced = (signedIn && !usesOwn) ||
            needsChannel ||
            currentFieldText != savedInput ||
            (binding.inputLayoutYtChannel.error != null && currentFieldText.isNotEmpty())
        val showDetails = chatOptionsExpanded || detailsForced
        binding.ytChatDetails.visibility = if (showDetails) View.VISIBLE else View.GONE
        binding.btnYtMore.visibility = if (detailsForced) View.GONE else View.VISIBLE
        binding.btnYtMore.text = getString(if (showDetails) R.string.btn_yt_less else R.string.btn_yt_more)
        // Chat is spoken by the overlay, so offer it where its absence matters.
        binding.btnYtStartOverlay.visibility =
            if (enabled && !running && !overlayStartPending && !needsChannel && hasOverlayPermission()) {
                View.VISIBLE
            } else {
                View.GONE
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
        } else if (!running && effectiveInput.isBlank() && ScreenCaptureManager.signedInChannelId(this).isBlank()) {
            pillText = getString(R.string.youtube_pill_error)
            statusText = getString(R.string.yt_needs_channel)
            pillBgColor = R.color.baba_surface_inset
            pillTextColor = R.color.baba_text_secondary
        } else if (!running) {
            val allowed = hasOverlayPermission()
            pillText = getString(if (allowed) R.string.youtube_pill_ready else R.string.youtube_pill_error)
            statusText = getString(if (allowed) R.string.yt_needs_hud else R.string.yt_needs_permission)
            pillBgColor = if (allowed) R.color.baba_accent_soft else R.color.baba_warning_bg
            pillTextColor = if (allowed) R.color.baba_accent_text else R.color.baba_warning_text
        } else if (status == null) {
            pillText = getString(R.string.youtube_pill_connecting)
            statusText = "Connecting…"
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
        // Off, the switch already says it.
        binding.pillYtStatus.visibility =
            if (pillText == getString(R.string.youtube_pill_off)) View.GONE else View.VISIBLE
        binding.pillYtStatus.setTextColor(ContextCompat.getColor(this, pillTextColor))
        binding.pillYtStatus.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, pillBgColor))
        val ownTitle = ScreenCaptureManager.loadYouTubeChannelTitle(this).ifBlank { ownChannelId }
        binding.textYtStatus.text = if (usesOwn && enabled) {
            getString(R.string.yt_reading_own, ownTitle) + "\n" + statusText
        } else {
            statusText
        }
        updateStreamKeyChatNoteUi(signedIn = signedIn, ownTitle = ownTitle)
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

    private var overlayStartPending = false

    private fun startOverlayService() {
        overlayStartPending = true
        updateYouTubeStatusUi()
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
            overlayStartPending = false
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
        cameraHasHardware = ScreenCaptureManager.peekCameraAvailable(this)
        val savedCameraEnabled = ScreenCaptureManager.loadCameraEnabled(this) &&
            cameraHasHardware &&
            ScreenCaptureManager.hasCameraPermission(this)
        lookupExecutor.execute {
            val verifiedCam = ScreenCaptureManager.refreshCameraCache(applicationContext).isNotEmpty()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (verifiedCam != cameraHasHardware) {
                    cameraHasHardware = verifiedCam
                    if (!verifiedCam && binding.switchCaptureCamera.isChecked) {
                        isUpdatingCaptureUi = true
                        binding.switchCaptureCamera.isChecked = false
                        isUpdatingCaptureUi = false
                    }
                    updateCaptureStatusUi()
                }
                // The real camera list may differ from the feature flags used at first.
                syncCameraFacingUi()
            }
        }
        val savedCameraSize = ScreenCaptureManager.loadCameraSize(this)
        cameraPosX = ScreenCaptureManager.loadCameraPosX(this)
        cameraPosY = ScreenCaptureManager.loadCameraPosY(this)
        val savedCameraMirror = ScreenCaptureManager.loadCameraMirror(this)

        TtsStreamAudioBus.setStreamVolumePercent(savedStreamTtsVolume)
        ScreenCaptureManager.applySavedMicAudio(this)

        isUpdatingCaptureUi = true
        val modeBtnId = when (savedMode) {
            CaptureMode.LIVE -> R.id.btn_capture_mode_live
            CaptureMode.BOTH -> R.id.btn_capture_mode_live
            CaptureMode.RECORD -> R.id.btn_capture_mode_record
        }
        binding.toggleCaptureMode.check(modeBtnId)
        binding.switchSaveCopy.isChecked = ScreenCaptureManager.loadSaveCopy(this)
        binding.toggleBroadcastSource.check(
            if (useExistingBroadcast) R.id.btn_broadcast_existing else R.id.btn_broadcast_new
        )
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
        binding.sliderMicVolume.value = MicAudioControls.volumePercent.toFloat()
        binding.toggleMicNoise.check(
            when (MicAudioControls.noiseMode) {
                MicNoiseMode.OFF -> R.id.btn_mic_noise_off
                MicNoiseMode.STANDARD -> R.id.btn_mic_noise_standard
                MicNoiseMode.STRONG -> R.id.btn_mic_noise_strong
            }
        )
        updateMicControlsUi()
        binding.switchCaptureDucking.isChecked = savedDucking
        binding.sliderStreamTtsVolume.value = savedStreamTtsVolume.toFloat()
        binding.textStreamTtsVolumeValue.text =
            getString(R.string.capture_stream_tts_volume_value, savedStreamTtsVolume)
        binding.switchCaptureCamera.isChecked = savedCameraEnabled
        val cameraSizeBtnId = when (savedCameraSize) {
            CameraPipSize.SMALL -> R.id.btn_camera_size_small
            CameraPipSize.EXTRA_LARGE -> R.id.btn_camera_size_extra_large
            CameraPipSize.HUGE -> R.id.btn_camera_size_huge
            CameraPipSize.LARGE -> R.id.btn_camera_size_large
            CameraPipSize.MEDIUM -> R.id.btn_camera_size_medium
        }
        binding.toggleCameraSize.check(cameraSizeBtnId)
        binding.switchCameraMirror.isChecked = savedCameraMirror
        binding.toggleCameraFacing.check(
            if (ScreenCaptureManager.loadCameraFacing(this) == CameraFacing.BACK) R.id.btn_camera_back
            else R.id.btn_camera_front
        )
        isUpdatingCaptureUi = false
        syncCameraFacingUi()

        if (!supported) {
            binding.toggleCaptureMode.isEnabled = false
            binding.toggleCaptureMode.alpha = 0.55f
            binding.btnCaptureModeRecord.isEnabled = false
            binding.btnCaptureModeLive.isEnabled = false
            binding.switchSaveCopy.isEnabled = false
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
            binding.sliderStreamTtsVolume.alpha = 0.55f
            binding.switchCaptureCamera.isEnabled = false
            binding.btnToggleCapture.isEnabled = false
            binding.btnToggleCapture.alpha = 0.55f
        }
        syncCameraStageUi()
        updateCaptureBitrateUi()
        updateCaptureAdvancedSummary()
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
    }

    private fun setupCaptureCardListeners() {
        binding.btnHeaderOverlayStatus.setOnClickListener {
            selectTab(TAB_OVERLAY)
        }

        binding.btnHeaderCaptureStatus.setOnClickListener {
            selectTab(TAB_GO_LIVE)
        }

        binding.rowCaptureAdvancedToggle.setOnClickListener {
            isCaptureAdvancedExpanded = !isCaptureAdvancedExpanded
            applyCaptureAdvancedVisibility()
        }

        binding.toggleCaptureMode.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveMode(this, getSelectedCaptureMode())
            binding.inputLayoutCaptureStreamKey.error = null
            if (!audioPermissionNeedsSettings || ScreenCaptureManager.hasMicPermission(this)) {
                capturePrepErrorMessage = null
            }
            updateCaptureBitrateUi()
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }

        binding.switchSaveCopy.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingCaptureUi) return@setOnCheckedChangeListener
            ScreenCaptureManager.saveSaveCopy(this, isChecked)
            ScreenCaptureManager.saveMode(this, getSelectedCaptureMode())
            if (::streamPreview.isInitialized) streamPreview.refresh()
        }

        binding.toggleBroadcastSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            useExistingBroadcast = checkedId == R.id.btn_broadcast_existing
            capturePrepErrorMessage = null
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
            if (useExistingBroadcast && existingBroadcastId == null) pickExistingBroadcast()
        }

        binding.btnPickBroadcast.setOnClickListener { pickExistingBroadcast() }

        binding.btnBroadcastCategory.setOnClickListener {
            val categories = BroadcastCategory.entries
            openDialog = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.label_broadcast_category)
                .setSingleChoiceItems(
                    categories.map { it.label }.toTypedArray(),
                    categories.indexOf(ScreenCaptureManager.loadBroadcastCategory(this))
                ) { dialog, which ->
                    ScreenCaptureManager.saveBroadcastCategory(this, categories[which])
                    updateCaptureYouTubeUi()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        binding.btnCaptureKeyToggle.setOnClickListener {
            if (isCaptureActive() || ytAuthInFlight || captureLaunchInFlight || loadingBroadcasts) {
                return@setOnClickListener
            }
            applyStreamKeyMode(!useStreamKey)
        }

        binding.btnStreamKeyChatAction.setOnClickListener {
            val chatEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
            chatOptionsExpanded = true
            updateYouTubeStatusUi()
            if (chatEnabled) {
                focusChannelInput()
            } else {
                scrollViewIntoScrollContainer(binding.scrollTabLive, binding.switchYoutubeEnabled)
            }
        }

        binding.toggleCaptureFrame.addOnButtonCheckedListener { _, _, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveFrameFit(this, getSelectedFrameFit())
            updateCaptureAdvancedSummary()
            if (::streamPreview.isInitialized) streamPreview.refresh()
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

        binding.btnCaptureYtSwitch.setOnClickListener {
            if (isCaptureActive() || ytAuthInFlight || captureLaunchInFlight || loadingBroadcasts) {
                return@setOnClickListener
            }
            if (!ScreenCaptureManager.isYouTubeSignedIn(this)) return@setOnClickListener
            ytChannelSheet?.dismiss()
            val title = ScreenCaptureManager.loadYouTubeChannelTitle(this)
                .ifBlank { ScreenCaptureManager.loadYouTubeChannelId(this) }
            val handle = ScreenCaptureManager.loadYouTubeChannelHandle(this)
            val thumbnailUrl = ScreenCaptureManager.loadYouTubeChannelThumbnail(this)
            val needsReconnect = !YouTubeAuthHelper.hasStoredSignIn(this)
            ytChannelSheet = YouTubeChannelSheet.show(
                context = this,
                inflater = layoutInflater,
                channelTitle = title,
                channelHandle = handle,
                thumbnailUrl = thumbnailUrl,
                needsReconnect = needsReconnect,
                usingStreamKey = useStreamKey,
                mainHandler = mainHandler,
                onSwitchChannel = { startYouTubeSignIn() },
                onToggleStreamKey = {
                    if (!isCaptureActive() && !ytAuthInFlight && !captureLaunchInFlight && !loadingBroadcasts) {
                        applyStreamKeyMode(!useStreamKey)
                    }
                },
                onSignOut = { clearYouTubeLogin(switchToKey = useStreamKey, showToast = true) },
                onDismissed = { ytChannelSheet = null }
            )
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

        reserveLines(
            binding.textMicLevelHint,
            R.string.mic_level_idle, R.string.mic_level_unmeasured, R.string.mic_level_live,
            R.string.mic_level_loud, R.string.mic_level_muted
        )
        reserveLines(
            binding.textMicNoiseHint,
            R.string.mic_noise_hint_off, R.string.mic_noise_hint_standard,
            R.string.mic_noise_hint_strong, R.string.mic_noise_hint_unavailable
        )
        binding.btnSettings.setOnClickListener { showSettings() }
        binding.switchCaptureMic.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingCaptureUi) return@setOnCheckedChangeListener
            if (isChecked && !ScreenCaptureManager.hasMicPermission(this)) {
                pendingCaptureStartAfterMic = false
                pendingAudioPermFromMicToggle = true
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                ScreenCaptureManager.saveMicEnabled(this, isChecked)
                if (ScreenCaptureService.isRunning) {
                    pendingMicRequestId = android.os.SystemClock.elapsedRealtimeNanos()
                    ScreenCaptureManager.updateMicEnabled(this, isChecked, pendingMicRequestId)
                }
            }
            updateMicControlsUi()
            if (::streamPreview.isInitialized) streamPreview.refresh()
        }

        // Volume and noise removal apply to a running stream or recording right away.
        binding.sliderMicVolume.addOnChangeListener { _, value, _ ->
            if (!isUpdatingCaptureUi) {
                MicAudioControls.setVolumePercent(value.roundToInt())
                if (!isMicSliderTracking) ScreenCaptureManager.saveMicVolume(this, value.roundToInt())
            }
            updateMicControlsUi()
            if (!isUpdatingCaptureUi && ::streamPreview.isInitialized) streamPreview.refresh()
        }
        binding.sliderMicVolume.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isMicSliderTracking = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                isMicSliderTracking = false
                ScreenCaptureManager.saveMicVolume(this@MainActivity, slider.value.roundToInt())
            }
        })
        binding.toggleMicNoise.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            ScreenCaptureManager.saveMicNoiseMode(
                this,
                when (checkedId) {
                    R.id.btn_mic_noise_off -> MicNoiseMode.OFF
                    R.id.btn_mic_noise_strong -> MicNoiseMode.STRONG
                    else -> MicNoiseMode.STANDARD
                }
            )
            updateMicControlsUi()
        }

        binding.switchCaptureDucking.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingCaptureUi) {
                ScreenCaptureManager.saveDuckingEnabled(this, isChecked)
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
                if (::streamPreview.isInitialized) streamPreview.refresh()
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
            if (isChecked && !cameraHasHardware) {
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
            if (::streamPreview.isInitialized) streamPreview.refresh()
        }

        binding.toggleCameraFacing.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingCaptureUi) return@addOnButtonCheckedListener
            val facing = if (checkedId == R.id.btn_camera_back) CameraFacing.BACK else CameraFacing.FRONT
            ScreenCaptureManager.saveCameraFacing(this, facing)
            syncCameraFacingUi()
            dispatchLiveCameraConfigIfActive()
            if (::streamPreview.isInitialized) streamPreview.refresh()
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
            if (captureLaunchInFlight || ytAuthInFlight || loadingBroadcasts) return@setOnClickListener
            val currentStatus = ScreenCaptureService.statusFlow.value
            if (ScreenCaptureService.isRunning || currentStatus.state.isActive) {
                confirmStop()
                return@setOnClickListener
            }

            capturePrepErrorMessage = null
            val mode = getSelectedCaptureMode()
            ScreenCaptureManager.saveMode(this, mode)
            if (needsSignInFirst(mode)) {
                startYouTubeSignIn()
                return@setOnClickListener
            }
            val signedIn = isStreamingToSignedInChannel()
            if (mode.includesStream && signedIn && useExistingBroadcast && existingBroadcastId == null) {
                pickExistingBroadcast()
                return@setOnClickListener
            }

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

    private fun isStreamingToSignedInChannel(): Boolean =
        ScreenCaptureManager.shouldStreamWithSignedInChannel(
            useStreamKey = useStreamKey,
            isSignedIn = ScreenCaptureManager.isYouTubeSignedIn(this)
        )

    private fun applyStreamKeyMode(enabled: Boolean) {
        useStreamKey = enabled
        ScreenCaptureManager.saveUseStreamKey(this, enabled)
        capturePrepErrorMessage = null
        ytAuthErrorMessage = null
        updateYouTubeStatusUi()
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
    }

    private fun needsSignInFirst(mode: CaptureMode): Boolean =
        mode.includesStream && !useStreamKey && !ScreenCaptureManager.isYouTubeSignedIn(this)

    /** Going live with "Read live chat aloud" on brings up the overlay, so nothing else has to be started. */
    private fun shouldStartChatOverlayWith(mode: CaptureMode): Boolean =
        mode.includesStream &&
            !FloatingOverlayService.isRunning &&
            hasOverlayPermission() &&
            prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)

    private var stopDialog: androidx.appcompat.app.AlertDialog? = null

    /** Recordings stop at once; ending a stream is confirmed because viewers see it. */
    private fun confirmStop() {
        val status = ScreenCaptureService.statusFlow.value
        if (status.mode?.includesStream != true) {
            ScreenCaptureManager.stopCapture(this)
            return
        }
        val builder = MaterialAlertDialogBuilder(this).setTitle(R.string.end_stream_title)
        if (status.youtubeBroadcast && !status.broadcastCreatedByApp) {
            builder.setMessage(R.string.end_stream_existing_message)
                .setPositiveButton(R.string.end_stream_end_broadcast) { _, _ ->
                    // It's over on YouTube, so it can't be chosen again.
                    clearExistingBroadcast()
                    ScreenCaptureManager.stopCapture(this, endBroadcast = true)
                    updateCaptureYouTubeUi()
                }
                .setNeutralButton(R.string.end_stream_stop_sending) { _, _ -> ScreenCaptureManager.stopCapture(this) }
                .setNegativeButton(android.R.string.cancel, null)
        } else {
            builder.setMessage(
                if (status.youtubeBroadcast) R.string.end_stream_new_message else R.string.end_stream_key_message
            )
                .setPositiveButton(R.string.btn_end_stream) { _, _ -> ScreenCaptureManager.stopCapture(this) }
                .setNegativeButton(R.string.end_stream_keep, null)
        }
        stopDialog?.dismiss()
        stopDialog = builder.show()
    }

    private fun pickExistingBroadcast() {
        if (loadingBroadcasts || captureLaunchInFlight || ytAuthInFlight) return
        loadingBroadcasts = true
        ytAuthErrorMessage = null
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
        val channelId = ScreenCaptureManager.loadYouTubeChannelId(this)
        fun finish(
            result: List<YouTubeBroadcastInfo>?,
            token: String?,
            error: String?,
            rejectedToken: String? = null
        ) {
            mainHandler.post {
                loadingBroadcasts = false
                if (isFinishing || isDestroyed) return@post
                updateCaptureStatusUi()
                // The account may have been switched while this was loading.
                val sameChannel = ScreenCaptureManager.signedInChannelId(this) == channelId
                if (sameChannel) {
                    // Only forget the token YouTube rejected, never a newer one.
                    if (rejectedToken != null && ytAccessToken == rejectedToken) ytAccessToken = null
                    token?.let { ytAccessToken = it }
                    ytAuthErrorMessage = error
                }
                updateCaptureYouTubeUi()
                if (sameChannel && result != null && useExistingBroadcast && !isCaptureActive() && !captureLaunchInFlight) {
                    showBroadcastPicker(result)
                }
            }
        }
        try {
            youtubeApiExecutor.execute {
                val startToken = ytAccessToken
                try {
                    val token = startToken ?: when (val r = YouTubeAuthHelper.silentTokenBlocking(applicationContext)) {
                        is YouTubeAuthHelper.Silent.Token -> r.accessToken
                        YouTubeAuthHelper.Silent.NetworkError -> {
                            finish(null, null, YouTubeAuthHelper.MSG_NETWORK)
                            return@execute
                        }
                        is YouTubeAuthHelper.Silent.Failed -> {
                            finish(null, null, r.message)
                            return@execute
                        }
                        YouTubeAuthHelper.Silent.NeedsSignIn -> {
                            finish(null, null, getString(R.string.yt_error_expired_switch))
                            return@execute
                        }
                    }
                    val (list, freshToken) = youTubeLiveApi.executeWithAuthRetry(
                        initialToken = token,
                        refreshTokenSilently = { failed ->
                            YouTubeAuthHelper.authorizeSilentlyBlocking(applicationContext, failed)
                        }
                    ) { t -> youTubeLiveApi.listOpenBroadcasts(t) }
                    finish(list, freshToken, null)
                } catch (e: Exception) {
                    val unauthorized = (e as? YouTubeApiException)?.reason == YouTubeErrorReason.UNAUTHORIZED
                    finish(
                        null,
                        null,
                        if (unauthorized) getString(R.string.yt_error_expired_switch)
                        else (e as? YouTubeApiException)?.message ?: "Unable to load your broadcasts.",
                        rejectedToken = if (unauthorized) startToken else null
                    )
                }
            }
        } catch (_: Exception) {
            loadingBroadcasts = false
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }
    }

    private fun showBroadcastPicker(broadcasts: List<YouTubeBroadcastInfo>) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.btn_pick_broadcast)
            .setNegativeButton(android.R.string.cancel, null)
        if (broadcasts.isEmpty()) {
            clearExistingBroadcast()
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
            openDialog = dialog.setMessage(R.string.broadcast_none).show()
            return
        }
        val rows = broadcasts.map { getString(R.string.broadcast_row, it.title, describeBroadcast(it)) }
        openDialog = dialog.setSingleChoiceItems(
            rows.toTypedArray(),
            broadcasts.indexOfFirst { it.id == existingBroadcastId }
        ) { d, which ->
            val picked = broadcasts[which]
            existingBroadcastId = picked.id
            existingBroadcastLabel = rows[which]
            existingBroadcastSharedWith = broadcasts
                .filter {
                    it.id != picked.id && it.enableAutoStart && !it.isLive &&
                        picked.boundStreamId.isNotEmpty() && it.boundStreamId == picked.boundStreamId
                }
                .joinToString { it.title }
                .ifEmpty { null }
            capturePrepErrorMessage = null
            d.dismiss()
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }.show()
    }

    private fun describeBroadcast(broadcast: YouTubeBroadcastInfo): String {
        val state = if (broadcast.isLive) {
            getString(R.string.broadcast_state_live)
        } else {
            val time = try {
                java.time.Instant.parse(broadcast.scheduledStartTime)
                    .atZone(java.time.ZoneId.systemDefault())
                    .format(
                        java.time.format.DateTimeFormatter.ofLocalizedDateTime(
                            java.time.format.FormatStyle.MEDIUM,
                            java.time.format.FormatStyle.SHORT
                        )
                    )
            } catch (_: Exception) {
                null
            }
            if (time != null) getString(R.string.broadcast_state_scheduled, time)
            else getString(R.string.broadcast_state_upcoming)
        }
        val privacy = broadcast.privacy.replaceFirstChar { it.uppercase() }
        return if (privacy.isEmpty()) state else "$state · $privacy"
    }

    private fun clearExistingBroadcast() {
        existingBroadcastId = null
        existingBroadcastLabel = null
        existingBroadcastSharedWith = null
    }

    /** Never blocks or fails the stream: the category is set in the background. */
    private fun setCategoryDetached(broadcastId: String) {
        val category = ScreenCaptureManager.loadBroadcastCategory(this)
        val appContext = applicationContext
        val api = youTubeLiveApi
        Thread({
            for (attempt in 0..2) {
                try {
                    // A new broadcast's video can take a moment to appear.
                    if (attempt > 0) Thread.sleep(3_000L)
                    val token = YouTubeAuthHelper.tokenForSessionBlocking(appContext) ?: continue
                    api.executeWithAuthRetry(
                        initialToken = token,
                        refreshTokenSilently = { failed ->
                            YouTubeAuthHelper.authorizeSilentlyBlocking(appContext, failed)
                        }
                    ) { t -> api.setVideoCategory(t, broadcastId, category.id) }
                    return@Thread
                } catch (e: Exception) {
                    android.util.Log.w("MainActivity", "Unable to set the YouTube category", e)
                }
            }
            Handler(Looper.getMainLooper()).post {
                // Already stopped: a new broadcast that never aired is gone.
                if (!ScreenCaptureService.isRunning) return@post
                Toast.makeText(appContext, R.string.category_failed, Toast.LENGTH_LONG).show()
            }
        }, "yt-category").start()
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
            R.id.btn_capture_mode_live ->
                if (binding.switchSaveCopy.isChecked) CaptureMode.BOTH else CaptureMode.LIVE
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
            R.id.btn_camera_size_extra_large -> CameraPipSize.EXTRA_LARGE
            R.id.btn_camera_size_huge -> CameraPipSize.HUGE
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

    private fun syncCameraStageUi(hasHardwareOverride: Boolean? = null) {
        val supported = ScreenCaptureManager.isSupportedApi()
        cameraHasHardware = hasHardwareOverride ?: ScreenCaptureManager.peekCameraAvailable(this)
        val cameraEnabled = binding.switchCaptureCamera.isChecked && cameraHasHardware && supported
        binding.cameraConfigContainer.visibility = if (cameraEnabled) View.VISIBLE else View.GONE
        binding.textCaptureCameraHelper.text = getString(
            if (cameraHasHardware) R.string.helper_capture_camera_off
            else R.string.helper_capture_camera_unavailable
        )

        syncCameraPositionLabelsAndPresets()
        if (::streamPreview.isInitialized) streamPreview.refresh()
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
            getString(R.string.camera_position_custom)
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
            cameraHasHardware
        pendingLiveCameraSeq = if (allowed && !status.cameraActive) ScreenCaptureService.statusSeq else -1L
        ScreenCaptureManager.updateCameraConfig(
            context = this,
            enabled = allowed,
            size = getSelectedCameraSize(),
            posX = cameraPosX,
            posY = cameraPosY,
            mirror = binding.switchCameraMirror.isChecked,
            facing = getSelectedCameraFacing()
        )
    }

    private fun getSelectedCameraFacing(): CameraFacing =
        if (binding.toggleCameraFacing.checkedButtonId == R.id.btn_camera_back) CameraFacing.BACK else CameraFacing.FRONT

    /**
     * Shows Front/Back only on phones with both cameras, and Mirror only for the front camera
     * (the back camera is never mirrored).
     */
    private fun syncCameraFacingUi() {
        val facings = ScreenCaptureManager.peekCameraFacings(this)
        binding.cameraFacingRow.visibility = if (facings.size > 1) View.VISIBLE else View.GONE
        val wanted = ScreenCaptureManager.loadCameraFacing(this)
        val shown = ScreenCaptureManager.resolveCameraFacing(facings, wanted) ?: wanted
        val btn = if (shown == CameraFacing.BACK) R.id.btn_camera_back else R.id.btn_camera_front
        if (binding.toggleCameraFacing.checkedButtonId != btn) {
            isUpdatingCaptureUi = true
            binding.toggleCameraFacing.check(btn)
            isUpdatingCaptureUi = false
        }
        binding.cameraMirrorRow.visibility = if (shown == CameraFacing.FRONT) View.VISIBLE else View.GONE
        binding.textCameraBackNote.visibility = if (shown == CameraFacing.BACK) View.VISIBLE else View.GONE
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
        // A sign-in page left open earlier must not change the channel during this capture.
        YouTubeAuthHelper.cancelPendingSignIn(this)
        val mode = getSelectedCaptureMode()
        if (mode.includesStream && isStreamingToSignedInChannel()) {
            captureOverlayOffWarning = null
            updateCaptureStatusUi()
            ensureTokenAndPrepareYouTubeBroadcast()
        } else {
            launchProjectionPromptIntent()
        }
    }

    private fun launchProjectionPromptIntent() {
        captureOverlayOffWarning = if (
            getSelectedCaptureMode().includesStream &&
            !FloatingOverlayService.isRunning && !shouldStartChatOverlayWith(getSelectedCaptureMode())
        ) {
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
        capturePrepErrorMessage = null
        ytAuthInFlight = true
        ytAuthPendingPurpose = YtAuthPurpose.SIGN_IN
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
        // The current channel stays signed in until Google's page confirms the new channel.
        openGoogleSignInPage()
    }

    private fun clearYouTubeLogin(switchToKey: Boolean = false, showToast: Boolean = false) {
        useStreamKey = switchToKey
        ScreenCaptureManager.saveUseStreamKey(this, switchToKey)
        ytAccessToken = null
        ytBrowserAuthOpen = false
        ytActiveBrowserState = null
        val previousPicker = ytBrowserPickerDialog
        ytBrowserPickerDialog = null
        previousPicker?.dismiss()
        mainHandler.removeCallbacks(ytBrowserCancelRunnable)
        ytAuthErrorMessage = null
        capturePrepErrorMessage = null
        pendingYoutubeStreamUrl = null
        pendingYoutubeBroadcastId = null
        pendingBroadcastCreatedByApp = false
        clearExistingBroadcast()
        ScreenCaptureManager.clearYouTubeSignIn(this)
        YouTubeAuthHelper.signOut(this)
        YouTubeChannelSheet.clearAvatarCache(this)
        if (FloatingOverlayService.isRunning) broadcastConfigUpdate(includeAzureFields = false)
        updateYouTubeStatusUi()
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
        if (showToast) {
            Toast.makeText(this, R.string.yt_clear_login_done, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Gets a token for [purpose]: silently from the stored encrypted refresh token when going
     * live, otherwise through Google's web OAuth chooser ([openGoogleSignInPage]) so any channel
     * or Brand Account on the Gmail can be selected.
     */
    private fun requestYouTubeAuthorization(purpose: YtAuthPurpose, forceSignInPage: Boolean = false) {
        ytAuthPendingPurpose = purpose
        if (forceSignInPage || purpose == YtAuthPurpose.SIGN_IN || !YouTubeAuthHelper.hasStoredSignIn(this)) {
            if (isOnScreen()) openGoogleSignInPage()
            else handleYouTubeAuthFailure(getString(R.string.yt_error_left_app))
            return
        }
        ytActiveBrowserState = null
        try {
            youtubeApiExecutor.execute {
                val result = YouTubeAuthHelper.silentTokenBlocking(applicationContext)
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    when (result) {
                        is YouTubeAuthHelper.Silent.Token -> {
                            ytAccessToken = result.accessToken
                            onYouTubeAccessTokenAcquired(result.accessToken)
                        }
                        // Still signed in; only the connection failed. Don't open Google's page.
                        YouTubeAuthHelper.Silent.NetworkError ->
                            handleYouTubeAuthFailure(YouTubeAuthHelper.MSG_NETWORK)
                        is YouTubeAuthHelper.Silent.Failed -> handleYouTubeAuthFailure(result.message)
                        YouTubeAuthHelper.Silent.NeedsSignIn -> {
                            if (isOnScreen()) openGoogleSignInPage()
                            else handleYouTubeAuthFailure(getString(R.string.yt_error_left_app))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            handleYouTubeAuthFailure("Unable to start YouTube sign-in request.")
        }
    }

    private fun isOnScreen(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    /** Opens Google's OAuth page in an external browser (Chrome / user-chosen browser app). */
    private fun openGoogleSignInPage() {
        val previous = ytBrowserPickerDialog
        ytBrowserPickerDialog = null
        previous?.dismiss()
        var pendingLaunchState: String? = null
        var pickerDialog: AlertDialog? = null
        pickerDialog = BrowserLauncher.openAuthInExternalBrowser(
            context = this,
            inflater = layoutInflater,
            createAuthUri = {
                YouTubeAuthHelper.beginSignIn(this).also { uri ->
                    pendingLaunchState = uri.getQueryParameter("state")
                }
            },
            onBeforeLaunch = {
                ytActiveBrowserState = pendingLaunchState
                ytAwaitingLauncher = true
                ytBrowserAuthOpen = true
                mainHandler.removeCallbacks(ytBrowserCancelRunnable)
            },
            onLaunchFailed = {
                handleYouTubeAuthFailure(getString(R.string.yt_error_no_browser))
            },
            onPickerCancelled = {
                if (ytBrowserPickerDialog === pickerDialog) {
                    resetYouTubeAuthFlow(cancelPending = false)
                }
            },
            onDialogDismissed = {
                if (ytBrowserPickerDialog === pickerDialog) ytBrowserPickerDialog = null
            }
        )
        ytBrowserPickerDialog = pickerDialog
    }

    private fun handleYouTubeAuthRedirect(intent: Intent?): Boolean {
        if (intent?.action != ACTION_YOUTUBE_AUTH_REDIRECT) return false
        val data = intent.data
        intent.action = Intent.ACTION_MAIN
        intent.data = null
        // Never change the signed-in channel under a running capture.
        if (ScreenCaptureService.isRunning) {
            resetYouTubeAuthFlow(cancelPending = false)
            return false
        }
        val redirectState = data?.getQueryParameter("state")
        val matchesActiveBrowser =
            !ytActiveBrowserState.isNullOrEmpty() && redirectState == ytActiveBrowserState
        val otherFlowBusy = (ytAuthInFlight && ytBrowserPickerDialog == null) ||
            preparingYoutubeBroadcast ||
            captureLaunchInFlight
        if (!YouTubeOAuth.shouldAcceptRedirect(redirectState, ytActiveBrowserState, otherFlowBusy)) {
            YouTubeAuthHelper.cancelPendingSignIn(this)
            return false
        }
        val verifier = YouTubeAuthHelper.claimPendingSignIn(this, data)
        val redirect = data
        if (verifier == null || redirect == null) {
            resetYouTubeAuthFlow(
                message = getString(R.string.yt_error_sign_in_expired),
                cancelPending = true
            )
            return false
        }
        // Dismiss any stale browser picker before completing the claimed redirect so picking a
        // browser afterward cannot start a competing sign-in or trigger cancellation timeouts.
        val activePicker = ytBrowserPickerDialog
        ytBrowserPickerDialog = null
        activePicker?.dismiss()
        // If an earlier onResume timeout cancelled the Go Live attempt, finish this late redirect
        // as sign-in only rather than unexpectedly launching screen capture.
        if (!matchesActiveBrowser) {
            ytAuthPendingPurpose = YtAuthPurpose.SIGN_IN
        }
        ytActiveBrowserState = null
        ytBrowserAuthOpen = false
        ytAwaitingLauncher = false
        ytAuthErrorMessage = null
        capturePrepErrorMessage = null
        mainHandler.removeCallbacks(ytBrowserCancelRunnable)
        ytAuthInFlight = true
        if (ytAuthPendingPurpose == YtAuthPurpose.START_CAPTURE) {
            preparingYoutubeBroadcast = true
            captureLaunchInFlight = true
        }
        updateCaptureYouTubeUi()
        updateCaptureStatusUi()
        completeYouTubeSignIn(redirect, verifier)
        return true
    }

    private fun completeYouTubeSignIn(redirect: Uri, verifier: String) {
        val opGen = YouTubeAuthHelper.currentGeneration()
        val purpose = ytAuthPendingPurpose
        try {
            youtubeApiExecutor.execute {
                var newSignIn: YouTubeAuthHelper.NewSignIn? = null
                try {
                    val signIn = YouTubeAuthHelper.completeSignInBlocking(redirect, verifier)
                    newSignIn = signIn
                    if (ScreenCaptureService.isRunning || opGen != YouTubeAuthHelper.currentGeneration()) {
                        YouTubeAuthHelper.discardSignIn(signIn)
                        mainHandler.post {
                            if (isFinishing || isDestroyed) return@post
                            ytAuthInFlight = false
                            preparingYoutubeBroadcast = false
                            captureLaunchInFlight = false
                            updateCaptureYouTubeUi()
                            updateCaptureStatusUi()
                        }
                        return@execute
                    }
                    when (purpose) {
                        YtAuthPurpose.SIGN_IN -> finishSignedInChannelOnWorker(signIn, opGen)
                        YtAuthPurpose.START_CAPTURE -> mainHandler.post {
                            if (isFinishing || isDestroyed || opGen != YouTubeAuthHelper.currentGeneration()) {
                                YouTubeAuthHelper.discardSignIn(signIn)
                                if (!isFinishing && !isDestroyed) {
                                    ytAuthInFlight = false
                                    preparingYoutubeBroadcast = false
                                    captureLaunchInFlight = false
                                    updateCaptureYouTubeUi()
                                    updateCaptureStatusUi()
                                }
                                return@post
                            }
                            prepareYouTubeBroadcastOnWorker(
                                initialToken = signIn.accessToken,
                                pendingSignIn = signIn,
                                pendingSignInGen = opGen,
                                allowInteractiveReauth = false
                            )
                        }
                    }
                } catch (e: Exception) {
                    newSignIn?.let { YouTubeAuthHelper.discardSignIn(it) }
                    val msg = (e as? YouTubeApiException)?.message
                        ?: YouTubeAuthHelper.mapAuthFailureMessage(e)
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        if (opGen != YouTubeAuthHelper.currentGeneration()) {
                            ytAuthInFlight = false
                            preparingYoutubeBroadcast = false
                            captureLaunchInFlight = false
                            updateCaptureYouTubeUi()
                            updateCaptureStatusUi()
                            return@post
                        }
                        handleYouTubeAuthFailure(msg)
                    }
                }
            }
        } catch (_: Exception) {
            handleYouTubeAuthFailure("Unable to finish YouTube sign-in.")
        }
    }

    private fun onYouTubeAccessTokenAcquired(token: String) {
        if (ytAuthPendingPurpose != YtAuthPurpose.START_CAPTURE) return
        ytAccessToken = token
        prepareYouTubeBroadcastOnWorker(
            initialToken = token,
            allowInteractiveReauth = !ytReauthAttempted
        )
    }

    private fun handleYouTubeAuthFailure(message: String) {
        resetYouTubeAuthFlow(message = message, cancelPending = true)
    }

    private fun resetYouTubeAuthFlow(
        message: String? = null,
        cancelPending: Boolean = true
    ) {
        ytAuthInFlight = false
        ytAwaitingLauncher = false
        ytBrowserAuthOpen = false
        ytActiveBrowserState = null
        mainHandler.removeCallbacks(ytBrowserCancelRunnable)
        if (cancelPending) YouTubeAuthHelper.cancelPendingSignIn(this)
        if (ytAuthPendingPurpose == YtAuthPurpose.START_CAPTURE) {
            preparingYoutubeBroadcast = false
            captureLaunchInFlight = false
            captureOverlayOffWarning = null
            if (message != null) capturePrepErrorMessage = message
        } else {
            if (message != null) ytAuthErrorMessage = message
        }
        if (!isFinishing && !isDestroyed) {
            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }
    }

    private fun finishSignedInChannelOnWorker(
        signIn: YouTubeAuthHelper.NewSignIn,
        opGen: Long
    ) {
        val channel = youTubeLiveApi.fetchOwnChannel(signIn.accessToken)
        if (ScreenCaptureService.isRunning || opGen != YouTubeAuthHelper.currentGeneration()) {
            YouTubeAuthHelper.discardSignIn(signIn)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                ytAuthInFlight = false
                updateCaptureYouTubeUi()
                updateCaptureStatusUi()
            }
            return
        }
        val previousChannelId = ScreenCaptureManager.loadYouTubeChannelId(applicationContext)
        if (!YouTubeAuthHelper.commitSignIn(applicationContext, signIn, expectedGen = opGen)) {
            YouTubeAuthHelper.discardSignIn(signIn)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                ytAuthInFlight = false
                updateCaptureYouTubeUi()
                updateCaptureStatusUi()
            }
            return
        }
        ScreenCaptureManager.saveYouTubeSignIn(
            context = applicationContext,
            channelId = channel.id,
            channelTitle = channel.title,
            accountName = null,
            channelHandle = channel.handle,
            channelThumbnailUrl = channel.thumbnailUrl
        )
        ScreenCaptureManager.saveUseStreamKey(applicationContext, false)
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            ytAccessToken = signIn.accessToken
            ytAuthInFlight = false
            ytAuthErrorMessage = null
            capturePrepErrorMessage = null
            Toast.makeText(
                this,
                getString(
                    if (channel.id == previousChannelId) R.string.yt_switch_same_channel
                    else R.string.yt_channel_connected,
                    channel.title
                ),
                Toast.LENGTH_LONG
            ).show()

            useStreamKey = false
            ScreenCaptureManager.saveUseStreamKey(this, false)
            chatOptionsExpanded = false
            if (channel.id != previousChannelId) clearExistingBroadcast()
            migrateChatChannel()
            isUpdatingYouTubeUi = true
            if (binding.editYtChannelId.text?.toString()?.trim() == channel.id) {
                binding.editYtChannelId.setText("")
            }
            binding.switchYoutubeEnabled.isChecked =
                prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
            isUpdatingYouTubeUi = false
            updateYouTubeStatusUi()
            if (FloatingOverlayService.isRunning) {
                broadcastConfigUpdate(includeAzureFields = false)
            }

            updateCaptureYouTubeUi()
            updateCaptureStatusUi()
        }
    }

    private fun ensureTokenAndPrepareYouTubeBroadcast() {
        ytReauthAttempted = false
        preparingYoutubeBroadcast = true
        captureLaunchInFlight = true
        capturePrepErrorMessage = null
        ytAuthErrorMessage = null
        updateCaptureYouTubeUi()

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

    private fun prepareYouTubeBroadcastOnWorker(
        initialToken: String,
        pendingSignIn: YouTubeAuthHelper.NewSignIn? = null,
        pendingSignInGen: Long = YouTubeAuthHelper.currentGeneration(),
        allowInteractiveReauth: Boolean = true
    ) {
        val opGen = pendingSignInGen
        val title = ScreenCaptureManager.loadBroadcastTitle(this)
        val privacy = ScreenCaptureManager.loadBroadcastPrivacy(this)
        val expectedChannelId = ScreenCaptureManager.loadYouTubeChannelId(this)
        val existingStreamId = ScreenCaptureManager.loadYouTubeLiveStreamId(this)
        val pickedBroadcastId = existingBroadcastId?.takeIf { useExistingBroadcast }

        try {
            youtubeApiExecutor.execute {
                var activeGen = opGen
                // Why the last silent refresh failed: a lost connection must not prompt.
                var refreshFailure: YouTubeAuthHelper.Silent? = null
                val refreshSilently: (String) -> String? = { failed ->
                    when (val r = YouTubeAuthHelper.silentTokenBlocking(applicationContext, failed)) {
                        is YouTubeAuthHelper.Silent.Token -> {
                            refreshFailure = null
                            r.accessToken
                        }
                        else -> {
                            refreshFailure = r
                            null
                        }
                    }
                }
                try {
                    // Never go live on a channel other than the one shown on the card.
                    val (channel, verifiedToken) = youTubeLiveApi.executeWithAuthRetry(
                        initialToken = initialToken,
                        refreshTokenSilently = { failed ->
                            if (pendingSignIn != null) null else refreshSilently(failed)
                        }
                    ) { token -> youTubeLiveApi.fetchOwnChannel(token) }
                    if (channel.id != expectedChannelId) {
                        throw YouTubeApiException(
                            reason = YouTubeErrorReason.API_ERROR,
                            message = getString(R.string.yt_channel_mismatch, channel.title)
                        )
                    }
                    if (pendingSignIn != null) {
                        if (!YouTubeAuthHelper.commitSignIn(applicationContext, pendingSignIn, expectedGen = opGen)) {
                            YouTubeAuthHelper.discardSignIn(pendingSignIn)
                            ytResultHandler.post {
                                if (isFinishing || isDestroyed) return@post
                                ytAuthInFlight = false
                                preparingYoutubeBroadcast = false
                                captureLaunchInFlight = false
                                updateCaptureYouTubeUi()
                                updateCaptureStatusUi()
                            }
                            return@execute
                        }
                        activeGen = YouTubeAuthHelper.currentGeneration()
                    }
                    // Refresh stored handle/avatar metadata cleanly when available.
                    if (channel.handle.isNotBlank() || channel.thumbnailUrl.isNotBlank()) {
                        ScreenCaptureManager.saveYouTubeSignIn(
                            context = applicationContext,
                            channelId = channel.id,
                            channelTitle = channel.title,
                            accountName = null,
                            channelHandle = channel.handle,
                            channelThumbnailUrl = channel.thumbnailUrl
                        )
                    }
                    val committedGen = activeGen
                    val refresh: (String) -> String? = refreshSilently
                    val prepared = if (pickedBroadcastId != null) {
                        youTubeLiveApi.prepareExistingBroadcast(verifiedToken, refresh, pickedBroadcastId)
                    } else {
                        youTubeLiveApi.prepareLiveBroadcast(
                            initialToken = verifiedToken,
                            refreshTokenSilently = refresh,
                            existingStreamId = existingStreamId,
                            title = title,
                            privacyStatus = privacy,
                            onStreamCreated = { newStreamId ->
                                if (committedGen == YouTubeAuthHelper.currentGeneration()) {
                                    ScreenCaptureManager.saveYouTubeLiveStreamId(applicationContext, newStreamId)
                                }
                            }
                        )
                    }
                    ytResultHandler.post {
                        if (isFinishing || isDestroyed || committedGen != YouTubeAuthHelper.currentGeneration()) {
                            // Nobody will stream to it; remove it so it doesn't linger as "upcoming".
                            if (pickedBroadcastId == null) {
                                deleteBroadcastDetached(applicationContext, prepared.broadcastId)
                            }
                            if (!isFinishing && !isDestroyed) {
                                ytAuthInFlight = false
                                preparingYoutubeBroadcast = false
                                captureLaunchInFlight = false
                                updateCaptureYouTubeUi()
                                updateCaptureStatusUi()
                            }
                            return@post
                        }
                        ytAccessToken = verifiedToken
                        updateCaptureYouTubeUi()
                        if (!isOnScreen()) {
                            // The screen-share prompt can't open from the background.
                            if (pickedBroadcastId == null) {
                                deleteBroadcastDetached(applicationContext, prepared.broadcastId)
                            }
                            ytAuthInFlight = false
                            preparingYoutubeBroadcast = false
                            captureLaunchInFlight = false
                            captureOverlayOffWarning = null
                            capturePrepErrorMessage = getString(R.string.yt_error_left_app)
                            updateCaptureYouTubeUi()
                            updateCaptureStatusUi()
                            return@post
                        }
                        ytAuthInFlight = false
                        pendingYoutubeStreamUrl = prepared.rtmpsUrl
                        pendingYoutubeBroadcastId = prepared.broadcastId
                        pendingBroadcastCreatedByApp = pickedBroadcastId == null
                        ytAwaitingLauncher = true
                        launchProjectionPromptIntent()
                    }
                } catch (e: Exception) {
                    if (pendingSignIn != null && activeGen == opGen) {
                        YouTubeAuthHelper.discardSignIn(pendingSignIn)
                    }
                    val failure = refreshFailure
                    var msg = (e as? YouTubeApiException)?.message
                        ?: "Failed to create YouTube broadcast."
                    var unauthorized = (e as? YouTubeApiException)?.reason == YouTubeErrorReason.UNAUTHORIZED
                    if (unauthorized) {
                        // Still signed in; only the refresh failed. Show why instead of prompting.
                        when (failure) {
                            YouTubeAuthHelper.Silent.NetworkError -> {
                                msg = YouTubeAuthHelper.MSG_NETWORK
                                unauthorized = false
                            }
                            is YouTubeAuthHelper.Silent.Failed -> {
                                msg = failure.message
                                unauthorized = false
                            }
                            else -> Unit
                        }
                    }
                    val pickedGone = pickedBroadcastId != null &&
                        (e as? YouTubeApiException)?.reason == YouTubeErrorReason.NOT_FOUND
                    ytResultHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        if (activeGen != YouTubeAuthHelper.currentGeneration()) {
                            ytAuthInFlight = false
                            preparingYoutubeBroadcast = false
                            captureLaunchInFlight = false
                            updateCaptureYouTubeUi()
                            updateCaptureStatusUi()
                            return@post
                        }
                        if (pickedGone) clearExistingBroadcast()
                        if (unauthorized || (e as? YouTubeApiException)?.reason == YouTubeErrorReason.API_ERROR) {
                            ytAccessToken = null
                        }
                        if (unauthorized) {
                            if (allowInteractiveReauth) {
                                ytReauthAttempted = true
                                ytAuthInFlight = true
                                updateCaptureYouTubeUi()
                                requestYouTubeAuthorization(YtAuthPurpose.START_CAPTURE, forceSignInPage = true)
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
            if (pendingSignIn != null) YouTubeAuthHelper.discardSignIn(pendingSignIn)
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
        val streamingViaChannel = ScreenCaptureManager.shouldStreamWithSignedInChannel(
            useStreamKey = useStreamKey,
            isSignedIn = signedIn
        )

        binding.captureSignedInSection.visibility = if (streamingViaChannel) View.VISIBLE else View.GONE
        binding.layoutCaptureYtAccount.visibility = if (signedIn) View.VISIBLE else View.GONE
        if (signedIn) {
            val channelTitle = ScreenCaptureManager.loadYouTubeChannelTitle(this)
                .ifBlank { ScreenCaptureManager.loadYouTubeChannelId(this) }
            val channelHandle = ScreenCaptureManager.loadYouTubeChannelHandle(this)
            val thumbnailUrl = ScreenCaptureManager.loadYouTubeChannelThumbnail(this)
            val needsReconnect = !YouTubeAuthHelper.hasStoredSignIn(this)
            binding.textCaptureYtChannel.text = channelTitle
            YouTubeChannelSheet.bindSubtitle(
                context = this,
                view = binding.textCaptureYtSubtitle,
                handle = channelHandle,
                needsReconnect = needsReconnect,
                usingStreamKey = useStreamKey
            )
            YouTubeChannelSheet.bindAvatar(
                context = this,
                avatarView = binding.imgCaptureYtAvatar,
                monogramView = binding.textCaptureYtMonogram,
                channelTitle = channelTitle,
                thumbnailUrl = thumbnailUrl,
                mainHandler = mainHandler
            )
        } else {
            binding.imgCaptureYtAvatar.tag = null
            binding.imgCaptureYtAvatar.setImageDrawable(null)
            binding.imgCaptureYtAvatar.visibility = View.GONE
        }
        val desiredTop = if (signedIn) dpToPx(8) else 0
        if ((binding.textCaptureYtError.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin != desiredTop) {
            binding.textCaptureYtError.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = desiredTop
            }
        }
        binding.captureYtBroadcastSection.visibility = if (useExistingBroadcast) View.GONE else View.VISIBLE
        binding.captureExistingSection.visibility = if (useExistingBroadcast) View.VISIBLE else View.GONE
        binding.btnPickBroadcast.text = when {
            loadingBroadcasts -> getString(R.string.broadcast_loading)
            existingBroadcastId != null -> existingBroadcastLabel
            else -> getString(R.string.btn_pick_broadcast)
        }
        binding.textExistingNote.text = listOfNotNull(
            getString(R.string.existing_broadcast_note),
            existingBroadcastSharedWith?.let { getString(R.string.existing_broadcast_shared, it) }
        ).joinToString("\n")
        binding.btnBroadcastCategory.text = ScreenCaptureManager.loadBroadcastCategory(this).label
        binding.inputLayoutCaptureStreamKey.visibility = if (useStreamKey) View.VISIBLE else View.GONE
        binding.btnCaptureKeyToggle.visibility = if (!signedIn || useStreamKey) View.VISIBLE else View.GONE
        binding.btnCaptureKeyToggle.text = getString(
            when {
                !useStreamKey -> R.string.btn_use_stream_key
                signedIn -> R.string.btn_use_connected_channel
                else -> R.string.btn_use_sign_in
            }
        )
        val ownTitle = if (signedIn) {
            ScreenCaptureManager.loadYouTubeChannelTitle(this)
                .ifBlank { ScreenCaptureManager.signedInChannelId(this) }
        } else {
            ""
        }
        updateStreamKeyChatNoteUi(signedIn = signedIn, ownTitle = ownTitle)

        if (!ytAuthErrorMessage.isNullOrBlank()) {
            binding.textCaptureYtError.text = ytAuthErrorMessage
            binding.textCaptureYtError.visibility = View.VISIBLE
        } else {
            binding.textCaptureYtError.visibility = View.GONE
        }
    }

    private fun updateStreamKeyChatNoteUi(signedIn: Boolean, ownTitle: String) {
        if (!useStreamKey) {
            binding.layoutStreamKeyChatNote.visibility = View.GONE
            return
        }
        val chatEnabled = prefs.getBoolean(FloatingOverlayService.PREF_ENABLE_YOUTUBE, false)
        val savedInput = prefs.getString(FloatingOverlayService.PREF_YT_CHANNEL_ID, "")?.trim().orEmpty()
        val currentFieldText = binding.editYtChannelId.text?.toString()?.trim().orEmpty()
        val hint = resolveStreamKeyChatHint(
            chatEnabled = chatEnabled,
            savedChannelInput = savedInput,
            draftChannelInput = currentFieldText,
            signedIn = signedIn,
            ownChannelTitle = ownTitle
        )
        binding.layoutStreamKeyChatNote.visibility = View.VISIBLE
        when (hint.state) {
            StreamKeyChatState.CHAT_OFF -> {
                binding.textStreamKeyChatNote.setText(R.string.stream_key_chat_off)
                binding.btnStreamKeyChatAction.setText(R.string.btn_stream_key_chat_setup)
            }
            StreamKeyChatState.DRAFT_PENDING -> {
                binding.textStreamKeyChatNote.text = getString(R.string.stream_key_chat_pending, hint.arg)
                binding.btnStreamKeyChatAction.setText(R.string.btn_stream_key_chat_review)
            }
            StreamKeyChatState.SAVED_CUSTOM -> {
                binding.textStreamKeyChatNote.text = getString(R.string.stream_key_chat_configured, hint.arg)
                binding.btnStreamKeyChatAction.setText(R.string.btn_stream_key_chat_change)
            }
            StreamKeyChatState.SIGNED_IN_CHANNEL -> {
                binding.textStreamKeyChatNote.text = getString(R.string.stream_key_chat_signed_in, hint.arg)
                binding.btnStreamKeyChatAction.setText(R.string.btn_stream_key_chat_change)
            }
            StreamKeyChatState.MISSING_CHANNEL -> {
                binding.textStreamKeyChatNote.setText(R.string.stream_key_chat_missing)
                binding.btnStreamKeyChatAction.setText(R.string.btn_stream_key_chat_set)
            }
        }
    }

    private var isMicSliderTracking = false
    private var micMeterRunning = false
    private var micMeterLevel = 0f
    private var micMeterHint = 0
    private var micMeterColor = 0
    private var micLoudUntil = 0L
    private val micMeterTick = object : Runnable {
        override fun run() {
            updateMicMeter()
            if (micMeterRunning) mainHandler.postDelayed(this, 100L)
        }
    }

    /** Keeps [view] as tall as its longest text, so a change doesn't move what is below it. */
    private fun reserveLines(view: TextView, vararg texts: Int) {
        view.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val width = right - left - view.paddingLeft - view.paddingRight
            if (width <= 0 || right - left == oldRight - oldLeft && view.minLines > 1) return@addOnLayoutChangeListener
            val lines = texts.maxOf { id ->
                val text = getString(id)
                StaticLayout.Builder.obtain(text, 0, text.length, view.paint, width)
                    .setBreakStrategy(view.breakStrategy)
                    .setHyphenationFrequency(view.hyphenationFrequency)
                    .build().lineCount
            }
            if (lines != view.minLines) view.post { view.minLines = lines }
        }
    }

    private fun showSettings() {
        val view = DialogSettingsBinding.inflate(layoutInflater)
        val buttons = mapOf(
            AppTheme.SYSTEM to R.id.btn_theme_system,
            AppTheme.LIGHT to R.id.btn_theme_light,
            AppTheme.DARK to R.id.btn_theme_dark
        )
        view.toggleTheme.check(buttons.getValue(AppTheme.load(this)))
        val signedInChannel = ScreenCaptureManager.loadYouTubeChannelTitle(this)
            .ifBlank { ScreenCaptureManager.loadYouTubeChannelId(this) }
        val isYtSignedIn = ScreenCaptureManager.isYouTubeSignedIn(this)
        view.rowClearYtLogin.text = if (isYtSignedIn && signedInChannel.isNotBlank()) {
            getString(R.string.settings_clear_yt_login_connected, signedInChannel)
        } else {
            getString(R.string.settings_clear_yt_login)
        }
        view.textVersion.text = getString(R.string.app_version, currentVersionName())
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_title)
            .setView(view.root)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        openDialog = dialog
        view.toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            dialog.dismiss()
            AppTheme.save(this, buttons.entries.first { it.value == checkedId }.key)
        }
        view.rowClearYtLogin.setOnClickListener {
            dialog.dismiss()
            if (isCaptureActive() || ytAuthInFlight || captureLaunchInFlight || loadingBroadcasts) {
                Toast.makeText(this, R.string.yt_clear_busy, Toast.LENGTH_LONG).show()
            } else {
                clearYouTubeLogin(
                    switchToKey = useStreamKey,
                    showToast = true
                )
            }
        }
        view.rowCheckUpdates.setOnClickListener {
            dialog.dismiss()
            checkForUpdates()
        }
        view.rowLicences.setOnClickListener {
            dialog.dismiss()
            showLicences()
        }
    }

    private fun currentVersionName(): String =
        packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()

    /** Runs [block] on the main thread if this screen is still alive and [job] is still current. */
    private fun postUpdateResult(job: AppUpdater, block: () -> Unit) = runOnUiThread {
        if (isFinishing || isDestroyed || updater !== job) return@runOnUiThread
        block()
    }

    private fun showUpdateProgress(title: String, job: AppUpdater): DialogUpdateProgressBinding {
        val view = DialogUpdateProgressBinding.inflate(layoutInflater)
        openDialog?.dismiss()
        openDialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view.root)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                job.cancel()
                if (updater === job) updater = null
            }
            .show()
        return view
    }

    /** Asks GitHub for a newer release. Only ever runs because the user tapped Check for updates. */
    private fun checkForUpdates() {
        if (updater != null) return
        val job = AppUpdater()
        updater = job
        val current = currentVersionName()
        showUpdateProgress(getString(R.string.update_checking), job)
        val progressDialog = openDialog
        updateExecutor.execute {
            val result = runCatching { job.findUpdate(current) }
            postUpdateResult(job) {
                updater = null
                dismissUpdateProgress(progressDialog)
                result.onSuccess { release ->
                    if (release == null) showUpdateMessage(getString(R.string.update_up_to_date, current))
                    else showUpdateAvailable(release)
                }.onFailure { showUpdateError(it, R.string.update_error_check) }
            }
        }
    }

    private fun showUpdateAvailable(release: ReleaseInfo) {
        val notes = release.notes
            .replace("**", "")
            .lines()
            .joinToString("\n") { it.trimStart('#', ' ').ifEmpty { it } }
            .trim()
            .let { if (it.length > 1500) it.take(1500).trimEnd() + "…" else it }
        val body = getString(
            R.string.update_available_body,
            currentVersionName(),
            Formatter.formatShortFileSize(this, release.apkSize)
        )
        openDialog?.dismiss()
        openDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available_title, release.version))
            .setMessage(if (notes.isEmpty()) body else "$body\n\n$notes")
            .setPositiveButton(R.string.update_now) { _, _ -> startUpdate(release) }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    /** Downloads, checks and installs [release]. Only ever runs because the user tapped Update now. */
    private fun startUpdate(release: ReleaseInfo) {
        if (updater != null) return
        if (isCaptureActive()) {
            showUpdateMessage(getString(R.string.update_busy))
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            openDialog?.dismiss()
            openDialog = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.update_permission_title)
                .setMessage(R.string.update_permission_body)
                .setPositiveButton(R.string.update_open_settings) { _, _ ->
                    updateAwaitingPermission = release
                    try {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                        )
                    } catch (e: ActivityNotFoundException) {
                        updateAwaitingPermission = null
                        showUpdateError(R.string.update_error_install)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        val job = AppUpdater()
        updater = job
        val view = showUpdateProgress(getString(R.string.update_downloading, release.version), job)
        val progressDialog = openDialog
        view.progressUpdate.isIndeterminate = false
        view.progressUpdate.max = 1000
        val totalText = Formatter.formatShortFileSize(this, release.apkSize)
        view.textUpdateProgress.text = getString(R.string.update_progress, Formatter.formatShortFileSize(this, 0), totalText)
        val app = applicationContext
        val updateDir = File(cacheDir, "updates")
        updateExecutor.execute {
            var lastStep = -1
            val result = runCatching {
                val apk = job.download(release, updateDir) { done, total ->
                    val step = (done * 1000 / total).toInt()
                    if (step != lastStep) {
                        lastStep = step
                        postUpdateResult(job) {
                            view.progressUpdate.setProgressCompat(step, false)
                            view.textUpdateProgress.text = getString(
                                R.string.update_progress,
                                Formatter.formatShortFileSize(this, done),
                                totalText
                            )
                        }
                    }
                }
                postUpdateResult(job) {
                    // Material can't switch a visible bar to indeterminate; keep it full instead.
                    view.progressUpdate.setProgressCompat(1000, false)
                    view.textUpdateProgress.setText(R.string.update_verifying)
                }
                try {
                    AppUpdater.verifyApk(app, apk)
                    // Last chance to back out: the user cancelled, or this screen went away.
                    if (job.isCancelled || updater !== job || isDestroyed) {
                        throw UpdateException(R.string.update_cancelled)
                    }
                    AppUpdater.install(app, apk, job)
                } finally {
                    apk.delete()
                }
            }
            postUpdateResult(job) {
                updater = null
                dismissUpdateProgress(progressDialog)
                result.onFailure { showUpdateError(it, R.string.update_error_download) }
            }
        }
    }

    /** Closes only the progress dialog: an installer error may already be showing on top of it. */
    private fun dismissUpdateProgress(progressDialog: androidx.appcompat.app.AlertDialog?) {
        progressDialog?.dismiss()
        if (openDialog === progressDialog) openDialog = null
    }

    private fun showUpdateError(error: Throwable, @androidx.annotation.StringRes fallback: Int) {
        val res = (error as? UpdateException)?.messageRes ?: fallback
        if (res == R.string.update_cancelled) return
        showUpdateError(res)
    }

    private fun showUpdateError(@androidx.annotation.StringRes messageRes: Int) {
        if (messageRes == R.string.update_cancelled) return
        openDialog?.dismiss()
        openDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_failed_title)
            .setMessage(messageRes)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showUpdateMessage(message: String) {
        openDialog?.dismiss()
        openDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_check)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Whichever app dialog is showing, apart from [stopDialog]. */
    private var openDialog: androidx.appcompat.app.AlertDialog? = null

    private fun showLicences() {
        fun read(id: Int) = resources.openRawResource(id).bufferedReader().use { it.readText() }
        openDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.licences_title)
            .setMessage(
                listOf(
                    getString(R.string.licences_rnnoise_intro),
                    read(R.raw.rnnoise_license),
                    getString(R.string.licences_apache_intro),
                    read(R.raw.apache_license),
                    getString(R.string.licences_mit_intro),
                    read(R.raw.mit_licenses)
                ).joinToString("\n\n")
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun updateMicControlsUi() {
        val visible = binding.switchCaptureMic.isChecked && ScreenCaptureManager.isSupportedApi()
        binding.layoutMicControls.visibility = if (visible) View.VISIBLE else View.GONE
        binding.textMicVolumeValue.text =
            getString(R.string.capture_stream_tts_volume_value, MicAudioControls.volumePercent)
        binding.textMicNoiseHint.setText(
            when {
                MicAudioControls.fallbackGainListener != null -> R.string.mic_noise_hint_fallback
                MicAudioControls.noiseMode == MicNoiseMode.OFF -> R.string.mic_noise_hint_off
                MicAudioControls.noiseMode == MicNoiseMode.STANDARD -> R.string.mic_noise_hint_standard
                RnNoise.isAvailable -> R.string.mic_noise_hint_strong
                else -> R.string.mic_noise_hint_unavailable
            }
        )
        syncMicMeter()
    }

    /** The level meter only runs while it can show something and the screen is visible. */
    private fun syncMicMeter() {
        val run = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && binding.layoutMicControls.visibility == View.VISIBLE &&
            ScreenCaptureService.isRunning
        if (run == micMeterRunning) {
            if (!run) updateMicMeter()
            return
        }
        micMeterRunning = run
        // Drop the peak collected while nobody was looking.
        MicAudioControls.takeLevel()
        micMeterLevel = 0f
        micLoudUntil = 0L
        mainHandler.removeCallbacks(micMeterTick)
        if (run) mainHandler.post(micMeterTick) else updateMicMeter()
    }

    private fun updateMicMeter() {
        val measured = micMeterRunning && MicAudioControls.fallbackGainListener == null
        // Rises at once, falls slowly, so short peaks stay readable.
        micMeterLevel = if (measured) maxOf(MicAudioControls.takeLevel(), micMeterLevel * 0.8f) else 0f
        binding.meterMic.setProgressCompat((micMeterLevel * 100).roundToInt().coerceIn(0, 100), false)
        if (::streamPreview.isInitialized) streamPreview.updateMicLevel(micMeterLevel)
        val now = SystemClock.elapsedRealtime()
        // Stays a moment, so the text doesn't flicker on every peak.
        if (micMeterLevel >= 0.999f) micLoudUntil = now + 2_000L
        val loud = measured && MicAudioControls.volumePercent > 0 && now < micLoudUntil
        val hint = when {
            MicAudioControls.volumePercent == 0 -> R.string.mic_level_muted
            micMeterRunning && !measured -> R.string.mic_level_unmeasured
            !measured -> R.string.mic_level_idle
            loud -> R.string.mic_level_loud
            else -> R.string.mic_level_live
        }
        if (hint != micMeterHint) {
            micMeterHint = hint
            binding.textMicLevelHint.setText(hint)
        }
        val color = if (loud) R.color.baba_error_text else R.color.baba_green_text
        if (color != micMeterColor) {
            micMeterColor = color
            binding.meterMic.setIndicatorColor(ContextCompat.getColor(this, color))
        }
    }

    private fun updateCaptureStatusUi() {
        // The session can end by itself while the question is open.
        if (stopDialog != null && !isCaptureActive()) {
            stopDialog?.dismiss()
            stopDialog = null
        }
        if (!ScreenCaptureManager.isSupportedApi()) {
            binding.pillCaptureStatus.text = getString(R.string.capture_pill_unsupported)
            binding.pillCaptureStatus.setTextColor(ContextCompat.getColor(this, R.color.baba_warning_text))
            binding.pillCaptureStatus.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.baba_warning_bg))
            // The card says it; the header keeps room for the app name.
            binding.btnHeaderCaptureStatus.visibility = View.GONE
            binding.textCaptureStatus.text = getString(R.string.capture_status_unsupported)
            binding.btnToggleCapture.text = getString(R.string.btn_start_recording)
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
                pillText = getString(
                    when {
                        status.mode == CaptureMode.BOTH && status.youtubeBroadcast -> R.string.capture_pill_live_rec
                        status.mode == CaptureMode.BOTH -> R.string.capture_pill_streaming_rec
                        status.youtubeBroadcast -> R.string.capture_pill_live
                        else -> R.string.capture_pill_streaming
                    }
                )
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
        // Title, timer and button say the rest; the pill stays for errors and for "also recording".
        val runningBoth = status.state == CaptureState.LIVE && status.mode == CaptureMode.BOTH
        val isOff = pillText == getString(R.string.capture_pill_off)
        binding.pillCaptureStatus.visibility =
            if (runningBoth || pillText == getString(R.string.capture_pill_error)) View.VISIBLE else View.GONE
        val headerText = if (runningBoth) {
            getString(if (status.youtubeBroadcast) R.string.capture_pill_live else R.string.capture_pill_streaming)
        } else {
            pillText
        }
        binding.btnHeaderCaptureStatus.visibility = if (isOff) View.GONE else View.VISIBLE
        // While something runs, its state matters more than the app name.
        binding.headerTitle.visibility = if (isOff) View.VISIBLE else View.GONE
        binding.pillHeaderCaptureStatus.text = headerText
        binding.pillHeaderCaptureStatus.setTextColor(ContextCompat.getColor(this, pillTextColor))
        binding.pillHeaderCaptureStatus.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, pillBgColor))
        binding.btnHeaderCaptureStatus.contentDescription =
            getString(R.string.cd_header_capture_pill, headerText)
        updateCaptureAdvancedSummary()
        val selectedMode = getSelectedCaptureMode()
        val streamSelected = selectedMode.includesStream
        val readyHint = getString(
            when {
                !streamSelected -> R.string.capture_hint_record
                isStreamingToSignedInChannel() || !useStreamKey -> R.string.capture_hint_live
                else -> R.string.capture_hint_live_key
            }
        )
        binding.textCaptureTitle.text = when {
            active && status.state.isActive -> CaptureConfig.sessionTitle(status)
            captureLaunchInFlight || active -> getString(R.string.btn_starting)
            streamSelected -> getString(R.string.capture_title_ready_live)
            else -> getString(R.string.capture_title_ready_record)
        }
        if (active && status.startedAtElapsedMs > 0L) {
            if (binding.chronoCapture.base != status.startedAtElapsedMs ||
                binding.chronoCapture.visibility != View.VISIBLE
            ) {
                binding.chronoCapture.base = status.startedAtElapsedMs
                binding.chronoCapture.visibility = View.VISIBLE
                binding.chronoCapture.start()
            }
        } else {
            binding.chronoCapture.stop()
            binding.chronoCapture.visibility = View.GONE
        }
        // While running, only what can still be changed stays on screen.
        binding.toggleCaptureMode.visibility = if (active) View.GONE else View.VISIBLE
        binding.layoutCaptureStreamDestination.visibility =
            if (!active && streamSelected) View.VISIBLE else View.GONE
        binding.captureVideoSettings.visibility = if (active) View.GONE else View.VISIBLE
        binding.rowCaptureDucking.visibility = if (active) View.GONE else View.VISIBLE
        binding.textCaptureStatus.text = when {
            captureLaunchInFlight && !active -> getString(
                if (preparingYoutubeBroadcast && !useExistingBroadcast) R.string.capture_status_creating_broadcast
                else R.string.capture_status_starting
            )
            prepError != null -> prepError
            status.state == CaptureState.IDLE && status.savedFileName == null ->
                readyHint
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

        val overlayOffActive = active && status.mode?.includesStream == true && !FloatingOverlayService.isRunning
        val overlayOffActiveMsg = getString(R.string.capture_warning_overlay_off_active)
        val primaryWarning = when {
            !status.warningMessage.isNullOrBlank() && status.warningMessage != overlayOffActiveMsg ->
                status.warningMessage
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
        val micWarn = status.micWarning?.takeIf { it.isNotBlank() && it != primaryWarning }
        val warningText = listOfNotNull(primaryWarning, micWarn, camWarn).joinToString("\n")
        if (warningText.isNotBlank()) {
            binding.textCaptureWarning.text = warningText
            binding.textCaptureWarning.visibility = View.VISIBLE
        } else {
            binding.textCaptureWarning.visibility = View.GONE
        }

        binding.btnCaptureOpenSettings.visibility = if (showOpenSettings) View.VISIBLE else View.GONE

        val runningStream = active && status.mode?.includesStream == true
        binding.btnToggleCapture.text = getString(
            when {
                runningStream -> R.string.btn_end_stream
                active -> R.string.btn_stop_recording
                captureLaunchInFlight -> R.string.btn_starting
                !streamSelected -> R.string.btn_start_recording
                needsSignInFirst(selectedMode) ->
                    if (ytAuthInFlight) R.string.btn_yt_signing_in else R.string.btn_yt_sign_in
                !isStreamingToSignedInChannel() -> R.string.btn_start_streaming
                useExistingBroadcast && existingBroadcastId == null -> R.string.btn_pick_broadcast
                else -> R.string.btn_go_live
            }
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
                ContextCompat.getColor(this, R.color.baba_cta)
            )
            binding.btnToggleCapture.setTextColor(
                ContextCompat.getColor(this, R.color.baba_ink)
            )
            binding.btnToggleCapture.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.baba_cta_stroke)
            )
            binding.btnToggleCapture.strokeWidth = (1.5f * resources.displayMetrics.density).roundToInt()
        }

        val enableInputs = !active && !captureLaunchInFlight
        val controlAlpha = if (enableInputs) 1f else 0.55f
        binding.toggleCaptureMode.isEnabled = enableInputs
        binding.toggleCaptureMode.alpha = controlAlpha
        binding.btnCaptureModeRecord.isEnabled = enableInputs
        binding.btnCaptureModeLive.isEnabled = enableInputs
        binding.switchSaveCopy.isEnabled = enableInputs
        binding.toggleBroadcastSource.isEnabled = enableInputs
        binding.btnBroadcastNew.isEnabled = enableInputs
        binding.btnBroadcastExisting.isEnabled = enableInputs
        binding.btnPickBroadcast.isEnabled = enableInputs
        binding.btnBroadcastCategory.isEnabled = enableInputs
        listOf(
            binding.toggleBroadcastSource,
            binding.btnPickBroadcast,
            binding.btnBroadcastCategory
        ).forEach { it.alpha = controlAlpha }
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
        val ytActionsEnabled = enableInputs && !ytAuthInFlight && !loadingBroadcasts
        binding.btnCaptureYtSwitch.isEnabled = ytActionsEnabled
        binding.btnCaptureYtSwitch.alpha = if (ytActionsEnabled) 1f else 0.55f
        binding.btnCaptureKeyToggle.isEnabled = ytActionsEnabled
        binding.btnCaptureKeyToggle.alpha = if (ytActionsEnabled) 1f else 0.55f
        binding.inputLayoutCaptureBroadcastTitle.isEnabled = enableInputs
        binding.editCaptureBroadcastTitle.isEnabled = enableInputs
        binding.toggleCapturePrivacy.isEnabled = enableInputs
        binding.toggleCapturePrivacy.alpha = controlAlpha
        binding.btnPrivacyPublic.isEnabled = enableInputs
        binding.btnPrivacyUnlisted.isEnabled = enableInputs
        binding.btnPrivacyPrivate.isEnabled = enableInputs
        binding.inputLayoutCaptureStreamKey.isEnabled = enableInputs
        binding.editCaptureStreamKey.isEnabled = enableInputs
        binding.btnStreamKeyChatAction.isEnabled = enableInputs
        binding.btnStreamKeyChatAction.alpha = controlAlpha
        // The microphone can be turned on or off mid-session, so follow what the service reports.
        binding.switchCaptureMic.isEnabled = !captureLaunchInFlight
        if (!active) {
            pendingMicRequestId = 0L
        } else {
            val answered = pendingMicRequestId != 0L && status.micRequestId == pendingMicRequestId
            if (answered) {
                pendingMicRequestId = 0L
                // Keep the saved choice equal to what actually happened, so a failed toggle can't
                // silently start the next session with the mic on.
                ScreenCaptureManager.saveMicEnabled(this, status.micActive)
            }
            if (pendingMicRequestId == 0L && binding.switchCaptureMic.isChecked != status.micActive) {
                isUpdatingCaptureUi = true
                binding.switchCaptureMic.isChecked = status.micActive
                isUpdatingCaptureUi = false
            }
        }
        updateMicControlsUi()
        binding.switchCaptureDucking.isEnabled = enableInputs
        // Stream TTS Volume & Facecam PiP controls stay adjustable live while streaming or recording.
        binding.sliderStreamTtsVolume.isEnabled = ScreenCaptureManager.isSupportedApi()
        cameraHasHardware = ScreenCaptureManager.peekCameraAvailable(this)
        val cameraUiEnabled = ScreenCaptureManager.isSupportedApi() &&
            cameraHasHardware &&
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
        binding.cameraConfigContainer.alpha = if (cameraUiEnabled) 1f else 0.55f
        binding.toggleCameraCorner.isEnabled = cameraUiEnabled
        binding.btnCameraCornerTl.isEnabled = cameraUiEnabled
        binding.btnCameraCornerTr.isEnabled = cameraUiEnabled
        binding.btnCameraCornerBl.isEnabled = cameraUiEnabled
        binding.btnCameraCornerBr.isEnabled = cameraUiEnabled
        binding.toggleCameraSize.isEnabled = cameraUiEnabled
        binding.btnCameraSizeSmall.isEnabled = cameraUiEnabled
        binding.btnCameraSizeMedium.isEnabled = cameraUiEnabled
        binding.btnCameraSizeLarge.isEnabled = cameraUiEnabled
        binding.btnCameraSizeExtraLarge.isEnabled = cameraUiEnabled
        binding.btnCameraSizeHuge.isEnabled = cameraUiEnabled
        binding.switchCameraMirror.isEnabled = cameraUiEnabled
        binding.toggleCameraFacing.isEnabled = cameraUiEnabled
        binding.btnCameraFront.isEnabled = cameraUiEnabled
        binding.btnCameraBack.isEnabled = cameraUiEnabled
        syncCameraStageUi(cameraHasHardware)
        // While a start request is in flight, block a second tap (button stays Start/Stop otherwise).
        binding.btnToggleCapture.isEnabled = !captureLaunchInFlight && !ytAuthInFlight && !loadingBroadcasts
        binding.btnToggleCapture.alpha = if (binding.btnToggleCapture.isEnabled) 1f else 0.55f
        if (::streamPreview.isInitialized) streamPreview.refresh()
    }

    private fun handlePreviewPipMoved(posX: Float, posY: Float, isFinal: Boolean) {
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
        if (::streamPreview.isInitialized) {
            if (isFinal) streamPreview.refresh() else streamPreview.updatePipPositionOnly(posX, posY)
        }
    }

    private fun createStreamPreviewController(): StreamPreviewController {
        return StreamPreviewController(
            activity = this,
            cardBinding = binding.streamPreviewCard,
            scrollContainer = binding.scrollTabLive,
            overlayPrefs = prefs,
            host = object : StreamPreviewController.Host {
                override fun buildPreviewInputs(
                    inlineCollapsed: Boolean,
                    inlineVisibleEnough: Boolean,
                    fullscreenOpen: Boolean,
                    bubbleShowMessage: Boolean,
                    micLevel: Float
                ): PreviewInputs {
                    val mode = getSelectedCaptureMode()
                    val status = ScreenCaptureService.statusFlow.value
                    val active = ScreenCaptureService.isRunning || status.state.isActive
                    val orientation = getSelectedCaptureOrientation()
                    val metrics = resources.displayMetrics
                    val (simW, _) = CompositionMath.capturedScreenSize(
                        realW = metrics.widthPixels,
                        realH = metrics.heightPixels,
                        orientation = orientation,
                        alignToTargetOrientation = !active
                    )
                    val (defaultX, defaultY) = CompositionMath.defaultOverlayAnchor(
                        safeLeft = 0,
                        safeTop = dpToPx(24),
                        safeRight = simW.coerceAtLeast(dpToPx(120)),
                        density = metrics.density
                    )
                    val anchorX = prefs.getInt(FloatingOverlayService.PREF_X, defaultX)
                    val anchorY = prefs.getInt(FloatingOverlayService.PREF_Y, defaultY)
                    return PreviewInputs(
                        mode = mode,
                        orientation = orientation,
                        quality = getSelectedCaptureQuality(),
                        bitrate = getSelectedCaptureBitrate(),
                        fit = getSelectedFrameFit(),
                        cameraSwitchOn = binding.switchCaptureCamera.isChecked,
                        cameraHardware = cameraHasHardware,
                        cameraPermission = ScreenCaptureManager.hasCameraPermission(this@MainActivity),
                        apiSupported = ScreenCaptureManager.isSupportedApi(),
                        cameraSize = getSelectedCameraSize(),
                        cameraPosX = cameraPosX,
                        cameraPosY = cameraPosY,
                        facing = getSelectedCameraFacing(),
                        mirror = binding.switchCameraMirror.isChecked,
                        micEnabled = binding.switchCaptureMic.isChecked,
                        micVolumePercent = MicAudioControls.volumePercent,
                        micLevel = micLevel,
                        streamTtsVolumePercent = binding.sliderStreamTtsVolume.value.roundToInt().coerceIn(0, 100),
                        ttsSpeakingNow = TtsSpeakingState.isSpeaking(),
                        captureLaunchInFlight = captureLaunchInFlight,
                        serviceRunning = ScreenCaptureService.isRunning,
                        status = status,
                        overlayRunning = FloatingOverlayService.isRunning,
                        overlayWillAutoStart = shouldStartChatOverlayWith(mode),
                        bubbleFontSize = getSelectedFontSize(),
                        bubbleFontStyle = getSelectedFontStyle(),
                        bubbleThemeIndex = previewThemeIndex,
                        bubbleAnchorX = anchorX,
                        bubbleAnchorY = anchorY,
                        bubbleShowMessage = bubbleShowMessage,
                        lifecycleStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                        tabGoLiveActive = activeTabIndex == TAB_GO_LIVE,
                        inlineCollapsed = inlineCollapsed,
                        inlineVisibleEnough = inlineVisibleEnough,
                        fullscreenOpen = fullscreenOpen,
                        cameraUiEnabled = ScreenCaptureManager.isSupportedApi() &&
                            cameraHasHardware &&
                            !captureLaunchInFlight,
                        fitUiEnabled = !active && !captureLaunchInFlight && ScreenCaptureManager.isSupportedApi()
                    )
                }

                override fun onPreviewPipMoved(posX: Float, posY: Float, isFinal: Boolean) {
                    handlePreviewPipMoved(posX, posY, isFinal)
                }

                override fun onPreviewCycleTheme() {
                    applyPreviewTheme(previewThemeIndex + 1)
                }

                override fun onPreviewPickFit(fit: FrameFit) {
                    if (!isCaptureActive() && !captureLaunchInFlight) {
                        binding.toggleCaptureFrame.check(
                            if (fit == FrameFit.FILL) R.id.btn_capture_frame_fill else R.id.btn_capture_frame_fit
                        )
                    }
                }

                override fun onPreviewRequestCameraPermission() {
                    if (!ScreenCaptureManager.hasCameraPermission(this@MainActivity)) {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }
        )
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }
}
