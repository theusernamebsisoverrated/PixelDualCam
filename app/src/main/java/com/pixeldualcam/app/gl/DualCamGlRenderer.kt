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
import android.view.Surface
import com.pixeldualcam.app.model.PipConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-time OpenGL ES 3.0 dual-surface compositor.
 * Blends primary and secondary OES camera streams with SDF shape clipping,
 * anti-aliased outlines, independent digital zoom fallback, and live drag/resize
 * simultaneously to the screen viewfinder and an optional MediaRecorder surface.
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

    private val paramsRef = AtomicReference(RenderParams())
    data class StreamInfo(
        val width: Int = 1080, val height: Int = 1920,
        val rotation: Int = 0,
        val cropLeft: Int = 0, val cropTop: Int = 0,
        val cropRight: Int = 1080, val cropBottom: Int = 1920
    )
    private val streams = arrayOf(AtomicReference(StreamInfo()), AtomicReference(StreamInfo()))
    fun setStreamTransform(primary: Boolean, rotationDegrees: Int,
                           left: Int, top: Int, right: Int, bottom: Int) {
        val info = streams[if (primary) 0 else 1]
        info.updateAndGet {
            it.copy(rotation = ((rotationDegrees % 360) + 360) % 360,
                cropLeft = left, cropTop = top, cropRight = right, cropBottom = bottom)
        }
        requestRender()
    }
    fun setStreamInfo(primary: Boolean, width: Int, height: Int, rotationDegrees: Int) {
        streams[if (primary) 0 else 1].set(StreamInfo(width, height, rotationDegrees,
            cropRight = width, cropBottom = height))
        requestRender()
    }
    private val pendingCaptureRef = AtomicReference<((Bitmap?) -> Unit)?>(null)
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
    private var uPrimaryZoomLoc = -1
    private var uSecondaryZoomLoc = -1
    private var uMirrorPrimaryLoc = -1
    private var uMirrorSecondaryLoc = -1
    private var uStreamAspectLoc = -1
    private var uStreamRotationLoc = -1
    private var uOutputAspectLoc = -1
    private var uCrop0Loc = -1
    private var uCrop1Loc = -1

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            // x, y, u, v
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

    fun createCameraInputSurface(isPrimary: Boolean, width: Int, height: Int): Surface {
        val result = AtomicReference<Surface>()
        val latch = CountDownLatch(1)
        glHandler.post {
            val st = if (isPrimary) primarySurfaceTexture else secondarySurfaceTexture
            st?.setDefaultBufferSize(width, height)
            result.set(Surface(st))
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return result.get()
    }

    fun setDisplaySurface(surface: Surface?, width: Int, height: Int) {
        glHandler.post {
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
            }
        }
    }

    fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        glHandler.post {
            if (!isReleased.get()) {
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                    EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (surface != null && surface.isValid && eglConfig != null) {
                    encoderWidth = width
                    encoderHeight = height
                    val attribs = intArrayOf(EGL14.EGL_NONE)
                    encoderEglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, surface, attribs, 0
                    )
                }
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun captureCompositedStill(onBitmapReady: (Bitmap?) -> Unit) {
        pendingCaptureRef.set(onBitmapReady)
        requestRender()
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        glHandler.post {
            primarySurfaceTexture?.release()
            secondarySurfaceTexture?.release()
            if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, displayEglSurface)
            }
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            }
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(eglDisplay)
            }
            latch.countDown()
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
            setOnFrameAvailableListener { requestRender() }
        }
        secondarySurfaceTexture = SurfaceTexture(secondaryTexId).apply {
            setOnFrameAvailableListener { requestRender() }
        }

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES30.glCreateProgram().also { p ->
            GLES30.glAttachShader(p, vs)
            GLES30.glAttachShader(p, fs)
            GLES30.glLinkProgram(p)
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
        uPrimaryZoomLoc = GLES30.glGetUniformLocation(program, "uPrimaryZoom")
        uSecondaryZoomLoc = GLES30.glGetUniformLocation(program, "uSecondaryZoom")
        uMirrorPrimaryLoc = GLES30.glGetUniformLocation(program, "uMirrorPrimary")
        uMirrorSecondaryLoc = GLES30.glGetUniformLocation(program, "uMirrorSecondary")
        uStreamAspectLoc = GLES30.glGetUniformLocation(program, "uStreamAspect")
        uStreamRotationLoc = GLES30.glGetUniformLocation(program, "uStreamRotation")
        uOutputAspectLoc = GLES30.glGetUniformLocation(program, "uOutputAspect")
        uCrop0Loc = GLES30.glGetUniformLocation(program, "uCrop0")
        uCrop1Loc = GLES30.glGetUniformLocation(program, "uCrop1")
    }

    private fun drawFrame() {
        if (isReleased.get()) return
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)

        try {
            primarySurfaceTexture?.updateTexImage()
            primarySurfaceTexture?.getTransformMatrix(primaryMatrix)
        } catch (_: Exception) {
        }

        val params = paramsRef.get()
        if (params.dualEnabled) {
            try {
                secondarySurfaceTexture?.updateTexImage()
                secondarySurfaceTexture?.getTransformMatrix(secondaryMatrix)
            } catch (_: Exception) {
            }
        }

        val timestampNs = primarySurfaceTexture?.timestamp ?: System.nanoTime()

        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, displayEglSurface, displayEglSurface, eglContext)
            renderQuad(displayWidth, displayHeight, params)

            val captureCallback = pendingCaptureRef.getAndSet(null)
            if (captureCallback != null) {
                val bmp = readPixelsToBitmap(displayWidth, displayHeight)
                captureCallback(bmp)
            }

            EGL14.eglSwapBuffers(eglDisplay, displayEglSurface)
        }

        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            renderQuad(encoderWidth, encoderHeight, params)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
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

        GLES30.glUniform1i(uDualEnabledLoc, if (params.dualEnabled) 1 else 0)
        GLES30.glUniform1i(uSwapLoc, if (cfg.swapCameras) 1 else 0)
        // Convert Compose top-left Y to OpenGL bottom-left Y
        GLES30.glUniform2f(uPipCenterLoc, cfg.centerX, 1.0f - cfg.centerY)
        GLES30.glUniform1f(uPipScaleLoc, cfg.scale)
        GLES30.glUniform1i(uPipShapeLoc, cfg.shape.id)
        GLES30.glUniform1f(uBorderWidthLoc, cfg.borderWidth)
        GLES30.glUniform3f(uBorderColorLoc, preset.r, preset.g, preset.b)
        GLES30.glUniform1f(uAspectRatioLoc, height.toFloat() / width.toFloat().coerceAtLeast(1f))
        GLES30.glUniform1f(uPrimaryZoomLoc, params.primaryDigitalZoom.coerceAtLeast(1f))
        GLES30.glUniform1f(uSecondaryZoomLoc, params.secondaryDigitalZoom.coerceAtLeast(1f))
        GLES30.glUniform1i(uMirrorPrimaryLoc, if (params.mirrorPrimary) 1 else 0)
        GLES30.glUniform1i(uMirrorSecondaryLoc, if (params.mirrorSecondary) 1 else 0)

        val stream0 = streams[0].get()
        val stream1 = streams[1].get()
        fun aspect(info: StreamInfo): Float {
            val w = (info.cropRight - info.cropLeft).coerceAtLeast(1).toFloat()
            val h = (info.cropBottom - info.cropTop).coerceAtLeast(1).toFloat()
            return if (info.rotation % 180 == 0) w / h else h / w
        }
        fun crop(info: StreamInfo): FloatArray = floatArrayOf(
            info.cropLeft.toFloat() / info.width.coerceAtLeast(1),
            info.cropTop.toFloat() / info.height.coerceAtLeast(1),
            info.cropRight.toFloat() / info.width.coerceAtLeast(1),
            info.cropBottom.toFloat() / info.height.coerceAtLeast(1)
        )
        val crop0 = crop(stream0)
        val crop1 = crop(stream1)
        GLES30.glUniform4fv(uCrop0Loc, 1, crop0, 0)
        GLES30.glUniform4fv(uCrop1Loc, 1, crop1, 0)
        GLES30.glUniform2f(uStreamAspectLoc, aspect(stream0), aspect(stream1))
        GLES30.glUniform2i(uStreamRotationLoc, stream0.rotation, stream1.rotation)
        GLES30.glUniform1f(uOutputAspectLoc, width.toFloat() / height.coerceAtLeast(1))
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

    private fun readPixelsToBitmap(width: Int, height: Int): Bitmap? {
        return try {
            val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            buf.rewind()
            bitmap.copyPixelsFromBuffer(buf)
            // Flip vertically from GL coordinates to standard Bitmap coordinates
            val flipMatrix = android.graphics.Matrix().apply { preScale(1f, -1f) }
            val flipped = Bitmap.createBitmap(bitmap, 0, 0, width, height, flipMatrix, false)
            bitmap.recycle()
            flipped
        } catch (_: Exception) {
            null
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        return shader
    }

    companion object {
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
uniform float uPrimaryZoom;
uniform float uSecondaryZoom;
uniform int uMirrorPrimary;
uniform int uMirrorSecondary;
uniform vec2 uStreamAspect;
uniform ivec2 uStreamRotation;
uniform float uOutputAspect;
uniform vec4 uCrop0;
uniform vec4 uCrop1;

float sdRoundedBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

// Coordinate spaces: output UV (upright) -> crop-adjusted buffer UV ->
// SurfaceTexture transform -> external OES texture. CameraX owns sensor rotation.
vec2 cameraUv(vec2 uv, float srcAspect, float dstAspect, int rotation,
              int mirror, float zoom, vec4 crop) {
    vec2 p = uv;
    // Center-crop in upright display space, preserving native pixel proportions.
    float ratio = srcAspect / max(dstAspect, 0.001);
    if (ratio > 1.0) p.x = (p.x - 0.5) / ratio + 0.5;
    else p.y = (p.y - 0.5) * ratio + 0.5;
    p = (p - 0.5) / max(zoom, 1.0) + 0.5;
    if (mirror == 1) p.x = 1.0 - p.x;
    // Inverse of CameraX's clockwise buffer-to-upright rotation.
    if (rotation == 90) p = vec2(p.y, 1.0 - p.x);
    else if (rotation == 180) p = vec2(1.0 - p.x, 1.0 - p.y);
    else if (rotation == 270) p = vec2(1.0 - p.y, p.x);
    return mix(crop.xy, crop.zw, p);
}

vec4 sampleCamera(int stream, vec2 uv, float dstAspect) {
    if (stream == 0) {
        vec2 p = cameraUv(uv, uStreamAspect.x, dstAspect, uStreamRotation.x,
                          uMirrorPrimary, uPrimaryZoom, uCrop0);
        if (any(lessThan(p, vec2(0.0))) || any(greaterThan(p, vec2(1.0))))
            return vec4(0.0, 0.0, 0.0, 1.0);
        return texture(uPrimaryTex, (uPrimaryMatrix * vec4(p, 0.0, 1.0)).xy);
    }
    vec2 p = cameraUv(uv, uStreamAspect.y, dstAspect, uStreamRotation.y,
                      uMirrorSecondary, uSecondaryZoom, uCrop1);
    if (any(lessThan(p, vec2(0.0))) || any(greaterThan(p, vec2(1.0))))
        return vec4(0.0, 0.0, 0.0, 1.0);
    return texture(uSecondaryTex, (uSecondaryMatrix * vec4(p, 0.0, 1.0)).xy);
}

void main() {
    int bgStream = (uSwap == 0) ? 0 : 1;
    int fgStream = (uSwap == 0) ? 1 : 0;

    if (uDualEnabled == 0) {
        fragColor = sampleCamera(0, vUv, uOutputAspect);
        return;
    }

    // Mode 4: 50/50 Vertical Split Screen
    if (uPipShape == 4) {
        float dividerDist = abs(vUv.y - 0.5);
        if (dividerDist < uBorderWidth * 0.4) {
            fragColor = vec4(uBorderColor, 1.0);
            return;
        }
        if (vUv.y >= 0.5) {
            vec2 topUv = vec2(vUv.x, (vUv.y - 0.5) * 2.0);
            fragColor = sampleCamera(fgStream, topUv, uOutputAspect * 2.0);
        } else {
            vec2 botUv = vec2(vUv.x, vUv.y * 2.0);
            fragColor = sampleCamera(bgStream, botUv, uOutputAspect * 2.0);
        }
        return;
    }

    vec4 bgColor = sampleCamera(bgStream, vUv, uOutputAspect);

    // Aspect-corrected offset from PiP center
    vec2 p = vUv - uPipCenter;
    p.y *= uAspectRatio;

    float radius = uPipScale * 0.5;
    float sdf = 1.0;
    vec2 localUv = vec2(0.5);

    if (uPipShape == 0) {
        // Circle
        sdf = length(p) - radius;
        localUv = p / (radius * 2.0) + vec2(0.5);
    } else if (uPipShape == 1) {
        // Rounded Rectangle (portrait 3:4 card)
        vec2 halfSize = vec2(radius * 0.85, radius * 1.15);
        sdf = sdRoundedBox(p, halfSize, radius * 0.28);
        localUv = p / (halfSize * 2.0) + vec2(0.5);
    } else if (uPipShape == 2) {
        // Vertical Pill / Capsule
        vec2 halfSize = vec2(radius * 0.72, radius * 1.25);
        sdf = sdRoundedBox(p, halfSize, halfSize.x);
        localUv = p / (halfSize * 2.0) + vec2(0.5);
    } else {
        // Square with subtle corner rounding
        vec2 halfSize = vec2(radius, radius);
        sdf = sdRoundedBox(p, halfSize, radius * 0.14);
        localUv = p / (halfSize * 2.0) + vec2(0.5);
    }

    float aa = 0.003;
    float innerMask = 1.0 - smoothstep(-aa, aa, sdf);
    float outerMask = 1.0 - smoothstep(-aa, aa, sdf - uBorderWidth);

    vec4 fgColor = sampleCamera(fgStream, localUv, 1.0);
    vec4 withBorder = mix(vec4(uBorderColor, 1.0), fgColor, innerMask);
    fragColor = mix(bgColor, withBorder, outerMask);
}
"""
    }
}
