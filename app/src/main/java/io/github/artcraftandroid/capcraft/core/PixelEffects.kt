package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Fast thread-safe pixel utilities, tone curves, color wheels, HSL, blur, sharpen, and grain. */
internal object PixelEffects {

    private val tlPx1 = ThreadLocal<IntArray>()
    private val tlPx2 = ThreadLocal<IntArray>()
    private val tlPx3 = ThreadLocal<IntArray>()

    fun borrowPx(size: Int): IntArray {
        val cur = tlPx1.get()
        if (cur != null && cur.size >= size) return cur
        return IntArray(size).also { tlPx1.set(it) }
    }

    fun borrowPx2(size: Int): IntArray {
        val cur = tlPx2.get()
        if (cur != null && cur.size >= size) return cur
        return IntArray(size).also { tlPx2.set(it) }
    }

    fun borrowPx3(size: Int): IntArray {
        val cur = tlPx3.get()
        if (cur != null && cur.size >= size) return cur
        return IntArray(size).also { tlPx3.set(it) }
    }

    // ── Adjust Engine ──

    private val HSL_BANDS = arrayOf(
        "red" to 0f, "orange" to 30f, "yellow" to 60f, "green" to 120f,
        "cyan" to 180f, "blue" to 240f, "purple" to 270f, "magenta" to 300f,
    )

    private val WHEEL_NAMES = arrayOf("lift", "gamma", "gain")

    fun applyAdjust(src: Bitmap, p: JSONObject, timeSec: Double = 0.0): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h

        val exposure = p.optDouble("exposure", 0.0).toFloat()
        val expEv = if (abs(exposure) > 5f) exposure / 25f else exposure.coerceIn(-4f, 4f)
        val expMul = 2f.pow(expEv)
        val brightness = (p.optDouble("brightness", 0.0).toFloat() / 100f).coerceIn(-1f, 1f) * 0.32f
        val contrast = (1f + p.optDouble("contrast", 0.0).toFloat() / 100f * 0.85f).coerceIn(0.15f, 2.2f)
        val saturation = (1f + p.optDouble("saturation", 0.0).toFloat() / 100f).coerceIn(0f, 2.5f)
        val brilliance = (p.optDouble("brilliance", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val highlights = (p.optDouble("highlights", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val shadows = (p.optDouble("shadows", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val whites = (p.optDouble("whites", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val blacks = (p.optDouble("blacks", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val fade = (p.optDouble("fade", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val rawTemp = if (p.has("temperature")) p.optDouble("temperature", 6500.0).toFloat() else 6500f
        // Matching VideoQuality.kt & effects.json: < 6500K is warm (+R/-B), > 6500K is cool (-R/+B)
        val tempNorm = if (abs(rawTemp) < 500f) (rawTemp / 100f).coerceIn(-1f, 1f) else ((6500f - rawTemp) / 4500f).coerceIn(-1f, 1f)
        val tintNorm = (p.optDouble("tint", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val clarity = (p.optDouble("clarity", 0.0).toFloat() / 100f).coerceIn(-1f, 1f)
        val sharpen = p.optDouble("sharpen", 0.0).toFloat().coerceIn(0f, 100f) / 100f
        val vig = (p.optDouble("vignette", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val grain = (p.optDouble("grain", 0.0).toFloat() / 100f).coerceIn(0f, 1f)

        val lumaCurve = buildCurveLut(p, "luma")
        val redCurve = buildCurveLut(p, "red")
        val greenCurve = buildCurveLut(p, "green")
        val blueCurve = buildCurveLut(p, "blue")

        val hasWheels = WHEEL_NAMES.any { wn ->
            p.optDouble("$wn.x", 0.0) != 0.0 || p.optDouble("$wn.y", 0.0) != 0.0 || p.optDouble("$wn.m", 0.0) != 0.0
        }
        val wheelR = FloatArray(3)
        val wheelG = FloatArray(3)
        val wheelB = FloatArray(3)
        val wheelM = FloatArray(3)
        if (hasWheels) {
            for (wi in 0..2) {
                val wn = WHEEL_NAMES[wi]
                val wx = p.optDouble("$wn.x", 0.0).toFloat()
                val wy = p.optDouble("$wn.y", 0.0).toFloat()
                val m = p.optDouble("$wn.m", 0.0).toFloat()
                val mag = hypot(wx, wy).coerceIn(0f, 1f)
                if (mag > 1e-4f) {
                    val hueDeg = ((Math.toDegrees(atan2(-wy.toDouble(), wx.toDouble())).toFloat() + 90f) % 360f + 360f) % 360f
                    val hsv = floatArrayOf(hueDeg, 1f, 1f)
                    val col = Color.HSVToColor(hsv)
                    val cr = ((col ushr 16) and 0xFF) / 255f
                    val cg = ((col ushr 8) and 0xFF) / 255f
                    val cb = (col and 0xFF) / 255f
                    val avg = (cr + cg + cb) / 3f
                    val push = mag * 0.38f
                    wheelR[wi] = (cr - avg) * push
                    wheelG[wi] = (cg - avg) * push
                    wheelB[wi] = (cb - avg) * push
                }
                wheelM[wi] = m * 0.28f
            }
        }

        val hslHue = FloatArray(8)
        val hslSat = FloatArray(8)
        val hslLit = FloatArray(8)
        var hasHsl = false
        for (bi in HSL_BANDS.indices) {
            val band = HSL_BANDS[bi].first
            val hV = p.optDouble("${band}_hue", 0.0).toFloat()
            val sV = p.optDouble("${band}_sat", 0.0).toFloat()
            val lV = p.optDouble("${band}_light", 0.0).toFloat()
            hslHue[bi] = hV
            hslSat[bi] = sV
            hslLit[bi] = lV
            if (abs(hV) > 0.5f || abs(sV) > 0.5f || abs(lV) > 0.5f) hasHsl = true
        }

        val hasTone = abs(expEv) > 1e-3f || abs(brightness) > 1e-3f || abs(contrast - 1f) > 1e-3f ||
            abs(highlights) > 1e-3f || abs(shadows) > 1e-3f || abs(whites) > 1e-3f ||
            abs(blacks) > 1e-3f || abs(brilliance) > 1e-3f || fade > 1e-3f || lumaCurve != null

        val hasColor = abs(saturation - 1f) > 1e-3f || abs(tempNorm) > 1e-3f || abs(tintNorm) > 1e-3f ||
            redCurve != null || greenCurve != null || blueCurve != null || hasWheels || hasHsl

        if (!hasTone && !hasColor && abs(clarity) <= 0.01f && sharpen <= 0.01f && vig <= 0.01f && grain <= 0.01f) {
            return src
        }

        // Precompute master tonal LUT (0..255 -> 0..1)
        val toneLut = FloatArray(256)
        for (i in 0..255) {
            var v = i / 255f
            if (lumaCurve != null) v = lumaCurve[i]
            v = v * expMul + brightness
            if (blacks != 0f) {
                val wb = (1f - v).coerceIn(0f, 1f).pow(2.4f)
                v += blacks * 0.26f * wb
            }
            if (shadows != 0f) {
                val clamped = v.coerceIn(0f, 1f)
                val ws = (1f - clamped).pow(1.6f) * (0.35f + 1.8f * clamped)
                v += shadows * 0.42f * ws
            }
            if (highlights != 0f) {
                val clamped = v.coerceIn(0f, 1f)
                val wh = clamped.pow(1.6f) * (1.25f - 0.35f * clamped)
                v += highlights * 0.42f * wh
            }
            if (whites != 0f) {
                val ww = v.coerceIn(0f, 1f).pow(2.4f)
                v += whites * 0.26f * ww
            }
            if (brilliance != 0f) {
                val clamped = v.coerceIn(0f, 1f)
                val mid = sin(clamped * PI).toFloat()
                v += brilliance * (0.28f * mid + 0.14f * (1f - clamped) * (1f - clamped))
                if (brilliance > 0f) {
                    v = (v - 0.5f) * (1f + brilliance * 0.16f) + 0.5f
                }
            }
            if (abs(contrast - 1f) > 1e-3f) {
                v = (v - 0.5f) * contrast + 0.5f
            }
            if (fade > 1e-3f) {
                val floor = fade * 0.20f
                val ceil = 1f - fade * 0.06f
                v = floor + v.coerceIn(0f, 1f) * (ceil - floor)
            }
            toneLut[i] = v.coerceIn(0f, 1f)
        }

        val rGain = (1f + tempNorm * 0.26f + tintNorm * 0.10f).coerceIn(0.5f, 1.8f)
        val gGain = (1f - tintNorm * 0.22f).coerceIn(0.5f, 1.8f)
        val bGain = (1f - tempNorm * 0.26f + tintNorm * 0.10f).coerceIn(0.5f, 1.8f)

        val px = borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)

        // Optional local contrast (clarity) blurred reference before per-pixel pass
        var clarityRef: IntArray? = null
        if (abs(clarity) > 0.02f) {
            val blur = borrowPx2(count)
            System.arraycopy(px, 0, blur, 0, count)
            val rad = max(3, min(w, h) / 48)
            boxBlurInt(blur, w, h, rad)
            clarityRef = blur
        }

        val seedBase = ((timeSec * 30.0).roundToInt() * 73856093) xor 0x517CC1B7

        for (i in 0 until count) {
            val c = px[i]
            val a = c and 0xFF000000.toInt()
            var r = ((c ushr 16) and 0xFF) / 255f
            var g = ((c ushr 8) and 0xFF) / 255f
            var b = (c and 0xFF) / 255f

            // Channel curves first
            if (redCurve != null) r = redCurve[(r * 255f).roundToInt().coerceIn(0, 255)]
            if (greenCurve != null) g = greenCurve[(g * 255f).roundToInt().coerceIn(0, 255)]
            if (blueCurve != null) b = blueCurve[(b * 255f).roundToInt().coerceIn(0, 255)]

            // Master tonal curve preserving color ratios
            if (hasTone) {
                val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                val targetLum = toneLut[(lum * 255f).roundToInt().coerceIn(0, 255)]
                if (lum > 1e-4f) {
                    val ratio = targetLum / lum
                    // Soften saturation blowup on huge exposure pushes
                    val blendedRatio = ratio * 0.85f + 0.15f
                    val delta = targetLum - lum * blendedRatio
                    r = (r * blendedRatio + delta).coerceIn(0f, 1f)
                    g = (g * blendedRatio + delta).coerceIn(0f, 1f)
                    b = (b * blendedRatio + delta).coerceIn(0f, 1f)
                } else {
                    r = targetLum
                    g = targetLum
                    b = targetLum
                }
            }

            // Clarity local contrast on midtones
            if (clarityRef != null) {
                val bc = clarityRef[i]
                val br = ((bc ushr 16) and 0xFF) / 255f
                val bg = ((bc ushr 8) and 0xFF) / 255f
                val bb = (bc and 0xFF) / 255f
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                val midW = 4f * lum * (1f - lum)
                val k = clarity * 0.85f * midW
                r = (r + (r - br) * k).coerceIn(0f, 1f)
                g = (g + (g - bg) * k).coerceIn(0f, 1f)
                b = (b + (b - bb) * k).coerceIn(0f, 1f)
            }

            // White balance
            if (abs(tempNorm) > 1e-3f || abs(tintNorm) > 1e-3f) {
                r = (r * rGain).coerceIn(0f, 1f)
                g = (g * gGain).coerceIn(0f, 1f)
                b = (b * bGain).coerceIn(0f, 1f)
            }

            // Color wheels (lift / gamma / gain)
            if (hasWheels) {
                val lum = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                val wLift = (1f - lum).pow(1.6f)
                val wGamma = 4f * lum * (1f - lum)
                val wGain = lum.pow(1.6f)
                r = (r + (wheelR[0] + wheelM[0]) * wLift + (wheelR[1] + wheelM[1]) * wGamma + (wheelR[2] + wheelM[2]) * wGain).coerceIn(0f, 1f)
                g = (g + (wheelG[0] + wheelM[0]) * wLift + (wheelG[1] + wheelM[1]) * wGamma + (wheelG[2] + wheelM[2]) * wGain).coerceIn(0f, 1f)
                b = (b + (wheelB[0] + wheelM[0]) * wLift + (wheelB[1] + wheelM[1]) * wGamma + (wheelB[2] + wheelM[2]) * wGain).coerceIn(0f, 1f)
            }

            // Saturation
            if (abs(saturation - 1f) > 1e-3f) {
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = (lum + (r - lum) * saturation).coerceIn(0f, 1f)
                g = (lum + (g - lum) * saturation).coerceIn(0f, 1f)
                b = (lum + (b - lum) * saturation).coerceIn(0f, 1f)
            }

            // 8-band HSL
            if (hasHsl) {
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val d = mx - mn
                val l = (mx + mn) * 0.5f
                if (d > 1e-4f) {
                    var hue = when (mx) {
                        r -> ((g - b) / d + (if (g < b) 6f else 0f)) * 60f
                        g -> ((b - r) / d + 2f) * 60f
                        else -> ((r - g) / d + 4f) * 60f
                    }
                    var sat = d / (1f - abs(2f * l - 1f)).coerceAtLeast(1e-4f)
                    var dHue = 0f
                    var dSat = 0f
                    var dLit = 0f
                    for (bi in HSL_BANDS.indices) {
                        var diff = abs(hue - HSL_BANDS[bi].second)
                        if (diff > 180f) diff = 360f - diff
                        val bandRadius = if (bi <= 2 || bi >= 6) 35f else 55f
                        if (diff < bandRadius) {
                            val wBand = 0.5f * (1f + cos(diff / bandRadius * PI).toFloat())
                            dHue += hslHue[bi] * wBand
                            dSat += hslSat[bi] * wBand
                            dLit += hslLit[bi] * wBand
                        }
                    }
                    if (abs(dHue) > 0.2f || abs(dSat) > 0.2f || abs(dLit) > 0.2f) {
                        hue = ((hue + dHue * 0.30f) % 360f + 360f) % 360f
                        sat = (sat * (1f + dSat / 100f)).coerceIn(0f, 1f)
                        val newL = (l + (dLit / 100f) * 0.28f * (1f - abs(2f * l - 1f) * 0.5f)).coerceIn(0f, 1f)
                        val c2 = (1f - abs(2f * newL - 1f)) * sat
                        val hp = hue / 60f
                        val x2 = c2 * (1f - abs(hp % 2f - 1f))
                        val m2 = newL - c2 * 0.5f
                        val (rr, gg, bb) = when {
                            hp < 1f -> Triple(c2, x2, 0f)
                            hp < 2f -> Triple(x2, c2, 0f)
                            hp < 3f -> Triple(0f, c2, x2)
                            hp < 4f -> Triple(0f, x2, c2)
                            hp < 5f -> Triple(x2, 0f, c2)
                            else -> Triple(c2, 0f, x2)
                        }
                        r = (rr + m2).coerceIn(0f, 1f)
                        g = (gg + m2).coerceIn(0f, 1f)
                        b = (bb + m2).coerceIn(0f, 1f)
                    }
                }
            }

            // Film grain
            if (grain > 0.01f) {
                var z = i xor seedBase
                z = (z xor (z ushr 16)) * 0x45d9f3b
                z = (z xor (z ushr 16)) * 0x45d9f3b
                z = z xor (z ushr 16)
                val n = ((z and 0xFF) - 128) / 128f
                val delta = n * grain * 0.14f
                r = (r + delta).coerceIn(0f, 1f)
                g = (g + delta).coerceIn(0f, 1f)
                b = (b + delta).coerceIn(0f, 1f)
            }

            val rOut = (r * 255f).roundToInt().coerceIn(0, 255)
            val gOut = (g * 255f).roundToInt().coerceIn(0, 255)
            val bOut = (b * 255f).roundToInt().coerceIn(0, 255)
            px[i] = a or (rOut shl 16) or (gOut shl 8) or bOut
        }

        if (sharpen > 0.01f) {
            sharpenInt(px, w, h, sharpen * 1.4f)
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        if (vig > 0.01f) {
            drawVignetteOn(Canvas(out), w.toFloat(), h.toFloat(), vig)
        }
        return out
    }

    internal fun buildCurveLut(p: JSONObject, curve: String): FloatArray? {
        val pts = mutableListOf<Pair<Float, Float>>()
        for (n in 0 until 8) {
            if (p.has("$curve.$n.x") && p.has("$curve.$n.y")) {
                pts.add(p.optDouble("$curve.$n.x").toFloat().coerceIn(0f, 1f) to p.optDouble("$curve.$n.y").toFloat().coerceIn(0f, 1f))
            }
        }
        if (pts.size < 2) return null
        pts.sortBy { it.first }
        // Identity check
        if (pts.size == 2 && abs(pts[0].first) < 1e-3f && abs(pts[0].second) < 1e-3f &&
            abs(pts[1].first - 1f) < 1e-3f && abs(pts[1].second - 1f) < 1e-3f
        ) {
            return null
        }
        val n = pts.size
        val d = FloatArray(n - 1)
        for (i in 0 until n - 1) {
            val dx = (pts[i + 1].first - pts[i].first).coerceAtLeast(1e-6f)
            d[i] = (pts[i + 1].second - pts[i].second) / dx
        }
        val m = FloatArray(n) { i ->
            when (i) {
                0 -> d[0]
                n - 1 -> d[n - 2]
                else -> if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) * 0.5f
            }
        }
        for (i in 0 until n - 1) {
            if (d[i] == 0f) {
                m[i] = 0f
                m[i + 1] = 0f
            } else {
                val a = m[i] / d[i]
                val b = m[i + 1] / d[i]
                val h = a * a + b * b
                if (h > 9f) {
                    val t = 3f / sqrt(h)
                    m[i] = t * a * d[i]
                    m[i + 1] = t * b * d[i]
                }
            }
        }
        return FloatArray(256) { k ->
            val x = k / 255f
            when {
                x <= pts.first().first -> pts.first().second
                x >= pts.last().first -> pts.last().second
                else -> {
                    var seg = 0
                    for (j in 0 until n - 1) {
                        if (x <= pts[j + 1].first) {
                            seg = j
                            break
                        }
                    }
                    val dx = (pts[seg + 1].first - pts[seg].first).coerceAtLeast(1e-6f)
                    val t = (x - pts[seg].first) / dx
                    val t2 = t * t
                    val t3 = t2 * t
                    ((2 * t3 - 3 * t2 + 1) * pts[seg].second +
                        (t3 - 2 * t2 + t) * dx * m[seg] +
                        (-2 * t3 + 3 * t2) * pts[seg + 1].second +
                        (t3 - t2) * dx * m[seg + 1]).coerceIn(0f, 1f)
                }
            }
        }
    }

    // ── Common Image Ops ──

    fun sharpenBitmap(src: Bitmap, amount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        sharpenInt(px, w, h, amount)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }

    fun sharpenInt(px: IntArray, w: Int, h: Int, amount: Float) {
        if (w < 3 || h < 3 || amount <= 0.01f) return
        val copy = borrowPx2(w * h)
        System.arraycopy(px, 0, copy, 0, w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val c = copy[i]
                val u = copy[i - w]
                val d = copy[i + w]
                val l = copy[i - 1]
                val r = copy[i + 1]
                val cr = (c ushr 16) and 0xFF
                val cg = (c ushr 8) and 0xFF
                val cb = c and 0xFF
                val avgR = (((u ushr 16) and 0xFF) + ((d ushr 16) and 0xFF) + ((l ushr 16) and 0xFF) + ((r ushr 16) and 0xFF)) shr 2
                val avgG = (((u ushr 8) and 0xFF) + ((d ushr 8) and 0xFF) + ((l ushr 8) and 0xFF) + ((r ushr 8) and 0xFF)) shr 2
                val avgB = ((u and 0xFF) + (d and 0xFF) + (l and 0xFF) + (r and 0xFF)) shr 2
                val nr = (cr + ((cr - avgR) * amount).roundToInt()).coerceIn(0, 255)
                val ng = (cg + ((cg - avgG) * amount).roundToInt()).coerceIn(0, 255)
                val nb = (cb + ((cb - avgB) * amount).roundToInt()).coerceIn(0, 255)
                px[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    /** Separable sliding-window box blur on [px] in-place (2 passes ~ smooth gaussian). */
    fun boxBlurInt(px: IntArray, w: Int, h: Int, radius: Int) {
        if (w < 2 || h < 2 || radius < 1) return
        val rad = radius.coerceIn(1, 32)
        val tmp = borrowPx3(w * h)
        val win = rad * 2 + 1
        // Horizontal pass: px -> tmp
        for (y in 0 until h) {
            val row = y * w
            var sr = 0; var sg = 0; var sb = 0; var sa = 0
            for (k in -rad..rad) {
                val c = px[row + k.coerceIn(0, w - 1)]
                sa += (c ushr 24) and 0xFF
                sr += (c ushr 16) and 0xFF
                sg += (c ushr 8) and 0xFF
                sb += c and 0xFF
            }
            for (x in 0 until w) {
                tmp[row + x] = ((sa / win) shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val cOut = px[row + (x - rad).coerceIn(0, w - 1)]
                val cIn = px[row + (x + rad + 1).coerceIn(0, w - 1)]
                sa += ((cIn ushr 24) and 0xFF) - ((cOut ushr 24) and 0xFF)
                sr += ((cIn ushr 16) and 0xFF) - ((cOut ushr 16) and 0xFF)
                sg += ((cIn ushr 8) and 0xFF) - ((cOut ushr 8) and 0xFF)
                sb += (cIn and 0xFF) - (cOut and 0xFF)
            }
        }
        // Vertical pass: tmp -> px
        for (x in 0 until w) {
            var sr = 0; var sg = 0; var sb = 0; var sa = 0
            for (k in -rad..rad) {
                val c = tmp[k.coerceIn(0, h - 1) * w + x]
                sa += (c ushr 24) and 0xFF
                sr += (c ushr 16) and 0xFF
                sg += (c ushr 8) and 0xFF
                sb += c and 0xFF
            }
            for (y in 0 until h) {
                px[y * w + x] = ((sa / win) shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val cOut = tmp[(y - rad).coerceIn(0, h - 1) * w + x]
                val cIn = tmp[(y + rad + 1).coerceIn(0, h - 1) * w + x]
                sa += ((cIn ushr 24) and 0xFF) - ((cOut ushr 24) and 0xFF)
                sr += ((cIn ushr 16) and 0xFF) - ((cOut ushr 16) and 0xFF)
                sg += ((cIn ushr 8) and 0xFF) - ((cOut ushr 8) and 0xFF)
                sb += (cIn and 0xFF) - (cOut and 0xFF)
            }
        }
    }

    fun blurBitmap(src: Bitmap, radius: Float): Bitmap {
        if (radius < 0.8f) return src
        val down = if (radius > 10f) 4 else if (radius > 4f) 2 else 1
        val sw = (src.width / down).coerceAtLeast(4)
        val sh = (src.height / down).coerceAtLeast(4)
        val small = if (down > 1) Bitmap.createScaledBitmap(src, sw, sh, true) else src.copy(Bitmap.Config.ARGB_8888, true)
        val rSmall = (radius / down).roundToInt().coerceIn(1, 24)
        val count = sw * sh
        val px = borrowPx(count)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        boxBlurInt(px, sw, sh, rSmall)
        boxBlurInt(px, sw, sh, (rSmall / 2).coerceAtLeast(1))
        small.setPixels(px, 0, sw, 0, 0, sw, sh)
        if (down == 1) return small
        return Bitmap.createScaledBitmap(small, src.width, src.height, true).also {
            if (it !== small) small.recycle()
        }
    }

    fun drawVignetteOn(c: Canvas, w: Float, h: Float, amount: Float, warmColor: Int = Color.BLACK) {
        val k = amount.coerceIn(0f, 1.5f)
        val alpha = (k * 205).roundToInt().coerceIn(0, 240)
        val base = warmColor and 0x00FFFFFF
        val grad = RadialGradient(
            w * 0.5f, h * 0.5f, max(w, h) * 0.72f,
            intArrayOf(0x00000000, ((alpha / 3) shl 24) or base, (alpha shl 24) or base),
            floatArrayOf(0.38f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w, h, Paint().apply { shader = grad })
    }

    fun splitTone(
        src: Bitmap,
        shadR: Float, shadG: Float, shadB: Float,
        highR: Float, highG: Float, highB: Float,
        amount: Float = 1f,
        contrast: Float = 1f,
        sat: Float = 1f,
        fade: Float = 0f,
    ): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val k = amount.coerceIn(0f, 1.3f)
        for (i in 0 until count) {
            val c = px[i]
            val a = c and 0xFF000000.toInt()
            val r0 = ((c ushr 16) and 0xFF) / 255f
            val g0 = ((c ushr 8) and 0xFF) / 255f
            val b0 = (c and 0xFF) / 255f

            var r = ((r0 - 0.5f) * (1f + (contrast - 1f) * k) + 0.5f)
            var g = ((g0 - 0.5f) * (1f + (contrast - 1f) * k) + 0.5f)
            var b = ((b0 - 0.5f) * (1f + (contrast - 1f) * k) + 0.5f)

            val lum = (0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0).coerceIn(0f, 1f)
            val sw = (1f - lum) * (1f - lum)
            val hw = lum * lum
            r += (shadR * sw + highR * hw) * k
            g += (shadG * sw + highG * hw) * k
            b += (shadB * sw + highB * hw) * k

            val curLum = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val effSat = 1f + (sat - 1f) * k
            r = curLum + (r - curLum) * effSat
            g = curLum + (g - curLum) * effSat
            b = curLum + (b - curLum) * effSat

            if (fade > 0.001f) {
                val f = fade * k
                r = f + r * (1f - f * 1.15f)
                g = f + g * (1f - f * 1.15f)
                b = f + b * (1f - f * 1.15f)
            }

            px[i] = a or
                ((r.coerceIn(0f, 1f) * 255f).roundToInt() shl 16) or
                ((g.coerceIn(0f, 1f) * 255f).roundToInt() shl 8) or
                (b.coerceIn(0f, 1f) * 255f).roundToInt()
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }
}
