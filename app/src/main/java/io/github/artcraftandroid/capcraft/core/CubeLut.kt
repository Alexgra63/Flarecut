package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.util.LruCache
import java.io.File
import kotlin.math.roundToInt

/** Parsed 1D or 3D `.cube` lookup table with domain bounds. */
internal class CubeLut(
    val is3D: Boolean,
    val size: Int,
    val domainMin: FloatArray,
    val domainMax: FloatArray,
    /** Flattened RGB triplets in 0..1. For 3D: length = size^3 * 3, indexed R-fastest: ((b * size + g) * size + r) * 3. */
    val data: FloatArray,
) {
    fun apply(src: Bitmap, amount: Float): Bitmap {
        val k = amount.coerceIn(0f, 1f)
        if (k <= 0.001f) return src
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val d0r = domainMin[0]
        val d0g = domainMin[1]
        val d0b = domainMin[2]
        val spanR = (domainMax[0] - d0r).let { if (it > 1e-5f) it else 1f }
        val spanG = (domainMax[1] - d0g).let { if (it > 1e-5f) it else 1f }
        val spanB = (domainMax[2] - d0b).let { if (it > 1e-5f) it else 1f }
        val maxIdx = (size - 1).coerceAtLeast(1)
        val inv255 = 1f / 255f
        val invK = 1f - k

        if (!is3D) {
            for (i in 0 until count) {
                val c = px[i]
                val a = c and 0xFF000000.toInt()
                val rIn = ((c ushr 16) and 0xFF) * inv255
                val gIn = ((c ushr 8) and 0xFF) * inv255
                val bIn = (c and 0xFF) * inv255

                val fr = (((rIn - d0r) / spanR).coerceIn(0f, 1f)) * maxIdx
                val fg = (((gIn - d0g) / spanG).coerceIn(0f, 1f)) * maxIdx
                val fb = (((bIn - d0b) / spanB).coerceIn(0f, 1f)) * maxIdx

                val r0 = fr.toInt().coerceIn(0, maxIdx)
                val r1 = (r0 + 1).coerceAtMost(maxIdx)
                val dr = fr - r0
                val g0 = fg.toInt().coerceIn(0, maxIdx)
                val g1 = (g0 + 1).coerceAtMost(maxIdx)
                val dg = fg - g0
                val b0 = fb.toInt().coerceIn(0, maxIdx)
                val b1 = (b0 + 1).coerceAtMost(maxIdx)
                val db = fb - b0

                val lr = data[r0 * 3] + (data[r1 * 3] - data[r0 * 3]) * dr
                val lg = data[g0 * 3 + 1] + (data[g1 * 3 + 1] - data[g0 * 3 + 1]) * dg
                val lb = data[b0 * 3 + 2] + (data[b1 * 3 + 2] - data[b0 * 3 + 2]) * db

                val rOut = ((invK * rIn + k * lr).coerceIn(0f, 1f) * 255f).roundToInt()
                val gOut = ((invK * gIn + k * lg).coerceIn(0f, 1f) * 255f).roundToInt()
                val bOut = ((invK * bIn + k * lb).coerceIn(0f, 1f) * 255f).roundToInt()
                px[i] = a or (rOut shl 16) or (gOut shl 8) or bOut
            }
        } else {
            val s = size
            val s2 = s * s
            for (i in 0 until count) {
                val c = px[i]
                val a = c and 0xFF000000.toInt()
                val rIn = ((c ushr 16) and 0xFF) * inv255
                val gIn = ((c ushr 8) and 0xFF) * inv255
                val bIn = (c and 0xFF) * inv255

                val fr = (((rIn - d0r) / spanR).coerceIn(0f, 1f)) * maxIdx
                val fg = (((gIn - d0g) / spanG).coerceIn(0f, 1f)) * maxIdx
                val fb = (((bIn - d0b) / spanB).coerceIn(0f, 1f)) * maxIdx

                val r0 = fr.toInt().coerceIn(0, maxIdx)
                val r1 = (r0 + 1).coerceAtMost(maxIdx)
                val dr = fr - r0
                val g0 = fg.toInt().coerceIn(0, maxIdx)
                val g1 = (g0 + 1).coerceAtMost(maxIdx)
                val dg = fg - g0
                val b0 = fb.toInt().coerceIn(0, maxIdx)
                val b1 = (b0 + 1).coerceAtMost(maxIdx)
                val db = fb - b0

                val idx000 = (b0 * s2 + g0 * s + r0) * 3
                val idx100 = (b0 * s2 + g0 * s + r1) * 3
                val idx010 = (b0 * s2 + g1 * s + r0) * 3
                val idx110 = (b0 * s2 + g1 * s + r1) * 3
                val idx001 = (b1 * s2 + g0 * s + r0) * 3
                val idx101 = (b1 * s2 + g0 * s + r1) * 3
                val idx011 = (b1 * s2 + g1 * s + r0) * 3
                val idx111 = (b1 * s2 + g1 * s + r1) * 3

                val c00r = data[idx000] + (data[idx100] - data[idx000]) * dr
                val c00g = data[idx000 + 1] + (data[idx100 + 1] - data[idx000 + 1]) * dr
                val c00b = data[idx000 + 2] + (data[idx100 + 2] - data[idx000 + 2]) * dr

                val c10r = data[idx010] + (data[idx110] - data[idx010]) * dr
                val c10g = data[idx010 + 1] + (data[idx110 + 1] - data[idx010 + 1]) * dr
                val c10b = data[idx010 + 2] + (data[idx110 + 2] - data[idx010 + 2]) * dr

                val c01r = data[idx001] + (data[idx101] - data[idx001]) * dr
                val c01g = data[idx001 + 1] + (data[idx101 + 1] - data[idx001 + 1]) * dr
                val c01b = data[idx001 + 2] + (data[idx101 + 2] - data[idx001 + 2]) * dr

                val c11r = data[idx011] + (data[idx111] - data[idx011]) * dr
                val c11g = data[idx011 + 1] + (data[idx111 + 1] - data[idx011 + 1]) * dr
                val c11b = data[idx011 + 2] + (data[idx111 + 2] - data[idx011 + 2]) * dr

                val c0r = c00r + (c10r - c00r) * dg
                val c0g = c00g + (c10g - c00g) * dg
                val c0b = c00b + (c10b - c00b) * dg

                val c1r = c01r + (c11r - c01r) * dg
                val c1g = c01g + (c11g - c01g) * dg
                val c1b = c01b + (c11b - c01b) * dg

                val lr = c0r + (c1r - c0r) * db
                val lg = c0g + (c1g - c0g) * db
                val lb = c0b + (c1b - c0b) * db

                val rOut = ((invK * rIn + k * lr).coerceIn(0f, 1f) * 255f).roundToInt()
                val gOut = ((invK * gIn + k * lg).coerceIn(0f, 1f) * 255f).roundToInt()
                val bOut = ((invK * bIn + k * lb).coerceIn(0f, 1f) * 255f).roundToInt()
                px[i] = a or (rOut shl 16) or (gOut shl 8) or bOut
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }
}

internal object CubeLutCache {
    private val cache = object : LruCache<String, CubeLut>(16) {}

    fun resolve(id: String): Pair<String, CubeLut>? {
        val name = id.removePrefix("look.")
        val file = File(CoreEnv.looksDir, "$name.cube")
        if (!file.isFile) return null
        val key = "${file.absolutePath}|${file.lastModified()}"
        val lut = cache.get(key) ?: parse(file)?.also { cache.put(key, it) } ?: return null
        return key to lut
    }

    fun apply(src: Bitmap, id: String, amount: Float): Bitmap {
        val (_, lut) = resolve(id) ?: return src
        return lut.apply(src, amount)
    }

    fun evict(id: String) {
        val name = id.removePrefix("look.")
        val prefix = File(CoreEnv.looksDir, "$name.cube").absolutePath + "|"
        val snapshot = cache.snapshot()
        for (k in snapshot.keys) {
            if (k.startsWith(prefix)) cache.remove(k)
        }
    }

    fun parse(file: File): CubeLut? {
        var is3D: Boolean? = null
        var size = 0
        val domainMin = floatArrayOf(0f, 0f, 0f)
        val domainMax = floatArrayOf(1f, 1f, 1f)
        var values: FloatArray? = null
        var idx = 0

        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val hash = raw.indexOf('#')
                val line = (if (hash >= 0) raw.substring(0, hash) else raw).trim()
                if (line.isEmpty()) continue
                val parts = line.split(Regex("\\s+"))
                when (parts[0].uppercase()) {
                    "TITLE", "DOMAIN_MIN", "DOMAIN_MAX", "LUT_1D_SIZE", "LUT_3D_SIZE", "LUT_1D_INPUT_RANGE", "LUT_3D_INPUT_RANGE" -> {
                        when (parts[0].uppercase()) {
                            "LUT_3D_SIZE" -> {
                                size = parts.getOrNull(1)?.toIntOrNull() ?: return null
                                if (size !in 2..128) return null
                                is3D = true
                                values = FloatArray(size * size * size * 3)
                            }
                            "LUT_1D_SIZE" -> {
                                size = parts.getOrNull(1)?.toIntOrNull() ?: return null
                                if (size !in 2..16384) return null
                                is3D = false
                                values = FloatArray(size * 3)
                            }
                            "DOMAIN_MIN" -> if (parts.size >= 4) {
                                domainMin[0] = parts[1].toFloatOrNull() ?: 0f
                                domainMin[1] = parts[2].toFloatOrNull() ?: 0f
                                domainMin[2] = parts[3].toFloatOrNull() ?: 0f
                            }
                            "DOMAIN_MAX" -> if (parts.size >= 4) {
                                domainMax[0] = parts[1].toFloatOrNull() ?: 1f
                                domainMax[1] = parts[2].toFloatOrNull() ?: 1f
                                domainMax[2] = parts[3].toFloatOrNull() ?: 1f
                            }
                        }
                    }
                    else -> {
                        if (parts.size >= 3) {
                            val r = parts[0].toFloatOrNull() ?: continue
                            val g = parts[1].toFloatOrNull() ?: continue
                            val b = parts[2].toFloatOrNull() ?: continue
                            val arr = values ?: continue
                            if (idx + 2 < arr.size) {
                                arr[idx++] = r
                                arr[idx++] = g
                                arr[idx++] = b
                            }
                        }
                    }
                }
            }
        }
        val d3 = is3D ?: return null
        val data = values ?: return null
        val expected = if (d3) size * size * size * 3 else size * 3
        if (idx < expected) return null
        return CubeLut(d3, size, domainMin, domainMax, data)
    }
}
