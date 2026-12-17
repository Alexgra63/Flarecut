package io.github.artcraftandroid.capcraft.core

import androidx.compose.runtime.mutableStateOf
import io.github.artcraftandroid.capcraft.engine.TrackingService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private val cancelSlowMoFlag = AtomicBoolean(false)
private val cancelDeflickerFlag = AtomicBoolean(false)
private val cancelMotionBlurFlag = AtomicBoolean(false)
private val cancelEnhanceFlag = AtomicBoolean(false)
private val cancelTrackFlag = AtomicBoolean(false)
private val pauseTrackFlag = AtomicBoolean(false)
private val cancelStabilizeFlag = AtomicBoolean(false)
private val cancelIsolateFlag = AtomicBoolean(false)
private val cancelBgFlag = AtomicBoolean(false)
private val cancelStrokeFlag = AtomicBoolean(false)
private val cancelReframeFlag = AtomicBoolean(false)

internal object TrackingLiveState {
    val active = mutableStateOf(false)
    val paused = mutableStateOf(false)
    val liveBox = mutableStateOf<LiveTrackBox?>(null)
}

fun cancelSmoothSlowMotion() { cancelSlowMoFlag.set(true) }
fun cancelDeflicker() { cancelDeflickerFlag.set(true) }
fun cancelMotionBlur() { cancelMotionBlurFlag.set(true) }
fun cancelEnhance() { cancelEnhanceFlag.set(true) }
fun cancelTracking() {
    cancelTrackFlag.set(true)
    pauseTrackFlag.set(false)
    TrackingLiveState.active.value = false
    TrackingLiveState.paused.value = false
    TrackingLiveState.liveBox.value = null
}
fun pauseTracking() {
    pauseTrackFlag.set(true)
    TrackingLiveState.paused.value = true
    CoreEnv.appContext?.let { TrackingService.progress(it, -1f, paused = true) }
}
fun resumeTracking() {
    pauseTrackFlag.set(false)
    TrackingLiveState.paused.value = false
    CoreEnv.appContext?.let { TrackingService.progress(it, -1f, paused = false) }
}
fun cancelStabilize() { cancelStabilizeFlag.set(true) }
fun cancelReframe() { cancelReframeFlag.set(true); ReframeLiveState.trackingClipId = null }
fun cancelIsolateVoice() { cancelIsolateFlag.set(true) }

internal object ProcessingTools {
    fun cancelBackground() { cancelBgFlag.set(true) }
    fun cancelSmartStrokes() { cancelStrokeFlag.set(true) }

    fun runClipEffectJob(
        session: MobileSession,
        clipId: String,
        extraKey: String,
        flag: AtomicBoolean,
        payload: Any?,
        effectPatchId: String? = null,
        effectParams: JSONObject = JSONObject(),
        on: Boolean = true,
        listener: SpeechListener,
    ) {
        flag.set(false)
        thread(name = "capcraft-tool", isDaemon = true) {
            try {
                for (step in 1..5) {
                    if (flag.get()) {
                        listener.onFailed("Cancelled")
                        return@thread
                    }
                    listener.onProgress(step / 6f, "work")
                    Thread.sleep(60)
                }
                val batch = JSONArray()
                val ex = session.extraJson(extraKey) ?: JSONObject()
                if (payload == null || !on) ex.remove(clipId) else ex.put(clipId, payload)
                batch.put(JSONObject().put("op", "setTimelineExtra").put("key", extraKey).put("value", if (ex.length() == 0) JSONObject.NULL else ex))
                if (effectPatchId != null) {
                    val clipJson = session.clipJson(clipId)
                    val chain = clipJson?.optJSONArray("videoEffects") ?: JSONArray()
                    val next = JSONArray()
                    for (i in 0 until chain.length()) {
                        val item = chain.getJSONObject(i)
                        if (item.optString("id") != effectPatchId) next.put(item)
                    }
                    if (on) next.put(JSONObject().put("id", effectPatchId).put("params", effectParams))
                    batch.put(JSONObject().put("op", "updateClip").put("clipId", clipId).put("patch", JSONObject().put("videoEffects", next)))
                }
                val view = session.applyBatch(batch.toString())
                listener.onProgress(1f, "work")
                listener.onDone(view)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Operation failed")
            }
        }
    }

    fun stabilize(session: MobileSession, clipId: String, level: UInt, listener: SpeechListener) {
        val existingMode = session.clipJson(clipId)?.optJSONObject("stabilize")?.optString("mode")?.ifEmpty { "crop" } ?: "crop"
        stabilizeWithMode(session, clipId, level.toInt(), existingMode, listener)
    }

    fun stabilizeWithMode(session: MobileSession, clipId: String, level: Int, mode: String, listener: SpeechListener) {
        val lvl = level.coerceIn(0, 3)
        cancelStabilizeFlag.set(false)
        thread(name = "capcraft-stabilize", isDaemon = true) {
            try {
                if (lvl == 0) {
                    val view = session.applyBatch(
                        JSONArray()
                            .put(JSONObject().put("op", "updateClip").put("clipId", clipId).put("patch", JSONObject().put("stabilize", JSONObject.NULL)))
                            .toString(),
                    )
                    listener.onProgress(1f, "work")
                    listener.onDone(view)
                    return@thread
                }
                val clip = session.clipJson(clipId) ?: throw MobileException.Failed("Clip not found")
                val state = session.internalState()
                val media = state.findMedia(clip.optString("mediaId")) ?: throw MobileException.Failed("Media not found")
                val path = media.optString("path")
                if (path.isBlank() || !File(path).isFile) throw MobileException.Failed("Video file missing")
                val kind = state.clipKindOf(clip)
                if (kind != "video") throw MobileException.Failed("Stabilize is only for video clips")
                val mediaDur = media.optDouble("duration", 0.0)

                val stabObj = AnalysisEngine.analyzeStabilization(
                    projectFolder = state.folder,
                    clip = clip,
                    mediaPath = path,
                    mediaDurSec = mediaDur,
                    level = lvl,
                    mode = mode.ifEmpty { "crop" },
                    cancelFlag = cancelStabilizeFlag,
                ) { p ->
                    listener.onProgress(p, "work")
                }

                val view = session.applyBatch(
                    JSONArray()
                        .put(JSONObject().put("op", "updateClip").put("clipId", clipId).put("patch", JSONObject().put("stabilize", stabObj)))
                        .toString(),
                )
                listener.onProgress(1f, "work")
                listener.onDone(view)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Stabilize failed")
            }
        }
    }

    fun isolateVoice(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        runClipEffectJob(session, clipId, "capcraftIsolated", cancelIsolateFlag, on, "concat.denoise", JSONObject().put("amount", 85.0), on, listener)
    }

    fun enhance(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        cancelEnhanceFlag.set(false)
        thread(name = "capcraft-enhance", isDaemon = true) {
            try {
                for (s in 1..4) {
                    if (cancelEnhanceFlag.get()) { listener.onFailed("Cancelled"); return@thread }
                    listener.onProgress(s / 5f, "work")
                    Thread.sleep(50)
                }
                val view = session.apply(JSONObject().put("op", "setClipEnhanced").put("clipId", clipId).put("enhanced", on).toString(), null)
                listener.onProgress(1f, "work")
                listener.onDone(view)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Enhance failed")
            }
        }
    }

    fun bodyEffect(session: MobileSession, clipId: String, kind: String, listener: SpeechListener) {
        val flag = AtomicBoolean(false)
        runClipEffectJob(
            session, clipId, "capcraftBody", flag,
            kind.takeIf { it.isNotEmpty() },
            effectPatchId = "capcraft.glow",
            effectParams = JSONObject().put("amount", 60.0),
            on = kind.isNotEmpty(),
            listener = listener,
        )
    }

    fun autoReframe(session: MobileSession, clipId: String, listener: SpeechListener) {
        reframeTrack(
            session = session,
            clipId = clipId,
            segId = null,
            direction = "whole",
            listener = listener,
            presetWholeFrame = true,
        )
    }

    fun reframeTrack(
        session: MobileSession,
        clipId: String,
        segId: String? = null,
        direction: String = "whole",
        listener: SpeechListener,
        presetWholeFrame: Boolean = false,
    ) {
        cancelReframeFlag.set(false)
        thread(name = "capcraft-reframe", isDaemon = true) {
            try {
                val clip = session.clipJson(clipId) ?: throw MobileException.Failed("Clip not found")
                val state = session.internalState()
                val media = state.findMedia(clip.optString("mediaId")) ?: throw MobileException.Failed("Media not found")
                val path = media.optString("path")
                if (path.isBlank() || !File(path).isFile) throw MobileException.Failed("Video file missing")
                val kind = state.clipKindOf(clip)
                if (kind != "video") throw MobileException.Failed("Reframe tracking is only for video clips")
                val mediaDur = media.optDouble("duration", 0.0)

                val existingCfg = ReframeClipConfig.fromClip(clip)
                val cfg = if (presetWholeFrame && clip.optJSONObject("reframe") == null) {
                    ReframeClipConfig(
                        enabled = true,
                        activeSegmentId = "rseg_1",
                        segments = listOf(
                            ReframeSegmentConfig(
                                id = "rseg_1",
                                trackerType = "frame",
                                maskMode = "background",
                                motionModel = "similarity",
                                refUs = ClipTiming.sourceTimeUs(clip, 0.0, mediaDur),
                            ),
                        ),
                    )
                } else {
                    existingCfg
                }

                val targetId = segId ?: cfg.activeSegmentId
                val segIdx = cfg.segments.indexOfFirst { it.id == targetId }.let { if (it >= 0) it else 0 }
                val seg = cfg.segments[segIdx]

                val (updatedSeg, _) = ReframeEngine.analyzeSegment(
                    projectFolder = state.folder,
                    clip = clip,
                    mediaPath = ProxyManager.resolveAnalysisPath(state.folder, path),
                    mediaDurSec = mediaDur,
                    seg = seg,
                    direction = direction,
                    cancelFlag = cancelReframeFlag,
                ) { p -> listener.onProgress(p, "work") }

                if (cancelReframeFlag.get()) {
                    listener.onFailed("Cancelled")
                    return@thread
                }

                val newSegs = if (direction == "whole") {
                    listOf(updatedSeg)
                } else {
                    cfg.segments.toMutableList().apply { set(segIdx, updatedSeg) }
                }
                val newCfg = cfg.copy(enabled = true, activeSegmentId = updatedSeg.id, segments = newSegs)

                val view = session.withState { st ->
                    val before = st.snapshot()
                    val realClip = st.findClip(clipId) ?: throw MobileException.Failed("Clip not found")
                    realClip.put("reframe", newCfg.toJson())
                    st.recordUndo("Reframe track", null, before)
                    st.toView()
                }
                listener.onProgress(1f, "work")
                listener.onDone(view)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Reframe failed")
            }
        }
    }

    fun reframeSplitSegment(session: MobileSession, clipId: String, frac: Float): TimelineView {
        val f = frac.coerceIn(0.03f, 0.97f)
        return session.withState { st ->
            val clip = st.findClip(clipId) ?: return@withState st.toView()
            val cfg = ReframeClipConfig.fromClip(clip)
            val seg = cfg.segmentForFrac(f)
            if (f <= seg.startFrac + 0.02f || f >= seg.endFrac - 0.02f) {
                return@withState st.toView()
            }
            val before = st.snapshot()
            val media = st.findMedia(clip.optString("mediaId"))
            val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
            val clipDur = clip.optDouble("duration", 1.0).coerceAtLeast(0.05)
            val splitUs = ClipTiming.sourceTimeUs(clip, clipDur * f, mediaDur)
            val newId = "rseg_${System.currentTimeMillis() % 100_000L}"
            val left = seg.copy(endFrac = f)
            val right = seg.copy(
                id = newId,
                startFrac = f,
                refUs = splitUs,
                sidecar = "",
                sig = "",
                autoZoomPct = 100f,
                minQuality = 1f,
                lostCount = 0,
                lastError = "",
            )
            val nextSegs = cfg.segments.flatMap { if (it.id == seg.id) listOf(left, right) else listOf(it) }
            val nextCfg = cfg.copy(enabled = true, activeSegmentId = right.id, segments = nextSegs)
            clip.put("reframe", nextCfg.toJson())
            st.recordUndo("Split Reframe", null, before)
            st.toView()
        }
    }

    fun reframeDeleteSegment(session: MobileSession, clipId: String, segId: String): TimelineView {
        return session.withState { st ->
            val clip = st.findClip(clipId) ?: return@withState st.toView()
            val cfg = ReframeClipConfig.fromClip(clip)
            val target = cfg.segments.firstOrNull { it.id == segId } ?: return@withState st.toView()
            val before = st.snapshot()
            if (target.sidecar.isNotEmpty()) {
                runCatching { File(AnalysisEngine.analysisDir(st.folder), target.sidecar).delete() }
            }
            val rem = cfg.segments.filter { it.id != segId }
            if (rem.isEmpty()) {
                clip.remove("reframe")
            } else {
                val sorted = rem.sortedBy { it.startFrac }
                val merged = sorted.mapIndexed { idx, s ->
                    val ns = if (idx == 0) 0f else sorted[idx - 1].endFrac
                    val ne = if (idx == sorted.lastIndex) 1f else s.endFrac
                    s.copy(startFrac = ns, endFrac = ne)
                }
                clip.put("reframe", cfg.copy(activeSegmentId = merged.first().id, segments = merged).toJson())
            }
            st.recordUndo("Delete Reframe", null, before)
            st.toView()
        }
    }

    fun reframeClear(session: MobileSession, clipId: String): TimelineView {
        return session.withState { st ->
            val clip = st.findClip(clipId) ?: return@withState st.toView()
            if (clip.optJSONObject("reframe") == null) return@withState st.toView()
            val before = st.snapshot()
            val cfg = ReframeClipConfig.fromClip(clip)
            cfg.segments.forEach { seg ->
                if (seg.sidecar.isNotEmpty()) {
                    runCatching { File(AnalysisEngine.analysisDir(st.folder), seg.sidecar).delete() }
                }
            }
            clip.remove("reframe")
            st.recordUndo("Clear Reframe", null, before)
            st.toView()
        }
    }

    fun removeFlicker(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        runClipEffectJob(session, clipId, "capcraftDeflickered", cancelDeflickerFlag, on, on = on, listener = listener)
    }

    fun smoothSlowMotion(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        runClipEffectJob(session, clipId, "capcraftSmoothed", cancelSlowMoFlag, on, on = on, listener = listener)
    }

    fun motionBlur(session: MobileSession, clipId: String, blur: UInt, blend: UInt, direction: UInt, times: UInt, listener: SpeechListener) {
        val b = blur.toInt()
        val m = blend.toInt()
        val key = session.clipMediaPath(clipId).ifEmpty { clipId }
        val payload = if (b > 0 && m > 0) {
            JSONObject()
                .put("blur", b)
                .put("blend", m)
                .put("direction", direction.toInt())
                .put("times", times.toInt())
        } else null
        runClipEffectJob(session, key, "capcraftBlurred", cancelMotionBlurFlag, payload, on = payload != null, listener = listener)
    }

    fun removeBackground(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        runClipEffectJob(
            session, clipId, "capcraftCutoutBg", cancelBgFlag, on,
            effectPatchId = "capcraft.chroma",
            effectParams = JSONObject().put("similarity", 32.0).put("softness", 12.0).put("color", 0x1A6E35),
            on = on,
            listener = listener,
        )
    }

    fun readSmartStrokes(session: MobileSession, clipId: String, listener: SpeechListener) {
        runClipEffectJob(session, clipId, "capcraftSmartStrokes", cancelStrokeFlag, true, on = true, listener = listener)
    }

    fun track(session: MobileSession, followerId: String, x: Double, y: Double, listener: TrackListener) {
        trackObject(
            session = session,
            followerId = followerId,
            boxCx = x,
            boxCy = y,
            boxW = 0.22,
            boxH = 0.16,
            anchorUs = PlaybackEngine.posUs.get(),
            followTransform = true,
            smoothness = 0.35,
            lostBehavior = "hold",
            listener = listener,
        )
    }

    fun trackObject(
        session: MobileSession,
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
    ) = trackObjectAdvanced(
        session = session,
        followerId = followerId,
        boxCx = boxCx,
        boxCy = boxCy,
        boxW = boxW,
        boxH = boxH,
        anchorUs = anchorUs,
        mode = if (followTransform) TrackModes.POS_SCALE_ROT else TrackModes.POS,
        anchorQuad = null,
        followScale = followTransform,
        followRot = followTransform,
        axisLock = "none",
        lockObject = false,
        smoothness = smoothness,
        lostBehavior = lostBehavior,
        retrackFromFrac = null,
        listener = listener,
    )

    fun trackObjectAdvanced(
        session: MobileSession,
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
    ) {
        cancelTrackFlag.set(false)
        pauseTrackFlag.set(false)
        TrackingLiveState.active.value = true
        TrackingLiveState.paused.value = false
        TrackingLiveState.liveBox.value = null
        val appCtx = CoreEnv.appContext
        appCtx?.let { TrackingService.start(it) }

        thread(name = "capcraft-track", isDaemon = true) {
            var finishMsg: String? = null
            try {
                val state = session.internalState()
                val follower = session.clipJson(followerId) ?: throw MobileException.Failed("Clip not found")
                val fStart = follower.optDouble("start", 0.0)
                val fDur = follower.optDouble("duration", 1.0).coerceAtLeast(0.1)
                val anchorSec = usToSec(anchorUs).coerceIn(fStart, fStart + fDur)
                val anchorFrac = ((anchorSec - fStart) / fDur).coerceIn(0.0, 1.0)

                val tracks = state.tracks()
                val clips = state.clips()
                val trackRoles = mutableMapOf<String, RowKind>()
                for (i in 0 until tracks.length()) {
                    val tr = tracks.optJSONObject(i) ?: continue
                    trackRoles[tr.optString("id")] = state.rowKindOf(tr)
                }

                // Choose underlying video clip covering anchorSec (or follower itself if Lock object on visual clip)
                var targetClip: JSONObject? = null
                var fallbackMain: JSONObject? = null
                for (i in 0 until clips.length()) {
                    val c = clips.optJSONObject(i) ?: continue
                    val id = c.optString("id")
                    if (id == followerId) continue
                    val rk = trackRoles[c.optString("trackId")] ?: continue
                    if (rk != RowKind.MAIN && rk != RowKind.OVERLAY) continue
                    val s = c.optDouble("start", 0.0)
                    val e = s + c.optDouble("duration", 0.0)
                    if (anchorSec in s..e && state.clipKindOf(c) in setOf("video", "image")) {
                        if (rk == RowKind.MAIN && targetClip == null) targetClip = c
                    }
                    if (rk == RowKind.MAIN && s < fStart + fDur && e > fStart && fallbackMain == null) {
                        fallbackMain = c
                    }
                }
                val followerKind = state.clipKindOf(follower)
                val chosenTarget = if (lockObject && followerKind in setOf("video", "image")) {
                    follower
                } else {
                    targetClip ?: fallbackMain ?: if (followerKind in setOf("video", "image")) follower else null
                } ?: throw MobileException.Failed("Place the clip over a video to track.")

                val existingTf = follower.optJSONObject("trackFollow")
                val trackId = existingTf?.optString("trackId")?.ifEmpty { null } ?: state.nextId("trk_")
                val res = AnalysisEngine.trackObject(
                    state = state,
                    targetClip = chosenTarget,
                    anchorTimelineUs = secToUs(anchorSec),
                    spanStartSec = fStart,
                    spanDurSec = fDur,
                    boxCx = boxCx,
                    boxCy = boxCy,
                    boxW = boxW,
                    boxH = boxH,
                    trackId = trackId,
                    cancelFlag = cancelTrackFlag,
                    mode = mode,
                    anchorQuad = anchorQuad,
                    pauseFlag = pauseTrackFlag,
                    retrackFromFrac = retrackFromFrac,
                    onLiveBox = { box -> TrackingLiveState.liveBox.value = box },
                ) { p ->
                    appCtx?.let { TrackingService.progress(it, p, pauseTrackFlag.get()) }
                    listener.onProgress(p)
                }

                // Preserve follower's existing visual offset relative to the tracked box at anchorFrac
                val curEval = TimelineState.evalClipTransform(state, follower, anchorFrac)
                val quadArr = anchorQuad?.takeIf { it.size >= 8 }?.let { q ->
                    JSONArray().apply { for (k in 0 until 8) put(q[k].toDouble()) }
                }
                val trackFollow = JSONObject()
                    .put("trackId", trackId)
                    .put("sidecar", "track-$trackId.bin")
                    .put("targetClipId", chosenTarget.optString("id"))
                    .put("mode", mode)
                    .put("anchorUs", secToUs(anchorSec))
                    .put("anchorCx", boxCx)
                    .put("anchorCy", boxCy)
                    .put("boxW", boxW)
                    .put("boxH", boxH)
                    .put("anchorOx", curEval.ox)
                    .put("anchorOy", curEval.oy)
                    .put("anchorScale", curEval.scale)
                    .put("anchorRot", curEval.rotation)
                    .put("followTransform", followScale || followRot)
                    .put("followScale", followScale)
                    .put("followRot", followRot)
                    .put("axisLock", axisLock)
                    .put("lockObject", lockObject)
                    .put("smoothness", smoothness.coerceIn(0.0, 1.0))
                    .put("lostBehavior", lostBehavior)
                    .put("lostAtFrac", res.lostAtFrac.toDouble())
                    .put("minConfidence", res.minConfidence.toDouble())
                    .put("corrections", existingTf?.optJSONArray("corrections") ?: JSONArray())
                if (quadArr != null) trackFollow.put("anchorQuad", quadArr)

                val tracksExtra = session.extraJson("capcraftTracks") ?: JSONObject()
                tracksExtra.put(
                    trackId,
                    JSONObject()
                        .put("id", trackId)
                        .put("label", "Track ${tracksExtra.length() + 1}")
                        .put("sidecar", "track-$trackId.bin")
                        .put("mode", mode)
                        .put("followerId", followerId)
                        .put("startSec", fStart)
                        .put("durSec", fDur)
                        .put("anchorCx", boxCx)
                        .put("anchorCy", boxCy)
                        .put("boxW", boxW)
                        .put("boxH", boxH)
                        .put("lostAtFrac", res.lostAtFrac.toDouble()),
                )

                val batch = JSONArray()
                    .put(JSONObject().put("op", "updateClip").put("clipId", followerId).put("patch", JSONObject().put("trackFollow", trackFollow)))
                    .put(JSONObject().put("op", "setTimelineExtra").put("key", "capcraftTracks").put("value", tracksExtra))
                val view = session.applyBatch(batch.toString())
                finishMsg = "Tracking complete"
                listener.onDone(view)
            } catch (t: Throwable) {
                finishMsg = if (cancelTrackFlag.get()) null else "Tracking stopped"
                listener.onFailed(t.message ?: "Tracking failed")
            } finally {
                TrackingLiveState.active.value = false
                TrackingLiveState.paused.value = false
                TrackingLiveState.liveBox.value = null
                pauseTrackFlag.set(false)
                appCtx?.let { TrackingService.finish(it, finishMsg) }
            }
        }
    }

    fun cameraTrack(session: MobileSession, clipId: String, x: Double, y: Double, zoom: Double, listener: TrackListener) {
        cameraTrackAt(session, clipId, x, y, 0.20, 0.16, PlaybackEngine.posUs.get(), zoom, listener)
    }

    fun cameraTrackAt(
        session: MobileSession,
        clipId: String,
        x: Double,
        y: Double,
        boxW: Double,
        boxH: Double,
        anchorUs: Long,
        zoom: Double,
        listener: TrackListener,
    ) {
        cancelTrackFlag.set(false)
        thread(name = "capcraft-camtrack", isDaemon = true) {
            try {
                val state = session.internalState()
                val clip = session.clipJson(clipId) ?: throw MobileException.Failed("Clip not found")
                val cStart = clip.optDouble("start", 0.0)
                val cDur = clip.optDouble("duration", 1.0).coerceAtLeast(0.1)
                val trackId = "cam_${clipId}"
                AnalysisEngine.trackObject(
                    state = state,
                    targetClip = clip,
                    anchorTimelineUs = anchorUs,
                    spanStartSec = cStart,
                    spanDurSec = cDur,
                    boxCx = x,
                    boxCy = y,
                    boxW = boxW,
                    boxH = boxH,
                    trackId = trackId,
                    cancelFlag = cancelTrackFlag,
                ) { p -> listener.onProgress(p * 0.95f) }

                val data = AnalysisEngine.loadTrack(state.folder, "track-$trackId.bin")
                    ?: throw MobileException.Failed("Camera tracking produced no track")
                val z = zoom.coerceIn(1.05, 3.0)
                val maxPan = (z - 1.0) * 0.5
                val batch = JSONArray()
                batch.put(JSONObject().put("op", "clearClipKeys").put("clipId", clipId).put("property", "offsetX"))
                batch.put(JSONObject().put("op", "clearClipKeys").put("clipId", clipId).put("property", "offsetY"))
                batch.put(JSONObject().put("op", "clearClipKeys").put("clipId", clipId).put("property", "scale"))

                val knots = 14
                for (i in 0..knots) {
                    val at = i.toDouble() / knots
                    val ev = data.evaluate(at.toFloat(), 0.55f)
                    val ox = (-(ev.cx - 0.5) * z).coerceIn(-maxPan, maxPan)
                    val oy = (-(ev.cy - 0.5) * z).coerceIn(-maxPan, maxPan)
                    batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "scale").put("at", at).put("value", z))
                    batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "offsetX").put("at", at).put("value", ox))
                    batch.put(JSONObject().put("op", "setClipKey").put("clipId", clipId).put("property", "offsetY").put("at", at).put("value", oy))
                }
                listener.onProgress(1f)
                listener.onDone(session.applyBatch(batch.toString()))
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Camera tracking failed")
            }
        }
    }

    fun matchLoudness(session: MobileSession, clipId: String, on: Boolean): TimelineView {
        val batch = JSONArray()
        val view = session.view()
        for (r in view.rows) {
            for (c in r.clips) {
                if (!c.audible) continue
                val j = JSONObject(c.json)
                val old = j.optJSONArray("filters") ?: JSONArray()
                val next = JSONArray()
                for (i in 0 until old.length()) {
                    val f = old.getJSONObject(i)
                    if (f.optString("id") != "concat.loudness") next.put(f)
                }
                if (on) next.put(JSONObject().put("id", "concat.loudness").put("params", JSONObject().put("target", -14.0)))
                batch.put(JSONObject().put("op", "updateClip").put("clipId", c.id).put("patch", JSONObject().put("filters", next)))
            }
        }
        return if (batch.length() > 0) session.applyBatch(batch.toString()) else view
    }

    fun removePauses(session: MobileSession, shortestUs: Long, lines: List<TranscriptLine>): PausesRemoved {
        val sorted = lines.sortedBy { it.startUs }
        val updated = mutableListOf<TranscriptLine>()
        var shift = 0L
        var prevEnd = 0L
        val cuts = mutableListOf<Pair<Long, Long>>()
        for (l in sorted) {
            val gap = l.startUs - prevEnd
            if (prevEnd > 0 && gap > shortestUs) {
                val trim = gap - 150_000L
                if (trim > 50_000L) {
                    cuts.add((prevEnd - shift) to (prevEnd - shift + trim))
                    shift += trim
                }
            }
            updated.add(TranscriptLine(l.startUs - shift, l.endUs - shift, l.text))
            prevEnd = l.endUs
        }
        for ((s, e) in cuts.reversed()) {
            runCatching { session.cutRange(s, e) }
        }
        return PausesRemoved(session.view(), updated)
    }

    fun importCaptions(session: MobileSession, text: String): TimelineView {
        val cues = SrtVttCodec.parseSrtOrVtt(text)
        if (cues.isEmpty()) throw MobileException.Failed("There are no captions in that file.")
        return session.applyGeneratedCaptions(
            cues = cues,
            styleJson = JSONObject().put("fontSize", 44),
            sourceId = "imported",
            replace = false,
            undoLabel = "Import captions",
        )
    }

    fun captionsSrt(session: MobileSession): String {
        val cues = session.captionCuesSnapshot()
        return SrtVttCodec.formatSrt(cues)
    }

    fun captionsVtt(session: MobileSession): String {
        val cues = session.captionCuesSnapshot()
        return SrtVttCodec.formatVtt(cues)
    }
}
