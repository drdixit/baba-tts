package com.babatts.overlay.ui.preview

import com.babatts.overlay.capture.CameraFacing

/** Authoritative Camera2 ownership decision for the in-app stream preview. */
sealed interface PreviewCameraState {
    data class Run(val facing: CameraFacing) : PreviewCameraState
    data object CameraOff : PreviewCameraState
    data object NoHardware : PreviewCameraState
    data object Unsupported : PreviewCameraState
    data object NeedsPermission : PreviewCameraState
    data object CaptureLaunching : PreviewCameraState
    data object InStream : PreviewCameraState
    data object Paused : PreviewCameraState
}

enum class PreviewSurfaceTarget {
    INLINE,
    FULLSCREEN
}

data class PreviewCameraKey(
    val facing: CameraFacing,
    val target: PreviewSurfaceTarget
)

/**
 * Pure policy determining whether the preview may hold a Camera2 session.
 * [ScreenCaptureService] ownership ([InStream] / [CaptureLaunching]) always wins over fullscreen or UI flags.
 */
object PreviewCameraPolicy {
    fun decide(inputs: PreviewInputs): PreviewCameraState {
        if (!inputs.apiSupported) return PreviewCameraState.Unsupported
        if (!inputs.cameraHardware) return PreviewCameraState.NoHardware
        if (!inputs.cameraSwitchOn) return PreviewCameraState.CameraOff
        if (inputs.serviceRunning || inputs.status.state.isActive) return PreviewCameraState.InStream
        if (inputs.captureLaunchInFlight) return PreviewCameraState.CaptureLaunching
        if (!inputs.cameraPermission) return PreviewCameraState.NeedsPermission
        val visibleTarget = inputs.fullscreenOpen ||
            (inputs.tabGoLiveActive && !inputs.inlineCollapsed && inputs.inlineVisibleEnough)
        if (!inputs.lifecycleStarted || !visibleTarget) return PreviewCameraState.Paused
        return PreviewCameraState.Run(inputs.facing)
    }

    fun desiredKey(
        state: PreviewCameraState,
        target: PreviewSurfaceTarget,
        surfaceAvailable: Boolean
    ): PreviewCameraKey? {
        if (!surfaceAvailable) return null
        val runState = state as? PreviewCameraState.Run ?: return null
        return PreviewCameraKey(facing = runState.facing, target = target)
    }
}

/**
 * Pure key-diffing state machine backing `PreviewCameraController`, tested directly on JVM without
 * Camera2 or SurfaceTexture dependencies so open/close/reopen ordering and no-blink invariants are proven.
 */
class PreviewCameraSessionReconciler<S : Any>(
    private val openSession: (key: PreviewCameraKey, generation: Long) -> S?,
    private val closeSessionAsync: (session: S, generation: Long, onClosed: () -> Unit) -> Unit
) {
    enum class Phase { IDLE, OPENING, OPEN, CLOSING }

    var phase: Phase = Phase.IDLE
        private set
    var activeKey: PreviewCameraKey? = null
        private set
    var activeSession: S? = null
        private set
    var generation: Long = 0L
        private set
    var pendingDesiredKey: PreviewCameraKey? = null
        private set

    private var failedKey: PreviewCameraKey? = null
    private var closingGeneration: Long = -1L
    private val closeWaiters = mutableListOf<() -> Unit>()

    fun isBlockedByError(desired: PreviewCameraKey?): Boolean =
        desired != null && desired == failedKey

    fun clearError(key: PreviewCameraKey? = null) {
        if (key == null || failedKey == key) {
            failedKey = null
        }
    }

    /**
     * Reconciles current session against [desired]. Changing non-key visual fields never reaches this
     * class; changing facing or target while open closes first and opens only after `onClosed`.
     */
    fun reconcile(desired: PreviewCameraKey?) {
        if (failedKey != null && desired != failedKey) {
            failedKey = null
        }
        val effectiveDesired = if (desired != null && desired == failedKey) null else desired
        pendingDesiredKey = effectiveDesired

        if (effectiveDesired == activeKey && (phase == Phase.OPENING || phase == Phase.OPEN)) {
            return
        }

        val currentSession = activeSession
        if (currentSession != null && (phase == Phase.OPENING || phase == Phase.OPEN)) {
            phase = Phase.CLOSING
            val closingGen = generation
            closingGeneration = closingGen
            generation++
            closeSessionAsync(currentSession, closingGen) {
                onCloseFinished(closingGen)
            }
            return
        }

        if (phase == Phase.CLOSING) {
            // Close already in progress; onCloseFinished will evaluate latest pendingDesiredKey.
            return
        }

        if (effectiveDesired != null) {
            startOpen(effectiveDesired)
        }
    }

    fun onSessionOpened(sessionGeneration: Long) {
        if (sessionGeneration == generation && phase == Phase.OPENING) {
            phase = Phase.OPEN
        }
    }

    fun onSessionFailed(sessionGeneration: Long, preemptedOrError: Boolean) {
        if (sessionGeneration != generation) return
        val erroredKey = activeKey
        if (preemptedOrError && erroredKey != null) {
            failedKey = erroredKey
        }
        val currentSession = activeSession
        if (currentSession != null && phase != Phase.CLOSING) {
            phase = Phase.CLOSING
            val closingGen = generation
            closingGeneration = closingGen
            generation++
            pendingDesiredKey = null
            closeSessionAsync(currentSession, closingGen) {
                onCloseFinished(closingGen)
            }
        } else if (phase != Phase.CLOSING) {
            resetToIdleAndFlushWaiters()
        }
    }

    fun awaitIdle(then: () -> Unit) {
        pendingDesiredKey = null
        val currentSession = activeSession
        if (currentSession != null && (phase == Phase.OPENING || phase == Phase.OPEN)) {
            phase = Phase.CLOSING
            val closingGen = generation
            closingGeneration = closingGen
            generation++
            closeWaiters.add(then)
            closeSessionAsync(currentSession, closingGen) {
                onCloseFinished(closingGen)
            }
            return
        }
        if (phase == Phase.CLOSING) {
            closeWaiters.add(then)
            return
        }
        then()
    }

    private fun startOpen(key: PreviewCameraKey) {
        generation++
        val openGen = generation
        activeKey = key
        phase = Phase.OPENING
        val created = openSession(key, openGen)
        if (created == null) {
            if (generation == openGen) {
                activeKey = null
                activeSession = null
                phase = Phase.IDLE
            }
            return
        }
        if (generation == openGen && phase == Phase.OPENING) {
            activeSession = created
        } else {
            // Closed synchronously inside openSession callback edge case.
            closeSessionAsync(created, openGen) {}
        }
    }

    private fun onCloseFinished(closedSessionGen: Long) {
        if (phase != Phase.CLOSING || closedSessionGen != closingGeneration) return
        closingGeneration = -1L
        val hadWaiters = closeWaiters.isNotEmpty()
        resetToIdleAndFlushWaiters()
        if (hadWaiters) {
            pendingDesiredKey = null
            return
        }
        val next = pendingDesiredKey
        if (next != null && next != failedKey) {
            startOpen(next)
        }
    }

    private fun resetToIdleAndFlushWaiters() {
        activeSession = null
        activeKey = null
        phase = Phase.IDLE
        if (closeWaiters.isNotEmpty()) {
            val waiters = closeWaiters.toList()
            closeWaiters.clear()
            for (waiter in waiters) waiter()
        }
    }
}
