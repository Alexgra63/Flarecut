package io.github.artcraftandroid.capcraft.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import io.github.artcraftandroid.capcraft.core.MobileSession
import io.github.artcraftandroid.capcraft.core.PreviewTier
import io.github.artcraftandroid.capcraft.core.RowKind
import io.github.artcraftandroid.capcraft.core.TimelineState
import io.github.artcraftandroid.capcraft.core.TimelineView
import io.github.artcraftandroid.capcraft.core.secToUs
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class SeekMode { SCRUB, EXACT }

enum class PipelineMode(val id: String, val label: String, val shortLabel: String) {
    AUTO("auto", "Auto (Self-tested)", "Auto"),
    P1_EXO_HW("p1_hw", "P1: ExoPlayer HW -> GLES2", "P1-GL-HW"),
    P2_EXO_SW("p2_sw", "P2: ExoPlayer SW -> GLES2", "P2-GL-SW"),
    P3_MMR_CANVAS("p3_mmr", "P3: MMR -> Canvas (Compat)", "P3-MMR");

    companion object {
        fun fromId(id: String?): PipelineMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

data class ConformStatus(
    val active: Boolean = false,
    val progress: Float = 0f,
    val clipId: String = "",
    val label: String = "",
)

data class PreviewState(
    val playing: Boolean = false,
    val firstFrameReady: Boolean = false,
    val buffering: Boolean = false,
    val activePipeline: PipelineMode = PipelineMode.P1_EXO_HW,
    val pipelineOverride: PipelineMode = PipelineMode.AUTO,
    val compatibilityMode: Boolean = false,
    val activeDecoder: String = "-",
    val notice: String? = null,
    val conformStatus: ConformStatus = ConformStatus(),
    val error: String? = null,
)

/**
 * Immutable timeline snapshot handed to [PreviewEngine.prepare].
 * Keeps a defensive JSON string copy so the playback thread never shares mutable state with editor commands.
 */
data class TimelineSnapshot(
    val revision: ULong,
    val folder: String,
    val width: Int,
    val height: Int,
    val fpsNum: Long,
    val fpsDen: Long,
    val durationUs: Long,
    val docJson: String,
    val useProxies: Boolean = true,
) {
    /** Builds an isolated [TimelineState] instance for read-only evaluation on the playback/render thread. */
    internal fun buildState(): TimelineState =
        TimelineState(File(folder), JSONObject(docJson)).apply { revision = this@TimelineSnapshot.revision }

    fun hasAudibleAudio(): Boolean = runCatching {
        val root = JSONObject(docJson)
        val tracks = root.optJSONArray("tracks") ?: JSONArray()
        val clips = root.optJSONArray("clips") ?: JSONArray()
        val trackKindById = HashMap<String, String>(tracks.length())
        val mutedTracks = HashSet<String>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.optJSONObject(i) ?: continue
            val id = tr.optString("id")
            trackKindById[id] = tr.optString("kind")
            if (tr.optBoolean("muted", false) || !tr.optBoolean("visible", true)) {
                mutedTracks.add(id)
            }
        }
        val mediaById = HashMap<String, JSONObject>()
        val media = root.optJSONArray("media") ?: JSONArray()
        for (i in 0 until media.length()) {
            val m = media.optJSONObject(i) ?: continue
            mediaById[m.optString("id")] = m
        }
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val tid = c.optString("trackId")
            if (tid in mutedTracks) continue
            val vol = c.optDouble("volume", 1.0)
            if (vol <= 0.01) continue
            val trKind = trackKindById[tid].orEmpty()
            val cKind = c.optString("kind")
            if (trKind.equals("audio", true) || cKind == "audio") return@runCatching true
            val mediaObj = mediaById[c.optString("mediaId")]
            val hasAudioStream = mediaObj?.optBoolean("hasAudio", cKind == "video") ?: (cKind == "video")
            if (hasAudioStream && (trKind.equals("main", true) || trKind.equals("overlay", true) || cKind == "video")) {
                return@runCatching true
            }
        }
        false
    }.getOrDefault(false)

    companion object {
        fun fromSession(session: MobileSession, useProxies: Boolean = true): TimelineSnapshot =
            session.withState { st ->
                val v = st.toView()
                TimelineSnapshot(
                    revision = st.revision,
                    folder = st.folder.absolutePath,
                    width = v.width.toInt().coerceAtLeast(16),
                    height = v.height.toInt().coerceAtLeast(16),
                    fpsNum = v.fpsNum.coerceAtLeast(1L),
                    fpsDen = v.fpsDen.coerceAtLeast(1L),
                    durationUs = v.durationUs.coerceAtLeast(0L),
                    docJson = st.snapshot(),
                    useProxies = useProxies,
                )
            }

        internal fun fromTimelineView(
            state: TimelineState,
            view: TimelineView,
            useProxies: Boolean = true,
        ): TimelineSnapshot = TimelineSnapshot(
            revision = state.revision,
            folder = state.folder.absolutePath,
            width = view.width.toInt().coerceAtLeast(16),
            height = view.height.toInt().coerceAtLeast(16),
            fpsNum = view.fpsNum.coerceAtLeast(1L),
            fpsDen = view.fpsDen.coerceAtLeast(1L),
            durationUs = view.durationUs.coerceAtLeast(0L),
            docJson = state.snapshot(),
            useProxies = useProxies,
        )

        fun computeClipRangeUs(startSec: Double, durSec: Double): Pair<Long, Long> {
            val sUs = secToUs(startSec).coerceAtLeast(0L)
            val dUs = secToUs(durSec).coerceAtLeast(1_000L)
            return sUs to (sUs + dUs)
        }
    }
}

/**
 * Single public playback contract for preview, scrubbing, cover capture, and thumbnails outside playback/.
 */
interface PreviewEngine {
    val positionUs: StateFlow<Long>
    val state: StateFlow<PreviewState>

    fun prepare(snapshot: TimelineSnapshot)
    fun play()
    fun pause()
    fun seekTo(timeUs: Long, mode: SeekMode = SeekMode.EXACT)
    fun setTier(tier: PreviewTier)
    fun setMuted(muted: Boolean)
    fun setPreviewEffect(effectId: String?)
    fun setPipelineOverride(mode: PipelineMode)

    fun attachSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int)
    fun updateSurfaceSize(width: Int, height: Int)
    fun detachSurface(surfaceTexture: SurfaceTexture? = null)

    suspend fun renderStill(timeUs: Long, width: Int, height: Int): Bitmap?
    fun captureLiveFrame(maxDim: Int = 540): Bitmap?

    fun onTrimMemory(level: Int) {}
    fun onSettingsChanged() {}

    fun release()
}

object PreviewEngineFactory {
    fun create(context: Context): PreviewEngine = DefaultPreviewEngine(context.applicationContext)
}
