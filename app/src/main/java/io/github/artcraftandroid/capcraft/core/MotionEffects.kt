package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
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

/**
 * Distinct per-ID video effects, stylized/retro/split/blur/film passes,
 * and time-animated effects (playing animates smoothly; paused shows deterministic frame).
 */
internal object MotionEffects {

    fun apply(src: Bitmap, id: String, p: JSONObject, timeSec: Double, clipDurSec: Double): Bitmap? {
        val w = src.width
        val h = src.height
        val t = timeSec.coerceAtLeast(0.0)
        return when (id) {
            // ── Motion ──
            "capcraft.shake" -> {
                val amtPx = p.optDouble("amount", 20.0).toFloat().coerceIn(0f, 80f)
                if (amtPx < 0.5f) return src
                val speed = p.optDouble("speed", 5.0).coerceIn(0.2, 12.0)
                val scale = amtPx * (min(w, h) / 720f).coerceAtLeast(0.25f)
                val phase = t * speed * 2.0 * PI
                val dx = (sin(phase * 1.7) * 0.65 + cos(phase * 2.9) * 0.35).toFloat() * scale
                val dy = (cos(phase * 1.3) * 0.65 + sin(phase * 2.3) * 0.35).toFloat() * scale
                val rot = sin(phase * 1.1).toFloat() * (amtPx / 80f) * 3.5f
                val zoom = 1f + (amtPx / 80f) * 0.14f
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val m = Matrix().apply {
                    postTranslate(-w / 2f, -h / 2f)
                    postScale(zoom, zoom)
                    postRotate(rot)
                    postTranslate(w / 2f + dx, h / 2f + dy)
                }
                Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
                out
            }
            "capcraft.pulse" -> {
                val amt = (p.optDouble("amount", 15.0) / 100.0).toFloat().coerceIn(0f, 0.8f)
                if (amt < 0.005f) return src
                val speed = p.optDouble("speed", 1.0).coerceIn(0.1, 8.0)
                val beat = (t * speed) % 1.0
                val envelope = expDecay(beat, 4.2).toFloat()
                val z = 1f + amt * envelope
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val m = Matrix().apply {
                    postScale(z, z, w / 2f, h / 2f)
                }
                Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
                out
            }
            "capcraft.swing" -> {
                val maxDeg = p.optDouble("angle", 8.0).toFloat().coerceIn(0f, 35f)
                if (maxDeg < 0.2f) return src
                val speed = p.optDouble("speed", 1.0).coerceIn(0.1, 6.0)
                val deg = (sin(t * speed * 2.0 * PI) * maxDeg).toFloat()
                val zoom = 1f + abs(sin(Math.toRadians(maxDeg.toDouble()))).toFloat() * 0.55f
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val m = Matrix().apply {
                    postTranslate(-w / 2f, -h / 2f)
                    postScale(zoom, zoom)
                    postRotate(deg)
                    postTranslate(w / 2f, h / 2f)
                }
                Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
                out
            }
            "capcraft.zoom-in" -> {
                val rate = (p.optDouble("rate", 6.0) / 100.0).toFloat().coerceIn(0f, 0.5f)
                val z = (1f + rate * t.toFloat()).coerceIn(1f, 3.0f)
                if (z <= 1.002f) return src
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(out).drawBitmap(src, Matrix().apply { postScale(z, z, w / 2f, h / 2f) }, Paint(Paint.FILTER_BITMAP_FLAG))
                out
            }

            // ── Light & Party ──
            "capcraft.flash" -> {
                val amt = (p.optDouble("amount", 70.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = p.optDouble("speed", 1.0).coerceIn(0.1, 8.0)
                val phase = (t * speed) % 1.0
                val pulse = expDecay(phase, 6.5).toFloat() * amt
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                Canvas(out).drawColor(Color.argb((pulse * 220).roundToInt().coerceIn(0, 255), 255, 255, 255))
                out
            }
            "capcraft.blink" -> {
                val amt = (p.optDouble("amount", 85.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = p.optDouble("speed", 2.0).coerceIn(0.2, 12.0)
                val wave = (0.5 + 0.5 * cos(t * speed * 2.0 * PI)).toFloat()
                val dark = amt * (1f - wave)
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                Canvas(out).drawColor(Color.argb((dark * 240).roundToInt().coerceIn(0, 255), 0, 0, 0))
                out
            }
            "concat.bloom-pulse" -> {
                val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1.5f)
                if (amt < 0.01f) return src
                val speed = p.optDouble("speed", 2.0).coerceIn(0.2, 8.0)
                val pulse = (0.35f + 0.65f * ((0.5 + 0.5 * sin(t * speed * 2.0 * PI)).toFloat())).coerceIn(0f, 1f)
                softBloom(src, amt * pulse * 1.1f, 18f)
            }
            "capcraft.light-leak" -> {
                val amt = (p.optDouble("amount", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = (p.optDouble("speed", 40.0) / 40.0).coerceIn(0.05, 3.0)
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(out)
                val x1 = (0.18f + 0.65f * (0.5f + 0.5f * sin(t * speed * 1.3).toFloat())) * w
                val y1 = (0.20f + 0.50f * (0.5f + 0.5f * cos(t * speed * 0.9).toFloat())) * h
                val r = max(w, h) * 0.68f
                val alpha = (amt * 195).roundToInt().coerceIn(0, 235)
                c.drawRect(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    Paint().apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        shader = RadialGradient(
                            x1, y1, r,
                            intArrayOf(Color.argb(alpha, 255, 165, 65), Color.argb(alpha / 2, 255, 68, 92), 0),
                            floatArrayOf(0f, 0.48f, 1f),
                            Shader.TileMode.CLAMP,
                        )
                    },
                )
                out
            }
            "capcraft.disco-lights" -> {
                val amt = (p.optDouble("amount", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = (p.optDouble("speed", 50.0) / 25.0).coerceIn(0.1, 5.0)
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(out)
                val pnt = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN) }
                val cols = intArrayOf(0xFF00E5FF.toInt(), 0xFFFF2A85.toInt(), 0xFFFFE200.toInt(), 0xFF8A2BE2.toInt())
                for (i in 0 until 4) {
                    val ang = t * speed * (1.2 + i * 0.4) + i * PI * 0.5
                    val sx = w * (0.5f + 0.35f * cos(ang).toFloat())
                    val sy = h * (0.5f + 0.35f * sin(ang * 1.1).toFloat())
                    val base = cols[i] and 0x00FFFFFF
                    val a = (amt * 165).roundToInt().coerceIn(0, 220)
                    pnt.shader = RadialGradient(
                        sx, sy, max(w, h) * 0.45f,
                        intArrayOf((a shl 24) or base, 0),
                        floatArrayOf(0f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), pnt)
                }
                out
            }
            "capcraft.spotlight" -> {
                val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = (p.optDouble("speed", 50.0) / 35.0).coerceIn(0.05, 4.0)
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                val sx = w * (0.5f + 0.22f * sin(t * speed * 1.4).toFloat())
                val sy = h * (0.45f + 0.16f * cos(t * speed * 0.9).toFloat())
                val r = min(w, h) * (0.56f - 0.16f * amt)
                val dark = (amt * 225).roundToInt().coerceIn(0, 240)
                Canvas(out).drawRect(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    Paint().apply {
                        shader = RadialGradient(
                            sx, sy, r.coerceAtLeast(10f),
                            intArrayOf(0x00000000, Color.argb(dark / 3, 0, 0, 0), Color.argb(dark, 0, 0, 0)),
                            floatArrayOf(0.30f, 0.72f, 1f),
                            Shader.TileMode.CLAMP,
                        )
                    },
                )
                out
            }
            "capcraft.light-sweep" -> {
                val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = (p.optDouble("speed", 50.0) / 45.0).coerceIn(0.1, 4.0)
                val pos = ((t * speed * 0.65) % 1.4 - 0.2).toFloat()
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                val cx = pos * w
                val band = w * 0.32f
                val alpha = (amt * 205).roundToInt().coerceIn(0, 235)
                Canvas(out).drawRect(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    Paint().apply {
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                        shader = LinearGradient(
                            cx - band, 0f, cx + band, h * 0.35f,
                            intArrayOf(0, Color.argb(alpha, 255, 245, 215), 0),
                            floatArrayOf(0f, 0.5f, 1f),
                            Shader.TileMode.CLAMP,
                        )
                    },
                )
                out
            }

            // ── Distort & Optical ──
            "capcraft.glitch" -> {
                val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                applyGlitch(src, amt, t)
            }
            "concat.chromatic-aberration" -> {
                val shiftPx = p.optDouble("shift", 4.0).toFloat().coerceIn(0f, 32f)
                if (shiftPx < 0.3f) return src
                applyChromaticAberration(src, (shiftPx * (min(w, h) / 720f).coerceAtLeast(0.4f)).roundToInt().coerceAtLeast(1))
            }
            "capcraft.wave" -> {
                val amt = p.optDouble("amount", 16.0).toFloat().coerceIn(0f, 60f)
                if (amt < 0.5f) return src
                val speed = p.optDouble("speed", 1.5).coerceIn(0.0, 6.0)
                applyWave(src, amt * (w / 720f).coerceAtLeast(0.35f), t * speed * 3.0)
            }
            "concat.fisheye" -> {
                val strength = (p.optDouble("strength", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (strength < 0.01f) return src
                applyFisheye(src, strength)
            }
            "concat.pixelate" -> {
                val sz = p.optDouble("size", 16.0).toInt().coerceIn(2, 64)
                val block = max(2, (sz * (min(w, h) / 720f).coerceAtLeast(0.35f)).roundToInt())
                val sw = (w / block).coerceAtLeast(4)
                val sh = (h / block).coerceAtLeast(4)
                val small = Bitmap.createScaledBitmap(src, sw, sh, false)
                Bitmap.createScaledBitmap(small, w, h, false).also { if (it !== small) small.recycle() }
            }

            // ── Blur ──
            "concat.gaussian-blur" -> {
                val radius = p.optDouble("radius", 10.0).toFloat().coerceIn(0f, 50f)
                if (radius < 0.5f) return src
                PixelEffects.blurBitmap(src, radius * (min(w, h) / 720f).coerceAtLeast(0.4f))
            }
            "concat.motion-blur" -> {
                val len = p.optDouble("length", 18.0).toFloat().coerceIn(0f, 60f)
                val angDeg = p.optDouble("angle", 0.0)
                if (len < 1f) return src
                applyDirectionalBlur(src, len * (min(w, h) / 720f).coerceAtLeast(0.4f), angDeg)
            }

            // ── Split & Mirror ──
            "capcraft.mirror" -> {
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val hw = w / 2f
                c.save()
                c.clipRect(0f, 0f, hw, h.toFloat())
                c.drawBitmap(src, 0f, 0f, null)
                c.restore()
                c.save()
                c.clipRect(hw, 0f, w.toFloat(), h.toFloat())
                c.scale(-1f, 1f, hw, h / 2f)
                c.drawBitmap(src, 0f, 0f, null)
                c.restore()
                out
            }
            "capcraft.split-screen" -> {
                val panels = p.optDouble("panels", 3.0).roundToInt().coerceIn(2, 6)
                val cols = if (panels <= 2) 2 else if (panels <= 4) 2 else 3
                val rows = ((panels + cols - 1) / cols).coerceAtLeast(1)
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val cw = w.toFloat() / cols
                val ch = h.toFloat() / rows
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                for (r in 0 until rows) {
                    for (col in 0 until cols) {
                        val dest = RectF(col * cw, r * ch, (col + 1) * cw, (r + 1) * ch)
                        c.drawBitmap(src, null, dest, paint)
                    }
                }
                out
            }
            "capcraft.kaleidoscope" -> {
                val segs = p.optDouble("segments", 6.0).roundToInt().coerceIn(3, 12)
                val speed = p.optDouble("speed", 0.3)
                applyKaleidoscope(src, segs, (t * speed * 0.5).toFloat())
            }

            // ── Retro & Film & Stylize ──
            "capcraft.vhs" -> {
                val amt = (p.optDouble("amount", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                applyVhs(src, amt, amt, t)
            }
            "capcraft.old-film" -> {
                val tone = (p.optDouble("tone", 80.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val grain = (p.optDouble("grain", 35.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val sepia = PixelEffects.splitTone(src, 0.12f * tone, 0.03f * tone, -0.10f * tone, 0.18f * tone, 0.08f * tone, -0.14f * tone, amount = 1f, contrast = 1.16f, sat = (1f - 0.85f * tone).coerceIn(0.08f, 1f), fade = 0.12f * tone)
                val out = PixelEffects.applyAdjust(sepia, JSONObject().put("grain", (grain * 85f).toDouble()).put("vignette", (tone * 55f).toDouble()), t)
                if (out !== sepia) sepia.recycle()
                drawScratches(out, tone, t)
                out
            }
            "capcraft.rainbow" -> {
                val amt = (p.optDouble("amount", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val speed = p.optDouble("speed", 0.4)
                applyRainbow(src, amt, (t * speed).toFloat())
            }
            "capcraft.invert" -> {
                val amt = (p.optDouble("amount", 100.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                val inv = 1f - 2f * amt
                val cm = ColorMatrix(
                    floatArrayOf(
                        inv, 0f, 0f, 0f, 255f * amt,
                        0f, inv, 0f, 0f, 255f * amt,
                        0f, 0f, inv, 0f, 255f * amt,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                )
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(out).drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) })
                out
            }
            "capcraft.letterbox" -> {
                val pct = (p.optDouble("size", 12.0) / 100.0).toFloat().coerceIn(0f, 0.35f)
                if (pct < 0.005f) return src
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                val c = Canvas(out)
                val bar = h * pct
                val paint = Paint().apply { color = Color.BLACK }
                c.drawRect(0f, 0f, w.toFloat(), bar, paint)
                c.drawRect(0f, h - bar, w.toFloat(), h.toFloat(), paint)
                out
            }
            "concat.vignette" -> {
                val str = (p.optDouble("strength", 50.0) / 100.0).toFloat().coerceIn(0f, 1.3f)
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                PixelEffects.drawVignetteOn(Canvas(out), w.toFloat(), h.toFloat(), str)
                out
            }
            "concat.film-grain" -> {
                val amt = (p.optDouble("amount", 12.0) / 40.0 * 100.0).coerceIn(0.0, 100.0)
                PixelEffects.applyAdjust(src, JSONObject().put("grain", amt), t)
            }
            "concat.glow" -> {
                val amt = (p.optDouble("amount", 45.0) / 100.0).toFloat().coerceIn(0f, 1.3f)
                softBloom(src, amt, 18f)
            }
            "concat.posterize" -> {
                val levels = p.optDouble("levels", 4.0).roundToInt().coerceIn(2, 12)
                applyPosterize(src, levels)
            }
            "concat.halation" -> {
                val thresh = (p.optDouble("threshold", 55.0) / 100.0).toFloat().coerceIn(0.15f, 0.96f)
                val rad = p.optDouble("radius", 22.0).toFloat().coerceIn(4f, 60f)
                val amt = (p.optDouble("amount", 45.0) / 100.0).toFloat().coerceIn(0f, 1.2f)
                val tint = (p.optDouble("tint", 0.0) / 100.0).toFloat().coerceIn(-1f, 1f)
                applyHighlightBloom(src, thresh, rad, amt, rMul = 1.0f, gMul = (0.36f + tint * 0.16f).coerceIn(0.1f, 0.7f), bMul = 0.14f)
            }
            "concat.corona" -> {
                val thresh = (p.optDouble("threshold", 60.0) / 100.0).toFloat().coerceIn(0.15f, 0.96f)
                val rad = p.optDouble("radius", 18.0).toFloat().coerceIn(4f, 60f)
                val amt = (p.optDouble("amount", 55.0) / 100.0).toFloat().coerceIn(0f, 1.2f)
                val cool = (p.optDouble("cool", 70.0) / 100.0).toFloat().coerceIn(0f, 1f)
                applyHighlightBloom(src, thresh, rad, amt, rMul = 1f - 0.55f * cool, gMul = 0.72f + 0.18f * cool, bMul = 0.50f + 0.50f * cool)
            }
            "capcraft.crt" -> {
                val amt = (p.optDouble("amount", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (amt < 0.01f) return src
                applyCrt(src, amt, t)
            }
            "capcraft.comic-ink" -> {
                val amt = (p.optDouble("amount", 70.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val levels = p.optDouble("levels", 5.0).roundToInt().coerceIn(2, 8)
                applyComicInk(src, levels, amt)
            }
            "concat.halftone" -> {
                val sz = p.optDouble("size", 6.0).toFloat().coerceIn(4f, 40f)
                applyHalftone(src, max(3f, sz * (min(w, h) / 720f).coerceAtLeast(0.45f)))
            }
            "capcraft.paper" -> {
                val amt = (p.optDouble("amount", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
                applyPaper(src, amt)
            }
            "capcraft.neon-edges" -> {
                val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val speed = (p.optDouble("speed", 50.0) / 50.0).coerceIn(0.0, 3.0)
                applyNeonEdges(src, amt, t * speed)
            }
            "capcraft.dreamy" -> {
                val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val speed = (p.optDouble("speed", 50.0) / 50.0).coerceIn(0.0, 3.0)
                val breath = (0.75f + 0.25f * sin(t * speed * 2.2).toFloat()) * amt
                val tinted = PixelEffects.splitTone(src, 0.05f * breath, 0.01f, 0.09f * breath, 0.11f * breath, 0.06f * breath, 0.12f * breath, amount = 1f, contrast = 0.88f, sat = 1.08f, fade = 0.10f * breath)
                val out = softBloom(tinted, 0.72f * breath, 20f)
                if (out !== tinted) tinted.recycle()
                out
            }
            "capcraft.confetti" -> drawParticles(src, "confetti", p, t)
            "capcraft.twinkle" -> drawParticles(src, "twinkle", p, t)
            "capcraft.bubbles" -> drawParticles(src, "bubbles", p, t)
            "capcraft.snow" -> drawParticles(src, "snow", p, t)
            "capcraft.rain" -> drawParticles(src, "rain", p, t)
            "capcraft.hearts" -> drawParticles(src, "hearts", p, t)

            // ── Color / Cutout / Basic packages in effects.json ──
            "concat.exposure" -> PixelEffects.applyAdjust(src, JSONObject().put("exposure", p.optDouble("stops", 0.0)), t)
            "concat.contrast" -> PixelEffects.applyAdjust(src, JSONObject().put("contrast", p.optDouble("amount", 0.0)), t)
            "concat.saturation" -> PixelEffects.applyAdjust(src, JSONObject().put("saturation", p.optDouble("amount", 0.0)), t)
            "concat.sharpen" -> {
                val amt = p.optDouble("amount", 1.0).toFloat().coerceIn(0f, 3f)
                PixelEffects.sharpenBitmap(src, amt * 0.8f)
            }
            "capcraft.retouch" -> {
                val soften = (p.optDouble("soften", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val brighten = p.optDouble("brighten", 0.0).toDouble()
                val smoothed = if (soften > 0.02f) {
                    val b = PixelEffects.blurBitmap(src, 3f + soften * 6f)
                    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val c = Canvas(out)
                    c.drawBitmap(src, 0f, 0f, null)
                    c.drawBitmap(b, 0f, 0f, Paint().apply { alpha = (soften * 120).roundToInt().coerceIn(0, 150) })
                    if (b !== src) b.recycle()
                    out
                } else src
                if (brighten > 0.5) {
                    val out = PixelEffects.applyAdjust(smoothed, JSONObject().put("brightness", brighten * 0.45).put("shadows", brighten * 0.25), t)
                    if (smoothed !== src && out !== smoothed) smoothed.recycle()
                    out
                } else smoothed
            }
            "capcraft.clean-picture" -> {
                val str = (p.optDouble("strength", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
                if (str < 0.02f) return src
                val blurred = PixelEffects.blurBitmap(src, 2f + str * 4f)
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                c.drawBitmap(src, 0f, 0f, null)
                c.drawBitmap(blurred, 0f, 0f, Paint().apply { alpha = (str * 140).roundToInt().coerceIn(0, 165) })
                if (blurred !== src) blurred.recycle()
                out
            }
            "capcraft.relight" -> applyRelight(src, p)
            "capcraft.outline" -> applyOutline(src, p)
            "concat.luma-key" -> applyLumaKey(src, p)

            // ── Intro & Outro animations ──
            "capcraft.fade-in", "capcraft.flash-in", "capcraft.open-up",
            "capcraft.iris-in", "capcraft.blur-in", "capcraft.zoom-out",
            "capcraft.fade-out", "capcraft.flash-out", "capcraft.close-down",
            "capcraft.iris-out", "capcraft.blur-out", "capcraft.zoom-away",
            -> applyIntroOutro(src, id, p, t, clipDurSec)

            else -> null
        }
    }

    // ── Shared helpers used by FilterPresets & MotionEffects ──

    fun softBloom(src: Bitmap, amount: Float, radius: Float): Bitmap {
        if (amount <= 0.01f) return src
        val blurred = PixelEffects.blurBitmap(src, radius)
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(out).drawBitmap(
            blurred, 0f, 0f,
            Paint().apply {
                alpha = (amount.coerceIn(0f, 1.2f) * 165).roundToInt().coerceIn(0, 225)
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
            },
        )
        if (blurred !== src) blurred.recycle()
        return out
    }

    fun applyVhs(src: Bitmap, amount: Float, lines: Float, timeSec: Double): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val outPx = PixelEffects.borrowPx2(count)
        val shift = max(1, (amount * 14f * (w / 720f).coerceAtLeast(0.4f)).roundToInt())
        val lineStr = lines.coerceIn(0f, 1f)
        val rollY = (((timeSec * 0.45) % 1.0) * h).toInt()
        for (y in 0 until h) {
            val row = y * w
            val waveShift = ((sin(y * 0.09 + timeSec * 14.0) * 3.0 + if (abs(y - rollY) < h / 14) sin((y - rollY) * 0.4) * 14.0 else 0.0) * amount).roundToInt()
            val scanDark = if ((y and 1) == 0) 1f - 0.26f * lineStr else 1f
            for (x in 0 until w) {
                val xr = (x + shift + waveShift).coerceIn(0, w - 1)
                val xg = (x + waveShift).coerceIn(0, w - 1)
                val xb = (x - shift + waveShift).coerceIn(0, w - 1)
                val cr = px[row + xr]
                val cg = px[row + xg]
                val cb = px[row + xb]
                val a = cg and 0xFF000000.toInt()
                val r = (((cr ushr 16) and 0xFF) * scanDark).roundToInt().coerceIn(0, 255)
                val g = (((cg ushr 8) and 0xFF) * scanDark).roundToInt().coerceIn(0, 255)
                val b = ((cb and 0xFF) * scanDark).roundToInt().coerceIn(0, 255)
                outPx[row + x] = a or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(outPx, 0, w, 0, 0, w, h) }
    }

    fun drawDustAndLeak(target: Bitmap, dust: Float, leak: Float, timeSec: Double) {
        val c = Canvas(target)
        val w = target.width.toFloat()
        val h = target.height.toFloat()
        if (leak > 0.02f) {
            val a = (leak.coerceIn(0f, 1f) * 160).roundToInt()
            c.drawRect(
                0f, 0f, w, h,
                Paint().apply {
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                    shader = LinearGradient(
                        0f, 0f, w * 0.65f, h * 0.45f,
                        intArrayOf(Color.argb(a, 255, 130, 45), Color.argb(a / 3, 255, 70, 30), 0),
                        floatArrayOf(0f, 0.45f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                },
            )
        }
        if (dust > 0.02f) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val frame = (timeSec * 12.0).roundToInt()
            val n = (28 * dust).roundToInt().coerceIn(4, 60)
            for (i in 0 until n) {
                val h1 = hash(i * 31 + frame * 17)
                val h2 = hash(i * 97 + frame * 29)
                val h3 = hash(i * 53 + frame * 7)
                val x = (h1 and 0xFFFF) / 65535f * w
                val y = (h2 and 0xFFFF) / 65535f * h
                val rad = (1f + (h3 and 0x7) * 0.45f) * (min(w, h) / 720f).coerceAtLeast(0.5f)
                p.color = Color.argb((dust * 170).roundToInt().coerceIn(30, 220), 255, 244, 224)
                c.drawCircle(x, y, rad, p)
            }
        }
    }

    fun applyComicInk(src: Bitmap, levels: Int, inkStrength: Float): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val step = (levels - 1).coerceIn(1, 8).toFloat()
        val ink = inkStrength.coerceIn(0f, 1.2f)
        for (y in 0 until h) {
            val row = y * w
            val y1 = max(0, y - 1) * w
            val y2 = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val c = px[row + x]
                val r = ((c ushr 16) and 0xFF) / 255f
                val g = ((c ushr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                var qr = (r * step).roundToInt() / step
                var qg = (g * step).roundToInt() / step
                var qb = (b * step).roundToInt() / step
                val l0 = luma(px[row + max(0, x - 1)])
                val l1 = luma(px[row + min(w - 1, x + 1)])
                val l2 = luma(px[y1 + x])
                val l3 = luma(px[y2 + x])
                val edge = hypot((l1 - l0).toDouble(), (l3 - l2).toDouble()).toFloat()
                if (edge > 0.18f && ink > 0.02f) {
                    val darken = (1f - ((edge - 0.18f) * 4.5f * ink).coerceIn(0f, 0.92f))
                    qr *= darken
                    qg *= darken
                    qb *= darken
                }
                out[row + x] = (c and 0xFF000000.toInt()) or
                    ((qr.coerceIn(0f, 1f) * 255f).roundToInt() shl 16) or
                    ((qg.coerceIn(0f, 1f) * 255f).roundToInt() shl 8) or
                    (qb.coerceIn(0f, 1f) * 255f).roundToInt()
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    // ── Private effect implementations ──

    private fun applyGlitch(src: Bitmap, amount: Float, t: Double): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val step = (t * 15.0).roundToInt()
        val maxShift = (amount * w * 0.09f).roundToInt().coerceAtLeast(2)
        val bands = 14
        val bandShifts = IntArray(bands) { b ->
            val r = (hash(b * 71 + step * 37) and 0xFF) / 255f
            if (r > 0.62f) (((hash(b * 13 + step * 11) % 200) - 100) / 100f * maxShift).roundToInt() else 0
        }
        val rgbSplit = max(2, (amount * 14f * (w / 720f).coerceAtLeast(0.4f)).roundToInt())
        for (y in 0 until h) {
            val row = y * w
            val bIdx = ((y * bands) / h).coerceIn(0, bands - 1)
            val s = bandShifts[bIdx]
            for (x in 0 until w) {
                val baseX = (x + s).coerceIn(0, w - 1)
                val xr = (baseX + rgbSplit).coerceIn(0, w - 1)
                val xb = (baseX - rgbSplit).coerceIn(0, w - 1)
                val cr = px[row + xr]
                val cg = px[row + baseX]
                val cb = px[row + xb]
                out[row + x] = (cg and 0xFF000000.toInt()) or
                    (cr and 0x00FF0000) or (cg and 0x0000FF00) or (cb and 0x000000FF)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun applyChromaticAberration(src: Bitmap, shift: Int): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val cx = w * 0.5f
        val cy = h * 0.5f
        for (y in 0 until h) {
            val row = y * w
            val dy = (y - cy) / cy.coerceAtLeast(1f)
            for (x in 0 until w) {
                val dx = (x - cx) / cx.coerceAtLeast(1f)
                val sx = (dx * shift).roundToInt()
                val sy = (dy * shift).roundToInt()
                val rx = (x + sx).coerceIn(0, w - 1)
                val ry = (y + sy).coerceIn(0, h - 1)
                val bx = (x - sx).coerceIn(0, w - 1)
                val by = (y - sy).coerceIn(0, h - 1)
                val cg = px[row + x]
                val cr = px[ry * w + rx]
                val cb = px[by * w + bx]
                out[row + x] = (cg and 0xFF000000.toInt()) or (cr and 0x00FF0000) or (cg and 0x0000FF00) or (cb and 0x000000FF)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun applyWave(src: Bitmap, amp: Float, phase: Double): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val freqY = 2.0 * PI * 3.0 / h.coerceAtLeast(1)
        val freqX = 2.0 * PI * 2.5 / w.coerceAtLeast(1)
        for (y in 0 until h) {
            val sx = (sin(y * freqY + phase) * amp).roundToInt()
            val row = y * w
            for (x in 0 until w) {
                val sy = (cos(x * freqX + phase * 0.8) * amp * 0.45f).roundToInt()
                val nx = (x + sx).coerceIn(0, w - 1)
                val ny = (y + sy).coerceIn(0, h - 1)
                out[row + x] = px[ny * w + nx]
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun applyFisheye(src: Bitmap, strength: Float): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val invR = 1f / hypot(cx, cy).coerceAtLeast(1f)
        val k = 1f + strength * 1.4f
        for (y in 0 until h) {
            val dy = (y - cy) * invR
            val row = y * w
            for (x in 0 until w) {
                val dx = (x - cx) * invR
                val r = hypot(dx, dy).coerceIn(0f, 1.5f)
                val nr = r.pow(k)
                val scale = if (r > 1e-4f) (nr / r) / (1f + strength * 0.35f) else 1f
                val sx = (cx + (x - cx) * scale).roundToInt().coerceIn(0, w - 1)
                val sy = (cy + (y - cy) * scale).roundToInt().coerceIn(0, h - 1)
                out[row + x] = px[sy * w + sx]
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun applyDirectionalBlur(src: Bitmap, length: Float, angleDeg: Double): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val rad = Math.toRadians(angleDeg)
        val ux = cos(rad).toFloat()
        val uy = sin(rad).toFloat()
        val samples = 9
        val half = samples / 2
        val step = length / samples
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0; var sa = 0
                for (k in -half..half) {
                    val sx = (x + k * step * ux).roundToInt().coerceIn(0, w - 1)
                    val sy = (y + k * step * uy).roundToInt().coerceIn(0, h - 1)
                    val c = px[sy * w + sx]
                    sa += (c ushr 24) and 0xFF
                    sr += (c ushr 16) and 0xFF
                    sg += (c ushr 8) and 0xFF
                    sb += c and 0xFF
                }
                out[row + x] = ((sa / samples) shl 24) or ((sr / samples) shl 16) or ((sg / samples) shl 8) or (sb / samples)
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun applyKaleidoscope(src: Bitmap, segments: Int, phaseRot: Float): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val wedge = (2.0 * PI / segments).toFloat()
        val halfWedge = wedge * 0.5f
        for (y in 0 until h) {
            val dy = y - cy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val r = hypot(dx, dy)
                var a = atan2(dy, dx) + phaseRot
                a = ((a % wedge) + wedge) % wedge
                if (a > halfWedge) a = wedge - a
                val sx = (cx + cos(a) * r).roundToInt().coerceIn(0, w - 1)
                val sy = (cy + sin(a) * r).roundToInt().coerceIn(0, h - 1)
                out[row + x] = px[sy * w + sx]
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun applyRainbow(src: Bitmap, amount: Float, hueCycle: Float): Bitmap {
        val w = src.width
        val h = src.height
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val hueDeg = ((hueCycle * 360f) % 360f + 360f) % 360f
        val cols = IntArray(5) { i ->
            val a = (amount * 145).roundToInt().coerceIn(0, 210)
            (Color.HSVToColor(floatArrayOf((hueDeg + i * 72f) % 360f, 0.92f, 1f)) and 0x00FFFFFF) or (a shl 24)
        }
        Canvas(out).drawRect(
            0f, 0f, w.toFloat(), h.toFloat(),
            Paint().apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), cols, null, Shader.TileMode.CLAMP)
            },
        )
        return out
    }

    private fun applyPosterize(src: Bitmap, levels: Int): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val step = (levels - 1).coerceIn(1, 16).toFloat()
        for (i in 0 until count) {
            val c = px[i]
            val r = (((c ushr 16) and 0xFF) / 255f * step).roundToInt() / step
            val g = (((c ushr 8) and 0xFF) / 255f * step).roundToInt() / step
            val b = ((c and 0xFF) / 255f * step).roundToInt() / step
            px[i] = (c and 0xFF000000.toInt()) or
                ((r * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                ((g * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                (b * 255f).roundToInt().coerceIn(0, 255)
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }

    private fun applyHighlightBloom(
        src: Bitmap,
        threshold: Float,
        radius: Float,
        amount: Float,
        rMul: Float,
        gMul: Float,
        bMul: Float,
    ): Bitmap {
        val w = src.width
        val h = src.height
        val down = 2
        val sw = (w / down).coerceAtLeast(8)
        val sh = (h / down).coerceAtLeast(8)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val sc = sw * sh
        val spx = PixelEffects.borrowPx(sc)
        small.getPixels(spx, 0, sw, 0, 0, sw, sh)
        for (i in 0 until sc) {
            val c = spx[i]
            val r = ((c ushr 16) and 0xFF) / 255f
            val g = ((c ushr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            val ex = ((lum - threshold) / (1f - threshold).coerceAtLeast(0.05f)).coerceIn(0f, 1f)
            spx[i] = ((ex * amount.coerceIn(0f, 1.3f) * 255f).roundToInt().coerceIn(0, 255) shl 24) or
                ((r * rMul * 255f).roundToInt().coerceIn(0, 255) shl 16) or
                ((g * gMul * 255f).roundToInt().coerceIn(0, 255) shl 8) or
                (b * bMul * 255f).roundToInt().coerceIn(0, 255)
        }
        PixelEffects.boxBlurInt(spx, sw, sh, (radius / down).roundToInt().coerceIn(2, 24))
        small.setPixels(spx, 0, sw, 0, 0, sw, sh)
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(out).drawBitmap(
            small, null, RectF(0f, 0f, w.toFloat(), h.toFloat()),
            Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN) },
        )
        small.recycle()
        return out
    }

    private fun applyCrt(src: Bitmap, amount: Float, t: Double): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val split = max(1, (amount * 4f).roundToInt())
        val roll = sin(t * 9.0) * 0.04
        for (y in 0 until h) {
            val row = y * w
            val scan = if (y % 3 == 0) 1f - 0.52f * amount else 1f + 0.08f * amount
            val flicker = (1f + roll.toFloat() * amount)
            for (x in 0 until w) {
                val xr = (x + split).coerceIn(0, w - 1)
                val xb = (x - split).coerceIn(0, w - 1)
                val cr = px[row + xr]
                val cg = px[row + x]
                val cb = px[row + xb]
                val r = (((cr ushr 16) and 0xFF) * scan * flicker).roundToInt().coerceIn(0, 255)
                val g = (((cg ushr 8) and 0xFF) * scan * flicker).roundToInt().coerceIn(0, 255)
                val b = ((cb and 0xFF) * scan * flicker).roundToInt().coerceIn(0, 255)
                out[row + x] = (cg and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
        PixelEffects.drawVignetteOn(Canvas(bmp), w.toFloat(), h.toFloat(), amount * 0.7f)
        return bmp
    }

    private fun applyHalftone(src: Bitmap, dotSize: Float): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.rgb(244, 240, 232))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val step = dotSize.coerceIn(3f, 40f)
        var y = step * 0.5f
        while (y < h) {
            val iy = y.roundToInt().coerceIn(0, h - 1)
            var x = step * 0.5f
            while (x < w) {
                val ix = x.roundToInt().coerceIn(0, w - 1)
                val col = px[iy * w + ix]
                val lum = luma(col)
                val rad = step * 0.52f * (1f - lum * 0.92f)
                if (rad > 0.4f) {
                    paint.color = col
                    c.drawCircle(x, y, rad, paint)
                }
                x += step
            }
            y += step
        }
        return out
    }

    private fun applyPaper(src: Bitmap, amount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val c = px[row + x]
                val fiber = (((hash(x * 7 + y * 13) and 0xFF) - 128) / 128f * 0.08f + sin(y * 0.4).toFloat() * 0.025f) * amount
                val r = ((((c ushr 16) and 0xFF) / 255f * 0.96f + 0.04f * amount + fiber) * 255f).roundToInt().coerceIn(0, 255)
                val g = ((((c ushr 8) and 0xFF) / 255f * 0.95f + 0.03f * amount + fiber) * 255f).roundToInt().coerceIn(0, 255)
                val b = (((c and 0xFF) / 255f * 0.90f + 0.01f * amount + fiber) * 255f).roundToInt().coerceIn(0, 255)
                px[row + x] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }

    private fun applyNeonEdges(src: Bitmap, amount: Float, phase: Double): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = PixelEffects.borrowPx2(count)
        val hueShift = ((phase * 90.0) % 360.0 + 360.0).toFloat() % 360f
        for (y in 0 until h) {
            val row = y * w
            val y1 = max(0, y - 1) * w
            val y2 = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val c = px[row + x]
                val gx = luma(px[row + min(w - 1, x + 1)]) - luma(px[row + max(0, x - 1)])
                val gy = luma(px[y2 + x]) - luma(px[y1 + x])
                val edge = (hypot(gx.toDouble(), gy.toDouble()).toFloat() * 3.8f * amount).coerceIn(0f, 1.4f)
                val nCol = Color.HSVToColor(floatArrayOf((hueShift + x * 0.25f + y * 0.15f) % 360f, 1f, 1f))
                val r0 = ((c ushr 16) and 0xFF) / 255f * (1f - 0.55f * amount)
                val g0 = ((c ushr 8) and 0xFF) / 255f * (1f - 0.55f * amount)
                val b0 = (c and 0xFF) / 255f * (1f - 0.55f * amount)
                val r = ((r0 + ((nCol ushr 16) and 0xFF) / 255f * edge) * 255f).roundToInt().coerceIn(0, 255)
                val g = ((g0 + ((nCol ushr 8) and 0xFF) / 255f * edge) * 255f).roundToInt().coerceIn(0, 255)
                val b = ((b0 + (nCol and 0xFF) / 255f * edge) * 255f).roundToInt().coerceIn(0, 255)
                out[row + x] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(out, 0, w, 0, 0, w, h) }
    }

    private fun drawParticles(src: Bitmap, kind: String, p: JSONObject, t: Double): Bitmap {
        val amt = (p.optDouble("amount", 50.0) / 100.0).toFloat().coerceIn(0f, 1f)
        if (amt < 0.01f) return src
        val speed = (p.optDouble("speed", 50.0) / 50.0).coerceIn(0.05, 3.0)
        val sizeScale = (0.45f + (p.optDouble("size", 50.0) / 100.0).toFloat()).coerceIn(0.3f, 2f)
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val baseScale = (min(w, h) / 720f).coerceAtLeast(0.45f) * sizeScale
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val count = (when (kind) {
            "rain" -> (55 * amt).roundToInt()
            "snow" -> (48 * amt).roundToInt()
            "confetti" -> (42 * amt).roundToInt()
            else -> (26 * amt).roundToInt()
        }).coerceIn(4, 70)

        for (i in 0 until count) {
            val h1 = (hash(i * 41 + 3) and 0xFFFF) / 65535f
            val h2 = (hash(i * 89 + 11) and 0xFFFF) / 65535f
            val h3 = (hash(i * 137 + 23) and 0xFFFF) / 65535f
            val vel = (0.35 + 0.55 * h3) * speed
            when (kind) {
                "snow" -> {
                    val x = ((h1 + sin(t * 1.4 + i) * 0.04).toFloat().mod1()) * w
                    val y = ((h2 + t * vel * 0.35).toFloat().mod1()) * h
                    paint.color = Color.argb((175 + 70 * h3).roundToInt(), 255, 255, 255)
                    c.drawCircle(x, y, (3f + 4.5f * h3) * baseScale, paint)
                }
                "rain" -> {
                    val x = ((h1 - t * vel * 0.14).toFloat().mod1()) * w
                    val y = ((h2 + t * vel * 1.15).toFloat().mod1()) * h
                    paint.color = Color.argb(175, 200, 230, 255)
                    paint.strokeWidth = 2.2f * baseScale
                    c.drawLine(x, y, x - 6f * baseScale, y + 26f * baseScale, paint)
                }
                "confetti" -> {
                    val x = ((h1 + sin(t * 2.1 + i) * 0.06).toFloat().mod1()) * w
                    val y = ((h2 + t * vel * 0.48).toFloat().mod1()) * h
                    val palette = intArrayOf(0xFFFFE200.toInt(), 0xFFFF2A85.toInt(), 0xFF00E5FF.toInt(), 0xFF7CFF6B.toInt(), 0xFFFF7A00.toInt())
                    paint.color = palette[i % palette.size]
                    c.save()
                    c.translate(x, y)
                    c.rotate(((t * 180.0 * (0.5 + h3) + i * 37) % 360.0).toFloat())
                    val rw = (6f + 6f * h3) * baseScale
                    c.drawRect(-rw, -rw * 0.45f, rw, rw * 0.45f, paint)
                    c.restore()
                }
                "bubbles" -> {
                    val x = ((h1 + sin(t * 1.1 + i) * 0.05).toFloat().mod1()) * w
                    val y = ((1f - (h2 + t * vel * 0.25).toFloat().mod1())) * h
                    val rad = (10f + 18f * h3) * baseScale
                    paint.style = Paint.Style.FILL
                    paint.color = Color.argb(55, 195, 240, 255)
                    c.drawCircle(x, y, rad, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1.8f * baseScale
                    paint.color = Color.argb(170, 255, 255, 255)
                    c.drawCircle(x, y, rad, paint)
                    paint.style = Paint.Style.FILL
                }
                "hearts" -> {
                    val x = ((h1 + sin(t * 1.6 + i) * 0.05).toFloat().mod1()) * w
                    val y = ((1f - (h2 + t * vel * 0.30).toFloat().mod1())) * h
                    val s = (10f + 12f * h3) * baseScale
                    paint.color = Color.argb(215, 255, (70 + (i % 80)), 135)
                    val path = Path().apply {
                        moveTo(x, y + s * 0.7f)
                        cubicTo(x - s * 1.1f, y - s * 0.1f, x - s * 0.55f, y - s, x, y - s * 0.35f)
                        cubicTo(x + s * 0.55f, y - s, x + s * 1.1f, y - s * 0.1f, x, y + s * 0.7f)
                        close()
                    }
                    c.drawPath(path, paint)
                }
                else -> { // twinkle
                    val x = h1 * w
                    val y = h2 * h
                    val tw = (0.3 + 0.7 * max(0.0, sin(t * speed * 4.5 + i * 1.7))).toFloat()
                    val r = (7f + 12f * h3) * baseScale * tw
                    paint.color = Color.argb((tw * 235).roundToInt(), 255, 250, 225)
                    c.drawLine(x - r, y, x + r, y, paint.apply { strokeWidth = 2.2f * baseScale })
                    c.drawLine(x, y - r, x, y + r, paint)
                    c.drawCircle(x, y, r * 0.25f, paint)
                }
            }
        }
        return out
    }

    private fun drawScratches(target: Bitmap, amt: Float, t: Double) {
        val c = Canvas(target)
        val w = target.width.toFloat()
        val h = target.height.toFloat()
        val frame = (t * 12.0).roundToInt()
        val p = Paint().apply { strokeWidth = 1.4f; color = Color.argb((amt * 120).roundToInt().coerceIn(20, 170), 255, 240, 210) }
        for (i in 0 until 4) {
            val sx = ((hash(i * 37 + frame * 19) and 0xFFFF) / 65535f) * w
            c.drawLine(sx, 0f, sx + ((i - 1.5f) * 3f), h, p)
        }
    }

    private fun applyRelight(src: Bitmap, p: JSONObject): Bitmap {
        val strength = (p.optDouble("strength", 60.0) / 100.0).toFloat().coerceIn(0f, 1f)
        if (strength < 0.01f) return src
        val keyCol = p.optLong("key", 0xFFFFE5CC).toInt()
        val fillCol = p.optLong("fill", 0x8A98B0FF).toInt()
        val angle = Math.toRadians(p.optDouble("angle", -45.0))
        val spot = (p.optDouble("spot", 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val kx = w * 0.5f + cos(angle).toFloat() * w * 0.45f
        val ky = h * 0.5f + sin(angle).toFloat() * h * 0.45f
        val ka = (strength * 155).roundToInt().coerceIn(0, 215)
        val fa = (strength * 95).roundToInt().coerceIn(0, 165)
        c.drawRect(
            0f, 0f, w, h,
            Paint().apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                shader = LinearGradient(
                    kx, ky, w - kx, h - ky,
                    intArrayOf((ka shl 24) or (keyCol and 0x00FFFFFF), (fa shl 24) or (fillCol and 0x00FFFFFF)),
                    null, Shader.TileMode.CLAMP,
                )
            },
        )
        if (spot > 0.05f) {
            PixelEffects.drawVignetteOn(c, w, h, spot * strength * 0.8f)
        }
        return out
    }

    private fun applyOutline(src: Bitmap, p: JSONObject): Bitmap {
        val w = src.width
        val h = src.height
        val widthPx = p.optDouble("width", 8.0).toFloat().coerceIn(1f, 30f)
        val str = (p.optDouble("strength", 90.0) / 100.0).toFloat().coerceIn(0f, 1f)
        val hue = p.optDouble("hue", 190.0).toFloat()
        if (str < 0.02f) return src
        val col = Color.HSVToColor(floatArrayOf(((hue % 360f) + 360f) % 360f, 0.9f, 1f))
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val halo = PixelEffects.borrowPx2(count)
        for (i in 0 until count) {
            val a = (px[i] ushr 24) and 0xFF
            halo[i] = (a shl 24) or (col and 0x00FFFFFF)
        }
        PixelEffects.boxBlurInt(halo, w, h, (widthPx * 0.6f).roundToInt().coerceIn(1, 20))
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(halo, 0, w, 0, 0, w, h)
        Canvas(out).drawBitmap(src, 0f, 0f, Paint().apply { alpha = 255 })
        return out
    }

    private fun applyLumaKey(src: Bitmap, p: JSONObject): Bitmap {
        val thresh = (p.optDouble("threshold", 10.0) / 100.0).toFloat().coerceIn(0f, 1f)
        val soft = (p.optDouble("softness", 10.0) / 100.0).toFloat().coerceIn(0.01f, 0.6f)
        val invert = p.optDouble("invert", 0.0) > 0.5
        val w = src.width
        val h = src.height
        val count = w * h
        val px = PixelEffects.borrowPx(count)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in 0 until count) {
            val c = px[i]
            val l = luma(c)
            val a0 = (c ushr 24) and 0xFF
            val keep = ((l - thresh) / soft).coerceIn(0f, 1f)
            val k = if (invert) 1f - keep else keep
            px[i] = ((a0 * k).roundToInt().coerceIn(0, 255) shl 24) or (c and 0x00FFFFFF)
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(px, 0, w, 0, 0, w, h) }
    }

    private fun applyIntroOutro(src: Bitmap, id: String, p: JSONObject, t: Double, clipDurSec: Double): Bitmap {
        val span = p.optDouble("span", 0.8).coerceIn(0.2, 3.0)
        val isIn = id.endsWith("-in") || id == "capcraft.open-up" || id == "capcraft.zoom-out"
        val prog = if (isIn) {
            (t / span).toFloat().coerceIn(0f, 1f)
        } else {
            val rem = (clipDurSec - t).coerceAtLeast(0.0)
            (rem / span).toFloat().coerceIn(0f, 1f)
        }
        if (prog >= 0.999f) return src
        val w = src.width
        val h = src.height
        return when (id) {
            "capcraft.fade-in", "capcraft.fade-out" -> {
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(out).drawBitmap(src, 0f, 0f, Paint().apply { alpha = (prog * 255).roundToInt() })
                out
            }
            "capcraft.flash-in", "capcraft.flash-out" -> {
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                Canvas(out).drawColor(Color.argb(((1f - prog) * 245).roundToInt(), 255, 255, 255))
                out
            }
            "capcraft.open-up", "capcraft.close-down" -> {
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val halfH = (h * 0.5f) * prog
                c.clipRect(0f, h * 0.5f - halfH, w.toFloat(), h * 0.5f + halfH)
                c.drawBitmap(src, 0f, 0f, null)
                out
            }
            "capcraft.iris-in", "capcraft.iris-out" -> {
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val path = Path().apply { addCircle(w * 0.5f, h * 0.5f, hypot(w * 0.5f, h * 0.5f) * prog, Path.Direction.CW) }
                c.clipPath(path)
                c.drawBitmap(src, 0f, 0f, null)
                out
            }
            "capcraft.blur-in", "capcraft.blur-out" -> {
                val rad = (1f - prog) * 28f
                if (rad < 1f) src else PixelEffects.blurBitmap(src, rad)
            }
            "capcraft.zoom-out", "capcraft.zoom-away" -> {
                val z = if (id == "capcraft.zoom-out") 1.55f - 0.55f * prog else 0.45f + 0.55f * prog
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val m = Matrix().apply { postScale(z, z, w / 2f, h / 2f) }
                c.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = (prog * 255).roundToInt() })
                out
            }
            else -> src
        }
    }

    private fun expDecay(phase: Double, k: Double): Double = kotlin.math.exp(-phase.coerceIn(0.0, 1.0) * k)
    private fun luma(argb: Int): Float = (0.299f * ((argb ushr 16) and 0xFF) + 0.587f * ((argb ushr 8) and 0xFF) + 0.114f * (argb and 0xFF)) / 255f
    private fun hash(n: Int): Int {
        var x = n xor 0x27d4eb2d
        x = (x xor (x ushr 15)) * 0x85ebca6b.toInt()
        x = (x xor (x ushr 13)) * 0xc2b2ae35.toInt()
        return x xor (x ushr 16)
    }
    private fun Float.mod1(): Float {
        val m = this % 1f
        return if (m < 0f) m + 1f else m
    }
}
