package io.github.artcraftandroid.capcraft.playback.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import io.github.artcraftandroid.capcraft.playback.PlaybackLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

internal data class GlCapabilities(
    val renderer: String,
    val vendor: String,
    val version: String,
    val extensions: String,
    val eglExtensions: String,
    val maxTextureSize: Int,
    val highpFragmentFloat: Boolean,
    val oesExternalSupported: Boolean,
    val eglPresentationTimeSupported: Boolean,
)

/**
 * Pure EGL14 + OpenGL ES 2.0 baseline host.
 * Handles window surface (TextureView SurfaceTexture / Surface) and offscreen Pbuffer creation,
 * capability querying (`GL_MAX_TEXTURE_SIZE`, `highp` float precision, `GL_OES_EGL_image_external`,
 * `EGL_ANDROID_presentation_time`), and clean recovery on EGL_CONTEXT_LOST.
 */
internal class Egl14Surface {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer1x1: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    var capabilities: GlCapabilities? = null
        private set

    val isReady: Boolean
        get() = display !== EGL14.EGL_NO_DISPLAY && context !== EGL14.EGL_NO_CONTEXT

    fun initContext() {
        release()
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy === EGL14.EGL_NO_DISPLAY) {
            error("eglGetDisplay failed: ${GLUtils.getEGLErrorString(EGL14.eglGetError())}")
        }
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
            error("eglInitialize failed: ${GLUtils.getEGLErrorString(EGL14.eglGetError())}")
        }
        val eglExts = runCatching { EGL14.eglQueryString(dpy, EGL14.EGL_EXTENSIONS).orEmpty() }.getOrDefault("")

        val cfg = chooseEs2Config(dpy)
            ?: error("No compatible EGL ES 2.0 config found")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (ctx === EGL14.EGL_NO_CONTEXT || EGL14.eglGetError() != EGL14.EGL_SUCCESS) {
            error("eglCreateContext(ES2) failed: ${GLUtils.getEGLErrorString(EGL14.eglGetError())}")
        }

        val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val pb = EGL14.eglCreatePbufferSurface(dpy, cfg, pbAttribs, 0)
        if (pb === EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(dpy, ctx)
            error("eglCreatePbufferSurface(1x1) failed: ${GLUtils.getEGLErrorString(EGL14.eglGetError())}")
        }

        if (!EGL14.eglMakeCurrent(dpy, pb, pb, ctx)) {
            EGL14.eglDestroySurface(dpy, pb)
            EGL14.eglDestroyContext(dpy, ctx)
            error("eglMakeCurrent(1x1) failed: ${GLUtils.getEGLErrorString(EGL14.eglGetError())}")
        }

        display = dpy
        context = ctx
        config = cfg
        pbuffer1x1 = pb
        currentSurface = pb

        val renderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty().ifBlank { "unknown" }
        val vendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty().ifBlank { "unknown" }
        val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty().ifBlank { "unknown" }
        val glExts = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()

        val maxTexArr = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
        val maxTex = maxTexArr[0].coerceAtLeast(1024)

        val range = IntArray(2)
        val prec = IntArray(1)
        GLES20.glGetShaderPrecisionFormat(GLES20.GL_FRAGMENT_SHADER, GLES20.GL_HIGH_FLOAT, range, 0, prec, 0)
        val highp = prec[0] > 0
        val oesOk = glExts.contains("GL_OES_EGL_image_external")
        val ptOk = eglExts.contains("EGL_ANDROID_presentation_time")

        capabilities = GlCapabilities(
            renderer = renderer,
            vendor = vendor,
            version = version,
            extensions = glExts,
            eglExtensions = eglExts,
            maxTextureSize = maxTex,
            highpFragmentFloat = highp,
            oesExternalSupported = oesOk,
            eglPresentationTimeSupported = ptOk,
        )
        PlaybackLog.i(
            "EGL/GLES2 init ok: renderer='$renderer' vendor='$vendor' maxTex=$maxTex highp=$highp OES=$oesOk eglPT=$ptOk",
        )
    }

    private fun chooseEs2Config(dpy: EGLDisplay): EGLConfig? {
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        if (EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0 && configs[0] != null) {
            return configs[0]
        }
        // Fallback without strict alpha/surface flags for legacy drivers
        val relaxed = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        if (EGL14.eglChooseConfig(dpy, relaxed, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0]
        }
        return null
    }

    fun attachWindowSurface(surfaceTexture: SurfaceTexture) {
        if (!isReady) initContext()
        destroyWindowSurface()
        val cfg = config ?: return
        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        val ws = EGL14.eglCreateWindowSurface(display, cfg, surfaceTexture, surfAttribs, 0)
        if (ws === EGL14.EGL_NO_SURFACE) {
            val err = EGL14.eglGetError()
            error("eglCreateWindowSurface failed: ${GLUtils.getEGLErrorString(err)} (0x${err.toString(16)})")
        }
        windowSurface = ws
        makeWindowCurrent()
    }

    fun attachWindowSurface(surface: Surface) {
        if (!isReady) initContext()
        destroyWindowSurface()
        val cfg = config ?: return
        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        val ws = EGL14.eglCreateWindowSurface(display, cfg, surface, surfAttribs, 0)
        if (ws === EGL14.EGL_NO_SURFACE) {
            val err = EGL14.eglGetError()
            error("eglCreateWindowSurface(Surface) failed: ${GLUtils.getEGLErrorString(err)}")
        }
        windowSurface = ws
        makeWindowCurrent()
    }

    fun destroyWindowSurface() {
        if (windowSurface !== EGL14.EGL_NO_SURFACE) {
            if (currentSurface === windowSurface) {
                makeOffscreenCurrent()
            }
            EGL14.eglDestroySurface(display, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun hasWindowSurface(): Boolean = windowSurface !== EGL14.EGL_NO_SURFACE

    fun makeOffscreenCurrent(): Boolean {
        if (!isReady || pbuffer1x1 === EGL14.EGL_NO_SURFACE) return false
        currentSurface = pbuffer1x1
        return EGL14.eglMakeCurrent(display, pbuffer1x1, pbuffer1x1, context)
    }

    fun makeWindowCurrent(): Boolean {
        if (!isReady || windowSurface === EGL14.EGL_NO_SURFACE) return false
        currentSurface = windowSurface
        return EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)
    }

    fun swapWindowBuffers(presentationTimeNs: Long = 0L): SwapStatus {
        val ws = windowSurface
        if (!isReady || ws === EGL14.EGL_NO_SURFACE) return SwapStatus.NO_SURFACE
        if (presentationTimeNs > 0L && capabilities?.eglPresentationTimeSupported == true) {
            EGLExt.eglPresentationTimeANDROID(display, ws, presentationTimeNs)
        }
        if (EGL14.eglSwapBuffers(display, ws)) return SwapStatus.OK
        val err = EGL14.eglGetError()
        return when (err) {
            EGL14.EGL_CONTEXT_LOST -> SwapStatus.CONTEXT_LOST
            EGL14.EGL_BAD_SURFACE, EGL14.EGL_BAD_ALLOC -> SwapStatus.SURFACE_LOST
            else -> {
                PlaybackLog.w("eglSwapBuffers failed err=0x${err.toString(16)} (${GLUtils.getEGLErrorString(err)})")
                SwapStatus.ERROR
            }
        }
    }

    fun makeNothingCurrent() {
        if (display !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            currentSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun release() {
        if (display !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (windowSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, windowSurface)
                windowSurface = EGL14.EGL_NO_SURFACE
            }
            if (pbuffer1x1 !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, pbuffer1x1)
                pbuffer1x1 = EGL14.EGL_NO_SURFACE
            }
            if (context !== EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context)
                context = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(display)
            display = EGL14.EGL_NO_DISPLAY
        }
        currentSurface = EGL14.EGL_NO_SURFACE
        config = null
    }

    enum class SwapStatus { OK, NO_SURFACE, SURFACE_LOST, CONTEXT_LOST, ERROR }
}

/**
 * GLES 2.0 helper utilities for unit-quad VBO, FBOs, textures, and shader compiling.
 */
internal object Gl20Util {
    private val QUAD_DATA = floatArrayOf(
        // x, y, u, v
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f,
    )

    private var cachedQuadBuf: FloatBuffer? = null

    private fun quadBuffer(): FloatBuffer =
        cachedQuadBuf ?: ByteBuffer.allocateDirect(QUAD_DATA.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_DATA)
                position(0)
                cachedQuadBuf = this
            }

    fun compileShader(type: Int, source: String, rendererName: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) error("glCreateShader($type) returned 0 (renderer=$rendererName)")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val info = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            val kind = if (type == GLES20.GL_VERTEX_SHADER) "VS" else "FS"
            val msg = "Shader compile failed ($kind, renderer=$rendererName): $info"
            PlaybackLog.e(msg)
            error(msg)
        }
        return shader
    }

    fun linkProgram(vsSource: String, fsSource: String, rendererName: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSource, rendererName)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource, rendererName)
        val prog = GLES20.glCreateProgram()
        if (prog == 0) {
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            error("glCreateProgram returned 0 (renderer=$rendererName)")
        }
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linked[0] == 0) {
            val info = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            val msg = "Program link failed (renderer=$rendererName): $info"
            PlaybackLog.e(msg)
            error(msg)
        }
        return prog
    }

    fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return id
    }

    fun create2DTexture(filter: Int = GLES20.GL_LINEAR): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return id
    }

    fun deleteTexture(id: Int) {
        if (id != 0) GLES20.glDeleteTextures(1, intArrayOf(id), 0)
    }

    fun uploadBitmap2D(bmp: android.graphics.Bitmap, existingId: Int = 0): Int {
        val id = if (existingId != 0) existingId else create2DTexture()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return id
    }

    fun uploadRgba2D(width: Int, height: Int, buf: ByteBuffer, existingId: Int = 0): Int {
        val id = if (existingId != 0) existingId else create2DTexture()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        buf.position(0)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            width,
            height,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            buf,
        )
        return id
    }

    fun drawUnitQuad(aPos: Int, aUv: Int) {
        val fb = quadBuffer()
        fb.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, fb)
        fb.position(2)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, fb)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }
}

internal class Gl20Fbo {
    var fboId: Int = 0
        private set
    var texId: Int = 0
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set

    fun ensure(w: Int, h: Int) {
        val tw = w.coerceAtLeast(1)
        val th = h.coerceAtLeast(1)
        if (fboId != 0 && texId != 0 && width == tw && height == th) return
        if (texId == 0) texId = Gl20Util.create2DTexture()
        if (fboId == 0) {
            val f = IntArray(1)
            GLES20.glGenFramebuffers(1, f, 0)
            fboId = f[0]
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            tw,
            th,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            null,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            texId,
            0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            PlaybackLog.e("Gl20Fbo incomplete (${tw}x$th) status=0x${status.toString(16)}")
        }
        width = tw
        height = th
    }

    fun bind() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glViewport(0, 0, width, height)
    }

    fun release() {
        if (texId != 0) {
            Gl20Util.deleteTexture(texId)
            texId = 0
        }
        if (fboId != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            fboId = 0
        }
        width = 0
        height = 0
    }
}
