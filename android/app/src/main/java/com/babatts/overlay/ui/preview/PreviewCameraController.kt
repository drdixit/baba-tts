package com.babatts.overlay.ui.preview

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import com.babatts.overlay.capture.CameraFacing
import com.babatts.overlay.capture.PipCameraSession
import java.util.IdentityHashMap

/**
 * Owns the single preview [PipCameraSession], coordinates safe handoff between inline and
 * fullscreen [TextureView] targets, tracks display rotation (including 180° flips), and guarantees
 * the Camera2 device is closed before [ScreenCaptureService] opens its live stream camera.
 */
class PreviewCameraController(
    context: Context,
    private val onVisualStateChanged: () -> Unit
) {
    enum class LiveFeedState {
        HIDDEN,
        CONNECTING,
        STREAMING,
        PREEMPTED
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val displayManager = appContext.getSystemService(DisplayManager::class.java)

    private var inlineTextureView: TextureView? = null
    private var fullscreenTextureView: TextureView? = null
    private var lastAppliedState: PreviewCameraState = PreviewCameraState.Paused
    private var lastDesiredKey: PreviewCameraKey? = null
    private var lastMirror: Boolean = true
    private var lastFacing: CameraFacing = CameraFacing.FRONT

    private var bufferWidth: Int = 640
    private var bufferHeight: Int = 480
    private var sensorOrientation: Int = 270
    private var hasFirstFrame: Boolean = false

    private val sessionSurfaces = IdentityHashMap<PipCameraSession, SurfaceTexture>()
    private var closingSurface: SurfaceTexture? = null
    private val destroyedWhileClosing = IdentityHashMap<SurfaceTexture, Boolean>()

    private var displayListenerRegistered = false
    private var delayedOpenRunnable: Runnable? = null
    private var released = false

    private val reconciler = PreviewCameraSessionReconciler<PipCameraSession>(
        openSession = { key, gen -> openHardwareSession(key, gen) },
        closeSessionAsync = { session, _, onClosed -> closeHardwareSession(session, onClosed) }
    )

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                applyActiveTransform()
            }
        }
    }

    fun attachTextureViews(inlineView: TextureView, fullscreenView: TextureView?) {
        bindSurfaceListener(inlineView, PreviewSurfaceTarget.INLINE)
        inlineTextureView = inlineView
        if (fullscreenView != null) {
            bindSurfaceListener(fullscreenView, PreviewSurfaceTarget.FULLSCREEN)
        }
        fullscreenTextureView = fullscreenView
    }

    fun detachFullscreenTextureView() {
        val fs = fullscreenTextureView
        fullscreenTextureView = null
        // Keep surfaceTextureListener attached if a Camera2 session still owns this SurfaceTexture so
        // onSurfaceTextureDestroyed defers SurfaceTexture.release() until HAL close completes.
        if (fs != null &&
            reconciler.activeSession?.let { sessionSurfaces[it] === fs.surfaceTexture } != true &&
            closingSurface !== fs.surfaceTexture
        ) {
            fs.surfaceTextureListener = null
        }
    }

    fun registerDisplayListener() {
        if (displayListenerRegistered) return
        displayManager?.registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
    }

    fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        displayManager?.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    fun retryError(state: PreviewCameraState, mirror: Boolean) {
        reconciler.clearError()
        reconcile(state, mirror, forceImmediate = true)
        onVisualStateChanged()
    }

    fun reconcile(
        state: PreviewCameraState,
        mirror: Boolean,
        forceImmediate: Boolean = false
    ) {
        if (released) return
        val previousState = lastAppliedState
        lastAppliedState = state
        lastMirror = mirror
        if (state is PreviewCameraState.Run) {
            lastFacing = state.facing
        }

        val target = if (fullscreenTextureView != null) {
            PreviewSurfaceTarget.FULLSCREEN
        } else {
            PreviewSurfaceTarget.INLINE
        }
        val targetView = textureViewFor(target)
        val surfaceReady = targetView?.isAvailable == true && targetView.surfaceTexture != null
        val desired = PreviewCameraPolicy.desiredKey(state, target, surfaceReady)

        if (desired == null) {
            cancelPendingOpen()
            lastDesiredKey = null
            val hadSessionOrClosing = reconciler.activeKey != null ||
                reconciler.phase == PreviewCameraSessionReconciler.Phase.CLOSING
            reconciler.reconcile(null)
            if (hadSessionOrClosing) {
                hasFirstFrame = false
                onVisualStateChanged()
            }
            return
        }

        if (desired == reconciler.activeKey &&
            (reconciler.phase == PreviewCameraSessionReconciler.Phase.OPEN ||
                reconciler.phase == PreviewCameraSessionReconciler.Phase.OPENING)
        ) {
            lastDesiredKey = desired
            applyActiveTransform()
            return
        }

        if (reconciler.isBlockedByError(desired)) {
            return
        }

        // Immediate close when switching facing/target, then delayed open avoids Camera2 HAL races.
        if (desired != lastDesiredKey || forceImmediate) {
            lastDesiredKey = desired
            cancelPendingOpen()
            val delayMs = when {
                forceImmediate -> 0L
                previousState is PreviewCameraState.InStream ||
                    previousState is PreviewCameraState.CaptureLaunching -> 400L
                else -> 250L
            }
            if (delayMs == 0L) {
                reconciler.reconcile(desired)
                if (reconciler.phase == PreviewCameraSessionReconciler.Phase.IDLE && reconciler.activeKey == null) {
                    lastDesiredKey = null
                }
            } else {
                // Close any mismatched running session at once so HAL settles during the cooldown.
                if (reconciler.activeKey != null && reconciler.activeKey != desired) {
                    hasFirstFrame = false
                    reconciler.reconcile(null)
                }
                val openTask = Runnable {
                    delayedOpenRunnable = null
                    if (released) return@Runnable
                    val currentView = textureViewFor(target)
                    val stillReady = currentView?.isAvailable == true && currentView.surfaceTexture != null
                    val latestDesired = PreviewCameraPolicy.desiredKey(lastAppliedState, target, stillReady)
                    if (latestDesired == desired) {
                        reconciler.reconcile(desired)
                        if (reconciler.phase == PreviewCameraSessionReconciler.Phase.IDLE && reconciler.activeKey == null) {
                            lastDesiredKey = null
                        }
                        onVisualStateChanged()
                    }
                }
                delayedOpenRunnable = openTask
                mainHandler.postDelayed(openTask, delayMs)
            }
        }
    }

    fun feedStateFor(target: PreviewSurfaceTarget, policyState: PreviewCameraState): LiveFeedState {
        if (policyState !is PreviewCameraState.Run) return LiveFeedState.HIDDEN
        val key = PreviewCameraKey(policyState.facing, target)
        if (reconciler.isBlockedByError(key)) return LiveFeedState.PREEMPTED
        return if (reconciler.activeKey == key &&
            reconciler.phase == PreviewCameraSessionReconciler.Phase.OPEN &&
            hasFirstFrame
        ) {
            LiveFeedState.STREAMING
        } else {
            LiveFeedState.CONNECTING
        }
    }

    /** Hard gate called right before launching ScreenCaptureService so preview never races capture HAL. */
    fun awaitCameraReleased(then: () -> Unit) {
        cancelPendingOpen()
        lastDesiredKey = null
        hasFirstFrame = false
        reconciler.awaitIdle {
            onVisualStateChanged()
            then()
        }
    }

    fun releaseImmediately() {
        released = true
        cancelPendingOpen()
        lastDesiredKey = null
        hasFirstFrame = false
        unregisterDisplayListener()
        val inline = inlineTextureView
        val full = fullscreenTextureView
        inlineTextureView = null
        fullscreenTextureView = null
        reconciler.awaitIdle {
            if (inline?.surfaceTextureListener != null) inline.surfaceTextureListener = null
            if (full?.surfaceTextureListener != null) full.surfaceTextureListener = null
        }
    }

    fun applyActiveTransform() {
        val key = reconciler.activeKey ?: return
        val view = textureViewFor(key.target) ?: return
        if (!view.isAvailable || view.width <= 0 || view.height <= 0) return
        val displayRot = currentDisplayRotationDegrees()
        val transformSpec = CompositionMath.cameraTextureTransform(
            viewW = view.width,
            viewH = view.height,
            bufferW = bufferWidth,
            bufferH = bufferHeight,
            sensorOrientation = sensorOrientation,
            displayRotation = displayRot,
            frontFacing = key.facing == CameraFacing.FRONT,
            mirrorSelfie = lastMirror
        )
        val cx = view.width * 0.5f
        val cy = view.height * 0.5f
        val matrix = Matrix().apply {
            setScale(transformSpec.scaleX, transformSpec.scaleY, cx, cy)
            if (transformSpec.rotationDeg != 0) {
                postRotate(transformSpec.rotationDeg.toFloat(), cx, cy)
            }
            if (transformSpec.mirrorX) {
                postScale(-1f, 1f, cx, cy)
            }
        }
        view.setTransform(matrix)
    }

    private fun textureViewFor(target: PreviewSurfaceTarget): TextureView? = when (target) {
        PreviewSurfaceTarget.INLINE -> inlineTextureView
        PreviewSurfaceTarget.FULLSCREEN -> fullscreenTextureView
    }

    private fun bindSurfaceListener(view: TextureView, target: PreviewSurfaceTarget) {
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (!released &&
                    ((target == PreviewSurfaceTarget.FULLSCREEN && view === fullscreenTextureView) ||
                        (target == PreviewSurfaceTarget.INLINE && view === inlineTextureView))
                ) {
                    reconcile(lastAppliedState, lastMirror, forceImmediate = false)
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                if (reconciler.activeKey?.target == target) {
                    applyActiveTransform()
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                val activeOwned = reconciler.activeSession?.let { sessionSurfaces[it] === surface } == true
                val closingOwned = closingSurface === surface
                if (activeOwned || closingOwned) {
                    destroyedWhileClosing[surface] = true
                    hasFirstFrame = false
                    if (reconciler.activeKey?.target == target) {
                        lastDesiredKey = null
                        cancelPendingOpen()
                        reconciler.reconcile(null)
                    }
                    // Defer SurfaceTexture.release() until Camera2 HAL close completes.
                    return false
                }
                if (lastDesiredKey?.target == target) {
                    lastDesiredKey = null
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                val activeSession = reconciler.activeSession ?: return
                if (sessionSurfaces[activeSession] === surface && !hasFirstFrame) {
                    hasFirstFrame = true
                    applyActiveTransform()
                    onVisualStateChanged()
                }
            }
        }
    }

    private fun openHardwareSession(key: PreviewCameraKey, openGen: Long): PipCameraSession? {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val view = textureViewFor(key.target) ?: return null
        val surfaceTexture = view.surfaceTexture ?: return null
        if (!view.isAvailable) return null

        hasFirstFrame = false
        val session = PipCameraSession(
            context = appContext,
            facing = key.facing,
            onOpened = { bufW, bufH, sensorDeg ->
                mainHandler.post {
                    if (reconciler.generation == openGen) {
                        bufferWidth = bufW
                        bufferHeight = bufH
                        sensorOrientation = sensorDeg
                        reconciler.onSessionOpened(openGen)
                        applyActiveTransform()
                        onVisualStateChanged()
                    }
                }
            },
            onDisconnected = {
                mainHandler.post {
                    if (reconciler.generation == openGen) {
                        hasFirstFrame = false
                        reconciler.onSessionFailed(openGen, preemptedOrError = true)
                        onVisualStateChanged()
                    }
                }
            },
            onError = { _ ->
                mainHandler.post {
                    if (reconciler.generation == openGen) {
                        hasFirstFrame = false
                        reconciler.onSessionFailed(openGen, preemptedOrError = true)
                        onVisualStateChanged()
                    }
                }
            }
        )
        sessionSurfaces[session] = surfaceTexture
        session.start(surfaceTexture)
        return session
    }

    private fun closeHardwareSession(session: PipCameraSession, onClosed: () -> Unit) {
        hasFirstFrame = false
        val st = sessionSurfaces.remove(session)
        if (st != null) {
            closingSurface = st
        }
        session.closeAsync {
            mainHandler.post {
                if (st != null) {
                    if (closingSurface === st) closingSurface = null
                    if (destroyedWhileClosing.remove(st) == true) {
                        try {
                            st.release()
                        } catch (_: Exception) {
                        }
                    }
                }
                onClosed()
            }
        }
    }

    private fun cancelPendingOpen() {
        delayedOpenRunnable?.let { mainHandler.removeCallbacks(it) }
        delayedOpenRunnable = null
    }

    private fun currentDisplayRotationDegrees(): Int {
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return 0
        return when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}
