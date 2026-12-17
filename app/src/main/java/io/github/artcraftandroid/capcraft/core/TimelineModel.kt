package io.github.artcraftandroid.capcraft.core

import android.graphics.Paint
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal class UndoEntry(val label: String, val docSnapshot: String)

internal class TimelineState(val folder: File, var doc: JSONObject) {
    var revision: ULong = 1uL
    var lastGesture: String? = null
    val undoStack = ArrayDeque<UndoEntry>()
    val redoStack = ArrayDeque<UndoEntry>()

    fun snapshot(): String = doc.toString()

    fun recordUndo(label: String, gesture: String?, beforeSnapshot: String) {
        if (gesture != null && gesture == lastGesture && undoStack.isNotEmpty()) {
            // Coalesce continuous drag/slider gestures into one undo entry
        } else {
            undoStack.addLast(UndoEntry(label, beforeSnapshot))
            while (undoStack.size > 60) undoStack.removeFirst()
            lastGesture = gesture
        }
        redoStack.clear()
        revision++
    }

    fun endGesture() {
        lastGesture = null
    }

    fun timeline(): JSONObject = ProjectStore.activeTimeline(doc)
    fun tracks(): JSONArray = timeline().optJSONArray("tracks") ?: JSONArray().also { timeline().put("tracks", it) }
    fun clips(): JSONArray = timeline().optJSONArray("clips") ?: JSONArray().also { timeline().put("clips", it) }
    fun mediaList(): JSONArray = doc.optJSONArray("media") ?: JSONArray().also { doc.put("media", it) }
    fun extra(): JSONObject = timeline().optJSONObject("extra") ?: JSONObject().also { timeline().put("extra", it) }

    fun nextId(prefix: String): String = "$prefix${UUID.randomUUID().toString().replace("-", "").take(8)}"

    fun findMedia(mediaId: String): JSONObject? {
        val arr = mediaList()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("id") == mediaId) return m
        }
        return null
    }

    fun findMediaByPath(path: String): JSONObject? {
        val arr = mediaList()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("path") == path) return m
        }
        return null
    }

    fun findTrack(trackId: String): JSONObject? {
        val arr = tracks()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("id") == trackId) return t
        }
        return null
    }

    fun findClip(clipId: String): JSONObject? {
        val arr = clips()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (c.optString("id") == clipId) return c
        }
        return null
    }

    fun mainTrack(): JSONObject {
        val arr = tracks()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("role") == "main") return t
        }
        val t = JSONObject().put("id", "tr_main").put("kind", "video").put("role", "main").put("muted", false).put("visible", true)
        arr.put(t)
        return t
    }

    fun rowKindOf(track: JSONObject): RowKind {
        val role = track.optString("role")
        val kind = track.optString("kind")
        if (role == "main") return RowKind.MAIN
        if (kind == "audio" || role == "audio") return RowKind.AUDIO
        if (role == "text" || role == "captions") return RowKind.TEXT
        if (role == "effect") return RowKind.EFFECT
        if (role == "filter") return RowKind.FILTER
        if (role == "overlay") return RowKind.OVERLAY
        // Infer from first clip if role is generic
        val tid = track.optString("id")
        val arr = clips()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (c.optString("trackId") == tid) {
                return when (clipKindOf(c)) {
                    "audio" -> RowKind.AUDIO
                    "text", "shape" -> RowKind.TEXT
                    "layer" -> {
                        val eid = layerEffectId(c)
                        if (isFilterEffectId(eid)) RowKind.FILTER else RowKind.EFFECT
                    }
                    else -> RowKind.OVERLAY
                }
            }
        }
        return if (kind == "audio") RowKind.AUDIO else RowKind.OVERLAY
    }

    fun clipKindOf(clip: JSONObject): String {
        val k = clip.optString("kind")
        if (k.isNotEmpty()) return k
        if (clip.has("text")) return "text"
        if (clip.has("shape")) return "shape"
        if (clip.has("layerEffect") || (clip.optString("mediaId").isEmpty() && (clip.optJSONArray("videoEffects")?.length() ?: 0) > 0)) return "layer"
        val m = findMedia(clip.optString("mediaId"))
        return m?.optString("kind")?.ifEmpty { "video" } ?: "video"
    }

    fun layerEffectId(clip: JSONObject): String {
        val le = clip.optString("layerEffect")
        if (le.isNotEmpty()) return le
        val ve = clip.optJSONArray("videoEffects")
        if (ve != null && ve.length() > 0) return ve.getJSONObject(0).optString("id")
        return ""
    }

    internal fun isFilterEffectId(eid: String): Boolean =
        eid == "concat.adjust" || eid == "capcraft.adjust-plus" || eid.startsWith("look.") || EffectCatalogue.find(eid)?.kind == "filter"

    /** Ensures non-main clips never overlap in time on the same track, placing overlapping clips on separate tracks. */
    fun ensureNonOverlappingLayerTracks(prioritizeMoveClipId: String? = null) {
        val mainId = mainTrack().optString("id")
        val tracksArr = tracks()
        val clipsArr = clips()
        val trackList = (0 until tracksArr.length()).mapNotNull { tracksArr.optJSONObject(it) }.toMutableList()
        val allVideosMap = extra().optJSONObject("capcraftAllVideos")
        val placedRanges = mutableMapOf<String, MutableList<Pair<Double, Double>>>()
        var tracksChanged = false

        val allClips = (0 until clipsArr.length()).mapNotNull { clipsArr.optJSONObject(it) }
        val orderedClips = if (prioritizeMoveClipId.isNullOrEmpty()) {
            allClips
        } else {
            allClips.filter { it.optString("id") != prioritizeMoveClipId } +
                allClips.filter { it.optString("id") == prioritizeMoveClipId }
        }

        for (c in orderedClips) {
            val tid = c.optString("trackId")
            if (tid == mainId) continue
            val startSec = c.optDouble("start", 0.0)
            val durSec = c.optDouble("duration", 0.0).coerceAtLeast(0.01)
            val existingTrack = trackList.firstOrNull { it.optString("id") == tid }
            val existingRanges = placedRanges[tid]
            val overlapsCurrent = existingRanges?.any { (s, e) ->
                TimelineCommands.clipsOverlap(startSec, durSec, s, e - s)
            } == true

            if (existingTrack != null && !overlapsCurrent) {
                placedRanges.getOrPut(tid) { mutableListOf() }.add(startSec to (startSec + durSec))
                continue
            }

            val ck = clipKindOf(c)
            val inferredRole = when (ck) {
                "audio" -> "audio"
                "text" -> if (c.has("captionMeta")) "captions" else "text"
                "shape" -> "text"
                "layer" -> if (isFilterEffectId(layerEffectId(c))) "filter" else "effect"
                else -> "overlay"
            }
            val role = existingTrack?.optString("role")?.ifEmpty { inferredRole } ?: inferredRole
            val kind = existingTrack?.optString("kind")?.ifEmpty { if (role == "audio") "audio" else "video" }
                ?: if (role == "audio") "audio" else "video"
            val allVideos = existingTrack?.let { allVideosMap?.optBoolean(tid, false) } ?: false

            val freeTrack = trackList.firstOrNull { tr ->
                val candidateTid = tr.optString("id")
                if (candidateTid == mainId) return@firstOrNull false
                if (tr.optString("role") != role) return@firstOrNull false
                val candidateAll = allVideosMap?.optBoolean(candidateTid, false) ?: false
                if (candidateAll != allVideos) return@firstOrNull false
                val ranges = placedRanges[candidateTid].orEmpty()
                ranges.none { (s, e) -> TimelineCommands.clipsOverlap(startSec, durSec, s, e - s) }
            }

            if (freeTrack != null) {
                val freeTid = freeTrack.optString("id")
                c.put("trackId", freeTid)
                placedRanges.getOrPut(freeTid) { mutableListOf() }.add(startSec to (startSec + durSec))
            } else {
                val muted = existingTrack?.optBoolean("muted", false) ?: false
                val visible = existingTrack?.optBoolean("visible", true) ?: true
                val newTid = nextId("tr_")
                val newTrack = JSONObject()
                    .put("id", newTid)
                    .put("kind", kind)
                    .put("role", role)
                    .put("muted", muted)
                    .put("visible", visible)
                val lastRoleIdx = trackList.indexOfLast { it.optString("role") == role }
                val anchorIdx = if (lastRoleIdx >= 0) lastRoleIdx else trackList.indexOfFirst { it.optString("id") == tid }
                if (anchorIdx >= 0) trackList.add(anchorIdx + 1, newTrack) else trackList.add(newTrack)
                if (allVideos) {
                    val map = allVideosMap ?: JSONObject().also { extra().put("capcraftAllVideos", it) }
                    map.put(newTid, true)
                }
                c.put("trackId", newTid)
                placedRanges.getOrPut(newTid) { mutableListOf() }.add(startSec to (startSec + durSec))
                tracksChanged = true
            }
        }
        if (tracksChanged) {
            timeline().put("tracks", JSONArray(trackList))
        }
    }

    fun toView(createdId: String = ""): TimelineView {
        val tl = timeline()
        val video = tl.optJSONObject("video") ?: JSONObject()
        val width = video.optInt("width", 1080).coerceAtLeast(2).toUInt()
        val height = video.optInt("height", 1920).coerceAtLeast(2).toUInt()
        val fpsNum = video.optLong("fpsNum", 30L).coerceAtLeast(1L)
        val fpsDen = video.optLong("fpsDen", 1L).coerceAtLeast(1L)
        val allVideosMap = extra().optJSONObject("capcraftAllVideos")
        val tracksArr = tracks()
        val clipsArr = clips()
        var maxEndUs = 0L

        val rows = ArrayList<RowView>(tracksArr.length())
        for (i in 0 until tracksArr.length()) {
            val tr = tracksArr.optJSONObject(i) ?: continue
            val tid = tr.optString("id")
            val rk = rowKindOf(tr)
            val muted = tr.optBoolean("muted", false)
            val visible = tr.optBoolean("visible", true)
            val allVideos = allVideosMap?.optBoolean(tid, false) ?: false
            val rowClips = mutableListOf<ClipView>()
            for (j in 0 until clipsArr.length()) {
                val c = clipsArr.optJSONObject(j) ?: continue
                if (c.optString("trackId") != tid) continue
                val cv = clipToView(c)
                if (cv.startUs + cv.durationUs > maxEndUs) maxEndUs = cv.startUs + cv.durationUs
                rowClips.add(cv)
            }
            rowClips.sortBy { it.startUs }
            if (rk == RowKind.MAIN) {
                rows.add(RowView(tid, rk, muted, visible, allVideos, rowClips))
            } else if (rowClips.isNotEmpty()) {
                // Keep non-overlapping clips on the same row; split defensively only if any overlap exists.
                val lanes = mutableListOf<MutableList<ClipView>>()
                for (cv in rowClips) {
                    val targetLane = lanes.firstOrNull { lane ->
                        lane.none { existing ->
                            cv.startUs < existing.startUs + existing.durationUs - 100L &&
                                cv.startUs + cv.durationUs > existing.startUs + 100L
                        }
                    }
                    if (targetLane != null) targetLane.add(cv) else lanes.add(mutableListOf(cv))
                }
                lanes.forEachIndexed { idx, laneClips ->
                    val rowId = if (idx == 0) tid else "${tid}_$idx"
                    rows.add(RowView(rowId, rk, muted, visible, allVideos, laneClips))
                }
            }
        }
        val order = mapOf(
            RowKind.MAIN to 0, RowKind.OVERLAY to 1, RowKind.EFFECT to 2,
            RowKind.FILTER to 3, RowKind.TEXT to 4, RowKind.AUDIO to 5,
        )
        rows.sortBy { order[it.kind] ?: 9 }

        return TimelineView(
            revision = revision,
            name = doc.optString("name", "Untitled"),
            width = width,
            height = height,
            fpsNum = fpsNum,
            fpsDen = fpsDen,
            durationUs = maxEndUs,
            canUndo = undoStack.isNotEmpty(),
            canRedo = redoStack.isNotEmpty(),
            rows = rows,
            createdId = createdId,
        )
    }

    fun clipToView(c: JSONObject): ClipView {
        val kind = clipKindOf(c)
        val mid = c.optString("mediaId")
        val media = findMedia(mid)
        val path = media?.optString("path").orEmpty()
        val mediaDurUs = media?.let { secToUs(it.optDouble("duration", 0.0)) } ?: 0L
        val mediaW = media?.optInt("width", 0)?.coerceAtLeast(0)?.toUInt() ?: 0u
        val mediaH = media?.optInt("height", 0)?.coerceAtLeast(0)?.toUInt() ?: 0u
        val hasAudio = media?.optBoolean("hasAudio", kind == "audio") ?: false
        val startUs = secToUs(c.optDouble("start", 0.0))
        val durUs = secToUs(c.optDouble("duration", 0.0)).coerceAtLeast(10_000L)
        val srcStartUs = secToUs(c.optDouble("sourceStart", 0.0))
        val speed = c.optDouble("speed", 1.0).coerceIn(0.05, 32.0)
        val curve = c.optJSONArray("speedCurve")
        val curved = curve != null && curve.length() >= 2
        val vol = c.optDouble("volume", 1.0)
        val muted = c.optBoolean("muted", false)
        val fadeInUs = secToUs(c.optDouble("fadeIn", 0.0))
        val fadeOutUs = secToUs(c.optDouble("fadeOut", 0.0))
        val audible = (kind == "audio" || (kind == "video" && hasAudio)) && !muted && vol > 1e-4
        val textContent = c.optJSONObject("text")?.optString("content").orEmpty()
        val effectId = when (kind) {
            "layer" -> layerEffectId(c)
            else -> {
                val ve = c.optJSONArray("videoEffects")
                val fl = c.optJSONArray("filters")
                when {
                    ve != null && ve.length() > 0 -> ve.getJSONObject(0).optString("id")
                    fl != null && fl.length() > 0 -> fl.getJSONObject(0).optString("id")
                    else -> ""
                }
            }
        }
        val trans = c.optJSONObject("transitionIn")
        val transId = trans?.optString("id").orEmpty()
        val transUs = trans?.optDouble("duration", 0.0)?.let(::secToUs) ?: 0L
        val keysArr = c.optJSONArray("keys")
        val keysUs = mutableSetOf<Long>()
        if (keysArr != null) {
            for (k in 0 until keysArr.length()) {
                val at = keysArr.optJSONObject(k)?.optDouble("at", -1.0) ?: -1.0
                if (at in 0.0..1.0) keysUs.add((at * durUs).toLong())
            }
        }
        val displayName = c.optString("name").ifEmpty {
            when (kind) {
                "text" -> textContent.lines().firstOrNull()?.take(24).orEmpty().ifEmpty { "Text" }
                "shape" -> c.optJSONObject("shape")?.optString("kind")?.replaceFirstChar { it.uppercase() } ?: "Shape"
                "layer" -> EffectCatalogue.find(effectId)?.name ?: "Effect"
                else -> File(path).nameWithoutExtension.ifEmpty { kind.replaceFirstChar { it.uppercase() } }
            }
        }
        return ClipView(
            id = c.optString("id"),
            trackId = c.optString("trackId"),
            kind = kind,
            mediaId = mid,
            name = displayName,
            path = path,
            startUs = startUs,
            durationUs = durUs,
            sourceStartUs = srcStartUs,
            mediaDurationUs = mediaDurUs,
            mediaWidth = mediaW,
            mediaHeight = mediaH,
            speed = speed,
            curved = curved,
            volume = vol,
            fadeInUs = fadeInUs,
            fadeOutUs = fadeOutUs,
            audible = audible,
            muted = muted,
            text = textContent,
            effectId = effectId,
            transitionId = transId,
            transitionUs = transUs,
            keysUs = keysUs.sorted(),
            json = c.toString(),
        )
    }

    fun clipBoxes(timeUs: Long): List<ClipBox> {
        val tl = timeline()
        val video = tl.optJSONObject("video") ?: JSONObject()
        val fw = video.optDouble("width", 1080.0).coerceAtLeast(2.0)
        val fh = video.optDouble("height", 1920.0).coerceAtLeast(2.0)
        val tSec = usToSec(timeUs)
        val tracksArr = tracks()
        val visibleTracks = mutableSetOf<String>()
        val rowRank = mutableMapOf<String, Int>()
        for (i in 0 until tracksArr.length()) {
            val tr = tracksArr.optJSONObject(i) ?: continue
            val tid = tr.optString("id")
            if (!tr.optBoolean("visible", true)) continue
            val rk = rowKindOf(tr)
            if (rk in listOf(RowKind.MAIN, RowKind.OVERLAY, RowKind.TEXT)) {
                visibleTracks.add(tid)
                rowRank[tid] = when (rk) {
                    RowKind.MAIN -> 0
                    RowKind.OVERLAY -> 100 + i
                    RowKind.TEXT -> 200 + i
                    else -> 300 + i
                }
            }
        }
        val active = mutableListOf<Pair<Int, JSONObject>>()
        val arr = clips()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val tid = c.optString("trackId")
            if (tid !in visibleTracks) continue
            val s = c.optDouble("start", 0.0)
            val d = c.optDouble("duration", 0.0)
            if (tSec >= s && tSec <= s + d) {
                active.add((rowRank[tid] ?: 0) to c)
            }
        }
        active.sortBy { it.first }
        return active.mapNotNull { (_, c) ->
            val dur = c.optDouble("duration", 1.0).coerceAtLeast(1e-4)
            val f = ((tSec - c.optDouble("start", 0.0)) / dur).coerceIn(0.0, 1.0)
            val tf = evalClipTransform(this, c, f)
            if (tf.hidden) return@mapNotNull null
            val scale = tf.scale
            val ox = tf.ox
            val oy = tf.oy
            val rot = tf.rotation
            val sx = c.optDouble("stretchX", 1.0)
            val sy = c.optDouble("stretchY", 1.0)
            val (boxWFrac, boxHFrac) = clipBaseBoxSizeFrac(this, c, fw, fh, scale)
            ClipBox(
                clipId = c.optString("id"),
                cx = 0.5 + ox,
                cy = 0.5 + oy,
                width = boxWFrac,
                height = boxHFrac,
                rotation = rot,
                scale = scale,
                offsetX = ox,
                offsetY = oy,
                quad = tf.quad,
            )
        }
    }

    internal fun measureTextBounds(c: JSONObject, fw: Double, fh: Double = fw): Pair<Double, Double> {
        val t = c.optJSONObject("text") ?: return (fw * 0.45) to (fw * 0.12)
        val content = t.optString("content").ifEmpty { "Text" }
        val baseShort = min(fw, fh).toFloat().coerceAtLeast(16f)
        val rawSize = t.optDouble("fontSize", 54.0).toFloat()
        val fontPx = if (rawSize <= 1.0f) {
            (baseShort * rawSize).coerceIn(baseShort * 0.015f, baseShort * 0.35f)
        } else {
            (fw / 1080.0).toFloat() * rawSize.coerceIn(16f, 220f)
        }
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
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.create(baseTf, styleMask)
            textSize = fontPx
            val tracking = t.optDouble("tracking", 0.0).toFloat()
            if (abs(tracking) > 1e-4f) letterSpacing = tracking * 10f
        }
        val lines = content.lines().ifEmpty { listOf("Text") }
        val lineH = fontPx * t.optDouble("lineHeight", 1.25).toFloat()
        val maxW = lines.maxOfOrNull { paint.measureText(it) } ?: (fontPx * 2f)
        val totalH = lines.size * lineH
        val bgHex = t.optString("background")
        fun normOrPx(raw: Double): Double = if (raw <= 0.5) baseShort * raw else raw * (fw / 1080.0)
        val padX = if (bgHex.isNotEmpty()) normOrPx(t.optDouble("backgroundPaddingX", 24.0)) else fw * 0.03
        val padY = if (bgHex.isNotEmpty()) normOrPx(t.optDouble("backgroundPaddingY", 14.0)) else fw * 0.02
        return max(fw * 0.14, maxW + padX * 2.0) to max(fw * 0.07, totalH + padY * 2.0)
    }

    companion object {
        fun clipBaseBoxSizeFrac(state: TimelineState, c: JSONObject, fw: Double, fh: Double, scale: Double): Pair<Double, Double> {
            val sx = c.optDouble("stretchX", 1.0)
            val sy = c.optDouble("stretchY", 1.0)
            val (mw, mh) = when (state.clipKindOf(c)) {
                "text" -> state.measureTextBounds(c, fw, fh)
                "shape" -> (fw * 0.36) to (fw * 0.36)
                else -> {
                    val m = state.findMedia(c.optString("mediaId"))
                    val rawW = (m?.optDouble("width", fw) ?: fw).coerceAtLeast(1.0)
                    val rawH = (m?.optDouble("height", fh) ?: fh).coerceAtLeast(1.0)
                    val crop = c.optJSONObject("crop")
                    val cw = if (crop != null) rawW * (1.0 - crop.optDouble("left", 0.0) - crop.optDouble("right", 0.0)).coerceAtLeast(0.05) else rawW
                    val ch = if (crop != null) rawH * (1.0 - crop.optDouble("top", 0.0) - crop.optDouble("bottom", 0.0)).coerceAtLeast(0.05) else rawH
                    val fit = min(fw / cw, fh / ch)
                    (cw * fit) to (ch * fit)
                }
            }
            return (abs(mw * scale * sx) / fw.coerceAtLeast(2.0)) to (abs(mh * scale * sy) / fh.coerceAtLeast(2.0))
        }

        fun evalClipTransform(state: TimelineState, c: JSONObject, f: Double): EvaluatedTrackFollow {
            val baseScale = evalKey(c, "scale", f, c.optDouble("scale", 1.0))
            val baseOx = evalKey(c, "offsetX", f, c.optDouble("offsetX", 0.0))
            val baseOy = evalKey(c, "offsetY", f, c.optDouble("offsetY", 0.0))
            val baseRot = evalKey(c, "rotation", f, c.optDouble("rotation", 0.0))
            val tfObj = c.optJSONObject("trackFollow")
            if (tfObj != null) {
                val tl = state.timeline().optJSONObject("video")
                val fw = tl?.optDouble("width", 1080.0)?.coerceAtLeast(2.0) ?: 1080.0
                val fh = tl?.optDouble("height", 1920.0)?.coerceAtLeast(2.0) ?: 1920.0
                val aScale = tfObj.optDouble("anchorScale", baseScale)
                val (bw, bh) = clipBaseBoxSizeFrac(state, c, fw, fh, aScale)
                AnalysisEngine.evaluateTrackFollow(state.folder, c, f, baseOx, baseOy, baseScale, baseRot, bw, bh)?.let { return it }
            }
            return EvaluatedTrackFollow(baseOx, baseOy, baseScale, baseRot, hidden = false)
        }

        fun evalKey(c: JSONObject, property: String, f: Double, fallback: Double): Double {
            val arr = c.optJSONArray("keys")
            if (arr == null || arr.length() == 0) return fallback
            var matchCount = 0
            for (i in 0 until arr.length()) {
                val k = arr.optJSONObject(i) ?: continue
                if (k.optString("property") == property) matchCount++
            }
            if (matchCount == 0) return fallback
            val pts = ArrayList<Triple<Double, Double, DoubleArray?>>(matchCount)
            for (i in 0 until arr.length()) {
                val k = arr.optJSONObject(i) ?: continue
                if (k.optString("property") == property) {
                    pts.add(
                        Triple(
                            k.optDouble("at", 0.0).coerceIn(0.0, 1.0),
                            k.optDouble("value", fallback),
                            parseEase(k),
                        ),
                    )
                }
            }
            pts.sortBy { it.first }
            if (f <= pts.first().first) return pts.first().second
            if (f >= pts.last().first) return pts.last().second
            for (i in 1 until pts.size) {
                val (t0, v0, _) = pts[i - 1]
                val (t1, v1, ease) = pts[i]
                if (f <= t1) {
                    val span = (t1 - t0).coerceAtLeast(1e-6)
                    val u = ((f - t0) / span).coerceIn(0.0, 1.0)
                    val s = if (ease != null) {
                        cubicBezierEase(u, ease[0], ease[1], ease[2], ease[3])
                    } else {
                        u * u * (3.0 - 2.0 * u)
                    }
                    return v0 + (v1 - v0) * s
                }
            }
            return pts.last().second
        }

        private fun parseEase(k: JSONObject): DoubleArray? {
            k.optJSONArray("ease")?.let { a ->
                if (a.length() == 4) {
                    return doubleArrayOf(
                        a.optDouble(0, 0.0).coerceIn(0.0, 1.0),
                        a.optDouble(1, 0.0).coerceIn(-1.0, 2.0),
                        a.optDouble(2, 1.0).coerceIn(0.0, 1.0),
                        a.optDouble(3, 1.0).coerceIn(-1.0, 2.0),
                    )
                }
            }
            return when (k.optString("ease")) {
                "linear" -> doubleArrayOf(0.0, 0.0, 1.0, 1.0)
                "in" -> doubleArrayOf(0.42, 0.0, 1.0, 1.0)
                "out" -> doubleArrayOf(0.0, 0.0, 0.58, 1.0)
                "inOut" -> doubleArrayOf(0.42, 0.0, 0.58, 1.0)
                else -> null
            }
        }

        /** Solves CSS `cubic-bezier(x1, y1, x2, y2)` at normalized time [x] in `0..1`. */
        fun cubicBezierEase(x: Double, x1: Double, y1: Double, x2: Double, y2: Double): Double {
            val xc = x.coerceIn(0.0, 1.0)
            if (xc <= 0.0) return 0.0
            if (xc >= 1.0) return 1.0
            // Solve B_x(t) = xc with Newton-Raphson then bisection fallback.
            fun sampleX(t: Double): Double {
                val mt = 1.0 - t
                return 3.0 * mt * mt * t * x1 + 3.0 * mt * t * t * x2 + t * t * t
            }
            fun sampleDX(t: Double): Double {
                val mt = 1.0 - t
                return 3.0 * mt * mt * x1 + 6.0 * mt * t * (x2 - x1) + 3.0 * t * t * (1.0 - x2)
            }
            fun sampleY(t: Double): Double {
                val mt = 1.0 - t
                return 3.0 * mt * mt * t * y1 + 3.0 * mt * t * t * y2 + t * t * t
            }
            var t = xc
            for (iter in 0 until 8) {
                val err = sampleX(t) - xc
                if (abs(err) < 1e-6) return sampleY(t)
                val d = sampleDX(t)
                if (abs(d) < 1e-6) break
                t = (t - err / d).coerceIn(0.0, 1.0)
            }
            var lo = 0.0
            var hi = 1.0
            t = xc
            for (iter in 0 until 20) {
                val midX = sampleX(t)
                if (abs(midX - xc) < 1e-6) break
                if (midX < xc) lo = t else hi = t
                t = 0.5 * (lo + hi)
            }
            return sampleY(t)
        }
    }
}
