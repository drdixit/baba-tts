package com.babatts.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.babatts.overlay.R
import com.babatts.overlay.capture.CameraPipSize
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.CaptureOrientation
import kotlin.math.roundToInt

/**
 * Interactive 9:16 / 16:9 stage preview allowing the streamer to drag the front-camera PiP card
 * anywhere within safe frame margins before or during a live stream.
 */
class CameraPositionStageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var orientation: CaptureOrientation = CaptureConfig.DEFAULT_ORIENTATION
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                updateRects()
                invalidate()
            }
        }

    var pipSize: CameraPipSize = CaptureConfig.DEFAULT_CAMERA_SIZE
        set(value) {
            if (field != value) {
                field = value
                updateRects()
                invalidate()
            }
        }

    var posX: Float = CaptureConfig.DEFAULT_CAMERA_POS_X
        private set

    var posY: Float = CaptureConfig.DEFAULT_CAMERA_POS_Y
        private set

    var onPositionChanged: ((posX: Float, posY: Float, isFinal: Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val stageRect = RectF()
    private val pipRect = RectF()

    /** The app's UI font, so text drawn here matches the rest of the screen. */
    private fun uiTypeface(bold: Boolean): android.graphics.Typeface {
        val base = try {
            androidx.core.content.res.ResourcesCompat.getFont(context, R.font.font_baba_ui)
        } catch (_: Exception) {
            null
        } ?: android.graphics.Typeface.DEFAULT
        return android.graphics.Typeface.create(base, if (bold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private val stageBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.baba_overlay_bg)
    }

    private val stageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = ContextCompat.getColor(context, R.color.baba_stage_line)
        alpha = 150
    }

    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = ContextCompat.getColor(context, R.color.baba_stage_line)
        alpha = 40
    }

    private val hudHintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.baba_stage_muted)
        alpha = 70
    }

    private val pipFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.baba_brand_cyan)
        alpha = 72
    }

    private val pipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = ContextCompat.getColor(context, R.color.baba_brand_cyan)
    }

    private val pipLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, android.R.color.white)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
        typeface = uiTypeface(bold = true)
    }

    private val stageLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.baba_stage_line)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
        typeface = uiTypeface(bold = false)
    }

    private var dragGrabOffsetX = 0f
    private var dragGrabOffsetY = 0f
    private var isDragging = false
    private var isTapCandidate = false
    private var tapDownX = 0f
    private var tapDownY = 0f
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private companion object {
        /** Extra room around the camera box that still grabs it. */
        const val PIP_TOUCH_SLOP_DP = 12f
    }

    fun setNormalizedPosition(x: Float, y: Float) {
        val clampedX = x.coerceIn(0f, 1f)
        val clampedY = y.coerceIn(0f, 1f)
        if (clampedX != posX || clampedY != posY) {
            posX = clampedX
            posY = clampedY
            updateRects()
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateRects()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast((160f * density).roundToInt())
        val targetH: Int = if (orientation.isVertical) {
            (210f * density).roundToInt()
        } else {
            val previewW = minOf(maxW, (300f * density).roundToInt())
            (previewW * 9f / 16f).roundToInt()
        }
        setMeasuredDimension(
            resolveSize(maxW, widthMeasureSpec),
            resolveSize(targetH + paddingTop + paddingBottom, heightMeasureSpec)
        )
    }

    private fun updateRects() {
        val availW = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        val aspect = if (orientation.isVertical) 9f / 16f else 16f / 9f
        val stageW: Float
        val stageH: Float
        if (availW / availH > aspect) {
            stageH = availH
            stageW = stageH * aspect
        } else {
            stageW = availW
            stageH = stageW / aspect
        }
        val left = paddingLeft + (availW - stageW) / 2f
        val top = paddingTop + (availH - stageH) / 2f
        stageRect.set(left, top, left + stageW, top + stageH)

        val safeW = stageW.coerceAtLeast(16f)
        val safeH = stageH.coerceAtLeast(16f)
        val shortEdge = minOf(safeW, safeH)
        var pipW = (shortEdge * pipSize.shortEdgeFraction).coerceAtLeast(16f)
        var pipH = pipW / CaptureConfig.CAMERA_PIP_ASPECT_W_OVER_H
        val maxPipH = safeH * 0.8f
        if (pipH > maxPipH) {
            pipH = maxPipH
            pipW = pipH * CaptureConfig.CAMERA_PIP_ASPECT_W_OVER_H
        }
        val widthNorm = (pipW / safeW).coerceIn(0.05f, 0.9f)
        val heightNorm = (pipH / safeH).coerceIn(0.05f, 0.9f)
        val marginX = (shortEdge * CaptureConfig.CAMERA_PIP_MARGIN_FRACTION / safeW).coerceIn(0f, (1f - widthNorm) / 2f)
        val marginY = (shortEdge * CaptureConfig.CAMERA_PIP_MARGIN_FRACTION / safeH).coerceIn(0f, (1f - heightNorm) / 2f)
        val spanX = (1f - widthNorm - 2f * marginX).coerceAtLeast(0f)
        val spanY = (1f - heightNorm - 2f * marginY).coerceAtLeast(0f)
        val leftNorm = marginX + posX.coerceIn(0f, 1f) * spanX
        val topNorm = marginY + posY.coerceIn(0f, 1f) * spanY
        pipRect.set(
            stageRect.left + leftNorm * stageW,
            stageRect.top + topNorm * stageH,
            stageRect.left + (leftNorm + widthNorm) * stageW,
            stageRect.top + (topNorm + heightNorm) * stageH
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val stageRadius = 12f * density
        canvas.drawRoundRect(stageRect, stageRadius, stageRadius, stageBgPaint)

        // Rule-of-thirds guides
        val thirdW = stageRect.width() / 3f
        val thirdH = stageRect.height() / 3f
        canvas.drawLine(stageRect.left + thirdW, stageRect.top, stageRect.left + thirdW, stageRect.bottom, guidePaint)
        canvas.drawLine(stageRect.left + thirdW * 2f, stageRect.top, stageRect.left + thirdW * 2f, stageRect.bottom, guidePaint)
        canvas.drawLine(stageRect.left, stageRect.top + thirdH, stageRect.right, stageRect.top + thirdH, guidePaint)
        canvas.drawLine(stageRect.left, stageRect.top + thirdH * 2f, stageRect.right, stageRect.top + thirdH * 2f, guidePaint)

        // Subtle mock chat HUD pill at bottom center for spatial reference
        val hudW = stageRect.width() * 0.44f
        val hudH = 12f * density
        val hudLeft = stageRect.centerX() - hudW / 2f
        val hudBottom = stageRect.bottom - 10f * density
        canvas.drawRoundRect(
            hudLeft,
            hudBottom - hudH,
            hudLeft + hudW,
            hudBottom,
            6f * density,
            6f * density,
            hudHintPaint
        )

        val stageCaption = context.getString(
            if (orientation.isVertical) R.string.camera_stage_caption_vertical else R.string.camera_stage_caption_horizontal
        )
        canvas.drawText(
            stageCaption,
            stageRect.centerX(),
            stageRect.centerY() + stageLabelPaint.textSize * 0.35f,
            stageLabelPaint
        )

        canvas.drawRoundRect(stageRect, stageRadius, stageRadius, stageBorderPaint)

        val pipRadius = 7f * density
        canvas.drawRoundRect(pipRect, pipRadius, pipRadius, pipFillPaint)
        canvas.drawRoundRect(pipRect, pipRadius, pipRadius, pipStrokePaint)
        val textBaseline = pipRect.centerY() - (pipLabelPaint.descent() + pipLabelPaint.ascent()) / 2f
        canvas.drawText("CAM", pipRect.centerX(), textBaseline, pipLabelPaint)
    }

    /**
     * Dragging starts only on the camera box (with some slop), so a swipe that starts on the
     * empty preview scrolls the page. A tap elsewhere on the preview moves the box there.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        updateRects()
        if (stageRect.width() <= 0f || stageRect.height() <= 0f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!stageRect.contains(event.x, event.y)) return false
                val slop = PIP_TOUCH_SLOP_DP * density
                val grab = RectF(pipRect).apply { inset(-slop, -slop) }
                if (grab.contains(event.x, event.y)) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    isDragging = true
                    dragGrabOffsetX = (event.x - pipRect.left).coerceIn(0f, pipRect.width())
                    dragGrabOffsetY = (event.y - pipRect.top).coerceIn(0f, pipRect.height())
                } else {
                    // Maybe a tap; the scroll view takes over if the finger starts to scroll.
                    isTapCandidate = true
                    tapDownX = event.x
                    tapDownY = event.y
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    updatePositionFromDrag(event.x - dragGrabOffsetX, event.y - dragGrabOffsetY, isFinal = false)
                    return true
                }
                if (isTapCandidate && kotlin.math.hypot(event.x - tapDownX, event.y - tapDownY) > touchSlop) {
                    isTapCandidate = false
                }
                return isTapCandidate
            }
            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    isDragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    updatePositionFromDrag(event.x - dragGrabOffsetX, event.y - dragGrabOffsetY, isFinal = true)
                    performClick()
                    return true
                }
                if (isTapCandidate) {
                    isTapCandidate = false
                    updatePositionFromDrag(event.x - pipRect.width() / 2f, event.y - pipRect.height() / 2f, isFinal = true)
                    performClick()
                    return true
                }
                return false
            }
            MotionEvent.ACTION_CANCEL -> {
                isTapCandidate = false
                if (!isDragging) return false
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onPositionChanged?.invoke(posX, posY, true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private fun updatePositionFromDrag(targetLeftPx: Float, targetTopPx: Float, isFinal: Boolean) {
        val stageW = stageRect.width()
        val stageH = stageRect.height()
        val shortEdge = minOf(stageW, stageH)
        val marginPx = shortEdge * CaptureConfig.CAMERA_PIP_MARGIN_FRACTION
        val minLeft = stageRect.left + marginPx
        val minTop = stageRect.top + marginPx
        val spanX = (stageW - pipRect.width() - 2f * marginPx).coerceAtLeast(1f)
        val spanY = (stageH - pipRect.height() - 2f * marginPx).coerceAtLeast(1f)
        val nextX = ((targetLeftPx - minLeft) / spanX).coerceIn(0f, 1f)
        val nextY = ((targetTopPx - minTop) / spanY).coerceIn(0f, 1f)
        posX = nextX
        posY = nextY
        updateRects()
        invalidate()
        onPositionChanged?.invoke(posX, posY, isFinal)
    }
}
