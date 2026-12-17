package io.github.artcraftandroid.capcraft.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PublicMediaSaverTest {
    @Test
    fun targetSpec_routesVideosAndPicturesToFlarecutDcimFolders() {
        val video = PublicMediaSaver.targetSpecFor(ExportMediaKind.VIDEO)
        assertEquals("DCIM/Camera/Flarecut/videos", video.relativePath)
        assertEquals("Camera/Flarecut/videos", video.dcimSubPath)
        assertEquals("video/mp4", video.mimeType)
        assertEquals("mp4", video.extension)
        assertTrue(video.isVideo)

        val gif = PublicMediaSaver.targetSpecFor(ExportMediaKind.GIF)
        assertEquals("DCIM/Camera/Flarecut/pictures", gif.relativePath)
        assertEquals("image/gif", gif.mimeType)
        assertFalse(gif.isVideo)

        val jpeg = PublicMediaSaver.targetSpecFor(ExportMediaKind.JPEG)
        assertEquals("DCIM/Camera/Flarecut/pictures", jpeg.relativePath)
        assertEquals("image/jpeg", jpeg.mimeType)
        assertFalse(jpeg.isVideo)

        val png = PublicMediaSaver.targetSpecFor(ExportMediaKind.PNG)
        assertEquals("DCIM/Camera/Flarecut/pictures", png.relativePath)
        assertEquals("image/png", png.mimeType)
        assertFalse(png.isVideo)
    }

    @Test
    fun legacyStorageBranch_usesMediaStoreFromApi29Up() {
        assertTrue(PublicMediaSaver.isLegacyExternalStorageApi(26))
        assertTrue(PublicMediaSaver.isLegacyExternalStorageApi(28))
        assertFalse(PublicMediaSaver.isLegacyExternalStorageApi(29))
        assertFalse(PublicMediaSaver.isLegacyExternalStorageApi(35))
        assertFalse(PublicMediaSaver.isLegacyExternalStorageApi(36))
    }

    @Test
    fun sanitizeBaseName_replacesEmptyUntitledAndLegacyCapCraftWithFlarecut() {
        assertEquals("Flarecut", PublicMediaSaver.sanitizeBaseName(null))
        assertEquals("Flarecut", PublicMediaSaver.sanitizeBaseName("   "))
        assertEquals("Flarecut", PublicMediaSaver.sanitizeBaseName("Untitled"))
        assertEquals("Flarecut", PublicMediaSaver.sanitizeBaseName("CapCraft"))
        assertEquals("Flarecut", PublicMediaSaver.sanitizeBaseName("Flarecut"))
        assertEquals("Flarecut_20261215_2", PublicMediaSaver.sanitizeBaseName("Flarecut_20261215[2]"))
        assertEquals("My_Trip_2026", PublicMediaSaver.sanitizeBaseName("My Trip #2026!"))
    }

    @Test
    fun buildUniqueDisplayName_matchesFlarecutYyyymmddNHhmmAndHandlesCollisions() {
        val now = 1_765_815_500_000L
        val date = Date(now)
        val ymd = SimpleDateFormat("yyyyMMdd", Locale.US).format(date)
        val hhmm = SimpleDateFormat("HHmm", Locale.US).format(date)

        val firstVideo = PublicMediaSaver.buildUniqueDisplayName("Flarecut_20261215_3", "mp4", nowMs = now)
        assertEquals("Flarecut_20261215_3_$hhmm.mp4", firstVideo)

        val firstPhoto = PublicMediaSaver.buildUniqueDisplayName("Flarecut_20261215_3", "jpg", nowMs = now)
        assertEquals("Flarecut_20261215_3_$hhmm.jpg", firstPhoto)

        val fallback = PublicMediaSaver.buildUniqueDisplayName(null, "jpg", nowMs = now)
        assertEquals("Flarecut_${ymd}_1_$hhmm.jpg", fallback)

        val second = PublicMediaSaver.buildUniqueDisplayName(
            "Flarecut_20261215_3",
            "mp4",
            nowMs = now,
            existingNames = setOf(firstVideo),
        )
        assertEquals("Flarecut_20261215_3_${hhmm}_1.mp4", second)

        val third = PublicMediaSaver.buildUniqueDisplayName(
            "Flarecut_20261215_3",
            "mp4",
            nowMs = now,
            existingNames = setOf(firstVideo, second),
        )
        assertEquals("Flarecut_20261215_3_${hhmm}_2.mp4", third)
    }

    @Test
    fun ensureUniqueDisplayName_preservesExtensionOnDuplicate() {
        assertEquals(
            "Flarecut_20261215_1_1200_2.jpg",
            PublicMediaSaver.ensureUniqueDisplayName(
                "Flarecut_20261215_1_1200.jpg",
                setOf("Flarecut_20261215_1_1200.jpg", "Flarecut_20261215_1_1200_1.jpg"),
            ),
        )
    }

    @Test
    fun checkFreeSpaceBytes_rejectsInsufficientSpaceAndAcceptsMargin() {
        val required = 10L * 1024L * 1024L
        val margin = 16L * 1024L * 1024L
        PublicMediaSaver.checkFreeSpaceBytes(required + margin, required, margin)

        var threw = false
        try {
            PublicMediaSaver.checkFreeSpaceBytes(required + margin - 1L, required, margin)
        } catch (_: InsufficientStorageException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun normalizeRelativePath_trimsTrailingSlash() {
        assertEquals(
            "DCIM/Camera/Flarecut/videos",
            PublicMediaSaver.normalizeRelativePath("DCIM/Camera/Flarecut/videos/"),
        )
    }
}
