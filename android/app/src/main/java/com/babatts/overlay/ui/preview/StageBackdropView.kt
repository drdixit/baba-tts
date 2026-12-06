package com.babatts.overlay.ui.preview

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.withSave
import com.babatts.overlay.R

/**
 * Draws the black stream letterbox frame, the simulated phone/game screen placed accurately via
 * [CompositionMath.screenContentRect], edge landmarks (so Fit vs Fill cropping is unmistakable),
 * and subtle rule-of-thirds composition guides. Zero allocations happen in [onDraw].
 */
class StageBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var screenContentNorm = CompositionMath.FRect(0f, 0f, 1f, 1f)
    private val screenLabel = context.getString(R.string.stream_preview_screen_label)

    private val density = resources.displayMetrics.density
    private val stageRect = RectF()
    private val screenRect = RectF()
    private val barRect = RectF()
    private val tileRect = RectF()
    private val pillRect = RectF()

    private val blackFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }

    private val screenBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val screenBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x338DD6FA
    }

    private val hudTilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x3800A2E8
    }

    private val hudSubtlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x26E2E8F0
    }

    private val statusStripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x44020617
    }

    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = ContextCompat.getColor(context, R.color.baba_stage_line)
        alpha = 32
    }

    private val stageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        color = ContextCompat.getColor(context, R.color.baba_stage_line)
        alpha = 90
    }

    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x77CBD5E1
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, resources.displayMetrics)
        typeface = try {
            ResourcesCompat.getFont(context, R.font.font_baba_ui)
        } catch (_: Exception) {
            null
        }
    }

    private val captionBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x55020617
    }

    fun setScreenContent(contentNorm: CompositionMath.FRect) {
        if (screenContentNorm == contentNorm) return
        screenContentNorm = contentNorm
        updateGeometry()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry()
    }

    private fun updateGeometry() {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        stageRect.set(0f, 0f, w, h)
        screenRect.set(
            screenContentNorm.left * w,
            screenContentNorm.top * h,
            screenContentNorm.right * w,
            screenContentNorm.bottom * h
        )
        screenBgPaint.shader = LinearGradient(
            screenRect.left,
            screenRect.top,
            screenRect.right,
            screenRect.bottom,
            intArrayOf(0xFF0E1F3D.toInt(), 0xFF142B52.toInt(), 0xFF0B1528.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Outgoing stream letterbox canvas (#000000)
        canvas.drawRect(stageRect, blackFramePaint)

        // 2. Simulated phone/game screen positioned by Fit/Fill math
        val cornerR = minOf(8f * density, screenRect.width().coerceAtLeast(1f) * 0.06f)
        canvas.withSave {
            drawRoundRect(screenRect, cornerR, cornerR, screenBgPaint)

            // Top mock status strip + edge blocks so Fill cropping edges is immediately obvious
            val sw = screenRect.width().coerceAtLeast(1f)
            val sh = screenRect.height().coerceAtLeast(1f)
            val statusH = (sh * 0.045f).coerceAtLeast(3f * density)
            barRect.set(screenRect.left, screenRect.top, screenRect.right, screenRect.top + statusH)
            drawRect(barRect, statusStripPaint)

            val margin = sw * 0.06f
            val blockH = (sh * 0.065f).coerceAtLeast(4f * density)
            tileRect.set(
                screenRect.left + margin,
                screenRect.top + statusH + margin * 0.8f,
                screenRect.left + margin + sw * 0.28f,
                screenRect.top + statusH + margin * 0.8f + blockH
            )
            val smallR = 4f * density
            drawRoundRect(tileRect, smallR, smallR, hudTilePaint)

            // Simulated gameplay action tiles near bottom-left & bottom gesture handle
            val gestureW = sw * 0.26f
            val gestureH = (2.5f * density).coerceAtLeast(2f)
            pillRect.set(
                screenRect.centerX() - gestureW * 0.5f,
                screenRect.bottom - margin * 0.5f - gestureH,
                screenRect.centerX() + gestureW * 0.5f,
                screenRect.bottom - margin * 0.5f
            )
            drawRoundRect(pillRect, gestureH, gestureH, hudSubtlePaint)

            tileRect.set(
                screenRect.left + margin,
                screenRect.bottom - margin - blockH * 1.1f,
                screenRect.left + margin + sw * 0.22f,
                screenRect.bottom - margin * 0.7f
            )
            drawRoundRect(tileRect, smallR, smallR, hudSubtlePaint)

            drawRoundRect(screenRect, cornerR, cornerR, screenBorderPaint)
        }

        // 3. Rule-of-thirds composition guides over the full frame
        val thirdW = w / 3f
        val thirdH = h / 3f
        canvas.drawLine(thirdW, 0f, thirdW, h, guidePaint)
        canvas.drawLine(thirdW * 2f, 0f, thirdW * 2f, h, guidePaint)
        canvas.drawLine(0f, thirdH, w, thirdH, guidePaint)
        canvas.drawLine(0f, thirdH * 2f, w, thirdH * 2f, guidePaint)

        // 4. Subtle "Your screen" pill centered inside the visible screen
        val textW = captionPaint.measureText(screenLabel)
        val padH = 8f * density
        val padV = 4f * density
        val cx = screenRect.centerX().coerceIn(textW * 0.5f + padH, (w - textW * 0.5f - padH).coerceAtLeast(textW * 0.5f + padH))
        val cy = screenRect.centerY().coerceIn(padV * 3f, (h - padV * 3f).coerceAtLeast(padV * 3f))
        val baseline = cy - (captionPaint.descent() + captionPaint.ascent()) * 0.5f
        pillRect.set(
            cx - textW * 0.5f - padH,
            cy - captionPaint.textSize * 0.65f - padV,
            cx + textW * 0.5f + padH,
            cy + captionPaint.textSize * 0.65f + padV
        )
        canvas.drawRoundRect(pillRect, 99f, 99f, captionBgPaint)
        canvas.drawText(screenLabel, cx, baseline, captionPaint)

        canvas.drawRect(stageRect, stageBorderPaint)
    }
}
