package com.babatts.overlay

import com.babatts.overlay.ui.preview.OverlayTextStyle
import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayTextStyleTest {

    @Test
    fun metricsMatchOverlaySizesAndFontStyles() {
        val small = OverlayTextStyle.metricsFor(OverlayTextStyle.SIZE_SMALL, OverlayTextStyle.STYLE_PLUS_JAKARTA)
        assertEquals(12f, small.authorSp, 0.01f)
        assertEquals(12f, small.subtitleSp, 0.01f)
        assertEquals(9f, small.buttonSp, 0.01f)
        assertEquals(0.01f, small.letterSpacing, 0.001f)

        val medium = OverlayTextStyle.metricsFor(OverlayTextStyle.SIZE_MEDIUM, OverlayTextStyle.STYLE_INTER)
        assertEquals(13f, medium.authorSp, 0.01f)
        assertEquals(15f, medium.subtitleSp, 0.01f)
        assertEquals(10f, medium.buttonSp, 0.01f)
        assertEquals(0.01f, medium.letterSpacing, 0.001f)

        val largeMono = OverlayTextStyle.metricsFor(OverlayTextStyle.SIZE_LARGE, OverlayTextStyle.STYLE_MONO)
        assertEquals(16f, largeMono.authorSp, 0.01f)
        assertEquals(19f, largeMono.subtitleSp, 0.01f)
        assertEquals(11f, largeMono.buttonSp, 0.01f)
        assertEquals(0f, largeMono.letterSpacing, 0.001f)
    }
}
