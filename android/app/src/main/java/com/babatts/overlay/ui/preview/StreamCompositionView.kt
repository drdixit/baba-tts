package com.babatts.overlay.ui.preview

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.babatts.overlay.R
import com.babatts.overlay.capture.CameraPipCorner
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.ui.DualKawaseGlassDrawable
import com.babatts.overlay.ui.RoundedHighlightTextView
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Interactive 9:16 / 16:9 stream compositor preview showing exact outgoing framing:
 * 1. Black stream frame & simulated device screen positioned via Fit vs Fill,
 * 2. Active TTS overlay bubble scaled proportionally to the virtual screen,
 * 3. Draggable, rounded, cyan-bordered Camera PiP with live [TextureView] feed or status placeholder.
 */
class StreamCompositionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var onPipMoved: ((posX: Float, posY: Float, isFinal: Boolean) -> Unit)? = null
    var onBubbleTapped: (() -> Unit)? = null
    var onPipPlaceholderTapped: ((PreviewCameraState) -> Unit)? = null
    var onPipRetryTapped: (() -> Unit)? = null
    var onOverlayVisibilityChanged: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val stageCornerRadiusPx = 12f * density

    private inner class VirtualBubbleHost(context: Context) : FrameLayout(context) {
        var virtualWidthPx: Int = 1080
        var virtualHeightPx: Int = 2400

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            val cwSpec = MeasureSpec.makeMeasureSpec(virtualWidthPx.coerceAtLeast(120), MeasureSpec.AT_MOST)
            val chSpec = MeasureSpec.makeMeasureSpec(virtualHeightPx.coerceAtLeast(120), MeasureSpec.AT_MOST)
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility != View.GONE) {
                    child.measure(cwSpec, chSpec)
                }
            }
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility != View.GONE) {
                    child.layout(0, 0, child.measuredWidth, child.measuredHeight)
                }
            }
        }
    }

    private inner class PipCardFrameLayout(context: Context) : FrameLayout(context) {
        private val borderRect = RectF()
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xE000A2E8.toInt()
        }
        var borderWidthPx: Float = 2f
        var cornerRadiusPx: Float = 8f * density

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (width <= 0 || height <= 0 || borderWidthPx <= 0f) return
            val inset = borderWidthPx * 0.5f
            borderRect.set(inset, inset, width - inset, height - inset)
            borderPaint.strokeWidth = borderWidthPx
            val innerR = (cornerRadiusPx - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(borderRect, innerR, innerR, borderPaint)
        }
    }

    private val stageFrameBox: FrameLayout
    private val backdropView: StageBackdropView
    private val overlayClipHost: VirtualBubbleHost
    private val bubbleRootView: View
    private val bubblePill: LinearLayout
    private val bubbleWaveContainer: LinearLayout
    private val bubbleWave1: View
    private val bubbleWave2: View
    private val bubbleWave3: View
    private val bubbleAuthor: TextView
    private val bubbleSubtitles: RoundedHighlightTextView
    private val bubbleControls: View
    private var glassDrawable: DualKawaseGlassDrawable? = null

    private val pipCardBox: PipCardFrameLayout
    val cameraTextureView: TextureView
    private val pipPlaceholder: LinearLayout
    private val pipIcon: ImageView
    private val pipPlaceholderLabel: TextView

    private var pipCornerRadiusPx = 8f * density
    private var lastInputs: PreviewInputs? = null
    private var lastCameraState: PreviewCameraState = PreviewCameraState.CameraOff
    private var lastFeedState: PreviewCameraController.LiveFeedState = PreviewCameraController.LiveFeedState.HIDDEN
    private var lastSurfaceTarget: PreviewSurfaceTarget = PreviewSurfaceTarget.INLINE
    private var useInlineCap = true

    private var screenContentNorm = CompositionMath.FRect(0f, 0f, 1f, 1f)
    private var screenDisplayW = 1080
    private var screenDisplayH = 2400
    private var stageW = 0f
    private var stageH = 0f
    private var pipRect = CompositionMath.FRect(0f, 0f, 0f, 0f)
    private var cachedBubbleVisibleFraction = 1f

    private var dragMode = DragMode.NONE
    private var dragGrabOffsetX = 0f
    private var dragGrabOffsetY = 0f
    private var touchDownX = 0f
    private var touchDownY = 0f

    private enum class DragMode { NONE, PIP_DRAG, PIP_TAP, BUBBLE_TAP, EMPTY_TAP }

    init {
        clipChildren = false
        clipToPadding = false

        stageFrameBox = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            setBackgroundColor(Color.BLACK)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, stageCornerRadiusPx)
                }
            }
            clipToOutline = true
        }

        backdropView = StageBackdropView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        stageFrameBox.addView(backdropView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        overlayClipHost = VirtualBubbleHost(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        stageFrameBox.addView(overlayClipHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        bubbleRootView = LayoutInflater.from(context).inflate(R.layout.overlay_bubble, overlayClipHost, false)
        bubblePill = bubbleRootView.findViewById(R.id.overlay_root)
        bubbleWaveContainer = bubbleRootView.findViewById(R.id.wave_container)
        bubbleWave1 = bubbleRootView.findViewById(R.id.wave_bar_1)
        bubbleWave2 = bubbleRootView.findViewById(R.id.wave_bar_2)
        bubbleWave3 = bubbleRootView.findViewById(R.id.wave_bar_3)
        bubbleAuthor = bubbleRootView.findViewById(R.id.text_author)
        bubbleSubtitles = bubbleRootView.findViewById(R.id.text_subtitles)
        bubbleControls = bubbleRootView.findViewById(R.id.controls_container)
        bubbleControls.visibility = View.GONE
        bubbleRootView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        attachGlassDrawable()
        overlayClipHost.addView(bubbleRootView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        pipCardBox = PipCardFrameLayout(context).apply {
            setBackgroundColor(0xFF0F172A.toInt())
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, pipCornerRadiusPx)
                }
            }
            clipToOutline = true
        }
        cameraTextureView = TextureView(context)
        pipCardBox.addView(cameraTextureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        pipPlaceholder = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xE60F172A.toInt())
            val pad = (4f * density).roundToInt()
            setPadding(pad, pad, pad, pad)
        }
        pipIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_person_pip)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val iconPx = (22f * density).roundToInt()
        pipPlaceholder.addView(pipIcon, LinearLayout.LayoutParams(iconPx, iconPx))

        pipPlaceholderLabel = TextView(context).apply {
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            gravity = Gravity.CENTER
            maxLines = 2
        }
        pipPlaceholder.addView(
            pipPlaceholderLabel,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (2f * density).roundToInt()
            }
        )
        pipCardBox.addView(pipPlaceholder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        stageFrameBox.addView(pipCardBox, LayoutParams(0, 0))

        addView(stageFrameBox, LayoutParams(0, 0, Gravity.CENTER))
        setupAccessibilityActions()
    }

    fun setSizingMode(inlineCap: Boolean) {
        if (useInlineCap != inlineCap) {
            useInlineCap = inlineCap
            requestLayout()
        }
    }

    fun lastOverlayVisibleFraction(): Float = cachedBubbleVisibleFraction

    fun bind(
        inputs: PreviewInputs,
        cameraState: PreviewCameraState,
        feedState: PreviewCameraController.LiveFeedState,
        target: PreviewSurfaceTarget
    ) {
        val orientationChanged = lastInputs?.orientation != inputs.orientation
        lastInputs = inputs
        lastCameraState = cameraState
        lastFeedState = feedState
        lastSurfaceTarget = target

        val metrics = readScreenMetrics()
        val alignToStream = !inputs.serviceRunning && !inputs.status.state.isActive
        val (simW, simH) = CompositionMath.capturedScreenSize(
            realW = metrics.widthPx,
            realH = metrics.heightPx,
            orientation = inputs.orientation,
            alignToTargetOrientation = alignToStream
        )
        screenDisplayW = simW
        screenDisplayH = simH

        val cfg = CaptureConfig.videoConfigForOrientation(inputs.orientation, inputs.quality)
        screenContentNorm = CompositionMath.screenContentRect(
            screenW = simW,
            screenH = simH,
            frameW = cfg.width,
            frameH = cfg.height,
            fit = inputs.fit
        )
        backdropView.setScreenContent(screenContentNorm)

        updateOverlayBubble(inputs, metrics)
        updatePipCardVisibilityAndPlaceholder(inputs, cameraState, feedState)

        if (orientationChanged) {
            requestLayout()
        }
        layoutCompositionChildren()
    }

    /** Fast lightweight PiP coordinate update while dragging (skips bubble re-measure). */
    fun updatePipPositionOnly(posX: Float, posY: Float) {
        val current = lastInputs ?: return
        lastInputs = current.copy(cameraPosX = posX, cameraPosY = posY)
        layoutPipCardOnly()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (glassDrawable == null) {
            attachGlassDrawable()
            lastInputs?.let { updateOverlayBubble(it, readScreenMetrics()) }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        releaseDrawables()
    }

    fun releaseDrawables() {
        bubblePill.background = null
        glassDrawable?.callback = null
        glassDrawable = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(16)
        val orientation = lastInputs?.orientation ?: CaptureConfig.DEFAULT_ORIENTATION
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(16)
        if (useInlineCap) {
            val sz = CompositionMath.inlineStageSize(availW, screenH, orientation, density)
            setMeasuredDimension(
                resolveSize(availW, widthMeasureSpec),
                resolveSize(sz.heightPx + paddingTop + paddingBottom, heightMeasureSpec)
            )
            stageW = sz.widthPx.toFloat()
            stageH = sz.heightPx.toFloat()
        } else {
            val availH = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(16)
            val aspect = if (orientation.isVertical) 9f / 16f else 16f / 9f
            val fitted = CompositionMath.fitAspect(
                (availW - paddingLeft - paddingRight).toFloat(),
                (availH - paddingTop - paddingBottom).toFloat(),
                aspect
            )
            stageW = fitted.width.coerceAtLeast(16f)
            stageH = fitted.height.coerceAtLeast(16f)
            setMeasuredDimension(availW, availH)
        }
        val frameWSpec = MeasureSpec.makeMeasureSpec(stageW.roundToInt().coerceAtLeast(16), MeasureSpec.EXACTLY)
        val frameHSpec = MeasureSpec.makeMeasureSpec(stageH.roundToInt().coerceAtLeast(16), MeasureSpec.EXACTLY)
        stageFrameBox.measure(frameWSpec, frameHSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val boxW = stageFrameBox.measuredWidth.coerceAtLeast(16)
        val boxH = stageFrameBox.measuredHeight.coerceAtLeast(16)
        val boxLeft = paddingLeft + ((width - paddingLeft - paddingRight - boxW) / 2)
        val boxTop = paddingTop + ((height - paddingTop - paddingBottom - boxH) / 2)
        stageFrameBox.layout(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
        stageW = boxW.toFloat()
        stageH = boxH.toFloat()
        layoutCompositionChildren()
    }

    private fun layoutCompositionChildren() {
        val inputs = lastInputs ?: return
        if (stageW <= 0f || stageH <= 0f) return

        // Place overlay bubble scaled against virtual screen
        placeOverlayBubble(inputs, readScreenMetrics())
        layoutPipCardOnly()
    }

    private fun layoutPipCardOnly() {
        val inputs = lastInputs ?: return
        if (stageW <= 0f || stageH <= 0f) return

        // Place Camera PiP card directly without mutating LayoutParams mid-layout
        val pipVisible = shouldShowPipCard(lastCameraState)
        if (!pipVisible) {
            pipCardBox.visibility = View.GONE
            return
        }
        pipCardBox.visibility = View.VISIBLE
        pipRect = CompositionMath.cameraPipRectPx(
            stageW = stageW,
            stageH = stageH,
            size = inputs.cameraSize,
            posX = inputs.cameraPosX,
            posY = inputs.cameraPosY
        )
        val pw = pipRect.width.roundToInt().coerceAtLeast(16)
        val ph = pipRect.height.roundToInt().coerceAtLeast(16)
        if (pipCardBox.measuredWidth != pw || pipCardBox.measuredHeight != ph ||
            pipCardBox.width != pw || pipCardBox.height != ph
        ) {
            pipCardBox.measure(
                MeasureSpec.makeMeasureSpec(pw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ph, MeasureSpec.EXACTLY)
            )
            pipCardBox.layout(0, 0, pw, ph)
        }
        pipCardBox.translationX = pipRect.left
        pipCardBox.translationY = pipRect.top

        val cfg = CaptureConfig.videoConfigForOrientation(inputs.orientation, inputs.quality)
        val scaleToStage = stageW / cfg.width.toFloat()
        val rawRadius = CaptureConfig.cameraPipCornerRadiusPx(cfg.width, cfg.height, pw / scaleToStage, ph / scaleToStage)
        pipCornerRadiusPx = (rawRadius * scaleToStage).coerceAtLeast(4f * density)
        val rawBorder = CaptureConfig.cameraPipBorderPx(cfg.width, cfg.height)
        val borderPx = (rawBorder * scaleToStage).coerceAtLeast(1.5f * density)
        pipCardBox.cornerRadiusPx = pipCornerRadiusPx
        pipCardBox.borderWidthPx = borderPx
        pipCardBox.invalidateOutline()
        pipCardBox.invalidate()
    }

    private fun updateOverlayBubble(inputs: PreviewInputs, metrics: ScreenMetrics) {
        if (!inputs.overlayVisibleInPreview) {
            overlayClipHost.visibility = View.GONE
            cachedBubbleVisibleFraction = 1f
            return
        }
        overlayClipHost.visibility = View.VISIBLE
        if (glassDrawable == null) attachGlassDrawable()

        val themes = DualKawaseGlassDrawable.CHAT_THEMES
        val theme = themes[((inputs.bubbleThemeIndex % themes.size) + themes.size) % themes.size]
        OverlayTextStyle.applyTo(
            context = context,
            size = inputs.bubbleFontSize,
            style = inputs.bubbleFontStyle,
            authorView = bubbleAuthor,
            subtitleView = bubbleSubtitles
        )

        val safeRect = metrics.safeRectFor(screenDisplayW, screenDisplayH)
        val safeWidth = safeRect.width().coerceAtLeast((120f * density).roundToInt())
        val subtitleMax = (safeWidth - (48f * density).roundToInt())
            .coerceAtLeast((120f * density).roundToInt())
            .coerceAtMost((440f * density).roundToInt())
        bubbleSubtitles.maxWidth = subtitleMax
        bubbleAuthor.maxWidth = subtitleMax
        overlayClipHost.virtualWidthPx = screenDisplayW
        overlayClipHost.virtualHeightPx = screenDisplayH

        if (inputs.bubbleShowMessage) {
            glassDrawable?.setTheme(theme)
            glassDrawable?.alpha = 255
            bubblePill.gravity = Gravity.START
            bubbleWaveContainer.visibility = View.GONE
            bubbleAuthor.visibility = View.VISIBLE
            bubbleSubtitles.visibility = View.VISIBLE
            bubbleAuthor.text = context.getString(R.string.preview_author)
            val sample = context.getString(R.string.preview_message)
            bubbleSubtitles.text = sample
            val word = "Watch"
            val start = sample.indexOf(word)
            if (start >= 0) {
                bubbleSubtitles.setHighlightRange(start, start + word.length, theme.activeWordBg)
            } else {
                bubbleSubtitles.clearHighlight()
            }
        } else {
            glassDrawable?.setTheme(DualKawaseGlassDrawable.DEFAULT_THEME)
            glassDrawable?.alpha = 184
            bubblePill.gravity = Gravity.CENTER
            bubbleWaveContainer.visibility = View.VISIBLE
            bubbleAuthor.visibility = View.GONE
            bubbleSubtitles.visibility = View.GONE
            bubbleSubtitles.clearHighlight()
            val pivotPx = 16f * density
            bubbleWave1.apply { pivotY = pivotPx; scaleY = 0.38f }
            bubbleWave2.apply { pivotY = pivotPx; scaleY = 0.75f }
            bubbleWave3.apply { pivotY = pivotPx; scaleY = 0.50f }
        }
        placeOverlayBubble(inputs, metrics)
    }

    private fun placeOverlayBubble(inputs: PreviewInputs, metrics: ScreenMetrics) {
        if (!inputs.overlayVisibleInPreview || stageW <= 0f || stageH <= 0f) return
        val maxMeasureW = screenDisplayW.coerceAtLeast(120)
        val maxMeasureH = screenDisplayH.coerceAtLeast(120)
        bubbleRootView.measure(
            MeasureSpec.makeMeasureSpec(maxMeasureW, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(maxMeasureH, MeasureSpec.AT_MOST)
        )
        val bw = bubbleRootView.measuredWidth.coerceAtLeast(1)
        val bh = bubbleRootView.measuredHeight.coerceAtLeast(1)
        if (bubbleRootView.width != bw || bubbleRootView.height != bh) {
            bubbleRootView.layout(0, 0, bw, bh)
        }
        val safeRect = metrics.safeRectFor(screenDisplayW, screenDisplayH)
        val placement = CompositionMath.computeOverlayPlacement(
            anchorX = inputs.bubbleAnchorX,
            anchorY = inputs.bubbleAnchorY,
            bubbleW = bw,
            bubbleH = bh,
            safeLeft = safeRect.left,
            safeTop = safeRect.top,
            safeRight = safeRect.right,
            safeBottom = safeRect.bottom,
            screenW = screenDisplayW,
            screenH = screenDisplayH,
            screenContent = screenContentNorm,
            stageWidthPx = stageW,
            stageHeightPx = stageH
        )
        val prevFrac = cachedBubbleVisibleFraction
        cachedBubbleVisibleFraction = placement.visibleFraction
        if (kotlin.math.abs(prevFrac - placement.visibleFraction) > 0.01f) {
            post { onOverlayVisibilityChanged?.invoke(cachedBubbleVisibleFraction) }
        }
        bubbleRootView.pivotX = 0f
        bubbleRootView.pivotY = 0f
        bubbleRootView.scaleX = placement.scale
        bubbleRootView.scaleY = placement.scale
        bubbleRootView.translationX = placement.translationX
        bubbleRootView.translationY = placement.translationY
    }

    private fun updatePipCardVisibilityAndPlaceholder(
        inputs: PreviewInputs,
        cameraState: PreviewCameraState,
        feedState: PreviewCameraController.LiveFeedState
    ) {
        val showCard = shouldShowPipCard(cameraState)
        pipCardBox.visibility = if (showCard) View.VISIBLE else View.GONE
        if (!showCard) return

        val showLiveTexture = feedState == PreviewCameraController.LiveFeedState.STREAMING
        cameraTextureView.visibility = if (cameraState is PreviewCameraState.Run) View.VISIBLE else View.INVISIBLE
        pipPlaceholder.visibility = if (showLiveTexture) View.GONE else View.VISIBLE

        val msgRes = when (cameraState) {
            is PreviewCameraState.Run -> when (feedState) {
                PreviewCameraController.LiveFeedState.PREEMPTED -> R.string.stream_preview_cam_busy
                PreviewCameraController.LiveFeedState.CONNECTING -> R.string.stream_preview_cam_connecting
                PreviewCameraController.LiveFeedState.STREAMING -> R.string.stream_preview_cam_connecting
                PreviewCameraController.LiveFeedState.HIDDEN -> R.string.stream_preview_cam_connecting
            }
            PreviewCameraState.InStream -> if (inputs.status.cameraActive) {
                R.string.stream_preview_cam_live
            } else {
                R.string.stream_preview_cam_off
            }
            PreviewCameraState.CaptureLaunching -> R.string.stream_preview_cam_starting_stream
            PreviewCameraState.NeedsPermission -> R.string.stream_preview_cam_permission
            PreviewCameraState.Paused -> R.string.stream_preview_cam_connecting
            PreviewCameraState.CameraOff,
            PreviewCameraState.NoHardware,
            PreviewCameraState.Unsupported -> R.string.stream_preview_cam_off
        }
        pipPlaceholderLabel.setText(msgRes)
    }

    private fun shouldShowPipCard(cameraState: PreviewCameraState): Boolean {
        return when (cameraState) {
            PreviewCameraState.CameraOff,
            PreviewCameraState.NoHardware,
            PreviewCameraState.Unsupported -> false
            PreviewCameraState.InStream -> lastInputs?.status?.cameraActive == true || lastInputs?.cameraSwitchOn == true
            else -> true
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val inputs = lastInputs ?: return false
        if (stageW <= 0f || stageH <= 0f) return false

        val localX = event.x - stageFrameBox.left
        val localY = event.y - stageFrameBox.top
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (localX < 0f || localY < 0f || localX > stageW || localY > stageH) return false
            touchDownX = localX
            touchDownY = localY

            val pipVisible = pipCardBox.isVisible
            val slopPx = 12f * density
            val inPipGrab = pipVisible &&
                localX >= pipRect.left - slopPx && localX <= pipRect.right + slopPx &&
                localY >= pipRect.top - slopPx && localY <= pipRect.bottom + slopPx
            if (inPipGrab) {
                if (lastCameraState is PreviewCameraState.NeedsPermission ||
                    lastFeedState == PreviewCameraController.LiveFeedState.PREEMPTED
                ) {
                    dragMode = DragMode.PIP_TAP
                    return true
                }
                if (inputs.cameraUiEnabled && pipVisible) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragMode = DragMode.PIP_DRAG
                    dragGrabOffsetX = (localX - pipRect.left).coerceIn(0f, pipRect.width)
                    dragGrabOffsetY = (localY - pipRect.top).coerceIn(0f, pipRect.height)
                    return true
                }
            }

            if (overlayClipHost.isVisible && isPointInsideBubble(localX, localY)) {
                dragMode = DragMode.BUBBLE_TAP
                return true
            }

            if (pipVisible && inputs.cameraUiEnabled) {
                dragMode = DragMode.EMPTY_TAP
                return true
            }
            return false
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.PIP_DRAG) {
                    emitPipDrag(localX - dragGrabOffsetX, localY - dragGrabOffsetY, isFinal = false)
                    return true
                }
                if (dragMode != DragMode.NONE &&
                    hypot(localX - touchDownX, localY - touchDownY) > touchSlop
                ) {
                    dragMode = DragMode.NONE
                    return false
                }
                return dragMode != DragMode.NONE
            }
            MotionEvent.ACTION_UP -> {
                when (dragMode) {
                    DragMode.PIP_DRAG -> {
                        dragMode = DragMode.NONE
                        parent?.requestDisallowInterceptTouchEvent(false)
                        emitPipDrag(localX - dragGrabOffsetX, localY - dragGrabOffsetY, isFinal = true)
                        performClick()
                        return true
                    }
                    DragMode.PIP_TAP -> {
                        dragMode = DragMode.NONE
                        if (lastFeedState == PreviewCameraController.LiveFeedState.PREEMPTED) {
                            onPipRetryTapped?.invoke()
                        } else {
                            onPipPlaceholderTapped?.invoke(lastCameraState)
                        }
                        performClick()
                        return true
                    }
                    DragMode.BUBBLE_TAP -> {
                        dragMode = DragMode.NONE
                        onBubbleTapped?.invoke()
                        performClick()
                        return true
                    }
                    DragMode.EMPTY_TAP -> {
                        dragMode = DragMode.NONE
                        emitPipDrag(
                            localX - pipRect.width * 0.5f,
                            localY - pipRect.height * 0.5f,
                            isFinal = true
                        )
                        performClick()
                        return true
                    }
                    DragMode.NONE -> return false
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragMode == DragMode.PIP_DRAG
                dragMode = DragMode.NONE
                if (wasDragging) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onPipMoved?.invoke(inputs.cameraPosX, inputs.cameraPosY, true)
                }
                return wasDragging
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun emitPipDrag(targetLeftPx: Float, targetTopPx: Float, isFinal: Boolean) {
        val inputs = lastInputs ?: return
        val (nextX, nextY) = CompositionMath.pipPositionForDrag(
            targetLeftPx = targetLeftPx,
            targetTopPx = targetTopPx,
            stageW = stageW,
            stageH = stageH,
            pipW = pipRect.width.coerceAtLeast(1f),
            pipH = pipRect.height.coerceAtLeast(1f)
        )
        lastInputs = inputs.copy(cameraPosX = nextX, cameraPosY = nextY)
        layoutCompositionChildren()
        onPipMoved?.invoke(nextX, nextY, isFinal)
    }

    private fun isPointInsideBubble(x: Float, y: Float): Boolean {
        val scaledW = bubbleRootView.measuredWidth * bubbleRootView.scaleX
        val scaledH = bubbleRootView.measuredHeight * bubbleRootView.scaleY
        val left = bubbleRootView.translationX
        val top = bubbleRootView.translationY
        return x >= left && x <= left + scaledW && y >= top && y <= top + scaledH
    }

    private fun attachGlassDrawable() {
        val radius = 12f * density
        val glass = DualKawaseGlassDrawable(radius)
        glassDrawable = glass
        bubblePill.background = glass
        bubblePill.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(target: View, outline: Outline) {
                outline.setRoundRect(0, 0, target.width, target.height, radius)
            }
        }
        bubblePill.clipToOutline = true
    }

    private fun setupAccessibilityActions() {
        val actions = listOf(
            R.string.cd_camera_corner_tl to CameraPipCorner.TOP_LEFT,
            R.string.cd_camera_corner_tr to CameraPipCorner.TOP_RIGHT,
            R.string.cd_camera_corner_bl to CameraPipCorner.BOTTOM_LEFT,
            R.string.cd_camera_corner_br to CameraPipCorner.BOTTOM_RIGHT
        )
        for ((labelRes, corner) in actions) {
            ViewCompat.addAccessibilityAction(this, context.getString(labelRes)) { _, _ ->
                if (lastInputs?.cameraUiEnabled == true && pipCardBox.isVisible) {
                    onPipMoved?.invoke(corner.posX, corner.posY, true)
                    true
                } else {
                    false
                }
            }
        }
        ViewCompat.addAccessibilityAction(
            this,
            context.getString(R.string.cd_stream_preview_activate_camera)
        ) { _, _ ->
            when {
                lastFeedState == PreviewCameraController.LiveFeedState.PREEMPTED -> {
                    onPipRetryTapped?.invoke()
                    true
                }
                lastCameraState is PreviewCameraState.NeedsPermission -> {
                    onPipPlaceholderTapped?.invoke(lastCameraState)
                    true
                }
                else -> false
            }
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private data class ScreenMetrics(
        val widthPx: Int,
        val heightPx: Int,
        val safeLeft: Int,
        val safeTop: Int,
        val safeRight: Int,
        val safeBottom: Int
    ) {
        fun safeRectFor(targetW: Int, targetH: Int): Rect {
            val insetL = safeLeft.coerceAtMost(targetW / 4)
            val insetT = safeTop.coerceAtMost(targetH / 4)
            val insetR = (widthPx - safeRight).coerceAtLeast(0).coerceAtMost(targetW / 4)
            val insetB = (heightPx - safeBottom).coerceAtLeast(0).coerceAtMost(targetH / 4)
            return Rect(insetL, insetT, (targetW - insetR).coerceAtLeast(insetL + 120), (targetH - insetB).coerceAtLeast(insetT + 120))
        }
    }

    private fun readScreenMetrics(): ScreenMetrics {
        val wm = context.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val metrics = wm.currentWindowMetrics
            val b = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val minSize = (120f * density).roundToInt()
            ScreenMetrics(
                widthPx = b.width().coerceAtLeast(minSize),
                heightPx = b.height().coerceAtLeast(minSize),
                safeLeft = insets.left,
                safeTop = insets.top,
                safeRight = (b.width() - insets.right).coerceAtLeast(insets.left + minSize),
                safeBottom = (b.height() - insets.bottom).coerceAtLeast(insets.top + minSize)
            )
        } else {
            val point = Point()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealSize(point)
            val w = point.x.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val h = point.y.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val topInset = (24f * density).roundToInt()
            ScreenMetrics(
                widthPx = w.coerceAtLeast(120),
                heightPx = h.coerceAtLeast(120),
                safeLeft = 0,
                safeTop = topInset,
                safeRight = w.coerceAtLeast(120),
                safeBottom = h.coerceAtLeast(topInset + 120)
            )
        }
    }
}
