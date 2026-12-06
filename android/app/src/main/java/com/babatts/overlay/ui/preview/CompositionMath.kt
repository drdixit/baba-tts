package com.babatts.overlay.ui.preview

import com.babatts.overlay.capture.CameraPipSize
import com.babatts.overlay.capture.CaptureBitrate
import com.babatts.overlay.capture.CaptureConfig
import com.babatts.overlay.capture.CaptureMode
import com.babatts.overlay.capture.CaptureOrientation
import com.babatts.overlay.capture.CaptureQuality
import com.babatts.overlay.capture.CaptureState
import com.babatts.overlay.capture.FrameFit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM geometry, Camera2 TextureView transform, overlay placement, and formatting math for
 * the Full Live Composition Preview so unit tests verify stream parity without Android stubs.
 */
object CompositionMath {

    data class FRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    data class TextureTransform(
        val scaleX: Float,
        val scaleY: Float,
        val rotationDeg: Int,
        val mirrorX: Boolean
    )

    data class FullscreenLayoutSpec(
        val stageRect: FRect,
        val useSideRail: Boolean
    )

    data class OverlayPlacement(
        val scale: Float,
        val translationX: Float,
        val translationY: Float,
        val normalizedRect: FRect,
        val visibleFraction: Float
    )

    data class StageSize(
        val widthPx: Int,
        val heightPx: Int
    )

    /** Fits a rectangle of [aspect] (`width / height`) centered inside [viewW] x [viewH]. */
    fun fitAspect(viewW: Float, viewH: Float, aspect: Float): FRect {
        if (viewW <= 0f || viewH <= 0f || aspect <= 0f) return FRect(0f, 0f, 0f, 0f)
        val stageW: Float
        val stageH: Float
        if (viewW / viewH > aspect) {
            stageH = viewH
            stageW = stageH * aspect
        } else {
            stageW = viewW
            stageH = stageW / aspect
        }
        val left = (viewW - stageW) * 0.5f
        val top = (viewH - stageH) * 0.5f
        return FRect(left, top, left + stageW, top + stageH)
    }

    /** Caps the inline preview card stage so vertical 9:16 stays scannable while horizontal 16:9 uses full width. */
    fun inlineStageSize(
        availW: Int,
        screenH: Int,
        orientation: CaptureOrientation,
        density: Float
    ): StageSize {
        val safeW = availW.coerceAtLeast(16)
        val safeH = screenH.coerceAtLeast(16)
        val aspect = if (orientation.isVertical) 9f / 16f else 16f / 9f
        return if (orientation.isVertical) {
            val maxHeightPx = minOf((300f * density).roundToInt(), (safeH * 0.42f).roundToInt())
                .coerceAtLeast(16)
            val widthFromHeight = (maxHeightPx * aspect).roundToInt().coerceAtMost(safeW)
            val finalHeight = (widthFromHeight / aspect).roundToInt().coerceAtLeast(16)
            StageSize(widthFromHeight.coerceAtLeast(16), finalHeight)
        } else {
            val heightFromWidth = (safeW / aspect).roundToInt().coerceAtLeast(16)
            val maxHeightPx = minOf((240f * density).roundToInt(), (safeH * 0.38f).roundToInt())
                .coerceAtLeast(16)
            if (heightFromWidth > maxHeightPx) {
                StageSize((maxHeightPx * aspect).roundToInt().coerceAtLeast(16), maxHeightPx)
            } else {
                StageSize(safeW, heightFromWidth)
            }
        }
    }

    /**
     * Returns display dimensions to simulate in the preview. While idle, turns the real phone size
     * to match [orientation] so Fit vs Fill differences remain inspectable before rotating the device.
     * While capture is active, returns actual device orientation to reflect real cross-orientation bars.
     */
    fun capturedScreenSize(
        realW: Int,
        realH: Int,
        orientation: CaptureOrientation,
        alignToTargetOrientation: Boolean
    ): Pair<Int, Int> {
        val w = realW.coerceAtLeast(16)
        val h = realH.coerceAtLeast(16)
        if (!alignToTargetOrientation) return w to h
        val shortEdge = min(w, h)
        val longEdge = max(w, h)
        return if (orientation.isVertical) shortEdge to longEdge else longEdge to shortEdge
    }

    /**
     * Normalized `[0..1]` rectangle where the device screen appears inside the `(frameW x frameH)`
     * outgoing stream frame, replicating Android VirtualDisplay letterboxing + [FrameFit.FILL] crop.
     */
    fun screenContentRect(
        screenW: Int,
        screenH: Int,
        frameW: Int,
        frameH: Int,
        fit: FrameFit
    ): FRect {
        if (screenW <= 0 || screenH <= 0 || frameW <= 0 || frameH <= 0) {
            return FRect(0f, 0f, 1f, 1f)
        }
        val vdScale = min(frameW.toFloat() / screenW, frameH.toFloat() / screenH)
        val normW = (screenW * vdScale) / frameW
        val normH = (screenH * vdScale) / frameH
        val normLeft = (1f - normW) * 0.5f
        val normTop = (1f - normH) * 0.5f
        val normRight = normLeft + normW
        val normBottom = normTop + normH

        if (fit != FrameFit.FILL) {
            return FRect(normLeft, normTop, normRight, normBottom)
        }
        val crop = CaptureConfig.fillCropAreaForSession(screenW, screenH, frameW, frameH)
            ?: return FRect(normLeft, normTop, normRight, normBottom)
        val xF = crop.xPercent / 100f
        val yF = crop.yPercent / 100f
        val wF = (crop.widthPercent / 100f).coerceAtLeast(0.01f)
        val hF = (crop.heightPercent / 100f).coerceAtLeast(0.01f)
        val left = (normLeft - xF) / wF
        val top = (normTop - yF) / hF
        return FRect(left, top, left + normW / wF, top + normH / hF)
    }

    /** Approximate percentage of off-frame screen height/width cropped away by Fill mode (0..99). */
    fun fillCropPercent(content: FRect): Int {
        val visible = visibleFraction(content)
        return ((1f - visible) * 100f).roundToInt().coerceIn(0, 99)
    }

    /** Computes fraction `[0..1]` of [rect] that lies inside the `[0..1] x [0..1]` visible stream frame. */
    fun visibleFraction(rect: FRect): Float {
        val area = rect.width.coerceAtLeast(0f) * rect.height.coerceAtLeast(0f)
        if (area <= 0f) return 1f
        val ix = (min(rect.right, 1f) - max(rect.left, 0f)).coerceAtLeast(0f)
        val iy = (min(rect.bottom, 1f) - max(rect.top, 0f)).coerceAtLeast(0f)
        return ((ix * iy) / area).coerceIn(0f, 1f)
    }

    /** Exact default overlay anchor formula shared with FloatingOverlayService.initWindowManager. */
    fun defaultOverlayAnchor(
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        density: Float
    ): Pair<Int, Int> {
        val margin300 = (300f * density).roundToInt()
        val margin16 = (16f * density).roundToInt()
        val defaultX = (safeRight - margin300).coerceAtLeast(safeLeft + margin16)
        val defaultY = safeTop + margin16
        return defaultX to defaultY
    }

    /**
     * Maps saved physical screen anchor `(anchorX, anchorY)` + measured unscaled bubble size
     * `(bubbleW, bubbleH)` into stage-pixel scale/translation and frame-normalized coordinates.
     */
    fun computeOverlayPlacement(
        anchorX: Int,
        anchorY: Int,
        bubbleW: Int,
        bubbleH: Int,
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        safeBottom: Int,
        screenW: Int,
        screenH: Int,
        screenContent: FRect,
        stageWidthPx: Float,
        stageHeightPx: Float
    ): OverlayPlacement {
        val safeW = screenW.coerceAtLeast(1).toFloat()
        val safeH = screenH.coerceAtLeast(1).toFloat()
        val maxX = (safeRight - bubbleW).coerceAtLeast(safeLeft)
        val maxY = (safeBottom - bubbleH).coerceAtLeast(safeTop)
        val clampedX = anchorX.coerceIn(safeLeft, maxX).toFloat()
        val clampedY = anchorY.coerceIn(safeTop, maxY).toFloat()

        val normLeft = screenContent.left + (clampedX / safeW) * screenContent.width
        val normTop = screenContent.top + (clampedY / safeH) * screenContent.height
        val normW = (bubbleW / safeW) * screenContent.width
        val normH = (bubbleH / safeH) * screenContent.height
        val normRect = FRect(normLeft, normTop, normLeft + normW, normTop + normH)

        val scale = (screenContent.width * stageWidthPx) / safeW
        return OverlayPlacement(
            scale = scale,
            translationX = normLeft * stageWidthPx,
            translationY = normTop * stageHeightPx,
            normalizedRect = normRect,
            visibleFraction = visibleFraction(normRect)
        )
    }

    /** Returns Camera PiP rect inside `(stageW x stageH)` matching [CaptureConfig.computeCameraPipRect]. */
    fun cameraPipRectPx(
        stageW: Float,
        stageH: Float,
        size: CameraPipSize,
        posX: Float,
        posY: Float
    ): FRect {
        val pip = CaptureConfig.computeCameraPipRect(
            frameWidth = stageW.roundToInt().coerceAtLeast(16),
            frameHeight = stageH.roundToInt().coerceAtLeast(16),
            size = size,
            posX = posX,
            posY = posY
        )
        return FRect(
            left = pip.leftNorm * stageW,
            top = pip.topNorm * stageH,
            right = pip.rightNorm * stageW,
            bottom = pip.bottomNorm * stageH
        )
    }

    /** Exact inverse of [CaptureConfig.computeCameraPipRect] for stage drags and taps. */
    fun pipPositionForDrag(
        targetLeftPx: Float,
        targetTopPx: Float,
        stageW: Float,
        stageH: Float,
        pipW: Float,
        pipH: Float,
        marginFraction: Float = CaptureConfig.CAMERA_PIP_MARGIN_FRACTION
    ): Pair<Float, Float> {
        val shortEdge = min(stageW, stageH).coerceAtLeast(1f)
        val maxMarginX = ((stageW - pipW) * 0.5f).coerceAtLeast(0f)
        val maxMarginY = ((stageH - pipH) * 0.5f).coerceAtLeast(0f)
        val marginX = (shortEdge * marginFraction).coerceIn(0f, maxMarginX)
        val marginY = (shortEdge * marginFraction).coerceIn(0f, maxMarginY)
        val spanX = (stageW - pipW - 2f * marginX).coerceAtLeast(1f)
        val spanY = (stageH - pipH - 2f * marginY).coerceAtLeast(1f)
        val nextX = ((targetLeftPx - marginX) / spanX).coerceIn(0f, 1f)
        val nextY = ((targetTopPx - marginY) / spanY).coerceIn(0f, 1f)
        return nextX to nextY
    }

    /**
     * Computes `TextureView.setTransform(Matrix)` parameters replicating [CameraPipFilterRender]
     * and Android's `camera_service` pre-baked sensor rotation / front-camera mirror:
     * 1. Undo TextureView stretch (`setScale(scaleX, scaleY, cx, cy)`): here `scaleX`/`scaleY`
     *    already combine aspect restoration + uniform center-crop cover scale.
     * 2. Rotate CW by `rotationDeg` (`postRotate`).
     * 3. Flip horizontally if `mirrorX` (`postScale(-1f, 1f, cx, cy)`) in upright screen space.
     */
    fun cameraTextureTransform(
        viewW: Int,
        viewH: Int,
        bufferW: Int,
        bufferH: Int,
        sensorOrientation: Int,
        displayRotation: Int,
        frontFacing: Boolean,
        mirrorSelfie: Boolean
    ): TextureTransform {
        if (viewW <= 0 || viewH <= 0 || bufferW <= 0 || bufferH <= 0) {
            return TextureTransform(1f, 1f, 0, false)
        }
        val netSensorRotation = CaptureConfig.cameraUprightRotationDegrees(
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = 0
        )
        val stSwap = (netSensorRotation % 180) != 0
        val stW = if (stSwap) bufferH.toFloat() else bufferW.toFloat()
        val stH = if (stSwap) bufferW.toFloat() else bufferH.toFloat()

        val compDeg = CaptureConfig.cameraDisplayCompensationDegrees(displayRotation)
        val rotSwap = (compDeg % 180) != 0
        val uprightW = if (rotSwap) stH else stW
        val uprightH = if (rotSwap) stW else stH

        val coverScale = max(viewW.toFloat() / uprightW, viewH.toFloat() / uprightH)
        return TextureTransform(
            scaleX = (stW * coverScale) / viewW.toFloat(),
            scaleY = (stH * coverScale) / viewH.toFloat(),
            rotationDeg = compDeg,
            mirrorX = CaptureConfig.cameraNeedsFlip(frontFacing, mirrorSelfie)
        )
    }

    /** Chooses top/bottom chrome vs a side control rail depending on which leaves a larger preview frame. */
    fun fullscreenLayout(
        viewportW: Float,
        viewportH: Float,
        aspect: Float,
        topBottomChromePx: Float,
        sideRailPx: Float
    ): FullscreenLayoutSpec {
        val barRect = fitAspect(
            viewW = viewportW.coerceAtLeast(1f),
            viewH = (viewportH - topBottomChromePx).coerceAtLeast(1f),
            aspect = aspect
        )
        val railRect = fitAspect(
            viewW = (viewportW - sideRailPx).coerceAtLeast(1f),
            viewH = viewportH.coerceAtLeast(1f),
            aspect = aspect
        )
        val barArea = barRect.width * barRect.height
        val railArea = railRect.width * railRect.height
        return if (railArea > barArea) {
            FullscreenLayoutSpec(railRect, useSideRail = true)
        } else {
            FullscreenLayoutSpec(barRect, useSideRail = false)
        }
    }

    fun formatPreviewSummary(
        orientation: CaptureOrientation,
        quality: CaptureQuality,
        bitrate: CaptureBitrate,
        fit: FrameFit,
        overlayVisible: Boolean,
        cameraEnabled: Boolean,
        micEnabled: Boolean,
        mode: CaptureMode,
        statusState: CaptureState
    ): String {
        val aspect = if (orientation.isVertical) "9:16" else "16:9"
        val fitLabel = if (fit == FrameFit.FILL) "Fill" else "Fit"
        val camLabel = if (cameraEnabled) "Cam on" else "Cam off"
        val overlayLabel = if (overlayVisible) "Overlay on" else "Overlay off"
        val prefix = when (statusState) {
            CaptureState.LIVE -> if (mode.includesRecording) "LIVE + REC" else "LIVE"
            CaptureState.RECORDING -> "REC"
            CaptureState.PREPARING -> "Starting"
            CaptureState.RECONNECTING -> "Reconnecting"
            CaptureState.IDLE, CaptureState.ERROR -> "$aspect ${quality.shortName}"
        }
        val tail = if (statusState.isActive) {
            val kbpsOrM = CaptureConfig.formatBitrateBadge(bitrate, quality)
            listOf("$aspect ${quality.shortName}", fitLabel, camLabel, if (micEnabled) "Mic on" else "Mic off", kbpsOrM)
                .joinToString(" · ")
        } else {
            listOf(fitLabel, overlayLabel, camLabel).joinToString(" · ")
        }
        return "$prefix · $tail"
    }
}
