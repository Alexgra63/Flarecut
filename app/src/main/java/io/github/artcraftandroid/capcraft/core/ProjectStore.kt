package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal object ProjectStore {
    const val MANIFEST = "concat.json"
    const val COVER = "cover.jpg"
    private const val TRASHED_AT = "trashed-at"
    private const val TRASH_DAYS = 30L

    fun isProject(dir: File): Boolean = dir.isDirectory && File(dir, MANIFEST).isFile

    fun readDocument(folder: File): JSONObject? {
        val f = File(folder, MANIFEST)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    fun saveDocument(folder: File, doc: JSONObject) {
        folder.mkdirs()
        val tmp = File(folder, "$MANIFEST.tmp")
        val target = File(folder, MANIFEST)
        tmp.writeText(doc.toString(2))
        if (!tmp.renameTo(target)) {
            target.writeText(doc.toString(2))
            tmp.delete()
        }
    }

    fun createEmptyDocument(name: String, width: Int, height: Int, fps: Int): JSONObject {
        val w = even(width)
        val h = even(height)
        val rate = fps.coerceAtLeast(1)
        val tlId = "t1"
        val mainTrackId = "tr_main"
        val fallbackName = "Flarecut_" + java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date()) + "_1"
        return JSONObject()
            .put("version", 1)
            .put("name", name.trim().ifEmpty { fallbackName })
            .put("activeTimelineId", tlId)
            .put("media", JSONArray())
            .put(
                "timelines",
                JSONArray().put(
                    JSONObject()
                        .put("id", tlId)
                        .put("name", "Main")
                        .put(
                            "video",
                            JSONObject()
                                .put("width", w)
                                .put("height", h)
                                .put("fpsNum", rate)
                                .put("fpsDen", 1),
                        )
                        .put(
                            "tracks",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", mainTrackId)
                                    .put("kind", "video")
                                    .put("role", "main")
                                    .put("muted", false)
                                    .put("visible", true),
                            ),
                        )
                        .put("clips", JSONArray())
                        .put("extra", JSONObject()),
                ),
            )
    }

    fun activeTimeline(doc: JSONObject): JSONObject {
        val timelines = doc.optJSONArray("timelines") ?: JSONArray().also { doc.put("timelines", it) }
        val activeId = doc.optString("activeTimelineId")
        for (i in 0 until timelines.length()) {
            val tl = timelines.optJSONObject(i) ?: continue
            if (tl.optString("id") == activeId) return tl
        }
        if (timelines.length() > 0) return timelines.getJSONObject(0)
        val created = createEmptyDocument(doc.optString("name"), 1080, 1920, 30)
            .getJSONArray("timelines").getJSONObject(0)
        timelines.put(created)
        doc.put("activeTimelineId", created.optString("id"))
        return created
    }

    fun summary(folder: File): ProjectSummary {
        val doc = readDocument(folder) ?: throw MobileException.Failed("${folder.absolutePath} holds no project")
        val tl = activeTimeline(doc)
        val video = tl.optJSONObject("video") ?: JSONObject()
        val width = video.optInt("width", 1080).coerceAtLeast(2).toUInt()
        val height = video.optInt("height", 1920).coerceAtLeast(2).toUInt()
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        var maxEndSec = 0.0
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val end = c.optDouble("start", 0.0) + c.optDouble("duration", 0.0)
            if (end > maxEndSec) maxEndSec = end
        }
        val manifest = File(folder, MANIFEST)
        val cover = File(folder, COVER)
        return ProjectSummary(
            path = folder.absolutePath,
            name = doc.optString("name"),
            width = width,
            height = height,
            durationUs = secToUs(maxEndSec),
            modifiedMs = manifest.lastModified(),
            sizeBytes = folderSize(folder),
            cover = cover.takeIf { it.isFile }?.absolutePath,
        )
    }

    fun insideLibrary(path: String): File {
        val root = CoreEnv.projectsDir.canonicalFile
        val folder = File(path).canonicalFile
        if (folder.parentFile == root && isProject(folder)) return folder
        throw MobileException.Failed("That is not a project.")
    }

    fun insideTrash(path: String): File {
        val root = CoreEnv.trashDir.canonicalFile
        val folder = File(path).canonicalFile
        if (folder.parentFile == root && isProject(folder)) return folder
        throw MobileException.Failed("That is not a trashed project.")
    }

    fun freshFolder(root: File): File {
        val now = System.currentTimeMillis()
        for (i in 0..999) {
            val dir = File(root, "p${now + i}")
            if (!dir.exists() && dir.mkdirs()) return dir
        }
        return File(root, "p${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
    }

    fun freePlace(under: File, name: String): File {
        var f = File(under, name)
        var n = 2
        while (f.exists()) {
            f = File(under, "$name-$n")
            n++
        }
        return f
    }

    fun folderSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.listFiles()?.forEach { f ->
            total += if (f.isDirectory) folderSize(f) else f.length()
        }
        return total
    }

    fun copyTree(from: File, to: File, skipCache: Boolean) {
        to.mkdirs()
        from.listFiles()?.forEach { src ->
            if (skipCache && src.name == "cache") return@forEach
            val dst = File(to, src.name)
            if (src.isDirectory) copyTree(src, dst, false) else src.copyTo(dst, overwrite = true)
        }
    }

    fun repointPaths(value: Any?, oldPrefix: String, newPrefix: String): Any? = when (value) {
        is JSONObject -> {
            val keys = value.keys().asSequence().toList()
            for (k in keys) value.put(k, repointPaths(value.opt(k), oldPrefix, newPrefix))
            value
        }
        is JSONArray -> {
            for (i in 0 until value.length()) value.put(i, repointPaths(value.opt(i), oldPrefix, newPrefix))
            value
        }
        is String -> if (value.startsWith(oldPrefix)) newPrefix + value.removePrefix(oldPrefix) else value
        else -> value
    }

    fun cleanupOldTrash() {
        val oldest = System.currentTimeMillis() - TRASH_DAYS * 24L * 3600L * 1000L
        CoreEnv.trashDir.listFiles()?.forEach { folder ->
            if (!isProject(folder)) return@forEach
            val at = runCatching { File(folder, TRASHED_AT).readText().trim().toLong() }.getOrDefault(System.currentTimeMillis())
            if (at < oldest) folder.deleteRecursively()
        }
    }
}

fun listProjects(): List<ProjectSummary> {
    val root = CoreEnv.projectsDir
    return root.listFiles()
        .orEmpty()
        .filter { ProjectStore.isProject(it) }
        .mapNotNull { runCatching { ProjectStore.summary(it) }.getOrNull() }
        .sortedByDescending { it.modifiedMs }
}

fun projectSummary(path: String): ProjectSummary = ProjectStore.summary(File(path))

fun createProject(name: String, width: UInt, height: UInt, fps: UInt): ProjectSummary {
    val folder = ProjectStore.freshFolder(CoreEnv.projectsDir)
    File(folder, "media").mkdirs()
    val doc = ProjectStore.createEmptyDocument(name, width.toInt(), height.toInt(), fps.toInt())
    ProjectStore.saveDocument(folder, doc)
    return ProjectStore.summary(folder)
}

fun renameProject(path: String, name: String): ProjectSummary {
    val folder = ProjectStore.insideLibrary(path)
    val clean = name.trim()
    if (clean.isEmpty()) throw MobileException.Failed("A project needs a name.")
    val doc = ProjectStore.readDocument(folder) ?: throw MobileException.Failed("That project has no document.")
    doc.put("name", clean)
    ProjectStore.saveDocument(folder, doc)
    return ProjectStore.summary(folder)
}

fun duplicateProject(path: String, name: String): ProjectSummary {
    val from = ProjectStore.insideLibrary(path)
    val to = ProjectStore.freshFolder(CoreEnv.projectsDir)
    ProjectStore.copyTree(from, to, skipCache = true)
    val keptPrefixes = listOf("reverse-", "enhance-", "stabilize-")
    val fromCache = File(from, "cache")
    val toCache = File(to, "cache")
    fromCache.listFiles()?.forEach { f ->
        if (f.isFile && keptPrefixes.any { f.name.startsWith(it) } && !f.name.contains(".part.")) {
            toCache.mkdirs()
            f.copyTo(File(toCache, f.name), overwrite = true)
        }
    }
    ProjectStore.readDocument(to)?.let { doc ->
        ProjectStore.repointPaths(doc, from.absolutePath, to.absolutePath)
        doc.put("name", name.trim().ifEmpty { "Copy" })
        ProjectStore.saveDocument(to, doc)
    }
    return ProjectStore.summary(to)
}

fun deleteProject(path: String) {
    val folder = runCatching { ProjectStore.insideLibrary(path) }.getOrElse { ProjectStore.insideTrash(path) }
    if (!folder.deleteRecursively()) throw MobileException.Failed("Could not delete the project.")
}

fun trashProject(path: String) {
    val folder = ProjectStore.insideLibrary(path)
    val place = ProjectStore.freePlace(CoreEnv.trashDir, folder.name)
    if (!folder.renameTo(place)) {
        ProjectStore.copyTree(folder, place, skipCache = false)
        folder.deleteRecursively()
    }
    File(place, "trashed-at").writeText(System.currentTimeMillis().toString())
}

fun listTrash(): List<ProjectSummary> {
    ProjectStore.cleanupOldTrash()
    return CoreEnv.trashDir.listFiles()
        .orEmpty()
        .filter { ProjectStore.isProject(it) }
        .mapNotNull { folder ->
            val at = runCatching { File(folder, "trashed-at").readText().trim().toLong() }.getOrDefault(0L)
            runCatching { at to ProjectStore.summary(folder) }.getOrNull()
        }
        .sortedByDescending { it.first }
        .map { it.second }
}

fun restoreProject(path: String): ProjectSummary {
    val folder = ProjectStore.insideTrash(path)
    val place = ProjectStore.freePlace(CoreEnv.projectsDir, folder.name)
    if (!folder.renameTo(place)) {
        ProjectStore.copyTree(folder, place, skipCache = false)
        folder.deleteRecursively()
    }
    File(place, "trashed-at").delete()
    return ProjectStore.summary(place)
}

fun mediaFolder(path: String): String {
    val dir = File(path, "media").apply { mkdirs() }
    return dir.absolutePath
}

internal fun even(v: Int): Int = ((v.coerceAtLeast(2)) / 2) * 2
internal fun secToUs(s: Double): Long = Math.round(s * 1_000_000.0)
internal fun usToSec(us: Long): Double = us / 1_000_000.0
internal fun storeEntropy(): ByteArray = ByteArray(8) { i -> (((i * 73 + 0x19) xor 0x67) and 0xFF).toByte() }

