package io.github.artcraftandroid.capcraft.core

import io.github.artcraftandroid.capcraft.core.gl.GlShaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlShadersAndClockTest {

    @Test
    fun oesFallbackShaderDeclaresSameUniformsAsPrimary() {
        val uniforms = listOf(
            "uTex",
            "uTexMat",
            "uFlipX",
            "uFlipY",
            "uManualRotRad",
            "uCrop",
            "uAlpha",
            "uWipeProgress",
            "uMirrorWrap",
            "uHasReframe",
            "uReframeInvMat",
            "uBorderMode",
        )
        for (u in uniforms) {
            assertTrue("Primary OES missing uniform $u", GlShaders.OES_FS.contains(u))
            assertTrue("Fallback ES2 OES missing uniform $u", GlShaders.OES_FS_ES2.contains(u))
        }
        assertTrue(GlShaders.OES_FS_ES2.startsWith("#version 100"))
        assertTrue(GlShaders.OES_FS_ES2.contains("GL_OES_EGL_image_external : require"))
        assertTrue(GlShaders.OES_FS_ES2.contains("texture2D("))
        assertTrue(GlShaders.OES_FS_ES2.contains("gl_FragColor"))
    }

    @Test
    fun pausedPlaybackClockReturnsExactPositionRegardlessOfNowNs() {
        PlaybackEngine.pause()
        val targetUs = 2_450_000L
        PlaybackEngine.posUs.set(targetUs)
        val pos = PlaybackEngine.masterPositionUs(System.nanoTime() + 50_000_000L)
        assertEquals(targetUs, pos)
    }

    @Test
    fun mixSpecsWindowedReturnsExpectedStereoFrameCountWhenSilent() {
        val out = AudioMixer.mixSpecs(
            specs = emptyList(),
            fromSec = 1.0,
            durSec = 2.0,
            useWindowedDecode = true,
        )
        assertEquals(AudioMixer.SAMPLE_RATE * 2 * 2, out.size)
    }
}
