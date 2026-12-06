package com.babatts.overlay

import com.babatts.overlay.capture.CameraFacing
import com.babatts.overlay.capture.CameraPipSize
import com.babatts.overlay.capture.CaptureBitrate
import com.babatts.overlay.capture.CaptureMode
import com.babatts.overlay.capture.CaptureOrientation
import com.babatts.overlay.capture.CaptureQuality
import com.babatts.overlay.capture.CaptureState
import com.babatts.overlay.capture.CaptureStatus
import com.babatts.overlay.capture.FrameFit
import com.babatts.overlay.ui.preview.PreviewCameraKey
import com.babatts.overlay.ui.preview.PreviewCameraPolicy
import com.babatts.overlay.ui.preview.PreviewCameraSessionReconciler
import com.babatts.overlay.ui.preview.PreviewCameraState
import com.babatts.overlay.ui.preview.PreviewInputs
import com.babatts.overlay.ui.preview.PreviewSurfaceTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewCameraPolicyTest {

    private fun baseInputs(
        apiSupported: Boolean = true,
        cameraHardware: Boolean = true,
        cameraSwitchOn: Boolean = true,
        cameraPermission: Boolean = true,
        serviceRunning: Boolean = false,
        statusState: CaptureState = CaptureState.IDLE,
        captureLaunchInFlight: Boolean = false,
        lifecycleStarted: Boolean = true,
        tabGoLiveActive: Boolean = true,
        inlineCollapsed: Boolean = false,
        inlineVisibleEnough: Boolean = true,
        fullscreenOpen: Boolean = false,
        facing: CameraFacing = CameraFacing.FRONT
    ) = PreviewInputs(
        mode = CaptureMode.LIVE,
        orientation = CaptureOrientation.VERTICAL,
        quality = CaptureQuality.Q720P30,
        bitrate = CaptureBitrate.AUTO,
        fit = FrameFit.FIT,
        cameraSwitchOn = cameraSwitchOn,
        cameraHardware = cameraHardware,
        cameraPermission = cameraPermission,
        apiSupported = apiSupported,
        cameraSize = CameraPipSize.MEDIUM,
        cameraPosX = 1f,
        cameraPosY = 0f,
        facing = facing,
        mirror = true,
        micEnabled = false,
        micVolumePercent = 100,
        micLevel = 0f,
        streamTtsVolumePercent = 100,
        ttsSpeakingNow = false,
        captureLaunchInFlight = captureLaunchInFlight,
        serviceRunning = serviceRunning,
        status = CaptureStatus(state = statusState),
        overlayRunning = true,
        overlayWillAutoStart = false,
        bubbleFontSize = "medium",
        bubbleFontStyle = "plus_jakarta",
        bubbleThemeIndex = 0,
        bubbleAnchorX = 0,
        bubbleAnchorY = 0,
        bubbleShowMessage = true,
        lifecycleStarted = lifecycleStarted,
        tabGoLiveActive = tabGoLiveActive,
        inlineCollapsed = inlineCollapsed,
        inlineVisibleEnough = inlineVisibleEnough,
        fullscreenOpen = fullscreenOpen,
        cameraUiEnabled = true,
        fitUiEnabled = true
    )

    @Test
    fun streamAndCaptureLaunchingBeatFullscreenAndEveryOtherFlag() {
        for (fullscreen in listOf(false, true)) {
            for (tabGoLive in listOf(false, true)) {
                for (collapsed in listOf(false, true)) {
                    for (state in listOf(
                        CaptureState.PREPARING,
                        CaptureState.RECORDING,
                        CaptureState.LIVE,
                        CaptureState.RECONNECTING
                    )) {
                        assertEquals(
                            PreviewCameraState.InStream,
                            PreviewCameraPolicy.decide(
                                baseInputs(
                                    serviceRunning = true,
                                    statusState = state,
                                    fullscreenOpen = fullscreen,
                                    tabGoLiveActive = tabGoLive,
                                    inlineCollapsed = collapsed
                                )
                            )
                        )
                    }
                    assertEquals(
                        PreviewCameraState.CaptureLaunching,
                        PreviewCameraPolicy.decide(
                            baseInputs(
                                captureLaunchInFlight = true,
                                fullscreenOpen = fullscreen,
                                tabGoLiveActive = tabGoLive,
                                inlineCollapsed = collapsed
                            )
                        )
                    )
                }
            }
        }
    }

    @Test
    fun fullscreenRunsWhenTabOrInlineVisibilityWouldPause() {
        val inlinePaused = baseInputs(tabGoLiveActive = false, inlineCollapsed = true, inlineVisibleEnough = false, fullscreenOpen = false)
        assertEquals(PreviewCameraState.Paused, PreviewCameraPolicy.decide(inlinePaused))

        val fullscreenRunning = baseInputs(
            tabGoLiveActive = false,
            inlineCollapsed = true,
            inlineVisibleEnough = false,
            fullscreenOpen = true,
            facing = CameraFacing.BACK
        )
        assertEquals(PreviewCameraState.Run(CameraFacing.BACK), PreviewCameraPolicy.decide(fullscreenRunning))

        // Stopping lifecycle still pauses fullscreen camera.
        assertEquals(
            PreviewCameraState.Paused,
            PreviewCameraPolicy.decide(fullscreenRunning.copy(lifecycleStarted = false))
        )
    }

    @Test
    fun hardwareSwitchPermissionPrecedence() {
        assertEquals(PreviewCameraState.Unsupported, PreviewCameraPolicy.decide(baseInputs(apiSupported = false)))
        assertEquals(PreviewCameraState.NoHardware, PreviewCameraPolicy.decide(baseInputs(cameraHardware = false)))
        assertEquals(PreviewCameraState.CameraOff, PreviewCameraPolicy.decide(baseInputs(cameraSwitchOn = false)))
        assertEquals(PreviewCameraState.NeedsPermission, PreviewCameraPolicy.decide(baseInputs(cameraPermission = false)))
    }

    @Test
    fun reconcilerNoBlinkAndOrderedCloseBeforeReopenAndCaptureGate() {
        var openCount = 0
        var closeCount = 0
        val pendingCloses = mutableListOf<() -> Unit>()
        val reconciler = PreviewCameraSessionReconciler<String>(
            openSession = { key, gen ->
                openCount++
                "${key.facing}-${key.target}-$gen"
            },
            closeSessionAsync = { _, _, onClosed ->
                closeCount++
                pendingCloses.add(onClosed)
            }
        )

        val frontInline = PreviewCameraKey(CameraFacing.FRONT, PreviewSurfaceTarget.INLINE)
        reconciler.reconcile(frontInline)
        assertEquals(1, openCount)
        assertEquals(0, closeCount)
        assertEquals(PreviewCameraSessionReconciler.Phase.OPENING, reconciler.phase)
        reconciler.onSessionOpened(reconciler.generation)
        assertEquals(PreviewCameraSessionReconciler.Phase.OPEN, reconciler.phase)

        // Repeated reconciles with the exact same key never close/reopen (no-blink invariant).
        repeat(10) { reconciler.reconcile(frontInline) }
        assertEquals(1, openCount)
        assertEquals(0, closeCount)

        // Rapid facing switch FRONT -> BACK -> FRONT while closing waits for close callback.
        val backInline = PreviewCameraKey(CameraFacing.BACK, PreviewSurfaceTarget.INLINE)
        reconciler.reconcile(backInline)
        assertEquals(PreviewCameraSessionReconciler.Phase.CLOSING, reconciler.phase)
        assertEquals(1, closeCount)
        assertEquals(1, openCount)

        reconciler.reconcile(frontInline)
        assertEquals(1, closeCount)
        assertEquals(1, openCount)

        // Once close finishes, it opens the latest pending key (FRONT).
        pendingCloses.removeAt(0).invoke()
        assertEquals(2, openCount)
        assertEquals(frontInline, reconciler.activeKey)

        // Switching to fullscreen closes inline first, opens fullscreen after callback.
        val frontFull = PreviewCameraKey(CameraFacing.FRONT, PreviewSurfaceTarget.FULLSCREEN)
        reconciler.reconcile(frontFull)
        assertEquals(PreviewCameraSessionReconciler.Phase.CLOSING, reconciler.phase)
        pendingCloses.removeAt(0).invoke()
        assertEquals(3, openCount)
        assertEquals(frontFull, reconciler.activeKey)

        // Hard capture release gate only fires once camera HAL close completes.
        var captureStarted = false
        reconciler.awaitIdle { captureStarted = true }
        assertFalse(captureStarted)
        pendingCloses.removeAt(0).invoke()
        assertTrue(captureStarted)
        assertNull(reconciler.activeSession)
        assertEquals(PreviewCameraSessionReconciler.Phase.IDLE, reconciler.phase)
    }

    @Test
    fun reconcilerStopsRetryLoopWhenCameraPreemptedUntilReset() {
        var openCount = 0
        val pendingCloses = mutableListOf<() -> Unit>()
        val reconciler = PreviewCameraSessionReconciler<String>(
            openSession = { key, gen ->
                openCount++
                "${key.facing}-$gen"
            },
            closeSessionAsync = { _, _, onClosed -> pendingCloses.add(onClosed) }
        )

        val frontInline = PreviewCameraKey(CameraFacing.FRONT, PreviewSurfaceTarget.INLINE)
        reconciler.reconcile(frontInline)
        reconciler.onSessionFailed(reconciler.generation, preemptedOrError = true)
        pendingCloses.removeAt(0).invoke()
        assertTrue(reconciler.isBlockedByError(frontInline))

        // Reconciling the same key again will NOT loop-reopen Camera2.
        reconciler.reconcile(frontInline)
        assertEquals(1, openCount)

        // Explicit retry clears the block.
        reconciler.clearError(frontInline)
        reconciler.reconcile(frontInline)
        assertEquals(2, openCount)
    }

    @Test
    fun awaitIdleDoesNotReopenEvenIfPendingKeyWasQueuedBeforeGate() {
        var openCount = 0
        val pendingCloses = mutableListOf<() -> Unit>()
        val reconciler = PreviewCameraSessionReconciler<String>(
            openSession = { key, gen ->
                openCount++
                "${key.facing}-$gen"
            },
            closeSessionAsync = { _, _, onClosed -> pendingCloses.add(onClosed) }
        )

        val frontInline = PreviewCameraKey(CameraFacing.FRONT, PreviewSurfaceTarget.INLINE)
        val backInline = PreviewCameraKey(CameraFacing.BACK, PreviewSurfaceTarget.INLINE)
        reconciler.reconcile(frontInline)
        reconciler.onSessionOpened(reconciler.generation)
        // Start lens switch so phase = CLOSING with pendingDesiredKey = backInline
        reconciler.reconcile(backInline)
        assertEquals(1, openCount)

        // Capture gate runs while CLOSING: must flush waiter and NOT reopen backInline.
        var gateFired = false
        reconciler.awaitIdle { gateFired = true }
        pendingCloses.removeAt(0).invoke()
        assertTrue(gateFired)
        assertEquals(1, openCount)
        assertNull(reconciler.pendingDesiredKey)
        assertEquals(PreviewCameraSessionReconciler.Phase.IDLE, reconciler.phase)
    }
}
