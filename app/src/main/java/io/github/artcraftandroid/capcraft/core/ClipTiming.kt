package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

internal object ClipTiming {
    /** Maps clip-local timeline seconds [localSec] into source media microseconds, honoring trim, speed, speedCurve and reverse. */
    fun sourceTimeUs(c: JSONObject, localSec: Double, mediaDurSec: Double = 0.0): Long {
        val dur = c.optDouble("duration", 0.0).coerceAtLeast(0.001)
        val clampedLocal = localSec.coerceIn(0.0, dur)
        val srcStart = c.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
        val speed = c.optDouble("speed", 1.0).coerceIn(0.05, 32.0)
        val totalSrcSpan = (dur * speed).coerceAtLeast(0.001)
        val curve = c.optJSONArray("speedCurve")
        val frac = (clampedLocal / dur).coerceIn(0.0, 1.0)
        val elapsedSrc = if (curve != null && curve.length() >= 2) {
            evalCurveSpan(curve, frac, totalSrcSpan)
        } else {
            clampedLocal * speed
        }
        val offset = if (c.optBoolean("reversed", false)) {
            (totalSrcSpan - elapsedSrc).coerceIn(0.0, totalSrcSpan)
        } else {
            elapsedSrc
        }
        var srcSec = srcStart + offset
        if (mediaDurSec > 0.05) {
            srcSec = srcSec.coerceIn(0.0, max(0.0, mediaDurSec - 0.015))
        }
        return secToUs(srcSec)
    }

    /** Integrates piecewise-linear speed curve over [0..frac] and normalizes across [totalSrcSpan]. */
    private fun evalCurveSpan(curve: JSONArray, frac: Double, totalSrcSpan: Double): Double {
        val n = curve.length()
        val pts = ArrayList<Pair<Double, Double>>(n)
        for (i in 0 until n) {
            val o = curve.optJSONObject(i) ?: continue
            pts.add(o.optDouble("at", 0.0).coerceIn(0.0, 1.0) to o.optDouble("speed", 1.0).coerceIn(0.05, 16.0))
        }
        if (pts.size < 2) return frac * totalSrcSpan
        pts.sortBy { it.first }
        var totalArea = 0.0
        for (i in 1 until pts.size) {
            val (t0, s0) = pts[i - 1]
            val (t1, s1) = pts[i]
            totalArea += max(0.0, t1 - t0) * (s0 + s1) * 0.5
        }
        if (totalArea <= 1e-6) return frac * totalSrcSpan

        var partial = 0.0
        for (i in 1 until pts.size) {
            val (t0, s0) = pts[i - 1]
            val (t1, s1) = pts[i]
            if (frac <= t0) break
            val dt = max(1e-6, t1 - t0)
            if (frac >= t1) {
                partial += (t1 - t0) * (s0 + s1) * 0.5
            } else {
                val u = (frac - t0) / dt
                val su = s0 + (s1 - s0) * u
                partial += (frac - t0) * (s0 + su) * 0.5
                break
            }
        }
        return (partial / totalArea).coerceIn(0.0, 1.0) * totalSrcSpan
    }

    /** Computes a deterministic key representing clip trim/speed/reverse for analysis cache invalidation. */
    fun timingSignature(c: JSONObject): String {
        val srcStart = (c.optDouble("sourceStart", 0.0) * 1000).toLong()
        val dur = (c.optDouble("duration", 0.0) * 1000).toLong()
        val speed = (c.optDouble("speed", 1.0) * 1000).toLong()
        val rev = if (c.optBoolean("reversed", false)) 1 else 0
        val curve = c.optJSONArray("speedCurve")?.toString().orEmpty()
        return "$srcStart:$dur:$speed:$rev:${curve.hashCode()}"
    }
}
