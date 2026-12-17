package io.github.artcraftandroid.capcraft.playback

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.view.Surface
import io.github.artcraftandroid.capcraft.core.Compositor
import io.github.artcraftandroid.capcraft.core.Motion
import io.github.artcraftandroid.capcraft.core.PerfMonitor
import io.github.artcraftandroid.capcraft.core.PreviewTier
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.even
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compatibility `P3_MMR_CANVAS` fallback pipeline (`~15 fps`, scaled down <= 480p during motion)
 * using [Compositor] (Software Canvas + MediaMetadataRetriever) blitted directly to a `Surface`.
 */
internal class MmrCompatibilityRenderer {
    private var scratchBmp: Bitmap? = null
    private var attachedSurfaceTexture: SurfaceTexture? = null
    private var windowSurface: Surface? = null
    private var surfW: Int = 0
    private var surfH: Int = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun attachSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (attachedSurfaceTexture !== surfaceTexture) {
            runCatching { windowSurface?.release() }
            attachedSurfaceTexture = surfaceTexture
            windowSurface = Surface(surfaceTexture)
        }
        surfW = width.coerceAtLeast(16)
        surfH = height.coerceAtLeast(16)
    }

    fun updateSize(width: Int, height: Int) {
        surfW = width.coerceAtLeast(16)
        surfH = height.coerceAtLeast(16)
    }

    fun detachSurface() {
        runCatching { windowSurface?.release() }
        windowSurface = null
        attachedSurfaceTexture = null
    }

    fun renderToSurface(
        state: TimelineState,
        timeUs: Long,
        motion: Motion,
        tier: PreviewTier,
        useProxies: Boolean,
        previewEffectId: String?,
    ): Bitmap? {
        val surf = windowSurface ?: return null
        if (!surf.isValid || surfW <= 0 || surfH <= 0) return null
        val t0 = System.nanoTime()
        // Cap compatibility mode <= 480p short side during motion for smooth 15fps Canvas delivery on 2GB devices.
        val effectiveTier = if (motion != Motion.STILL && tier != PreviewTier.P480) PreviewTier.P480 else tier
        val videoObj = state.timeline().optJSONObject("video")
        val projW = (videoObj?.optInt("width", 1080) ?: 1080).toFloat().coerceAtLeast(16f)
        val projH = (videoObj?.optInt("height", 1920) ?: 1920).toFloat().coerceAtLeast(16f)
        val scale = min(1f, min(480f / min(projW, projH), surfW.toFloat() / projW))
        val rw = even((projW * scale).roundToInt()).coerceIn(16, surfW.coerceAtLeast(16))
        val rh = even((projH * scale).roundToInt()).coerceIn(16, surfH.coerceAtLeast(16))

        val bmp = Compositor.renderFrame(
            state = state,
            timeUs = timeUs,
            outWidth = rw,
            outHeight = rh,
            motion = motion,
            previewEffectId = previewEffectId,
            tier = effectiveTier,
            useProxies = useProxies,
            intoBitmap = scratchBmp,
        )
        scratchBmp = bmp
        PerfMonitor.recordComposite((System.nanoTime() - t0) / 1_000_000f)

        val p0 = System.nanoTime()
        val canvas: Canvas = try {
            surf.lockCanvas(null)
        } catch (t: Throwable) {
            PlaybackLog.w("MMR lockCanvas failed", t)
            return bmp
        }
        try {
            canvas.drawColor(Color.BLACK)
            val cw = canvas.width.toFloat().coerceAtLeast(1f)
            val ch = canvas.height.toFloat().coerceAtLeast(1f)
            val fit = min(cw / bmp.width.coerceAtLeast(1), ch / bmp.height.coerceAtLeast(1))
            val dw = (bmp.width * fit).roundToInt()
            val dh = (bmp.height * fit).roundToInt()
            val left = ((cw - dw) / 2f).roundToInt()
            val top = ((ch - dh) / 2f).roundToInt()
            canvas.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), Rect(left, top, left + dw, top + dh), paint)
        } finally {
            runCatching { surf.unlockCanvasAndPost(canvas) }
        }
        PerfMonitor.recordPresent((System.nanoTime() - p0) / 1_000_000f)
        PerfMonitor.recordPresentedFrame()
        return bmp
    }

    fun trimMemory() {
        scratchBmp?.takeIf { !it.isRecycled }?.recycle()
        scratchBmp = null
    }

    fun release() {
        detachSurface()
        trimMemory()
    }
}
