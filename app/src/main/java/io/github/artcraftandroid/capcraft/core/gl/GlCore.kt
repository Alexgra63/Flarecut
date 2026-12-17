package io.github.artcraftandroid.capcraft.core.gl

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.view.Surface
import io.github.artcraftandroid.capcraft.core.CapCraftDecode
import io.github.artcraftandroid.capcraft.core.CubeLut
import io.github.artcraftandroid.capcraft.core.DecodeFailureReason
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/** Lightweight OpenGL ES 3.0 / EGL 1.4 wrapper for zero-copy SurfaceTexture preview & encoder export. */
internal class EglCore(
    sharedContext: EGLContext? = null,
    recordable: Boolean = false,
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    init {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display === EGL14.EGL_NO_DISPLAY) {
            throw RuntimeException("eglGetDisplay failed")
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }
        eglDisplay = display

        val config = chooseConfig(display, recordable)
            ?: throw RuntimeException("Unable to find suitable EGL ES3 config (recordable=$recordable)")
        eglConfig = config

        val ctxAttrib = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val share = sharedContext ?: EGL14.EGL_NO_CONTEXT
        val ctx = EGL14.eglCreateContext(display, config, share, ctxAttrib, 0)
        if (ctx == null || ctx === EGL14.EGL_NO_CONTEXT || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
            EGL14.eglTerminate(display)
            eglDisplay = EGL14.EGL_NO_DISPLAY
            throw RuntimeException("eglCreateContext ES 3.0 failed: 0x${EGL14.eglGetError().toString(16)}")
        }
        eglContext = ctx
    }

    private fun chooseConfig(display: EGLDisplay, recordable: Boolean): EGLConfig? {
        val renderableFlags = intArrayOf(
            EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_OPENGL_ES2_BIT,
        )
        for (renderable in renderableFlags) {
            val attrs = if (recordable) {
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, renderable,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE,
                )
            } else {
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, renderable,
                    EGL14.EGL_NONE,
                )
            }
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (EGL14.eglChooseConfig(display, attrs, 0, configs, 0, configs.size, num, 0) && num[0] > 0) {
                return configs[0]
            }
        }
        return null
    }

    fun createWindowSurface(surface: Any): EGLSurface {
        val cfg = eglConfig ?: throw IllegalStateException("EGLConfig is null")
        val attribs = intArrayOf(EGL14.EGL_NONE)
        val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, attribs, 0)
        if (eglSurface == null || eglSurface === EGL14.EGL_NO_SURFACE) {
            throw RuntimeException("eglCreateWindowSurface failed: 0x${EGL14.eglGetError().toString(16)}")
        }
        return eglSurface
    }

    fun createOffscreenSurface(width: Int, height: Int): EGLSurface {
        val cfg = eglConfig ?: throw IllegalStateException("EGLConfig is null")
        val attribs = intArrayOf(
            EGL14.EGL_WIDTH, width.coerceAtLeast(1),
            EGL14.EGL_HEIGHT, height.coerceAtLeast(1),
            EGL14.EGL_NONE,
        )
        val eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, attribs, 0)
        if (eglSurface == null || eglSurface === EGL14.EGL_NO_SURFACE) {
            throw RuntimeException("eglCreatePbufferSurface failed: 0x${EGL14.eglGetError().toString(16)}")
        }
        return eglSurface
    }

    fun makeCurrent(surface: EGLSurface) {
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) return
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            throw RuntimeException("eglMakeCurrent failed: 0x${EGL14.eglGetError().toString(16)}")
        }
    }

    fun makeNothingCurrent() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        }
    }

    fun swapBuffers(surface: EGLSurface): Boolean =
        EGL14.eglSwapBuffers(eglDisplay, surface)

    fun setPresentationTime(surface: EGLSurface, nsecs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, surface, nsecs)
    }

    fun destroySurface(surface: EGLSurface) {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY && surface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, surface)
        }
    }

    fun release() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglConfig = null
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}

internal class EglWindowSurface(
    private val eglCore: EglCore,
    private var nativeSurface: Any?,
    private val releaseNativeSurface: Boolean,
) {
    private var eglSurface: EGLSurface = eglCore.createWindowSurface(nativeSurface!!)

    fun makeCurrent() = eglCore.makeCurrent(eglSurface)

    fun swapBuffers(): Boolean = eglCore.swapBuffers(eglSurface)

    fun setPresentationTime(nsecs: Long) = eglCore.setPresentationTime(eglSurface, nsecs)

    fun release() {
        eglCore.makeNothingCurrent()
        eglCore.destroySurface(eglSurface)
        eglSurface = EGL14.EGL_NO_SURFACE
        if (releaseNativeSurface) {
            val s = nativeSurface
            if (s is Surface) runCatching { s.release() }
        }
        nativeSurface = null
    }
}

internal class FboTarget {
    var fboId: Int = 0
        private set
    var texId: Int = 0
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set

    fun ensure(w: Int, h: Int) {
        val tw = w.coerceAtLeast(2)
        val th = h.coerceAtLeast(2)
        if (fboId != 0 && texId != 0 && width == tw && height == th) return
        release()

        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        texId = texArr[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, tw, th, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        val fboArr = IntArray(1)
        GLES30.glGenFramebuffers(1, fboArr, 0)
        fboId = fboArr[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texId, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            release()
            throw RuntimeException("FBO incomplete: 0x${status.toString(16)}")
        }
        width = tw
        height = th
    }

    fun bind() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glViewport(0, 0, width, height)
    }

    fun release() {
        if (fboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            fboId = 0
        }
        if (texId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(texId), 0)
            texId = 0
        }
        width = 0
        height = 0
    }
}

internal object GlUtil {
    private val QUAD_COORDS = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f,
    )

    val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(QUAD_COORDS)
        .apply { position(0) }

    fun drawUnitQuad(posLoc: Int, uvLoc: Int) {
        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(uvLoc)
        GLES30.glVertexAttribPointer(uvLoc, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glDisableVertexAttribArray(uvLoc)
    }

    fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        if (shader == 0) throw RuntimeException("glCreateShader failed: ${GLES30.glGetError()}")
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            CapCraftDecode.logError("gl", "shader-compile", DecodeFailureReason.UNSUPPORTED_CODEC, log)
            throw RuntimeException("Shader compile failed: $log")
        }
        return shader
    }

    fun linkProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSource)
        val fs = try {
            compileShader(GLES30.GL_FRAGMENT_SHADER, fsSource)
        } catch (t: Throwable) {
            GLES30.glDeleteShader(vs)
            throw t
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw RuntimeException("Program link failed: $log")
        }
        return prog
    }

    fun createOesTexture(): Int {
        val arr = IntArray(1)
        GLES30.glGenTextures(1, arr, 0)
        val id = arr[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return id
    }

    fun uploadBitmap2D(bmp: Bitmap, existingTex: Int = 0): Int {
        val id = if (existingTex != 0) existingTex else IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return id
    }

    /** Packs 256x1 RGBA8 curve LUT texture: R=redCurve, G=greenCurve, B=blueCurve, A=lumaCurve. */
    fun uploadCurveLut2D(
        rLut: FloatArray?,
        gLut: FloatArray?,
        bLut: FloatArray?,
        lumaLut: FloatArray?,
        existingTex: Int = 0,
    ): Int {
        val id = if (existingTex != 0) existingTex else IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        val buf = ByteBuffer.allocateDirect(256 * 4)
        for (i in 0 until 256) {
            val def = i / 255f
            val rv = ((rLut?.get(i) ?: def) * 255f).roundToInt().coerceIn(0, 255)
            val gv = ((gLut?.get(i) ?: def) * 255f).roundToInt().coerceIn(0, 255)
            val bv = ((bLut?.get(i) ?: def) * 255f).roundToInt().coerceIn(0, 255)
            val av = ((lumaLut?.get(i) ?: def) * 255f).roundToInt().coerceIn(0, 255)
            buf.put(rv.toByte())
            buf.put(gv.toByte())
            buf.put(bv.toByte())
            buf.put(av.toByte())
        }
        buf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 256, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return id
    }

    /** Uploads a 1D or 3D [CubeLut] as `GL_TEXTURE_2D` (`size x 1`) or `GL_TEXTURE_3D` (`size^3`). */
    fun uploadCubeLut(lut: CubeLut): Int {
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        val id = texArr[0]
        val s = lut.size
        val data = lut.data
        if (lut.is3D) {
            val count = s * s * s
            val buf = ByteBuffer.allocateDirect(count * 4)
            for (i in 0 until count) {
                val r = (data[i * 3].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                val g = (data[i * 3 + 1].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                val b = (data[i * 3 + 2].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                buf.put(r); buf.put(g); buf.put(b); buf.put(0xFF.toByte())
            }
            buf.position(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, id)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, s, s, s, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        } else {
            val buf = ByteBuffer.allocateDirect(s * 4)
            for (i in 0 until s) {
                val r = (data[i * 3].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                val g = (data[i * 3 + 1].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                val b = (data[i * 3 + 2].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                buf.put(r); buf.put(g); buf.put(b); buf.put(0xFF.toByte())
            }
            buf.position(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, s, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        return id
    }

    fun uploadDummy3D(): Int {
        val texArr = IntArray(1)
        GLES30.glGenTextures(1, texArr, 0)
        val id = texArr[0]
        val buf = ByteBuffer.allocateDirect(4)
        buf.put(0.toByte()).put(0.toByte()).put(0.toByte()).put(0xFF.toByte())
        buf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, id)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 1, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return id
    }

    fun deleteTexture(texId: Int) {
        if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
    }
}
