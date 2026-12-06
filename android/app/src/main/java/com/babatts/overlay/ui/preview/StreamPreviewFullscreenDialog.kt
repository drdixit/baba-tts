package com.babatts.overlay.ui.preview

import android.content.Context
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.babatts.overlay.R
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.databinding.DialogStreamPreviewFullscreenBinding
import com.babatts.overlay.ui.DualKawaseGlassDrawable
import kotlin.math.roundToInt

/**
 * Full-bleed dark studio preview dialog reusing the active [MainActivity] state and exclusively
 * borrowing the preview Camera2 session while open.
 */
class StreamPreviewFullscreenDialog(
    context: Context,
    private val callbacks: Callbacks
) : ComponentDialog(context, R.style.Theme_BabaTTS_FullscreenPreview) {

    interface Callbacks {
        fun onPipMoved(posX: Float, posY: Float, isFinal: Boolean)
        fun onToggleBubbleMode()
        fun onCycleTheme()
        fun onPickFit(fit: FrameFit)
        fun onPlaceholderAction(state: PreviewCameraState)
        fun onRetryCamera()
        fun onDialogShown(dialog: StreamPreviewFullscreenDialog)
        fun onDialogDismissed(dialog: StreamPreviewFullscreenDialog)
    }

    private lateinit var binding: DialogStreamPreviewFullscreenBinding
    private var isUpdatingControls = false
    private var basePaddingPx = 0
    private var lastViewportW = 0
    private var lastViewportH = 0
    private var lastVertical = true

    val compositionView: StreamCompositionView
        get() = binding.fullscreenStreamView

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)
        binding = DialogStreamPreviewFullscreenBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val win = window
        if (win != null) {
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(win, false)
            val controller = WindowCompat.getInsetsController(win, binding.root)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }

        basePaddingPx = (12f * context.resources.displayMetrics.density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(
                bars.left + basePaddingPx,
                bars.top + basePaddingPx,
                bars.right + basePaddingPx,
                bars.bottom + basePaddingPx
            )
            insets
        }

        binding.fullscreenStreamView.setSizingMode(inlineCap = false)
        binding.fullscreenStreamView.onPipMoved = { x, y, final -> callbacks.onPipMoved(x, y, final) }
        binding.fullscreenStreamView.onBubbleTapped = { callbacks.onToggleBubbleMode() }
        binding.fullscreenStreamView.onPipPlaceholderTapped = { st -> callbacks.onPlaceholderAction(st) }
        binding.fullscreenStreamView.onPipRetryTapped = { callbacks.onRetryCamera() }

        binding.btnFullscreenClose.setOnClickListener { dismiss() }
        binding.btnFullscreenBubbleMode.setOnClickListener { callbacks.onToggleBubbleMode() }
        binding.btnFullscreenTheme.setOnClickListener { callbacks.onCycleTheme() }
        binding.fullscreenToggleFit.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingControls) return@addOnButtonCheckedListener
            callbacks.onPickFit(
                if (checkedId == R.id.btn_fullscreen_fill) FrameFit.FILL else FrameFit.FIT
            )
        }

        binding.root.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val vw = (right - left - binding.root.paddingLeft - binding.root.paddingRight).coerceAtLeast(1)
            val vh = (bottom - top - binding.root.paddingTop - binding.root.paddingBottom).coerceAtLeast(1)
            if (vw != lastViewportW || vh != lastViewportH) {
                lastViewportW = vw
                lastViewportH = vh
                updateResponsiveChrome(vw, vh, lastVertical)
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    dismiss()
                }
            }
        )
        setOnShowListener { callbacks.onDialogShown(this) }
        setOnDismissListener {
            binding.fullscreenStreamView.releaseDrawables()
            callbacks.onDialogDismissed(this)
        }
    }

    fun bind(
        inputs: PreviewInputs,
        cameraState: PreviewCameraState,
        feedState: PreviewCameraController.LiveFeedState,
        stateBadgeText: String,
        specText: String,
        hintText: String
    ) {
        if (!::binding.isInitialized) return
        if (lastVertical != inputs.orientation.isVertical) {
            lastVertical = inputs.orientation.isVertical
            if (lastViewportW > 0 && lastViewportH > 0) {
                updateResponsiveChrome(lastViewportW, lastViewportH, lastVertical)
            }
        }
        binding.fullscreenStreamView.bind(
            inputs = inputs,
            cameraState = cameraState,
            feedState = feedState,
            target = PreviewSurfaceTarget.FULLSCREEN
        )
        binding.fullscreenStreamView.contentDescription = context.getString(
            R.string.cd_stream_preview_stage,
            if (inputs.orientation.isVertical) "9:16" else "16:9"
        )
        binding.fullscreenBadgeState.text = stateBadgeText
        binding.fullscreenBadgeSpec.text = specText
        binding.fullscreenHintText.text = hintText

        binding.btnFullscreenBubbleMode.setText(
            if (inputs.bubbleShowMessage) R.string.stream_preview_mode_idle
            else R.string.stream_preview_mode_message
        )
        val themes = DualKawaseGlassDrawable.CHAT_THEMES
        val theme = themes[((inputs.bubbleThemeIndex % themes.size) + themes.size) % themes.size]
        binding.btnFullscreenTheme.text = context.getString(R.string.stream_preview_theme_chip, theme.name)

        isUpdatingControls = true
        binding.fullscreenToggleFit.check(
            if (inputs.fit == FrameFit.FILL) R.id.btn_fullscreen_fill else R.id.btn_fullscreen_fit
        )
        isUpdatingControls = false

        val fitEnabled = inputs.fitUiEnabled
        binding.fullscreenToggleFit.isEnabled = fitEnabled
        binding.fullscreenToggleFit.alpha = if (fitEnabled) 1f else 0.55f
        binding.btnFullscreenFit.isEnabled = fitEnabled
        binding.btnFullscreenFill.isEnabled = fitEnabled
    }

    private fun updateResponsiveChrome(viewportW: Int, viewportH: Int, isVertical: Boolean) {
        val density = context.resources.displayMetrics.density
        val aspect = if (isVertical) 9f / 16f else 16f / 9f
        val spec = CompositionMath.fullscreenLayout(
            viewportW = viewportW.toFloat(),
            viewportH = viewportH.toFloat(),
            aspect = aspect,
            topBottomChromePx = 200f * density,
            sideRailPx = 270f * density
        )
        val wantOrientation = if (spec.useSideRail) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val stageLp = binding.fullscreenStageHolder.layoutParams as LinearLayout.LayoutParams
        val scrollLp = binding.fullscreenControlsScroll.layoutParams as LinearLayout.LayoutParams
        val changedOrientation = binding.fullscreenPreviewRoot.orientation != wantOrientation
        if (changedOrientation) {
            binding.fullscreenPreviewRoot.orientation = wantOrientation
            if (spec.useSideRail) {
                stageLp.width = 0
                stageLp.height = LinearLayout.LayoutParams.MATCH_PARENT
                stageLp.weight = 1f
                scrollLp.width = (260f * density).roundToInt()
                scrollLp.height = LinearLayout.LayoutParams.MATCH_PARENT
                scrollLp.marginStart = (12f * density).roundToInt()
                binding.fullscreenChromePanel.setPadding(0, 0, 0, 0)
            } else {
                stageLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                stageLp.height = 0
                stageLp.weight = 1f
                scrollLp.width = LinearLayout.LayoutParams.MATCH_PARENT
                scrollLp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                scrollLp.marginStart = 0
                binding.fullscreenChromePanel.setPadding(0, (10f * density).roundToInt(), 0, 0)
            }
            binding.fullscreenStageHolder.layoutParams = stageLp
            binding.fullscreenControlsScroll.layoutParams = scrollLp
        }
    }
}
