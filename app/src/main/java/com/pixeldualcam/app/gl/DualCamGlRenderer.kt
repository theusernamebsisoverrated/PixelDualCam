package com.pixeldualcam.app.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.pixeldualcam.app.model.PipConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Real-time OpenGL ES 3.0 dual-surface camera compositor.
 *
 * Orientation & aspect-ratio correctness guarantees:
 * 1. Inspects each SurfaceTexture's hardware transform matrix (axis-swap & Jacobian determinant)
 *    together with CameraX TransformationInfo so sensor rotation and front-camera mirroring are
 *    never double-applied or out of sync across rear and selfie cameras.
 * 2. Computes each stream's exact upright aspect ratio and center-crops into every target region
 *    (main viewfinder, every floating PiP shape's true width/height ratio, and both split-screen
 *    modes) with zero stretching and zero raw-buffer crop misalignment.
 * 3. Renders still photos via an offscreen high-resolution FBO matching the exact viewfinder
 *    aspect ratio, and paces MediaRecorder frames with strictly monotonic presentation timestamps.
 */
class DualCamGlRenderer {

    data class RenderParams(
        val pipConfig: PipConfig = PipConfig(),
        val dualEnabled: Boolean = true,
        val primaryDigitalZoom: Float = 1.0f,
        val secondaryDigitalZoom: Float = 1.0f,
        val mirrorPrimary: Boolean = false,
        val mirrorSecondary: Boolean = true
    )

    data class StreamInfo(
        val width: Int = 1440,
        val height: Int = 1080,
        val rotationDegrees: Int = 90,
        val targetRotationDegrees: Int = 0
    )

    private data class CaptureRequest(
        val width: Int,
        val height: Int,
        val callback: (Bitmap?) -> Unit
    )

    private val glThread = HandlerThread("DualCamGlThread").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var displayEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var displayWidth = 1080
    private var displayHeight = 1920
    private var encoderWidth = 1080
    private var encoderHeight = 1920

    private var program = 0
    private var primaryTexId = 0
    private var secondaryTexId = 0
    private var primarySurfaceTexture: SurfaceTexture? = null
    private var secondarySurfaceTexture: SurfaceTexture? = null

    private val primaryMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val secondaryMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private val primaryDirty = AtomicBoolean(false)
    private val secondaryDirty = AtomicBoolean(false)
    private val primaryHasFrame = AtomicBoolean(false)
    private val secondaryHasFrame = AtomicBoolean(false)

    private val encoderPaused = AtomicBoolean(false)
    private var lastEncoderTimestampNs = 0L
    private var pauseStartNs = 0L
    private var accumulatedPauseNs = 0L

    private val paramsRef = AtomicReference(RenderParams())
    private val streams = arrayOf(
        AtomicReference(StreamInfo()),
        AtomicReference(StreamInfo())
    )
    private val pendingCaptureRef = AtomicReference<CaptureRequest?>(null)
    private val isReleased = AtomicBoolean(false)
    private val frameScheduled = AtomicBoolean(false)

    // Shader uniform handles
    private var uPrimaryTexLoc = -1
    private var uSecondaryTexLoc = -1
    private var uPrimaryMatLoc = -1
    private var uSecondaryMatLoc = -1
    private var uDualEnabledLoc = -1
    private var uSwapLoc = -1
    private var uPipCenterLoc = -1
    private var uPipScaleLoc = -1
    private var uPipShapeLoc = -1
    private var uBorderWidthLoc = -1
    private var uBorderColorLoc = -1
    private var uAspectRatioLoc = -1
    private var uOutputWidthLoc = -1
    private var uOutputAspectLoc = -1
    private var uPrimaryZoomLoc = -1
    private var uSecondaryZoomLoc = -1
    private var uExtraMirrorLoc = -1
    private var uStreamAspectLoc = -1
    private var uExtraRotationLoc = -1

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            // x, y, u, v (standard GL bottom-left UV origin)
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    init {
        val latch = CountDownLatch(1)
        glHandler.post {
            initEgl()
            initGlResources()
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    fun updateParams(params: RenderParams) {
        paramsRef.set(params)
        requestRender()
    }

    fun resetStreams() {
        primaryHasFrame.set(false)
        secondaryHasFrame.set(false)
        primaryDirty.set(false)
        secondaryDirty.set(false)
    }

    fun setStreamInfo(
        primary: Boolean,
        width: Int,
        height: Int,
        rotationDegrees: Int = 90,
        targetRotationDegrees: Int = 0
    ) {
        val idx = if (primary) 0 else 1
        streams[idx].set(
            StreamInfo(
                width = width.coerceAtLeast(1),
                height = height.coerceAtLeast(1),
                rotationDegrees = ((rotationDegrees % 360) + 360) % 360,
                targetRotationDegrees = ((targetRotationDegrees % 360) + 360) % 360
            )
        )
        requestRender()
    }

    fun setStreamTransform(
        primary: Boolean,
        rotationDegrees: Int,
        targetRotationDegrees: Int
    ) {
        val idx = if (primary) 0 else 1
        streams[idx].updateAndGet {
            it.copy(
                rotationDegrees = ((rotationDegrees % 360) + 360) % 360,
                targetRotationDegrees = ((targetRotationDegrees % 360) + 360) % 360
            )
        }
        requestRender()
    }

    fun createCameraInputSurface(isPrimary: Boolean, width: Int, height: Int): Surface {
        val result = AtomicReference<Surface>()
        val latch = CountDownLatch(1)
        glHandler.post {
            if (isPrimary) {
                primaryHasFrame.set(false)
                primaryDirty.set(false)
            } else {
                secondaryHasFrame.set(false)
                secondaryDirty.set(false)
            }
            val st = if (isPrimary) primarySurfaceTexture else secondarySurfaceTexture
            st?.setDefaultBufferSize(width, height)
            result.set(Surface(st))
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return result.get()
    }

    /**
     * Attaches or detaches the display TextureView Surface.
     * Synchronizes when detaching so the caller can safely release its Surface afterward
     * without racing against eglSwapBuffers.
     */
    fun setDisplaySurface(surface: Surface?, width: Int, height: Int) {
        val waitForCompletion = surface == null
        val latch = if (waitForCompletion) CountDownLatch(1) else null
        glHandler.post {
            try {
                if (isReleased.get()) return@post
                if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                    EGL14.eglDestroySurface(eglDisplay, displayEglSurface)
                    displayEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (surface != null && surface.isValid && eglConfig != null) {
                    displayWidth = width.coerceAtLeast(1)
                    displayHeight = height.coerceAtLeast(1)
                    val attribs = intArrayOf(EGL14.EGL_NONE)
                    displayEglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, surface, attribs, 0
                    )
                    requestRender()
                }
            } finally {
                latch?.countDown()
            }
        }
        latch?.await(2, TimeUnit.SECONDS)
    }

    fun updateDisplaySize(width: Int, height: Int) {
        glHandler.post {
            if (isReleased.get()) return@post
            displayWidth = width.coerceAtLeast(1)
            displayHeight = height.coerceAtLeast(1)
            requestRender()
        }
    }

    fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                if (!isReleased.get()) {
                    if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                        EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                        encoderEglSurface = EGL14.EGL_NO_SURFACE
                    }
                    lastEncoderTimestampNs = 0L
                    pauseStartNs = 0L
                    accumulatedPauseNs = 0L
                    encoderPaused.set(false)

                    if (surface != null && surface.isValid && eglConfig != null) {
                        encoderWidth = width.coerceAtLeast(16)
                        encoderHeight = height.coerceAtLeast(16)
                        val attribs = intArrayOf(EGL14.EGL_NONE)
                        encoderEglSurface = EGL14.eglCreateWindowSurface(
                            eglDisplay, eglConfig, surface, attribs, 0
                        )
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun setEncoderPaused(paused: Boolean) {
        glHandler.post {
            if (paused && !encoderPaused.get()) {
                encoderPaused.set(true)
                pauseStartNs = SystemClock.elapsedRealtimeNanos()
            } else if (!paused && encoderPaused.get()) {
                if (pauseStartNs > 0L) {
                    accumulatedPauseNs += (SystemClock.elapsedRealtimeNanos() - pauseStartNs).coerceAtLeast(0L)
                }
                pauseStartNs = 0L
                encoderPaused.set(false)
            }
        }
    }

    /**
     * Captures a high-resolution composited still via an offscreen FBO matching [width] x [height],
     * guaranteeing WYSIWYG framing regardless of display DPI or viewport scaling.
     */
    fun captureCompositedStill(
        width: Int = 0,
        height: Int = 0,
        onBitmapReady: (Bitmap?) -> Unit
    ) {
        pendingCaptureRef.set(CaptureRequest(width, height, onBitmapReady))
        requestRender()
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                primarySurfaceTexture?.release()
                secondarySurfaceTexture?.release()
                if (program != 0) {
                    GLES30.glDeleteProgram(program)
                    program = 0
                }
                if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, displayEglSurface)
                    displayEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                    pbufferSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        glThread.quitSafely()
    }

    private fun requestRender() {
        if (isReleased.get()) return
        if (frameScheduled.compareAndSet(false, true)) {
            glHandler.post {
                frameScheduled.set(false)
                drawFrame()
            }
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0
        )

        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
    }

    private fun initGlResources() {
        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        primaryTexId = textures[0]
        secondaryTexId = textures[1]

        listOf(primaryTexId, secondaryTexId).forEach { id ->
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES30.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_WRAP_S,
                GLES30.GL_CLAMP_TO_EDGE
            )
            GLES30.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_CLAMP_TO_EDGE
            )
        }

        primarySurfaceTexture = SurfaceTexture(primaryTexId).apply {
            setOnFrameAvailableListener {
                primaryDirty.set(true)
                requestRender()
            }
        }
        secondarySurfaceTexture = SurfaceTexture(secondaryTexId).apply {
            setOnFrameAvailableListener {
                secondaryDirty.set(true)
                requestRender()
            }
        }

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES30.glCreateProgram().also { p ->
            GLES30.glAttachShader(p, vs)
            GLES30.glAttachShader(p, fs)
            GLES30.glLinkProgram(p)
            val status = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e(TAG, "Program link error: ${GLES30.glGetProgramInfoLog(p)}")
            }
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
        }

        uPrimaryTexLoc = GLES30.glGetUniformLocation(program, "uPrimaryTex")
        uSecondaryTexLoc = GLES30.glGetUniformLocation(program, "uSecondaryTex")
        uPrimaryMatLoc = GLES30.glGetUniformLocation(program, "uPrimaryMatrix")
        uSecondaryMatLoc = GLES30.glGetUniformLocation(program, "uSecondaryMatrix")
        uDualEnabledLoc = GLES30.glGetUniformLocation(program, "uDualEnabled")
        uSwapLoc = GLES30.glGetUniformLocation(program, "uSwap")
        uPipCenterLoc = GLES30.glGetUniformLocation(program, "uPipCenter")
        uPipScaleLoc = GLES30.glGetUniformLocation(program, "uPipScale")
        uPipShapeLoc = GLES30.glGetUniformLocation(program, "uPipShape")
        uBorderWidthLoc = GLES30.glGetUniformLocation(program, "uBorderWidth")
        uBorderColorLoc = GLES30.glGetUniformLocation(program, "uBorderColor")
        uAspectRatioLoc = GLES30.glGetUniformLocation(program, "uAspectRatio")
        uOutputWidthLoc = GLES30.glGetUniformLocation(program, "uOutputWidth")
        uOutputAspectLoc = GLES30.glGetUniformLocation(program, "uOutputAspect")
        uPrimaryZoomLoc = GLES30.glGetUniformLocation(program, "uPrimaryZoom")
        uSecondaryZoomLoc = GLES30.glGetUniformLocation(program, "uSecondaryZoom")
        uExtraMirrorLoc = GLES30.glGetUniformLocation(program, "uExtraMirror")
        uStreamAspectLoc = GLES30.glGetUniformLocation(program, "uStreamAspect")
        uExtraRotationLoc = GLES30.glGetUniformLocation(program, "uExtraRotation")
    }

    private fun drawFrame() {
        if (isReleased.get()) return
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)

        var newPrimaryFrame = false
        if (primaryDirty.getAndSet(false)) {
            try {
                primarySurfaceTexture?.updateTexImage()
                primarySurfaceTexture?.getTransformMatrix(primaryMatrix)
                primaryHasFrame.set(true)
                newPrimaryFrame = true
            } catch (_: Exception) {
            }
        }

        val params = paramsRef.get()
        if (params.dualEnabled && secondaryDirty.getAndSet(false)) {
            try {
                secondarySurfaceTexture?.updateTexImage()
                secondarySurfaceTexture?.getTransformMatrix(secondaryMatrix)
                secondaryHasFrame.set(true)
            } catch (_: Exception) {
            }
        }

        if (!primaryHasFrame.get()) return

        // Only composite dual stream once the secondary stream has delivered at least one valid frame
        val effectiveParams = if (params.dualEnabled && !secondaryHasFrame.get()) {
            params.copy(dualEnabled = false)
        } else {
            params
        }

        // 1. Render to live screen viewfinder
        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, displayEglSurface, displayEglSurface, eglContext)
            renderQuad(displayWidth, displayHeight, effectiveParams)
            EGL14.eglSwapBuffers(eglDisplay, displayEglSurface)
        }

        // 2. High-res offscreen FBO capture for crisp WYSIWYG still photos
        val captureReq = pendingCaptureRef.getAndSet(null)
        if (captureReq != null) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            val capW = if (captureReq.width > 0) captureReq.width else displayWidth
            val capH = if (captureReq.height > 0) captureReq.height else displayHeight
            val bmp = renderOffscreenToBitmap(capW, capH, effectiveParams)
            captureReq.callback(bmp)
        }

        // 3. Render to video encoder surface with strictly monotonic timestamps (paced by primary camera)
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && !encoderPaused.get() && newPrimaryFrame) {
            val rawTs = primarySurfaceTexture?.timestamp?.takeIf { it > 0L }
                ?: SystemClock.elapsedRealtimeNanos()
            val adjustedTs = (rawTs - accumulatedPauseNs).coerceAtLeast(1L)
            val presentationTs = if (adjustedTs > lastEncoderTimestampNs) {
                adjustedTs
            } else {
                lastEncoderTimestampNs + 16_666_667L
            }
            lastEncoderTimestampNs = presentationTs

            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            renderQuad(encoderWidth, encoderHeight, effectiveParams)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, presentationTs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
    }

    private data class EffectiveStreamGeometry(
        val uprightAspect: Float,
        val extraRotation: Int,
        val extraMirror: Int
    )

    /**
     * Derives the exact remaining rotation, mirroring, and upright aspect ratio for a stream
     * by inspecting the actual 2x2 Jacobian of SurfaceTexture.getTransformMatrix().
     *
     * Key mathematical invariants:
     * - stSwapsAxes = |m1| > |m0|: true iff the BufferQueue transform already applied a 90°/270° turn.
     * - det = m0*m5 - m4*m1: standard GL VFLIP + any rotation gives det = -1;
     *   VFLIP + FLIP_H (front camera mirror) + any rotation gives det = +1.
     */
    private fun resolveStreamGeometry(
        info: StreamInfo,
        stMatrix: FloatArray,
        desiredMirror: Boolean
    ): EffectiveStreamGeometry {
        val m0 = stMatrix[0]
        val m1 = stMatrix[1]
        val m4 = stMatrix[4]
        val m5 = stMatrix[5]

        val stSwapsAxes = abs(m1) > abs(m0)
        val det = m0 * m5 - m4 * m1
        val stAlreadyMirrored = det > 0f

        val needsQuarterTurn = (info.rotationDegrees % 180) != 0
        val extraRotation = if (!needsQuarterTurn || stSwapsAxes) {
            // Camera2 BufferQueue transform already brought sensor -> natural orientation (ROTATION_0).
            // Only apply any offset if target display orientation differs from ROTATION_0.
            ((360 - info.targetRotationDegrees) % 360)
        } else {
            // Fallback (emulator / software producer without BufferQueue sensor transform)
            info.rotationDegrees
        }

        val extraMirror = if (desiredMirror != stAlreadyMirrored) 1 else 0

        val totalQuarterTurns = (if (stSwapsAxes) 1 else 0) + (if (extraRotation % 180 != 0) 1 else 0)
        val w = info.width.coerceAtLeast(1).toFloat()
        val h = info.height.coerceAtLeast(1).toFloat()
        val uprightAspect = if (totalQuarterTurns % 2 != 0) h / w else w / h

        return EffectiveStreamGeometry(
            uprightAspect = uprightAspect,
            extraRotation = extraRotation,
            extraMirror = extraMirror
        )
    }

    private fun renderQuad(width: Int, height: Int, params: RenderParams) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, primaryTexId)
        GLES30.glUniform1i(uPrimaryTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, secondaryTexId)
        GLES30.glUniform1i(uSecondaryTexLoc, 1)

        GLES30.glUniformMatrix4fv(uPrimaryMatLoc, 1, false, primaryMatrix, 0)
        GLES30.glUniformMatrix4fv(uSecondaryMatLoc, 1, false, secondaryMatrix, 0)

        val cfg = params.pipConfig
        val preset = cfg.outlinePreset

        val geom0 = resolveStreamGeometry(streams[0].get(), primaryMatrix, params.mirrorPrimary)
        val geom1 = resolveStreamGeometry(streams[1].get(), secondaryMatrix, params.mirrorSecondary)

        GLES30.glUniform1i(uDualEnabledLoc, if (params.dualEnabled) 1 else 0)
        GLES30.glUniform1i(uSwapLoc, if (cfg.swapCameras) 1 else 0)
        // Convert Compose top-left Y to OpenGL bottom-left Y
        GLES30.glUniform2f(uPipCenterLoc, cfg.centerX, 1.0f - cfg.centerY)
        GLES30.glUniform1f(uPipScaleLoc, cfg.scale)
        GLES30.glUniform1i(uPipShapeLoc, cfg.shape.id)
        GLES30.glUniform1f(uBorderWidthLoc, cfg.borderWidth)
        GLES30.glUniform3f(uBorderColorLoc, preset.r, preset.g, preset.b)

        val safeW = width.coerceAtLeast(1).toFloat()
        val safeH = height.coerceAtLeast(1).toFloat()
        GLES30.glUniform1f(uAspectRatioLoc, safeH / safeW)
        GLES30.glUniform1f(uOutputWidthLoc, safeW)
        GLES30.glUniform1f(uOutputAspectLoc, safeW / safeH)

        GLES30.glUniform1f(uPrimaryZoomLoc, params.primaryDigitalZoom.coerceAtLeast(1f))
        GLES30.glUniform1f(uSecondaryZoomLoc, params.secondaryDigitalZoom.coerceAtLeast(1f))
        GLES30.glUniform2i(uExtraMirrorLoc, geom0.extraMirror, geom1.extraMirror)
        GLES30.glUniform2f(uStreamAspectLoc, geom0.uprightAspect, geom1.uprightAspect)
        GLES30.glUniform2i(uExtraRotationLoc, geom0.extraRotation, geom1.extraRotation)

        quadVertices.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVertices)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun renderOffscreenToBitmap(width: Int, height: Int, params: RenderParams): Bitmap? {
        val fbo = IntArray(1)
        val tex = IntArray(1)
        return try {
            GLES30.glGenFramebuffers(1, fbo, 0)
            GLES30.glGenTextures(1, tex, 0)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA,
                width,
                height,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                tex[0],
                0
            )

            renderQuad(width, height, params)
            GLES30.glFinish()

            val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            buf.rewind()
            bitmap.copyPixelsFromBuffer(buf)

            // Flip vertically from GL bottom-left origin to Android top-left Bitmap origin
            val flipMatrix = android.graphics.Matrix().apply { preScale(1f, -1f) }
            val flipped = Bitmap.createBitmap(bitmap, 0, 0, width, height, flipMatrix, false)
            bitmap.recycle()
            flipped
        } catch (e: Exception) {
            Log.e(TAG, "Offscreen capture failed", e)
            null
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (fbo[0] != 0) GLES30.glDeleteFramebuffers(1, fbo, 0)
            if (tex[0] != 0) GLES30.glDeleteTextures(1, tex, 0)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile error: ${GLES30.glGetShaderInfoLog(shader)}")
        }
        return shader
    }

    companion object {
        private const val TAG = "DualCamGlRenderer"

        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
out vec2 vUv;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vUv = aTexCoord;
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uPrimaryTex;
uniform samplerExternalOES uSecondaryTex;
uniform mat4 uPrimaryMatrix;
uniform mat4 uSecondaryMatrix;

uniform int uDualEnabled;
uniform int uSwap;
uniform vec2 uPipCenter;
uniform float uPipScale;
uniform int uPipShape;
uniform float uBorderWidth;
uniform vec3 uBorderColor;
uniform float uAspectRatio;
uniform float uOutputWidth;
uniform float uOutputAspect;
uniform float uPrimaryZoom;
uniform float uSecondaryZoom;
uniform ivec2 uExtraMirror;
uniform vec2 uStreamAspect;
uniform ivec2 uExtraRotation;

float sdRoundedBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

// Maps upright destination UV [0,1]^2 into SurfaceTexture input UV [0,1]^2:
// 1. Exact center-crop preserving 1:1 native pixel proportions (srcAspect vs dstAspect).
// 2. Digital zoom centered at (0.5, 0.5).
// 3. Optional extra horizontal mirror (only if desired mirror differs from SurfaceTexture matrix).
// 4. Optional extra clockwise-inverse rotation (only if SurfaceTexture did not apply sensor turn).
vec2 cameraUv(vec2 uv, float srcAspect, float dstAspect, int extraRot, int extraMirror, float zoom) {
    vec2 p = uv;

    float ratio = srcAspect / max(dstAspect, 0.001);
    if (ratio > 1.0) {
        // Source is wider than destination: crop left/right
        p.x = (p.x - 0.5) / ratio + 0.5;
    } else {
        // Source is taller than destination: crop top/bottom
        p.y = (p.y - 0.5) * ratio + 0.5;
    }

    p = (p - 0.5) / max(zoom, 1.0) + 0.5;

    if (extraMirror == 1) {
        p.x = 1.0 - p.x;
    }

    // Inverse of clockwise buffer-to-upright rotation in GL bottom-left UV coordinates
    if (extraRot == 90) {
        p = vec2(1.0 - p.y, p.x);
    } else if (extraRot == 180) {
        p = vec2(1.0 - p.x, 1.0 - p.y);
    } else if (extraRot == 270) {
        p = vec2(p.y, 1.0 - p.x);
    }

    return p;
}

vec4 sampleCamera(int stream, vec2 uv, float dstAspect) {
    if (stream == 0) {
        vec2 p = cameraUv(uv, uStreamAspect.x, dstAspect, uExtraRotation.x, uExtraMirror.x, uPrimaryZoom);
        vec2 tc = clamp((uPrimaryMatrix * vec4(p, 0.0, 1.0)).xy, vec2(0.0), vec2(1.0));
        return texture(uPrimaryTex, tc);
    }
    vec2 p = cameraUv(uv, uStreamAspect.y, dstAspect, uExtraRotation.y, uExtraMirror.y, uSecondaryZoom);
    vec2 tc = clamp((uSecondaryMatrix * vec4(p, 0.0, 1.0)).xy, vec2(0.0), vec2(1.0));
    return texture(uSecondaryTex, tc);
}

void main() {
    int bgStream = (uSwap == 0) ? 0 : 1;
    int fgStream = (uSwap == 0) ? 1 : 0;

    if (uDualEnabled == 0) {
        fragColor = sampleCamera(0, vUv, uOutputAspect);
        return;
    }

    float px = 1.5 / max(uOutputWidth, 1.0);

    // Mode 4: 50/50 Vertical Split (Top = fgStream, Bottom = bgStream)
    if (uPipShape == 4) {
        float dividerHalf = uBorderWidth * 0.35;
        float dividerDist = abs(vUv.y - 0.5) * uAspectRatio;
        vec4 camColor;
        if (vUv.y >= 0.5) {
            vec2 topUv = vec2(vUv.x, (vUv.y - 0.5) * 2.0);
            camColor = sampleCamera(fgStream, topUv, uOutputAspect * 2.0);
        } else {
            vec2 botUv = vec2(vUv.x, vUv.y * 2.0);
            camColor = sampleCamera(bgStream, botUv, uOutputAspect * 2.0);
        }
        float divMask = 1.0 - smoothstep(dividerHalf - px, dividerHalf + px, dividerDist);
        fragColor = mix(camColor, vec4(uBorderColor, 1.0), divMask * step(0.0005, uBorderWidth));
        return;
    }

    // Mode 5: 50/50 Horizontal Split (Left = bgStream, Right = fgStream)
    if (uPipShape == 5) {
        float dividerHalf = uBorderWidth * 0.35;
        float dividerDist = abs(vUv.x - 0.5);
        vec4 camColor;
        if (vUv.x < 0.5) {
            vec2 leftUv = vec2(vUv.x * 2.0, vUv.y);
            camColor = sampleCamera(bgStream, leftUv, uOutputAspect * 0.5);
        } else {
            vec2 rightUv = vec2((vUv.x - 0.5) * 2.0, vUv.y);
            camColor = sampleCamera(fgStream, rightUv, uOutputAspect * 0.5);
        }
        float divMask = 1.0 - smoothstep(dividerHalf - px, dividerHalf + px, dividerDist);
        fragColor = mix(camColor, vec4(uBorderColor, 1.0), divMask * step(0.0005, uBorderWidth));
        return;
    }

    vec4 bgColor = sampleCamera(bgStream, vUv, uOutputAspect);

    // Isotropic offset from PiP center (normalized by outputWidth)
    vec2 p = vUv - uPipCenter;
    p.y *= uAspectRatio;

    float radius = uPipScale * 0.5;
    float sdf = 1.0;
    vec2 halfSize = vec2(radius, radius);

    if (uPipShape == 0) {
        // Circle (1:1)
        halfSize = vec2(radius, radius);
        sdf = length(p) - radius;
    } else if (uPipShape == 1) {
        // Rounded Portrait Card (exact 3:4 aspect ratio)
        halfSize = vec2(radius * 0.78, radius * 1.04);
        sdf = sdRoundedBox(p, halfSize, radius * 0.24);
    } else if (uPipShape == 2) {
        // Vertical Pill / Capsule
        halfSize = vec2(radius * 0.68, radius * 1.15);
        sdf = sdRoundedBox(p, halfSize, halfSize.x);
    } else {
        // Rounded Square (1:1)
        halfSize = vec2(radius * 0.95, radius * 0.95);
        sdf = sdRoundedBox(p, halfSize, radius * 0.18);
    }

    vec2 localUv = p / (halfSize * 2.0) + vec2(0.5);
    float fgDstAspect = halfSize.x / max(halfSize.y, 0.0001);

    float innerMask = 1.0 - smoothstep(-px, px, sdf);
    float outerMask = 1.0 - smoothstep(-px, px, sdf - uBorderWidth);

    // Soft drop shadow around floating PiP so it stands out cleanly on bright scenes
    float shadowDist = sdf - uBorderWidth;
    float shadowAlpha = (1.0 - smoothstep(0.0, 0.028, shadowDist)) * 0.34;
    vec3 shadowedBg = mix(bgColor.rgb, vec3(0.0), shadowAlpha);

    vec4 fgColor = sampleCamera(fgStream, localUv, fgDstAspect);
    vec3 pipWithBorder = mix(uBorderColor, fgColor.rgb, innerMask);
    vec3 finalRgb = mix(shadowedBg, pipWithBorder, outerMask);
    fragColor = vec4(finalRgb, 1.0);
}
"""
    }
}
