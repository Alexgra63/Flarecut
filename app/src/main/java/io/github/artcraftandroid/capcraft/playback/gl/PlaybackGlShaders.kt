package io.github.artcraftandroid.capcraft.playback.gl

import android.opengl.GLES20

/**
 * Pure Kotlin helper for GLES 2.0 precision fallback header & 2D-tiled 3D LUT packing
 * (since GLES 2.0 does not guarantee sampler3D support).
 */
internal object Lut2DPacker {
    data class PackedLut2D(
        val texWidth: Int,
        val texHeight: Int,
        val tilesPerRow: Int,
        val lutSize: Int,
        val rgbaBytes: ByteArray,
    )

    fun buildPrecisionHeader(highpSupported: Boolean): String =
        if (highpSupported) "#version 100\nprecision highp float;\n" else "#version 100\nprecision mediump float;\n"

    /**
     * Packs a 3D RGB LUT (`size^3 * 3`, R-fastest: `((b * size + g) * size + r) * 3`)
     * into a 2D RGBA byte texture tiled in `tilesPerRow` blue slices per row so width <= [maxTextureSize].
     */
    fun pack3dLutTo2d(size: Int, data: FloatArray, maxTextureSize: Int = 2048): PackedLut2D {
        val s = size.coerceAtLeast(2)
        val safeMax = maxTextureSize.coerceAtLeast(s)
        val tilesPerRow = (safeMax / s).coerceIn(1, s)
        val tileRows = (s + tilesPerRow - 1) / tilesPerRow
        val texW = tilesPerRow * s
        val texH = tileRows * s
        val out = ByteArray(texW * texH * 4)
        for (b in 0 until s) {
            val tileX = b % tilesPerRow
            val tileY = b / tilesPerRow
            val baseX = tileX * s
            val baseY = tileY * s
            for (g in 0 until s) {
                for (r in 0 until s) {
                    val srcIdx = ((b * s + g) * s + r) * 3
                    val rr = if (srcIdx + 2 < data.size) (data[srcIdx].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255) else 0
                    val gg = if (srcIdx + 2 < data.size) (data[srcIdx + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255) else 0
                    val bb = if (srcIdx + 2 < data.size) (data[srcIdx + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255) else 0
                    val dstIdx = ((baseY + g) * texW + (baseX + r)) * 4
                    out[dstIdx] = rr.toByte()
                    out[dstIdx + 1] = gg.toByte()
                    out[dstIdx + 2] = bb.toByte()
                    out[dstIdx + 3] = 0xFF.toByte()
                }
            }
        }
        return PackedLut2D(texW, texH, tilesPerRow, s, out)
    }
}

/**
 * Pure OpenGL ES 2.0 (`#version 100`) shader suite compiled once at startup/context init.
 * Supports `GL_OES_EGL_image_external`, `mediump` fallback when `highp` is absent in fragment stage,
 * and 2D-tiled 3D LUT trilinear sampling without requiring ES 3.0.
 */
internal class PlaybackGlShaders(
    highpFrag: Boolean,
    rendererName: String,
    oesSupported: Boolean,
) {
    private val fragHead: String = Lut2DPacker.buildPrecisionHeader(highpFrag)

    val oesBlit = OesBlitProgram(fragHead, rendererName, oesSupported)
    val texBlit = Tex2DBlitProgram(fragHead, rendererName)
    val adjustGrade = AdjustAndGradeProgram(fragHead, rendererName)
    val chromaKey = ChromaKeyProgram(fragHead, rendererName)
    val blur = BlurProgram(fragHead, rendererName)
    val blend = BlendProgram(fragHead, rendererName)
    val feather = FeatherProgram(fragHead, rendererName)

    fun release() {
        oesBlit.release()
        texBlit.release()
        adjustGrade.release()
        chromaKey.release()
        blur.release()
        blend.release()
        feather.release()
    }

    open class BaseProgram(vs: String, fs: String, rendererName: String) {
        val id: Int = Gl20Util.linkProgram(vs, fs, rendererName)
        val aPos: Int = GLES20.glGetAttribLocation(id, "aPos")
        val aUv: Int = GLES20.glGetAttribLocation(id, "aUv")

        fun use() = GLES20.glUseProgram(id)
        fun loc(name: String): Int = GLES20.glGetUniformLocation(id, name)
        fun release() = GLES20.glDeleteProgram(id)
    }

    class OesBlitProgram(fragHead: String, rendererName: String, oesSupported: Boolean) : BaseProgram(
        QUAD_VS_100,
        if (oesSupported) {
            "#version 100\n#extension GL_OES_EGL_image_external : require\nprecision mediump float;\n$OES_FS_BODY"
        } else {
            // Fallback safe shader if extension absent (won't bind OES, avoids link crash)
            "${fragHead}varying vec2 vUv; uniform sampler2D uTex; void main() { gl_FragColor = texture2D(uTex, vUv); }"
        },
        rendererName,
    ) {
        val uMvp = loc("uMvp")
        val uPersp = loc("uPersp")
        val uTexMat = loc("uTexMat")
        val uTex = loc("uTex")
        val uFlipX = loc("uFlipX")
        val uFlipY = loc("uFlipY")
        val uManualRotRad = loc("uManualRotRad")
        val uCrop = loc("uCrop")
        val uAlpha = loc("uAlpha")
        val uWipeProgress = loc("uWipeProgress")
        val uMirrorWrap = loc("uMirrorWrap")
        val uHasReframe = loc("uHasReframe")
        val uReframeInvMat = loc("uReframeInvMat")
        val uBorderMode = loc("uBorderMode")
    }

    class Tex2DBlitProgram(fragHead: String, rendererName: String) :
        BaseProgram(QUAD_VS_100, "precision mediump float;\n$TEX2D_FS_BODY".let { "#version 100\n$it" }, rendererName) {
        val uMvp = loc("uMvp")
        val uPersp = loc("uPersp")
        val uTex = loc("uTex")
        val uBitmapFlipY = loc("uBitmapFlipY")
        val uFlipX = loc("uFlipX")
        val uFlipY = loc("uFlipY")
        val uCrop = loc("uCrop")
        val uAlpha = loc("uAlpha")
        val uWipeProgress = loc("uWipeProgress")
        val uMirrorWrap = loc("uMirrorWrap")
        val uFlashWhite = loc("uFlashWhite")
        val uDarken = loc("uDarken")
        val uHasReframe = loc("uHasReframe")
        val uReframeInvMat = loc("uReframeInvMat")
        val uBorderMode = loc("uBorderMode")
    }

    class AdjustAndGradeProgram(fragHead: String, rendererName: String) :
        BaseProgram(PASS_VS_100, "$fragHead$ADJUST_GRADE_FS_BODY", rendererName) {
        val uTex = loc("uTex")
        val uClarityBlurTex = loc("uClarityBlurTex")
        val uCurveTex = loc("uCurveTex")
        val uLut1D = loc("uLut1D")
        val uLut2D3D = loc("uLut2D3D")
        val uHasTone = loc("uHasTone")
        val uExpMul = loc("uExpMul")
        val uBrightness = loc("uBrightness")
        val uContrast = loc("uContrast")
        val uHighlights = loc("uHighlights")
        val uShadows = loc("uShadows")
        val uWhites = loc("uWhites")
        val uBlacks = loc("uBlacks")
        val uBrilliance = loc("uBrilliance")
        val uFade = loc("uFade")
        val uHasCurve = loc("uHasCurve")
        val uHasColor = loc("uHasColor")
        val uSaturation = loc("uSaturation")
        val uRgbGain = loc("uRgbGain")
        val uHasWheels = loc("uHasWheels")
        val uWheelLift = loc("uWheelLift")
        val uWheelGamma = loc("uWheelGamma")
        val uWheelGain = loc("uWheelGain")
        val uHasHsl = loc("uHasHsl")
        val uHslHue = loc("uHslHue")
        val uHslSat = loc("uHslSat")
        val uHslLit = loc("uHslLit")
        val uClarity = loc("uClarity")
        val uSharpen = loc("uSharpen")
        val uTexelSize = loc("uTexelSize")
        val uVignette = loc("uVignette")
        val uAspect = loc("uAspect")
        val uGrain = loc("uGrain")
        val uTimeSeed = loc("uTimeSeed")
        val uLutMode = loc("uLutMode")
        val uLutAmount = loc("uLutAmount")
        val uLutDomainMin = loc("uLutDomainMin")
        val uLutDomainSpan = loc("uLutDomainSpan")
        val uLutSize = loc("uLutSize")
        val uLutTilesPerRow = loc("uLutTilesPerRow")
        val uLut2DTexSize = loc("uLut2DTexSize")
        val uMaskShape = loc("uMaskShape")
        val uMaskRect = loc("uMaskRect")
        val uMaskRot = loc("uMaskRot")
        val uMaskParams = loc("uMaskParams")
        val uMaskInvert = loc("uMaskInvert")
        val uMaskTex = loc("uMaskTex")
        val uHasSplitTone = loc("uHasSplitTone")
        val uSplitShadow = loc("uSplitShadow")
        val uSplitHigh = loc("uSplitHigh")
        val uSplitContrast = loc("uSplitContrast")
        val uSplitSat = loc("uSplitSat")
        val uSplitFade = loc("uSplitFade")
        val uHasColorGrade = loc("uHasColorGrade")
        val uGradeSat = loc("uGradeSat")
        val uGradeContrast = loc("uGradeContrast")
        val uGradeLift = loc("uGradeLift")
        val uGradeBias = loc("uGradeBias")
    }

    class ChromaKeyProgram(fragHead: String, rendererName: String) :
        BaseProgram(PASS_VS_100, "#version 100\nprecision mediump float;\n$CHROMA_FS_BODY", rendererName) {
        val uTex = loc("uTex")
        val uTargetRgb = loc("uTargetRgb")
        val uSimNorm = loc("uSimNorm")
        val uSoftNorm = loc("uSoftNorm")
        val uSpill = loc("uSpill")
    }

    class BlurProgram(fragHead: String, rendererName: String) :
        BaseProgram(PASS_VS_100, "#version 100\nprecision mediump float;\n$BLUR_FS_BODY", rendererName) {
        val uTex = loc("uTex")
        val uDir = loc("uDir")
    }

    class BlendProgram(fragHead: String, rendererName: String) :
        BaseProgram(PASS_VS_100, "#version 100\nprecision mediump float;\n$BLEND_FS_BODY", rendererName) {
        val uDstTex = loc("uDstTex")
        val uSrcTex = loc("uSrcTex")
        val uBlendMode = loc("uBlendMode")
        val uOpacity = loc("uOpacity")
    }

    class FeatherProgram(fragHead: String, rendererName: String) :
        BaseProgram(PASS_VS_100, "#version 100\nprecision mediump float;\n$FEATHER_FS_BODY", rendererName) {
        val uTex = loc("uTex")
        val uAmount = loc("uAmount")
        val uAspect = loc("uAspect")
    }

    companion object {
        private const val QUAD_VS_100 = """#version 100
precision highp float;
attribute vec2 aPos;
attribute vec2 aUv;
uniform mat4 uMvp;
uniform mat3 uPersp;
varying vec2 vUv;
void main() {
    vec3 p = uPersp * vec3(aPos, 1.0);
    gl_Position = uMvp * vec4(p.xy, 0.0, max(p.z, 0.0001));
    vUv = aUv;
}
"""

        private const val PASS_VS_100 = """#version 100
precision highp float;
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aUv;
}
"""

        private const val OES_FS_BODY = """
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uTexMat;
uniform float uFlipX;
uniform float uFlipY;
uniform float uManualRotRad;
uniform vec4 uCrop;
uniform float uAlpha;
uniform float uWipeProgress;
uniform int uMirrorWrap;
uniform int uHasReframe;
uniform mat3 uReframeInvMat;
uniform int uBorderMode;

float mirror01(float x) {
    float t = mod(x, 2.0);
    return t <= 1.0 ? t : (2.0 - t);
}

vec4 sampleOesUv(vec2 baseUv) {
    vec2 uv = baseUv;
    if (uFlipX > 0.5) uv.x = 1.0 - uv.x;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    uv.x = mix(uCrop.x, 1.0 - uCrop.z, uv.x);
    uv.y = mix(uCrop.w, 1.0 - uCrop.y, uv.y);
    if (abs(uManualRotRad) > 0.01) {
        vec2 c = uv - vec2(0.5);
        float cs = cos(uManualRotRad);
        float sn = sin(uManualRotRad);
        uv = vec2(c.x * cs - c.y * sn, c.x * sn + c.y * cs) + vec2(0.5);
    }
    vec4 mapped = uTexMat * vec4(uv, 0.0, 1.0);
    return texture2D(uTex, clamp(mapped.xy, vec2(0.0), vec2(1.0)));
}

void main() {
    if (vUv.x > uWipeProgress) discard;
    vec2 uv = vUv;
    bool outBlur = false;
    if (uHasReframe != 0) {
        vec2 topUv = vec2(uv.x, 1.0 - uv.y);
        vec3 mappedH = uReframeInvMat * vec3(topUv, 1.0);
        if (abs(mappedH.z) < 0.0001) {
            gl_FragColor = vec4(0.0);
            return;
        }
        vec2 srcTop = mappedH.xy / mappedH.z;
        bool oob = srcTop.x < 0.0 || srcTop.x > 1.0 || srcTop.y < 0.0 || srcTop.y > 1.0;
        if (oob) {
            if (uBorderMode == 1) {
                srcTop.x = mirror01(srcTop.x);
                srcTop.y = mirror01(srcTop.y);
            } else if (uBorderMode == 2) {
                outBlur = true;
                srcTop = clamp(srcTop, vec2(0.0), vec2(1.0));
            } else {
                gl_FragColor = vec4(0.0);
                return;
            }
        }
        uv = vec2(srcTop.x, 1.0 - srcTop.y);
    } else if (uMirrorWrap != 0) {
        uv.x = mirror01(uv.x);
        uv.y = mirror01(uv.y);
    } else if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        gl_FragColor = vec4(0.0);
        return;
    }

    vec4 col;
    if (outBlur) {
        vec4 acc = vec4(0.0);
        float rad = 0.022;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                acc += sampleOesUv(clamp(uv + vec2(float(dx), float(dy)) * rad, vec2(0.0), vec2(1.0)));
            }
        }
        col = vec4(acc.rgb / 9.0 * 0.90, 1.0);
    } else {
        col = sampleOesUv(uv);
    }
    gl_FragColor = vec4(col.rgb, col.a * uAlpha);
}
"""

        private const val TEX2D_FS_BODY = """
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uBitmapFlipY;
uniform float uFlipX;
uniform float uFlipY;
uniform vec4 uCrop;
uniform float uAlpha;
uniform float uWipeProgress;
uniform int uMirrorWrap;
uniform float uFlashWhite;
uniform float uDarken;
uniform int uHasReframe;
uniform mat3 uReframeInvMat;
uniform int uBorderMode;

float mirror01(float x) {
    float t = mod(x, 2.0);
    return t <= 1.0 ? t : (2.0 - t);
}

vec4 sampleTex2DUv(vec2 baseUv) {
    vec2 uv = baseUv;
    if (uFlipX > 0.5) uv.x = 1.0 - uv.x;
    if (uFlipY > 0.5) uv.y = 1.0 - uv.y;
    uv.x = mix(uCrop.x, 1.0 - uCrop.z, uv.x);
    uv.y = mix(uCrop.w, 1.0 - uCrop.y, uv.y);
    if (uBitmapFlipY > 0.5) uv.y = 1.0 - uv.y;
    return texture2D(uTex, clamp(uv, vec2(0.0), vec2(1.0)));
}

void main() {
    if (vUv.x > uWipeProgress) discard;
    vec2 uv = vUv;
    bool outBlur = false;
    if (uHasReframe != 0) {
        vec2 topUv = vec2(uv.x, 1.0 - uv.y);
        vec3 mappedH = uReframeInvMat * vec3(topUv, 1.0);
        if (abs(mappedH.z) < 0.0001) {
            gl_FragColor = vec4(0.0);
            return;
        }
        vec2 srcTop = mappedH.xy / mappedH.z;
        bool oob = srcTop.x < 0.0 || srcTop.x > 1.0 || srcTop.y < 0.0 || srcTop.y > 1.0;
        if (oob) {
            if (uBorderMode == 1) {
                srcTop.x = mirror01(srcTop.x);
                srcTop.y = mirror01(srcTop.y);
            } else if (uBorderMode == 2) {
                outBlur = true;
                srcTop = clamp(srcTop, vec2(0.0), vec2(1.0));
            } else {
                gl_FragColor = vec4(0.0);
                return;
            }
        }
        uv = vec2(srcTop.x, 1.0 - srcTop.y);
    } else if (uMirrorWrap != 0) {
        uv.x = mirror01(uv.x);
        uv.y = mirror01(uv.y);
    } else if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        gl_FragColor = vec4(0.0);
        return;
    }

    vec4 col;
    if (outBlur) {
        vec4 acc = vec4(0.0);
        float rad = 0.022;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                acc += sampleTex2DUv(clamp(uv + vec2(float(dx), float(dy)) * rad, vec2(0.0), vec2(1.0)));
            }
        }
        col = vec4(acc.rgb / 9.0 * 0.90, 1.0);
    } else {
        col = sampleTex2DUv(uv);
    }
    vec3 rgb = mix(col.rgb, vec3(1.0), clamp(uFlashWhite, 0.0, 1.0));
    rgb *= (1.0 - clamp(uDarken, 0.0, 1.0));
    gl_FragColor = vec4(rgb, col.a * uAlpha);
}
"""

        private const val ADJUST_GRADE_FS_BODY = """
varying vec2 vUv;
uniform sampler2D uTex;
uniform sampler2D uClarityBlurTex;
uniform sampler2D uCurveTex;
uniform sampler2D uLut1D;
uniform sampler2D uLut2D3D;

uniform int uHasTone;
uniform float uExpMul;
uniform float uBrightness;
uniform float uContrast;
uniform float uHighlights;
uniform float uShadows;
uniform float uWhites;
uniform float uBlacks;
uniform float uBrilliance;
uniform float uFade;
uniform int uHasCurve;

uniform int uHasColor;
uniform float uSaturation;
uniform vec3 uRgbGain;
uniform int uHasWheels;
uniform vec4 uWheelLift;
uniform vec4 uWheelGamma;
uniform vec4 uWheelGain;

uniform int uHasHsl;
uniform float uHslHue[8];
uniform float uHslSat[8];
uniform float uHslLit[8];

uniform float uClarity;
uniform float uSharpen;
uniform vec2 uTexelSize;
uniform float uVignette;
uniform float uAspect;
uniform float uGrain;
uniform float uTimeSeed;

uniform int uLutMode; // 0=none, 1=1D, 2=2D-packed 3D
uniform float uLutAmount;
uniform vec3 uLutDomainMin;
uniform vec3 uLutDomainSpan;
uniform float uLutSize;
uniform float uLutTilesPerRow;
uniform vec2 uLut2DTexSize;

uniform int uMaskShape;
uniform vec4 uMaskRect;
uniform vec2 uMaskRot;
uniform vec4 uMaskParams;
uniform int uMaskInvert;
uniform sampler2D uMaskTex;

uniform int uHasSplitTone;
uniform vec3 uSplitShadow;
uniform vec3 uSplitHigh;
uniform float uSplitContrast;
uniform float uSplitSat;
uniform float uSplitFade;

uniform int uHasColorGrade;
uniform float uGradeSat;
uniform float uGradeContrast;
uniform float uGradeLift;
uniform vec3 uGradeBias;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float bandCenter(int bi) {
    if (bi == 0) return 0.0;
    if (bi == 1) return 30.0;
    if (bi == 2) return 60.0;
    if (bi == 3) return 120.0;
    if (bi == 4) return 180.0;
    if (bi == 5) return 240.0;
    if (bi == 6) return 270.0;
    return 300.0;
}

vec3 samplePacked3DLut(vec3 nrm) {
    float s = max(uLutSize, 2.0);
    float bScaled = clamp(nrm.b, 0.0, 1.0) * (s - 1.0);
    float b0 = floor(bScaled);
    float b1 = min(b0 + 1.0, s - 1.0);
    float fb = bScaled - b0;

    float tpr = max(uLutTilesPerRow, 1.0);
    float rPx = clamp(nrm.r, 0.0, 1.0) * (s - 1.0) + 0.5;
    float gPx = clamp(nrm.g, 0.0, 1.0) * (s - 1.0) + 0.5;

    float tx0 = mod(b0, tpr);
    float ty0 = floor(b0 / tpr);
    vec2 uv0 = vec2((tx0 * s + rPx) / uLut2DTexSize.x, (ty0 * s + gPx) / uLut2DTexSize.y);

    float tx1 = mod(b1, tpr);
    float ty1 = floor(b1 / tpr);
    vec2 uv1 = vec2((tx1 * s + rPx) / uLut2DTexSize.x, (ty1 * s + gPx) / uLut2DTexSize.y);

    vec3 c0 = texture2D(uLut2D3D, uv0).rgb;
    vec3 c1 = texture2D(uLut2D3D, uv1).rgb;
    return mix(c0, c1, fb);
}

float evalToneScalar(float vIn) {
    float v = vIn;
    if (uHasCurve != 0) {
        v = texture2D(uCurveTex, vec2(clamp(v, 0.0, 1.0), 0.5)).a;
    }
    v = v * uExpMul + uBrightness;
    if (uBlacks != 0.0) {
        float wb = pow(clamp(1.0 - v, 0.0, 1.0), 2.4);
        v += uBlacks * 0.26 * wb;
    }
    if (uShadows != 0.0) {
        float c = clamp(v, 0.0, 1.0);
        float ws = pow(1.0 - c, 1.6) * (0.35 + 1.8 * c);
        v += uShadows * 0.42 * ws;
    }
    if (uHighlights != 0.0) {
        float c = clamp(v, 0.0, 1.0);
        float wh = pow(c, 1.6) * (1.25 - 0.35 * c);
        v += uHighlights * 0.42 * wh;
    }
    if (uWhites != 0.0) {
        float ww = pow(clamp(v, 0.0, 1.0), 2.4);
        v += uWhites * 0.26 * ww;
    }
    if (uBrilliance != 0.0) {
        float c = clamp(v, 0.0, 1.0);
        float mid = sin(c * 3.14159265);
        v += uBrilliance * (0.28 * mid + 0.14 * (1.0 - c) * (1.0 - c));
        if (uBrilliance > 0.0) {
            v = (v - 0.5) * (1.0 + uBrilliance * 0.16) + 0.5;
        }
    }
    if (abs(uContrast - 1.0) > 0.001) {
        v = (v - 0.5) * uContrast + 0.5;
    }
    if (uFade > 0.001) {
        float fl = uFade * 0.20;
        float ce = 1.0 - uFade * 0.06;
        v = fl + clamp(v, 0.0, 1.0) * (ce - fl);
    }
    return clamp(v, 0.0, 1.0);
}

float sdRoundBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float sdStar5(vec2 p, float r, float rf) {
    vec2 k1 = vec2(0.809016994375, -0.587785252292);
    vec2 k2 = vec2(-k1.x, k1.y);
    p.x = abs(p.x);
    p -= 2.0 * max(dot(k1, p), 0.0) * k1;
    p -= 2.0 * max(dot(k2, p), 0.0) * k2;
    p.x = abs(p.x);
    p.y -= r;
    vec2 ba = rf * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
    float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, r);
    return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
}

float sdHeart(vec2 p) {
    p.x = abs(p.x);
    if (p.y + p.x > 1.0) return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355339;
    return sqrt(min(dot(p - vec2(0.0, 1.0), p - vec2(0.0, 1.0)),
                    dot(p - 0.5 * max(p.x + p.y, 0.0), p - 0.5 * max(p.x + p.y, 0.0)))) * sign(p.x - p.y);
}

void main() {
    vec4 base = texture2D(uTex, vUv);
    vec3 col = base.rgb;
    float a = base.a;

    if (uSharpen > 0.01) {
        vec3 n = texture2D(uTex, vUv + vec2(0.0, uTexelSize.y)).rgb;
        vec3 s = texture2D(uTex, vUv - vec2(0.0, uTexelSize.y)).rgb;
        vec3 e = texture2D(uTex, vUv + vec2(uTexelSize.x, 0.0)).rgb;
        vec3 w = texture2D(uTex, vUv - vec2(uTexelSize.x, 0.0)).rgb;
        vec3 avg = (n + s + e + w) * 0.25;
        col = clamp(col + (col - avg) * (uSharpen * 1.4), 0.0, 1.0);
    }

    if (uHasCurve != 0) {
        col.r = texture2D(uCurveTex, vec2(col.r, 0.5)).r;
        col.g = texture2D(uCurveTex, vec2(col.g, 0.5)).g;
        col.b = texture2D(uCurveTex, vec2(col.b, 0.5)).b;
    }

    if (uHasTone != 0) {
        float lum = clamp(dot(col, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        float tLum = evalToneScalar(lum);
        if (lum > 0.0001) {
            float ratio = tLum / lum;
            float blended = ratio * 0.85 + 0.15;
            float delta = tLum - lum * blended;
            col = clamp(col * blended + delta, 0.0, 1.0);
        } else {
            col = vec3(tLum);
        }
    }

    if (abs(uClarity) > 0.02) {
        vec3 blurC = texture2D(uClarityBlurTex, vUv).rgb;
        float lum = dot(col, vec3(0.299, 0.587, 0.114));
        float midW = 4.0 * lum * (1.0 - lum);
        col = clamp(col + (col - blurC) * (uClarity * 0.85 * midW), 0.0, 1.0);
    }

    col = clamp(col * uRgbGain, 0.0, 1.0);

    if (uHasWheels != 0) {
        float lum = clamp(dot(col, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        float wL = pow(1.0 - lum, 1.6);
        float wM = 4.0 * lum * (1.0 - lum);
        float wH = pow(lum, 1.6);
        col = clamp(col + (uWheelLift.rgb + uWheelLift.a) * wL + (uWheelGamma.rgb + uWheelGamma.a) * wM + (uWheelGain.rgb + uWheelGain.a) * wH, 0.0, 1.0);
    }

    if (abs(uSaturation - 1.0) > 0.001) {
        float lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = clamp(vec3(lum) + (col - vec3(lum)) * uSaturation, 0.0, 1.0);
    }

    if (uHasHsl != 0) {
        float mx = max(col.r, max(col.g, col.b));
        float mn = min(col.r, min(col.g, col.b));
        float d = mx - mn;
        float l = (mx + mn) * 0.5;
        if (d > 0.0001) {
            float hue;
            if (mx == col.r) {
                hue = ((col.g - col.b) / d + (col.g < col.b ? 6.0 : 0.0)) * 60.0;
            } else if (mx == col.g) {
                hue = ((col.b - col.r) / d + 2.0) * 60.0;
            } else {
                hue = ((col.r - col.g) / d + 4.0) * 60.0;
            }
            float sat = d / max(1.0 - abs(2.0 * l - 1.0), 0.0001);
            float dH = 0.0;
            float dS = 0.0;
            float dL = 0.0;
            for (int bi = 0; bi < 8; bi++) {
                float diff = abs(hue - bandCenter(bi));
                if (diff > 180.0) diff = 360.0 - diff;
                float rad = (bi <= 2 || bi >= 6) ? 35.0 : 55.0;
                if (diff < rad) {
                    float wB = 0.5 * (1.0 + cos(diff / rad * 3.14159265));
                    dH += uHslHue[bi] * wB;
                    dS += uHslSat[bi] * wB;
                    dL += uHslLit[bi] * wB;
                }
            }
            if (abs(dH) > 0.2 || abs(dS) > 0.2 || abs(dL) > 0.2) {
                hue = mod(hue + dH * 0.30 + 360.0, 360.0);
                sat = clamp(sat * (1.0 + dS * 0.01), 0.0, 1.0);
                float newL = clamp(l + (dL * 0.01) * 0.28 * (1.0 - abs(2.0 * l - 1.0) * 0.5), 0.0, 1.0);
                float c2 = (1.0 - abs(2.0 * newL - 1.0)) * sat;
                float hp = hue / 60.0;
                float x2 = c2 * (1.0 - abs(mod(hp, 2.0) - 1.0));
                float m2 = newL - c2 * 0.5;
                vec3 rgb2;
                if (hp < 1.0) rgb2 = vec3(c2, x2, 0.0);
                else if (hp < 2.0) rgb2 = vec3(x2, c2, 0.0);
                else if (hp < 3.0) rgb2 = vec3(0.0, c2, x2);
                else if (hp < 4.0) rgb2 = vec3(0.0, x2, c2);
                else if (hp < 5.0) rgb2 = vec3(x2, 0.0, c2);
                else rgb2 = vec3(c2, 0.0, x2);
                col = clamp(rgb2 + vec3(m2), 0.0, 1.0);
            }
        }
    }

    if (uHasSplitTone != 0) {
        float lum0 = clamp(dot(col, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        col = (col - 0.5) * uSplitContrast + 0.5;
        float sw = (1.0 - lum0) * (1.0 - lum0);
        float hw = lum0 * lum0;
        col += uSplitShadow * sw + uSplitHigh * hw;
        float curLum = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = vec3(curLum) + (col - vec3(curLum)) * uSplitSat;
        if (uSplitFade > 0.001) {
            col = vec3(uSplitFade) + col * (1.0 - uSplitFade * 1.15);
        }
        col = clamp(col, 0.0, 1.0);
    }

    if (uHasColorGrade != 0) {
        float gLum = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = vec3(gLum) + (col - vec3(gLum)) * uGradeSat;
        float tOff = (1.0 - uGradeContrast) * 0.5 + uGradeLift;
        col = col * (vec3(uGradeContrast) + uGradeBias) + vec3(tOff) + uGradeBias * (45.0 / 255.0);
        col = clamp(col, 0.0, 1.0);
    }

    if (uGrain > 0.01) {
        float n = hash12(gl_FragCoord.xy + vec2(uTimeSeed, uTimeSeed * 0.37)) * 2.0 - 1.0;
        col = clamp(col + vec3(n * uGrain * 0.14), 0.0, 1.0);
    }

    if (uLutMode == 2 && uLutAmount > 0.001) {
        vec3 nrm = clamp((col - uLutDomainMin) / uLutDomainSpan, 0.0, 1.0);
        vec3 lutCol = samplePacked3DLut(nrm);
        col = clamp(mix(col, lutCol, uLutAmount), 0.0, 1.0);
    } else if (uLutMode == 1 && uLutAmount > 0.001) {
        vec3 nrm = clamp((col - uLutDomainMin) / uLutDomainSpan, 0.0, 1.0);
        float rL = texture2D(uLut1D, vec2((nrm.r * (uLutSize - 1.0) + 0.5) / uLutSize, 0.5)).r;
        float gL = texture2D(uLut1D, vec2((nrm.g * (uLutSize - 1.0) + 0.5) / uLutSize, 0.5)).g;
        float bL = texture2D(uLut1D, vec2((nrm.b * (uLutSize - 1.0) + 0.5) / uLutSize, 0.5)).b;
        col = clamp(mix(col, vec3(rL, gL, bL), uLutAmount), 0.0, 1.0);
    }

    if (uVignette > 0.01) {
        vec2 d = (vUv - vec2(0.5)) * vec2(uAspect, 1.0);
        float maxSide = max(uAspect, 1.0);
        float dist = length(d) / (maxSide * 0.72);
        float t = smoothstep(0.38, 1.0, dist);
        float vigAlpha = clamp(uVignette, 0.0, 1.5) * (205.0 / 255.0) * t;
        col *= (1.0 - vigAlpha);
    }

    if (uMaskShape >= 0 && uMaskParams.w > 0.005) {
        float mAlpha = 1.0;
        if (uMaskShape == 7) {
            mAlpha = texture2D(uMaskTex, vec2(vUv.x, 1.0 - vUv.y)).a;
        } else {
            vec2 pTop = vec2(vUv.x, 1.0 - vUv.y);
            vec2 dp = (pTop - uMaskRect.xy) * vec2(uAspect, 1.0);
            vec2 local = vec2(dp.x * uMaskRot.x - dp.y * uMaskRot.y,
                              dp.x * uMaskRot.y + dp.y * uMaskRot.x);
            float expSpan = uMaskParams.y * min(uAspect, 1.0) * 0.18;
            float hw = max(0.005, uMaskRect.z * uAspect + expSpan);
            float hh = max(0.005, uMaskRect.w + expSpan);
            float sd = 0.0;
            if (uMaskShape == 0) {
                sd = local.y - expSpan;
            } else if (uMaskShape == 1) {
                sd = abs(local.y) - hh;
            } else if (uMaskShape == 2) {
                vec2 e = local / vec2(hw, hh);
                sd = (length(e) - 1.0) * min(hw, hh);
            } else if (uMaskShape == 3) {
                float rad = clamp(uMaskParams.z * min(hw, hh), 0.0, min(hw, hh));
                sd = sdRoundBox(local, vec2(hw, hh), rad);
            } else if (uMaskShape == 4) {
                float s = max(hw, hh);
                vec2 hp = vec2(local.x / s, -local.y / s) * 0.55 + vec2(0.0, 0.48);
                sd = sdHeart(hp) * (s * 1.45);
            } else {
                float outer = max(hw, hh);
                sd = sdStar5(vec2(local.x, -local.y), outer, 0.44);
            }
            float featherSpan = max(0.002, uMaskParams.x * min(uAspect, 1.0) * 0.14);
            mAlpha = 1.0 - smoothstep(-featherSpan * 0.5, featherSpan * 0.5, sd);
        }
        if (uMaskInvert != 0) mAlpha = 1.0 - mAlpha;
        a *= (1.0 - uMaskParams.w * (1.0 - mAlpha));
    }

    gl_FragColor = vec4(col, a);
}
"""

        private const val CHROMA_FS_BODY = """
varying vec2 vUv;
uniform sampler2D uTex;
uniform vec3 uTargetRgb;
uniform float uSimNorm;
uniform float uSoftNorm;
uniform float uSpill;
void main() {
    vec4 col = texture2D(uTex, vUv);
    float dist = length(col.rgb - uTargetRgb);
    float keep = clamp((dist - uSimNorm) / max(uSoftNorm, 0.005), 0.0, 1.0);
    vec3 rgb = col.rgb;
    if (uSpill > 0.05 && keep > 0.0 && keep < 1.0) {
        float luma = dot(rgb, vec3(0.299, 0.587, 0.114));
        float despill = (1.0 - keep) * uSpill * 0.75;
        rgb = clamp(mix(rgb, vec3(luma), despill), 0.0, 1.0);
    }
    gl_FragColor = vec4(rgb, col.a * keep);
}
"""

        private const val BLUR_FS_BODY = """
varying vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uDir;
float blurWeight(int i) {
    if (i == 0) return 0.227027;
    if (i == 1) return 0.1945946;
    if (i == 2) return 0.1216216;
    if (i == 3) return 0.054054;
    return 0.016216;
}
void main() {
    vec4 sum = texture2D(uTex, vUv) * blurWeight(0);
    for (int i = 1; i < 5; i++) {
        vec2 off = uDir * float(i);
        float w = blurWeight(i);
        sum += texture2D(uTex, clamp(vUv + off, vec2(0.0), vec2(1.0))) * w;
        sum += texture2D(uTex, clamp(vUv - off, vec2(0.0), vec2(1.0))) * w;
    }
    gl_FragColor = sum;
}
"""

        private const val BLEND_FS_BODY = """
varying vec2 vUv;
uniform sampler2D uDstTex;
uniform sampler2D uSrcTex;
uniform int uBlendMode;
uniform float uOpacity;
float overlayChan(float d, float s) {
    return d < 0.5 ? (2.0 * d * s) : (1.0 - 2.0 * (1.0 - d) * (1.0 - s));
}
void main() {
    vec4 dst = texture2D(uDstTex, vUv);
    vec4 src = texture2D(uSrcTex, vUv);
    float sa = clamp(src.a * uOpacity, 0.0, 1.0);
    if (sa <= 0.001) {
        gl_FragColor = dst;
        return;
    }
    vec3 blended;
    if (uBlendMode == 1) {
        blended = 1.0 - (1.0 - dst.rgb) * (1.0 - src.rgb);
    } else if (uBlendMode == 2) {
        blended = dst.rgb * src.rgb;
    } else if (uBlendMode == 3) {
        blended = vec3(overlayChan(dst.r, src.r), overlayChan(dst.g, src.g), overlayChan(dst.b, src.b));
    } else if (uBlendMode == 4) {
        blended = min(dst.rgb, src.rgb);
    } else if (uBlendMode == 5) {
        blended = max(dst.rgb, src.rgb);
    } else if (uBlendMode == 6) {
        blended = min(vec3(1.0), dst.rgb + src.rgb);
    } else {
        blended = src.rgb;
    }
    vec3 outRgb = mix(dst.rgb, blended, sa);
    float outA = max(dst.a, sa);
    gl_FragColor = vec4(outRgb, outA);
}
"""

        private const val FEATHER_FS_BODY = """
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uAmount;
uniform float uAspect;
void main() {
    vec4 col = texture2D(uTex, vUv);
    if (uAmount <= 0.5) {
        gl_FragColor = col;
        return;
    }
    vec2 d = (vUv - vec2(0.5)) * vec2(uAspect, 1.0);
    float maxSide = max(uAspect, 1.0);
    float dist = length(d) / (maxSide * 0.55);
    float insetFrac = (uAmount / 100.0) * 0.28 * (min(uAspect, 1.0) / maxSide);
    float edge0 = clamp(1.0 - insetFrac, 0.25, 0.96);
    float keep = 1.0 - smoothstep(edge0, 1.0, dist);
    gl_FragColor = vec4(col.rgb, col.a * keep);
}
"""
    }
}
