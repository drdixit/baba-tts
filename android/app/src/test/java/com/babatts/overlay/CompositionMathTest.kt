package com.babatts.overlay

import com.babatts.overlay.capture.CameraPipSize
import com.babatts.overlay.capture.CaptureBitrate
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.CaptureMode
import com.babatts.overlay.capture.CaptureOrientation
import com.babatts.overlay.capture.CaptureQuality
import com.babatts.overlay.capture.CaptureState
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.ui.preview.CompositionMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CompositionMathTest {

    @Test
    fun fitAspectCentersAndPreservesAspect() {
        val vertical = CompositionMath.fitAspect(400f, 320f, 9f / 16f)
        assertEquals(320f, vertical.height, 0.01f)
        assertEquals(180f, vertical.width, 0.01f)
        assertEquals(110f, vertical.left, 0.01f)
        assertEquals(0f, vertical.top, 0.01f)

        val horizontal = CompositionMath.fitAspect(320f, 300f, 16f / 9f)
        assertEquals(320f, horizontal.width, 0.01f)
        assertEquals(180f, horizontal.height, 0.01f)
        assertEquals(60f, horizontal.top, 0.01f)
    }

    @Test
    fun screenContentRectMatchesVirtualDisplayFitAndFillCropForAllScreens() {
        val resolutions = listOf(
            1080 to 2424, // ~20:9 tall phone
            1080 to 2340, // ~19.5:9 phone
            1080 to 1920, // exact 9:16
            1200 to 1600  // 3:4 tablet
        )
        for ((dispW, dispH) in resolutions) {
            for (orientation in CaptureOrientation.entries) {
                val cfg = CaptureConfig.videoConfigForOrientation(orientation, CaptureQuality.Q720P30)
                val (sw, sh) = CompositionMath.capturedScreenSize(dispW, dispH, orientation, alignToTargetOrientation = true)
                val fitRect = CompositionMath.screenContentRect(sw, sh, cfg.width, cfg.height, FrameFit.FIT)
                val fillRect = CompositionMath.screenContentRect(sw, sh, cfg.width, cfg.height, FrameFit.FILL)

                // FIT must stay completely inside the frame.
                assertTrue(fitRect.left >= -0.001f && fitRect.top >= -0.001f)
                assertTrue(fitRect.right <= 1.001f && fitRect.bottom <= 1.001f)
                assertEquals(1f, CompositionMath.visibleFraction(fitRect), 0.001f)

                val expectedCrop = CaptureConfig.fillCropAreaForSession(sw, sh, cfg.width, cfg.height)
                if (expectedCrop == null) {
                    assertEquals(fitRect.left, fillRect.left, 0.001f)
                    assertEquals(fitRect.top, fillRect.top, 0.001f)
                    assertEquals(fitRect.width, fillRect.width, 0.001f)
                    assertEquals(fitRect.height, fillRect.height, 0.001f)
                } else {
                    // FILL must expand FIT rect by 100/cropWidth so [0..1] covers the full frame.
                    val scale = 100f / expectedCrop.widthPercent
                    assertEquals(fitRect.width * scale, fillRect.width, 0.01f)
                    assertEquals(fitRect.height * scale, fillRect.height, 0.01f)
                    assertTrue(fillRect.left <= 0.001f && fillRect.right >= 0.999f)
                    assertTrue(fillRect.top <= 0.001f && fillRect.bottom >= 0.999f)
                }
            }
        }

        // Cross-orientation active stream leaves Fill uncropped until display rotates.
        val crossFit = CompositionMath.screenContentRect(1080, 2424, 1280, 720, FrameFit.FIT)
        val crossFill = CompositionMath.screenContentRect(1080, 2424, 1280, 720, FrameFit.FILL)
        assertEquals(crossFit, crossFill)
    }

    @Test
    fun overlayBubblePlacementClampsAndDetectsFillCropping() {
        val screenW = 1080
        val screenH = 2400
        val fitContent = CompositionMath.screenContentRect(screenW, screenH, 720, 1280, FrameFit.FIT)
        val fillContent = CompositionMath.screenContentRect(screenW, screenH, 720, 1280, FrameFit.FILL)

        // Anchor at top-left origin in FIT mode stays 100% visible.
        val topLeftFit = CompositionMath.computeOverlayPlacement(
            anchorX = 0,
            anchorY = 0,
            bubbleW = 400,
            bubbleH = 160,
            safeLeft = 0,
            safeTop = 60,
            safeRight = screenW,
            safeBottom = screenH - 60,
            screenW = screenW,
            screenH = screenH,
            screenContent = fitContent,
            stageWidthPx = 360f,
            stageHeightPx = 640f
        )
        assertEquals(1f, topLeftFit.visibleFraction, 0.001f)

        // Anchor near top bezel gets partially cropped by FILL on a 20:9 screen.
        val topEdgeFill = CompositionMath.computeOverlayPlacement(
            anchorX = 200,
            anchorY = 60,
            bubbleW = 400,
            bubbleH = 160,
            safeLeft = 0,
            safeTop = 60,
            safeRight = screenW,
            safeBottom = screenH - 60,
            screenW = screenW,
            screenH = screenH,
            screenContent = fillContent,
            stageWidthPx = 360f,
            stageHeightPx = 640f
        )
        assertTrue("Expected top bubble cropped in Fill, got ${topEdgeFill.visibleFraction}", topEdgeFill.visibleFraction < 1f)

        // Past-right anchor clamps inside safe display width like FloatingOverlayService.keepOverlayOnScreen.
        val clamped = CompositionMath.computeOverlayPlacement(
            anchorX = 5_000,
            anchorY = 5_000,
            bubbleW = 400,
            bubbleH = 160,
            safeLeft = 0,
            safeTop = 60,
            safeRight = screenW,
            safeBottom = screenH - 60,
            screenW = screenW,
            screenH = screenH,
            screenContent = fitContent,
            stageWidthPx = 360f,
            stageHeightPx = 640f
        )
        assertTrue(clamped.normalizedRect.right <= fitContent.right + 0.001f)
        assertTrue(clamped.normalizedRect.bottom <= fitContent.bottom + 0.001f)
    }

    @Test
    fun pipPositionForDragRoundTripsWithComputeCameraPipRect() {
        val targets = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.37f to 0.64f)
        for (orientation in CaptureOrientation.entries) {
            val stageW = if (orientation.isVertical) 360f else 640f
            val stageH = if (orientation.isVertical) 640f else 360f
            for (size in CameraPipSize.entries) {
                for ((x, y) in targets) {
                    val rect = CompositionMath.cameraPipRectPx(stageW, stageH, size, x, y)
                    val (roundX, roundY) = CompositionMath.pipPositionForDrag(
                        targetLeftPx = rect.left,
                        targetTopPx = rect.top,
                        stageW = stageW,
                        stageH = stageH,
                        pipW = rect.width,
                        pipH = rect.height
                    )
                    assertEquals("Mismatch X for $orientation $size", x, roundX, 0.02f)
                    assertEquals("Mismatch Y for $orientation $size", y, roundY, 0.02f)
                }
            }
        }
    }

    @Test
    fun cameraTextureTransformCoversViewAndMatchesShaderParityAcrossRotations() {
        val viewW = 150
        val viewH = 200 // 3:4 PiP card
        val bufW = 640
        val bufH = 480
        for (sensor in listOf(90, 270)) {
            for (displayRot in listOf(0, 90, 180, 270)) {
                for (front in listOf(true, false)) {
                    for (mirror in listOf(true, false)) {
                        val t = CompositionMath.cameraTextureTransform(
                            viewW = viewW,
                            viewH = viewH,
                            bufferW = bufW,
                            bufferH = bufH,
                            sensorOrientation = sensor,
                            displayRotation = displayRot,
                            frontFacing = front,
                            mirrorSelfie = mirror
                        )
                        assertEquals(CaptureConfig.cameraDisplayCompensationDegrees(displayRot), t.rotationDeg)
                        assertEquals(front && !mirror, t.mirrorX)

                        // After TextureView pre-stretch inversion & cover scale, the rotated frame must
                        // cover viewW x viewH cleanly with one axis exact and match computeCameraAspectCrop.
                        val scaledW = viewW * t.scaleX
                        val scaledH = viewH * t.scaleY
                        val swap = (t.rotationDeg % 180) != 0
                        val finalW = if (swap) scaledH else scaledW
                        val finalH = if (swap) scaledW else scaledH
                        assertTrue(finalW >= viewW - 0.1f)
                        assertTrue(finalH >= viewH - 0.1f)
                        assertTrue(abs(finalW - viewW) < 0.5f || abs(finalH - viewH) < 0.5f)

                        val netRot = CaptureConfig.cameraUprightRotationDegrees(sensor, displayRot)
                        val (shaderCropX, shaderCropY) = CaptureConfig.computeCameraAspectCrop(
                            cameraBufferWidth = bufW,
                            cameraBufferHeight = bufH,
                            uprightRotationDegrees = netRot,
                            pipWidthPx = viewW.toFloat(),
                            pipHeightPx = viewH.toFloat()
                        )
                        assertEquals(shaderCropX, viewW / finalW, 0.01f)
                        assertEquals(shaderCropY, viewH / finalH, 0.01f)
                    }
                }
            }
        }
    }

    @Test
    fun fullscreenLayoutPicksLargerAreaBetweenBarsAndSideRail() {
        val portrait = CompositionMath.fullscreenLayout(
            viewportW = 1080f,
            viewportH = 2200f,
            aspect = 9f / 16f,
            topBottomChromePx = 220f,
            sideRailPx = 260f
        )
        assertFalse(portrait.useSideRail)

        val landscape = CompositionMath.fullscreenLayout(
            viewportW = 2200f,
            viewportH = 1080f,
            aspect = 9f / 16f,
            topBottomChromePx = 220f,
            sideRailPx = 260f
        )
        assertTrue(landscape.useSideRail)
    }

    @Test
    fun formatPreviewSummaryReflectsIdleAndLiveStates() {
        val idle = CompositionMath.formatPreviewSummary(
            orientation = CaptureOrientation.VERTICAL,
            quality = CaptureQuality.Q720P30,
            bitrate = CaptureBitrate.AUTO,
            fit = FrameFit.FIT,
            overlayVisible = true,
            cameraEnabled = false,
            micEnabled = false,
            mode = CaptureMode.LIVE,
            statusState = CaptureState.IDLE
        )
        assertEquals("9:16 720p · Fit · Overlay on · Cam off", idle)

        val live = CompositionMath.formatPreviewSummary(
            orientation = CaptureOrientation.HORIZONTAL,
            quality = CaptureQuality.Q1080P30,
            bitrate = CaptureBitrate.MBPS_5,
            fit = FrameFit.FILL,
            overlayVisible = true,
            cameraEnabled = true,
            micEnabled = true,
            mode = CaptureMode.BOTH,
            statusState = CaptureState.LIVE
        )
        assertTrue(live.startsWith("LIVE + REC · 16:9 1080p · Fill · Cam on · Mic on"))
    }
}
