package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class EvaluatedMask(
    val shape: Int,
    val xPct: Double,
    val yPct: Double,
    val widthPct: Double,
    val heightPct: Double,
    val rotDeg: Double,
    val feather: Double,
    val expansion: Double,
    val opacity: Double,
    val round: Double,
    val invert: Boolean,
    val trackId: String,
    val closed: Boolean,
    val points: JSONArray?,
    val lost: Boolean = false,
)

internal object MaskEngine {
    const val MASK_EFFECT_ID = "concat.mask"
    val KEY_PROPS = listOf(
        "mask.x",
        "mask.y",
        "mask.width",
        "mask.height",
        "mask.rotation",
        "mask.feather",
        "mask.expansion",
        "mask.opacity",
        "mask.round",
    )

    private val tlMaskBmp = ThreadLocal<Bitmap?>()

    private fun borrowMaskBitmap(w: Int, h: Int): Bitmap {
        val cur = tlMaskBmp.get()
        if (cur != null && !cur.isRecycled && cur.isMutable && cur.width == w && cur.height == h) {
            cur.eraseColor(Color.TRANSPARENT)
            return cur
        }
        cur?.let { if (!it.isRecycled) it.recycle() }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { tlMaskBmp.set(it) }
    }

    fun isMaskEffectId(id: String): Boolean = id == "concat.mask" || id == "capcraft.mask"

    fun findMaskParams(clip: JSONObject?): JSONObject? {
        if (clip == null) return null
        val ve = clip.optJSONArray("videoEffects")
        if (ve != null) {
            for (i in 0 until ve.length()) {
                val link = ve.optJSONObject(i) ?: continue
                if (isMaskEffectId(link.optString("id"))) return link.optJSONObject("params") ?: JSONObject()
            }
        }
        val fl = clip.optJSONArray("filters")
        if (fl != null) {
            for (i in 0 until fl.length()) {
                val link = fl.optJSONObject(i) ?: continue
                if (isMaskEffectId(link.optString("id"))) return link.optJSONObject("params") ?: JSONObject()
            }
        }
        return clip.optJSONObject("mask")
    }

    fun hasMaskKeyframes(clip: JSONObject?): Boolean {
        val arr = clip?.optJSONArray("keys") ?: return false
        for (i in 0 until arr.length()) {
            val prop = arr.optJSONObject(i)?.optString("property").orEmpty()
            if (prop.startsWith("mask.")) return true
        }
        return false
    }

    fun hasMaskKeyframeAt(clip: JSONObject?, at: Double, tol: Double = 0.015): Boolean {
        val arr = clip?.optJSONArray("keys") ?: return false
        for (i in 0 until arr.length()) {
            val k = arr.optJSONObject(i) ?: continue
            if (k.optString("property").startsWith("mask.") && abs(k.optDouble("at", -1.0) - at) < tol) {
                return true
            }
        }
        return false
    }

    fun evaluateMask(
        p: JSONObject,
        clip: JSONObject?,
        frac: Double,
        state: TimelineState?,
        tSec: Double,
        clipBoxWidthFrac: Double = 1.0,
        clipBoxHeightFrac: Double = 1.0,
        clipRotDeg: Double = 0.0,
    ): EvaluatedMask {
        var x = TimelineState.evalKey(clip ?: JSONObject(), "mask.x", frac, p.optDouble("x", 50.0))
        var y = TimelineState.evalKey(clip ?: JSONObject(), "mask.y", frac, p.optDouble("y", 50.0))
        var width = TimelineState.evalKey(clip ?: JSONObject(), "mask.width", frac, p.optDouble("width", 60.0))
        var height = TimelineState.evalKey(clip ?: JSONObject(), "mask.height", frac, p.optDouble("height", 60.0))
        var rot = TimelineState.evalKey(clip ?: JSONObject(), "mask.rotation", frac, p.optDouble("rotation", 0.0))
        val feather = TimelineState.evalKey(clip ?: JSONObject(), "mask.feather", frac, p.optDouble("feather", 0.0)).coerceIn(0.0, 100.0)
        val expansion = TimelineState.evalKey(clip ?: JSONObject(), "mask.expansion", frac, p.optDouble("expansion", 0.0)).coerceIn(-100.0, 100.0)
        val opacity = TimelineState.evalKey(clip ?: JSONObject(), "mask.opacity", frac, p.optDouble("opacity", 100.0)).coerceIn(0.0, 100.0)
        val round = TimelineState.evalKey(clip ?: JSONObject(), "mask.round", frac, p.optDouble("round", 0.0)).coerceIn(0.0, 100.0)
        val shape = p.optDouble("shape", 2.0).roundToInt()
        val invert = p.optDouble("invert", 0.0) > 0.5
        val trackId = p.optString("trackId")
        val closed = p.optBoolean("closed", true)
        val points = p.optJSONArray("points")

        var lost = false
        var finalOpacity = opacity
        if (trackId.isNotEmpty() && state != null) {
            val trObj = state.extra().optJSONObject("capcraftTracks")?.optJSONObject(trackId)
            if (trObj != null) {
                val sidecar = trObj.optString("sidecar").ifEmpty { "track-$trackId.bin" }
                val td = AnalysisEngine.loadTrack(state.folder, sidecar)
                if (td != null) {
                    val trStart = trObj.optDouble("startSec", 0.0)
                    val trDur = trObj.optDouble("durSec", 1.0).coerceAtLeast(0.01)
                    val trFrac = ((tSec - trStart) / trDur).toFloat().coerceIn(0f, 1f)
                    val ev = td.evaluate(trFrac, 0.35f)
                    lost = ev.lost
                    if (ev.lost && p.optString("trackLostBehavior", "hold") == "hide") {
                        finalOpacity = 0.0
                    } else {
                        val originX = p.optDouble("trackOriginX", trObj.optDouble("anchorCx", 0.5))
                        val originY = p.optDouble("trackOriginY", trObj.optDouble("anchorCy", 0.5))
                        val dxFrame = ev.cx - originX
                        val dyFrame = ev.cy - originY

                        val tl = state.timeline().optJSONObject("video")
                        val fw = tl?.optDouble("width", 1080.0)?.coerceAtLeast(1.0) ?: 1080.0
                        val fh = tl?.optDouble("height", 1920.0)?.coerceAtLeast(1.0) ?: 1920.0
                        val dxPx = dxFrame * fw
                        val dyPx = dyFrame * fh
                        val rRad = Math.toRadians(-clipRotDeg)
                        val cosR = cos(rRad)
                        val sinR = sin(rRad)
                        val rx = dxPx * cosR - dyPx * sinR
                        val ry = dxPx * sinR + dyPx * cosR
                        val cwPx = (clipBoxWidthFrac * fw).coerceAtLeast(1.0)
                        val chPx = (clipBoxHeightFrac * fh).coerceAtLeast(1.0)
                        val axisLock = p.optString("trackAxisLock", "none")
                        if (axisLock != "y") x = (x + (rx / cwPx) * 100.0).coerceIn(-100.0, 200.0)
                        if (axisLock != "x") y = (y + (ry / chPx) * 100.0).coerceIn(-100.0, 200.0)

                        val legacyScaleRot = p.optBoolean("trackFollowScaleRot", false)
                        val followScale = p.optBoolean("trackFollowScale", legacyScaleRot)
                        val followRot = p.optBoolean("trackFollowRot", legacyScaleRot)
                        if (followScale) {
                            val oScale = p.optDouble("trackOriginScale", 1.0).coerceAtLeast(0.1)
                            val sMul = (ev.scale / oScale).coerceIn(0.25, 4.0)
                            width = (width * sMul).coerceIn(1.0, 300.0)
                            height = (height * sMul).coerceIn(1.0, 300.0)
                        }
                        if (followRot) {
                            val oRot = p.optDouble("trackOriginRot", 0.0)
                            rot += (ev.rotDeg - oRot)
                        }
                    }
                }
            }
        }

        return EvaluatedMask(
            shape = shape,
            xPct = x,
            yPct = y,
            widthPct = width,
            heightPct = height,
            rotDeg = rot,
            feather = feather,
            expansion = expansion,
            opacity = finalOpacity,
            round = round,
            invert = invert,
            trackId = trackId,
            closed = closed,
            points = points,
            lost = lost,
        )
    }

    /**
     * Builds the mask shape [Path] in local coordinates centered at (0, 0) for shapes 0..5,
     * OR centered at `(0, 0)` representing `[-w/2..w/2, -h/2..h/2]` for `shape == 6` (Custom).
     * Transform with `translate(cx, cy)` and `rotate(rotDeg)` before drawing onto a `(0..w, 0..h)` canvas.
     */
    fun buildLocalMaskPath(ev: EvaluatedMask, w: Float, h: Float, applyExpansion: Boolean = true): Path {
        val path = Path()
        val expPx = if (applyExpansion) (ev.expansion / 100.0 * min(w, h) * 0.18).toFloat() else 0f
        val hw0 = (ev.widthPct / 200.0 * w).toFloat().coerceAtLeast(2f)
        val hh0 = (ev.heightPct / 200.0 * h).toFloat().coerceAtLeast(2f)
        val reach = hypot(w.toDouble(), h.toDouble()).toFloat() * 1.5f

        when (ev.shape) {
            0 -> {
                // Horizontal split: visible side above local Y = expPx
                path.addRect(-reach, -reach, reach, expPx, Path.Direction.CW)
            }
            1 -> {
                val hh = (hh0 + expPx).coerceAtLeast(2f)
                path.addRect(-reach, -hh, reach, hh, Path.Direction.CW)
            }
            2 -> {
                val hw = (hw0 + expPx).coerceAtLeast(2f)
                val hh = (hh0 + expPx).coerceAtLeast(2f)
                path.addOval(RectF(-hw, -hh, hw, hh), Path.Direction.CW)
            }
            3 -> {
                val hw = (hw0 + expPx).coerceAtLeast(2f)
                val hh = (hh0 + expPx).coerceAtLeast(2f)
                val round = (ev.round / 100.0 * min(hw, hh)).toFloat().coerceIn(0f, min(hw, hh))
                path.addRoundRect(RectF(-hw, -hh, hw, hh), round, round, Path.Direction.CW)
            }
            4 -> {
                val s = (max(hw0, hh0) + expPx).coerceAtLeast(4f)
                buildHeartPath(path, s)
            }
            5 -> {
                val outer = (max(hw0, hh0) + expPx).coerceAtLeast(4f)
                val inner = outer * 0.44f
                for (i in 0 until 10) {
                    val rad = if (i % 2 == 0) outer else inner
                    val a = -PI / 2.0 + i * PI / 5.0
                    val px = (cos(a) * rad).toFloat()
                    val py = (sin(a) * rad).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
            }
            6 -> {
                val pts = ev.points
                val count = pts?.length() ?: 0
                if (count >= 2 && pts != null) {
                    fun ptX(idx: Int, key: String, defKey: String): Float {
                        val o = pts.optJSONObject(idx) ?: return 0f
                        val v = if (o.has(key)) o.optDouble(key, 0.5) else o.optDouble(defKey, 0.5)
                        return ((v - 0.5) * w).toFloat()
                    }
                    fun ptY(idx: Int, key: String, defKey: String): Float {
                        val o = pts.optJSONObject(idx) ?: return 0f
                        val v = if (o.has(key)) o.optDouble(key, 0.5) else o.optDouble(defKey, 0.5)
                        return ((v - 0.5) * h).toFloat()
                    }
                    path.moveTo(ptX(0, "x", "x"), ptY(0, "y", "y"))
                    for (i in 1 until count) {
                        path.cubicTo(
                            ptX(i - 1, "c2x", "x"),
                            ptY(i - 1, "c2y", "y"),
                            ptX(i, "c1x", "x"),
                            ptY(i, "c1y", "y"),
                            ptX(i, "x", "x"),
                            ptY(i, "y", "y"),
                        )
                    }
                    if (ev.closed && count >= 3) {
                        path.cubicTo(
                            ptX(count - 1, "c2x", "x"),
                            ptY(count - 1, "c2y", "y"),
                            ptX(0, "c1x", "x"),
                            ptY(0, "c1y", "y"),
                            ptX(0, "x", "x"),
                            ptY(0, "y", "y"),
                        )
                        path.close()
                    }
                }
            }
        }
        return path
    }

    private fun buildHeartPath(out: Path, halfSpan: Float) {
        // Classic parametric/arc heart matching MaskPanel outline, height = 2 * halfSpan
        val s = 2f * halfSpan
        val r = (kotlin.math.sqrt(2.0) / 4.0).toFloat()
        var started = false
        fun emit(ux: Float, uy: Float) {
            val px = ux * s
            val py = (0.5f - uy) * s
            if (!started) {
                out.moveTo(px, py)
                started = true
            } else {
                out.lineTo(px, py)
            }
        }
        emit(0f, 0f)
        for (k in 0..24) {
            val a = Math.toRadians(-45.0 + k * 7.5).toFloat()
            emit(0.25f + r * cos(a), 0.75f + r * sin(a))
        }
        for (k in 0..24) {
            val a = Math.toRadians(45.0 + k * 7.5).toFloat()
            emit(-0.25f + r * cos(a), 0.75f + r * sin(a))
        }
        out.close()
    }

    fun applyMask(
        src: Bitmap,
        p: JSONObject,
        state: TimelineState? = null,
        clip: JSONObject? = null,
        tSec: Double = 0.0,
        localSec: Double = 0.0,
        clipDurSec: Double = 3.0,
        clipBoxWidthFrac: Double = 1.0,
        clipBoxHeightFrac: Double = 1.0,
        clipRotDeg: Double = 0.0,
    ): Bitmap {
        val frac = (localSec / clipDurSec.coerceAtLeast(0.001)).coerceIn(0.0, 1.0)
        val ev = evaluateMask(p, clip, frac, state, tSec, clipBoxWidthFrac, clipBoxHeightFrac, clipRotDeg)
        if (ev.opacity <= 0.5) return src

        // Unclosed or < 3 points custom path does not mask yet
        if (ev.shape == 6 && (!ev.closed || (ev.points?.length() ?: 0) < 3)) {
            return src
        }

        val iw = src.width
        val ih = src.height
        val w = iw.toFloat()
        val h = ih.toFloat()
        val cx = (ev.xPct / 100.0 * w).toFloat()
        val cy = (ev.yPct / 100.0 * h).toFloat()
        val rot = ev.rotDeg.toFloat()

        var maskBmp = borrowMaskBitmap(iw, ih)
        var ownsMaskBmp = false
        val mc = Canvas(maskBmp)
        mc.save()
        mc.translate(cx, cy)
        mc.rotate(rot)

        val localPath = buildLocalMaskPath(ev, w, h, applyExpansion = true)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        mc.drawPath(localPath, fillPaint)

        // Geometric expansion/contraction for custom bezier paths via round-join stroke
        if (ev.shape == 6 && abs(ev.expansion) > 0.5) {
            val expPx = (ev.expansion / 100.0 * min(w, h) * 0.18).toFloat()
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                strokeWidth = abs(expPx) * 2f
                if (expPx > 0f) {
                    color = Color.WHITE
                } else {
                    color = Color.TRANSPARENT
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                }
            }
            mc.drawPath(localPath, strokePaint)
        }
        mc.restore()

        if (ev.feather > 0.8) {
            val rad = ((ev.feather / 100.0) * min(w, h) * 0.14).toFloat().coerceAtLeast(1f)
            val blurred = PixelEffects.blurBitmap(maskBmp, rad)
            if (blurred !== maskBmp) {
                maskBmp = blurred
                ownsMaskBmp = true
            }
        }

        val count = iw * ih
        val srcPx = PixelEffects.borrowPx(count)
        val maskPx = PixelEffects.borrowPx2(count)
        src.getPixels(srcPx, 0, iw, 0, 0, iw, ih)
        maskBmp.getPixels(maskPx, 0, iw, 0, 0, iw, ih)
        if (ownsMaskBmp && !maskBmp.isRecycled) maskBmp.recycle()

        val op = (ev.opacity / 100.0).toFloat().coerceIn(0f, 1f)
        val inv = ev.invert
        for (i in 0 until count) {
            val sp = srcPx[i]
            val sa = (sp ushr 24) and 0xFF
            if (sa == 0) continue
            var m = ((maskPx[i] ushr 24) and 0xFF) / 255f
            if (inv) m = 1f - m
            val mul = 1f - op * (1f - m)
            val na = (sa * mul).roundToInt().coerceIn(0, 255)
            srcPx[i] = (na shl 24) or (sp and 0x00FFFFFF)
        }

        return Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888).also {
            it.setPixels(srcPx, 0, iw, 0, 0, iw, ih)
        }
    }
}
