package com.sarotech.sarovidpro.gl

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.sarotech.sarovidpro.lut.CubeLutData
import com.sarotech.sarovidpro.sensor.GyroEisHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Single-Pass OpenGL ES 3.0 Zero-Copy Renderer:
 * Camera2 -> SurfaceTexture -> [Gyro EIS + Highlight Roll-off + 3D LUT] -> Preview + MediaCodec
 */
class VideoGlRenderer(
    private val gyroEisHelper: GyroEisHelper,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit
) : SurfaceTexture.OnFrameAvailableListener {

    private val renderThread = HandlerThread("SaroVidGLThread").apply { start() }
    private val renderHandler = Handler(renderThread.looper)

    private var eglCore: EglCore? = null
    private var previewEglSurface: EGLSurface? = null
    private var encoderEglSurface: EGLSurface? = null

    private var previewWidth = 1080
    private var previewHeight = 1920
    private var encoderWidth = 1080
    private var encoderHeight = 1920

    private var program = 0
    private var cameraTexId = 0
    private var lutTexId = 0
    private var hasLutLoaded = false

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    @Volatile var lutIntensity: Float = 0.85f
    @Volatile var lutEnabled: Boolean = true
    @Volatile var bakeLutInVideo: Boolean = true
    @Volatile var eisEnabled: Boolean = true
    @Volatile var isFrontCamera: Boolean = false

    @Volatile private var pendingLut: CubeLutData? = null
    @Volatile private var isRecording = false

    private val vertexCoords = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f
    )
    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(vertexCoords.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(vertexCoords)
        .apply { position(0) }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        renderHandler.post {
            previewWidth = width
            previewHeight = height
            if (eglCore == null) {
                eglCore = EglCore()
            }
            eglCore?.releaseSurface(previewEglSurface)
            previewEglSurface = eglCore?.createWindowSurface(surface)
            previewEglSurface?.let { eglCore?.makeCurrent(it) }

            if (program == 0) {
                initGlResources()
            }
        }
    }

    fun updatePreviewSize(width: Int, height: Int) {
        renderHandler.post {
            previewWidth = width
            previewHeight = height
        }
    }

    fun startRecordingSurface(encoderSurface: Surface, width: Int, height: Int) {
        renderHandler.post {
            encoderWidth = width
            encoderHeight = height
            eglCore?.releaseSurface(encoderEglSurface)
            encoderEglSurface = eglCore?.createWindowSurface(encoderSurface)
            isRecording = true
        }
    }

    fun stopRecordingSurface() {
        renderHandler.post {
            isRecording = false
            eglCore?.releaseSurface(encoderEglSurface)
            encoderEglSurface = null
        }
    }

    fun setLut(lutData: CubeLutData?) {
        if (lutData == null) {
            lutEnabled = false
            return
        }
        pendingLut = lutData
        lutEnabled = true
    }

    private fun initGlResources() {
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)

        val textures = IntArray(2)
        GLES30.glGenTextures(2, textures, 0)
        cameraTexId = textures[0]
        lutTexId = textures[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        cameraSurfaceTexture = SurfaceTexture(cameraTexId).apply {
            setDefaultBufferSize(1920, 1080)
            setOnFrameAvailableListener(this@VideoGlRenderer, renderHandler)
        }
        onSurfaceTextureReady(cameraSurfaceTexture!!)
    }

    private fun uploadPendingLutIfNeeded() {
        val lut = pendingLut ?: return
        pendingLut = null

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        lut.rgbBytes.position(0)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB8,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES30.GL_RGB,
            GLES30.GL_UNSIGNED_BYTE,
            lut.rgbBytes
        )
        hasLutLoaded = true
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        val core = eglCore ?: return
        val prevSurf = previewEglSurface ?: return

        core.makeCurrent(prevSurf)
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)

        uploadPendingLutIfNeeded()

        // 1. Render to Screen Preview (always show LUT if enabled)
        GLES30.glViewport(0, 0, previewWidth, previewHeight)
        drawFrame(applyLut = lutEnabled && hasLutLoaded, mirror = isFrontCamera)
        core.swapBuffers(prevSurf)

        // 2. Render to MediaCodec Encoder Surface (Zero-Copy Hardware Encoding)
        val encSurf = encoderEglSurface
        if (isRecording && encSurf != null) {
            core.makeCurrent(encSurf)
            GLES30.glViewport(0, 0, encoderWidth, encoderHeight)
            val useLutForRecord = lutEnabled && hasLutLoaded && bakeLutInVideo
            drawFrame(applyLut = useLutForRecord, mirror = isFrontCamera)
            core.setPresentationTime(encSurf, surfaceTexture.timestamp)
            core.swapBuffers(encSurf)
        }
    }

    private fun drawFrame(applyLut: Boolean, mirror: Boolean) {
        GLES30.glUseProgram(program)

        Matrix.setIdentityM(mvpMatrix, 0)
        if (mirror) {
            Matrix.scaleM(mvpMatrix, 0, -1f, 1f, 1f)
        }
        if (eisEnabled) {
            // Subtle 10% crop + real-time Gyro EIS counter-shift
            Matrix.scaleM(mvpMatrix, 0, 1.10f, 1.10f, 1f)
            Matrix.translateM(mvpMatrix, 0, gyroEisHelper.offsetX, gyroEisHelper.offsetY, 0f)
        }

        val uMvpLoc = GLES30.glGetUniformLocation(program, "uMvpMatrix")
        val uTexMatLoc = GLES30.glGetUniformLocation(program, "uTexMatrix")
        val uUseLutLoc = GLES30.glGetUniformLocation(program, "uUseLut")
        val uLutIntensityLoc = GLES30.glGetUniformLocation(program, "uLutIntensity")
        val uCamTexLoc = GLES30.glGetUniformLocation(program, "uCameraTex")
        val uLutTexLoc = GLES30.glGetUniformLocation(program, "uLutTex")

        GLES30.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(uTexMatLoc, 1, false, stMatrix, 0)
        GLES30.glUniform1i(uUseLutLoc, if (applyLut) 1 else 0)
        GLES30.glUniform1f(uLutIntensityLoc, lutIntensity)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glUniform1i(uCamTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(uLutTexLoc, 1)

        vertexBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)

        vertexBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertexBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    fun release() {
        renderHandler.post {
            isRecording = false
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null
            eglCore?.releaseSurface(encoderEglSurface)
            eglCore?.releaseSurface(previewEglSurface)
            eglCore?.release()
            eglCore = null
            renderThread.quitSafely()
        }
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vShader)
        GLES30.glAttachShader(prog, fShader)
        GLES30.glLinkProgram(prog)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;

uniform mat4 uMvpMatrix;
uniform mat4 uTexMatrix;

out vec2 vTexCoord;

void main() {
    gl_Position = uMvpMatrix * vec4(aPosition, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform highp sampler3D uLutTex;
uniform int uUseLut;
uniform float uLutIntensity;

// iPhone-style soft highlight roll-off to prevent blown-out sky/sunlight
vec3 softHighlightRolloff(vec3 color) {
    vec3 x = max(vec3(0.0), color);
    return (x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14);
}

void main() {
    vec3 camColor = texture(uCameraTex, vTexCoord).rgb;
    vec3 graded = mix(camColor, softHighlightRolloff(camColor), 0.22);

    if (uUseLut == 1 && uLutIntensity > 0.01) {
        vec3 lutCoord = clamp(graded, 0.0, 1.0);
        vec3 lutColor = texture(uLutTex, lutCoord).rgb;
        graded = mix(graded, lutColor, uLutIntensity);
    }

    fragColor = vec4(graded, 1.0);
}
"""
    }
}
