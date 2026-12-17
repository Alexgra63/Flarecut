package io.github.artcraftandroid.capcraft.ui.editor

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.BuildConfig
import io.github.artcraftandroid.capcraft.core.AppSettings
import io.github.artcraftandroid.capcraft.core.ClipView
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.RowView
import io.github.artcraftandroid.capcraft.engine.clock
import io.github.artcraftandroid.capcraft.engine.seconds1
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The timeline's fixed sizes (in dp): one second is 50dp at zoom 1. */
object Track {
    /** The band the ticks and time labels sit in, at the top. */
    const val RULER = 24f
    /** From the labels down to the main track. */
    const val RULER_GAP = 17f
    const val MAIN = 50f
    const val ROW = 30f
    /** The "add audio" and "add text" rows. */
    const val ADD_ROW = 30f
    /** Under the main track, before the first row. */
    const val FIRST_GAP = 14f
    const val GAP = 8f
    const val DP_PER_SECOND = 50f
    const val HANDLE = 14f
    const val MIN_ZOOM = 0.1f
    const val MAX_ZOOM = 20f
}

/** The kinds of row under the main track, in the order the reference lists them. */
private val KIND_ORDER = listOf(RowKind.OVERLAY, RowKind.AUDIO, RowKind.TEXT, RowKind.EFFECT, RowKind.FILTER)

/** The rows below the main track, in the order the timeline lists them. */
fun orderedRows(rows: List<RowView>): List<RowView> =
    rows.filter { it.kind == RowKind.MAIN } + KIND_ORDER.flatMap { kind -> rows.filter { it.kind == kind } }

internal fun computeScrollForRow(
    layout: Layout,
    rows: List<RowView>,
    createdId: String,
    currentScroll: Float,
    viewportHeight: Float,
    dp: Float,
): Float {
    var nextScroll = currentScroll.coerceIn(0f, layout.maxScroll)
    if (createdId.isNotEmpty()) {
        val idx = rows.indexOfFirst { r -> r.clips.any { it.id == createdId } }
        if (idx >= 1) {
            val top = layout.rawRowTop(idx)
            val bottom = top + layout.rowHeight(idx)
            val minVisibleTop = layout.rulerH + 6 * dp
            val maxVisibleBottom = viewportHeight - layout.bottomInsetPx - 8 * dp
            if (bottom - nextScroll > maxVisibleBottom) {
                nextScroll = (bottom - maxVisibleBottom).coerceIn(0f, layout.maxScroll)
            } else if (top - nextScroll < minVisibleTop) {
                nextScroll = (top - minVisibleTop).coerceIn(0f, layout.maxScroll)
            }
        }
    }
    return nextScroll
}

/** A folded row's line: the colour its clips are known by. */
private fun foldColour(kind: RowKind): Color = when (kind) {
    RowKind.AUDIO -> Palette.AudioWave
    RowKind.TEXT -> Palette.TextClip
    RowKind.EFFECT -> Palette.EffectClip
    RowKind.FILTER -> Palette.FilterClip
    else -> Color(0xFF8A8A8A)
}

/**
 * The kinds of row a dock group or open panel works on; inactive kinds squeeze into one row's height
 * while the active kind expands to full row height. Null when nothing is open (all layer kinds squeeze).
 */
private fun openKinds(vm: EditorViewModel): Set<RowKind>? {
    val row = vm.selectedRow?.takeIf { vm.selected != null }
    if (row == RowKind.MAIN) return groupKinds(vm) ?: panelKinds(vm)
    row?.let { return setOf(it) }
    return groupKinds(vm) ?: panelKinds(vm)
}

private fun groupKinds(vm: EditorViewModel): Set<RowKind>? = when (val level = vm.dock.lastOrNull()) {
    is DockLevel.Group -> when (level.id) {
        "audio" -> setOf(RowKind.AUDIO)
        "text", "captions" -> setOf(RowKind.TEXT)
        "effects" -> setOf(RowKind.EFFECT)
        "filters" -> setOf(RowKind.FILTER)
        "overlay" -> setOf(RowKind.OVERLAY)
        else -> emptySet()
    }
    else -> null
}

private fun panelKinds(vm: EditorViewModel): Set<RowKind>? = when (val p = vm.panel) {
    is Panel.Text, is Panel.CaptionSplit, Panel.Captions, Panel.Lyrics, Panel.EnterCaptions,
    Panel.CaptionTemplates, Panel.Stickers, Panel.BatchEdit, Panel.ShapeStyle, Panel.Draw -> setOf(RowKind.TEXT)
    is Panel.Packages -> when (p.target) {
        Panel.Target.Layer -> when (p.kind) {
            "filter" -> setOf(RowKind.FILTER)
            "effect" -> setOf(RowKind.EFFECT)
            else -> null
        }
        Panel.Target.Clip -> null
    }
    Panel.Adjust, Panel.Quality -> if (vm.selected == null) setOf(RowKind.FILTER) else null
    Panel.LayerAdjust, Panel.EffectObject -> if (vm.selected == null) setOf(RowKind.EFFECT, RowKind.FILTER) else null
    Panel.Voiceover, Panel.Sounds, Panel.SoundFx -> if (vm.selected == null) setOf(RowKind.AUDIO) else null
    else -> null
}

private fun groupIdForKind(kind: RowKind): String? = when (kind) {
    RowKind.OVERLAY -> "overlay"
    RowKind.AUDIO -> "audio"
    RowKind.TEXT -> "text"
    RowKind.EFFECT -> "effects"
    RowKind.FILTER -> "filters"
    RowKind.MAIN -> null
}

internal data class KindGroup(
    val kind: RowKind,
    val startIndex: Int,
    val endIndex: Int,
    val expanded: Boolean,
    val top: Float,
    val bottom: Float,
)

/** Ruler steps, seconds: the first whose spacing is at least half a second's base width is used. */
private val STEPS = doubleArrayOf(1.0 / 30, 0.05, 1.0 / 12, 1.0 / 6, 0.25, 0.5, 1.0, 1.5, 2.5, 5.0, 10.0, 15.0, 30.0, 60.0, 90.0, 150.0, 300.0, 600.0, 900.0)

/** Where everything is drawn, for one frame of the timeline. Mutable fields support zero-alloc frame updates. */
internal class Layout(
    width: Float = 1f,
    height: Float = 1f,
    dp: Float = 1f,
    playhead: Long = 0L,
    pxPerUs: Float = 1f,
    vScroll: Float = 0f,
    rows: List<RowView> = emptyList(),
    open: Set<RowKind>? = null,
    bottomInsetPx: Float = 0f,
) {
    var width: Float = width
        private set
    var height: Float = height
        private set
    var dp: Float = dp
        private set
    var playhead: Long = playhead
        private set
    var pxPerUs: Float = pxPerUs
        private set
    var vScroll: Float = vScroll
        private set
    var rows: List<RowView> = rows
        private set
    var open: Set<RowKind>? = open
        private set
    var bottomInsetPx: Float = bottomInsetPx
        private set

    var rulerH = Track.RULER * dp
        private set
    var mainTop = (Track.RULER + Track.RULER_GAP) * dp
        private set
    var mainH = Track.MAIN * dp
        private set
    var rowH = Track.ROW * dp
        private set
    var gap = Track.GAP * dp
        private set
    var addH = Track.ADD_ROW * dp
        private set

    var showAddAudio = false
        private set
    var showAddText = false
        private set
    var foldH = 1f * dp
        private set

    fun folded(index: Int): Boolean = false

    private var laneHeights = FloatArray(16)
    private var squeezedMask = BooleanArray(16)
    private var tops = FloatArray(16)
    val kindGroups = ArrayList<KindGroup>(8)

    private var adds = 0
    var maxScroll: Float = 0f
        private set
    var clampedScroll: Float = 0f
        private set

    // Track structural key so vertical layout is only recomputed when geometry/rows/open actually change.
    private var cachedHeight = -1f
    private var cachedDp = -1f
    private var cachedBottomInset = -1f
    private var cachedRowsRef: List<RowView>? = null
    private var cachedOpen: Set<RowKind>? = null
    private var geometryReady = false

    init {
        update(width, height, dp, playhead, pxPerUs, vScroll, rows, open, bottomInsetPx)
    }

    fun update(
        width: Float,
        height: Float,
        dp: Float,
        playhead: Long,
        pxPerUs: Float,
        vScroll: Float,
        rows: List<RowView>,
        open: Set<RowKind>?,
        bottomInsetPx: Float,
    ) {
        this.width = width
        this.playhead = playhead
        this.pxPerUs = pxPerUs
        this.vScroll = vScroll

        val structChanged = !geometryReady ||
            height != cachedHeight ||
            dp != cachedDp ||
            bottomInsetPx != cachedBottomInset ||
            rows !== cachedRowsRef ||
            open != cachedOpen

        if (structChanged) {
            geometryReady = true
            this.height = height
            this.dp = dp
            this.rows = rows
            this.open = open
            this.bottomInsetPx = bottomInsetPx
            cachedHeight = height
            cachedDp = dp
            cachedBottomInset = bottomInsetPx
            cachedRowsRef = rows
            cachedOpen = open

            rulerH = Track.RULER * dp
            mainTop = (Track.RULER + Track.RULER_GAP) * dp
            mainH = Track.MAIN * dp
            rowH = Track.ROW * dp
            gap = Track.GAP * dp
            addH = Track.ADD_ROW * dp
            foldH = 1f * dp

            val hasMain = rows.firstOrNull()?.clips?.isNotEmpty() == true
            showAddAudio = open == null && hasMain && rows.none { it.kind == RowKind.AUDIO }
            showAddText = open == null && hasMain && rows.none { it.kind == RowKind.TEXT }

            val reqLen = rows.size.coerceAtLeast(1)
            if (laneHeights.size < reqLen) laneHeights = FloatArray(reqLen + 8)
            if (squeezedMask.size < reqLen) squeezedMask = BooleanArray(reqLen + 8)
            if (tops.size < reqLen + 2) tops = FloatArray(reqLen + 10)
            for (k in 0 until reqLen) {
                laneHeights[k] = if (k == 0) mainH else rowH
                squeezedMask[k] = false
            }

            kindGroups.clear()
            var y = mainTop + mainH
            if (rows.size <= 1) {
                tops[1] = y + Track.FIRST_GAP * dp
            } else {
                var i = 1
                while (i < rows.size) {
                    val kind = rows[i].kind
                    var j = i
                    while (j + 1 < rows.size && rows[j + 1].kind == kind) j++
                    val count = j - i + 1
                    val expanded = open != null && kind in open
                    val squeeze = !expanded && count > 1
                    val innerGap = if (!squeeze) {
                        gap
                    } else {
                        when {
                            count == 2 -> 3f * dp
                            count == 3 -> 2f * dp
                            count <= 5 -> 1.5f * dp
                            else -> 1f * dp
                        }
                    }
                    val laneH = if (!squeeze) {
                        rowH
                    } else {
                        val minLaneH = 3f * dp
                        ((rowH - innerGap * (count - 1)).coerceAtLeast(minLaneH * count)) / count
                    }
                    val groupBefore = if (i == 1) Track.FIRST_GAP * dp else gap
                    var laneTop = y + groupBefore
                    val groupTop = laneTop
                    for (k in i..j) {
                        tops[k] = laneTop
                        laneHeights[k] = laneH
                        squeezedMask[k] = squeeze
                        laneTop += laneH + if (k < j) innerGap else 0f
                    }
                    val groupBottom = tops[j] + laneH
                    kindGroups.add(KindGroup(kind = kind, startIndex = i, endIndex = j, expanded = expanded, top = groupTop, bottom = groupBottom))
                    y = groupBottom
                    i = j + 1
                }
                tops[rows.size] = y + gap
            }
            adds = (if (showAddAudio) 1 else 0) + (if (showAddText) 1 else 0)
            maxScroll = max(0f, tops[max(1, rows.size)] + adds * (addH + gap) + 24 * dp + bottomInsetPx - height)
        }
        clampedScroll = vScroll.coerceIn(0f, maxScroll)
    }

    fun x(t: Long): Float = width / 2f + (t - playhead) * pxPerUs
    fun time(x: Float): Long = playhead + ((x - width / 2f) / pxPerUs).toLong()

    fun rawRowTop(index: Int): Float =
        if (index == 0) mainTop else tops[index.coerceIn(1, rows.size.coerceAtLeast(1))]

    /** The tops of the rows under the main track: the rows first, then the add rows under them. */
    fun rowTop(index: Int): Float = rawRowTop(index) - clampedScroll

    private fun hintTop(slot: Int): Float = rowTop(max(1, rows.size)) + slot * (addH + gap)

    fun rowHeight(index: Int): Float = if (index == 0) mainH else laneHeights.getOrElse(index) { rowH }

    fun isSqueezed(index: Int): Boolean = index in squeezedMask.indices && squeezedMask[index]

    /** Single left-side icon tile for a [KindGroup] (one icon per kind, not per lane). */
    fun groupTileRect(group: KindGroup): Rect {
        val top = group.top - clampedScroll
        val bottom = group.bottom - clampedScroll
        val tileTop = if (!group.expanded) {
            top + ((bottom - top) - rowH).coerceAtLeast(0f) / 2f
        } else {
            top
        }
        val right = coverTile.right
        return Rect(right - 29 * dp, tileTop, right, tileTop + rowH)
    }

    fun clipRect(rowIndex: Int, clip: ClipView): Rect {
        val top = rowTop(rowIndex)
        val left = x(clip.startUs)
        val right = x(clip.startUs + clip.durationUs)
        return Rect(left, top, right, top + rowHeight(rowIndex))
    }

    /** The clip at a point, with its row index: the one drawn on top where clips of a row overlap. */
    fun hit(at: Offset): Pair<Int, ClipView>? {
        rows.forEachIndexed { i, row ->
            if (folded(i)) return@forEachIndexed
            row.clips.lastOrNull { c -> clipRect(i, c).contains(at) }?.let { return i to it }
        }
        // When lanes are squeezed, allow a small vertical tolerance across the thin inner gaps.
        var best: Pair<Int, ClipView>? = null
        var bestDist = 4f * dp
        rows.forEachIndexed { i, row ->
            if (!isSqueezed(i)) return@forEachIndexed
            row.clips.lastOrNull { c ->
                val r = clipRect(i, c)
                at.x in r.left..r.right && at.y in (r.top - bestDist)..(r.bottom + bestDist)
            }?.let { c ->
                val r = clipRect(i, c)
                val dist = abs(at.y - r.center.y)
                if (dist < bestDist) {
                    bestDist = dist
                    best = i to c
                }
            }
        }
        return best
    }

    /** The add button, pinned at the right of the main row. */
    val addButton: Rect
        get() {
            val s = 36 * dp
            val top = rowTop(0) + (mainH - s) / 2
            return Rect(width - s - 12 * dp, top, width - 12 * dp, top + s)
        }

    /** The cover tile, just before time 0. */
    val coverTile: Rect
        get() {
            val right = x(0) - (Track.HANDLE + 10) * dp
            val top = rowTop(0)
            return Rect(right - mainH, top, right, top + mainH)
        }

    /** The mute-sound tile, before the cover. */
    val muteTile: Rect
        get() {
            val c = coverTile
            return Rect(c.left - 14 * dp - 40 * dp, c.top, c.left - 14 * dp, c.bottom)
        }

    /** The transition buttons at the main track's cuts: the clip after each cut. A selected clip's handles cover the cuts at its ends. */
    fun transitionButtons(selected: String?): List<Pair<Rect, ClipView>> {
        val main = rows.firstOrNull() ?: return emptyList()
        if (main.clips.size <= 1) return emptyList()
        val s = 20 * dp
        val cy = rowTop(0) + mainH / 2
        val out = ArrayList<Pair<Rect, ClipView>>(main.clips.size - 1)
        for (i in 0 until main.clips.size - 1) {
            val prev = main.clips[i]
            val next = main.clips[i + 1]
            if (prev.id == selected || next.id == selected) continue
            val cx = x(next.startUs)
            out.add(Rect(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2) to next)
        }
        return out
    }

    /** The "add audio" hint row, when there is no sound yet: from the start to the right edge. */
    val addAudioRow: Rect?
        get() {
            if (!showAddAudio) return null
            val top = hintTop(0)
            return Rect(x(0), top, width, top + addH)
        }

    /** The "add text" hint row, when there are no titles yet. */
    val addTextRow: Rect?
        get() {
            if (!showAddText) return null
            val top = hintTop(if (showAddAudio) 1 else 0)
            return Rect(x(0), top, width, top + addH)
        }

    /** The small icon tile at the left of a hint row, under the cover. */
    fun hintTile(row: Rect): Rect {
        val right = coverTile.right
        return Rect(right - 29 * dp, row.top, right, row.bottom)
    }
}

private class TimelineClockCache {
    var lastNowSec = -1L
    var nowResult: androidx.compose.ui.text.TextLayoutResult? = null
    var lastTotalUs = -1L
    var totalResult: androidx.compose.ui.text.TextLayoutResult? = null
    var addAudioLabel: androidx.compose.ui.text.TextLayoutResult? = null
    var addTextLabel: androidx.compose.ui.text.TextLayoutResult? = null
    var muteLabel: androidx.compose.ui.text.TextLayoutResult? = null
    var unmuteLabel: androidx.compose.ui.text.TextLayoutResult? = null
    var lastMuteWidthPx = -1
    var coverLabel: androidx.compose.ui.text.TextLayoutResult? = null
    val nowStyle = TextStyle(color = Palette.Text, fontSize = 12.sp)
    val totalStyle = TextStyle(color = Palette.TextSecondary, fontSize = 12.sp)
    val rulerStyle = TextStyle(color = Palette.TextSecondary, fontSize = 11.sp)
    val layout = Layout()
}

private val MMSS_CACHE = Array(3600) { sec -> "%02d:%02d".format(sec / 60, sec % 60) }
private val FRAME_LABEL_CACHE = Array(120) { f -> "${f}f" }

@Composable
fun Timeline(
    vm: EditorViewModel,
    modifier: Modifier,
    bottomInsetPx: Float = 0f,
    onScrubbingChange: (Boolean) -> Unit = {},
) {
    androidx.compose.runtime.SideEffect { io.github.artcraftandroid.capcraft.core.PerfMonitor.recordRecomposition("timeline") }
    val density = LocalDensity.current
    val dp = density.density
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val measurer = rememberTextMeasurer(cacheSize = 256)
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableFloatStateOf(1f) }
    var vScroll by remember { mutableFloatStateOf(0f) }
    /** A trim being dragged: clip id, head or tail, the offset so far in µs. */
    var trim by remember { mutableStateOf<Triple<String, Boolean, Long>?>(null) }
    var fling by remember { mutableStateOf<Job?>(null) }
    /** A clip picked up by a long press. */
    var drag by remember { mutableStateOf<Drag?>(null) }
    val haptics = LocalHapticFeedback.current
    val drawCache = remember { TimelineClockCache() }

    val mainPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        if (uris.isNotEmpty()) vm.addToMain(uris)
    }

    val plus = rememberVectorPainter(LucideIcons.Plus)
    val volumeOn = rememberVectorPainter(LucideIcons.Volume2)
    val volumeOff = rememberVectorPainter(LucideIcons.VolumeX)
    val textIcon = rememberVectorPainter(LucideIcons.Type)
    val effectIcon = rememberVectorPainter(LucideIcons.Sparkles)
    val filterIcon = rememberVectorPainter(LucideIcons.Blend)
    val musicIcon = rememberVectorPainter(LucideIcons.Music)
    val pencilIcon = rememberVectorPainter(LucideIcons.Pencil)
    // painters keep one drawing at one size: the hint rows get their own
    val hintPlus = rememberVectorPainter(LucideIcons.Plus)
    val hintNote = rememberVectorPainter(LucideIcons.Music2)
    val hintText = rememberVectorPainter(LucideIcons.Type)
    val hintOverlay = rememberVectorPainter(LucideIcons.PictureInPicture2)
    val hintEffect = rememberVectorPainter(LucideIcons.Star)
    val hintFilter = rememberVectorPainter(LucideIcons.Blend)

    val timeline = vm.timeline
    val activeKinds = openKinds(vm)
    val rows = remember(timeline, timeline?.revision, timeline?.rows) {
        timeline?.rows?.let(::orderedRows).orEmpty()
    }
    val hasClips = rows.any { it.clips.isNotEmpty() }
    // a gesture reads the rows as they are now: a press that selects a clip opens its kind mid-gesture
    val currentRows = rememberUpdatedState(rows)
    var canvasHeightPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(timeline?.revision, timeline?.createdId, activeKinds, canvasHeightPx, bottomInsetPx) {
        if (canvasHeightPx <= 0f) return@LaunchedEffect
        val pxPerUs = Track.DP_PER_SECOND * dp * zoom / 1_000_000f
        val layout = Layout(1080f, canvasHeightPx, dp, vm.playhead, pxPerUs, vScroll, rows, activeKinds, bottomInsetPx)
        vScroll = computeScrollForRow(layout, rows, timeline?.createdId.orEmpty(), vScroll, canvasHeightPx, dp)
    }

    Box(
        modifier.onGloballyPositioned { coords ->
            if (BuildConfig.DEBUG && hasClips && coords.size.height <= 0) {
                android.util.Log.e("FlarecutTimeline", "Assertion failed: project has clips but Timeline height=${coords.size.height}")
                throw AssertionError("Timeline height is 0 while project has clips")
            }
        },
    ) {
        Canvas(
            Modifier
                .fillMaxSize()
                .onSizeChanged { canvasHeightPx = it.height.toFloat() }
                .pointerInput(vm) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        fling?.cancel()
                        val pxPerUs0 = Track.DP_PER_SECOND * dp * zoom / 1_000_000f
                        val rows = currentRows.value
                        val layout0 = Layout(size.width.toFloat(), size.height.toFloat(), dp, vm.playhead, pxPerUs0, vScroll, rows, openKinds(vm), bottomInsetPx)
                        // A handle of the selected clip?
                        val sel = vm.selected?.let { id ->
                            rows.indexOfFirst { r -> r.clips.any { it.id == id } }.takeIf { it >= 0 }?.let { i ->
                                i to rows[i].clips.first { it.id == id }
                            }
                        }
                        val handle = sel?.let { (i, c) ->
                            val r = layout0.clipRect(i, c)
                            val h = Track.HANDLE * dp
                            when {
                                Rect(r.left - h - 6 * dp, r.top, r.left + 6 * dp, r.bottom).contains(down.position) -> c.id to true
                                Rect(r.right - 6 * dp, r.top, r.right + h + 6 * dp, r.bottom).contains(down.position) -> c.id to false
                                else -> null
                            }
                        }
                        val under = if (handle == null) layout0.hit(down.position) else null
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        // 0 pending, 1 scrub, 2 pinch, 3 trim, 4 vertical, 5 drag a clip
                        var mode = if (handle != null) 3 else 0
                        var moved = Offset.Zero
                        var startSpan = 0f
                        var startZoom = zoom
                        val startPlayhead = vm.playhead
                        var trimDelta = 0L
                        var snapped: Long? = null
                        var lifted = false
                        // where the finger is across: an edge held against the side of the screen runs the timeline on
                        var fingerX = down.position.x
                        /** The trimmed edge drawn [trimDelta] from where it was, or on what it snaps to within [threshold]. */
                        fun showTrim(threshold: Long) {
                            val (id, head) = handle!!
                            val clip = vm.clip(id)
                            if (clip != null) trimDelta = trimDelta.coerceIn(trimRange(clip, head))
                            var shown = trimDelta
                            if (clip != null) {
                                val origin = if (head) clip.startUs else clip.startUs + clip.durationUs
                                val target = snapTarget(origin + trimDelta, snapTargets(currentRows.value, id, vm.playhead) + vm.allBeatTimes(), threshold)
                                if (target != null) shown = (target - origin).coerceIn(trimRange(clip, head))
                                if (target != snapped && target != null) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                snapped = target
                            }
                            trim = Triple(id, head, shown)
                        }
                        // A press held on a clip without moving picks it up.
                        if (under != null) {
                            val held = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                var outcome = false
                                while (true) {
                                    val e = awaitPointerEvent()
                                    val c = e.changes.first()
                                    if (!c.pressed) { lifted = true; break }
                                    if (e.changes.count { it.pressed } > 1) break
                                    moved += c.positionChange()
                                    tracker.addPosition(c.uptimeMillis, c.position)
                                    if (abs(moved.x) > touchSlop || abs(moved.y) > touchSlop) break
                                }
                                outcome
                            } == null
                            if (held) {
                                mode = 5
                                if (vm.playing) vm.stop()
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                vm.select(under.second.id)
                                // selected, its kind opens with its lanes apart: the drag goes on from its own lane's row
                                val opened = vm.timeline?.rows?.let(::orderedRows).orEmpty()
                                val lane = opened.indexOfFirst { r -> r.clips.any { it.id == under.second.id } }
                                drag = Drag(under.second.id, if (lane >= 0) lane else under.first, 0f, 0f)
                            } else if (abs(moved.x) > touchSlop || abs(moved.y) > touchSlop) {
                                mode = if (abs(moved.y) > abs(moved.x) * 1.2f && layout0.maxScroll > 0f) 4 else 1
                                if (mode == 1 && vm.playing) vm.stop()
                            }
                        }
                        while (!lifted) {
                            // An edge dragged to the side of the screen would stop there with the timeline: held
                            // within this of either side, the timeline scrolls on under it and the edge goes with it,
                            // so an image is drawn out to a long sound's end in one drag.
                            val edgeZone = 40 * dp
                            val atSide = mode == 3 && (fingerX < edgeZone || fingerX > size.width - edgeZone)
                            val event = if (atSide) withTimeoutOrNull(16L) { awaitPointerEvent() } else awaitPointerEvent()
                            if (event == null) {
                                val pxPerUs = Track.DP_PER_SECOND * dp * zoom / 1_000_000f
                                // faster the nearer the side, up to about a screen's width a second
                                val depth = if (fingerX < edgeZone) (edgeZone - fingerX) / edgeZone else (fingerX - (size.width - edgeZone)) / edgeZone
                                val stepPx = (4 + 12 * depth.coerceIn(0f, 1f)) * dp * (if (fingerX < edgeZone) -1 else 1)
                                // no further than the edge may go: at its limit the timeline stops too
                                val (id, head) = handle!!
                                val step = vm.clip(id)?.let { clip ->
                                    (trimDelta + (stepPx / pxPerUs).toLong()).coerceIn(trimRange(clip, head)) - trimDelta
                                } ?: 0L
                                if (step != 0L) {
                                    val before = vm.playhead
                                    vm.scrub(before + step)
                                    trimDelta += vm.playhead - before
                                    showTrim((8 * dp / pxPerUs).toLong())
                                }
                                continue
                            }
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2 && mode != 3 && mode != 5) {
                                val a = pressed[0].position
                                val b = pressed[1].position
                                val span = hypot(a.x - b.x, a.y - b.y)
                                if (mode != 2) {
                                    mode = 2
                                    startSpan = span
                                    startZoom = zoom
                                    if (vm.playing) vm.stop()
                                } else if (startSpan > 0f) {
                                    zoom = (startZoom * span / startSpan).coerceIn(Track.MIN_ZOOM, Track.MAX_ZOOM)
                                }
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            val change = event.changes.first()
                            val delta = change.positionChange()
                            fingerX = change.position.x
                            moved += delta
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val pxPerUs = Track.DP_PER_SECOND * dp * zoom / 1_000_000f
                            val threshold = (8 * dp / pxPerUs).toLong()
                            when (mode) {
                                0 -> if (abs(moved.x) > touchSlop || abs(moved.y) > touchSlop) {
                                    mode = if (abs(moved.y) > abs(moved.x) * 1.2f && layout0.maxScroll > 0f) 4 else 1
                                    if (mode == 1) {
                                        if (vm.playing) vm.stop()
                                        onScrubbingChange(true)
                                    }
                                }
                                1 -> {
                                    onScrubbingChange(true)
                                    vm.scrub(vm.playhead - (delta.x / pxPerUs).toLong())
                                }
                                3 -> {
                                    onScrubbingChange(true)
                                    trimDelta += (delta.x / pxPerUs).toLong()
                                    showTrim(threshold)
                                }
                                4 -> {
                                    val l = Layout(size.width.toFloat(), size.height.toFloat(), dp, vm.playhead, pxPerUs, vScroll, currentRows.value, openKinds(vm), bottomInsetPx)
                                    vScroll = (vScroll - delta.y).coerceIn(0f, l.maxScroll)
                                }
                                5 -> {
                                    val d = drag
                                    if (d != null) {
                                        val raw = d.dx + delta.x
                                        var shownDx = raw
                                        val clip = vm.clip(d.clipId)
                                        if (clip != null && d.row != 0) {
                                            val start = clip.startUs + (raw / pxPerUs).toLong()
                                            val end = start + clip.durationUs
                                            val targets = snapTargets(currentRows.value, clip.id, vm.playhead) + vm.allBeatTimes()
                                            val shift = snapTarget(start, targets, threshold)?.let { it - start }
                                                ?: snapTarget(end, targets, threshold)?.let { it - end }
                                            if (shift != null) shownDx = raw + shift * pxPerUs
                                            val now = shift?.let { start + it }
                                            if (now != snapped && now != null) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            snapped = now
                                        }
                                        drag = d.copy(dx = raw, dy = d.dy + delta.y, shownDx = shownDx)
                                    }
                                }
                            }
                            if (mode != 0) change.consume()
                        }
                        when (mode) {
                            0 -> onTap(vm, layout0, down.position, startPlayhead, mainPicker::launch)
                            1 -> {
                                val v = tracker.calculateVelocity().x
                                val pxPerUs = Track.DP_PER_SECOND * dp * zoom / 1_000_000f
                                if (abs(v) > 300f) {
                                    fling = scope.launch {
                                        try {
                                            var last = 0f
                                            AnimationState(0f, -v).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                                                val d = value - last
                                                last = value
                                                vm.scrub(vm.playhead + (d / pxPerUs).toLong())
                                            }
                                        } finally {
                                            onScrubbingChange(false)
                                        }
                                    }
                                } else {
                                    onScrubbingChange(false)
                                }
                            }
                            3 -> {
                                onScrubbingChange(false)
                                val shown = trim?.third ?: trimDelta
                                trim = null
                                if (shown != 0L) vm.edit { trim(handle!!.first, handle.second, shown) }
                            }
                            5 -> {
                                val d = drag
                                drag = null
                                if (d != null) dropClip(vm, currentRows.value, d, Track.DP_PER_SECOND * dp * zoom / 1_000_000f, dp)
                            }
                        }
                        if (mode != 1) onScrubbingChange(false)
                    }
                },
        ) {
            @Suppress("UNUSED_EXPRESSION") Thumbs.version.intValue
            val playheadUs = vm.playhead
            val pxPerUs = Track.DP_PER_SECOND * dp * zoom / 1_000_000f
            val layout = drawCache.layout
            try {
                if (BuildConfig.DEBUG && hasClips && size.height <= 1f) {
                    throw AssertionError("Timeline Canvas height=${size.height} while project has clips")
                }
                layout.update(size.width, size.height, dp, playheadUs, pxPerUs, vScroll.coerceAtMost(Float.MAX_VALUE), rows, activeKinds, bottomInsetPx)

                drawRect(Palette.Timeline)
                drawRuler(layout, measurer, drawCache.rulerStyle)
                // the time, at the left of the ruler band (cached per second: zero alloc during playback frames)
                val nowSec = (playheadUs.coerceAtLeast(0L) / 1_000_000L)
                val now = drawCache.nowResult?.takeIf { drawCache.lastNowSec == nowSec }
                    ?: measurer.measure(mmss(playheadUs), drawCache.nowStyle).also {
                        drawCache.lastNowSec = nowSec
                        drawCache.nowResult = it
                    }
            val totalUs = timeline?.durationUs ?: 0L
            val total = drawCache.totalResult?.takeIf { drawCache.lastTotalUs == totalUs }
                ?: measurer.measure(" / " + clock(totalUs), drawCache.totalStyle).also {
                    drawCache.lastTotalUs = totalUs
                    drawCache.totalResult = it
                }
            val labelY = 8 * dp
            drawRect(Palette.Timeline, Offset.Zero, Size(16 * dp + now.size.width + total.size.width + 8 * dp, layout.rulerH + 2 * dp))
            drawText(now, topLeft = Offset(16 * dp, labelY))
            drawText(total, topLeft = Offset(16 * dp + now.size.width, labelY))
            clipRect(top = layout.rulerH + 2 * dp) {
                // Keep a subtle lane band behind non-main, non-overlay rows only when at full row height
                for (index in 1 until rows.size) {
                    val row = rows[index]
                    if (row.kind == RowKind.OVERLAY || layout.isSqueezed(index)) continue
                    val top = layout.rowTop(index)
                    drawRect(Palette.HintRow, Offset(layout.x(0), top), Size(size.width - layout.x(0), layout.rowHeight(index)))
                }
                val selId = vm.selected
                for (index in 0 until rows.size) {
                    val row = rows[index]
                    val clips = row.clips
                    // Draw non-selected clips first, then the selected clip last so its handles lie over its neighbours
                    for (pass in 0..1) {
                        for (ci in 0 until clips.size) {
                            val clip = clips[ci]
                            if ((clip.id == selId) != (pass == 1)) continue
                            var r = layout.clipRect(index, clip)
                            val t = trim
                            if (t != null && t.first == clip.id) {
                                val dx = t.third * pxPerUs
                                r = if (t.second) r.copy(left = min(r.left + dx, r.right - 4 * dp)) else r.copy(right = max(r.right + dx, r.left + 4 * dp))
                            }
                            val d = drag
                            if (d != null && d.clipId == clip.id) continue
                            if (r.right < 0 || r.left > size.width) continue
                            if (layout.folded(index)) {
                                drawRect(foldColour(row.kind), Offset(r.left, r.top), Size(r.width, layout.foldH))
                                continue
                            }
                            drawClip(vm, row.kind, clip, r, layout, measurer, textIcon, effectIcon, filterIcon, musicIcon)
                        }
                    }
                }
                // the clip being dragged, over the others
                drag?.let { d ->
                    val row = rows.getOrNull(d.row) ?: return@let
                    val clip = row.clips.firstOrNull { it.id == d.clipId } ?: return@let
                    val r = layout.clipRect(d.row, clip).translate(d.shownDx, if (d.row == 0) 0f else d.dy)
                    drawRoundRect(Color(0x55000000), r.topLeft + Offset(0f, 4 * dp), r.size, CornerRadius(4 * dp))
                    drawClip(vm, row.kind, clip, r, layout, measurer, textIcon, effectIcon, filterIcon, musicIcon)
                    if (d.row == 0) {
                        // where it will land among the main track's clips
                        val x = mainDropX(layout, row, clip, r.center.x)
                        drawLine(Palette.Accent, Offset(x, r.top - 4 * dp), Offset(x, r.bottom + 4 * dp), 3 * dp)
                    }
                }
                // transitions between main-track clips (zero list allocation)
                val mainRow = rows.firstOrNull()
                if (mainRow != null && mainRow.clips.size > 1) {
                    val btnSide = 20 * dp
                    val cy = layout.rowTop(0) + layout.mainH / 2
                    for (i in 0 until mainRow.clips.size - 1) {
                        val prev = mainRow.clips[i]
                        val next = mainRow.clips[i + 1]
                        if (prev.id == selId || next.id == selId) continue
                        val cxBtn = layout.x(next.startUs)
                        val rLeft = cxBtn - btnSide / 2
                        val rRight = cxBtn + btnSide / 2
                        if (rRight < 0f || rLeft > size.width) continue
                        val rTop = cy - btnSide / 2
                        drawRoundRect(Color.White, Offset(rLeft, rTop), Size(btnSide, btnSide), CornerRadius(4 * dp))
                        if (next.transitionId.isNotEmpty()) {
                            val hw = 4.5f * dp
                            val hh = 4f * dp
                            val tp = Path().apply {
                                moveTo(cxBtn - hw, cy - hh); lineTo(cxBtn, cy); lineTo(cxBtn - hw, cy + hh); close()
                                moveTo(cxBtn + hw, cy - hh); lineTo(cxBtn, cy); lineTo(cxBtn + hw, cy + hh); close()
                            }
                            drawPath(tp, Color(0xFF333333), style = Stroke(1.6f * dp, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                        } else {
                            drawRect(Color(0xFF1C1C1C), Offset(cxBtn - 1 * dp, cy - 4.5f * dp), Size(2 * dp, 9 * dp))
                        }
                    }
                }
                drawLeadingTiles(vm, layout, measurer, drawCache, volumeOn, volumeOff, pencilIcon)
                // Show ONE icon tile per layer kind group (squeezed or expanded), never one per lane.
                for (gi in 0 until layout.kindGroups.size) {
                    val group = layout.kindGroups[gi]
                    val icon = when (group.kind) {
                        RowKind.AUDIO -> hintNote
                        RowKind.TEXT -> hintText
                        RowKind.OVERLAY -> hintOverlay
                        RowKind.EFFECT -> hintEffect
                        RowKind.FILTER -> hintFilter
                        else -> null
                    } ?: continue
                    val tile = layout.groupTileRect(group)
                    if (tile.right > 0) {
                        val tint = if (group.expanded) Palette.DockText else Palette.HintIcon
                        drawRoundRect(Palette.HintRow, tile.topLeft, tile.size, CornerRadius(3 * dp))
                        val t = 16 * dp
                        translate(tile.left + (tile.width - t) / 2, tile.top + (tile.height - t) / 2) {
                            with(icon) { draw(Size(t, t), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(tint)) }
                        }
                    }
                }
                layout.addAudioRow?.let { r ->
                    drawRect(Palette.HintRow, r.topLeft, r.size)
                    val s = 14 * dp
                    translate(r.left + 7 * dp, r.top + (r.height - s) / 2) {
                        with(hintPlus) { draw(Size(s, s), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Palette.TextSecondary)) }
                    }
                    val label = drawCache.addAudioLabel ?: measurer.measure("Add audio", TextStyle(color = Palette.TextSecondary, fontSize = 12.sp)).also { drawCache.addAudioLabel = it }
                    drawText(label, topLeft = Offset(r.left + 7 * dp + s + 5 * dp, r.top + (r.height - label.size.height) / 2))
                    val tile = layout.hintTile(r)
                    if (tile.right > 0) {
                        drawRoundRect(Palette.HintRow, tile.topLeft, tile.size, CornerRadius(3 * dp))
                        val t = 16 * dp
                        translate(tile.left + (tile.width - t) / 2, tile.top + (tile.height - t) / 2) {
                            with(hintNote) { draw(Size(t, t), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Palette.HintIcon)) }
                        }
                    }
                }
                layout.addTextRow?.let { r ->
                    drawRect(Palette.HintRow, r.topLeft, r.size)
                    val s = 14 * dp
                    translate(r.left + 7 * dp, r.top + (r.height - s) / 2) {
                        with(hintPlus) { draw(Size(s, s), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Palette.TextSecondary)) }
                    }
                    val label = drawCache.addTextLabel ?: measurer.measure("Add text", TextStyle(color = Palette.TextSecondary, fontSize = 12.sp)).also { drawCache.addTextLabel = it }
                    drawText(label, topLeft = Offset(r.left + 7 * dp + s + 5 * dp, r.top + (r.height - label.size.height) / 2))
                    val tile = layout.hintTile(r)
                    if (tile.right > 0) {
                        drawRoundRect(Palette.HintRow, tile.topLeft, tile.size, CornerRadius(3 * dp))
                        val t = 16 * dp
                        translate(tile.left + (tile.width - t) / 2, tile.top + (tile.height - t) / 2) {
                            with(hintText) { draw(Size(t, t), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Palette.HintIcon)) }
                        }
                    }
                }
                // the add button stays at the right
                val a = layout.addButton
                drawRoundRect(Color.White, a.topLeft, a.size, CornerRadius(6 * dp))
                translate(a.left + 7 * dp, a.top + 7 * dp) {
                    with(plus) { draw(Size(a.width - 14 * dp, a.height - 14 * dp), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.Black)) }
                }
            }
            // the playhead, fixed at the centre
            val cx = size.width / 2
            drawLine(Color.White, Offset(cx, layout.rulerH + 3 * dp), Offset(cx, size.height), strokeWidth = 2 * dp)
            if (layout.maxScroll > 0f) {
                val trackTop = layout.rulerH + 6 * dp
                val trackBottom = (size.height - bottomInsetPx - 6 * dp).coerceAtLeast(trackTop + 24 * dp)
                val trackH = (trackBottom - trackTop).coerceAtLeast(1f)
                val contentH = size.height + layout.maxScroll
                val thumbH = (trackH * (size.height / contentH)).coerceIn(24 * dp, trackH)
                val frac = (layout.clampedScroll / layout.maxScroll).coerceIn(0f, 1f)
                val thumbY = trackTop + frac * (trackH - thumbH)
                drawRoundRect(
                    Color(0x66FFFFFF),
                    Offset(size.width - 5 * dp, thumbY),
                    Size(3 * dp, thumbH),
                    CornerRadius(1.5f * dp),
                )
            }
            if (AppSettings.timelineDebugOverlay) {
                val clipsSummary = if (rows.isEmpty()) "0" else rows.joinToString(",") { "${it.kind.name.take(1)}:${it.clips.size}" }
                val dbgText = "TL ${size.width.roundToInt()}x${size.height.roundToInt()} rows=${rows.size} [$clipsSummary]\n" +
                    "rulerH=${layout.rulerH.roundToInt()} scroll=${layout.clampedScroll.roundToInt()}/${layout.maxScroll.roundToInt()} t=${playheadUs / 1000}ms"
                val dbgLayout = measurer.measure(
                    dbgText,
                    TextStyle(color = Color(0xFF8FF7A7), fontSize = 9.sp, lineHeight = 11.sp),
                )
                val padX = 6 * dp
                val padY = 4 * dp
                val boxW = dbgLayout.size.width + padX * 2
                val boxH = dbgLayout.size.height + padY * 2
                val boxX = (size.width - boxW - 8 * dp).coerceAtLeast(8 * dp)
                val boxY = layout.rulerH + 4 * dp
                drawRoundRect(Color(0xCC0B0E12), Offset(boxX, boxY), Size(boxW, boxH), CornerRadius(6 * dp))
                drawText(dbgLayout, topLeft = Offset(boxX + padX, boxY + padY))
            }
            } catch (t: Throwable) {
                android.util.Log.e("FlarecutTimeline", "Timeline draw error", t)
                drawRect(Palette.Timeline)
                val errMsg = "Timeline error: ${t.message ?: t::class.java.simpleName}"
                val errStyle = TextStyle(color = Palette.Danger, fontSize = 11.sp)
                val errLayout = measurer.measure(
                    errMsg,
                    errStyle,
                    constraints = androidx.compose.ui.unit.Constraints(maxWidth = (size.width - 24 * dp).roundToInt().coerceAtLeast(48)),
                )
                drawRoundRect(
                    Color(0xD91A0B0D),
                    Offset(8 * dp, 8 * dp),
                    Size(errLayout.size.width + 16 * dp, errLayout.size.height + 12 * dp),
                    CornerRadius(6 * dp),
                )
                drawText(errLayout, topLeft = Offset(16 * dp, 14 * dp))
            }
        }
    }
}

/** A clip being dragged: where it was picked up, how far it has moved, and how far it is drawn moved (snapped). */
private data class Drag(val clipId: String, val row: Int, val dx: Float, val dy: Float, val shownDx: Float = dx)

/**
 * How far a trimmed edge may go from where it was: never past the clip's other end (a tenth of a
 * second short of it), and for a file's clip never past the file's ends; a still or a title stretches
 * as far as it is drawn.
 */
private fun trimRange(clip: ClipView, head: Boolean): LongRange {
    val file = clip.kind == "video" || clip.kind == "audio"
    val speed = clip.speed.takeIf { it > 0 } ?: 1.0
    val least = 100_000L
    return if (head) {
        val earliest = if (file) -(clip.sourceStartUs / speed).toLong() else -clip.startUs
        earliest..(clip.durationUs - least).coerceAtLeast(earliest)
    } else {
        val latest = if (file && clip.mediaDurationUs > 0) {
            ((clip.mediaDurationUs - clip.sourceStartUs) / speed).toLong() - clip.durationUs
        } else {
            Long.MAX_VALUE / 4
        }
        (least - clip.durationUs).coerceAtMost(latest)..latest
    }
}

/** Times a moving edge snaps to: the playhead and every other clip's ends. */
private fun snapTargets(rows: List<RowView>, except: String, playhead: Long): List<Long> =
    listOf(playhead) + rows.flatMap { r -> r.clips.filter { it.id != except }.flatMap { listOf(it.startUs, it.startUs + it.durationUs) } }

/** The target nearest [time] within [threshold], or null. */
private fun snapTarget(time: Long, targets: List<Long>, threshold: Long): Long? =
    targets.minByOrNull { abs(it - time) }?.takeIf { abs(it - time) <= threshold }

/** Where a main-track clip dragged to [centerX] lands: the cut before the clip whose middle is past it. */
private fun mainDropX(layout: Layout, row: RowView, moving: ClipView, centerX: Float): Float {
    val others = row.clips.filter { it.id != moving.id }
    var t = 0L
    for (c in others) {
        val mid = layout.x(t + c.durationUs / 2)
        if (centerX < mid) return layout.x(t)
        t += c.durationUs
    }
    return layout.x(t)
}

/** Lets go of a dragged clip: main-track clips change place in the order; others move in time and between rows of their kind. */
private fun dropClip(vm: EditorViewModel, rows: List<RowView>, d: Drag, pxPerUs: Float, dp: Float) {
    val row = rows.getOrNull(d.row) ?: return
    val clip = row.clips.firstOrNull { it.id == d.clipId } ?: return
    if (d.row == 0) {
        val others = row.clips.filter { it.id != clip.id }
        val centre = clip.startUs + clip.durationUs / 2 + (d.shownDx / pxPerUs).toLong()
        var t = 0L
        var index = others.size
        for ((i, c) in others.withIndex()) {
            if (centre < t + c.durationUs / 2) { index = i; break }
            t += c.durationUs
        }
        val from = row.clips.indexOfFirst { it.id == clip.id }
        if (index != from) vm.edit { reorderMain(clip.id, index.toUInt()) }
        return
    }
    // rows of the same kind the finger passed over
    val step = (Track.ROW + Track.GAP) * dp
    val target = (d.row + (d.dy / step).roundToInt()).coerceIn(1, rows.size - 1)
    val trackId = rows.getOrNull(target)?.takeIf { it.kind == row.kind }?.trackId ?: ""
    val start = (clip.startUs + (d.shownDx / pxPerUs).toLong()).coerceAtLeast(0)
    if (start != clip.startUs || (trackId.isNotEmpty() && trackId != row.trackId)) {
        vm.edit(select = { clip.id }) { moveClip(clip.id, trackId, start) }
    }
}

private fun onTap(vm: EditorViewModel, layout: Layout, at: Offset, playhead: Long, pickMain: (PickVisualMediaRequest) -> Unit) {
    // choosing several: a tap on a clip adds it or takes it away, and nothing else happens
    vm.chosen?.let { set ->
        val id = layout.hit(at)?.second?.id ?: return
        vm.chosen = if (id in set) set - id else set + id
        return
    }
    if (layout.addButton.contains(at)) {
        pickMain(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        return
    }
    layout.transitionButtons(vm.selected).firstOrNull { it.first.inflate(6 * layout.dp).contains(at) }?.let { (_, next) ->
        vm.select(null)
        vm.panel = Panel.Transition(next.id)
        return
    }
    if (layout.muteTile.contains(at)) {
        vm.toggleMainSound()
        return
    }
    if (layout.coverTile.contains(at)) {
        vm.select(null)
        vm.editingCover = true
        return
    }
    layout.addAudioRow?.let { r ->
        if (r.contains(at) || layout.hintTile(r).contains(at)) { vm.select(null); vm.dock = listOf(DockLevel.Root, DockLevel.Group("audio")); return }
    }
    layout.addTextRow?.let { r ->
        if (r.contains(at) || layout.hintTile(r).contains(at)) { vm.select(null); vm.panel = Panel.Text(null); return }
    }
    layout.kindGroups.firstOrNull { g ->
        val tile = layout.groupTileRect(g)
        tile.right > 0 && tile.inflate(4 * layout.dp).contains(at)
    }?.let { g ->
        val gid = groupIdForKind(g.kind) ?: return
        val activeGid = (vm.dock.lastOrNull() as? DockLevel.Group)?.id
        if (vm.selected == null && activeGid == gid) {
            vm.dock = listOf(DockLevel.Root)
        } else {
            vm.select(null)
            vm.dock = listOf(DockLevel.Root, DockLevel.Group(gid))
        }
        return
    }
    val hit = layout.hit(at)
    if (hit == null) {
        vm.select(null)
        return
    }
    val clip = hit.second
    vm.select(if (vm.selected == clip.id) null else clip.id)
    @Suppress("UNUSED_VARIABLE") val unused = playhead
}

private fun DrawScope.drawRuler(
    layout: Layout,
    measurer: androidx.compose.ui.text.TextMeasurer,
    style: TextStyle,
) {
    val dp = layout.dp
    val secondPx = layout.pxPerUs * 1_000_000f
    val half = Track.DP_PER_SECOND * dp / 2
    val step = STEPS.firstOrNull { it * secondPx > half * 1.01f } ?: STEPS.last()
    val stepUs = (step * 1_000_000).toLong().coerceAtLeast(1)
    val stepPx = step.toFloat() * secondPx
    val subDivs = when {
        stepPx >= 52f * dp -> 10
        stepPx >= 24f * dp -> 5
        else -> 2
    }
    val subStepUs = (stepUs / subDivs).coerceAtLeast(1L)
    val subTickH = 4f * dp
    val majorTickH = 6.5f * dp
    val tickW = 1f * dp
    val subTickColor = Color(0xFF4F5259)
    val majorTickColor = Color(0xFF7B7F88)
    val dotColor = Color(0xFFA7ABB3)
    val first = floor(layout.time(-50f).toDouble() / stepUs).toLong().coerceAtLeast(0)
    val last = ceil(layout.time(layout.width + 50f).toDouble() / stepUs).toLong()
    val labelTop = 8 * dp
    val dotY = 14f * dp

    for (i in first..last) {
        val t = i * stepUs
        val x = layout.x(t)
        // Fine sub-ticks between this major step and the next
        for (s in 1 until subDivs) {
            val sx = layout.x(t + s * subStepUs)
            if (sx in -4f..layout.width + 4f) {
                drawLine(subTickColor, Offset(sx, 0f), Offset(sx, subTickH), strokeWidth = tickW)
            }
        }
        if (x !in -50f..layout.width + 50f) continue
        // Taller major tick at every step
        drawLine(majorTickColor, Offset(x, 0f), Offset(x, majorTickH), strokeWidth = tickW)
        if (i % 2 == 0L) {
            val label = if (step < 1.0) {
                val frames = ((t % 1_000_000) * 30 / 1_000_000).toInt()
                if (t % 1_000_000 == 0L) mmss(t) else if (frames in FRAME_LABEL_CACHE.indices) FRAME_LABEL_CACHE[frames] else "${frames}f"
            } else mmss(t)
            val m = measurer.measure(label, style)
            drawText(m, topLeft = Offset(x - m.size.width / 2f, labelTop))
        } else {
            drawCircle(dotColor, 1.3f * dp, Offset(x, dotY))
        }
    }
}

private fun mmss(us: Long): String {
    val s = (us.coerceAtLeast(0L) / 1_000_000L).toInt()
    if (s in MMSS_CACHE.indices) return MMSS_CACHE[s]
    return "%02d:%02d".format(s / 60, s % 60)
}

private fun DrawScope.drawLeadingTiles(
    vm: EditorViewModel,
    layout: Layout,
    measurer: androidx.compose.ui.text.TextMeasurer,
    drawCache: TimelineClockCache,
    on: androidx.compose.ui.graphics.vector.VectorPainter,
    off: androidx.compose.ui.graphics.vector.VectorPainter,
    pencil: androidx.compose.ui.graphics.vector.VectorPainter,
) {
    val dp = layout.dp
    val main = layout.rows.firstOrNull() ?: return
    if (main.clips.isEmpty()) return
    val mute = layout.muteTile
    if (mute.right > 0) {
        val muted = main.muted
        val icon = if (muted) off else on
        val s = 20 * dp
        translate(mute.left + (mute.width - s) / 2, mute.top + 6 * dp) {
            with(icon) { draw(Size(s, s), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Palette.DockText)) }
        }
        val maxW = mute.width.roundToInt().coerceAtLeast(1)
        if (drawCache.lastMuteWidthPx != maxW) {
            drawCache.lastMuteWidthPx = maxW
            drawCache.muteLabel = null
            drawCache.unmuteLabel = null
        }
        val label = if (muted) {
            drawCache.unmuteLabel ?: measurer.measure(
                "Unmute\nclip",
                TextStyle(color = Palette.DockText, fontSize = 11.sp, lineHeight = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                constraints = androidx.compose.ui.unit.Constraints(maxWidth = maxW),
            ).also { drawCache.unmuteLabel = it }
        } else {
            drawCache.muteLabel ?: measurer.measure(
                "Mute\nclip",
                TextStyle(color = Palette.DockText, fontSize = 11.sp, lineHeight = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                constraints = androidx.compose.ui.unit.Constraints(maxWidth = maxW),
            ).also { drawCache.muteLabel = it }
        }
        drawText(label, topLeft = Offset(mute.left + (mute.width - label.size.width) / 2, mute.top + 28 * dp))
    }
    val cover = layout.coverTile
    if (cover.right > 0) {
        val first = main.clips.first()
        val pic = coverPicture(first, cover.height.roundToInt())
        drawRoundRect(Color(0xFF2A2A2A), cover.topLeft, cover.size, CornerRadius(10 * dp))
        clipRect(left = cover.left, top = cover.top, right = cover.right, bottom = cover.bottom) {
            if (pic != null) drawCropped(pic, cover)
            drawRect(Color(0x33000000), cover.topLeft, cover.size)
        }
        val p = 18 * dp
        translate(cover.left + (cover.width - p) / 2, cover.top + 9 * dp) {
            with(pencil) { draw(Size(p, p), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.White)) }
        }
        val label = drawCache.coverLabel ?: measurer.measure(
            "Cover",
            TextStyle(color = Color.White, fontSize = 11.sp, shadow = androidx.compose.ui.graphics.Shadow(Color(0x99000000), blurRadius = 4f)),
        ).also { drawCache.coverLabel = it }
        drawText(label, topLeft = Offset(cover.left + (cover.width - label.size.width) / 2, cover.top + 29 * dp))
    }
}

private fun coverPicture(clip: ClipView, height: Int): Bitmap? = when (clip.kind) {
    "video" -> Thumbs.still(clip.path, clip.sourceStartUs, height)
    "image" -> Thumbs.still(clip.path, 0, height)
    else -> null
}

/** Clamps bitmap source offset and size so rounded coordinates never exceed [bmpW] x [bmpH]. */
internal fun clampBitmapSrcRect(
    sx: Float,
    sy: Float,
    sw: Float,
    sh: Float,
    bmpW: Int,
    bmpH: Int,
): Pair<IntOffset, IntSize> {
    val maxW = bmpW.coerceAtLeast(1)
    val maxH = bmpH.coerceAtLeast(1)
    val ox = sx.roundToInt().coerceIn(0, maxW - 1)
    val oy = sy.roundToInt().coerceIn(0, maxH - 1)
    val ow = sw.roundToInt().coerceIn(1, maxW - ox)
    val oh = sh.roundToInt().coerceIn(1, maxH - oy)
    return IntOffset(ox, oy) to IntSize(ow, oh)
}

/** Draws [b] filling [r], cropped to keep its shape. */
/** [b] whole inside [r], its shape kept, centred. */
private fun DrawScope.drawFitted(b: Bitmap, r: Rect) {
    if (b.isRecycled || b.width <= 0 || b.height <= 0) return
    val scale = min(r.width / b.width, r.height / b.height)
    val w = b.width * scale
    val h = b.height * scale
    drawImage(
        b.asImageBitmap(),
        dstOffset = IntOffset((r.left + (r.width - w) / 2).roundToInt(), (r.top + (r.height - h) / 2).roundToInt()),
        dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
    )
}

private fun DrawScope.drawCropped(b: Bitmap, r: Rect) {
    if (b.isRecycled || b.width <= 0 || b.height <= 0) return
    val img = b.asImageBitmap()
    val scale = max(r.width / b.width, r.height / b.height)
    val sw = r.width / scale
    val sh = r.height / scale
    val sx = ((b.width - sw) / 2).coerceAtLeast(0f)
    val sy = ((b.height - sh) / 2).coerceAtLeast(0f)
    val (srcOffset, srcSize) = clampBitmapSrcRect(sx, sy, sw, sh, b.width, b.height)
    drawImage(
        img,
        srcOffset = srcOffset,
        srcSize = srcSize,
        dstOffset = IntOffset(r.left.roundToInt(), r.top.roundToInt()),
        dstSize = IntSize(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1)),
    )
}

private fun DrawScope.drawClip(
    vm: EditorViewModel,
    kind: RowKind,
    clip: ClipView,
    r: Rect,
    layout: Layout,
    measurer: androidx.compose.ui.text.TextMeasurer,
    textIcon: androidx.compose.ui.graphics.vector.VectorPainter,
    effectIcon: androidx.compose.ui.graphics.vector.VectorPainter,
    filterIcon: androidx.compose.ui.graphics.vector.VectorPainter,
    musicIcon: androidx.compose.ui.graphics.vector.VectorPainter,
) {
    val dp = layout.dp
    val selected = vm.selected == clip.id
    val inner = Rect(r.left + 1 * dp, r.top, r.right - 1 * dp, r.bottom)
    if (inner.width <= 0f || inner.height <= 0f) return
    val squeezed = r.height < 18f * dp
    val radius = if (squeezed) min(r.height / 2f, 4f * dp) else 4f * dp
    when (clip.kind) {
        "video", "image" -> if (kind == RowKind.TEXT) {
            // a sticker: gold, its picture small at the head, as the reference shows one
            drawRoundRect(Palette.StickerClip, inner.topLeft, inner.size, CornerRadius(radius))
            if (!squeezed) {
                clipRect(inner.left, inner.top, inner.right, inner.bottom) {
                    val s = inner.height - 12 * dp
                    Thumbs.still(clip.path, 0, 96)?.let { drawFitted(it, Rect(Offset(max(inner.left, 0f) + 6 * dp, inner.top + 6 * dp), Size(s, s))) }
                }
            }
        } else {
            drawRoundRect(Palette.OverlayClip, inner.topLeft, inner.size, CornerRadius(radius))
            clipRect(inner.left, inner.top, inner.right, inner.bottom) { drawFrames(clip, inner, layout) }
        }
        "audio" -> {
            drawRoundRect(Palette.AudioClip, inner.topLeft, inner.size, CornerRadius(radius))
            clipRect(inner.left, inner.top, inner.right, inner.bottom) {
                drawWave(vm, clip, inner, layout)
                if (!squeezed) drawLabel(clip.name, musicIcon, inner, measurer, dp)
                // fades: the silence shaded off, with the ramp drawn
                if (clip.fadeInUs > 0) {
                    val x = layout.x(clip.startUs + clip.fadeInUs)
                    val fp = Path().apply { moveTo(inner.left, inner.top); lineTo(x, inner.top); lineTo(inner.left, inner.bottom); close() }
                    drawPath(fp, Color(0x77000000))
                    drawLine(Color(0xCCFFFFFF), Offset(inner.left, inner.bottom), Offset(x, inner.top), 1.2f * dp)
                }
                if (clip.fadeOutUs > 0) {
                    val x = layout.x(clip.startUs + clip.durationUs - clip.fadeOutUs)
                    val fp = Path().apply { moveTo(inner.right, inner.top); lineTo(x, inner.top); lineTo(inner.right, inner.bottom); close() }
                    drawPath(fp, Color(0x77000000))
                    drawLine(Color(0xCCFFFFFF), Offset(x, inner.top), Offset(inner.right, inner.bottom), 1.2f * dp)
                }
            }
            // beat marks along the bottom
            if (!squeezed) {
                val beats = vm.beatTimes(clip)
                for (bi in 0 until beats.size) {
                    drawCircle(Palette.Beat, 2.5f * dp, Offset(layout.x(beats[bi]), inner.bottom - 5 * dp))
                }
            }
        }
        "text", "shape" -> {
            drawRoundRect(if (clip.id in vm.captions) Palette.CaptionClip else Palette.TextClip, inner.topLeft, inner.size, CornerRadius(radius))
            // at rest (squeezed), titles appear as crisp colored pills without clipped glyphs
            if (!squeezed) {
                clipRect(inner.left, inner.top, inner.right, inner.bottom) { drawLabel(clip.text.ifBlank { clip.name }.replace('\n', ' '), if (clip.kind == "text") null else textIcon, inner, measurer, dp) }
            }
        }
        else -> {
            val filter = kind == RowKind.FILTER
            val fill = if (filter) Palette.FilterClip else Palette.EffectClip
            drawRoundRect(fill, inner.topLeft, inner.size, CornerRadius(radius))
            // what an effect treats, then its name, each on a chip, as the reference labels them
            if (!squeezed) {
                clipRect(inner.left, inner.top, inner.right, inner.bottom) {
                    var x = max(inner.left, 0f) + 6 * dp
                    // what it treats shows once its kind is open, as the reference keeps the resting row to names
                    if (!filter && layout.open != null) {
                        val all = vm.rowOf(clip.id)?.allVideos == true
                        x = drawChip(if (all) "All videos" else "Main video", x, inner, Color(0xD9FFFFFF), fill, measurer, dp)
                    }
                    drawChip(clip.name, x, inner, Color(0x24000000), Color(0xE6FFFFFF), measurer, dp)
                }
            }
        }
    }
    if (!squeezed && clip.speed != 1.0 && (clip.kind == "video" || clip.kind == "audio")) {
        val chip = measurer.measure("%.1fx".format(clip.speed), TextStyle(color = Color.White, fontSize = 9.sp))
        drawRoundRect(Color(0x99000000), Offset(inner.left + 3 * dp, inner.bottom - chip.size.height - 4 * dp), Size(chip.size.width + 6f * dp, chip.size.height + 2f * dp), CornerRadius(3 * dp))
        drawText(chip, topLeft = Offset(inner.left + 6 * dp, inner.bottom - chip.size.height - 3 * dp))
    }
    if (clip.json.contains("\"trackFollow\"") && inner.width > 4 * dp) {
        val strip = io.github.artcraftandroid.capcraft.core.AnalysisEngine.trackStripForClipJson(java.io.File(vm.path), clip.json)
        if (strip != null && strip.confidence.isNotEmpty()) {
            val barH = if (squeezed) (inner.height * 0.35f).coerceAtLeast(1.5f * dp) else 3.dp.toPx()
            val topY = inner.bottom - barH - 1 * dp
            val segW = inner.width / strip.confidence.size
            clipRect(inner.left, inner.top, inner.right, inner.bottom) {
                for (bi in strip.confidence.indices) {
                    val sx = inner.left + bi * segW
                    if (sx + segW < 0f || sx > layout.width) continue
                    val lostSeg = strip.lost[bi]
                    val conf = strip.confidence[bi]
                    val segColor = when {
                        lostSeg || conf < 0.3f -> Color(0xFFFF453A)
                        conf < 0.7f -> Color(0xFFFFB800)
                        else -> Color(0xFF34C759)
                    }
                    drawRect(segColor, Offset(sx, topY), Size(segW + 0.5f, barH))
                }
            }
        }
    }
    // one of several chosen together: outlined, with no handles to trim it by
    if (vm.chosen?.contains(clip.id) == true) {
        drawRoundRect(Color.White, Offset(r.left, r.top), r.size, CornerRadius(radius), style = Stroke(1.5f * dp))
    }
    if (selected) {
        val h = Track.HANDLE * dp
        drawRoundRect(Color.White, Offset(r.left, r.top), r.size, CornerRadius(radius), style = Stroke(2 * dp))
        // handles outside the clip, with a grip line
        drawRoundRect(Color.White, Offset(r.left - h, r.top), Size(h, r.height), CornerRadius(radius))
        drawRoundRect(Color.White, Offset(r.right, r.top), Size(h, r.height), CornerRadius(radius))
        drawLine(Color.Black, Offset(r.left - h / 2, r.top + r.height * 0.32f), Offset(r.left - h / 2, r.bottom - r.height * 0.32f), 2 * dp)
        drawLine(Color.Black, Offset(r.right + h / 2, r.top + r.height * 0.32f), Offset(r.right + h / 2, r.bottom - r.height * 0.32f), 2 * dp)
        // a main-track clip shows its length; the thinner rows keep their label clear
        if (kind == RowKind.MAIN) {
            val label = measurer.measure(seconds1(clip.durationUs), TextStyle(color = Color.White, fontSize = 9.sp))
            drawRoundRect(Color(0xAA000000), Offset(r.left + 4 * dp, r.top + 3 * dp), Size(label.size.width + 8f * dp, label.size.height + 2f * dp), CornerRadius(3 * dp))
            drawText(label, topLeft = Offset(r.left + 8 * dp, r.top + 4 * dp))
        }
        // keyframes on the selected clip (rotated squares avoid HWUI Path aliasing)
        val diagSide = 5.6f * dp
        val cy = r.bottom - 6 * dp
        for (ki in 0 until clip.keysUs.size) {
            val kx = layout.x(clip.startUs + clip.keysUs[ki])
            rotate(45f, pivot = Offset(kx, cy)) {
                drawRect(Color.White, Offset(kx - diagSide / 2f, cy - diagSide / 2f), Size(diagSide, diagSide))
            }
        }
    }
}

/** [text] on a chip of [fill] inside [r] from [x], in [ink]; returns where a next chip may start. */
private fun DrawScope.drawChip(
    text: String,
    x: Float,
    r: Rect,
    fill: Color,
    ink: Color,
    measurer: androidx.compose.ui.text.TextMeasurer,
    dp: Float,
): Float {
    val room = (r.right - x - 14 * dp).roundToInt()
    if (room <= 10 * dp) return r.right
    val m = measurer.measure(
        text,
        TextStyle(color = ink, fontSize = 11.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        constraints = androidx.compose.ui.unit.Constraints(maxWidth = room),
    )
    val h = m.size.height + 2 * dp
    val top = r.top + (r.height - h) / 2
    drawRoundRect(fill, Offset(x, top), Size(m.size.width + 8 * dp, h), CornerRadius(3 * dp))
    drawText(m, topLeft = Offset(x + 4 * dp, top + 1 * dp))
    return x + m.size.width + 12 * dp
}

private fun DrawScope.drawLabel(
    text: String,
    icon: androidx.compose.ui.graphics.vector.VectorPainter?,
    r: Rect,
    measurer: androidx.compose.ui.text.TextMeasurer,
    dp: Float,
) {
    val s = if (icon == null) -2 * dp else 13 * dp
    val left = max(r.left, 0f) + 6 * dp
    if (icon != null) {
        translate(left, r.top + (r.height - s) / 2) {
            with(icon) { draw(Size(s, s), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.White)) }
        }
    }
    val room = (r.right - left - s - 10 * dp).roundToInt()
    if (room <= 8) return
    val m = measurer.measure(
        text,
        TextStyle(color = Color.White, fontSize = 11.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        constraints = androidx.compose.ui.unit.Constraints(maxWidth = room),
    )
    drawText(m, topLeft = Offset(left + s + 4 * dp, r.top + (r.height - m.size.height) / 2))
}

/** A clip's pictures: tiles from a filmstrip of its stretch of the file. */
private fun DrawScope.drawFrames(clip: ClipView, r: Rect, layout: Layout) {
    val tile = max(r.height, 22f * layout.dp)
    if (r.width <= 0f || r.height <= 0f) return
    if (clip.kind == "image") {
        val pic = Thumbs.still(clip.path, 0, (tile * 1.2f).roundToInt()) ?: return
        var x = r.left
        while (x < r.right) {
            if (x + tile > 0 && x < layout.width) drawCropped(pic, Rect(x, r.top, x + tile, r.bottom))
            x += tile
        }
        return
    }
    val needed = ceil(r.width / tile).toInt().coerceAtLeast(1)
    // quantised so zooming does not ask for a new strip every frame
    val count = when {
        needed <= 4 -> needed
        needed <= 8 -> 8
        needed <= 16 -> 16
        needed <= 32 -> 32
        else -> 60
    }
    val from = clip.sourceStartUs
    val to = clip.sourceStartUs + (clip.durationUs * clip.speed).toLong()
    val strip = Thumbs.strip(clip.path, from, to, count, (tile * 0.8f).roundToInt().coerceAtLeast(16)) ?: return
    if (strip.isRecycled || strip.width <= 0 || strip.height <= 0) return
    val frameW = strip.width.toFloat() / count
    val img = strip.asImageBitmap()
    for (i in 0 until needed) {
        val x = r.left + i * tile
        if (x + tile < 0 || x > layout.width) continue
        val src = min(count - 1, (i.toLong() * count / needed).toInt())
        val srcW = min(frameW, strip.height.toFloat())
        val srcH = (srcW * (r.height / tile)).coerceIn(1f, strip.height.toFloat())
        val srcX = src * frameW + (frameW - srcW) / 2
        val srcY = (strip.height - srcH) / 2f
        val (srcOffset, srcSize) = clampBitmapSrcRect(srcX, srcY, srcW, srcH, strip.width, strip.height)
        drawImage(
            img,
            srcOffset = srcOffset,
            srcSize = srcSize,
            dstOffset = IntOffset(x.roundToInt(), r.top.roundToInt()),
            dstSize = IntSize(tile.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1)),
        )
    }
}

private fun DrawScope.drawWave(vm: EditorViewModel, clip: ClipView, r: Rect, layout: Layout) {
    val dp = layout.dp
    val bucketPx = 3 * dp
    val buckets = (r.width / bucketPx).roundToInt().coerceIn(8, 2048)
    val quant = 1 shl (32 - Integer.numberOfLeadingZeros(buckets - 1)).coerceIn(3, 11)
    val from = clip.sourceStartUs
    val to = clip.sourceStartUs + (clip.durationUs * clip.speed).toLong()
    val wave = Thumbs.wave(clip.path, vm.path, from, to, quant) ?: return
    val w = r.width / wave.size
    val mid = r.top + r.height / 2
    val maxBar = (r.height - 4 * dp).coerceAtLeast(2f * dp)
    for (i in wave.indices) {
        val x = r.left + i * w
        if (x < -w || x > layout.width) continue
        val h = (wave[i] * maxBar * (clip.volume.toFloat().coerceIn(0f, 2f) / 2f + 0.5f)).coerceAtLeast(1 * dp)
        drawRect(Palette.AudioWave, Offset(x, mid - h / 2), Size(max(1f, w * 0.6f), h))
    }
}
