package com.babatts.overlay.ui.preview

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.babatts.overlay.R
import com.babatts.overlay.capture.CameraFacing
import com.babatts.overlay.capture.CaptureState
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.capture.ScreenCaptureManager
import com.babatts.overlay.databinding.ViewStreamPreviewCardBinding
import com.babatts.overlay.service.FloatingOverlayService
import com.babatts.overlay.ui.DualKawaseGlassDrawable
import kotlin.math.roundToInt

/**
 * Coordinates the inline Stream Preview card, fullscreen preview dialog, overlay pref listener,
 * scroll visibility tracking, and single-owner [PreviewCameraController] lifecycle.
 */
class StreamPreviewController(
    private val activity: ComponentActivity,
    private val cardBinding: ViewStreamPreviewCardBinding,
    private val scrollContainer: ScrollView,
    private val overlayPrefs: SharedPreferences,
    private val host: Host
) : DefaultLifecycleObserver {

    interface Host {
        fun buildPreviewInputs(
            inlineCollapsed: Boolean,
            inlineVisibleEnough: Boolean,
            fullscreenOpen: Boolean,
            bubbleShowMessage: Boolean,
            micLevel: Float
        ): PreviewInputs

        fun onPreviewPipMoved(posX: Float, posY: Float, isFinal: Boolean)
        fun onPreviewCycleTheme()
        fun onPreviewPickFit(fit: FrameFit)
        fun onPreviewRequestCameraPermission()
    }

    companion object {
        private const val PREF_INLINE_EXPANDED = "stream_preview_expanded"
        private const val STATE_INLINE_EXPANDED = "state_stream_preview_expanded"
        private const val STATE_BUBBLE_SHOW_MESSAGE = "state_stream_preview_bubble_msg"
        private const val STATE_FULLSCREEN_OPEN = "state_stream_preview_fullscreen"
    }

    private var lifecycleStarted = false
    private var isReleased = false
    private var isExpanded = ScreenCaptureManager.getPrefs(activity).getBoolean(PREF_INLINE_EXPANDED, true)
    private var bubbleShowMessage = true
    private var inlineVisibleEnough = true
    private var micLevel = 0f
    private var wantFullscreenOnStart = false

    private var fullscreenDialog: StreamPreviewFullscreenDialog? = null
    private val visibleRect = Rect()
    private val capturePrefs = ScreenCaptureManager.getPrefs(activity)

    private val cameraController = PreviewCameraController(activity) {
        updateUiOnly()
    }

    private val overlayPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == FloatingOverlayService.PREF_X ||
            key == FloatingOverlayService.PREF_Y ||
            key == FloatingOverlayService.PREF_FONT_SIZE ||
            key == FloatingOverlayService.PREF_FONT_STYLE ||
            key == FloatingOverlayService.PREF_ENABLE_YOUTUBE
        ) {
            refresh()
        }
    }

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        val nextVisible = computeInlineVisibleEnough()
        if (nextVisible != inlineVisibleEnough) {
            inlineVisibleEnough = nextVisible
            refresh()
        }
    }

    init {
        activity.lifecycle.addObserver(this)
        cardBinding.viewStreamPreview.setSizingMode(inlineCap = true)
        cameraController.attachTextureViews(
            inlineView = cardBinding.viewStreamPreview.cameraTextureView,
            fullscreenView = null
        )

        cardBinding.viewStreamPreview.onPipMoved = { x, y, final ->
            host.onPreviewPipMoved(x, y, final)
        }
        cardBinding.viewStreamPreview.onBubbleTapped = {
            toggleBubbleMode()
        }
        cardBinding.viewStreamPreview.onPipPlaceholderTapped = { st ->
            if (st is PreviewCameraState.NeedsPermission) {
                host.onPreviewRequestCameraPermission()
            }
        }
        cardBinding.viewStreamPreview.onPipRetryTapped = {
            retryCamera()
        }
        cardBinding.viewStreamPreview.onOverlayVisibilityChanged = { visibleFrac ->
            if (!isReleased) {
                bindBadgesOnly(currentInputs(), visibleFrac)
            }
        }

        cardBinding.rowStreamPreviewToggle.setOnClickListener {
            isExpanded = !isExpanded
            capturePrefs.edit { putBoolean(PREF_INLINE_EXPANDED, isExpanded) }
            refresh()
        }
        cardBinding.btnStreamPreviewFullscreen.setOnClickListener {
            openFullscreen()
        }
        cardBinding.btnStreamPreviewBubbleMode.setOnClickListener {
            toggleBubbleMode()
        }
        cardBinding.btnStreamPreviewTheme.setOnClickListener {
            host.onPreviewCycleTheme()
        }

        applyCollapsedUi()
    }

    fun restoreState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        if (savedInstanceState.containsKey(STATE_INLINE_EXPANDED)) {
            isExpanded = savedInstanceState.getBoolean(STATE_INLINE_EXPANDED, isExpanded)
        }
        bubbleShowMessage = savedInstanceState.getBoolean(STATE_BUBBLE_SHOW_MESSAGE, true)
        wantFullscreenOnStart = savedInstanceState.getBoolean(STATE_FULLSCREEN_OPEN, false)
        applyCollapsedUi()
    }

    fun saveState(outState: Bundle) {
        outState.putBoolean(STATE_INLINE_EXPANDED, isExpanded)
        outState.putBoolean(STATE_BUBBLE_SHOW_MESSAGE, bubbleShowMessage)
        outState.putBoolean(STATE_FULLSCREEN_OPEN, fullscreenDialog?.isShowing == true || wantFullscreenOnStart)
    }

    override fun onStart(owner: LifecycleOwner) {
        lifecycleStarted = true
        inlineVisibleEnough = computeInlineVisibleEnough()
        cameraController.registerDisplayListener()
        overlayPrefs.registerOnSharedPreferenceChangeListener(overlayPrefListener)
        scrollContainer.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        if (wantFullscreenOnStart && fullscreenDialog == null) {
            wantFullscreenOnStart = false
            openFullscreen()
        }
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        lifecycleStarted = false
        overlayPrefs.unregisterOnSharedPreferenceChangeListener(overlayPrefListener)
        if (scrollContainer.viewTreeObserver.isAlive) {
            scrollContainer.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        }
        refresh()
        cameraController.unregisterDisplayListener()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        release()
    }

    fun onConfigurationChanged() {
        cameraController.applyActiveTransform()
        refresh()
    }

    fun updateMicLevel(level: Float) {
        if (isReleased) return
        val next = level.coerceIn(0f, 1f)
        if (kotlin.math.abs(next - micLevel) < 0.04f) return
        micLevel = next
        if (!lifecycleStarted) return
        val inputs = currentInputs()
        bindBadgesOnly(inputs, cardBinding.viewStreamPreview.lastOverlayVisibleFraction())
    }

    fun updatePipPositionOnly(posX: Float, posY: Float) {
        if (isReleased) return
        cardBinding.viewStreamPreview.updatePipPositionOnly(posX, posY)
        val dlg = fullscreenDialog
        if (dlg != null && dlg.isShowing) {
            dlg.compositionView.updatePipPositionOnly(posX, posY)
        }
    }

    fun refresh() {
        if (isReleased) return
        val inputs = currentInputs()
        val cameraState = PreviewCameraPolicy.decide(inputs)
        cameraController.reconcile(cameraState, inputs.mirror)
        bindUi(inputs, cameraState)
    }

    /** Hard gate guaranteeing no preview Camera2 session remains open before ScreenCaptureService starts. */
    fun awaitCameraReleased(then: () -> Unit) {
        if (isReleased) {
            then()
            return
        }
        cameraController.awaitCameraReleased(then)
    }

    fun openFullscreen() {
        if (isReleased || activity.isFinishing || activity.isDestroyed) return
        val existing = fullscreenDialog
        if (existing != null && existing.isShowing) return
        val dlg = StreamPreviewFullscreenDialog(
            context = activity,
            callbacks = object : StreamPreviewFullscreenDialog.Callbacks {
                override fun onPipMoved(posX: Float, posY: Float, isFinal: Boolean) {
                    host.onPreviewPipMoved(posX, posY, isFinal)
                }

                override fun onToggleBubbleMode() = toggleBubbleMode()
                override fun onCycleTheme() = host.onPreviewCycleTheme()
                override fun onPickFit(fit: FrameFit) = host.onPreviewPickFit(fit)
                override fun onPlaceholderAction(state: PreviewCameraState) {
                    if (state is PreviewCameraState.NeedsPermission) {
                        host.onPreviewRequestCameraPermission()
                    }
                }

                override fun onRetryCamera() = retryCamera()

                override fun onDialogShown(dialog: StreamPreviewFullscreenDialog) {
                    if (isReleased) {
                        dialog.dismiss()
                        return
                    }
                    cameraController.attachTextureViews(
                        inlineView = cardBinding.viewStreamPreview.cameraTextureView,
                        fullscreenView = dialog.compositionView.cameraTextureView
                    )
                    refresh()
                }

                override fun onDialogDismissed(dialog: StreamPreviewFullscreenDialog) {
                    if (fullscreenDialog === dialog) {
                        fullscreenDialog = null
                    }
                    cameraController.detachFullscreenTextureView()
                    if (!isReleased) {
                        refresh()
                    }
                }
            }
        )
        fullscreenDialog = dlg
        dlg.show()
        refresh()
    }

    fun closeFullscreen() {
        wantFullscreenOnStart = false
        fullscreenDialog?.dismiss()
        fullscreenDialog = null
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        closeFullscreen()
        overlayPrefs.unregisterOnSharedPreferenceChangeListener(overlayPrefListener)
        if (scrollContainer.viewTreeObserver.isAlive) {
            scrollContainer.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        }
        cameraController.releaseImmediately()
        cardBinding.viewStreamPreview.releaseDrawables()
    }

    private fun toggleBubbleMode() {
        if (isReleased) return
        bubbleShowMessage = !bubbleShowMessage
        refresh()
    }

    private fun retryCamera() {
        if (isReleased) return
        val inputs = currentInputs()
        val state = PreviewCameraPolicy.decide(inputs)
        cameraController.retryError(state, inputs.mirror)
        bindUi(inputs, state)
    }

    private fun updateUiOnly() {
        if (isReleased) return
        val inputs = currentInputs()
        val state = PreviewCameraPolicy.decide(inputs)
        bindUi(inputs, state)
    }

    private fun currentInputs(): PreviewInputs = host.buildPreviewInputs(
        inlineCollapsed = !isExpanded,
        inlineVisibleEnough = inlineVisibleEnough,
        fullscreenOpen = fullscreenDialog?.isShowing == true,
        bubbleShowMessage = bubbleShowMessage,
        micLevel = micLevel
    )

    private fun bindUi(inputs: PreviewInputs, cameraState: PreviewCameraState) {
        applyCollapsedUi()
        cardBinding.textStreamPreviewSummary.text = CompositionMath.formatPreviewSummary(
            orientation = inputs.orientation,
            quality = inputs.quality,
            bitrate = inputs.bitrate,
            fit = inputs.fit,
            overlayVisible = inputs.overlayVisibleInPreview,
            cameraEnabled = inputs.cameraSwitchOn && inputs.cameraHardware && inputs.apiSupported,
            micEnabled = inputs.micEnabled,
            mode = inputs.mode,
            statusState = inputs.status.state
        )

        val inlineFeed = cameraController.feedStateFor(PreviewSurfaceTarget.INLINE, cameraState)
        if (isExpanded) {
            cardBinding.viewStreamPreview.bind(
                inputs = inputs,
                cameraState = cameraState,
                feedState = inlineFeed,
                target = PreviewSurfaceTarget.INLINE
            )
            cardBinding.viewStreamPreview.contentDescription = activity.getString(
                R.string.cd_stream_preview_stage,
                if (inputs.orientation.isVertical) "9:16" else "16:9"
            )
        }

        val visibleFrac = cardBinding.viewStreamPreview.lastOverlayVisibleFraction()
        bindBadgesOnly(inputs, visibleFrac)

        val dlg = fullscreenDialog
        if (dlg != null && dlg.isShowing) {
            val fullFeed = cameraController.feedStateFor(PreviewSurfaceTarget.FULLSCREEN, cameraState)
            val fullStateBadge = stateBadgeLabel(inputs)
            val fullSpec = specBadgeLabel(inputs) + " · " + cameraBadgeLabel(inputs, cameraState)
            val hint = hintLabel(inputs, dlg.compositionView.lastOverlayVisibleFraction())
            dlg.bind(inputs, cameraState, fullFeed, fullStateBadge, fullSpec, hint)
        }
    }

    private fun bindBadgesOnly(inputs: PreviewInputs, bubbleVisibleFraction: Float) {
        val stateLabel = stateBadgeLabel(inputs)
        cardBinding.badgePreviewState.text = stateLabel
        when (inputs.status.state) {
            CaptureState.LIVE -> {
                cardBinding.badgePreviewState.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.baba_live_soft)
                )
                cardBinding.badgePreviewState.setTextColor(
                    ContextCompat.getColor(activity, R.color.baba_live_text)
                )
            }
            CaptureState.RECORDING -> {
                cardBinding.badgePreviewState.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.baba_green_soft)
                )
                cardBinding.badgePreviewState.setTextColor(
                    ContextCompat.getColor(activity, R.color.baba_green_text)
                )
            }
            CaptureState.PREPARING, CaptureState.RECONNECTING -> {
                cardBinding.badgePreviewState.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.baba_warning_bg)
                )
                cardBinding.badgePreviewState.setTextColor(
                    ContextCompat.getColor(activity, R.color.baba_warning_text)
                )
            }
            CaptureState.IDLE, CaptureState.ERROR -> {
                cardBinding.badgePreviewState.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.baba_surface_inset)
                )
                cardBinding.badgePreviewState.setTextColor(
                    ContextCompat.getColor(activity, R.color.baba_text_secondary)
                )
            }
        }

        cardBinding.badgePreviewVideo.text = specBadgeLabel(inputs)
        val cameraState = PreviewCameraPolicy.decide(inputs)
        cardBinding.badgePreviewCamera.text = cameraBadgeLabel(inputs, cameraState)
        cardBinding.badgePreviewMic.text = when {
            !inputs.micEnabled -> activity.getString(R.string.stream_preview_badge_mic_off)
            inputs.micVolumePercent == 0 -> activity.getString(R.string.stream_preview_badge_mic_muted)
            else -> activity.getString(R.string.stream_preview_badge_mic_on, inputs.micVolumePercent)
        }
        val micHot = inputs.micEnabled && inputs.micVolumePercent > 0 && micLevel > 0.08f
        cardBinding.badgePreviewMic.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                activity,
                if (micHot) R.color.baba_green_soft else R.color.baba_surface_inset
            )
        )
        cardBinding.badgePreviewMic.setTextColor(
            ContextCompat.getColor(
                activity,
                if (micHot) R.color.baba_green_text else R.color.baba_text_secondary
            )
        )

        val bubbleCropped = inputs.overlayVisibleInPreview && bubbleVisibleFraction < 0.96f
        cardBinding.badgePreviewOverlay.text = when {
            bubbleCropped -> activity.getString(R.string.stream_preview_badge_bubble_cropped)
            !inputs.overlayVisibleInPreview -> activity.getString(R.string.stream_preview_badge_overlay_off)
            inputs.ttsSpeakingNow -> activity.getString(
                R.string.stream_preview_badge_overlay_speaking,
                inputs.streamTtsVolumePercent
            )
            else -> activity.getString(R.string.stream_preview_badge_overlay_on)
        }
        val overlayBadgeWarn = bubbleCropped || !inputs.overlayVisibleInPreview
        cardBinding.badgePreviewOverlay.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                activity,
                if (overlayBadgeWarn) R.color.baba_warning_bg else R.color.baba_surface_inset
            )
        )
        cardBinding.badgePreviewOverlay.setTextColor(
            ContextCompat.getColor(
                activity,
                if (overlayBadgeWarn) R.color.baba_warning_text else R.color.baba_text_secondary
            )
        )

        cardBinding.btnStreamPreviewBubbleMode.setText(
            if (inputs.bubbleShowMessage) R.string.stream_preview_mode_idle
            else R.string.stream_preview_mode_message
        )
        val themes = DualKawaseGlassDrawable.CHAT_THEMES
        val theme = themes[((inputs.bubbleThemeIndex % themes.size) + themes.size) % themes.size]
        cardBinding.btnStreamPreviewTheme.text = activity.getString(R.string.stream_preview_theme_chip, theme.name)
        cardBinding.textStreamPreviewHint.text = hintLabel(inputs, bubbleVisibleFraction)
    }

    private fun applyCollapsedUi() {
        cardBinding.streamPreviewContainer.visibility = if (isExpanded) View.VISIBLE else View.GONE
        cardBinding.iconStreamPreviewChevron.rotation = if (isExpanded) 180f else 0f
        ViewCompat.setStateDescription(
            cardBinding.rowStreamPreviewToggle,
            activity.getString(if (isExpanded) R.string.cd_state_expanded else R.string.cd_state_collapsed)
        )
    }

    private fun computeInlineVisibleEnough(): Boolean {
        val stage = cardBinding.viewStreamPreview
        if (!stage.isShown || stage.height <= 0) return isExpanded
        val anyVisible = stage.getLocalVisibleRect(visibleRect)
        return anyVisible && visibleRect.height() >= (stage.height * 0.25f).roundToInt()
    }

    private fun stateBadgeLabel(inputs: PreviewInputs): String = when (inputs.status.state) {
        CaptureState.LIVE -> activity.getString(
            if (inputs.mode.includesRecording) R.string.stream_preview_badge_live_rec
            else R.string.stream_preview_badge_live
        )
        CaptureState.RECORDING -> activity.getString(R.string.stream_preview_badge_rec)
        CaptureState.PREPARING -> activity.getString(R.string.stream_preview_badge_starting)
        CaptureState.RECONNECTING -> activity.getString(R.string.stream_preview_badge_reconnecting)
        CaptureState.IDLE, CaptureState.ERROR -> activity.getString(R.string.stream_preview_badge_preview)
    }

    private fun specBadgeLabel(inputs: PreviewInputs): String {
        val aspect = if (inputs.orientation.isVertical) "9:16" else "16:9"
        val fit = if (inputs.fit == FrameFit.FILL) "Fill" else "Fit"
        return "$aspect · ${inputs.quality.shortName} · $fit"
    }

    private fun cameraBadgeLabel(inputs: PreviewInputs, state: PreviewCameraState): String = when (state) {
        is PreviewCameraState.InStream -> if (inputs.status.cameraActive) {
            activity.getString(R.string.stream_preview_badge_cam_live)
        } else {
            activity.getString(R.string.stream_preview_badge_cam_off)
        }
        is PreviewCameraState.Run,
        PreviewCameraState.NeedsPermission,
        PreviewCameraState.Paused,
        PreviewCameraState.CaptureLaunching -> activity.getString(
            if (inputs.facing == CameraFacing.BACK) R.string.stream_preview_badge_cam_back
            else R.string.stream_preview_badge_cam_front
        )
        PreviewCameraState.CameraOff,
        PreviewCameraState.NoHardware,
        PreviewCameraState.Unsupported -> activity.getString(R.string.stream_preview_badge_cam_off)
    }

    private fun hintLabel(inputs: PreviewInputs, bubbleVisibleFraction: Float): String {
        if (inputs.overlayVisibleInPreview && bubbleVisibleFraction < 0.96f) {
            return activity.getString(R.string.stream_preview_hint_cropped_bubble)
        }
        val res = activity.resources.displayMetrics
        val physicalPortrait = res.widthPixels < res.heightPixels
        if (inputs.fit == FrameFit.FILL && !inputs.orientation.isVertical && physicalPortrait) {
            return activity.getString(R.string.stream_preview_hint_rotate)
        }
        if (inputs.fit == FrameFit.FILL) {
            val cfg = com.babatts.overlay.capture.CaptureConfig.videoConfigForOrientation(inputs.orientation, inputs.quality)
            val alignToTarget = !inputs.serviceRunning && !inputs.status.state.isActive
            val (simW, simH) = CompositionMath.capturedScreenSize(
                realW = res.widthPixels,
                realH = res.heightPixels,
                orientation = inputs.orientation,
                alignToTargetOrientation = alignToTarget
            )
            val content = CompositionMath.screenContentRect(
                screenW = simW,
                screenH = simH,
                frameW = cfg.width,
                frameH = cfg.height,
                fit = FrameFit.FILL
            )
            val cropPct = CompositionMath.fillCropPercent(content)
            if (cropPct > 0) {
                return activity.getString(R.string.stream_preview_hint_fill_crop, cropPct)
            }
        }
        return activity.getString(R.string.stream_preview_hint_default)
    }
}
