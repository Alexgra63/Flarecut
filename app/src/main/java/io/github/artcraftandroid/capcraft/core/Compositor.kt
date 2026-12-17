package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object Compositor {

    fun renderFrame(
        state: TimelineState,
        timeUs: Long,
        outWidth: Int,
        outHeight: Int,
        motion: Motion,
        previewEffectId: String? = null,
        tier: PreviewTier = PreviewTier.AUTO,
        useProxies: Boolean = true,
        intoBitmap: Bitmap? = null,
    ): Bitmap {
        val compStartNs = System.nanoTime()
        val reqW = outWidth.coerceAtLeast(16)
        val reqH = outHeight.coerceAtLeast(16)
        val shortReq = min(reqW, reqH)
        val maxShort = when (tier) {
            PreviewTier.AUTO -> when (motion) {
                Motion.SCRUBBING -> 420
                Motion.PLAYING -> 540
                Motion.STILL -> shortReq
            }
            PreviewTier.P480 -> if (motion == Motion.SCRUBBING) 360 else 480
            PreviewTier.P720 -> if (motion == Motion.SCRUBBING) 420 else 720
            PreviewTier.FULL -> if (motion == Motion.SCRUBBING) 720 else shortReq
        }
        val (w, h) = if (shortReq > maxShort && maxShort >= 16) {
            val s = maxShort.toFloat() / shortReq
            even((reqW * s).roundToInt()).coerceAtLeast(16) to even((reqH * s).roundToInt()).coerceAtLeast(16)
        } else {
            reqW to reqH
        }

        val bucketUs = if (motion == Motion.STILL) timeUs / 16_000L else timeUs / 32_000L
        val cacheKey = if (previewEffectId == null) "${state.revision}|${tier.name}|${bucketUs}|${w}x${h}|$useProxies" else null

        val canvasBmp = if (intoBitmap != null && !intoBitmap.isRecycled && intoBitmap.isMutable && intoBitmap.width == w && intoBitmap.height == h) {
            intoBitmap
        } else {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        val canvas = Canvas(canvasBmp)

        if (cacheKey != null) {
            CoreEnv.frameCache.get(cacheKey)?.let { cached ->
                if (!cached.isRecycled && cached.width == w && cached.height == h) {
                    canvas.drawBitmap(cached, 0f, 0f, null)
                    return canvasBmp
                }
            }
        }

        canvas.drawColor(Color.BLACK)

        val extra = state.extra()
        val allVideosMap = extra.optJSONObject("capcraftAllVideos")
        val tSec = usToSec(timeUs)
        val allClips = state.clips()
        val tracks = state.tracks()

        // Find active main clip for per-clip background
        val mainId = state.mainTrack().optString("id")
        val mainClips = mutableListOf<JSONObject>()
        for (i in 0 until allClips.length()) {
            val c = allClips.optJSONObject(i) ?: continue
            if (c.optString("trackId") == mainId) mainClips.add(c)
        }
        val activeMain = mainClips.firstOrNull {
            val s = it.optDouble("start", 0.0)
            val d = it.optDouble("duration", 0.0)
            tSec >= s && tSec <= s + d
        }
        val decodeWidth = min(w, h).coerceAtLeast(360)
        val seq = motion == Motion.PLAYING
        drawBackground(canvas, state, activeMain, tSec, w, h, useProxies, seq)

        // Ordered tracks by role and scope (Main -> Main-scoped filters/effects -> Overlays -> All-video filters/effects -> Text)
        val trackList = (0 until tracks.length()).mapNotNull { tracks.optJSONObject(it) }
        val sortedTracks = trackList.sortedBy { tr ->
            val rk = state.rowKindOf(tr)
            val allVideos = allVideosMap?.optBoolean(tr.optString("id"), false) == true
            when (rk) {
                RowKind.MAIN -> 0
                RowKind.FILTER, RowKind.EFFECT -> if (allVideos) 3 else 1
                RowKind.OVERLAY -> 2
                RowKind.TEXT -> 4
                RowKind.AUDIO -> 5
            }
        }

        for (tr in sortedTracks) {
            if (!tr.optBoolean("visible", true)) continue
            val rk = state.rowKindOf(tr)
            if (rk == RowKind.AUDIO) continue
            val tid = tr.optString("id")
            val trackClips = mutableListOf<JSONObject>()
            for (i in 0 until allClips.length()) {
                val c = allClips.optJSONObject(i) ?: continue
                if (c.optString("trackId") == tid) trackClips.add(c)
            }
            for (c in trackClips) {
                val start = c.optDouble("start", 0.0)
                val dur = c.optDouble("duration", 0.0).coerceAtLeast(0.001)
                if (tSec < start || tSec > start + dur) continue
                val localSec = tSec - start
                val frac = (localSec / dur).coerceIn(0.0, 1.0)
                when (rk) {
                    RowKind.MAIN, RowKind.OVERLAY -> drawVisualClip(canvas, state, c, tSec, localSec, dur, frac, w, h, decodeWidth, previewEffectId, useProxies, seq)
                    RowKind.FILTER, RowKind.EFFECT -> {
                        val layerOpacity = TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)
                        if (layerOpacity <= 0.005f) continue
                        val rawChain = c.optJSONArray("videoEffects") ?: c.optJSONArray("filters")
                        if (rawChain != null && rawChain.length() > 0) {
                            val maskParams = MaskEngine.findMaskParams(c)
                            val effChain = if (maskParams != null) {
                                JSONArray().apply {
                                    for (idx in 0 until rawChain.length()) {
                                        val link = rawChain.optJSONObject(idx) ?: continue
                                        if (!MaskEngine.isMaskEffectId(link.optString("id"))) put(link)
                                    }
                                }
                            } else {
                                rawChain
                            }
                            if (effChain.length() > 0) {
                                var processed = EffectRenderer.applyChain(canvasBmp, effChain, localSec, dur, state, c, tSec)
                                if (processed !== canvasBmp) {
                                    if (maskParams != null) {
                                        val masked = MaskEngine.applyMask(
                                            src = processed,
                                            p = maskParams,
                                            state = state,
                                            clip = c,
                                            tSec = tSec,
                                            localSec = localSec,
                                            clipDurSec = dur,
                                        )
                                        if (masked !== processed) {
                                            processed.recycle()
                                            processed = masked
                                        }
                                    }
                                    val paint = if (layerOpacity < 0.995f) Paint().apply { alpha = (layerOpacity * 255f).roundToInt() } else null
                                    canvas.drawBitmap(processed, 0f, 0f, paint)
                                    processed.recycle()
                                }
                            }
                        }
                    }
                    RowKind.TEXT -> {
                        if (state.clipKindOf(c) == "shape") {
                            drawShapeClip(canvas, state, c, frac, w, h)
                        } else {
                            drawTextClip(canvas, state, c, localSec, frac, w, h)
                        }
                    }
                    RowKind.AUDIO -> Unit
                }
            }
        }

        if (!previewEffectId.isNullOrEmpty()) {
            val pkg = EffectCatalogue.find(previewEffectId)
            val params = JSONObject()
            pkg?.params?.forEach { params.put(it.key, it.default) }
            val repSec = if (tSec > 0.0) tSec else 0.45
            val processed = EffectRenderer.applySingleEffect(canvasBmp, previewEffectId, params, repSec, 3.0)
            if (processed !== canvasBmp) {
                canvas.drawBitmap(processed, 0f, 0f, null)
                processed.recycle()
            }
        }

        if (motion == Motion.PLAYING && useProxies) {
            VideoDecoderPool.preloadUpcoming(state, timeUs, decodeWidth, useProxies = true)
        }

        if (cacheKey != null && motion == Motion.STILL) {
            runCatching {
                canvasBmp.config?.let { cfg ->
                    CoreEnv.frameCache.put(cacheKey, canvasBmp.copy(cfg, false))
                }
            }
        }

        PerfMonitor.recordComposite((System.nanoTime() - compStartNs) / 1_000_000f)
        return canvasBmp
    }

    private fun drawBackground(
        canvas: Canvas,
        state: TimelineState,
        mainClip: JSONObject?,
        tSec: Double,
        w: Int,
        h: Int,
        useProxies: Boolean,
        sequentialHint: Boolean,
    ) {
        val extra = state.extra()
        val clipBg = mainClip?.let { extra.optJSONObject("capcraftBackgrounds")?.optJSONObject(it.optString("id")) }
        val bg = clipBg ?: extra.optJSONObject("capcraftBackground") ?: return
        when (bg.optString("kind")) {
            "color" -> runCatching { Color.parseColor(bg.optString("color", "#000000")) }.getOrNull()?.let { canvas.drawColor(it) }
            "image" -> {
                val path = bg.optString("path")
                MediaProbe.decodeFrame(path, 0L, w)?.let { bmp ->
                    val dst = Rect(0, 0, w, h)
                    val k = max(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                    val sw = (w / k).roundToInt().coerceIn(1, bmp.width)
                    val sh = (h / k).roundToInt().coerceIn(1, bmp.height)
                    val src = Rect((bmp.width - sw) / 2, (bmp.height - sh) / 2, (bmp.width + sw) / 2, (bmp.height + sh) / 2)
                    canvas.drawBitmap(bmp, src, dst, Paint(Paint.FILTER_BITMAP_FLAG))
                }
            }
            "blur" -> if (mainClip != null) {
                val level = bg.optInt("level", 2).coerceIn(1, 4)
                val mid = mainClip.optString("mediaId")
                val media = state.findMedia(mid)
                val rawPath = media?.optString("path").orEmpty()
                val path = if (useProxies) ProxyManager.resolvePlaybackPath(state.folder, rawPath) else rawPath
                val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
                val localSec = tSec - mainClip.optDouble("start", 0.0)
                val srcAt = ClipTiming.sourceTimeUs(mainClip, localSec, mediaDur)
                MediaProbe.decodeFrame(path, srcAt, (w / 4).coerceAtLeast(96), sequentialHint)?.let { bmp ->
                    val blurred = EffectRenderer.fastBlur(bmp, level * 6)
                    canvas.drawBitmap(blurred, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                    blurred.recycle()
                }
            }
        }
    }

    private fun drawVisualClip(
        canvas: Canvas,
        state: TimelineState,
        c: JSONObject,
        tSec: Double,
        localSec: Double,
        clipDurSec: Double,
        frac: Double,
        w: Int,
        h: Int,
        decodeWidth: Int,
        previewEffectId: String?,
        useProxies: Boolean,
        sequentialHint: Boolean,
    ) {
        val tf = TimelineState.evalClipTransform(state, c, frac)
        if (tf.hidden) return

        val mid = c.optString("mediaId")
        val media = state.findMedia(mid)
        val rawPath = media?.optString("path").orEmpty()
        val path = if (useProxies) ProxyManager.resolvePlaybackPath(state.folder, rawPath) else rawPath
        val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
        val srcUs = ClipTiming.sourceTimeUs(c, localSec, mediaDur)
        val raw = MediaProbe.decodeFrame(path, srcUs, decodeWidth, sequentialHint) ?: return

        // Crop + Flip (skip allocation if uncropped)
        val crop = c.optJSONObject("crop")
        val cl = crop?.optDouble("left", 0.0)?.coerceIn(0.0, 0.9) ?: 0.0
        val ct = crop?.optDouble("top", 0.0)?.coerceIn(0.0, 0.9) ?: 0.0
        val cr = crop?.optDouble("right", 0.0)?.coerceIn(0.0, 0.9) ?: 0.0
        val cb = crop?.optDouble("bottom", 0.0)?.coerceIn(0.0, 0.9) ?: 0.0
        var working: Bitmap = if (cl > 0.001 || ct > 0.001 || cr > 0.001 || cb > 0.001) {
            val sx0 = (cl * raw.width).roundToInt().coerceIn(0, raw.width - 2)
            val sy0 = (ct * raw.height).roundToInt().coerceIn(0, raw.height - 2)
            val cw = ((1.0 - cl - cr) * raw.width).roundToInt().coerceIn(2, raw.width - sx0)
            val ch = ((1.0 - ct - cb) * raw.height).roundToInt().coerceIn(2, raw.height - sy0)
            Bitmap.createBitmap(raw, sx0, sy0, cw, ch)
        } else {
            raw
        }
        var ownedWorking = working !== raw

        val flipH = c.optBoolean("flipH", false)
        val flipV = c.optBoolean("flipV", false)
        if (flipH || flipV) {
            val fm = Matrix().apply { postScale(if (flipH) -1f else 1f, if (flipV) -1f else 1f) }
            val flipped = Bitmap.createBitmap(working, 0, 0, working.width, working.height, fm, true)
            if (ownedWorking) working.recycle()
            working = flipped
            ownedWorking = true
        }

        val scale = tf.scale.toFloat()
        val ox = tf.ox.toFloat()
        val oy = tf.oy.toFloat()
        val rot = tf.rotation.toFloat()
        val sx = c.optDouble("stretchX", 1.0).toFloat()
        val sy = c.optDouble("stretchY", 1.0).toFloat()
        val fit = min(w.toFloat() / working.width, h.toFloat() / working.height)
        val dw = working.width * fit * scale * sx
        val dh = working.height * fit * scale * sy
        val boxWFrac = (dw / w.coerceAtLeast(1)).toDouble()
        val boxHFrac = (dh / h.coerceAtLeast(1)).toDouble()

        // Apply filters & videoEffects chain when not overridden by temporary preview
        if (previewEffectId.isNullOrEmpty()) {
            val f1 = EffectRenderer.applyChain(working, c.optJSONArray("filters"), localSec, clipDurSec, state, c, tSec, boxWFrac, boxHFrac, rot.toDouble())
            if (f1 !== working) {
                if (ownedWorking) working.recycle()
                working = f1
                ownedWorking = true
            }
            val f2 = EffectRenderer.applyChain(working, c.optJSONArray("videoEffects"), localSec, clipDurSec, state, c, tSec, boxWFrac, boxHFrac, rot.toDouble())
            if (f2 !== working) {
                if (ownedWorking) working.recycle()
                working = f2
                ownedWorking = true
            }
        }

        val baseOpacity = TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat()
        val cx = w * (0.5f + ox)
        val cy = h * (0.5f + oy)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            alpha = (baseOpacity.coerceIn(0f, 1f) * 255).roundToInt()
            val blend = c.optString("blend")
            if (blend.isNotEmpty() && blend != "normal") {
                xfermode = PorterDuffXfermode(EffectRenderer.blendToPorterDuff(blend))
            }
        }

        val trans = c.optJSONObject("transitionIn")
        val transId = trans?.optString("id").orEmpty()
        val transDur = trans?.optDouble("duration", 0.0) ?: 0.0
        val transProg = if (transId.isNotEmpty() && transDur > 0.01) (localSec / transDur).toFloat().coerceIn(0f, 1f) else 1f

        val stabData = AnalysisEngine.loadStabilization(state.folder, c)
        val stabSample = stabData?.evaluate(srcUs)
        val reframeSample = ReframeEngine.evaluateClipLock(state.folder, c, srcUs)
        if (reframeSample != null) {
            val reframed = applyReframeBitmap(working, reframeSample)
            if (ownedWorking) working.recycle()
            working = reframed
            ownedWorking = true
        }

        val quad = tf.quad
        if (quad != null && quad.size >= 8) {
            var polySrc = working
            var stabTmp: Bitmap? = null
            if (stabData != null && stabSample != null) {
                val tmp = Bitmap.createBitmap(working.width.coerceAtLeast(2), working.height.coerceAtLeast(2), Bitmap.Config.ARGB_8888)
                val sc = Canvas(tmp)
                val sw = tmp.width.toFloat()
                val sh = tmp.height.toFloat()
                val z = if (stabData.mode == "crop") stabData.cropZoom else 1f
                if (stabData.mode == "keepBorders") {
                    val m = Matrix()
                    m.postTranslate(-sw / 2f + stabSample.dxFrac * sw, -sh / 2f + stabSample.dyFrac * sh)
                    m.postRotate(stabSample.rotDeg, sw / 2f + stabSample.dxFrac * sw, sh / 2f + stabSample.dyFrac * sh)
                    val bp = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        shader = BitmapShader(working, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply { setLocalMatrix(m) }
                    }
                    sc.drawRect(0f, 0f, sw, sh, bp)
                }
                sc.translate(sw / 2f + stabSample.dxFrac * sw * z, sh / 2f + stabSample.dyFrac * sh * z)
                sc.rotate(stabSample.rotDeg)
                sc.scale(z, z)
                sc.drawBitmap(working, null, RectF(-sw / 2f, -sh / 2f, sw / 2f, sh / 2f), Paint(Paint.FILTER_BITMAP_FLAG))
                stabTmp = tmp
                polySrc = tmp
            }
            if (transId.isNotEmpty() && transProg < 0.999f) {
                paint.alpha = (paint.alpha * transProg).roundToInt().coerceIn(0, 255)
            }
            val polyMat = Matrix()
            val sw = polySrc.width.toFloat()
            val sh = polySrc.height.toFloat()
            polyMat.setPolyToPoly(
                floatArrayOf(0f, 0f, sw, 0f, sw, sh, 0f, sh), 0,
                floatArrayOf(
                    quad[0] * w, quad[1] * h,
                    quad[2] * w, quad[3] * h,
                    quad[4] * w, quad[5] * h,
                    quad[6] * w, quad[7] * h,
                ), 0, 4,
            )
            canvas.save()
            canvas.drawBitmap(polySrc, polyMat, paint)
            canvas.restore()
            stabTmp?.recycle()
        } else {
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(rot)
            val dest = RectF(-dw / 2f, -dh / 2f, dw / 2f, dh / 2f)
            if (stabData != null && stabSample != null) {
                canvas.clipRect(dest)
                val z = if (stabData.mode == "crop") stabData.cropZoom else 1f
                if (stabData.mode == "keepBorders") {
                    // Edge-mirrored fill for areas exposed by camera shake correction
                    val m = Matrix()
                    m.postScale(dw / working.width.coerceAtLeast(1), dh / working.height.coerceAtLeast(1))
                    m.postTranslate(-dw / 2f + stabSample.dxFrac * dw, -dh / 2f + stabSample.dyFrac * dh)
                    m.postRotate(stabSample.rotDeg, stabSample.dxFrac * dw, stabSample.dyFrac * dh)
                    val borderPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        alpha = paint.alpha
                        shader = BitmapShader(working, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply { setLocalMatrix(m) }
                    }
                    canvas.drawRect(dest, borderPaint)
                }
                canvas.translate(stabSample.dxFrac * dw * z, stabSample.dyFrac * dh * z)
                canvas.rotate(stabSample.rotDeg)
                canvas.scale(z, z)
            }
            EffectRenderer.drawWithTransition(canvas, working, dest, paint, transId, transProg)
            canvas.restore()
        }

        if (ownedWorking) working.recycle()
    }

    private fun applyReframeBitmap(src: Bitmap, sample: ReframeEvalSample): Bitmap {
        val sw = src.width.coerceAtLeast(2)
        val sh = src.height.coerceAtLeast(2)
        val out = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val h = sample.hSrcToOut
        val swF = sw.toFloat()
        val shF = sh.toFloat()
        val mat = Matrix().apply {
            setValues(
                floatArrayOf(
                    h[0], h[1] * swF / shF, h[2] * swF,
                    h[3] * shF / swF, h[4], h[5] * shF,
                    h[6] / swF, h[7] / shF, h[8],
                ),
            )
        }
        val affine = Matrix().apply {
            setValues(
                floatArrayOf(
                    h[0], h[1] * swF / shF, h[2] * swF,
                    h[3] * shF / swF, h[4], h[5] * shF,
                    0f, 0f, 1f,
                ),
            )
        }
        when (sample.borderMode) {
            1 -> {
                val bp = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    shader = BitmapShader(src, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR).apply { setLocalMatrix(affine) }
                }
                c.drawRect(0f, 0f, swF, shF, bp)
            }
            2 -> {
                val blurred = PixelEffects.blurBitmap(src, 18f)
                val bp = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    shader = BitmapShader(blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(affine) }
                }
                c.drawRect(0f, 0f, swF, shF, bp)
                if (blurred !== src) blurred.recycle()
            }
        }
        c.drawBitmap(src, mat, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    internal fun drawShapeClip(canvas: Canvas, state: TimelineState, c: JSONObject, frac: Double, w: Int, h: Int) {
        val style = c.optJSONObject("shape") ?: JSONObject()
        val kind = style.optString("kind", "rect")
        val tf = TimelineState.evalClipTransform(state, c, frac)
        if (tf.hidden) return
        val quad = tf.quad
        if (quad != null && quad.size >= 8) {
            val (bw0, bh0) = TimelineState.clipBaseBoxSizeFrac(state, c, w.toDouble(), h.toDouble(), 1.0)
            val tw = (bw0 * w).roundToInt().coerceIn(8, w * 2)
            val th = (bh0 * h).roundToInt().coerceIn(8, h * 2)
            val tmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val neutral = JSONObject(c.toString()).apply {
                put("scale", 1.0); put("offsetX", 0.0); put("offsetY", 0.0); put("rotation", 0.0)
                remove("keys"); remove("trackFollow")
            }
            val sc = Canvas(tmp)
            sc.save()
            sc.translate(tw / 2f - w / 2f, th / 2f - h / 2f)
            drawShapeClip(sc, state, neutral, frac, w, h)
            sc.restore()
            val polyMat = Matrix()
            polyMat.setPolyToPoly(
                floatArrayOf(0f, 0f, tw.toFloat(), 0f, tw.toFloat(), th.toFloat(), 0f, th.toFloat()), 0,
                floatArrayOf(quad[0] * w, quad[1] * h, quad[2] * w, quad[3] * h, quad[4] * w, quad[5] * h, quad[6] * w, quad[7] * h), 0, 4,
            )
            canvas.drawBitmap(tmp, polyMat, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            tmp.recycle()
            return
        }
        val scale = tf.scale.toFloat()
        val ox = tf.ox.toFloat()
        val oy = tf.oy.toFloat()
        val rot = tf.rotation.toFloat()
        val opacity = TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)
        val sw = w * 0.36f * scale * c.optDouble("stretchX", 1.0).toFloat()
        val sh = w * 0.36f * scale * c.optDouble("stretchY", 1.0).toFloat()
        val cx = w * (0.5f + ox)
        val cy = h * (0.5f + oy)

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rot)

        val fillHex = style.optString("fill")
        val fillPaint = if (fillHex.isNotEmpty()) Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = parseColor(fillHex, Color.WHITE)
            alpha = (alpha * opacity).roundToInt()
        } else null

        val strokeWidthFrac = style.optDouble("strokeWidth", 0.0).toFloat()
        val strokePaint = if (strokeWidthFrac > 0.0005f) Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = parseColor(style.optString("stroke", "#ffffff"), Color.WHITE)
            this.style = Paint.Style.STROKE
            strokeWidth = max(2f, min(w, h) * strokeWidthFrac)
            alpha = (alpha * opacity).roundToInt()
        } else null

        val r = RectF(-sw / 2f, -sh / 2f, sw / 2f, sh / 2f)
        when (kind) {
            "circle" -> {
                fillPaint?.let { canvas.drawOval(r, it) }
                strokePaint?.let { canvas.drawOval(r, it) }
            }
            "line" -> (strokePaint ?: fillPaint)?.let { p ->
                p.style = Paint.Style.STROKE
                p.strokeWidth = max(4f, p.strokeWidth)
                canvas.drawLine(-sw / 2f, 0f, sw / 2f, 0f, p)
            }
            "arrow" -> (strokePaint ?: fillPaint)?.let { p ->
                p.style = Paint.Style.STROKE
                p.strokeWidth = max(4f, p.strokeWidth)
                canvas.drawLine(-sw / 2f, 0f, sw / 2f, 0f, p)
                canvas.drawLine(sw * 0.25f, -sh * 0.2f, sw / 2f, 0f, p)
                canvas.drawLine(sw * 0.25f, sh * 0.2f, sw / 2f, 0f, p)
            }
            "triangle" -> {
                val path = Path().apply { moveTo(0f, -sh / 2f); lineTo(sw / 2f, sh / 2f); lineTo(-sw / 2f, sh / 2f); close() }
                fillPaint?.let { canvas.drawPath(path, it) }
                strokePaint?.let { canvas.drawPath(path, it) }
            }
            "star" -> {
                val path = Path()
                for (i in 0 until 10) {
                    val rad = if (i % 2 == 0) sw / 2f else sw / 4.2f
                    val a = -PI / 2.0 + i * PI / 5.0
                    val px = (cos(a) * rad).toFloat()
                    val py = (sin(a) * rad).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                fillPaint?.let { canvas.drawPath(path, it) }
                strokePaint?.let { canvas.drawPath(path, it) }
            }
            else -> {
                val rad = min(sw, sh) * style.optDouble("round", 0.08).toFloat()
                fillPaint?.let { canvas.drawRoundRect(r, rad, rad, it) }
                strokePaint?.let { canvas.drawRoundRect(r, rad, rad, it) }
            }
        }
        canvas.restore()
    }

    internal fun drawTextClip(canvas: Canvas, state: TimelineState, c: JSONObject, localSec: Double, frac: Double, w: Int, h: Int) {
        val t = c.optJSONObject("text") ?: return
        var content = t.optString("content")
        if (content.isEmpty()) return

        // Support word-reveal animation package
        val chain = c.optJSONArray("videoEffects")
        if (chain != null) {
            for (i in 0 until chain.length()) {
                val e = chain.optJSONObject(i) ?: continue
                if (e.optString("id") == "capcraft.word-reveal") {
                    val span = e.optJSONObject("params")?.optDouble("span", 1.0)?.coerceAtLeast(0.1) ?: 1.0
                    val words = content.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val show = (((localSec / span) * words.size).toInt() + 1).coerceIn(1, words.size.coerceAtLeast(1))
                    content = words.take(show).joinToString(" ")
                }
            }
        }

        val tfTransform = TimelineState.evalClipTransform(state, c, frac)
        if (tfTransform.hidden) return
        val quad = tfTransform.quad
        if (quad != null && quad.size >= 8) {
            val (bw0, bh0) = TimelineState.clipBaseBoxSizeFrac(state, c, w.toDouble(), h.toDouble(), 1.0)
            val tw = (bw0 * w).roundToInt().coerceIn(8, w * 2)
            val th = (bh0 * h).roundToInt().coerceIn(8, h * 2)
            val tmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val neutral = JSONObject(c.toString()).apply {
                put("scale", 1.0); put("offsetX", 0.0); put("offsetY", 0.0); put("rotation", 0.0)
                remove("keys"); remove("trackFollow")
            }
            val sc = Canvas(tmp)
            sc.save()
            sc.translate(tw / 2f - w / 2f, th / 2f - h / 2f)
            drawTextClip(sc, state, neutral, localSec, frac, w, h)
            sc.restore()
            val polyMat = Matrix()
            polyMat.setPolyToPoly(
                floatArrayOf(0f, 0f, tw.toFloat(), 0f, tw.toFloat(), th.toFloat(), 0f, th.toFloat()), 0,
                floatArrayOf(quad[0] * w, quad[1] * h, quad[2] * w, quad[3] * h, quad[4] * w, quad[5] * h, quad[6] * w, quad[7] * h), 0, 4,
            )
            canvas.drawBitmap(tmp, polyMat, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            tmp.recycle()
            return
        }
        val scale = tfTransform.scale.toFloat()
        val ox = tfTransform.ox.toFloat()
        val oy = tfTransform.oy.toFloat()
        val rot = tfTransform.rotation.toFloat()
        val opacity = TimelineState.evalKey(c, "opacity", frac, c.optDouble("opacity", 1.0)).toFloat().coerceIn(0f, 1f)

        val family = t.optString("fontFamily", "Inter")
        val facePath = fontFaces().firstOrNull { it.family.equals(family, true) }?.path
        val baseTf = facePath?.let { runCatching { Typeface.createFromFile(File(it)) }.getOrNull() } ?: Typeface.SANS_SERIF
        val bold = t.optInt("fontWeight", 400) >= 600
        val italic = t.optBoolean("italic", false)
        val styleMask = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val tf = Typeface.create(baseTf, styleMask)

        val baseShort = min(w, h).toFloat().coerceAtLeast(16f)
        val rawSize = t.optDouble("fontSize", 54.0).toFloat()
        val fontPx = if (rawSize <= 1.0f) {
            (baseShort * rawSize).coerceIn(baseShort * 0.015f, baseShort * 0.35f)
        } else {
            (w / 1080f) * rawSize.coerceIn(16f, 220f)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = tf
            textSize = fontPx
            color = parseColor(t.optString("color", "#ffffff"), Color.WHITE)
            alpha = (alpha * opacity).roundToInt()
            isUnderlineText = t.optBoolean("underline", false)
            val tracking = t.optDouble("tracking", 0.0).toFloat()
            if (kotlin.math.abs(tracking) > 1e-4f) letterSpacing = tracking * 10f
            textAlign = when (t.optString("align", "center")) {
                "left" -> Paint.Align.LEFT
                "right" -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
        }

        val lines = content.lines()
        val lineH = fontPx * t.optDouble("lineHeight", 1.25).toFloat()
        val maxW = lines.maxOfOrNull { paint.measureText(it) } ?: 0f
        val totalH = lines.size * lineH

        canvas.save()
        canvas.translate(w * (0.5f + ox), h * (0.5f + oy))
        canvas.rotate(rot)
        canvas.scale(scale, scale)

        fun normOrPx(raw: Double): Float =
            if (raw <= 0.5) (baseShort * raw).toFloat() else raw.toFloat() * (w / 1080f)

        // Optional background plate / bubble
        val bgHex = t.optString("background")
        if (bgHex.isNotEmpty()) {
            val padX = normOrPx(t.optDouble("backgroundPaddingX", 24.0))
            val padY = normOrPx(t.optDouble("backgroundPaddingY", 14.0))
            val rad = normOrPx(t.optDouble("backgroundRadius", 14.0))
            val rect = RectF(-maxW / 2f - padX, -totalH / 2f - padY, maxW / 2f + padX, totalH / 2f + padY)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = parseColor(bgHex, 0xCC000000.toInt())
                alpha = (alpha * opacity).roundToInt()
            }
            canvas.drawRoundRect(rect, rad, rad, bgPaint)
        }

        val rawStroke = t.optDouble("strokeWidth", 0.0).toFloat()
        val strokeW = if (rawStroke <= 0.25f) baseShort * rawStroke else rawStroke * (w / 1080f)
        val strokePaint = if (strokeW > 0.5f) Paint(paint).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            this.strokeWidth = strokeW * 2f
            color = parseColor(t.optString("strokeColor", "#000000"), Color.BLACK)
            alpha = (alpha * opacity).roundToInt()
        } else null

        if (t.optBoolean("shadow", false)) {
            val shadowTarget = strokePaint ?: paint
            shadowTarget.setShadowLayer(
                (fontPx * 0.08f).coerceAtLeast(1f),
                fontPx * 0.04f,
                fontPx * 0.05f,
                Color.argb((170 * opacity).roundToInt().coerceIn(0, 255), 0, 0, 0),
            )
        }

        val textX = when (paint.textAlign) {
            Paint.Align.LEFT -> -maxW / 2f
            Paint.Align.RIGHT -> maxW / 2f
            else -> 0f
        }
        val yStart = -totalH / 2f + lineH * 0.78f
        lines.forEachIndexed { idx, line ->
            val y = yStart + idx * lineH
            strokePaint?.let { canvas.drawText(line, textX, y, it) }
            canvas.drawText(line, textX, y, paint)
        }
        canvas.restore()
    }

    private fun parseColor(hex: String, fallback: Int): Int =
        runCatching { Color.parseColor(hex) }.getOrDefault(fallback)
}
