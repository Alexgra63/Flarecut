package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max

class MobileSession private constructor(private val state: TimelineState) {
    private val lock = Any()

    companion object {
        fun open(path: String): MobileSession {
            val folder = File(path)
            val doc = ProjectStore.readDocument(folder)
                ?: ProjectStore.createEmptyDocument(folder.name, 1080, 1920, 30).also { ProjectStore.saveDocument(folder, it) }
            val state = TimelineState(folder, doc).apply { ensureNonOverlappingLayerTracks() }
            val session = MobileSession(state)
            session.activatePlayback(resetMute = true)
            ProxyManager.scheduleForTimeline(session.internalState())
            return session
        }
    }

    fun activatePlayback(resetMute: Boolean = true) {
        if (resetMute) PlaybackEngine.muted.set(false)
        PlaybackEngine.activeSession = this
    }

    internal fun internalState(): TimelineState = state

    internal inline fun <T> withState(block: (TimelineState) -> T): T = synchronized(lock) { block(state) }

    fun path(): String = state.folder.absolutePath

    fun view(): TimelineView = synchronized(lock) { state.toView() }

    fun apply(command: String, gesture: String?): TimelineView = synchronized(lock) {
        val created = TimelineCommands.executeBatch(state, command, gesture)
        state.toView(created)
    }

    fun applyBatch(commands: String): TimelineView = synchronized(lock) {
        val created = TimelineCommands.executeBatch(state, commands, null)
        state.toView(created)
    }

    fun endGesture() = synchronized(lock) { state.endGesture() }

    fun undo(): TimelineView = synchronized(lock) {
        val entry = state.undoStack.removeLastOrNull() ?: return@synchronized state.toView()
        state.redoStack.addLast(UndoEntry(entry.label, state.snapshot()))
        state.doc = JSONObject(entry.docSnapshot)
        state.ensureNonOverlappingLayerTracks()
        state.lastGesture = null
        state.revision++
        state.toView()
    }

    fun redo(): TimelineView = synchronized(lock) {
        val entry = state.redoStack.removeLastOrNull() ?: return@synchronized state.toView()
        state.undoStack.addLast(UndoEntry(entry.label, state.snapshot()))
        state.doc = JSONObject(entry.docSnapshot)
        state.ensureNonOverlappingLayerTracks()
        state.lastGesture = null
        state.revision++
        state.toView()
    }

    fun undoName(): String = synchronized(lock) { state.undoStack.lastOrNull()?.label.orEmpty() }

    fun redoName(): String = synchronized(lock) { state.redoStack.lastOrNull()?.label.orEmpty() }

    fun save() = synchronized(lock) { ProjectStore.saveDocument(state.folder, state.doc) }

    fun rename(name: String) = synchronized(lock) {
        val clean = name.trim()
        if (clean.isEmpty()) throw MobileException.Failed("A project needs a name.")
        state.doc.put("name", clean)
        ProjectStore.saveDocument(state.folder, state.doc)
    }

    fun import(path: String): MediaInfo = synchronized(lock) { importMediaInternal(path, forceAudio = false) }

    fun importSound(path: String): MediaInfo = synchronized(lock) { importMediaInternal(path, forceAudio = true) }

    private fun importMediaInternal(path: String, forceAudio: Boolean): MediaInfo {
        val probe = MediaProbe.probe(path)
        val kind = if (forceAudio) "audio" else probe.kind
        val existing = state.findMediaByPath(path)?.takeIf { it.optString("kind") == kind }
        if (existing != null) {
            return MediaInfo(
                id = existing.optString("id"),
                kind = existing.optString("kind"),
                durationUs = secToUs(existing.optDouble("duration", 0.0)),
                width = existing.optInt("width", 0).coerceAtLeast(0).toUInt(),
                height = existing.optInt("height", 0).coerceAtLeast(0).toUInt(),
                hasAudio = existing.optBoolean("hasAudio", kind == "audio"),
            )
        }
        val id = state.nextId("m")
        val durSec = if (probe.kind == "image" && !forceAudio) 0.0 else usToSec(probe.durationUs)
        val obj = JSONObject()
            .put("id", id)
            .put("kind", kind)
            .put("path", path)
            .put("duration", durSec)
            .put("width", if (forceAudio) 0 else probe.width)
            .put("height", if (forceAudio) 0 else probe.height)
            .put("hasAudio", probe.hasAudio || forceAudio)
        state.mediaList().put(obj)
        ProxyManager.scheduleForTimeline(state)
        return MediaInfo(id, kind, secToUs(durSec), (if (forceAudio) 0 else probe.width).toUInt(), (if (forceAudio) 0 else probe.height).toUInt(), probe.hasAudio || forceAudio)
    }

    fun addToMain(mediaIds: List<String>, atUs: Long): TimelineView = synchronized(lock) {
        if (mediaIds.isEmpty()) return@synchronized state.toView()
        val before = state.snapshot()
        val mainId = state.mainTrack().optString("id")
        val clips = state.clips()
        // If project canvas is default and main is empty, match first media's orientation/aspect cleanly
        var mainCount = 0
        var endMainSec = 0.0
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optString("trackId") == mainId) {
                mainCount++
                endMainSec = max(endMainSec, c.optDouble("start", 0.0) + c.optDouble("duration", 0.0))
            }
        }
        var insertAtSec = if (atUs <= 0L) 0.0 else minOf(usToSec(atUs), endMainSec)
        var lastId = ""
        for (mid in mediaIds) {
            val m = state.findMedia(mid) ?: continue
            val cid = state.nextId("c")
            val kind = m.optString("kind", "video")
            val durSec = m.optDouble("duration", 0.0).let { if (it <= 0.0) 3.0 else it }
            if (mainCount == 0 && insertAtSec == 0.0) {
                val mw = m.optInt("width", 1080)
                val mh = m.optInt("height", 1920)
                if (mw > 0 && mh > 0) {
                    val v = state.timeline().optJSONObject("video") ?: JSONObject().also { state.timeline().put("video", it) }
                    val short = 1080.0
                    val (fw, fh) = if (mw >= mh) even((short * mw / mh).toInt()) to 1080 else 1080 to even((short * mh / mw).toInt())
                    v.put("width", fw).put("height", fh)
                }
            }
            mainCount++
            clips.put(baseClip(cid, mainId, kind, mid, insertAtSec, durSec))
            insertAtSec += durSec
            lastId = cid
        }
        TimelineCommands.packMainTrack(state)
        state.recordUndo("Add", null, before)
        state.toView(lastId)
    }

    fun addOverlay(mediaId: String, atUs: Long): TimelineView = synchronized(lock) {
        val m = state.findMedia(mediaId) ?: throw MobileException.Failed("Media not found")
        val before = state.snapshot()
        val kind = m.optString("kind", "video")
        val durSec = m.optDouble("duration", 0.0).let { if (it <= 0.0) 3.0 else it }
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val tid = TimelineCommands.findOrCreateTrack(state, "video", "overlay", startSec, durSec)
        val cid = state.nextId("c")
        state.clips().put(baseClip(cid, tid, kind, mediaId, startSec, durSec).put("scale", 0.55))
        state.recordUndo("Overlay", null, before)
        state.toView(cid)
    }

    fun addOverlayCustom(
        mediaId: String,
        atUs: Long,
        durationUs: Long = 5_000_000L,
        scale: Double = 1.0,
        forceNewTrack: Boolean = true,
    ): TimelineView = synchronized(lock) {
        state.findMedia(mediaId) ?: throw MobileException.Failed("Media not found")
        val before = state.snapshot()
        val durSec = usToSec(durationUs.coerceAtLeast(300_000L))
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val tid = if (forceNewTrack) {
            val newTid = state.nextId("tr_")
            state.tracks().put(
                JSONObject().put("id", newTid).put("kind", "video").put("role", "overlay").put("muted", false).put("visible", true),
            )
            newTid
        } else {
            TimelineCommands.findOrCreateTrack(state, "video", "overlay", startSec, durSec)
        }
        val cid = state.nextId("c")
        state.clips().put(baseClip(cid, tid, "image", mediaId, startSec, durSec).put("scale", scale))
        state.recordUndo("AI Image Overlay", null, before)
        state.toView(cid)
    }

    fun addAudio(mediaId: String, atUs: Long, clipName: String? = null): TimelineView = synchronized(lock) {
        val m = state.findMedia(mediaId) ?: throw MobileException.Failed("Audio not found")
        val before = state.snapshot()
        val durSec = m.optDouble("duration", 0.0).let { if (it <= 0.0) 3.0 else it }
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val tid = TimelineCommands.findOrCreateTrack(state, "audio", "audio", startSec, durSec)
        val cid = state.nextId("c")
        val clipObj = baseClip(cid, tid, "audio", mediaId, startSec, durSec)
        if (!clipName.isNullOrBlank()) clipObj.put("name", clipName)
        state.clips().put(clipObj)
        state.recordUndo("Audio", null, before)
        state.toView(cid)
    }

    fun addSticker(mediaId: String, atUs: Long, durationUs: Long): TimelineView = synchronized(lock) {
        val before = state.snapshot()
        val durSec = usToSec(durationUs.coerceAtLeast(300_000L))
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val tid = TimelineCommands.findOrCreateTrack(state, "video", "overlay", startSec, durSec)
        val cid = state.nextId("c")
        state.clips().put(baseClip(cid, tid, "image", mediaId, startSec, durSec).put("scale", 0.35))
        state.recordUndo("Sticker", null, before)
        state.toView(cid)
    }

    fun addText(atUs: Long, durationUs: Long, style: String): TimelineView = synchronized(lock) {
        val before = state.snapshot()
        val durSec = usToSec(durationUs.coerceAtLeast(300_000L))
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val tid = TimelineCommands.findOrCreateTrack(state, "video", "text", startSec, durSec)
        val cid = state.nextId("c")
        val styleJson = runCatching { JSONObject(style) }.getOrElse { JSONObject().put("content", "Text") }
        val clip = baseClip(cid, tid, "text", "", startSec, durSec).put("text", styleJson)
        state.clips().put(clip)
        state.recordUndo("Text", null, before)
        state.toView(cid)
    }

    fun addShape(atUs: Long, durationUs: Long, style: String, name: String): TimelineView = synchronized(lock) {
        val before = state.snapshot()
        val durSec = usToSec(durationUs.coerceAtLeast(300_000L))
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val tid = TimelineCommands.findOrCreateTrack(state, "video", "text", startSec, durSec)
        val cid = state.nextId("c")
        val shapeJson = runCatching { JSONObject(style) }.getOrElse { JSONObject().put("kind", "rect") }
        val clip = baseClip(cid, tid, "shape", "", startSec, durSec).put("shape", shapeJson).put("name", name)
        state.clips().put(clip)
        state.recordUndo("Shape", null, before)
        state.toView(cid)
    }

    fun addLayer(effectId: String, name: String, atUs: Long, durationUs: Long): TimelineView = synchronized(lock) {
        val before = state.snapshot()
        val durSec = usToSec(durationUs.coerceAtLeast(500_000L))
        val startSec = usToSec(atUs.coerceAtLeast(0L))
        val pkg = EffectCatalogue.find(effectId)
        val role = if (state.isFilterEffectId(effectId)) "filter" else "effect"
        val tid = TimelineCommands.findOrCreateTrack(state, "video", role, startSec, durSec)
        val cid = state.nextId("c")
        val params = JSONObject()
        pkg?.params?.forEach { params.put(it.key, it.default) }
        val clip = baseClip(cid, tid, "layer", "", startSec, durSec)
            .put("name", name)
            .put("layerEffect", effectId)
            .put("videoEffects", JSONArray().put(JSONObject().put("id", effectId).put("params", params)))
        state.clips().put(clip)
        state.recordUndo("Layer", null, before)
        state.toView(cid)
    }

    fun delete(clipIds: List<String>): TimelineView = synchronized(lock) {
        val arr = JSONArray(clipIds)
        apply(JSONObject().put("op", "removeClips").put("ids", arr).toString(), null)
    }

    fun split(clipIds: List<String>, atUs: Long): TimelineView = synchronized(lock) {
        val before = state.snapshot()
        val tSec = usToSec(atUs)
        var lastId = ""
        val newClips = mutableListOf<JSONObject>()
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optString("id") !in clipIds) continue
            val s = c.optDouble("start", 0.0)
            val d = c.optDouble("duration", 0.0)
            if (tSec <= s + 0.08 || tSec >= s + d - 0.08) continue
            val leftDur = tSec - s
            val rightDur = d - leftDur
            val speed = c.optDouble("speed", 1.0)
            val srcStart = c.optDouble("sourceStart", 0.0)
            c.put("duration", leftDur)
            val nid = state.nextId("c")
            val copy = TimelineCommands.cloneClip(c, nid)
                .put("start", tSec)
                .put("duration", rightDur)
                .put("sourceStart", srcStart + leftDur * speed)
            copy.remove("transitionIn")
            newClips.add(copy)
            lastId = nid
        }
        if (newClips.isEmpty()) return@synchronized state.toView()
        newClips.forEach { clips.put(it) }
        TimelineCommands.packMainTrack(state)
        state.ensureNonOverlappingLayerTracks()
        state.recordUndo("Split", null, before)
        state.toView(lastId)
    }

    fun cutRange(startUs: Long, endUs: Long): TimelineView = synchronized(lock) {
        val s0 = usToSec(startUs)
        val s1 = usToSec(endUs)
        if (s1 <= s0 + 0.05) return@synchronized state.toView()
        val before = state.snapshot()
        val mainId = state.mainTrack().optString("id")
        val next = JSONArray()
        val clips = state.clips()
        val cutSpan = s1 - s0
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val cs = c.optDouble("start", 0.0)
            val cd = c.optDouble("duration", 0.0)
            val ce = cs + cd
            if (c.optString("trackId") != mainId) {
                if (ce <= s0) {
                    next.put(c)
                } else if (cs >= s1) {
                    c.put("start", (cs - cutSpan).coerceAtLeast(0.0))
                    next.put(c)
                } else if (c.has("captionMeta")) {
                    // Trim linked captions across cut range cleanly (>= 0.2s kept)
                    if (cs < s0 - 0.2) {
                        val left = TimelineCommands.cloneClip(c, state.nextId("c")).put("duration", (s0 - cs).coerceAtLeast(0.2))
                        next.put(left)
                    }
                    if (ce > s1 + 0.2) {
                        val right = TimelineCommands.cloneClip(c, state.nextId("c"))
                            .put("start", s0)
                            .put("duration", (ce - s1).coerceAtLeast(0.2))
                        next.put(right)
                    }
                } else {
                    if (cs >= s1) c.put("start", cs - cutSpan)
                    next.put(c)
                }
                continue
            }
            val speed = c.optDouble("speed", 1.0)
            val srcStart = c.optDouble("sourceStart", 0.0)
            if (cs < s0 - 0.05) {
                val leftCopy = TimelineCommands.cloneClip(c, state.nextId("c")).put("duration", s0 - cs)
                next.put(leftCopy)
            }
            if (ce > s1 + 0.05) {
                val rightCopy = TimelineCommands.cloneClip(c, state.nextId("c"))
                    .put("start", s0)
                    .put("duration", ce - s1)
                    .put("sourceStart", srcStart + (s1 - cs) * speed)
                next.put(rightCopy)
            }
        }
        state.timeline().put("clips", next)
        TimelineCommands.packMainTrack(state)
        refreshCaptionIdsExtra(state)
        state.recordUndo("Cut", null, before)
        state.toView()
    }

    fun trim(clipId: String, head: Boolean, deltaUs: Long): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val boundsBefore = captureClipBounds(state)
        val dSec = usToSec(deltaUs)
        val dur = c.optDouble("duration", 0.0)
        val start = c.optDouble("start", 0.0)
        val speed = c.optDouble("speed", 1.0)
        val srcStart = c.optDouble("sourceStart", 0.0)
        val mediaDur = state.findMedia(c.optString("mediaId"))?.optDouble("duration", 0.0) ?: 0.0
        val minDur = 0.1
        if (head) {
            var shift = dSec.coerceAtMost(dur - minDur)
            if (srcStart + shift * speed < 0.0) shift = -srcStart / speed
            c.put("start", (start + shift).coerceAtLeast(0.0))
            c.put("sourceStart", (srcStart + shift * speed).coerceAtLeast(0.0))
            c.put("duration", (dur - shift).coerceAtLeast(minDur))
        } else {
            var newDur = (dur + dSec).coerceAtLeast(minDur)
            if (mediaDur > 0.0 && state.clipKindOf(c) in listOf("video", "audio")) {
                newDur = minOf(newDur, (mediaDur - srcStart) / speed).coerceAtLeast(minDur)
            }
            c.put("duration", newDur)
        }
        TimelineCommands.packMainTrack(state)
        syncLinkedCaptions(state, boundsBefore)
        state.ensureNonOverlappingLayerTracks(prioritizeMoveClipId = clipId)
        state.recordUndo("Trim", "trim-$clipId", before)
        state.toView()
    }

    fun moveClip(clipId: String, trackId: String, startUs: Long): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val boundsBefore = captureClipBounds(state)
        val oldTrackId = c.optString("trackId")
        val mainId = state.mainTrack().optString("id")
        val newStartSec = usToSec(startUs.coerceAtLeast(0L))
        val durSec = c.optDouble("duration", 0.0).coerceAtLeast(0.01)
        if (trackId.isNotEmpty() && trackId != oldTrackId && trackId != mainId) {
            val clips = state.clips()
            var targetOverlaps = false
            for (i in 0 until clips.length()) {
                val other = clips.optJSONObject(i) ?: continue
                if (other.optString("trackId") == trackId && other.optString("id") != clipId) {
                    if (TimelineCommands.clipsOverlap(newStartSec, durSec, other.optDouble("start", 0.0), other.optDouble("duration", 0.0).coerceAtLeast(0.01))) {
                        targetOverlaps = true
                        break
                    }
                }
            }
            if (!targetOverlaps) {
                c.put("trackId", trackId)
            } else {
                val tracks = state.tracks()
                val oldIdx = (0 until tracks.length()).indexOfFirst { tracks.getJSONObject(it).optString("id") == oldTrackId }
                val newIdx = (0 until tracks.length()).indexOfFirst { tracks.getJSONObject(it).optString("id") == trackId }
                if (oldIdx >= 0 && newIdx >= 0 && oldIdx != newIdx) {
                    val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
                    val item = list.removeAt(oldIdx)
                    list.add(newIdx, item)
                    state.timeline().put("tracks", JSONArray(list))
                }
            }
        }
        c.put("start", newStartSec)
        TimelineCommands.packMainTrack(state)
        syncLinkedCaptions(state, boundsBefore)
        state.ensureNonOverlappingLayerTracks(prioritizeMoveClipId = clipId)
        state.recordUndo("Move", "move-$clipId", before)
        state.toView()
    }

    fun reorderMain(clipId: String, index: UInt): TimelineView = synchronized(lock) {
        val before = state.snapshot()
        val boundsBefore = captureClipBounds(state)
        val mainId = state.mainTrack().optString("id")
        val clips = state.clips()
        val main = mutableListOf<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optString("trackId") == mainId) main.add(c)
        }
        main.sortBy { it.optDouble("start", 0.0) }
        val curIdx = main.indexOfFirst { it.optString("id") == clipId }
        if (curIdx < 0) return@synchronized state.toView()
        val item = main.removeAt(curIdx)
        main.add(index.toInt().coerceIn(0, main.size), item)
        var t = 0.0
        for (c in main) {
            c.put("start", t)
            t += c.optDouble("duration", 0.0)
        }
        syncLinkedCaptions(state, boundsBefore)
        state.recordUndo("Reorder", null, before)
        state.toView()
    }

    fun duplicate(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val nid = state.nextId("c")
        val copy = TimelineCommands.cloneClip(c, nid)
        val end = c.optDouble("start", 0.0) + c.optDouble("duration", 0.0)
        copy.put("start", end)
        val tr = state.findTrack(c.optString("trackId"))
        val role = tr?.optString("role") ?: "overlay"
        if (role != "main") {
            val freeTrack = TimelineCommands.findOrCreateTrack(state, tr?.optString("kind") ?: "video", role, end, c.optDouble("duration", 1.0))
            copy.put("trackId", freeTrack)
        }
        state.clips().put(copy)
        TimelineCommands.packMainTrack(state)
        state.ensureNonOverlappingLayerTracks(prioritizeMoveClipId = nid)
        state.recordUndo("Duplicate", null, before)
        state.toView(nid)
    }

    fun setCanvas(width: UInt, height: UInt): TimelineView =
        apply(JSONObject().put("op", "setTimelineVideo").put("width", width.toInt()).put("height", height.toInt()).toString(), null)

    fun setFps(fps: UInt): TimelineView =
        apply(JSONObject().put("op", "setTimelineVideo").put("fpsNum", fps.toLong()).put("fpsDen", 1L).toString(), null)

    fun renderBitmap(
        timeUs: Long,
        width: UInt,
        height: UInt,
        motion: Motion,
        tier: PreviewTier = PreviewTier.AUTO,
        into: android.graphics.Bitmap? = null,
    ): android.graphics.Bitmap = synchronized(lock) {
        Compositor.renderFrame(state, timeUs, width.toInt(), height.toInt(), motion, tier = tier, useProxies = true, intoBitmap = into)
    }

    fun frame(timeUs: Long, width: UInt, height: UInt, motion: Motion): Picture = synchronized(lock) {
        val bmp = Compositor.renderFrame(state, timeUs, width.toInt(), height.toInt(), motion, tier = PreviewTier.FULL, useProxies = true)
        MediaProbe.bitmapToPicture(bmp).also { bmp.recycle() }
    }

    fun frameWith(timeUs: Long, effectId: String, width: UInt, height: UInt): Picture = synchronized(lock) {
        val bmp = Compositor.renderFrame(state, timeUs, width.toInt(), height.toInt(), Motion.STILL, previewEffectId = effectId, tier = PreviewTier.AUTO, useProxies = true)
        MediaProbe.bitmapToPicture(bmp).also { bmp.recycle() }
    }

    fun toggleKeyframe(clipId: String, timeUs: Long): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val start = secToUs(c.optDouble("start", 0.0))
        val dur = secToUs(c.optDouble("duration", 1.0)).coerceAtLeast(100_000L)
        val at = ((timeUs - start).toDouble() / dur).coerceIn(0.0, 1.0)
        val keys = c.optJSONArray("keys") ?: JSONArray()
        var existing = false
        val next = JSONArray()
        for (i in 0 until keys.length()) {
            val k = keys.getJSONObject(i)
            if (abs(k.optDouble("at", -1.0) - at) < 0.015) {
                existing = true
            } else {
                next.put(k)
            }
        }
        val before = state.snapshot()
        if (!existing) {
            next.put(JSONObject().put("property", "scale").put("at", at).put("value", c.optDouble("scale", 1.0)))
            next.put(JSONObject().put("property", "offsetX").put("at", at).put("value", c.optDouble("offsetX", 0.0)))
            next.put(JSONObject().put("property", "offsetY").put("at", at).put("value", c.optDouble("offsetY", 0.0)))
            next.put(JSONObject().put("property", "rotation").put("at", at).put("value", c.optDouble("rotation", 0.0)))
        }
        c.put("keys", next)
        state.recordUndo("Keyframe", null, before)
        state.toView()
    }

    fun toggleMaskKeyframe(clipId: String, timeUs: Long): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val maskParams = MaskEngine.findMaskParams(c) ?: return@synchronized state.toView()
        val start = secToUs(c.optDouble("start", 0.0))
        val dur = secToUs(c.optDouble("duration", 1.0)).coerceAtLeast(100_000L)
        val at = ((timeUs - start).toDouble() / dur).coerceIn(0.0, 1.0)
        val keys = c.optJSONArray("keys") ?: JSONArray()
        var hadMaskKeyAt = false
        val next = JSONArray()
        for (i in 0 until keys.length()) {
            val k = keys.getJSONObject(i)
            val prop = k.optString("property")
            if (prop.startsWith("mask.") && abs(k.optDouble("at", -1.0) - at) < 0.015) {
                hadMaskKeyAt = true
            } else {
                next.put(k)
            }
        }
        val before = state.snapshot()
        if (!hadMaskKeyAt) {
            val ev = MaskEngine.evaluateMask(maskParams, c, at, state, usToSec(timeUs))
            val entries = listOf(
                "mask.x" to ev.xPct,
                "mask.y" to ev.yPct,
                "mask.width" to ev.widthPct,
                "mask.height" to ev.heightPct,
                "mask.rotation" to ev.rotDeg,
                "mask.feather" to ev.feather,
                "mask.expansion" to ev.expansion,
                "mask.opacity" to ev.opacity,
                "mask.round" to ev.round,
            )
            for ((prop, value) in entries) {
                next.put(JSONObject().put("property", prop).put("at", at).put("value", value))
            }
        }
        if (next.length() == 0) c.remove("keys") else c.put("keys", next)
        state.recordUndo("Keyframe", null, before)
        state.toView()
    }

    internal fun evaluateMaskForClip(clipId: String, timeUs: Long, boxW: Double, boxH: Double, rotDeg: Double): EvaluatedMask? =
        synchronized(lock) {
            val c = state.findClip(clipId) ?: return@synchronized null
            val p = MaskEngine.findMaskParams(c) ?: return@synchronized null
            val start = c.optDouble("start", 0.0)
            val dur = c.optDouble("duration", 1.0).coerceAtLeast(1e-4)
            val tSec = usToSec(timeUs)
            val frac = ((tSec - start) / dur).coerceIn(0.0, 1.0)
            MaskEngine.evaluateMask(p, c, frac, state, tSec, boxW, boxH, rotDeg)
        }

    internal fun trackStateAt(trackId: String, timeUs: Long): TrackEval? = synchronized(lock) {
        val trObj = state.extra().optJSONObject("capcraftTracks")?.optJSONObject(trackId) ?: return@synchronized null
        val sidecar = trObj.optString("sidecar").ifEmpty { "track-$trackId.bin" }
        val td = AnalysisEngine.loadTrack(state.folder, sidecar) ?: return@synchronized null
        val trStart = trObj.optDouble("startSec", 0.0)
        val trDur = trObj.optDouble("durSec", 1.0).coerceAtLeast(0.01)
        val frac = ((usToSec(timeUs) - trStart) / trDur).toFloat().coerceIn(0f, 1f)
        td.evaluate(frac, 0.35f)
    }

    fun clipBoxes(timeUs: Long): List<ClipBox> = synchronized(lock) { state.clipBoxes(timeUs) }

    fun extra(key: String): String = synchronized(lock) {
        val v = state.extra().opt(key) ?: return ""
        return if (v == JSONObject.NULL) "" else v.toString()
    }

    internal fun extraJson(key: String): JSONObject? = synchronized(lock) {
        val raw = extra(key)
        if (raw.isBlank()) null else runCatching { JSONObject(raw) }.getOrNull()
    }

    internal fun extraJsonArray(key: String): JSONArray? = synchronized(lock) {
        val raw = extra(key)
        if (raw.isBlank()) null else runCatching { JSONArray(raw) }.getOrNull()
    }

    internal fun clipJson(clipId: String): JSONObject? = synchronized(lock) {
        state.findClip(clipId)?.let { JSONObject(it.toString()) }
    }

    internal fun clipMediaPath(clipId: String): String = synchronized(lock) {
        val mid = state.findClip(clipId)?.optString("mediaId").orEmpty()
        state.findMedia(mid)?.optString("path").orEmpty()
    }

    fun document(): String = synchronized(lock) { state.doc.toString() }

    fun restack(clipId: String, step: Int): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val tid = c.optString("trackId")
        val tracks = state.tracks()
        val idx = (0 until tracks.length()).indexOfFirst { tracks.getJSONObject(it).optString("id") == tid }
        val dstIdx = (idx + step).coerceIn(0, tracks.length() - 1)
        if (idx < 0 || idx == dstIdx) return@synchronized state.toView()
        val before = state.snapshot()
        val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
        val item = list.removeAt(idx)
        list.add(dstIdx, item)
        state.timeline().put("tracks", JSONArray(list))
        state.recordUndo("Layer order", null, before)
        state.toView()
    }

    fun setReach(clipId: String, all: Boolean): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val tid = c.optString("trackId")
        val ex = extraJson("capcraftAllVideos") ?: JSONObject()
        ex.put(tid, all)
        apply(JSONObject().put("op", "setTimelineExtra").put("key", "capcraftAllVideos").put("value", ex).toString(), null)
    }

    fun arrange(clipId: String, targetId: String, above: Boolean): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val cTrackId = c.optString("trackId")
        val targetClip = state.findClip(targetId)
        val targetTrackId = targetClip?.optString("trackId")?.takeIf { it.isNotEmpty() } ?: targetId
        val tracks = state.tracks()
        val fromIdx = (0 until tracks.length()).indexOfFirst { tracks.getJSONObject(it).optString("id") == cTrackId }
        val toTrackIdx = (0 until tracks.length()).indexOfFirst { tracks.getJSONObject(it).optString("id") == targetTrackId }
        if (fromIdx < 0 || toTrackIdx < 0 || fromIdx == toTrackIdx) return@synchronized state.toView()
        val before = state.snapshot()
        val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
        val movingTrack = list.removeAt(fromIdx)
        val anchorIdx = list.indexOfFirst { it.optString("id") == targetTrackId }.coerceAtLeast(0)
        val insertIdx = (if (above) anchorIdx + 1 else anchorIdx).coerceIn(0, list.size)
        list.add(insertIdx, movingTrack)
        state.timeline().put("tracks", JSONArray(list))
        state.recordUndo("Arrange", null, before)
        state.toView()
    }

    fun toOverlay(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val tid = TimelineCommands.findOrCreateTrack(state, "video", "overlay", c.optDouble("start", 0.0), c.optDouble("duration", 1.0))
        c.put("trackId", tid)
        TimelineCommands.packMainTrack(state)
        state.recordUndo("Overlay", null, before)
        state.toView()
    }

    fun toMain(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        c.put("trackId", state.mainTrack().optString("id"))
        TimelineCommands.packMainTrack(state)
        state.recordUndo("Main track", null, before)
        state.toView()
    }

    fun replaceMedia(clipId: String, path: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val info = importMediaInternal(path, forceAudio = state.clipKindOf(c) == "audio")
        c.put("mediaId", info.id)
        c.put("kind", info.kind)
        c.put("sourceStart", 0.0)
        if (info.durationUs > 0) {
            c.put("duration", minOf(c.optDouble("duration", 3.0), usToSec(info.durationUs)))
        }
        TimelineCommands.packMainTrack(state)
        state.ensureNonOverlappingLayerTracks(prioritizeMoveClipId = clipId)
        state.recordUndo("Replace", null, before)
        state.toView()
    }

    fun freeze(clipId: String, atUs: Long): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val mediaPath = state.findMedia(c.optString("mediaId"))?.optString("path").orEmpty()
        val localSec = (usToSec(atUs) - c.optDouble("start", 0.0)).coerceAtLeast(0.0)
        val srcUs = secToUs(c.optDouble("sourceStart", 0.0) + localSec * c.optDouble("speed", 1.0))
        val bmp = MediaProbe.decodeFrame(mediaPath, srcUs, 1080) ?: return@synchronized state.toView()
        val outFile = File(File(state.folder, "media").apply { mkdirs() }, "freeze-${System.currentTimeMillis()}.jpg")
        outFile.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
        val info = importMediaInternal(outFile.absolutePath, false)
        val cid = state.nextId("c")
        val s = c.optDouble("start", 0.0) + localSec
        val freezeClip = baseClip(cid, c.optString("trackId"), "image", info.id, s, 3.0)
        state.clips().put(freezeClip)
        TimelineCommands.packMainTrack(state)
        state.ensureNonOverlappingLayerTracks(prioritizeMoveClipId = cid)
        state.recordUndo("Freeze", null, before)
        state.toView(cid)
    }

    fun extractAudio(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val mid = c.optString("mediaId")
        val before = state.snapshot()
        c.put("muted", true)
        val start = c.optDouble("start", 0.0)
        val dur = c.optDouble("duration", 1.0)
        val tid = TimelineCommands.findOrCreateTrack(state, "audio", "audio", start, dur)
        val cid = state.nextId("c")
        val a = baseClip(cid, tid, "audio", mid, start, dur)
            .put("sourceStart", c.optDouble("sourceStart", 0.0))
            .put("speed", c.optDouble("speed", 1.0))
            .put("name", "Extracted audio")
            .put("extractedFrom", clipId)
        state.clips().put(a)
        state.recordUndo("Extract audio", null, before)
        state.toView(cid)
    }

    fun reverse(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        c.put("reversed", !c.optBoolean("reversed", false))
        state.recordUndo("Reverse", null, before)
        state.toView()
    }

    fun lastingText(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val before = state.snapshot()
        val dur = usToSec(state.toView().durationUs).coerceAtLeast(3.0)
        c.put("start", 0.0)
        c.put("duration", dur)
        state.ensureNonOverlappingLayerTracks(prioritizeMoveClipId = clipId)
        state.recordUndo("Last whole video", null, before)
        state.toView()
    }

    fun autoSplitText(clipId: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val t = c.optJSONObject("text") ?: return@synchronized state.toView()
        val lines = t.optString("content").lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size <= 1) return@synchronized state.toView()
        val before = state.snapshot()
        val s = c.optDouble("start", 0.0)
        val d = c.optDouble("duration", 1.0) / lines.size
        c.put("duration", d)
        c.put("text", JSONObject(t.toString()).put("content", lines.first()))
        var lastId = clipId
        for (i in 1 until lines.size) {
            val nid = state.nextId("c")
            val copy = TimelineCommands.cloneClip(c, nid)
                .put("start", s + i * d)
                .put("duration", d)
                .put("text", JSONObject(t.toString()).put("content", lines[i]))
            state.clips().put(copy)
            lastId = nid
        }
        state.ensureNonOverlappingLayerTracks()
        state.recordUndo("Auto split", null, before)
        state.toView(lastId)
    }

    fun addFont(path: String): List<FontFace> {
        val f = File(path)
        if (!f.isFile) throw MobileException.Failed("Font file not found.")
        val dst = File(File(state.folder, "fonts").apply { mkdirs() }, f.name)
        f.copyTo(dst, overwrite = true)
        return listOf(FontFace(f.nameWithoutExtension, dst.absolutePath))
    }

    fun projectFonts(): List<FontFace> {
        val dir = File(state.folder, "fonts")
        return dir.listFiles { f -> f.isFile && f.extension.lowercase() in setOf("ttf", "otf") }
            .orEmpty()
            .map { FontFace(it.nameWithoutExtension, it.absolutePath) }
    }

    fun setBackground(json: String): TimelineView = synchronized(lock) {
        val obj = if (json.isBlank()) JSONObject.NULL else JSONObject(json)
        val before = state.snapshot()
        val ex = state.extra()
        if (obj == JSONObject.NULL) ex.remove("capcraftBackground") else ex.put("capcraftBackground", obj)
        ex.remove("capcraftBackgrounds")
        state.recordUndo("Background", null, before)
        state.toView()
    }

    fun setClipBackground(clipId: String, json: String): TimelineView = synchronized(lock) {
        val obj = if (json.isBlank()) JSONObject.NULL else JSONObject(json)
        val ex = extraJson("capcraftBackgrounds") ?: JSONObject()
        if (obj == JSONObject.NULL || (obj is JSONObject && obj.optString("kind") == "none")) ex.remove(clipId) else ex.put(clipId, obj)
        apply(JSONObject().put("op", "setTimelineExtra").put("key", "capcraftBackgrounds").put("value", if (ex.length() == 0) JSONObject.NULL else ex).toString(), null)
    }

    fun clipBackground(clipId: String): String = synchronized(lock) {
        extraJson("capcraftBackgrounds")?.optJSONObject(clipId)?.toString() ?: background()
    }

    fun background(): String = synchronized(lock) {
        extraJson("capcraftBackground")?.toString().orEmpty()
    }

    fun bodyEffect(clipId: String, kind: String, listener: SpeechListener) = ProcessingTools.bodyEffect(this, clipId, kind, listener)
    fun matchLoudness(clipId: String, on: Boolean): TimelineView = ProcessingTools.matchLoudness(this, clipId, on)
    fun autoReframe(clipId: String, listener: SpeechListener) = ProcessingTools.autoReframe(this, clipId, listener)
    fun reframeTrack(clipId: String, segId: String?, direction: String, listener: SpeechListener) =
        ProcessingTools.reframeTrack(this, clipId, segId, direction, listener)
    fun reframeSplitSegment(clipId: String, frac: Float): TimelineView =
        ProcessingTools.reframeSplitSegment(this, clipId, frac)
    fun reframeDeleteSegment(clipId: String, segId: String): TimelineView =
        ProcessingTools.reframeDeleteSegment(this, clipId, segId)
    fun reframeClear(clipId: String): TimelineView =
        ProcessingTools.reframeClear(this, clipId)
    fun removePauses(shortestUs: Long, lines: List<TranscriptLine>): PausesRemoved = ProcessingTools.removePauses(this, shortestUs, lines)
    fun removeFlicker(clipId: String, on: Boolean, listener: SpeechListener) = ProcessingTools.removeFlicker(this, clipId, on, listener)
    fun smoothSlowMotion(clipId: String, on: Boolean, listener: SpeechListener) = ProcessingTools.smoothSlowMotion(this, clipId, on, listener)
    fun motionBlur(clipId: String, blur: UInt, blend: UInt, direction: UInt, times: UInt, listener: SpeechListener) =
        ProcessingTools.motionBlur(this, clipId, blur, blend, direction, times, listener)
    fun enhance(clipId: String, on: Boolean, listener: SpeechListener) = ProcessingTools.enhance(this, clipId, on, listener)
    fun removeBackground(clipId: String, on: Boolean, listener: SpeechListener) = ProcessingTools.removeBackground(this, clipId, on, listener)
    fun cancelBackground() = ProcessingTools.cancelBackground()
    fun readSmartStrokes(clipId: String, listener: SpeechListener) = ProcessingTools.readSmartStrokes(this, clipId, listener)
    fun cancelSmartStrokes() = ProcessingTools.cancelSmartStrokes()
    fun track(followerId: String, x: Double, y: Double, listener: TrackListener) = ProcessingTools.track(this, followerId, x, y, listener)
    fun trackObject(
        followerId: String,
        boxCx: Double,
        boxCy: Double,
        boxW: Double,
        boxH: Double,
        anchorUs: Long,
        followTransform: Boolean,
        smoothness: Double,
        lostBehavior: String,
        listener: TrackListener,
    ) = ProcessingTools.trackObject(this, followerId, boxCx, boxCy, boxW, boxH, anchorUs, followTransform, smoothness, lostBehavior, listener)

    fun trackObjectAdvanced(
        followerId: String,
        boxCx: Double,
        boxCy: Double,
        boxW: Double,
        boxH: Double,
        anchorUs: Long,
        mode: String,
        anchorQuad: FloatArray?,
        followScale: Boolean,
        followRot: Boolean,
        axisLock: String,
        lockObject: Boolean,
        smoothness: Double,
        lostBehavior: String,
        retrackFromFrac: Float?,
        listener: TrackListener,
    ) = ProcessingTools.trackObjectAdvanced(
        this, followerId, boxCx, boxCy, boxW, boxH, anchorUs,
        mode, anchorQuad, followScale, followRot, axisLock, lockObject,
        smoothness, lostBehavior, retrackFromFrac, listener,
    )
    fun cameraTrack(clipId: String, x: Double, y: Double, zoom: Double, listener: TrackListener) =
        ProcessingTools.cameraTrack(this, clipId, x, y, zoom, listener)
    fun cameraTrackAt(
        clipId: String,
        x: Double,
        y: Double,
        boxW: Double,
        boxH: Double,
        anchorUs: Long,
        zoom: Double,
        listener: TrackListener,
    ) = ProcessingTools.cameraTrackAt(this, clipId, x, y, boxW, boxH, anchorUs, zoom, listener)
    fun stabilize(clipId: String, level: UInt, listener: SpeechListener) = ProcessingTools.stabilize(this, clipId, level, listener)
    fun stabilizeWithMode(clipId: String, level: Int, mode: String, listener: SpeechListener) =
        ProcessingTools.stabilizeWithMode(this, clipId, level, mode, listener)
    fun isolateVoice(clipId: String, on: Boolean, listener: SpeechListener) = ProcessingTools.isolateVoice(this, clipId, on, listener)

    fun captionCount(): UInt = captionCuesSnapshot().size.toUInt()
    fun hasHandEditedCaptions(): Boolean = synchronized(lock) {
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optJSONObject("captionMeta")?.optBoolean("handEdited", false) == true) return@synchronized true
        }
        false
    }

    fun captionCuesSnapshot(): List<CaptionCue> = synchronized(lock) {
        readCaptionCuesInternal(state)
    }

    fun applyGeneratedCaptions(
        cues: List<CaptionCue>,
        styleJson: JSONObject = JSONObject().put("fontSize", 44),
        sourceId: String = "all",
        replace: Boolean = true,
        undoLabel: String = "Auto captions",
    ): TimelineView = synchronized(lock) {
        if (cues.isEmpty()) throw MobileException.Failed("No captions to add.")
        val before = state.snapshot()
        val normalized = CaptionBuilder.normalizeAndValidate(cues)

        if (replace) {
            val existingIds = captionIdSet(state)
            if (existingIds.isNotEmpty()) {
                val kept = JSONArray()
                val clips = state.clips()
                for (i in 0 until clips.length()) {
                    val c = clips.getJSONObject(i)
                    if (c.optString("id") !in existingIds) kept.put(c)
                }
                state.timeline().put("clips", kept)
            }
        }

        val clips = state.clips()
        val createdIds = mutableListOf<String>()
        for (cue in normalized) {
            val startSec = usToSec(cue.startUs)
            val durSec = usToSec(cue.durationUs.coerceAtLeast(CaptionBuilder.MIN_CUE_DURATION_US))
            val tid = TimelineCommands.findOrCreateTrack(state, "video", "captions", startSec, durSec)
            val cid = state.nextId("c")
            val textObj = JSONObject(styleJson.toString()).put("content", cue.text)
            if (!textObj.has("fontSize")) textObj.put("fontSize", 44)
            val meta = JSONObject()
                .put("sourceId", sourceId)
                .put("sourceClipId", cue.sourceClipId)
                .put("wordStart", cue.wordStart)
                .put("wordEnd", cue.wordEnd)
                .put("handEdited", cue.handEdited)
                .put("captionGroupId", cue.captionGroupId)
            val clipObj = baseClip(cid, tid, "text", "", startSec, durSec)
                .put("text", textObj)
                .put("captionMeta", meta)
            clips.put(clipObj)
            createdIds.add(cid)
        }
        state.ensureNonOverlappingLayerTracks()
        refreshCaptionIdsExtra(state)
        state.recordUndo(undoLabel, null, before)
        state.toView(createdIds.firstOrNull().orEmpty())
    }

    fun splitCaptionAtCursor(clipId: String, cursorIndex: Int): Pair<TimelineView, String?> = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized (state.toView() to "Caption not found")
        val cue = clipToCue(c)
        val sidecarWords = loadWordsForCue(state, c)
        val rightId = state.nextId("c")
        when (val outcome = CaptionSplitter.splitAtCursor(cue, cursorIndex, sidecarWords, rightId)) {
            is SplitOutcome.Unchanged -> state.toView() to outcome.reason
            is SplitOutcome.Split -> {
                val before = state.snapshot()
                applyCueSplitPair(state, c, outcome.left, outcome.right)
                state.ensureNonOverlappingLayerTracks()
                refreshCaptionIdsExtra(state)
                state.recordUndo("Split caption", null, before)
                state.toView(rightId) to null
            }
        }
    }

    fun splitCaptionAtPlayhead(clipId: String, playheadUs: Long): Pair<TimelineView, String?> = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized (state.toView() to "Caption not found")
        val cue = clipToCue(c)
        val sidecarWords = loadWordsForCue(state, c)
        val rightId = state.nextId("c")
        when (val outcome = CaptionSplitter.splitAtPlayhead(cue, playheadUs, sidecarWords, rightId)) {
            is SplitOutcome.Unchanged -> state.toView() to outcome.reason
            is SplitOutcome.Split -> {
                val before = state.snapshot()
                applyCueSplitPair(state, c, outcome.left, outcome.right)
                state.ensureNonOverlappingLayerTracks()
                refreshCaptionIdsExtra(state)
                state.recordUndo("Split caption", null, before)
                state.toView(rightId) to null
            }
        }
    }

    fun splitCaptionIntoSingleWords(clipId: String): Pair<TimelineView, String?> = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized (state.toView() to "Caption not found")
        val cue = clipToCue(c)
        val tokens = CaptionSplitter.tokenizeText(cue.text)
        if (tokens.size <= 1) return@synchronized (state.toView() to "Caption has only one word.")
        if (cue.durationUs < CaptionSplitter.MIN_DURATION_US * 2) {
            return@synchronized (state.toView() to "Caption is too short to split into words (min 0.4s).")
        }
        val sidecarWords = loadWordsForCue(state, c)
        val generatedIds = mutableListOf<String>()
        val parts = CaptionSplitter.splitIntoSingleWords(cue, sidecarWords) { _ ->
            state.nextId("c").also { generatedIds.add(it) }
        }
        if (parts.size <= 1) return@synchronized (state.toView() to "Caption is too short to split cleanly.")
        val before = state.snapshot()
        updateClipFromCue(c, parts.first())
        val baseText = c.optJSONObject("text") ?: JSONObject().put("fontSize", 44)
        for (idx in 1 until parts.size) {
            val part = parts[idx]
            val clone = TimelineCommands.cloneClip(c, part.id)
            clone.remove("transitionIn")
            updateClipFromCue(clone, part, baseText)
            state.clips().put(clone)
        }
        state.ensureNonOverlappingLayerTracks()
        refreshCaptionIdsExtra(state)
        state.recordUndo("Split into words", null, before)
        state.toView(parts.first().id) to null
    }

    fun mergeCaptionWithNext(clipId: String): Pair<TimelineView, String?> = synchronized(lock) {
        val cues = readCaptionCuesInternal(state)
        val idx = cues.indexOfFirst { it.id == clipId }
        if (idx < 0 || idx >= cues.lastIndex) {
            return@synchronized (state.toView() to "No following caption to merge with.")
        }
        val nextCueId = cues[idx + 1].id
        val mergedList = CaptionSplitter.mergeWithNext(cues, idx)
        val mergedCue = mergedList[idx]
        val c = state.findClip(clipId) ?: return@synchronized (state.toView() to "Caption not found")
        val before = state.snapshot()
        updateClipFromCue(c, mergedCue)
        val remaining = JSONArray()
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val item = clips.getJSONObject(i)
            if (item.optString("id") != nextCueId) remaining.put(item)
        }
        state.timeline().put("clips", remaining)
        state.ensureNonOverlappingLayerTracks()
        refreshCaptionIdsExtra(state)
        state.recordUndo("Merge captions", null, before)
        state.toView(clipId) to null
    }

    fun editCaptionClipText(clipId: String, newText: String): TimelineView = synchronized(lock) {
        val c = state.findClip(clipId) ?: return@synchronized state.toView()
        val clean = newText.trim()
        if (clean.isEmpty()) throw MobileException.Failed("Caption text cannot be empty.")
        val before = state.snapshot()
        val tObj = c.optJSONObject("text") ?: JSONObject().put("fontSize", 44)
        tObj.put("content", clean)
        c.put("text", tObj)
        val meta = c.optJSONObject("captionMeta") ?: JSONObject()
        meta.put("handEdited", true)
        c.put("captionMeta", meta)
        refreshCaptionIdsExtra(state)
        state.recordUndo("Edit caption", null, before)
        state.toView(clipId)
    }

    fun enterCaptions(text: String, atUs: Long): TimelineView {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw MobileException.Failed("Type one caption per line.")
        var cursor = atUs.coerceAtLeast(0L)
        val cues = lines.mapIndexed { idx, line ->
            val durUs = (line.split(Regex("\\s+")).size * 420_000L).coerceIn(1_200_000L, 5_000_000L)
            val cue = CaptionCue(
                id = "enter_$idx",
                text = line,
                startUs = cursor,
                endUs = cursor + durUs,
                handEdited = true,
                captionGroupId = "grp_enter",
            )
            cursor += durUs + 100_000L
            cue
        }
        return applyGeneratedCaptions(
            cues = cues,
            styleJson = JSONObject().put("fontSize", 44),
            sourceId = "entered",
            replace = false,
            undoLabel = "Enter captions",
        )
    }

    fun importCaptions(text: String): TimelineView = ProcessingTools.importCaptions(this, text)
    fun captionsSrt(): String = ProcessingTools.captionsSrt(this)
    fun captionsVtt(): String = ProcessingTools.captionsVtt(this)

    private fun captureClipBounds(state: TimelineState): Map<String, Pair<Double, Double>> {
        val out = HashMap<String, Pair<Double, Double>>()
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.has("captionMeta")) continue
            out[c.optString("id")] = c.optDouble("start", 0.0) to c.optDouble("duration", 0.0)
        }
        return out
    }

    private fun syncLinkedCaptions(state: TimelineState, beforeBounds: Map<String, Pair<Double, Double>>) {
        val clips = state.clips()
        val kept = JSONArray()
        var removedAny = false
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val meta = c.optJSONObject("captionMeta")
            val srcId = meta?.optString("sourceClipId").orEmpty()
            if (meta == null || srcId.isEmpty()) {
                kept.put(c)
                continue
            }
            val oldBounds = beforeBounds[srcId]
            val srcClip = state.findClip(srcId)
            if (oldBounds == null || srcClip == null) {
                kept.put(c)
                continue
            }
            val (oldStart, oldDur) = oldBounds
            val oldEnd = oldStart + oldDur
            val newStart = srcClip.optDouble("start", 0.0)
            val newDur = srcClip.optDouble("duration", 0.0)
            val newEnd = newStart + newDur
            val deltaStart = newStart - oldStart
            val deltaEnd = newEnd - oldEnd

            val cs = c.optDouble("start", 0.0)
            val cd = c.optDouble("duration", 0.0)
            val ce = cs + cd

            if (abs(deltaStart - deltaEnd) < 0.015 && abs(deltaStart) > 0.002) {
                // Moved or reordered whole clip: shift linked captions together
                c.put("start", (cs + deltaStart).coerceAtLeast(0.0))
                kept.put(c)
            } else if (abs(deltaStart) > 0.005 || abs(deltaEnd) > 0.005) {
                // Trimmed source clip: clamp linked captions inside [newStart, newEnd]
                val clampedS = maxOf(cs, newStart)
                val clampedE = minOf(ce, newEnd)
                if (clampedE - clampedS >= 0.2) {
                    c.put("start", clampedS)
                    c.put("duration", clampedE - clampedS)
                    kept.put(c)
                } else {
                    removedAny = true
                }
            } else {
                kept.put(c)
            }
        }
        if (removedAny) {
            state.timeline().put("clips", kept)
            refreshCaptionIdsExtra(state)
        }
    }

    private fun captionIdSet(state: TimelineState): Set<String> {
        val ids = HashSet<String>()
        val arr = state.extra().optJSONArray("capcraftCaptions")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val id = arr.optString(i)
                if (id.isNotEmpty()) ids.add(id)
            }
        }
        val clips = state.clips()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.has("captionMeta")) ids.add(c.optString("id"))
        }
        return ids
    }

    private fun refreshCaptionIdsExtra(state: TimelineState) {
        val capClips = mutableListOf<Pair<Double, String>>()
        val clips = state.clips()
        val extraIds = HashSet<String>()
        val arr = state.extra().optJSONArray("capcraftCaptions")
        if (arr != null) {
            for (i in 0 until arr.length()) extraIds.add(arr.optString(i))
        }
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val cid = c.optString("id")
            if (c.has("captionMeta") || cid in extraIds) {
                capClips.add(c.optDouble("start", 0.0) to cid)
            }
        }
        capClips.sortBy { it.first }
        state.extra().put("capcraftCaptions", JSONArray(capClips.map { it.second }))
    }

    private fun readCaptionCuesInternal(state: TimelineState): List<CaptionCue> {
        val ids = captionIdSet(state)
        val clips = state.clips()
        val out = mutableListOf<CaptionCue>()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val cid = c.optString("id")
            if (state.clipKindOf(c) != "text") continue
            if (cid !in ids && !c.has("captionMeta")) continue
            out.add(clipToCue(c))
        }
        return out.sortedBy { it.startUs }
    }

    private fun clipToCue(c: JSONObject): CaptionCue {
        val startUs = secToUs(c.optDouble("start", 0.0))
        val durUs = secToUs(c.optDouble("duration", 0.2)).coerceAtLeast(CaptionBuilder.MIN_CUE_DURATION_US)
        val text = c.optJSONObject("text")?.optString("content").orEmpty()
        val meta = c.optJSONObject("captionMeta")
        return CaptionCue(
            id = c.optString("id"),
            text = text,
            startUs = startUs,
            endUs = startUs + durUs,
            wordStart = meta?.optInt("wordStart", -1) ?: -1,
            wordEnd = meta?.optInt("wordEnd", -1) ?: -1,
            handEdited = meta?.optBoolean("handEdited", false) ?: false,
            captionGroupId = meta?.optString("captionGroupId").orEmpty(),
            sourceClipId = meta?.optString("sourceClipId").orEmpty(),
        )
    }

    private fun loadWordsForCue(state: TimelineState, clip: JSONObject): List<CaptionWord> {
        val sourceId = clip.optJSONObject("captionMeta")?.optString("sourceId").orEmpty().ifEmpty { "all" }
        return CaptionSidecarStore.load(state.folder, sourceId)?.words.orEmpty()
    }

    private fun updateClipFromCue(clip: JSONObject, cue: CaptionCue, baseTextTemplate: JSONObject? = null) {
        val textObj = JSONObject((baseTextTemplate ?: clip.optJSONObject("text") ?: JSONObject().put("fontSize", 44)).toString())
        textObj.put("content", cue.text)
        clip.put("text", textObj)
        clip.put("start", usToSec(cue.startUs))
        clip.put("duration", usToSec(cue.durationUs.coerceAtLeast(CaptionBuilder.MIN_CUE_DURATION_US)))
        val meta = clip.optJSONObject("captionMeta") ?: JSONObject()
        meta.put("wordStart", cue.wordStart)
            .put("wordEnd", cue.wordEnd)
            .put("handEdited", cue.handEdited)
        if (cue.captionGroupId.isNotEmpty()) meta.put("captionGroupId", cue.captionGroupId)
        if (cue.sourceClipId.isNotEmpty()) meta.put("sourceClipId", cue.sourceClipId)
        clip.put("captionMeta", meta)
    }

    private fun applyCueSplitPair(state: TimelineState, leftClip: JSONObject, leftCue: CaptionCue, rightCue: CaptionCue) {
        updateClipFromCue(leftClip, leftCue)
        val rightClip = TimelineCommands.cloneClip(leftClip, rightCue.id)
        rightClip.remove("transitionIn")
        updateClipFromCue(rightClip, rightCue)
        state.clips().put(rightClip)
    }

    fun destroy() {
        if (PlaybackEngine.activeSession === this) clearPlayback()
    }

    private fun baseClip(id: String, trackId: String, kind: String, mediaId: String, startSec: Double, durSec: Double): JSONObject =
        JSONObject()
            .put("id", id)
            .put("trackId", trackId)
            .put("kind", kind)
            .put("mediaId", mediaId)
            .put("start", startSec)
            .put("duration", durSec)
            .put("sourceStart", 0.0)
            .put("speed", 1.0)
            .put("volume", 1.0)
            .put("opacity", 1.0)
            .put("scale", 1.0)
            .put("offsetX", 0.0)
            .put("offsetY", 0.0)
            .put("rotation", 0.0)
            .put("stretchX", 1.0)
            .put("stretchY", 1.0)
            .put("flipH", false)
            .put("flipV", false)
            .put("blend", "normal")
            .put("fadeIn", 0.0)
            .put("fadeOut", 0.0)
            .put("muted", false)
            .put("preservePitch", true)
}
