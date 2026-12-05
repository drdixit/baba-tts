package com.babatts.overlay.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Lightweight Camera2 session for the front or back camera ([facing]) backed by a single persistent [HandlerThread].
 *
 * Guarantees synchronized teardown ordering before GL `SurfaceTexture` release, handles async
 * errors without dropping filter-removal callbacks, avoids main-thread HAL blocking, and uses
 * dim-light-friendly AE FPS ranges (`[24, 30]` / `[15, 30]`).
 */
class PipCameraSession(
    private val context: Context,
    private val facing: CameraFacing,
    private val onOpened: (width: Int, height: Int, sensorOrientation: Int) -> Unit,
    private val onDisconnected: () -> Unit,
    private val onError: (String) -> Unit
) {

    data class CameraSpec(
        val cameraId: String,
        val size: CameraSizeOption,
        val sensorOrientation: Int,
        val fpsRange: Range<Int>?,
        val supportsContinuousVideoAf: Boolean
    )

    companion object {
        private const val TAG = "PipCameraSession"
        private const val OPEN_TIMEOUT_MS = 4_000L
        private const val DEFAULT_CLOSE_TIMEOUT_MS = 500L
        /** As long as an open may take, so a camera still opening is never left open under a new one. */
        private const val OPENING_CLOSE_TIMEOUT_MS = OPEN_TIMEOUT_MS + 500L
        private const val LATE_OPEN_GRACE_MS = 10_000L

        private val hardwareLock = Any()

        @Volatile
        private var pendingCloseLatch: CountDownLatch? = null

        fun awaitPendingClose(timeoutMs: Long = DEFAULT_CLOSE_TIMEOUT_MS) {
            val latch = pendingCloseLatch ?: return
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        }

        /** The first camera facing [facing] (on most phones the main one), or null. */
        fun querySpec(context: Context, facing: CameraFacing): CameraSpec? {
            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return null
            val lensFacing = if (facing == CameraFacing.FRONT) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            for (id in mgr.cameraIdList) {
                val chars = mgr.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) == lensFacing) {
                    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
                        ?: if (facing == CameraFacing.FRONT) 270 else 90
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val rawSizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                    val options = rawSizes.map { sz ->
                        val minDurNs = try {
                            map?.getOutputMinFrameDuration(SurfaceTexture::class.java, sz) ?: 0L
                        } catch (_: Exception) {
                            0L
                        }
                        CameraSizeOption(
                            width = sz.width,
                            height = sz.height,
                            fps30Supported = minDurNs <= 0L || minDurNs <= 34_000_000L
                        )
                    }
                    val chosen = CaptureConfig.selectCameraResolution(options)
                    val fpsRange = selectFpsRange(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
                    val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                    val supportsContinuousAf = afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
                    return CameraSpec(id, chosen, sensorOrientation, fpsRange, supportsContinuousAf)
                }
            }
            return null
        }

        private fun selectFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
            if (ranges.isNullOrEmpty()) return null
            val target = CaptureConfig.DEFAULT_CAMERA_FPS
            val capped30 = ranges.filter { it.upper == target && it.lower in 15..target }
            if (capped30.isNotEmpty()) {
                return capped30.minByOrNull { r ->
                    when {
                        r.lower in 20..24 -> 0
                        r.lower < 20 -> 1
                        else -> 2
                    }
                }
            }
            return ranges.filter { it.upper >= target && it.lower <= target }
                .minByOrNull { it.upper * 100 - it.lower }
                ?: ranges.maxByOrNull { it.upper }
        }
    }

    private val thread = HandlerThread("BabaPipCamera").apply { start() }
    val handler: Handler = Handler(thread.looper)
    private val timeoutHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val closeLatch = CountDownLatch(1)

    @Volatile
    private var isClosed = false

    @Volatile
    private var startPosted = false

    @Volatile
    private var openingInFlight = false

    /** close() was called on the device and onClosed() hasn't arrived yet. */
    @Volatile
    private var deviceClosing = false

    @Volatile
    private var sessionConfigured = false

    @Volatile
    private var cameraDevice: CameraDevice? = null

    @Volatile
    private var captureSession: CameraCaptureSession? = null

    private var targetSurface: Surface? = null
    private var closeFinished = false
    private var onClosedCallback: (() -> Unit)? = null

    private val openTimeoutRunnable: Runnable = Runnable {
        val shouldNotify = synchronized(stateLock) {
            if (isClosed || sessionConfigured) {
                false
            } else {
                isClosed = true
                true
            }
        }
        if (shouldNotify) {
            Log.w(TAG, "Camera open timed out after ${OPEN_TIMEOUT_MS}ms")
            if (!handler.post { performCloseInternal() }) {
                releaseSurfaceAndFinishClose()
            }
            onError("Camera open timed out")
        }
    }

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture) {
        if (isClosed) return
        startPosted = true

        if (!handler.post { startOnCameraThread(surfaceTexture) }) {
            closeAndSignalError("Camera thread unavailable")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startOnCameraThread(surfaceTexture: SurfaceTexture) {
        if (isClosed) {
            releaseSurfaceAndFinishClose()
            return
        }
        awaitPendingClose(OPENING_CLOSE_TIMEOUT_MS)
        val shouldStart = synchronized(stateLock) {
            if (isClosed) {
                false
            } else {
                timeoutHandler.postDelayed(openTimeoutRunnable, OPEN_TIMEOUT_MS)
                true
            }
        }
        if (!shouldStart) {
            releaseSurfaceAndFinishClose()
            return
        }

        val foundSpec = try {
            querySpec(context, facing)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to query camera spec", e)
            null
        }
        if (isClosed) {
            releaseSurfaceAndFinishClose()
            return
        }
        if (foundSpec == null) {
            closeAndSignalError("No ${facing.prefValue} camera found")
            return
        }

        try {
            surfaceTexture.setDefaultBufferSize(foundSpec.size.width, foundSpec.size.height)
            val surf = Surface(surfaceTexture)
            targetSurface = surf

            val mgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (mgr == null) {
                closeAndSignalError("CameraManager unavailable")
                return
            }

            synchronized(hardwareLock) {
                pendingCloseLatch = closeLatch
            }
            openingInFlight = true

            mgr.openCamera(foundSpec.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openingInFlight = false
                    if (isClosed) {
                        closeDeviceSafely(camera)
                        return
                    }
                    cameraDevice = camera
                    createSession(camera, surf, foundSpec)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    openingInFlight = false
                    if (cameraDevice === camera) cameraDevice = null
                    closeDeviceSafely(camera)
                    val shouldNotify: Boolean
                    synchronized(stateLock) {
                        shouldNotify = !isClosed
                        isClosed = true
                    }
                    timeoutHandler.removeCallbacks(openTimeoutRunnable)
                    if (shouldNotify) {
                        onDisconnected()
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    openingInFlight = false
                    if (cameraDevice === camera) cameraDevice = null
                    closeDeviceSafely(camera)
                    closeAndSignalError("Camera device error ($error)")
                }

                override fun onClosed(camera: CameraDevice) {
                    openingInFlight = false
                    deviceClosing = false
                    releaseSurfaceAndFinishClose()
                }
            }, handler)
        } catch (e: Exception) {
            openingInFlight = false
            Log.w(TAG, "Unable to open ${facing.prefValue} camera", e)
            closeAndSignalError(e.message ?: "Camera open error")
        }
    }

    private fun createSession(device: CameraDevice, surf: Surface, activeSpec: CameraSpec) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val closedBeforeConfig = synchronized(stateLock) {
                    if (isClosed) {
                        true
                    } else {
                        captureSession = session
                        sessionConfigured = true
                        false
                    }
                }
                if (closedBeforeConfig) {
                    try {
                        session.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                timeoutHandler.removeCallbacks(openTimeoutRunnable)
                try {
                    val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surf)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        if (activeSpec.supportsContinuousVideoAf) {
                            set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                            )
                        }
                        activeSpec.fpsRange?.let { range ->
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                        }
                    }
                    session.setRepeatingRequest(reqBuilder.build(), null, handler)
                    onOpened(activeSpec.size.width, activeSpec.size.height, activeSpec.sensorOrientation)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to start repeating ${facing.prefValue} camera request", e)
                    closeAndSignalError(e.message ?: "Camera repeating request failed")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                closeAndSignalError("Camera session configuration failed")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val executor = Executor { command -> handler.post(command) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surf)),
                    executor,
                    stateCallback
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(surf), stateCallback, handler)
            }
        } catch (e: Exception) {
            closeAndSignalError(e.message ?: "Unable to create camera session")
        }
    }

    fun closeAsync(onClosedComplete: (() -> Unit)? = null) {
        val alreadyDone: Boolean
        synchronized(stateLock) {
            isClosed = true
            alreadyDone = closeFinished
            if (!alreadyDone) {
                onClosedCallback = onClosedComplete
            }
        }
        timeoutHandler.removeCallbacks(openTimeoutRunnable)
        if (alreadyDone) {
            onClosedComplete?.invoke()
            return
        }
        if (!handler.post { performCloseInternal() }) {
            releaseSurfaceAndFinishClose()
        }
    }

    fun closeAndWait(timeoutMs: Long = DEFAULT_CLOSE_TIMEOUT_MS): Boolean {
        val alreadyDone: Boolean
        synchronized(stateLock) {
            isClosed = true
            alreadyDone = closeFinished
        }
        timeoutHandler.removeCallbacks(openTimeoutRunnable)
        if (alreadyDone) {
            return true
        }
        if (!startPosted && cameraDevice == null && captureSession == null) {
            if (!handler.post { releaseSurfaceAndFinishClose() }) {
                releaseSurfaceAndFinishClose()
                return true
            }
            return try {
                closeLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                closeLatch.count == 0L
            }
        }
        if (handler.post { performCloseInternal() }) {
            return try {
                closeLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                closeLatch.count == 0L
            }
        }
        releaseSurfaceAndFinishClose()
        return true
    }

    private fun performCloseInternal() {
        val sess = captureSession
        captureSession = null
        if (sess != null) {
            try {
                sess.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                sess.close()
            } catch (_: Exception) {
            }
        }
        val dev = cameraDevice
        cameraDevice = null
        if (dev != null) {
            closeDeviceSafely(dev)
            // Bounded, in case the HAL never reports onClosed(); harmless once it has.
            handler.postDelayed({ releaseSurfaceAndFinishClose() }, OPENING_CLOSE_TIMEOUT_MS)
        } else if (openingInFlight || deviceClosing) {
            // Leave looper alive so onOpened()/onError()/onClosed() can receive & close the HAL
            // handle cleanly (an error path may already have called close()), with a bounded
            // fallback in case the HAL never fires a callback.
            handler.postDelayed({ releaseSurfaceAndFinishClose() }, OPENING_CLOSE_TIMEOUT_MS)
        } else {
            releaseSurfaceAndFinishClose()
        }
    }

    private fun closeDeviceSafely(device: CameraDevice) {
        // Closed only once onClosed() arrives; until then a new camera must not open.
        deviceClosing = true
        try {
            device.close()
        } catch (_: Exception) {
            deviceClosing = false
            releaseSurfaceAndFinishClose()
        }
    }

    private fun releaseSurfaceAndFinishClose() {
        val callback: (() -> Unit)?
        synchronized(stateLock) {
            if (closeFinished) return
            closeFinished = true
            callback = onClosedCallback
            onClosedCallback = null
        }
        try {
            targetSurface?.release()
        } catch (_: Exception) {
        }
        targetSurface = null
        closeLatch.countDown()
        synchronized(hardwareLock) {
            if (pendingCloseLatch === closeLatch) {
                pendingCloseLatch = null
            }
        }
        callback?.invoke()
        if (openingInFlight) {
            // A slow HAL may still deliver onOpened(); keep the looper so that callback can close
            // the device instead of leaking it, then stop the thread.
            handler.postDelayed({ thread.quitSafely() }, LATE_OPEN_GRACE_MS)
        } else {
            thread.quitSafely()
        }
    }

    private fun closeAndSignalError(message: String) {
        val shouldNotify: Boolean
        synchronized(stateLock) {
            shouldNotify = !isClosed
            isClosed = true
        }
        timeoutHandler.removeCallbacks(openTimeoutRunnable)
        if (!handler.post { performCloseInternal() }) {
            releaseSurfaceAndFinishClose()
        }
        if (shouldNotify) {
            onError(message)
        }
    }
}
