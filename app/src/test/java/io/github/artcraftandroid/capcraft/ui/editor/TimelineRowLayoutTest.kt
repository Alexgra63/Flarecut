package io.github.artcraftandroid.capcraft.ui.editor

import io.github.artcraftandroid.capcraft.core.ClipView
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.RowView
import io.github.artcraftandroid.capcraft.core.TimelineCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineRowLayoutTest {

    private fun clip(
        id: String,
        trackId: String,
        kind: String,
        startUs: Long = 0L,
        durationUs: Long = 3_000_000L,
    ) = ClipView(
        id = id,
        trackId = trackId,
        kind = kind,
        mediaId = "",
        name = id,
        path = "",
        startUs = startUs,
        durationUs = durationUs,
        sourceStartUs = 0L,
        mediaDurationUs = durationUs,
        mediaWidth = 1080u,
        mediaHeight = 1920u,
        speed = 1.0,
        curved = false,
        volume = 1.0,
        fadeInUs = 0L,
        fadeOutUs = 0L,
        audible = false,
        muted = false,
        text = "",
        effectId = "",
        transitionId = "",
        transitionUs = 0L,
        keysUs = emptyList(),
        json = "{}",
    )

    @Test
    fun orderedRowsGroupsByKindAndPreservesSeparateTracks() {
        val rows = listOf(
            RowView("tr_main", RowKind.MAIN, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_main", "tr_main", "video"))),
            RowView("tr_ov_1", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_1", "tr_ov_1", "image"))),
            RowView("tr_ov_2", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_2", "tr_ov_2", "video"))),
            RowView("tr_tx_1", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_1", "tr_tx_1", "text"), clip("c_tx_1b", "tr_tx_1", "text", startUs = 4_000_000L))),
            RowView("tr_tx_2", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_2", "tr_tx_2", "text"))),
            RowView("tr_adj_1", RowKind.FILTER, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_adj_1", "tr_adj_1", "layer"))),
            RowView("tr_ef_1", RowKind.EFFECT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ef_1", "tr_ef_1", "layer"))),
        )

        val ordered = orderedRows(rows)

        assertEquals(7, ordered.size)
        assertEquals(listOf("tr_main", "tr_ov_1", "tr_ov_2", "tr_tx_1", "tr_tx_2", "tr_ef_1", "tr_adj_1"), ordered.map { it.trackId })
        assertEquals(2, ordered[3].clips.size)
    }

    @Test
    fun squeezedRestingLayoutFitsMultipleLanesIntoOneRowWithSingleIconPerKind() {
        val rows = orderedRows(
            listOf(
                RowView("tr_main", RowKind.MAIN, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_main", "tr_main", "video"))),
                RowView("tr_ov_1", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_1", "tr_ov_1", "image"))),
                RowView("tr_ov_2", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_2", "tr_ov_2", "video"))),
                RowView("tr_ov_3", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_3", "tr_ov_3", "video"))),
                RowView("tr_tx_1", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_1", "tr_tx_1", "text"))),
                RowView("tr_tx_2", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_2", "tr_tx_2", "text"))),
                RowView("tr_ef_1", RowKind.EFFECT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ef_1", "tr_ef_1", "layer"))),
            ),
        )
        val dp = 3f
        val layout = Layout(
            width = 1080f,
            height = 280f * dp,
            dp = dp,
            playhead = 0L,
            pxPerUs = 50f * dp / 1_000_000f,
            vScroll = 0f,
            rows = rows,
            open = null,
        )

        // One icon group per kind (OVERLAY, TEXT, EFFECT), never one per lane
        assertEquals(listOf(RowKind.OVERLAY, RowKind.TEXT, RowKind.EFFECT), layout.kindGroups.map { it.kind })

        val ovGroup = layout.kindGroups[0]
        assertFalse(ovGroup.expanded)
        assertEquals(Track.ROW * dp, ovGroup.bottom - ovGroup.top, 0.05f)
        assertEquals(Track.ROW * dp, layout.groupTileRect(ovGroup).height, 0.05f)
        assertTrue(layout.isSqueezed(1) && layout.isSqueezed(2) && layout.isSqueezed(3))

        val txGroup = layout.kindGroups[1]
        assertFalse(txGroup.expanded)
        assertEquals(Track.ROW * dp, txGroup.bottom - txGroup.top, 0.05f)
        assertEquals(Track.ROW * dp, layout.groupTileRect(txGroup).height, 0.05f)
        assertTrue(layout.isSqueezed(4) && layout.isSqueezed(5))

        // Single-lane kind stays at full normal row height
        val efGroup = layout.kindGroups[2]
        assertFalse(layout.isSqueezed(6))
        assertEquals(Track.ROW * dp, layout.rowHeight(6), 0.05f)
        assertEquals(Track.ROW * dp, efGroup.bottom - efGroup.top, 0.05f)

        // Gap between Overlay group and Text group equals Track.GAP
        assertEquals(Track.GAP * dp, txGroup.top - ovGroup.bottom, 0.05f)
        // Squeezed inner lanes do not overlap vertically
        for (i in 1 until 6) {
            assertTrue(layout.rowTop(i + 1) > layout.rowTop(i) + layout.rowHeight(i))
        }
    }

    @Test
    fun activeTabExpandsOnlyActiveKindToFullRowHeightAndScrollsIntoView() {
        val rows = orderedRows(
            listOf(
                RowView("tr_main", RowKind.MAIN, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_main", "tr_main", "video"))),
                RowView("tr_ov_1", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_1", "tr_ov_1", "image"))),
                RowView("tr_ov_2", RowKind.OVERLAY, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_ov_2", "tr_ov_2", "video"))),
                RowView("tr_tx_1", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_1", "tr_tx_1", "text"))),
                RowView("tr_tx_2", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_2", "tr_tx_2", "text"))),
                RowView("tr_tx_3", RowKind.TEXT, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_tx_3", "tr_tx_3", "text"))),
                RowView("tr_adj_1", RowKind.FILTER, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_adj_1", "tr_adj_1", "layer"))),
                RowView("tr_adj_2", RowKind.FILTER, muted = false, visible = true, allVideos = false, clips = listOf(clip("c_adj_2", "tr_adj_2", "layer"))),
            ),
        )
        val dp = 3f
        val viewportH = 220f * dp
        val layout = Layout(
            width = 1080f,
            height = viewportH,
            dp = dp,
            playhead = 0L,
            pxPerUs = 50f * dp / 1_000_000f,
            vScroll = 0f,
            rows = rows,
            open = setOf(RowKind.TEXT),
        )

        // Overlay & Filter stay squeezed into one row each, while Text expands to full 30dp per lane
        assertTrue(layout.isSqueezed(1) && layout.isSqueezed(2))
        assertFalse(layout.isSqueezed(3) || layout.isSqueezed(4) || layout.isSqueezed(5))
        assertTrue(layout.isSqueezed(6) && layout.isSqueezed(7))

        for (i in 3..5) {
            assertEquals(Track.ROW * dp, layout.rowHeight(i), 0.05f)
            if (i < 5) {
                val gap = layout.rowTop(i + 1) - (layout.rowTop(i) + layout.rowHeight(i))
                assertEquals(Track.GAP * dp, gap, 0.05f)
            }
        }
        // Still only one KindGroup icon for the expanded Text group
        val textGroups = layout.kindGroups.filter { it.kind == RowKind.TEXT }
        assertEquals(1, textGroups.size)
        assertTrue(textGroups.single().expanded)

        // Newly added bottom row scrolls cleanly into view when overflowing
        assertTrue(layout.maxScroll > 0f)
        val nextScroll = computeScrollForRow(layout, rows, "c_adj_2", 0f, viewportH, dp)
        assertTrue(nextScroll > 0f)
        val scrolledLayout = Layout(1080f, viewportH, dp, 0L, 50f * dp / 1_000_000f, nextScroll, rows, open = setOf(RowKind.TEXT))
        val adj2Bottom = scrolledLayout.rowTop(7) + scrolledLayout.rowHeight(7)
        assertTrue("Scrolled bottom row ($adj2Bottom) must fit inside viewport ($viewportH)", adj2Bottom <= viewportH)
    }

    @Test
    fun clipsOverlapDetectsOnlyActualTimeIntersections() {
        assertTrue(TimelineCommands.clipsOverlap(0.0, 2.0, 1.0, 2.0))
        assertTrue(TimelineCommands.clipsOverlap(1.0, 2.0, 0.5, 1.0))
        // Back-to-back clips do not overlap and stay on the same row
        assertFalse(TimelineCommands.clipsOverlap(0.0, 2.0, 2.0, 2.0))
        assertFalse(TimelineCommands.clipsOverlap(2.0, 2.0, 0.0, 2.0))
    }
}
