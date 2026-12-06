package com.babatts.overlay.capture

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.pedro.encoder.input.gl.render.RenderMode
import com.pedro.encoder.input.gl.render.filters.BaseFilterRender
import com.pedro.encoder.utils.gl.GlUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor

/**
 * High-performance in-place OpenGL front-camera PiP compositor inside
 * [com.pedro.library.generic.GenericStream].
 *
 * Architectural optimizations:
 * - Overrides [initFBOLink], [getTexId], and [draw] to blend directly into [previousTexId]
 *   within a hardware `GL_SCISSOR_TEST` PiP region — eliminating full-screen shader passes (~94%
 *   fragment reduction at 1080p) and eliminating per-filter 1080p color+depth FBO allocations (~12.4 MB).
 * - Uses `highp` precision when supported to eliminate fp16 SDF edge/border quantization at 1080p.
 * - Uses `cameraDisplayCompensationDegrees` (not `sensor + display`) + inverted mirror check because
 *   Android `camera_service` already bakes sensor rotation (and, for the front camera only, a mirror flip)
 *   into `SurfaceTexture.getTransformMatrix()`.
 * - Runs a 4-tap sub-pixel box sample inside the PiP to reduce 2.4x-3.0x downscale shimmer.
 * - Registers `SurfaceTexture.OnFrameAvailableListener` on [surfaceHandler] (zero main-Looper wakeups).
 */
class CameraPipFilterRender(
    private val surfaceHandler: Handler,
    private val onSurfaceReady: (surfaceTexture: SurfaceTexture) -> Unit,
    private val onGlError: (Exception) -> Unit
) : BaseFilterRender() {

    private data class PipRenderState(
        val cameraEnabled: Boolean = true,
        val mirrorSelfie: Boolean = CaptureConfig.DEFAULT_CAMERA_MIRROR,
        /** The camera service mirrors only the front camera's picture. */
        val frontFacing: Boolean = true,
        val cameraBufferWidth: Int = 640,
        val cameraBufferHeight: Int = 480,
        val sensorOrientationDeg: Int = 270,
        val displayRotationDeg: Int = 0,
        val pipRect: CameraPipRect = CaptureConfig.computeCameraPipRect(
            720,
            1280,
            CaptureConfig.DEFAULT_CAMERA_SIZE,
            CaptureConfig.DEFAULT_CAMERA_POS_X,
            CaptureConfig.DEFAULT_CAMERA_POS_Y
        )
    )

    companion object {
        private const val TAG = "CameraPipFilterRender"
        private const val FLOAT_SIZE_BYTES = 4
        private const val STRIDE_BYTES = 5 * FLOAT_SIZE_BYTES

        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f, 0f,
            1f, -1f, 0f, 1f, 0f,
            -1f, 1f, 0f, 0f, 1f,
            1f, 1f, 0f, 1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif

            uniform samplerExternalOES uCameraSampler;
            uniform mat4 uCameraStMatrix;
            uniform vec2 uBoxMin;
            uniform vec2 uBoxInvSpan;
            uniform vec2 uBoxCenterPx;
            uniform vec2 uBoxHalfSizeMinusR;
            uniform vec2 uFrameSize;
            uniform vec2 uCropScale;
            uniform vec2 uSubTexelStep;
            uniform float uCornerRadiusPx;
            uniform float uBorderPx;
            uniform float uInvertMirrorX;
            uniform float uRotationSteps;

            varying vec2 vTextureCoord;

            vec2 rotateUv(vec2 c, float steps) {
                if (steps < 0.5) {
                    return c;
                } else if (steps < 1.5) {
                    return vec2(c.y, -c.x);
                } else if (steps < 2.5) {
                    return vec2(-c.x, -c.y);
                } else {
                    return vec2(-c.y, c.x);
                }
            }

            vec3 sampleCam(vec2 uv) {
                vec2 c = uv - 0.5;
                if (uInvertMirrorX > 0.5) {
                    c.x = -c.x;
                }
                c *= uCropScale;
                vec2 rotated = rotateUv(c, uRotationSteps);
                vec2 bufUv = clamp(rotated + 0.5, vec2(0.002), vec2(0.998));
                vec2 glCamUv = vec2(bufUv.x, 1.0 - bufUv.y);
                vec2 camTexCoord = (uCameraStMatrix * vec4(glCamUv, 0.0, 1.0)).xy;
                return texture2D(uCameraSampler, camTexCoord).rgb;
            }

            void main() {
                vec2 screenUv = vec2(vTextureCoord.x, 1.0 - vTextureCoord.y);
                vec2 pPx = screenUv * uFrameSize - uBoxCenterPx;
                vec2 q = abs(pPx) - uBoxHalfSizeMinusR;
                float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - uCornerRadiusPx;

                float outerAlpha = 1.0 - smoothstep(-1.0, 1.0, dist);
                if (outerAlpha <= 0.001) {
                    discard;
                }

                vec2 localUv = clamp((screenUv - uBoxMin) * uBoxInvSpan, 0.0, 1.0);
                // 4-tap rotated-grid box filter prevents minification shimmer on 2.4x-3.0x downscale
                vec3 camRgb = 0.25 * (
                    sampleCam(localUv + vec2(-uSubTexelStep.x, -uSubTexelStep.y)) +
                    sampleCam(localUv + vec2( uSubTexelStep.x, -uSubTexelStep.y)) +
                    sampleCam(localUv + vec2(-uSubTexelStep.x,  uSubTexelStep.y)) +
                    sampleCam(localUv + vec2( uSubTexelStep.x,  uSubTexelStep.y))
                );

                float borderMask = smoothstep(-uBorderPx - 1.0, -uBorderPx + 1.0, dist);
                vec3 borderColor = vec3(0.0, 0.635, 0.91);
                vec3 pipRgb = mix(camRgb, borderColor, borderMask * 0.88);
                gl_FragColor = vec4(pipRgb, outerAlpha);
            }
        """
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val camTexIds = intArrayOf(-1)
    private val inPlaceFboIds = intArrayOf(-1)
    private val cameraStMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val frameAvailable = AtomicBoolean(false)

    private var program = -1
    private var aPositionHandle = -1
    private var aTextureHandle = -1
    private var uMVPMatrixHandle = -1
    private var uSTMatrixHandle = -1
    private var uCameraSamplerHandle = -1
    private var uCameraStMatrixHandle = -1
    private var uBoxMinHandle = -1
    private var uBoxInvSpanHandle = -1
    private var uBoxCenterPxHandle = -1
    private var uBoxHalfSizeMinusRHandle = -1
    private var uFrameSizeHandle = -1
    private var uCropScaleHandle = -1
    private var uSubTexelStepHandle = -1
    private var uCornerRadiusPxHandle = -1
    private var uBorderPxHandle = -1
    private var uInvertMirrorXHandle = -1
    private var uRotationStepsHandle = -1

    private var surfaceTexture: SurfaceTexture? = null
    private var attachedTexId = -1

    @Volatile
    private var hasCameraFrame = false

    @Volatile
    var lastFrameElapsedMs: Long = 0L
        private set

    @Volatile
    private var glFailed = false

    @Volatile
    private var renderState = PipRenderState()

    // GL-thread caches for derived uniforms & scissor rectangle
    private var cachedState: PipRenderState? = null
    private var cachedFrameW = -1
    private var cachedFrameH = -1
    private var boxMinX = 0f
    private var boxMinY = 0f
    private var boxInvSpanX = 1f
    private var boxInvSpanY = 1f
    private var boxCenterPxX = 0f
    private var boxCenterPxY = 0f
    private var halfSizeMinusRX = 0f
    private var halfSizeMinusRY = 0f
    private var cornerRadiusPx = 0f
    private var borderPx = 2f
    private var cropScaleX = 1f
    private var cropScaleY = 1f
    private var subTexelStepX = 0.001f
    private var subTexelStepY = 0.001f
    private var rotationSteps = 0f
    private var scissorX = 0
    private var scissorY = 0
    private var scissorW = 1
    private var scissorH = 1

    init {
        renderMode = RenderMode.OUTPUT
        squareVertex = ByteBuffer.allocateDirect(QUAD_VERTICES.size * FLOAT_SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }
        Matrix.setIdentityM(MVPMatrix, 0)
        Matrix.setIdentityM(STMatrix, 0)
    }

    fun setCameraBufferInfo(width: Int, height: Int, sensorOrientation: Int) {
        val current = renderState
        renderState = current.copy(
            cameraBufferWidth = width.coerceAtLeast(1),
            cameraBufferHeight = height.coerceAtLeast(1),
            sensorOrientationDeg = sensorOrientation
        )
    }

    fun setDisplayRotationDegrees(degrees: Int) {
        val current = renderState
        if (current.displayRotationDeg != degrees) {
            renderState = current.copy(displayRotationDeg = degrees)
        }
    }

    fun setFrontFacing(front: Boolean) {
        val current = renderState
        if (current.frontFacing != front) {
            renderState = current.copy(frontFacing = front)
        }
    }

    fun setMirrorHorizontal(mirror: Boolean) {
        val current = renderState
        if (current.mirrorSelfie != mirror) {
            renderState = current.copy(mirrorSelfie = mirror)
        }
    }

    fun setCameraEnabled(enabled: Boolean) {
        val current = renderState
        if (current.cameraEnabled != enabled) {
            renderState = current.copy(cameraEnabled = enabled)
        }
        if (!enabled) {
            hasCameraFrame = false
        }
    }

    fun setPipRect(rect: CameraPipRect) {
        val current = renderState
        if (current.pipRect != rect) {
            renderState = current.copy(pipRect = rect)
        }
    }

    fun isReceivingFrames(): Boolean = hasCameraFrame

    override fun initFBOLink() {
        try {
            attachedTexId = -1
            GLES20.glGenFramebuffers(inPlaceFboIds.size, inPlaceFboIds, 0)
            GlUtil.checkGlError("initInPlaceFbo")
        } catch (e: Exception) {
            handleInternalGlError(e)
        }
    }

    override fun getTexId(): Int = previousTexId

    override fun initGlFilter(context: Context) {
        try {
            program = GlUtil.createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            uMVPMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
            uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
            uCameraSamplerHandle = GLES20.glGetUniformLocation(program, "uCameraSampler")
            uCameraStMatrixHandle = GLES20.glGetUniformLocation(program, "uCameraStMatrix")
            uBoxMinHandle = GLES20.glGetUniformLocation(program, "uBoxMin")
            uBoxInvSpanHandle = GLES20.glGetUniformLocation(program, "uBoxInvSpan")
            uBoxCenterPxHandle = GLES20.glGetUniformLocation(program, "uBoxCenterPx")
            uBoxHalfSizeMinusRHandle = GLES20.glGetUniformLocation(program, "uBoxHalfSizeMinusR")
            uFrameSizeHandle = GLES20.glGetUniformLocation(program, "uFrameSize")
            uCropScaleHandle = GLES20.glGetUniformLocation(program, "uCropScale")
            uSubTexelStepHandle = GLES20.glGetUniformLocation(program, "uSubTexelStep")
            uCornerRadiusPxHandle = GLES20.glGetUniformLocation(program, "uCornerRadiusPx")
            uBorderPxHandle = GLES20.glGetUniformLocation(program, "uBorderPx")
            uInvertMirrorXHandle = GLES20.glGetUniformLocation(program, "uInvertMirrorX")
            uRotationStepsHandle = GLES20.glGetUniformLocation(program, "uRotationSteps")

            GlUtil.createExternalTextures(camTexIds.size, camTexIds, 0)
            val snap = renderState
            val st = SurfaceTexture(camTexIds[0]).apply {
                setDefaultBufferSize(snap.cameraBufferWidth, snap.cameraBufferHeight)
                setOnFrameAvailableListener({ frameAvailable.set(true) }, surfaceHandler)
            }
            surfaceTexture = st
            hasCameraFrame = false
            lastFrameElapsedMs = 0L
            frameAvailable.set(false)
            mainHandler.post {
                if (!glFailed) {
                    onSurfaceReady(st)
                }
            }
        } catch (e: Exception) {
            handleInternalGlError(e)
        }
    }

    override fun draw() {
        if (glFailed) return
        try {
            val st = surfaceTexture
            if (st != null && frameAvailable.compareAndSet(true, false)) {
                st.updateTexImage()
                st.getTransformMatrix(cameraStMatrix)
                hasCameraFrame = true
                lastFrameElapsedMs = SystemClock.elapsedRealtime()
            }

            val snap = renderState
            if (!snap.cameraEnabled || !hasCameraFrame || previousTexId <= 0 || inPlaceFboIds[0] <= 0 || program <= 0) {
                return
            }

            val frameW = getWidth().coerceAtLeast(1)
            val frameH = getHeight().coerceAtLeast(1)
            if (cachedState !== snap || cachedFrameW != frameW || cachedFrameH != frameH) {
                recomputeGeometryCache(snap, frameW, frameH)
            }

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, inPlaceFboIds[0])
            if (attachedTexId != previousTexId) {
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D,
                    previousTexId,
                    0
                )
                val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    throw IllegalStateException("In-place PiP FBO incomplete: 0x${status.toString(16)}")
                }
                attachedTexId = previousTexId
            }

            GLES20.glViewport(0, 0, frameW, frameH)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(scissorX, scissorY, scissorW, scissorH)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFuncSeparate(
                GLES20.GL_SRC_ALPHA,
                GLES20.GL_ONE_MINUS_SRC_ALPHA,
                GLES20.GL_ZERO,
                GLES20.GL_ONE
            )

            GLES20.glUseProgram(program)
            squareVertex.position(0)
            GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, STRIDE_BYTES, squareVertex)
            GLES20.glEnableVertexAttribArray(aPositionHandle)

            squareVertex.position(3)
            GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, squareVertex)
            GLES20.glEnableVertexAttribArray(aTextureHandle)

            GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, MVPMatrix, 0)
            GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, STMatrix, 0)
            GLES20.glUniformMatrix4fv(uCameraStMatrixHandle, 1, false, cameraStMatrix, 0)
            GLES20.glUniform2f(uBoxMinHandle, boxMinX, boxMinY)
            GLES20.glUniform2f(uBoxInvSpanHandle, boxInvSpanX, boxInvSpanY)
            GLES20.glUniform2f(uBoxCenterPxHandle, boxCenterPxX, boxCenterPxY)
            GLES20.glUniform2f(uBoxHalfSizeMinusRHandle, halfSizeMinusRX, halfSizeMinusRY)
            GLES20.glUniform2f(uFrameSizeHandle, frameW.toFloat(), frameH.toFloat())
            GLES20.glUniform2f(uCropScaleHandle, cropScaleX, cropScaleY)
            GLES20.glUniform2f(uSubTexelStepHandle, subTexelStepX, subTexelStepY)
            GLES20.glUniform1f(uCornerRadiusPxHandle, cornerRadiusPx)
            GLES20.glUniform1f(uBorderPxHandle, borderPx)
            GLES20.glUniform1f(
                uInvertMirrorXHandle,
                if (CaptureConfig.cameraNeedsFlip(snap.frontFacing, snap.mirrorSelfie)) 1f else 0f
            )
            GLES20.glUniform1f(uRotationStepsHandle, rotationSteps)

            GLES20.glUniform1i(uCameraSamplerHandle, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexIds[0])

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            disableResources()
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        } catch (e: Exception) {
            try {
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            } catch (_: Exception) {
            }
            handleInternalGlError(e)
        }
    }

    private fun recomputeGeometryCache(snap: PipRenderState, frameW: Int, frameH: Int) {
        val fW = frameW.toFloat()
        val fH = frameH.toFloat()
        val shortEdge = minOf(fW, fH)
        val rect = snap.pipRect
        val spanX = rect.widthNorm.coerceAtLeast(0.001f)
        val spanY = rect.heightNorm.coerceAtLeast(0.001f)
        val pipPxW = (spanX * fW).coerceAtLeast(1f)
        val pipPxH = (spanY * fH).coerceAtLeast(1f)

        boxMinX = rect.leftNorm
        boxMinY = rect.topNorm
        boxInvSpanX = 1f / spanX
        boxInvSpanY = 1f / spanY
        boxCenterPxX = (rect.leftNorm + spanX * 0.5f) * fW
        boxCenterPxY = (rect.topNorm + spanY * 0.5f) * fH

        val r = CaptureConfig.cameraPipCornerRadiusPx(frameW, frameH, pipPxW, pipPxH)
        cornerRadiusPx = r
        halfSizeMinusRX = pipPxW * 0.5f - r
        halfSizeMinusRY = pipPxH * 0.5f - r
        borderPx = CaptureConfig.cameraPipBorderPx(frameW, frameH)

        val compDeg = CaptureConfig.cameraDisplayCompensationDegrees(snap.displayRotationDeg)
        rotationSteps = (compDeg / 90).toFloat()

        val netSensorRotation = CaptureConfig.cameraUprightRotationDegrees(
            sensorOrientation = snap.sensorOrientationDeg,
            displayRotationDegrees = snap.displayRotationDeg
        )
        val (cx, cy) = CaptureConfig.computeCameraAspectCrop(
            cameraBufferWidth = snap.cameraBufferWidth,
            cameraBufferHeight = snap.cameraBufferHeight,
            uprightRotationDegrees = netSensorRotation,
            pipWidthPx = pipPxW,
            pipHeightPx = pipPxH
        )
        cropScaleX = cx
        cropScaleY = cy

        // Offset +/- 0.25 destination pixels in local [0..1] PiP UVs
        subTexelStepX = 0.25f / pipPxW
        subTexelStepY = 0.25f / pipPxH

        val padPx = 3
        val leftPx = (floor(rect.leftNorm * fW).toInt() - padPx).coerceIn(0, frameW)
        val rightPx = (ceil(rect.rightNorm * fW).toInt() + padPx).coerceIn(0, frameW)
        val bottomGlPx = (floor((1f - rect.bottomNorm) * fH).toInt() - padPx).coerceIn(0, frameH)
        val topGlPx = (ceil((1f - rect.topNorm) * fH).toInt() + padPx).coerceIn(0, frameH)
        scissorX = leftPx
        scissorY = bottomGlPx
        scissorW = (rightPx - leftPx).coerceAtLeast(1)
        scissorH = (topGlPx - bottomGlPx).coerceAtLeast(1)

        cachedFrameW = frameW
        cachedFrameH = frameH
        cachedState = snap
    }

    override fun drawFilter() = Unit

    override fun disableResources() {
        GlUtil.disableResources(aTextureHandle, aPositionHandle)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    override fun releaseFilter() {
        try {
            release()
            if (inPlaceFboIds[0] >= 0) {
                GLES20.glDeleteFramebuffers(inPlaceFboIds.size, inPlaceFboIds, 0)
                inPlaceFboIds[0] = -1
            }
            attachedTexId = -1
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing in-place FBO", e)
        }
    }

    override fun release() {
        hasCameraFrame = false
        frameAvailable.set(false)
        if (program >= 0) {
            try {
                GLES20.glDeleteProgram(program)
            } catch (_: Exception) {
            }
            program = -1
        }
        if (camTexIds[0] >= 0) {
            try {
                GLES20.glDeleteTextures(camTexIds.size, camTexIds, 0)
            } catch (_: Exception) {
            }
            camTexIds[0] = -1
        }
        try {
            surfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture?.release()
        } catch (_: Exception) {
        }
        surfaceTexture = null
    }

    private fun handleInternalGlError(error: Exception) {
        Log.e(TAG, "Camera PiP GL error; falling back to screen-only capture", error)
        if (!glFailed) {
            glFailed = true
            hasCameraFrame = false
            mainHandler.post { onGlError(error) }
        }
    }
}
