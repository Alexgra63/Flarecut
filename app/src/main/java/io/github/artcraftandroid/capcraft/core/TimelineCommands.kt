package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal object TimelineCommands {

    fun executeBatch(state: TimelineState, raw: String, gesture: String?): String {
        val before = state.snapshot()
        var created = ""
        val trimmed = raw.trim()
        val label: String
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            label = labelFor(arr.optJSONObject(0))
            for (i in 0 until arr.length()) {
                val r = applyOne(state, arr.getJSONObject(i))
                if (r.isNotEmpty()) created = r
            }
        } else {
            val obj = JSONObject(trimmed)
            if (obj.optString("op") == "batch") {
                val arr = obj.optJSONArray("commands") ?: JSONArray()
                label = labelFor(arr.optJSONObject(0))
                for (i in 0 until arr.length()) {
                    val r = applyOne(state, arr.getJSONObject(i))
                    if (r.isNotEmpty()) created = r
                }
            } else {
                label = labelFor(obj)
                created = applyOne(state, obj)
            }
        }
        packMainTrack(state)
        state.ensureNonOverlappingLayerTracks()
        state.recordUndo(label, gesture, before)
        return created
    }

    private fun labelFor(cmd: JSONObject?): String = when (cmd?.optString("op")) {
        "addClip", "addTextClip", "addShapeClip", "addLayerClip", "addClipAtFirstFree" -> "Add"
        "removeClips" -> "Delete"
        "splitClips" -> "Split"
        "trimClip" -> "Trim"
        "moveClips", "reorderMain" -> "Move"
        "setClipTransform" -> "Transform"
        "setClipSpeed", "setClipSpeedCurve" -> "Speed"
        "setClipKey", "clearClipKey", "clearClipKeys" -> "Keyframe"
        "replaceClipMedia" -> "Replace"
        "freezeFrame" -> "Freeze"
        "detachAudio", "reattachAudio" -> "Audio"
        "addCutoutStroke", "setClipCutout" -> "Cutout"
        "setClipEnhanced" -> "Enhance"
        "updateClip" -> {
            val p = cmd.optJSONObject("patch")
            when {
                p == null -> "Edit"
                p.has("crop") -> "Crop"
                p.has("flipH") || p.has("flipV") -> "Mirror"
                p.has("volume") || p.has("muted") || p.has("fadeIn") || p.has("fadeOut") -> "Audio"
                p.has("opacity") || p.has("blend") -> "Blend"
                p.has("text") -> "Text"
                p.has("shape") -> "Shape"
                p.has("transitionIn") -> "Transition"
                p.has("videoEffects") -> "Effects"
                p.has("filters") -> "Filter"
                else -> "Edit"
            }
        }
        else -> "Edit"
    }

    private fun applyOne(state: TimelineState, cmd: JSONObject): String {
        return when (cmd.optString("op")) {
            "updateClip" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val patch = cmd.optJSONObject("patch") ?: return ""
                val keys = patch.keys().asSequence().toList()
                for (k in keys) {
                    val v = patch.opt(k)
                    if (v == null || v == JSONObject.NULL) clip.remove(k) else clip.put(k, v)
                }
                ""
            }
            "setClipTransform" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                listOf("scale", "offsetX", "offsetY", "rotation", "stretchX", "stretchY").forEach { k ->
                    if (cmd.has(k) && !cmd.isNull(k)) clip.put(k, cmd.optDouble(k))
                }
                ""
            }
            "setClipSpeed" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val oldSpeed = clip.optDouble("speed", 1.0).coerceAtLeast(0.05)
                val newSpeed = cmd.optDouble("speed", 1.0).coerceIn(0.1, 16.0)
                val sourceDur = clip.optDouble("duration", 1.0) * oldSpeed
                clip.put("speed", newSpeed)
                clip.remove("speedCurve")
                clip.put("duration", (sourceDur / newSpeed).coerceAtLeast(0.1))
                ""
            }
            "setClipSpeedCurve" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val curve = cmd.opt("curve")
                if (curve == null || curve == JSONObject.NULL) {
                    clip.remove("speedCurve")
                } else if (curve is JSONArray) {
                    clip.put("speedCurve", curve)
                    var sum = 0.0
                    for (i in 0 until curve.length()) sum += curve.getJSONObject(i).optDouble("speed", 1.0)
                    val avg = (sum / curve.length().coerceAtLeast(1)).coerceIn(0.1, 16.0)
                    val oldSpeed = clip.optDouble("speed", 1.0).coerceAtLeast(0.05)
                    val sourceDur = clip.optDouble("duration", 1.0) * oldSpeed
                    clip.put("speed", avg)
                    clip.put("duration", (sourceDur / avg).coerceAtLeast(0.1))
                }
                ""
            }
            "setClipKey" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val prop = cmd.optString("property")
                val at = cmd.optDouble("at", 0.0).coerceIn(0.0, 1.0)
                val value = cmd.optDouble("value", 0.0)
                val arr = clip.optJSONArray("keys") ?: JSONArray().also { clip.put("keys", it) }
                val next = JSONArray()
                for (i in 0 until arr.length()) {
                    val k = arr.getJSONObject(i)
                    if (k.optString("property") == prop && abs(k.optDouble("at", -1.0) - at) < 0.005) continue
                    next.put(k)
                }
                next.put(
                    JSONObject()
                        .put("property", prop)
                        .put("at", at)
                        .put("value", value)
                        .also { o -> cmd.optJSONArray("ease")?.let { o.put("ease", it) } },
                )
                clip.put("keys", next)
                ""
            }
            "clearClipKey" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val prop = cmd.optString("property")
                val at = cmd.optDouble("at", -1.0)
                val arr = clip.optJSONArray("keys") ?: return ""
                val next = JSONArray()
                for (i in 0 until arr.length()) {
                    val k = arr.getJSONObject(i)
                    if (k.optString("property") == prop && abs(k.optDouble("at", -1.0) - at) < 0.01) continue
                    next.put(k)
                }
                if (next.length() == 0) clip.remove("keys") else clip.put("keys", next)
                ""
            }
            "clearClipKeys" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val prop = cmd.optString("property")
                if (prop.isEmpty()) {
                    clip.remove("keys")
                } else {
                    val arr = clip.optJSONArray("keys") ?: return ""
                    val next = JSONArray()
                    for (i in 0 until arr.length()) {
                        val k = arr.getJSONObject(i)
                        if (k.optString("property") != prop) next.put(k)
                    }
                    if (next.length() == 0) clip.remove("keys") else clip.put("keys", next)
                }
                ""
            }
            "setTrackFlag" -> {
                val tr = state.findTrack(cmd.optString("trackId")) ?: return ""
                val flag = cmd.optString("flag")
                val v = cmd.optBoolean("value", true)
                if (flag == "muted" || flag == "visible") tr.put(flag, v)
                ""
            }
            "setTimelineExtra" -> {
                val key = cmd.optString("key")
                val ex = state.extra()
                val v = cmd.opt("value")
                if (v == null || v == JSONObject.NULL) ex.remove(key) else ex.put(key, v)
                ""
            }
            "setTimelineVideo" -> {
                val tl = state.timeline()
                val video = tl.optJSONObject("video") ?: JSONObject().also { tl.put("video", it) }
                if (cmd.has("width")) video.put("width", even(cmd.optInt("width")))
                if (cmd.has("height")) video.put("height", even(cmd.optInt("height")))
                if (cmd.has("fpsNum")) video.put("fpsNum", cmd.optLong("fpsNum").coerceAtLeast(1L))
                if (cmd.has("fpsDen")) video.put("fpsDen", cmd.optLong("fpsDen").coerceAtLeast(1L))
                ""
            }
            "addCutoutStroke" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val stroke = cmd.optJSONObject("stroke") ?: return ""
                val cutout = clip.optJSONObject("cutout") ?: JSONObject().also { clip.put("cutout", it) }
                val strokes = cutout.optJSONArray("strokes") ?: JSONArray().also { cutout.put("strokes", it) }
                strokes.put(stroke)
                ""
            }
            "setClipCutout" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                val v = cmd.opt("cutout")
                if (v == null || v == JSONObject.NULL) clip.remove("cutout") else clip.put("cutout", v)
                ""
            }
            "setClipEnhanced" -> {
                val clip = state.findClip(cmd.optString("clipId")) ?: return ""
                clip.put("enhanced", cmd.optBoolean("enhanced", false))
                ""
            }
            "reattachAudio" -> {
                val clips = state.clips()
                val toRemove = mutableSetOf<String>()
                val clipId = cmd.optString("clipId")
                if (clipId.isNotEmpty()) {
                    state.findClip(clipId)?.put("muted", false)
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        val from = c.optString("extractedFrom").ifEmpty { c.optString("detachedFrom") }
                        if (from == clipId) toRemove.add(c.optString("id"))
                    }
                }
                val ids = cmd.optJSONArray("ids")
                if (ids != null) {
                    for (i in 0 until ids.length()) {
                        val c = state.findClip(ids.optString(i)) ?: continue
                        val fromId = c.optString("extractedFrom").ifEmpty { c.optString("detachedFrom") }
                        if (fromId.isNotEmpty()) state.findClip(fromId)?.put("muted", false)
                        toRemove.add(c.optString("id"))
                    }
                }
                if (toRemove.isNotEmpty()) {
                    val remaining = JSONArray()
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") !in toRemove) remaining.put(c)
                    }
                    state.timeline().put("clips", remaining)
                }
                ""
            }
            "removeClips" -> {
                val ids = cmd.optJSONArray("ids") ?: return ""
                val rm = (0 until ids.length()).map { ids.optString(it) }.toSet()
                val next = JSONArray()
                val clips = state.clips()
                for (i in 0 until clips.length()) {
                    val c = clips.getJSONObject(i)
                    if (c.optString("id") !in rm) next.put(c)
                }
                state.timeline().put("clips", next)
                ""
            }
            "insertTrack" -> {
                val tid = state.nextId("tr_")
                val role = cmd.optString("role", "overlay")
                val kind = cmd.optString("kind", if (role == "audio") "audio" else "video")
                state.tracks().put(
                    JSONObject().put("id", tid).put("kind", kind).put("role", role).put("muted", false).put("visible", true),
                )
                tid
            }
            else -> ""
        }
    }

    fun clipsOverlap(aStart: Double, aDur: Double, bStart: Double, bDur: Double): Boolean {
        val aEnd = aStart + aDur
        val bEnd = bStart + bDur
        return aStart < bEnd - 1e-4 && aEnd > bStart + 1e-4
    }

    fun findOrCreateTrack(
        state: TimelineState,
        kind: String,
        role: String,
        startSec: Double = 0.0,
        durSec: Double = 0.0,
        allVideos: Boolean = false,
    ): String {
        val tracks = state.tracks()
        val clips = state.clips()
        val allVideosMap = state.extra().optJSONObject("capcraftAllVideos")
        val targetDur = durSec.coerceAtLeast(0.01)
        for (i in 0 until tracks.length()) {
            val tr = tracks.optJSONObject(i) ?: continue
            if (tr.optString("role") != role) continue
            val tid = tr.optString("id")
            val trAll = allVideosMap?.optBoolean(tid, false) ?: false
            if (trAll != allVideos) continue
            var overlaps = false
            for (j in 0 until clips.length()) {
                val c = clips.optJSONObject(j) ?: continue
                if (c.optString("trackId") != tid) continue
                val cs = c.optDouble("start", 0.0)
                val cd = c.optDouble("duration", 0.0).coerceAtLeast(0.01)
                if (clipsOverlap(startSec, targetDur, cs, cd)) {
                    overlaps = true
                    break
                }
            }
            if (!overlaps) return tid
        }
        val tid = state.nextId("tr_")
        tracks.put(JSONObject().put("id", tid).put("kind", kind).put("role", role).put("muted", false).put("visible", true))
        if (allVideos) {
            val ex = state.extra()
            val map = ex.optJSONObject("capcraftAllVideos") ?: JSONObject().also { ex.put("capcraftAllVideos", it) }
            map.put(tid, true)
        }
        return tid
    }

    fun packMainTrack(state: TimelineState) {
        val mainId = state.mainTrack().optString("id")
        val clips = state.clips()
        val mainClips = mutableListOf<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            if (c.optString("trackId") == mainId) mainClips.add(c)
        }
        mainClips.sortBy { it.optDouble("start", 0.0) }
        var cursor = 0.0
        for (c in mainClips) {
            c.put("start", cursor)
            cursor += c.optDouble("duration", 0.0).coerceAtLeast(0.05)
        }
    }

    fun cloneClip(src: JSONObject, newId: String): JSONObject = JSONObject(src.toString()).put("id", newId)
}
