package com.babatts.overlay.ui.preview

import android.content.Context
import android.graphics.Typeface
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.babatts.overlay.R

/**
 * Single source of truth for TTS overlay typography metrics across FloatingOverlayService,
 * the Overlay tab preview card, and the Live Stream Composition Preview.
 */
object OverlayTextStyle {

    const val SIZE_SMALL = "small"
    const val SIZE_MEDIUM = "medium"
    const val SIZE_LARGE = "large"

    const val STYLE_PLUS_JAKARTA = "plus_jakarta"
    const val STYLE_INTER = "inter"
    const val STYLE_NUNITO = "nunito"
    const val STYLE_MONO = "jetbrains_mono"

    data class Metrics(
        val authorSp: Float,
        val subtitleSp: Float,
        val buttonSp: Float,
        val letterSpacing: Float,
        val fontResId: Int
    )

    fun metricsFor(size: String, style: String): Metrics {
        val (authorSp, subtitleSp, buttonSp) = when (size) {
            SIZE_SMALL -> Triple(12f, 12f, 9f)
            SIZE_LARGE -> Triple(16f, 19f, 11f)
            else -> Triple(13f, 15f, 10f)
        }
        val fontResId = when (style) {
            STYLE_INTER -> R.font.font_inter
            STYLE_NUNITO -> R.font.font_nunito
            STYLE_MONO -> R.font.font_jetbrains_mono
            else -> R.font.font_plus_jakarta
        }
        val letterSpacing = if (style == STYLE_MONO) 0f else 0.01f
        return Metrics(
            authorSp = authorSp,
            subtitleSp = subtitleSp,
            buttonSp = buttonSp,
            letterSpacing = letterSpacing,
            fontResId = fontResId
        )
    }

    fun applyTo(
        context: Context,
        size: String,
        style: String,
        authorView: TextView?,
        subtitleView: TextView?,
        vararg actionButtons: TextView?
    ) {
        val metrics = metricsFor(size, style)
        val typeface = ResourcesCompat.getFont(context, metrics.fontResId)
        authorView?.apply {
            textSize = metrics.authorSp
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = metrics.letterSpacing
        }
        subtitleView?.apply {
            textSize = metrics.subtitleSp
            setTypeface(typeface, Typeface.NORMAL)
            letterSpacing = metrics.letterSpacing
        }
        for (btn in actionButtons) {
            btn?.apply {
                textSize = metrics.buttonSp
                setTypeface(typeface, Typeface.NORMAL)
            }
        }
    }
}
