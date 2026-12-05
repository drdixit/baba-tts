package com.babatts.overlay

import com.babatts.overlay.ui.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Test

class AppThemeTest {

    @Test
    fun savedThemeRoundTripsAndUnknownFollowsSystem() {
        AppTheme.entries.forEach { assertEquals(it, AppTheme.fromPref(it.prefValue)) }
        assertEquals(AppTheme.SYSTEM, AppTheme.fromPref(null))
        assertEquals(AppTheme.SYSTEM, AppTheme.fromPref("sepia"))
    }
}
