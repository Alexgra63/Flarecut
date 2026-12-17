package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Distinct color grades and stylistic filter passes for every filter in effects.json. */
internal object FilterPresets {

    fun apply(src: Bitmap, id: String, p: JSONObject, timeSec: Double): Bitmap? {
        val pkg = EffectCatalogue.find(id)
        val scale = strengthScale(p, pkg)
        if (scale <= 0.005f) return src

        fun paramNorm(key: String, def: Double, max: Double = 100.0): Float =
            ((p.optDouble(key, def) / max.coerceAtLeast(1e-4)).toFloat() * scale).coerceIn(0f, 1.5f)

        return when (id) {
            // ── Everyday ──
            "concat.fresh" -> {
                val pop = paramNorm("pop", 50.0)
                val br = paramNorm("brightness", 40.0)
                colorGrade(src, sat = 1f + 0.35f * pop, contrast = 1f + 0.12f * pop, lift = 12f * br, rBias = -0.02f * pop, gBias = 0.03f * pop, bBias = 0.05f * pop)
            }
            "concat.vivid" -> {
                val col = paramNorm("colour", 60.0)
                val punch = paramNorm("punch", 50.0)
                colorGrade(src, sat = 1f + 0.72f * col, contrast = 1f + 0.28f * punch, lift = -10f * punch)
            }
            "concat.clean" -> {
                val k = paramNorm("amount", 50.0)
                colorGrade(src, sat = 1f + 0.14f * k, contrast = 1f + 0.10f * k, lift = 10f * k, rBias = -0.02f * k, bBias = 0.03f * k)
            }
            "concat.soft-light" -> {
                val lift = paramNorm("lift", 50.0)
                val warm = paramNorm("warmth", 40.0)
                PixelEffects.splitTone(src, 0.05f * warm, 0.03f * warm, 0.01f, 0.09f * lift, 0.07f * lift, 0.04f * lift, amount = 1f, contrast = 0.90f, sat = 1.04f, fade = 0.08f * lift)
            }
            "concat.golden-hour" -> {
                val glow = paramNorm("glow", 50.0)
                val kelvin = p.optDouble("warmth", 4600.0).toFloat()
                val warm = ((6500f - kelvin) / 3000f).coerceIn(0f, 1.2f) * scale
                val graded = PixelEffects.splitTone(src, 0.06f * warm, 0.02f * warm, -0.05f * warm, 0.16f * warm, 0.09f * warm, -0.06f * warm, amount = 1f, contrast = 1.08f, sat = 1.22f)
                val bloomed = MotionEffects.softBloom(graded, 0.45f * glow, 14f)
                if (bloomed !== graded) graded.recycle()
                bloomed
            }
            "concat.cloudless-sky" -> {
                val sky = paramNorm("sky", 60.0)
                val greens = paramNorm("greens", 40.0)
                PixelEffects.applyAdjust(
                    src,
                    JSONObject()
                        .put("blue_sat", 55.0 * sky).put("cyan_sat", 50.0 * sky).put("blue_light", -12.0 * sky)
                        .put("green_sat", 48.0 * greens).put("green_hue", 8.0 * greens)
                        .put("contrast", 14.0 * sky),
                )
            }
            "concat.lagoon" -> {
                val water = paramNorm("water", 60.0)
                val br = paramNorm("brightness", 40.0)
                PixelEffects.applyAdjust(
                    src,
                    JSONObject()
                        .put("cyan_sat", 65.0 * water).put("cyan_hue", -8.0 * water).put("blue_hue", -15.0 * water)
                        .put("brightness", 14.0 * br).put("temperature", 6500.0 + 1200.0 * water),
                )
            }
            "concat.milk" -> {
                val matte = paramNorm("matte", 60.0)
                val cool = paramNorm("cool", 40.0)
                PixelEffects.splitTone(src, 0.01f, 0.03f * cool, 0.06f * cool, 0.05f, 0.06f, 0.08f * cool, amount = 1f, contrast = 0.82f, sat = 0.80f, fade = 0.16f * matte)
            }
            "concat.ivory" -> {
                val matte = paramNorm("matte", 60.0)
                val warm = paramNorm("warmth", 50.0)
                PixelEffects.splitTone(src, 0.06f * warm, 0.05f * warm, 0.01f, 0.09f * warm, 0.07f * warm, 0.02f, amount = 1f, contrast = 0.86f, sat = 0.86f, fade = 0.14f * matte)
            }
            "concat.umber" -> {
                val warm = paramNorm("warmth", 60.0)
                val soft = paramNorm("soften", 40.0)
                PixelEffects.splitTone(src, 0.09f * warm, 0.03f * warm, -0.05f * warm, 0.07f * warm, 0.03f, -0.04f * warm, amount = 1f, contrast = 1f - 0.10f * soft, sat = 0.88f, fade = 0.06f * soft)
            }
            "capcraft.soft-day" -> {
                val k = paramNorm("amount", 60.0)
                colorGrade(src, sat = 1f - 0.08f * k, contrast = 1f - 0.12f * k, lift = 14f * k, rBias = 0.05f * k, gBias = 0.03f * k)
            }
            "capcraft.fresh-air" -> {
                val k = paramNorm("amount", 65.0)
                PixelEffects.splitTone(src, 0.0f, 0.04f * k, 0.07f * k, 0.03f * k, 0.05f * k, 0.08f * k, amount = 1f, contrast = 1.10f, sat = 1.18f)
            }

            // ── Portrait ──
            "concat.peach" -> {
                val glow = paramNorm("glow", 50.0)
                val soft = paramNorm("softness", 40.0)
                val toned = PixelEffects.splitTone(src, 0.07f * glow, 0.02f, 0.01f, 0.13f * glow, 0.05f * glow, 0.02f, amount = 1f, contrast = 1f - 0.08f * soft, sat = 1.08f, fade = 0.05f * soft)
                if (soft > 0.1f) {
                    val out = MotionEffects.softBloom(toned, 0.30f * soft, 10f)
                    if (out !== toned) toned.recycle()
                    out
                } else toned
            }
            "concat.fair" -> {
                val br = paramNorm("brighten", 50.0)
                val even = paramNorm("even", 50.0)
                PixelEffects.applyAdjust(
                    src,
                    JSONObject()
                        .put("brightness", 18.0 * br).put("shadows", 25.0 * even)
                        .put("contrast", -8.0 * even).put("saturation", -6.0 * even)
                        .put("orange_light", 18.0 * br),
                )
            }
            "concat.natural" -> {
                val k = scale
                colorGrade(src, sat = 1f + 0.12f * k, contrast = 1f + 0.08f * k, lift = 6f * k, rBias = 0.03f * k, gBias = 0.01f * k)
            }
            "concat.rosy" -> {
                val k = scale
                PixelEffects.splitTone(src, 0.08f * k, 0.0f, 0.04f * k, 0.12f * k, 0.02f, 0.05f * k, amount = 1f, contrast = 1.04f, sat = 1.12f)
            }
            "capcraft.velvet" -> {
                val k = paramNorm("amount", 65.0)
                PixelEffects.splitTone(src, 0.08f * k, -0.02f * k, 0.05f * k, 0.09f * k, 0.02f, 0.02f, amount = 1f, contrast = 1.16f, sat = 0.94f, fade = 0.07f * k)
            }
            "capcraft.porcelain" -> {
                val k = paramNorm("amount", 65.0)
                PixelEffects.splitTone(src, 0.03f * k, 0.03f * k, 0.06f * k, 0.09f * k, 0.06f * k, 0.07f * k, amount = 1f, contrast = 0.92f, sat = 0.85f, fade = 0.10f * k)
            }

            // ── Color ──
            "concat.cool" -> {
                val kelvin = p.optDouble("temperature", 8500.0).toFloat()
                val k = ((kelvin - 6500f) / 4500f).coerceIn(0f, 1.2f) * scale
                colorGrade(src, sat = 1.05f, contrast = 1.04f, lift = 0f, rBias = -0.14f * k, gBias = 0.02f * k, bBias = 0.22f * k)
            }
            "concat.vibrance" -> {
                val amt = (p.optDouble("amount", 0.7).toFloat() * scale).coerceIn(0f, 2f)
                PixelEffects.applyAdjust(src, JSONObject().put("saturation", (amt * 58f).toDouble()).put("brilliance", (amt * 18f).toDouble()))
            }
            "concat.contrast-pop" -> {
                val c = 1f + (p.optDouble("contrast", 1.25).toFloat() - 1f) * scale * 1.4f
                colorGrade(src, sat = 1f + 0.18f * scale, contrast = c.coerceIn(1f, 2.2f), lift = (1f - c) * 128f)
            }

            // ── Cinematic ──
            "concat.teal-orange" -> {
                val k = paramNorm("amount", 70.0)
                val c = paramNorm("contrast", 25.0)
                PixelEffects.splitTone(src, -0.14f * k, 0.08f * k, 0.16f * k, 0.18f * k, 0.05f * k, -0.14f * k, amount = 1f, contrast = 1f + 0.35f * c, sat = 1.18f)
            }
            "concat.moody" -> {
                val d = paramNorm("depth", 60.0)
                val w = paramNorm("warmth", 50.0)
                PixelEffects.splitTone(src, -0.05f * d, 0.02f, 0.07f * d, 0.10f * w, 0.05f * w, -0.05f * w, amount = 1f, contrast = 1f + 0.28f * d, sat = 0.78f)
            }
            "concat.cool-blue" -> {
                val chill = paramNorm("chill", 60.0)
                val con = paramNorm("contrast", 30.0)
                PixelEffects.splitTone(src, -0.10f * chill, 0.01f, 0.16f * chill, -0.05f * chill, 0.03f, 0.14f * chill, amount = 1f, contrast = 1f + 0.32f * con, sat = 0.92f)
            }
            "concat.night" -> {
                val lift = paramNorm("lift", 60.0)
                val clr = paramNorm("clarity", 40.0)
                PixelEffects.applyAdjust(
                    src,
                    JSONObject()
                        .put("shadows", 45.0 * lift).put("blacks", 15.0 * lift)
                        .put("clarity", 35.0 * clr).put("temperature", 7400.0).put("contrast", 12.0 * lift),
                )
            }
            "concat.film" -> {
                val gr = paramNorm("grain", 40.0)
                val warm = paramNorm("warmth", 50.0)
                val toned = PixelEffects.splitTone(src, -0.03f, 0.03f * warm, -0.03f, 0.10f * warm, 0.05f * warm, -0.06f * warm, amount = 1f, contrast = 1.12f, sat = 0.94f, fade = 0.08f)
                if (gr > 0.02f) {
                    val g = PixelEffects.applyAdjust(toned, JSONObject().put("grain", (gr * 60f).toDouble()), timeSec)
                    if (g !== toned) toned.recycle()
                    g
                } else toned
            }
            "concat.daydream" -> {
                val haze = paramNorm("haze", 50.0)
                val warm = paramNorm("warmth", 50.0)
                val toned = PixelEffects.splitTone(src, 0.06f * warm, 0.03f * warm, 0.04f, 0.12f * warm, 0.08f * warm, 0.01f, amount = 1f, contrast = 0.84f, sat = 0.95f, fade = 0.14f * haze)
                val g = MotionEffects.softBloom(toned, 0.55f * haze, 16f)
                if (g !== toned) toned.recycle()
                g
            }
            "concat.sage" -> {
                val k = paramNorm("amount", 60.0)
                PixelEffects.splitTone(src, -0.06f * k, 0.07f * k, -0.02f * k, -0.02f * k, 0.05f * k, 0.0f, amount = 1f, contrast = 0.92f, sat = 0.78f, fade = 0.10f * k)
            }
            "concat.midnight" -> {
                val d = paramNorm("depth", 60.0)
                val gr = paramNorm("grain", 25.0)
                val toned = PixelEffects.splitTone(src, -0.10f * d, -0.04f * d, 0.14f * d, -0.06f * d, -0.02f, 0.10f * d, amount = 1f, contrast = 1f + 0.34f * d, sat = 0.80f)
                val out = PixelEffects.applyAdjust(toned, JSONObject().put("exposure", -0.35 * d).put("grain", 45.0 * gr), timeSec)
                if (out !== toned) toned.recycle()
                out
            }
            "concat.rain" -> {
                val haze = paramNorm("haze", 60.0)
                val chill = paramNorm("chill", 50.0)
                PixelEffects.splitTone(src, -0.08f * chill, 0.02f, 0.12f * chill, -0.02f * chill, 0.04f, 0.10f * chill, amount = 1f, contrast = 0.88f, sat = 0.70f, fade = 0.12f * haze)
            }
            "concat.noir" -> {
                val out = PixelEffects.splitTone(src, -0.02f, -0.02f, -0.01f, 0.02f, 0.02f, 0.02f, amount = scale, contrast = 1.48f, sat = 0.0f)
                val c = Canvas(out)
                PixelEffects.drawVignetteOn(c, out.width.toFloat(), out.height.toFloat(), 0.55f * scale)
                out
            }
            "concat.bleach-bypass" -> {
                PixelEffects.splitTone(src, -0.04f, -0.02f, 0.02f, 0.03f, 0.03f, 0.04f, amount = scale, contrast = 1.55f, sat = 0.35f)
            }
            "concat.cyberpunk" -> {
                PixelEffects.splitTone(src, -0.12f, 0.16f, 0.22f, 0.22f, -0.08f, 0.18f, amount = scale, contrast = 1.28f, sat = 1.42f)
            }
            "concat.sci-fi" -> {
                PixelEffects.splitTone(src, -0.16f, 0.10f, 0.14f, -0.04f, 0.12f, 0.16f, amount = scale, contrast = 1.26f, sat = 0.88f)
            }
            "capcraft.night-drive" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.12f * k, 0.02f, 0.18f * k, 0.18f * k, -0.04f * k, 0.14f * k, amount = 1f, contrast = 1.24f, sat = 1.25f)
            }
            "capcraft.desert" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.08f * k, 0.01f, -0.10f * k, 0.18f * k, 0.10f * k, -0.12f * k, amount = 1f, contrast = 1.12f, sat = 0.92f, fade = 0.05f * k)
            }

            // ── Retro & Film ──
            "concat.vintage" -> {
                val age = paramNorm("age", 60.0)
                val t = paramNorm("tint", 50.0)
                val toned = PixelEffects.splitTone(src, 0.07f * age, 0.05f * t, -0.04f * age, 0.13f * age, 0.08f * t, -0.10f * age, amount = 1f, contrast = 0.94f, sat = 0.72f, fade = 0.15f * age)
                Canvas(toned).also { PixelEffects.drawVignetteOn(it, toned.width.toFloat(), toned.height.toFloat(), 0.45f * age) }
                toned
            }
            "concat.polaroid" -> {
                val fade = paramNorm("fade", 60.0)
                val warm = paramNorm("warmth", 50.0)
                PixelEffects.splitTone(src, -0.02f, 0.05f * warm, 0.06f * fade, 0.12f * warm, 0.08f * warm, -0.04f, amount = 1f, contrast = 0.90f, sat = 0.85f, fade = 0.18f * fade)
            }
            "concat.bronze" -> {
                val tone = paramNorm("tone", 80.0)
                val con = paramNorm("contrast", 30.0)
                PixelEffects.splitTone(src, 0.09f * tone, 0.02f * tone, -0.09f * tone, 0.15f * tone, 0.06f * tone, -0.12f * tone, amount = 1f, contrast = 1f + 0.35f * con, sat = 0.45f)
            }
            "concat.mono" -> {
                val col = p.optDouble("colour", 40.0).toFloat() / 100f
                val con = paramNorm("contrast", 40.0)
                val gr = paramNorm("grain", 0.0)
                val toned = PixelEffects.splitTone(src, 0.04f * col, 0.01f * col, -0.04f * col, 0.06f * col, 0.03f * col, -0.06f * col, amount = 1f, contrast = 1f + 0.40f * con, sat = 0.05f)
                if (gr > 0.02f) {
                    val out = PixelEffects.applyAdjust(toned, JSONObject().put("grain", (gr * 65f).toDouble()), timeSec)
                    if (out !== toned) toned.recycle()
                    out
                } else toned
            }
            "concat.vhs" -> {
                val bleed = paramNorm("bleed", 60.0)
                val lines = paramNorm("lines", 50.0)
                MotionEffects.applyVhs(src, bleed * 0.85f, lines, timeSec)
            }
            "concat.digicam" -> {
                val fl = paramNorm("flash", 60.0)
                val ns = paramNorm("noise", 40.0)
                val graded = PixelEffects.splitTone(src, -0.03f * fl, 0.02f * fl, 0.04f * fl, 0.06f * fl, 0.05f * fl, 0.01f, amount = 1f, contrast = 1.24f, sat = 1.15f)
                val out = PixelEffects.applyAdjust(graded, JSONObject().put("exposure", 0.32 * fl).put("grain", 65.0 * ns), timeSec)
                if (out !== graded) graded.recycle()
                out
            }
            "concat.falling-dust" -> {
                val dust = paramNorm("dust", 60.0)
                val leak = paramNorm("leak", 50.0)
                val warm = PixelEffects.splitTone(src, 0.06f * leak, 0.02f, -0.04f, 0.14f * leak, 0.06f, -0.06f, amount = 1f, contrast = 1.05f, sat = 0.90f, fade = 0.08f)
                MotionEffects.drawDustAndLeak(warm, dust, leak, timeSec)
                warm
            }
            "concat.classic-chrome" -> {
                PixelEffects.splitTone(src, -0.05f, 0.02f, 0.04f, 0.04f, 0.03f, -0.02f, amount = scale, contrast = 1.22f, sat = 0.72f)
            }
            "concat.super-8" -> {
                val out = PixelEffects.splitTone(src, 0.06f, 0.03f, -0.06f, 0.12f, 0.08f, -0.10f, amount = scale, contrast = 1.14f, sat = 0.82f, fade = 0.10f)
                val g = PixelEffects.applyAdjust(out, JSONObject().put("grain", 32.0 * scale).put("vignette", 42.0 * scale), timeSec)
                if (g !== out) out.recycle()
                g
            }
            "concat.retro-70s" -> {
                PixelEffects.splitTone(src, 0.08f, 0.06f, -0.08f, 0.16f, 0.09f, -0.14f, amount = scale, contrast = 1.05f, sat = 0.90f, fade = 0.14f)
            }
            "capcraft.summer-98" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.05f * k, 0.05f * k, -0.04f * k, 0.12f * k, 0.09f * k, -0.07f * k, amount = 1f, contrast = 1.06f, sat = 1.15f, fade = 0.11f * k)
            }

            // ── Stylised & Vibe ──
            "concat.pink-fuzz" -> {
                val haze = paramNorm("haze", 60.0)
                val blush = paramNorm("blush", 50.0)
                val toned = PixelEffects.splitTone(src, 0.10f * blush, -0.03f * blush, 0.08f * blush, 0.16f * blush, 0.01f, 0.12f * blush, amount = 1f, contrast = 0.90f, sat = 1.10f, fade = 0.12f * haze)
                val out = MotionEffects.softBloom(toned, 0.50f * haze, 16f)
                if (out !== toned) toned.recycle()
                out
            }
            "concat.neon" -> {
                val glow = paramNorm("glow", 60.0)
                val punch = paramNorm("punch", 50.0)
                val toned = PixelEffects.splitTone(src, -0.06f * punch, 0.04f * punch, 0.16f * punch, 0.16f * punch, -0.04f, 0.16f * punch, amount = 1f, contrast = 1f + 0.30f * punch, sat = 1f + 0.55f * punch)
                val out = MotionEffects.softBloom(toned, 0.65f * glow, 18f)
                if (out !== toned) toned.recycle()
                out
            }
            "concat.marquee" -> {
                val lights = paramNorm("lights", 60.0)
                val depth = paramNorm("depth", 40.0)
                PixelEffects.splitTone(src, -0.10f * depth, -0.02f, 0.12f * depth, 0.22f * lights, 0.12f * lights, -0.08f * lights, amount = 1f, contrast = 1.28f, sat = 1.25f)
            }
            "concat.matcha" -> {
                val k = paramNorm("amount", 60.0)
                PixelEffects.splitTone(src, -0.04f * k, 0.09f * k, -0.05f * k, 0.04f * k, 0.12f * k, -0.02f * k, amount = 1f, contrast = 0.95f, sat = 0.88f, fade = 0.08f * k)
            }
            "concat.spooky" -> {
                val dread = paramNorm("dread", 60.0)
                val toned = PixelEffects.splitTone(src, -0.12f * dread, 0.06f * dread, -0.02f, -0.06f * dread, 0.05f * dread, -0.08f * dread, amount = 1f, contrast = 1.38f, sat = 0.42f)
                Canvas(toned).also { PixelEffects.drawVignetteOn(it, toned.width.toFloat(), toned.height.toFloat(), 0.72f * dread) }
                toned
            }
            "concat.retro-cartoon" -> {
                val levels = p.optDouble("levels", 5.0).roundToInt().coerceIn(2, 8)
                val ink = paramNorm("ink", 60.0)
                MotionEffects.applyComicInk(src, levels, ink)
            }
            "concat.dreamy" -> {
                val k = scale
                val soft = PixelEffects.splitTone(src, 0.05f * k, 0.02f, 0.09f * k, 0.08f * k, 0.06f * k, 0.10f * k, amount = 1f, contrast = 0.88f, sat = 0.96f, fade = 0.12f * k)
                val out = MotionEffects.softBloom(soft, 0.6f * k, 18f)
                if (out !== soft) soft.recycle()
                out
            }
            "concat.vaporwave" -> {
                PixelEffects.splitTone(src, 0.14f, -0.06f, 0.22f, -0.04f, 0.14f, 0.20f, amount = scale, contrast = 1.15f, sat = 1.36f)
            }
            "capcraft.pastel" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.06f * k, 0.03f * k, 0.08f * k, 0.08f * k, 0.06f * k, 0.10f * k, amount = 1f, contrast = 0.78f, sat = 0.82f, fade = 0.18f * k)
            }
            "capcraft.neon-night" -> {
                val k = paramNorm("amount", 70.0)
                val toned = PixelEffects.splitTone(src, -0.10f * k, 0.06f * k, 0.20f * k, 0.20f * k, -0.06f * k, 0.18f * k, amount = 1f, contrast = 1.30f, sat = 1.48f)
                val out = MotionEffects.softBloom(toned, 0.55f * k, 16f)
                if (out !== toned) toned.recycle()
                out
            }

            // ── Food & Scenery ──
            "concat.delicious" -> colorGrade(src, sat = 1f + 0.42f * scale, contrast = 1f + 0.16f * scale, lift = 8f * scale, rBias = 0.08f * scale, gBias = 0.04f * scale, bBias = -0.06f * scale)
            "capcraft.latte" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.08f * k, 0.03f * k, -0.06f * k, 0.10f * k, 0.06f * k, -0.05f * k, amount = 1f, contrast = 0.94f, sat = 0.84f, fade = 0.10f * k)
            }
            "capcraft.berry" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.07f * k, -0.06f * k, 0.09f * k, 0.13f * k, -0.03f, 0.08f * k, amount = 1f, contrast = 1.18f, sat = 1.30f)
            }
            "concat.landscape-pop" -> colorGrade(src, sat = 1f + 0.45f * scale, contrast = 1f + 0.22f * scale, lift = -6f * scale, gBias = 0.03f * scale, bBias = 0.04f * scale)
            "concat.autumn" -> PixelEffects.splitTone(src, 0.10f, 0.01f, -0.10f, 0.18f, 0.06f, -0.14f, amount = scale, contrast = 1.14f, sat = 1.16f)
            "concat.tropical" -> PixelEffects.splitTone(src, -0.06f, 0.08f, 0.09f, 0.06f, 0.09f, -0.03f, amount = scale, contrast = 1.12f, sat = 1.38f)
            "capcraft.seaside" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.06f * k, 0.05f * k, 0.14f * k, 0.08f * k, 0.06f * k, -0.02f, amount = 1f, contrast = 1.08f, sat = 1.18f)
            }
            "capcraft.sunset-glow" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.10f * k, -0.02f, 0.04f * k, 0.22f * k, 0.08f * k, -0.12f * k, amount = 1f, contrast = 1.15f, sat = 1.28f)
            }
            "capcraft.forest" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.08f * k, 0.08f * k, -0.04f * k, 0.02f, 0.10f * k, -0.08f * k, amount = 1f, contrast = 1.18f, sat = 1.04f)
            }

            // ── Black & White ──
            "concat.high-contrast-mono" -> colorGrade(src, sat = 0f, contrast = 1f + 0.72f * scale, lift = -38f * scale)
            "concat.silver" -> PixelEffects.splitTone(src, -0.02f, 0.01f, 0.04f, 0.03f, 0.04f, 0.06f, amount = scale, contrast = 1.18f, sat = 0.0f)
            "capcraft.ink" -> {
                val k = paramNorm("amount", 80.0)
                colorGrade(src, sat = (1f - k).coerceIn(0f, 1f), contrast = 1f + 0.85f * k, lift = -46f * k)
            }
            "capcraft.soft-mono" -> {
                val k = paramNorm("amount", 80.0)
                PixelEffects.splitTone(src, 0.02f * k, 0.02f * k, 0.01f, 0.04f * k, 0.03f * k, 0.01f, amount = 1f, contrast = 0.88f, sat = (1f - k).coerceIn(0f, 1f), fade = 0.14f * k)
            }

            // ── Movies ──
            "capcraft.blockbuster" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.12f * k, 0.04f * k, 0.15f * k, 0.14f * k, 0.06f * k, -0.10f * k, amount = 1f, contrast = 1.28f, sat = 0.92f)
            }
            "capcraft.western" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, 0.12f * k, 0.04f * k, -0.10f * k, 0.16f * k, 0.08f * k, -0.14f * k, amount = 1f, contrast = 1.20f, sat = 0.68f, fade = 0.06f * k)
            }
            "capcraft.cold-future" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.14f * k, 0.03f * k, 0.16f * k, -0.08f * k, 0.05f * k, 0.14f * k, amount = 1f, contrast = 1.22f, sat = 0.65f)
            }
            "capcraft.indie" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.03f, 0.06f * k, 0.02f, 0.10f * k, 0.07f * k, -0.06f * k, amount = 1f, contrast = 0.92f, sat = 0.84f, fade = 0.15f * k)
            }
            "capcraft.thriller" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.12f * k, 0.06f * k, 0.02f, -0.02f, 0.04f * k, -0.08f * k, amount = 1f, contrast = 1.38f, sat = 0.56f)
            }
            "capcraft.golden-noir" -> {
                val k = paramNorm("amount", 80.0)
                PixelEffects.splitTone(src, 0.04f * k, 0.01f, -0.05f * k, 0.18f * k, 0.11f * k, -0.12f * k, amount = 1f, contrast = 1.44f, sat = 0.35f)
            }

            // ── Night ──
            "capcraft.city-lights" -> {
                val k = paramNorm("amount", 70.0)
                val toned = PixelEffects.splitTone(src, -0.10f * k, 0.02f, 0.15f * k, 0.16f * k, 0.06f * k, -0.04f, amount = 1f, contrast = 1.22f, sat = 1.30f)
                val out = MotionEffects.softBloom(toned, 0.45f * k, 14f)
                if (out !== toned) toned.recycle()
                out
            }
            "capcraft.moonlight" -> {
                val k = paramNorm("amount", 75.0)
                PixelEffects.splitTone(src, -0.14f * k, -0.03f, 0.18f * k, -0.06f * k, 0.02f, 0.16f * k, amount = 1f, contrast = 1.18f, sat = 0.55f)
            }
            "capcraft.blue-hour" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.10f * k, 0.02f, 0.20f * k, 0.08f * k, -0.02f, 0.14f * k, amount = 1f, contrast = 1.12f, sat = 1.10f)
            }
            "capcraft.streetlamp" -> {
                val k = paramNorm("amount", 70.0)
                PixelEffects.splitTone(src, -0.08f * k, -0.04f * k, 0.06f * k, 0.22f * k, 0.11f * k, -0.14f * k, amount = 1f, contrast = 1.25f, sat = 0.96f)
            }
            else -> null
        }
    }

    private fun strengthScale(p: JSONObject, pkg: PackageInfo?): Float {
        if (pkg != null && pkg.intensity.isNotEmpty()) {
            val pi = pkg.params.firstOrNull { it.key == pkg.intensity }
            if (pi != null && pi.max > pi.min) {
                val cur = p.optDouble(pi.key, pi.default)
                if (abs(pi.default) < 1e-4 && pi.min < 0) return 1f
                if (pi.default > 1e-4) return (cur / pi.default).toFloat().coerceIn(0f, 1.5f)
            }
        }
        if (p.has("amount")) {
            return (p.optDouble("amount", 100.0) / 100.0).toFloat().coerceIn(0f, 1.5f)
        }
        return 1f
    }

    data class GpuFilterSpec(
        val isNoOp: Boolean = false,
        val adjustParams: JSONObject? = null,
        val hasSplitTone: Boolean = false,
        val stShadowR: Float = 0f,
        val stShadowG: Float = 0f,
        val stShadowB: Float = 0f,
        val stHighR: Float = 0f,
        val stHighG: Float = 0f,
        val stHighB: Float = 0f,
        val stContrast: Float = 1f,
        val stSat: Float = 1f,
        val stFade: Float = 0f,
        val hasColorGrade: Boolean = false,
        val gradeSat: Float = 1f,
        val gradeContrast: Float = 1f,
        val gradeLiftNorm: Float = 0f,
        val gradeRBias: Float = 0f,
        val gradeGBias: Float = 0f,
        val gradeBBias: Float = 0f,
        val extraVignette: Float = 0f,
        val softBloomAmount: Float = 0f,
    )

    private fun gpuColorGrade(
        sat: Float = 1f,
        contrast: Float = 1f,
        lift: Float = 0f,
        rBias: Float = 0f,
        gBias: Float = 0f,
        bBias: Float = 0f,
    ) = GpuFilterSpec(
        hasColorGrade = true,
        gradeSat = sat.coerceIn(0f, 2.5f),
        gradeContrast = contrast,
        gradeLiftNorm = lift / 255f,
        gradeRBias = rBias,
        gradeGBias = gBias,
        gradeBBias = bBias,
    )

    private fun gpuSplitTone(
        shadR: Float, shadG: Float, shadB: Float,
        highR: Float, highG: Float, highB: Float,
        amount: Float = 1f,
        contrast: Float = 1f,
        sat: Float = 1f,
        fade: Float = 0f,
        adjustParams: JSONObject? = null,
        extraVignette: Float = 0f,
        softBloomAmount: Float = 0f,
    ): GpuFilterSpec {
        val k = amount.coerceIn(0f, 1.3f)
        return GpuFilterSpec(
            adjustParams = adjustParams,
            hasSplitTone = true,
            stShadowR = shadR * k,
            stShadowG = shadG * k,
            stShadowB = shadB * k,
            stHighR = highR * k,
            stHighG = highG * k,
            stHighB = highB * k,
            stContrast = 1f + (contrast - 1f) * k,
            stSat = 1f + (sat - 1f) * k,
            stFade = (fade * k).coerceAtLeast(0f),
            extraVignette = extraVignette,
            softBloomAmount = softBloomAmount,
        )
    }

    /** Returns a zero-readback GPU filter descriptor for all supported presets, or null for spatial effects. */
    fun toGpuSpec(id: String, p: JSONObject): GpuFilterSpec? {
        val pkg = EffectCatalogue.find(id)
        val scale = strengthScale(p, pkg)
        if (scale <= 0.005f) return GpuFilterSpec(isNoOp = true)

        fun paramNorm(key: String, def: Double, max: Double = 100.0): Float =
            ((p.optDouble(key, def) / max.coerceAtLeast(1e-4)).toFloat() * scale).coerceIn(0f, 1.5f)

        return when (id) {
            "concat.fresh" -> {
                val pop = paramNorm("pop", 50.0)
                val br = paramNorm("brightness", 40.0)
                gpuColorGrade(sat = 1f + 0.35f * pop, contrast = 1f + 0.12f * pop, lift = 12f * br, rBias = -0.02f * pop, gBias = 0.03f * pop, bBias = 0.05f * pop)
            }
            "concat.vivid" -> {
                val col = paramNorm("colour", 60.0)
                val punch = paramNorm("punch", 50.0)
                gpuColorGrade(sat = 1f + 0.72f * col, contrast = 1f + 0.28f * punch, lift = -10f * punch)
            }
            "concat.clean" -> {
                val k = paramNorm("amount", 50.0)
                gpuColorGrade(sat = 1f + 0.14f * k, contrast = 1f + 0.10f * k, lift = 10f * k, rBias = -0.02f * k, bBias = 0.03f * k)
            }
            "concat.soft-light" -> {
                val lift = paramNorm("lift", 50.0)
                val warm = paramNorm("warmth", 40.0)
                gpuSplitTone(0.05f * warm, 0.03f * warm, 0.01f, 0.09f * lift, 0.07f * lift, 0.04f * lift, contrast = 0.90f, sat = 1.04f, fade = 0.08f * lift)
            }
            "concat.golden-hour" -> {
                val glow = paramNorm("glow", 50.0)
                val kelvin = p.optDouble("warmth", 4600.0).toFloat()
                val warm = ((6500f - kelvin) / 3000f).coerceIn(0f, 1.2f) * scale
                gpuSplitTone(0.06f * warm, 0.02f * warm, -0.05f * warm, 0.16f * warm, 0.09f * warm, -0.06f * warm, contrast = 1.08f, sat = 1.22f, softBloomAmount = 0.45f * glow)
            }
            "concat.cloudless-sky" -> {
                val sky = paramNorm("sky", 60.0)
                val greens = paramNorm("greens", 40.0)
                GpuFilterSpec(
                    adjustParams = JSONObject()
                        .put("blue_sat", 55.0 * sky).put("cyan_sat", 50.0 * sky).put("blue_light", -12.0 * sky)
                        .put("green_sat", 48.0 * greens).put("green_hue", 8.0 * greens)
                        .put("contrast", 14.0 * sky),
                )
            }
            "concat.lagoon" -> {
                val water = paramNorm("water", 60.0)
                val br = paramNorm("brightness", 40.0)
                GpuFilterSpec(
                    adjustParams = JSONObject()
                        .put("cyan_sat", 65.0 * water).put("cyan_hue", -8.0 * water).put("blue_hue", -15.0 * water)
                        .put("brightness", 14.0 * br).put("temperature", 6500.0 + 1200.0 * water),
                )
            }
            "concat.milk" -> {
                val matte = paramNorm("matte", 60.0)
                val cool = paramNorm("cool", 40.0)
                gpuSplitTone(0.01f, 0.03f * cool, 0.06f * cool, 0.05f, 0.06f, 0.08f * cool, contrast = 0.82f, sat = 0.80f, fade = 0.16f * matte)
            }
            "concat.ivory" -> {
                val matte = paramNorm("matte", 60.0)
                val warm = paramNorm("warmth", 50.0)
                gpuSplitTone(0.06f * warm, 0.05f * warm, 0.01f, 0.09f * warm, 0.07f * warm, 0.02f, contrast = 0.86f, sat = 0.86f, fade = 0.14f * matte)
            }
            "concat.umber" -> {
                val warm = paramNorm("warmth", 60.0)
                val soft = paramNorm("soften", 40.0)
                gpuSplitTone(0.09f * warm, 0.03f * warm, -0.05f * warm, 0.07f * warm, 0.03f, -0.04f * warm, contrast = 1f - 0.10f * soft, sat = 0.88f, fade = 0.06f * soft)
            }
            "capcraft.soft-day" -> {
                val k = paramNorm("amount", 60.0)
                gpuColorGrade(sat = 1f - 0.08f * k, contrast = 1f - 0.12f * k, lift = 14f * k, rBias = 0.05f * k, gBias = 0.03f * k)
            }
            "capcraft.fresh-air" -> {
                val k = paramNorm("amount", 65.0)
                gpuSplitTone(0.0f, 0.04f * k, 0.07f * k, 0.03f * k, 0.05f * k, 0.08f * k, contrast = 1.10f, sat = 1.18f)
            }
            "concat.peach" -> {
                val glow = paramNorm("glow", 50.0)
                val soft = paramNorm("softness", 40.0)
                gpuSplitTone(0.07f * glow, 0.02f, 0.01f, 0.13f * glow, 0.05f * glow, 0.02f, contrast = 1f - 0.08f * soft, sat = 1.08f, fade = 0.05f * soft, softBloomAmount = if (soft > 0.1f) 0.30f * soft else 0f)
            }
            "concat.fair" -> {
                val br = paramNorm("brighten", 50.0)
                val even = paramNorm("even", 50.0)
                GpuFilterSpec(
                    adjustParams = JSONObject()
                        .put("brightness", 18.0 * br).put("shadows", 25.0 * even)
                        .put("contrast", -8.0 * even).put("saturation", -6.0 * even)
                        .put("orange_light", 18.0 * br),
                )
            }
            "concat.natural" -> {
                val k = scale
                gpuColorGrade(sat = 1f + 0.12f * k, contrast = 1f + 0.08f * k, lift = 6f * k, rBias = 0.03f * k, gBias = 0.01f * k)
            }
            "concat.rosy" -> {
                val k = scale
                gpuSplitTone(0.08f * k, 0.0f, 0.04f * k, 0.12f * k, 0.02f, 0.05f * k, contrast = 1.04f, sat = 1.12f)
            }
            "capcraft.velvet" -> {
                val k = paramNorm("amount", 65.0)
                gpuSplitTone(0.08f * k, -0.02f * k, 0.05f * k, 0.09f * k, 0.02f, 0.02f, contrast = 1.16f, sat = 0.94f, fade = 0.07f * k)
            }
            "capcraft.porcelain" -> {
                val k = paramNorm("amount", 65.0)
                gpuSplitTone(0.03f * k, 0.03f * k, 0.06f * k, 0.09f * k, 0.06f * k, 0.07f * k, contrast = 0.92f, sat = 0.85f, fade = 0.10f * k)
            }
            "concat.cool" -> {
                val kelvin = p.optDouble("temperature", 8500.0).toFloat()
                val k = ((kelvin - 6500f) / 4500f).coerceIn(0f, 1.2f) * scale
                gpuColorGrade(sat = 1.05f, contrast = 1.04f, lift = 0f, rBias = -0.14f * k, gBias = 0.02f * k, bBias = 0.22f * k)
            }
            "concat.vibrance" -> {
                val amt = (p.optDouble("amount", 0.7).toFloat() * scale).coerceIn(0f, 2f)
                GpuFilterSpec(adjustParams = JSONObject().put("saturation", (amt * 58f).toDouble()).put("brilliance", (amt * 18f).toDouble()))
            }
            "concat.contrast-pop" -> {
                val c = (1f + (p.optDouble("contrast", 1.25).toFloat() - 1f) * scale * 1.4f).coerceIn(1f, 2.2f)
                gpuColorGrade(sat = 1f + 0.18f * scale, contrast = c, lift = (1f - c) * 128f)
            }
            "concat.teal-orange" -> {
                val k = paramNorm("amount", 70.0)
                val c = paramNorm("contrast", 25.0)
                gpuSplitTone(-0.14f * k, 0.08f * k, 0.16f * k, 0.18f * k, 0.05f * k, -0.14f * k, contrast = 1f + 0.35f * c, sat = 1.18f)
            }
            "concat.moody" -> {
                val d = paramNorm("depth", 60.0)
                val w = paramNorm("warmth", 50.0)
                gpuSplitTone(-0.05f * d, 0.02f, 0.07f * d, 0.10f * w, 0.05f * w, -0.05f * w, contrast = 1f + 0.28f * d, sat = 0.78f)
            }
            "concat.cool-blue" -> {
                val chill = paramNorm("chill", 60.0)
                val con = paramNorm("contrast", 30.0)
                gpuSplitTone(-0.10f * chill, 0.01f, 0.16f * chill, -0.05f * chill, 0.03f, 0.14f * chill, contrast = 1f + 0.32f * con, sat = 0.92f)
            }
            "concat.night" -> {
                val lift = paramNorm("lift", 60.0)
                val clr = paramNorm("clarity", 40.0)
                GpuFilterSpec(
                    adjustParams = JSONObject()
                        .put("shadows", 45.0 * lift).put("blacks", 15.0 * lift)
                        .put("clarity", 35.0 * clr).put("temperature", 7400.0).put("contrast", 12.0 * lift),
                )
            }
            "concat.film" -> {
                val gr = paramNorm("grain", 40.0)
                val warm = paramNorm("warmth", 50.0)
                gpuSplitTone(
                    -0.03f, 0.03f * warm, -0.03f, 0.10f * warm, 0.05f * warm, -0.06f * warm,
                    contrast = 1.12f, sat = 0.94f, fade = 0.08f,
                    adjustParams = if (gr > 0.02f) JSONObject().put("grain", (gr * 60f).toDouble()) else null,
                )
            }
            "concat.daydream" -> {
                val haze = paramNorm("haze", 50.0)
                val warm = paramNorm("warmth", 50.0)
                gpuSplitTone(0.06f * warm, 0.03f * warm, 0.04f, 0.12f * warm, 0.08f * warm, 0.01f, contrast = 0.84f, sat = 0.95f, fade = 0.14f * haze, softBloomAmount = 0.55f * haze)
            }
            "concat.sage" -> {
                val k = paramNorm("amount", 60.0)
                gpuSplitTone(-0.06f * k, 0.07f * k, -0.02f * k, -0.02f * k, 0.05f * k, 0.0f, contrast = 0.92f, sat = 0.78f, fade = 0.10f * k)
            }
            "concat.midnight" -> {
                val d = paramNorm("depth", 60.0)
                val gr = paramNorm("grain", 25.0)
                gpuSplitTone(
                    -0.10f * d, -0.04f * d, 0.14f * d, -0.06f * d, -0.02f, 0.10f * d,
                    contrast = 1f + 0.34f * d, sat = 0.80f,
                    adjustParams = JSONObject().put("exposure", -0.35 * d).put("grain", 45.0 * gr),
                )
            }
            "concat.rain" -> {
                val haze = paramNorm("haze", 60.0)
                val chill = paramNorm("chill", 50.0)
                gpuSplitTone(-0.08f * chill, 0.02f, 0.12f * chill, -0.02f * chill, 0.04f, 0.10f * chill, contrast = 0.88f, sat = 0.70f, fade = 0.12f * haze)
            }
            "concat.noir" -> gpuSplitTone(-0.02f, -0.02f, -0.01f, 0.02f, 0.02f, 0.02f, amount = scale, contrast = 1.48f, sat = 0.0f, extraVignette = 0.55f * scale)
            "concat.bleach-bypass" -> gpuSplitTone(-0.04f, -0.02f, 0.02f, 0.03f, 0.03f, 0.04f, amount = scale, contrast = 1.55f, sat = 0.35f)
            "concat.cyberpunk" -> gpuSplitTone(-0.12f, 0.16f, 0.22f, 0.22f, -0.08f, 0.18f, amount = scale, contrast = 1.28f, sat = 1.42f)
            "concat.sci-fi" -> gpuSplitTone(-0.16f, 0.10f, 0.14f, -0.04f, 0.12f, 0.16f, amount = scale, contrast = 1.26f, sat = 0.88f)
            "capcraft.night-drive" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.12f * k, 0.02f, 0.18f * k, 0.18f * k, -0.04f * k, 0.14f * k, contrast = 1.24f, sat = 1.25f)
            }
            "capcraft.desert" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.08f * k, 0.01f, -0.10f * k, 0.18f * k, 0.10f * k, -0.12f * k, contrast = 1.12f, sat = 0.92f, fade = 0.05f * k)
            }
            "concat.vintage" -> {
                val age = paramNorm("age", 60.0)
                val t = paramNorm("tint", 50.0)
                gpuSplitTone(0.07f * age, 0.05f * t, -0.04f * age, 0.13f * age, 0.08f * t, -0.10f * age, contrast = 0.94f, sat = 0.72f, fade = 0.15f * age, extraVignette = 0.45f * age)
            }
            "concat.polaroid" -> {
                val fade = paramNorm("fade", 60.0)
                val warm = paramNorm("warmth", 50.0)
                gpuSplitTone(-0.02f, 0.05f * warm, 0.06f * fade, 0.12f * warm, 0.08f * warm, -0.04f, contrast = 0.90f, sat = 0.85f, fade = 0.18f * fade)
            }
            "concat.bronze" -> {
                val tone = paramNorm("tone", 80.0)
                val con = paramNorm("contrast", 30.0)
                gpuSplitTone(0.09f * tone, 0.02f * tone, -0.09f * tone, 0.15f * tone, 0.06f * tone, -0.12f * tone, contrast = 1f + 0.35f * con, sat = 0.45f)
            }
            "concat.mono" -> {
                val col = p.optDouble("colour", 40.0).toFloat() / 100f
                val con = paramNorm("contrast", 40.0)
                val gr = paramNorm("grain", 0.0)
                gpuSplitTone(
                    0.04f * col, 0.01f * col, -0.04f * col, 0.06f * col, 0.03f * col, -0.06f * col,
                    contrast = 1f + 0.40f * con, sat = 0.05f,
                    adjustParams = if (gr > 0.02f) JSONObject().put("grain", (gr * 65f).toDouble()) else null,
                )
            }
            "concat.digicam" -> {
                val fl = paramNorm("flash", 60.0)
                val ns = paramNorm("noise", 40.0)
                gpuSplitTone(
                    -0.03f * fl, 0.02f * fl, 0.04f * fl, 0.06f * fl, 0.05f * fl, 0.01f,
                    contrast = 1.24f, sat = 1.15f,
                    adjustParams = JSONObject().put("exposure", 0.32 * fl).put("grain", 65.0 * ns),
                )
            }
            "concat.classic-chrome" -> gpuSplitTone(-0.05f, 0.02f, 0.04f, 0.04f, 0.03f, -0.02f, amount = scale, contrast = 1.22f, sat = 0.72f)
            "concat.super-8" -> gpuSplitTone(
                0.06f, 0.03f, -0.06f, 0.12f, 0.08f, -0.10f,
                amount = scale, contrast = 1.14f, sat = 0.82f, fade = 0.10f,
                adjustParams = JSONObject().put("grain", 32.0 * scale).put("vignette", 42.0 * scale),
            )
            "concat.retro-70s" -> gpuSplitTone(0.08f, 0.06f, -0.08f, 0.16f, 0.09f, -0.14f, amount = scale, contrast = 1.05f, sat = 0.90f, fade = 0.14f)
            "capcraft.summer-98" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.05f * k, 0.05f * k, -0.04f * k, 0.12f * k, 0.09f * k, -0.07f * k, contrast = 1.06f, sat = 1.15f, fade = 0.11f * k)
            }
            "concat.pink-fuzz" -> {
                val haze = paramNorm("haze", 60.0)
                val blush = paramNorm("blush", 50.0)
                gpuSplitTone(0.10f * blush, -0.03f * blush, 0.08f * blush, 0.16f * blush, 0.01f, 0.12f * blush, contrast = 0.90f, sat = 1.10f, fade = 0.12f * haze, softBloomAmount = 0.50f * haze)
            }
            "concat.neon" -> {
                val glow = paramNorm("glow", 60.0)
                val punch = paramNorm("punch", 50.0)
                gpuSplitTone(-0.06f * punch, 0.04f * punch, 0.16f * punch, 0.16f * punch, -0.04f, 0.16f * punch, contrast = 1f + 0.30f * punch, sat = 1f + 0.55f * punch, softBloomAmount = 0.65f * glow)
            }
            "concat.marquee" -> {
                val lights = paramNorm("lights", 60.0)
                val depth = paramNorm("depth", 40.0)
                gpuSplitTone(-0.10f * depth, -0.02f, 0.12f * depth, 0.22f * lights, 0.12f * lights, -0.08f * lights, contrast = 1.28f, sat = 1.25f)
            }
            "concat.matcha" -> {
                val k = paramNorm("amount", 60.0)
                gpuSplitTone(-0.04f * k, 0.09f * k, -0.05f * k, 0.04f * k, 0.12f * k, -0.02f * k, contrast = 0.95f, sat = 0.88f, fade = 0.08f * k)
            }
            "concat.spooky" -> {
                val dread = paramNorm("dread", 60.0)
                gpuSplitTone(-0.12f * dread, 0.06f * dread, -0.02f, -0.06f * dread, 0.05f * dread, -0.08f * dread, contrast = 1.38f, sat = 0.42f, extraVignette = 0.72f * dread)
            }
            "concat.dreamy" -> {
                val k = scale
                gpuSplitTone(0.05f * k, 0.02f, 0.09f * k, 0.08f * k, 0.06f * k, 0.10f * k, contrast = 0.88f, sat = 0.96f, fade = 0.12f * k, softBloomAmount = 0.6f * k)
            }
            "concat.vaporwave" -> gpuSplitTone(0.14f, -0.06f, 0.22f, -0.04f, 0.14f, 0.20f, amount = scale, contrast = 1.15f, sat = 1.36f)
            "capcraft.pastel" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.06f * k, 0.03f * k, 0.08f * k, 0.08f * k, 0.06f * k, 0.10f * k, contrast = 0.78f, sat = 0.82f, fade = 0.18f * k)
            }
            "capcraft.neon-night" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.10f * k, 0.06f * k, 0.20f * k, 0.20f * k, -0.06f * k, 0.18f * k, contrast = 1.30f, sat = 1.48f, softBloomAmount = 0.55f * k)
            }
            "concat.delicious" -> gpuColorGrade(sat = 1f + 0.42f * scale, contrast = 1f + 0.16f * scale, lift = 8f * scale, rBias = 0.08f * scale, gBias = 0.04f * scale, bBias = -0.06f * scale)
            "capcraft.latte" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.08f * k, 0.03f * k, -0.06f * k, 0.10f * k, 0.06f * k, -0.05f * k, contrast = 0.94f, sat = 0.84f, fade = 0.10f * k)
            }
            "capcraft.berry" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.07f * k, -0.06f * k, 0.09f * k, 0.13f * k, -0.03f, 0.08f * k, contrast = 1.18f, sat = 1.30f)
            }
            "concat.landscape-pop" -> gpuColorGrade(sat = 1f + 0.45f * scale, contrast = 1f + 0.22f * scale, lift = -6f * scale, gBias = 0.03f * scale, bBias = 0.04f * scale)
            "concat.autumn" -> gpuSplitTone(0.10f, 0.01f, -0.10f, 0.18f, 0.06f, -0.14f, amount = scale, contrast = 1.14f, sat = 1.16f)
            "concat.tropical" -> gpuSplitTone(-0.06f, 0.08f, 0.09f, 0.06f, 0.09f, -0.03f, amount = scale, contrast = 1.12f, sat = 1.38f)
            "capcraft.seaside" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.06f * k, 0.05f * k, 0.14f * k, 0.08f * k, 0.06f * k, -0.02f, contrast = 1.08f, sat = 1.18f)
            }
            "capcraft.sunset-glow" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.10f * k, -0.02f, 0.04f * k, 0.22f * k, 0.08f * k, -0.12f * k, contrast = 1.15f, sat = 1.28f)
            }
            "capcraft.forest" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.08f * k, 0.08f * k, -0.04f * k, 0.02f, 0.10f * k, -0.08f * k, contrast = 1.18f, sat = 1.04f)
            }
            "concat.high-contrast-mono" -> gpuColorGrade(sat = 0f, contrast = 1f + 0.72f * scale, lift = -38f * scale)
            "concat.silver" -> gpuSplitTone(-0.02f, 0.01f, 0.04f, 0.03f, 0.04f, 0.06f, amount = scale, contrast = 1.18f, sat = 0.0f)
            "capcraft.ink" -> {
                val k = paramNorm("amount", 80.0)
                gpuColorGrade(sat = (1f - k).coerceIn(0f, 1f), contrast = 1f + 0.85f * k, lift = -46f * k)
            }
            "capcraft.soft-mono" -> {
                val k = paramNorm("amount", 80.0)
                gpuSplitTone(0.02f * k, 0.02f * k, 0.01f, 0.04f * k, 0.03f * k, 0.01f, contrast = 0.88f, sat = (1f - k).coerceIn(0f, 1f), fade = 0.14f * k)
            }
            "capcraft.blockbuster" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.12f * k, 0.04f * k, 0.15f * k, 0.14f * k, 0.06f * k, -0.10f * k, contrast = 1.28f, sat = 0.92f)
            }
            "capcraft.western" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(0.12f * k, 0.04f * k, -0.10f * k, 0.16f * k, 0.08f * k, -0.14f * k, contrast = 1.20f, sat = 0.68f, fade = 0.06f * k)
            }
            "capcraft.cold-future" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.14f * k, 0.03f * k, 0.16f * k, -0.08f * k, 0.05f * k, 0.14f * k, contrast = 1.22f, sat = 0.65f)
            }
            "capcraft.indie" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.03f, 0.06f * k, 0.02f, 0.10f * k, 0.07f * k, -0.06f * k, contrast = 0.92f, sat = 0.84f, fade = 0.15f * k)
            }
            "capcraft.thriller" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.12f * k, 0.06f * k, 0.02f, -0.02f, 0.04f * k, -0.08f * k, contrast = 1.38f, sat = 0.56f)
            }
            "capcraft.golden-noir" -> {
                val k = paramNorm("amount", 80.0)
                gpuSplitTone(0.04f * k, 0.01f, -0.05f * k, 0.18f * k, 0.11f * k, -0.12f * k, contrast = 1.44f, sat = 0.35f)
            }
            "capcraft.city-lights" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.10f * k, 0.02f, 0.15f * k, 0.16f * k, 0.06f * k, -0.04f, contrast = 1.22f, sat = 1.30f, softBloomAmount = 0.45f * k)
            }
            "capcraft.moonlight" -> {
                val k = paramNorm("amount", 75.0)
                gpuSplitTone(-0.14f * k, -0.03f, 0.18f * k, -0.06f * k, 0.02f, 0.16f * k, contrast = 1.18f, sat = 0.55f)
            }
            "capcraft.blue-hour" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.10f * k, 0.02f, 0.20f * k, 0.08f * k, -0.02f, 0.14f * k, contrast = 1.12f, sat = 1.10f)
            }
            "capcraft.streetlamp" -> {
                val k = paramNorm("amount", 70.0)
                gpuSplitTone(-0.08f * k, -0.04f * k, 0.06f * k, 0.22f * k, 0.11f * k, -0.14f * k, contrast = 1.25f, sat = 0.96f)
            }
            else -> null
        }
    }

    fun colorGrade(
        src: Bitmap,
        sat: Float = 1f,
        contrast: Float = 1f,
        lift: Float = 0f,
        rBias: Float = 0f,
        gBias: Float = 0f,
        bBias: Float = 0f,
    ): Bitmap {
        val cm = ColorMatrix().apply { setSaturation(sat.coerceIn(0f, 2.5f)) }
        val t = (1f - contrast) * 128f + lift
        cm.postConcat(
            ColorMatrix(
                floatArrayOf(
                    contrast + rBias, 0f, 0f, 0f, t + rBias * 45f,
                    0f, contrast + gBias, 0f, 0f, t + gBias * 45f,
                    0f, 0f, contrast + bBias, 0f, t + bBias * 45f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            ),
        )
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(cm) })
        return out
    }
}
