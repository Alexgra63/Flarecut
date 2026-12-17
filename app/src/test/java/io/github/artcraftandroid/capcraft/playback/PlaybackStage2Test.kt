package io.github.artcraftandroid.capcraft.playback

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import io.github.artcraftandroid.capcraft.core.PreviewTier
import io.github.artcraftandroid.capcraft.playback.gl.Lut2DPacker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlaybackStage2Test {

    @Test
    fun lowRamBudgetDetectionAndCaps() {
        // 2 GB phone where OEM did NOT set isLowRamDevice=true and memoryClass=256
        val twoGbPhone = LowRamBudgetUtil.computeBudget(
            isLowRamFlag = false,
            memoryClassMb = 256,
            totalMemBytes = 2_000_000_000L,
            reportedHwMaxInstances = 8,
        )
        assertTrue(twoGbPhone.isLowRam)
        assertEquals(16 * 1024 * 1024, twoGbPhone.thumbsCacheBytes)
        assertEquals(16 * 1024 * 1024, twoGbPhone.coreFrameCacheBytes)
        assertEquals(2, twoGbPhone.maxConcurrentDecoders)
        assertEquals(750, twoGbPhone.exoMinBufferMs)
        assertEquals(2_200, twoGbPhone.exoMaxBufferMs)

        // Android Go device with low memoryClass=128
        val goDevice = LowRamBudgetUtil.computeBudget(
            isLowRamFlag = true,
            memoryClassMb = 128,
            totalMemBytes = 1_500_000_000L,
            reportedHwMaxInstances = 1,
        )
        assertTrue(goDevice.isLowRam)
        assertEquals(1, goDevice.maxConcurrentDecoders)

        // 6 GB device with generous buffers
        val midHigh = LowRamBudgetUtil.computeBudget(
            isLowRamFlag = false,
            memoryClassMb = 384,
            totalMemBytes = 6_000_000_000L,
            reportedHwMaxInstances = 8,
        )
        assertFalse(midHigh.isLowRam)
        assertEquals(48 * 1024 * 1024, midHigh.thumbsCacheBytes)
        assertEquals(6, midHigh.maxConcurrentDecoders)
        assertEquals(4_000, midHigh.exoMaxBufferMs)
    }

    @Test
    fun playbackClockMonotonicAdvanceAndPauseHold() {
        val clock = PlaybackClock()
        clock.setAnchor(timelineUs = 1_500_000L, isPlaying = true, hasAudibleAudio = false)
        val t0 = clock.currentPositionUs(audioTrack = null, nowNs = 0L)
        // Pause and verify position stays clamped without further drift
        val paused = clock.pause(null)
        assertTrue(paused >= 1_500_000L)
        assertEquals(paused, clock.currentPositionUs(null, nowNs = System.nanoTime() + 500_000_000L))
        assertTrue(t0 >= 1_500_000L)
    }

    @Test
    fun deviceProfileKeyAndPipelineModeParsing() {
        assertEquals(
            "xiaomi/cactus_204",
            DeviceProfileStore.computeDeviceKey("xiaomi/cactus", 204),
        )
        assertEquals(PipelineMode.AUTO, PipelineMode.fromId("auto"))
        assertEquals(PipelineMode.P1_EXO_HW, PipelineMode.fromId("p1_hw"))
        assertEquals(PipelineMode.P2_EXO_SW, PipelineMode.fromId("p2_sw"))
        assertEquals(PipelineMode.P3_MMR_CANVAS, PipelineMode.fromId("p3_mmr"))
        assertEquals(PipelineMode.AUTO, PipelineMode.fromId("unknown_mode"))
    }

    @Test
    fun previewMemoryCoordinatorDispatchesTrimAndSettings() {
        var trimCalls = 0
        var lastTrimLevel = -1
        var settingsCalls = 0
        val fakeEngine = object : PreviewEngine {
            override val positionUs: StateFlow<Long> = MutableStateFlow(0L)
            override val state: StateFlow<PreviewState> = MutableStateFlow(PreviewState())
            override fun prepare(snapshot: TimelineSnapshot) = Unit
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(timeUs: Long, mode: SeekMode) = Unit
            override fun setTier(tier: PreviewTier) = Unit
            override fun setMuted(muted: Boolean) = Unit
            override fun setPreviewEffect(effectId: String?) = Unit
            override fun setPipelineOverride(mode: PipelineMode) = Unit
            override fun attachSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun updateSurfaceSize(width: Int, height: Int) = Unit
            override fun detachSurface(surfaceTexture: SurfaceTexture?) = Unit
            override suspend fun renderStill(timeUs: Long, width: Int, height: Int): Bitmap? = null
            override fun captureLiveFrame(maxDim: Int): Bitmap? = null
            override fun onTrimMemory(level: Int) {
                trimCalls++
                lastTrimLevel = level
            }

            override fun onSettingsChanged() {
                settingsCalls++
            }

            override fun release() = Unit
        }

        PreviewMemoryCoordinator.register(fakeEngine)
        try {
            PreviewMemoryCoordinator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertEquals(1, trimCalls)
            assertEquals(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, lastTrimLevel)

            PreviewMemoryCoordinator.onSettingsChanged()
            assertEquals(1, settingsCalls)
        } finally {
            PreviewMemoryCoordinator.unregister(fakeEngine)
        }

        PreviewMemoryCoordinator.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(1, trimCalls)
    }

    @Test
    fun shadersArePureEssl100WithoutEs3Constructs() {
        val candidates = listOf(
            File("src/main/java/io/github/artcraftandroid/capcraft/playback/gl/PlaybackGlShaders.kt"),
            File("app/src/main/java/io/github/artcraftandroid/capcraft/playback/gl/PlaybackGlShaders.kt"),
        )
        val shaderFile = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected PlaybackGlShaders.kt to exist", shaderFile)
        val text = shaderFile!!.readText()
        assertTrue(Lut2DPacker.buildPrecisionHeader(false).contains("precision mediump float"))
        assertTrue(text.contains("#version 100"))
        assertFalse("Must not use #version 300 es", text.contains("#version 300"))
        assertFalse("Must not require sampler3D in GLES2 baseline", text.contains("uniform sampler3D"))
        assertFalse("Must not use texelFetch in GLES2 baseline", text.contains("texelFetch"))
    }
}
