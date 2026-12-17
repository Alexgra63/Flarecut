package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal object EffectRenderer {

    fun applyChain(
        src: Bitmap,
        chain: JSONArray?,
        localSec: Double,
        clipDurSec: Double = 3.0,
        state: TimelineState? = null,
        clip: JSONObject? = null,
        tSec: Double = 0.0,
        clipBoxWidthFrac: Double = 1.0,
        clipBoxHeightFrac: Double = 1.0,
        clipRotDeg: Double = 0.0,
    ): Bitmap {
        if (chain == null || chain.length() == 0) return src
        var cur = src
        var owned = false
        var i = 0
        while (i < chain.length()) {
            val link = chain.optJSONObject(i)
            if (link == null) {
                i++
                continue
            }
            val id = link.optString("id")
            val params = link.optJSONObject("params") ?: JSONObject()

            // Coalesce adjacent adjust links (concat.adjust + capcraft.adjust-plus) into a single pass
            if (id == "concat.adjust" || id == "capcraft.adjust-plus") {
                val merged = JSONObject(params.toString())
                var j = i + 1
                while (j < chain.length()) {
                    val nxt = chain.optJSONObject(j)
                    val nid = nxt?.optString("id")
                    if (nid == "concat.adjust" || nid == "capcraft.adjust-plus") {
                        val np = nxt.optJSONObject("params")
                        np?.keys()?.forEach { k -> merged.put(k, np.get(k)) }
                        j++
                    } else {
                        break
                    }
                }
                val next = PixelEffects.applyAdjust(cur, merged, localSec)
                if (next !== cur) {
                    if (owned) cur.recycle()
                    cur = next
                    owned = true
                }
                i = j
                continue
            }

            val next = applySingleEffect(
                cur,
                id,
                params,
                localSec,
                clipDurSec,
                state,
                clip,
                tSec,
                clipBoxWidthFrac,
                clipBoxHeightFrac,
                clipRotDeg,
            )
            if (next !== cur) {
                if (owned) cur.recycle()
                cur = next
                owned = true
            }
            i++
        }
        return cur
    }

    fun applySingleEffect(
        src: Bitmap,
        id: String,
        params: JSONObject,
        localSec: Double,
        clipDurSec: Double = 3.0,
        state: TimelineState? = null,
        clip: JSONObject? = null,
        tSec: Double = 0.0,
        clipBoxWidthFrac: Double = 1.0,
        clipBoxHeightFrac: Double = 1.0,
        clipRotDeg: Double = 0.0,
    ): Bitmap {
        if (id.isEmpty()) return src
        val w = src.width
        val h = src.height
        when (id) {
            "concat.adjust", "capcraft.adjust-plus", "concat.color-wheels", "concat.curves" ->
                return PixelEffects.applyAdjust(src, params, localSec)
            "capcraft.chroma", "concat.chroma", "concat.chroma-key" ->
                return applyChromaKey(src, params)
            "capcraft.mask", "concat.mask" ->
                return MaskEngine.applyMask(
                    src = src,
                    p = params,
                    state = state,
                    clip = clip,
                    tSec = tSec,
                    localSec = localSec,
                    clipDurSec = clipDurSec,
                    clipBoxWidthFrac = clipBoxWidthFrac,
                    clipBoxHeightFrac = clipBoxHeightFrac,
                    clipRotDeg = clipRotDeg,
                )
            "capcraft.feather", "capcraft.feather-edge" ->
                return applyEdgeFeather(src, params.optDouble("amount", 30.0).toFloat())
            "capcraft.straighten" -> {
                val angle = params.optDouble("angle", 0.0).toFloat()
                if (abs(angle) < 0.05f) return src
                val aspect = w.toFloat() / h.toFloat().coerceAtLeast(1f)
                val rad = abs(angle * PI / 180.0)
                val zoom = (abs(cos(rad)) + max(aspect, 1f / aspect) * abs(sin(rad))).toFloat().coerceAtLeast(1f)
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val m = Matrix().apply {
                    postTranslate(-w / 2f, -h / 2f)
                    postRotate(angle)
                    postScale(zoom, zoom)
                    postTranslate(w / 2f, h / 2f)
                }
                c.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
                return out
            }
        }

        // Custom .cube LUT (1D or 3D)
        if (id.startsWith("look.")) {
            val amount = (params.optDouble("amount", 100.0) / 100.0).toFloat().coerceIn(0f, 1.2f)
            return CubeLutCache.apply(src, id, amount)
        }

        // Built-in Filters
        FilterPresets.apply(src, id, params, localSec)?.let { return it }

        // Built-in Video Effects & Intro/Outro
        MotionEffects.apply(src, id, params, localSec, clipDurSec)?.let { return it }

        // Fallback should never be reached for known catalogue items, preserve clean src
        return src
    }

    fun fastBlur(src: Bitmap, radius: Int): Bitmap =
        PixelEffects.blurBitmap(src, radius.toFloat().coerceIn(1f, 50f))

    private fun applyChromaKey(src: Bitmap, p: JSONObject): Bitmap {
        val rawColor = p.optLong("color", 0x00FF00FFL)
        // ChromaPanel stores 0xRRGGBBAA in high 32-bit int/long, or 0xRRGGBB
        val rgb = if (rawColor > 0xFFFFFFL) ((rawColor ushr 8) and 0xFFFFFFL).toInt() else (rawColor and 0xFFFFFFL).toInt()
        val tr = (rgb ushr 16) and 0xFF
        val tg = (rgb ushr 8) and 0xFF
        val tb = rgb and 0xFF
        val sim = (p.optDouble("similarity", 30.0) * 3.8).toFloat().coerceAtLeast(8f)
        val soft = (p.optDouble("softness", 10.0) * 2.8).toFloat().coerceAtLeast(2f)
        val spill = (p.optDouble("spill", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in 0 until count) {
            val col = px[i]
            var r = (col ushr 16) and 0xFF
            var g = (col ushr 8) and 0xFF
            var b = col and 0xFF
            val dist = sqrt(((r - tr) * (r - tr) + (g - tg) * (g - tg) + (b - tb) * (b - tb)).toFloat())
            val a = (col ushr 24) and 0xFF
            val keep = when {
                dist < sim -> 0f
                dist < sim + soft -> ((dist - sim) / soft).coerceIn(0f, 1f)
                else -> 1f
            }
            val newA = (a * keep).roundToInt().coerceIn(0, 255)
            if (spill > 0.05f && keep > 0f && keep < 1f) {
                val luma = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt()
                val despill = (1f - keep) * spill * 0.75f
                r = (r + (luma - r) * despill).roundToInt().coerceIn(0, 255)
                g = (g + (luma - g) * despill).roundToInt().coerceIn(0, 255)
                b = (b + (luma - b) * despill).roundToInt().coerceIn(0, 255)
            }
            px[i] = (newA shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }

    private fun applyEdgeFeather(src: Bitmap, amount: Float): Bitmap {
        if (amount <= 0.5f) return src
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val inset = min(w, h) * (amount / 100f) * 0.28f
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = RadialGradient(
                w / 2f, h / 2f, max(w, h) * 0.55f,
                intArrayOf(Color.WHITE, Color.WHITE, Color.TRANSPARENT),
                floatArrayOf(0f, (1f - inset / max(w, h)).coerceIn(0.25f, 0.96f), 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w, h, p)
        return out
    }

    fun blendToPorterDuff(blend: String): PorterDuff.Mode = when (blend) {
        "screen" -> PorterDuff.Mode.SCREEN
        "darken" -> PorterDuff.Mode.DARKEN
        "overlay" -> PorterDuff.Mode.OVERLAY
        "multiply", "linearBurn" -> PorterDuff.Mode.MULTIPLY
        "lighten" -> PorterDuff.Mode.LIGHTEN
        "add" -> PorterDuff.Mode.ADD
        else -> PorterDuff.Mode.SRC_OVER
    }

    fun drawWithTransition(
        canvas: Canvas,
        bmp: Bitmap,
        dest: RectF,
        paint: Paint,
        transitionId: String,
        progress: Float,
    ) {
        val p = progress.coerceIn(0f, 1f)
        if (p >= 0.999f || transitionId.isEmpty()) {
            canvas.drawBitmap(bmp, null, dest, paint)
            return
        }
        val low = transitionId.lowercase()
        canvas.save()
        when {
            "wipe" in low || "slide" in low -> {
                canvas.clipRect(dest.left, dest.top, dest.left + dest.width() * p, dest.bottom)
                canvas.drawBitmap(bmp, null, dest, paint)
            }
            "zoom" in low -> {
                val s = 0.65f + 0.35f * p
                canvas.scale(s, s, dest.centerX(), dest.centerY())
                paint.alpha = (paint.alpha * p).roundToInt()
                canvas.drawBitmap(bmp, null, dest, paint)
            }
            "spin" in low -> {
                canvas.rotate((1f - p) * 90f, dest.centerX(), dest.centerY())
                paint.alpha = (paint.alpha * p).roundToInt()
                canvas.drawBitmap(bmp, null, dest, paint)
            }
            else -> {
                paint.alpha = (paint.alpha * p).roundToInt()
                canvas.drawBitmap(bmp, null, dest, paint)
            }
        }
        canvas.restore()
    }
}
