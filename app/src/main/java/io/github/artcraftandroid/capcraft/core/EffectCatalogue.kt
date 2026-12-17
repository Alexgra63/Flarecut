package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import java.io.File

internal object EffectCatalogue {
    private val lock = Any()
    @Volatile private var loaded: List<PackageInfo> = emptyList()

    fun ensureLoaded(): List<PackageInfo> {
        if (loaded.isNotEmpty()) return loaded
        synchronized(lock) {
            if (loaded.isNotEmpty()) return loaded
            val ctx = CoreEnv.appContext
            val list = mutableListOf<PackageInfo>()
            if (ctx != null) {
                runCatching {
                    ctx.assets.open("effects.json").bufferedReader().use { r ->
                        val arr = JSONArray(r.readText())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val shelves = mutableListOf<String>()
                            val sa = o.optJSONArray("shelves")
                            if (sa != null) for (j in 0 until sa.length()) shelves.add(sa.optString(j))
                            val params = mutableListOf<ParamInfo>()
                            val pa = o.optJSONArray("params")
                            if (pa != null) {
                                for (j in 0 until pa.length()) {
                                    val p = pa.getJSONObject(j)
                                    params.add(
                                        ParamInfo(
                                            key = p.optString("key"),
                                            label = p.optString("label"),
                                            min = p.optDouble("min", 0.0),
                                            max = p.optDouble("max", 100.0),
                                            default = p.optDouble("default", 0.0),
                                            step = p.optDouble("step", 1.0),
                                            unit = p.optString("unit"),
                                        ),
                                    )
                                }
                            }
                            list.add(
                                PackageInfo(
                                    id = o.optString("id"),
                                    name = o.optString("name"),
                                    kind = o.optString("kind"),
                                    category = o.optString("category"),
                                    shelves = shelves,
                                    intensity = o.optString("intensity"),
                                    params = params,
                                ),
                            )
                        }
                    }
                }
            }
            if (list.none { it.id == "concat.denoise" }) {
                list.add(PackageInfo("concat.denoise", "Denoise", "audio", "Clean", emptyList(), "", emptyList()))
            }
            if (list.none { it.id == "concat.loudness" }) {
                list.add(PackageInfo("concat.loudness", "Loudness", "audio", "Clean", emptyList(), "", emptyList()))
            }
            if (list.none { it.id == "concat.enhance-voice" }) {
                list.add(PackageInfo("concat.enhance-voice", "Enhance voice", "audio", "Clean", emptyList(), "", emptyList()))
            }
            loaded = list
            return list
        }
    }

    fun customLooks(): List<PackageInfo> {
        val dir = CoreEnv.looksDir
        return dir.listFiles { f -> f.isFile && f.extension.equals("cube", true) }
            .orEmpty()
            .sortedBy { it.nameWithoutExtension.lowercase() }
            .map { f ->
                val id = "look.${f.nameWithoutExtension}"
                PackageInfo(
                    id = id,
                    name = f.nameWithoutExtension.replace('-', ' ').replace('_', ' '),
                    kind = "filter",
                    category = "Custom",
                    shelves = emptyList(),
                    intensity = "amount",
                    params = listOf(ParamInfo("amount", "Intensity", 0.0, 100.0, 100.0, 1.0, "%")),
                )
            }
    }

    fun find(id: String): PackageInfo? =
        ensureLoaded().firstOrNull { it.id == id } ?: customLooks().firstOrNull { it.id == id }
}

fun packages(kind: String): List<PackageInfo> {
    val builtin = EffectCatalogue.ensureLoaded().filter { it.kind == kind }
    return if (kind == "filter") builtin + EffectCatalogue.customLooks() else builtin
}

fun importLook(path: String): String {
    val src = File(path)
    if (!src.isFile) throw MobileException.Failed("Look file not found.")
    val content = src.readText()
    if (!content.contains("LUT_3D_SIZE", ignoreCase = true) && !content.contains("LUT_1D_SIZE", ignoreCase = true)) {
        throw MobileException.Failed("That file is not a valid .cube LUT.")
    }
    if (CubeLutCache.parse(src) == null) {
        throw MobileException.Failed("That .cube LUT could not be read.")
    }
    val stem = src.nameWithoutExtension.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "look" }
    var target = File(CoreEnv.looksDir, "$stem.cube")
    var idx = 2
    while (target.exists()) {
        target = File(CoreEnv.looksDir, "$stem-$idx.cube")
        idx++
    }
    src.copyTo(target, overwrite = true)
    return "look.${target.nameWithoutExtension}"
}

fun removeLook(id: String) {
    if (!id.startsWith("look.")) return
    CubeLutCache.evict(id)
    val name = id.removePrefix("look.")
    val f = File(CoreEnv.looksDir, "$name.cube")
    if (f.isFile) f.delete()
}
