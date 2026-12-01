package com.babatts.overlay

import com.babatts.overlay.capture.BroadcastPrivacy
import com.babatts.overlay.capture.CaptureBitrate
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.CaptureMode
import com.babatts.overlay.capture.CaptureOrientation
import com.babatts.overlay.capture.CaptureQuality
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.capture.StreamTargetResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class CaptureConfigTest {

    @Test
    fun fillCropRemovesBarsForTallPhoneWithoutDistortion() {
        // 1080x2424 phone letterboxed into 720x1280: content is ~570x1280 with side bars.
        val area = com.babatts.overlay.capture.CaptureConfig.fillCropArea(1080, 2424, 720, 1280)!!
        org.junit.Assert.assertEquals(79.2f, area.widthPercent, 0.2f)
        org.junit.Assert.assertEquals(79.2f, area.heightPercent, 0.2f)
        org.junit.Assert.assertEquals(10.4f, area.xPercent, 0.2f)
        org.junit.Assert.assertEquals(10.4f, area.yPercent, 0.2f)
        // Equal width/height percentages mean a uniform zoom, so no stretching.
        org.junit.Assert.assertEquals(area.widthPercent, area.heightPercent, 0.01f)
        // A 9:16 screen already fills a 9:16 frame.
        org.junit.Assert.assertNull(com.babatts.overlay.capture.CaptureConfig.fillCropArea(1080, 1920, 720, 1280))
        // Landscape tall phone into a 16:9 frame crops the same way.
        val land = com.babatts.overlay.capture.CaptureConfig.fillCropArea(2424, 1080, 1280, 720)!!
        org.junit.Assert.assertEquals(land.widthPercent, land.heightPercent, 0.01f)
        org.junit.Assert.assertNull(com.babatts.overlay.capture.CaptureConfig.fillCropArea(0, 0, 720, 1280))

        // Cross-orientation display vs frame must skip cropping until the display rotates to match.
        assertNull(CaptureConfig.fillCropAreaForSession(1080, 2424, 1280, 720))
        assertNull(CaptureConfig.fillCropAreaForSession(2424, 1080, 720, 1280))
        assertEquals(
            area.widthPercent,
            CaptureConfig.fillCropAreaForSession(1080, 2424, 720, 1280)!!.widthPercent,
            0.01f
        )
        assertEquals(
            land.widthPercent,
            CaptureConfig.fillCropAreaForSession(2424, 1080, 1280, 720)!!.widthPercent,
            0.01f
        )
    }

    @Test
    fun frameFitDefaultsToFitAndRoundTripsPrefValues() {
        org.junit.Assert.assertEquals(com.babatts.overlay.capture.FrameFit.FIT, com.babatts.overlay.capture.FrameFit.fromPref(null))
        org.junit.Assert.assertEquals(com.babatts.overlay.capture.FrameFit.FIT, com.babatts.overlay.capture.FrameFit.fromPref("bogus"))
        for (fit in com.babatts.overlay.capture.FrameFit.entries) {
            org.junit.Assert.assertEquals(fit, com.babatts.overlay.capture.FrameFit.fromPref(fit.prefValue))
        }
        org.junit.Assert.assertEquals(com.babatts.overlay.capture.FrameFit.FILL, com.babatts.overlay.capture.FrameFit.fromPref("FILL"))
    }

    @Test
    fun testYouTubeStreamKeyAndUrlValidation() {
        assertEquals(
            StreamTargetResult.Valid("rtmps://a.rtmps.youtube.com/live2/abcd-1234-efgh"),
            CaptureConfig.resolveStreamTarget("  abcd-1234-efgh  ")
        )

        assertEquals(
            StreamTargetResult.Valid("rtmps://a.rtmps.youtube.com/live2/my-key"),
            CaptureConfig.resolveStreamTarget("RTMPS://a.rtmps.youtube.com/live2/my-key")
        )

        assertEquals(
            StreamTargetResult.Valid("rtmp://custom.server/live/key"),
            CaptureConfig.resolveStreamTarget("rtmp://custom.server/live/key")
        )

        assertTrue(CaptureConfig.resolveStreamTarget("   ") is StreamTargetResult.Invalid)
        assertTrue(CaptureConfig.resolveStreamTarget("key with spaces") is StreamTargetResult.Invalid)
        assertTrue(CaptureConfig.resolveStreamTarget("https://youtube.com/live") is StreamTargetResult.Invalid)
        assertTrue(CaptureConfig.resolveStreamTarget("rtmps:///missinghost") is StreamTargetResult.Invalid)
    }

    @Test
    fun testExponentialReconnectBackoffSchedule() {
        assertNull(CaptureConfig.reconnectDelayMs(0))
        assertEquals(2_000L, CaptureConfig.reconnectDelayMs(1))
        assertEquals(4_000L, CaptureConfig.reconnectDelayMs(2))
        assertEquals(8_000L, CaptureConfig.reconnectDelayMs(3))
        assertEquals(16_000L, CaptureConfig.reconnectDelayMs(4))
        assertEquals(30_000L, CaptureConfig.reconnectDelayMs(5))
        assertEquals(30_000L, CaptureConfig.reconnectDelayMs(10))
        assertNull(CaptureConfig.reconnectDelayMs(11))
    }

    @Test
    fun testFixedVideoAndAudioEncoderConfig() {
        val landscape = CaptureConfig.videoConfigForOrientation(CaptureOrientation.HORIZONTAL)
        assertEquals(1280, landscape.width)
        assertEquals(720, landscape.height)
        assertEquals(30, landscape.fps)
        assertEquals(3_000_000, landscape.bitrateBps)
        assertEquals(2, landscape.iFrameIntervalSec)
        assertEquals(30, landscape.forceRenderFps)

        val portrait = CaptureConfig.videoConfigForOrientation(CaptureOrientation.VERTICAL)
        assertEquals(720, portrait.width)
        assertEquals(1280, portrait.height)
        assertEquals(30, portrait.fps)
        assertEquals(3_000_000, portrait.bitrateBps)
        assertEquals(2, portrait.iFrameIntervalSec)

        assertEquals(48_000, CaptureConfig.AUDIO_SAMPLE_RATE)
        assertTrue(CaptureConfig.AUDIO_IS_STEREO)
        assertEquals(128_000, CaptureConfig.AUDIO_BITRATE_BPS)
    }

    @Test
    fun testRecordingFilenameAndCaptureMode() {
        val utc = TimeZone.getTimeZone("UTC")
        // 2026-11-29T10:15:30Z = 1795947330000L
        assertEquals(
            "BabaTTS_20261129_101530.mp4",
            CaptureConfig.formatRecordingFilename(1_795_947_330_000L, utc)
        )
        assertEquals("Movies/BabaTTS", CaptureConfig.RECORDING_RELATIVE_PATH)

        assertEquals(CaptureMode.RECORD, CaptureMode.fromPref("unknown"))
        assertEquals(CaptureMode.LIVE, CaptureMode.fromPref("live"))
        assertEquals(CaptureMode.BOTH, CaptureMode.fromPref("BOTH"))
        assertTrue(CaptureMode.BOTH.includesRecording)
        assertTrue(CaptureMode.BOTH.includesStream)
        assertFalse(CaptureMode.RECORD.includesStream)
        assertFalse(CaptureMode.LIVE.includesRecording)
    }

    @Test
    fun testForegroundServiceTypeComputation() {
        assertEquals(0, CaptureConfig.computeForegroundServiceTypes(28, micEnabled = true, micPermissionGranted = true))
        assertEquals(
            CaptureConfig.FGS_TYPE_MEDIA_PROJECTION,
            CaptureConfig.computeForegroundServiceTypes(29, micEnabled = true, micPermissionGranted = true)
        )
        assertEquals(
            CaptureConfig.FGS_TYPE_MEDIA_PROJECTION,
            CaptureConfig.computeForegroundServiceTypes(34, micEnabled = false, micPermissionGranted = true)
        )
        assertEquals(
            CaptureConfig.FGS_TYPE_MEDIA_PROJECTION,
            CaptureConfig.computeForegroundServiceTypes(34, micEnabled = true, micPermissionGranted = false)
        )
        assertEquals(
            CaptureConfig.FGS_TYPE_MEDIA_PROJECTION or CaptureConfig.FGS_TYPE_MICROPHONE,
            CaptureConfig.computeForegroundServiceTypes(34, micEnabled = true, micPermissionGranted = true)
        )
    }

    @Test
    fun broadcastPrivacyDefaultsToPublicAndRoundTripsPrefValues() {
        assertEquals(BroadcastPrivacy.PUBLIC, BroadcastPrivacy.fromPref(null))
        assertEquals(BroadcastPrivacy.PUBLIC, BroadcastPrivacy.fromPref("invalid"))
        assertEquals(BroadcastPrivacy.UNLISTED, BroadcastPrivacy.fromPref("UNLISTED"))
        for (privacy in BroadcastPrivacy.entries) {
            assertEquals(privacy, BroadcastPrivacy.fromPref(privacy.apiValue))
        }
    }

    @Test
    fun qualityPresetsOrientationFallbackAndNotice() {
        assertEquals(listOf(CaptureQuality.Q720P30, CaptureQuality.Q1080P30), CaptureQuality.entries)
        assertEquals(listOf(CaptureOrientation.VERTICAL, CaptureOrientation.HORIZONTAL), CaptureOrientation.entries)

        assertEquals(CaptureQuality.Q720P30, CaptureQuality.fromPref(null))
        assertEquals(CaptureQuality.Q720P30, CaptureQuality.fromPref("bogus"))
        assertEquals(CaptureQuality.Q720P30, CaptureQuality.fromPref("480p30"))
        assertEquals(CaptureQuality.Q720P30, CaptureQuality.fromPref("480p"))
        assertEquals(CaptureQuality.Q720P30, CaptureQuality.fromPref("720p60"))
        assertEquals(CaptureQuality.Q1080P30, CaptureQuality.fromPref("1080p"))
        for (q in CaptureQuality.entries) {
            assertEquals(q, CaptureQuality.fromPref(q.prefValue))
        }

        assertEquals(CaptureOrientation.VERTICAL, CaptureOrientation.fromPref(null))
        assertEquals(CaptureOrientation.VERTICAL, CaptureOrientation.fromPref("bogus"))
        assertEquals(CaptureOrientation.HORIZONTAL, CaptureOrientation.fromPref("HORIZONTAL"))
        assertEquals(CaptureOrientation.HORIZONTAL, CaptureOrientation.fromPref("landscape"))
        for (o in CaptureOrientation.entries) {
            assertEquals(o, CaptureOrientation.fromPref(o.prefValue))
        }

        val port720 = CaptureConfig.videoConfigForOrientation(CaptureOrientation.VERTICAL, CaptureQuality.Q720P30)
        assertEquals(720, port720.width)
        assertEquals(1280, port720.height)
        assertEquals(30, port720.fps)
        assertEquals(30, port720.forceRenderFps)
        assertEquals(3_000_000, port720.bitrateBps)
        assertEquals(2, port720.iFrameIntervalSec)

        val land720 = CaptureConfig.videoConfigForOrientation(CaptureOrientation.HORIZONTAL, CaptureQuality.Q720P30)
        assertEquals(1280, land720.width)
        assertEquals(720, land720.height)
        assertEquals(30, land720.fps)
        assertEquals(3_000_000, land720.bitrateBps)

        val port1080 = CaptureConfig.videoConfigForOrientation(CaptureOrientation.VERTICAL, CaptureQuality.Q1080P30)
        assertEquals(1080, port1080.width)
        assertEquals(1920, port1080.height)
        assertEquals(30, port1080.fps)
        assertEquals(5_000_000, port1080.bitrateBps)

        val land1080 = CaptureConfig.videoConfigForOrientation(CaptureOrientation.HORIZONTAL, CaptureQuality.Q1080P30)
        assertEquals(1920, land1080.width)
        assertEquals(1080, land1080.height)
        assertEquals(30, land1080.fps)
        assertEquals(5_000_000, land1080.bitrateBps)

        assertEquals(CaptureQuality.Q720P30, CaptureQuality.Q1080P30.lowerPreset())
        assertNull(CaptureQuality.Q720P30.lowerPreset())

        assertEquals(
            CaptureQuality.Q720P30,
            CaptureConfig.resolveSupportedQuality(CaptureQuality.Q1080P30) {
                it == CaptureQuality.Q720P30
            }
        )
        assertEquals(
            CaptureQuality.Q720P30,
            CaptureConfig.resolveSupportedQuality(CaptureQuality.Q1080P30) { false }
        )

        assertNull(CaptureConfig.formatFallbackNotice(CaptureQuality.Q720P30, CaptureQuality.Q720P30))
        assertEquals(
            "1080p not supported, using 720p",
            CaptureConfig.formatFallbackNotice(CaptureQuality.Q1080P30, CaptureQuality.Q720P30)
        )
        assertEquals(
            "bitrate adjusted to 5 Mbps",
            CaptureConfig.formatFallbackNotice(
                CaptureQuality.Q1080P30,
                CaptureQuality.Q1080P30,
                requestedBitrateBps = 8_000_000,
                actualBitrateBps = 5_000_000
            )
        )
        assertEquals(
            "1080p not supported, using 720p • bitrate adjusted to 3 Mbps",
            CaptureConfig.formatFallbackNotice(
                CaptureQuality.Q1080P30,
                CaptureQuality.Q720P30,
                requestedBitrateBps = 8_000_000,
                actualBitrateBps = 3_000_000
            )
        )
    }

    @Test
    fun bitratePresetsAdaptiveModeClampingAndFormatting() {
        assertEquals(
            listOf(
                CaptureBitrate.AUTO,
                CaptureBitrate.MBPS_2,
                CaptureBitrate.MBPS_3,
                CaptureBitrate.MBPS_5,
                CaptureBitrate.MBPS_8
            ),
            CaptureBitrate.entries
        )

        assertEquals(CaptureBitrate.AUTO, CaptureBitrate.fromPref(null))
        assertEquals(CaptureBitrate.AUTO, CaptureBitrate.fromPref("unknown"))
        assertEquals(CaptureBitrate.MBPS_5, CaptureBitrate.fromPref("5M"))
        assertEquals(CaptureBitrate.MBPS_3, CaptureBitrate.fromPref(" 3m "))
        for (b in CaptureBitrate.entries) {
            assertEquals(b, CaptureBitrate.fromPref(b.prefValue))
        }

        val auto720 = CaptureConfig.videoConfigForOrientation(
            CaptureOrientation.VERTICAL,
            CaptureQuality.Q720P30,
            CaptureBitrate.AUTO
        )
        assertEquals(3_000_000, auto720.bitrateBps)
        assertTrue(auto720.adaptiveBitrate)

        val auto1080 = CaptureConfig.videoConfigForOrientation(
            CaptureOrientation.HORIZONTAL,
            CaptureQuality.Q1080P30,
            CaptureBitrate.AUTO
        )
        assertEquals(5_000_000, auto1080.bitrateBps)
        assertTrue(auto1080.adaptiveBitrate)

        val fixed8m = CaptureConfig.videoConfigForOrientation(
            CaptureOrientation.HORIZONTAL,
            CaptureQuality.Q1080P30,
            CaptureBitrate.MBPS_8
        )
        assertEquals(8_000_000, fixed8m.bitrateBps)
        assertFalse(fixed8m.adaptiveBitrate)

        assertEquals(6_000_000, CaptureConfig.clampBitrateToRange(8_000_000, 100_000, 6_000_000))
        assertEquals(2_000_000, CaptureConfig.clampBitrateToRange(2_000_000, 100_000, 6_000_000))
        assertEquals(500_000, CaptureConfig.clampBitrateToRange(200_000, 500_000, 6_000_000))
        assertEquals(8_000_000, CaptureConfig.clampBitrateToRange(8_000_000, null, null))
        assertEquals(8_000_000, CaptureConfig.clampBitrateToRange(8_000_000, 0, -1))
        assertEquals(5_000_000, CaptureConfig.clampBitrateToRange(8_000_000, null, 5_000_000))

        assertEquals("2.5 Mbps", CaptureConfig.formatBitrateMbps(2_500_000))
        assertEquals("Auto · 3 Mbps", CaptureConfig.formatBitrateBadge(CaptureBitrate.AUTO, CaptureQuality.Q720P30))
        assertEquals("Auto · 5 Mbps", CaptureConfig.formatBitrateBadge(CaptureBitrate.AUTO, CaptureQuality.Q1080P30))
        assertEquals("Fixed · 2 Mbps", CaptureConfig.formatBitrateBadge(CaptureBitrate.MBPS_2, CaptureQuality.Q1080P30))
        assertEquals("Fixed · 3 Mbps", CaptureConfig.formatBitrateBadge(CaptureBitrate.MBPS_3, CaptureQuality.Q1080P30))
        assertEquals("Fixed · 5 Mbps", CaptureConfig.formatBitrateBadge(CaptureBitrate.MBPS_5, CaptureQuality.Q720P30))
        assertEquals("Fixed · 8 Mbps", CaptureConfig.formatBitrateBadge(CaptureBitrate.MBPS_8, CaptureQuality.Q720P30))

        // Retries same resolution at default bitrate before stepping down resolution.
        val attemptsSameRes = mutableListOf<String>()
        val sameResResult = CaptureConfig.prepareVideoWithFallback(
            orientation = CaptureOrientation.HORIZONTAL,
            initialQuality = CaptureQuality.Q1080P30,
            requestedBitrate = CaptureBitrate.MBPS_8
        ) { cfg ->
            attemptsSameRes.add("${cfg.width}x${cfg.height}@${cfg.bitrateBps}")
            cfg.bitrateBps <= 5_000_000
        }!!
        assertEquals(CaptureQuality.Q1080P30, sameResResult.quality)
        assertEquals(5_000_000, sameResResult.config.bitrateBps)
        assertEquals(listOf("1920x1080@8000000", "1920x1080@5000000"), attemptsSameRes)

        // Steps down to 720p (trying 8M first, then 3M default) when 1080p fails at all bitrates.
        val attemptsStepDown = mutableListOf<String>()
        val stepDownResult = CaptureConfig.prepareVideoWithFallback(
            orientation = CaptureOrientation.VERTICAL,
            initialQuality = CaptureQuality.Q1080P30,
            requestedBitrate = CaptureBitrate.MBPS_8
        ) { cfg ->
            attemptsStepDown.add("${cfg.width}x${cfg.height}@${cfg.bitrateBps}")
            cfg.width == 720 && cfg.bitrateBps <= 3_000_000
        }!!
        assertEquals(CaptureQuality.Q720P30, stepDownResult.quality)
        assertEquals(3_000_000, stepDownResult.config.bitrateBps)
        assertEquals(
            listOf(
                "1080x1920@8000000",
                "1080x1920@5000000",
                "720x1280@8000000",
                "720x1280@3000000"
            ),
            attemptsStepDown
        )

        // Returns null when every candidate fails.
        assertNull(
            CaptureConfig.prepareVideoWithFallback(
                orientation = CaptureOrientation.HORIZONTAL,
                initialQuality = CaptureQuality.Q1080P30,
                requestedBitrate = CaptureBitrate.MBPS_8
            ) { false }
        )

        assertEquals(
            "Vertical · 720p · Auto 3M · Fit · Mic Off · Duck On",
            CaptureConfig.formatCaptureAdvancedSummary(
                CaptureOrientation.VERTICAL,
                CaptureQuality.Q720P30,
                CaptureBitrate.AUTO,
                FrameFit.FIT,
                micEnabled = false,
                duckingEnabled = true
            )
        )
        assertEquals(
            "Horizontal · 1080p · 8M · Fill · Mic On · Duck Off",
            CaptureConfig.formatCaptureAdvancedSummary(
                CaptureOrientation.HORIZONTAL,
                CaptureQuality.Q1080P30,
                CaptureBitrate.MBPS_8,
                FrameFit.FILL,
                micEnabled = true,
                duckingEnabled = false
            )
        )
    }

    @Test
    fun streamTtsVolumeGainUsesPerceptualQuadraticCurveAndClamps() {
        assertEquals(100, CaptureConfig.DEFAULT_STREAM_TTS_VOLUME)
        assertEquals(0.0f, CaptureConfig.streamTtsGainFromPercent(-10), 0.0001f)
        assertEquals(0.0f, CaptureConfig.streamTtsGainFromPercent(0), 0.0001f)
        assertEquals(0.0625f, CaptureConfig.streamTtsGainFromPercent(25), 0.0001f)
        assertEquals(0.25f, CaptureConfig.streamTtsGainFromPercent(50), 0.0001f)
        assertEquals(0.5625f, CaptureConfig.streamTtsGainFromPercent(75), 0.0001f)
        assertEquals(1.0f, CaptureConfig.streamTtsGainFromPercent(100), 0.0001f)
        assertEquals(1.0f, CaptureConfig.streamTtsGainFromPercent(140), 0.0001f)
    }
}
