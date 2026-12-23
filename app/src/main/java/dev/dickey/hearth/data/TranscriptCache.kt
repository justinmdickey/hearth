package dev.dickey.hearth.data

import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File

/** Last entries of each conversation, on disk, so a transcript opens offline and attach can ask for only what is new. */
class TranscriptCache(private val dir: File) {
    private fun file(id: String) = File(dir, id.filter { it.isLetterOrDigit() || it == '-' || it == '_' } + ".json")

    fun load(id: String): List<JsonObject> = try {
        file(id).takeIf { it.exists() }?.let { (HJson.parseToJsonElement(it.readText()) as? JsonArray)?.mapNotNull { e -> e as? JsonObject } } ?: emptyList()
    } catch (_: Exception) { emptyList() }

    /** When the copy of [id] was last written (epoch ms), or null when there is none. */
    fun savedAt(id: String): Long? = file(id).takeIf { it.exists() }?.lastModified()?.takeIf { it > 0 }

    private fun metaFile(id: String) = File(dir, file(id).name.removeSuffix(".json") + ".meta")

    /** What the chat list knew about this chat (title, model, profile), kept so the header can say it before the server answers. */
    fun loadMeta(id: String): Map<String, String> = try {
        metaFile(id).takeIf { it.exists() }?.let { f -> (HJson.parseToJsonElement(f.readText()) as? JsonObject)?.mapNotNull { (k, v) -> (v as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { k to it } }?.toMap() } ?: emptyMap()
    } catch (_: Exception) { emptyMap() }

    @Synchronized fun saveMeta(id: String, meta: Map<String, String>) {
        try { dir.mkdirs(); metaFile(id).writeText(JsonObject(meta.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }).toString()) } catch (_: Exception) {}
    }

    @Synchronized fun save(id: String, entries: List<JsonObject>) {
        dir.mkdirs()
        val tmp = File(dir, "${file(id).name}.tmp")
        tmp.writeText(JsonArray(entries).toString()); tmp.renameTo(file(id))
    }

    fun delete(id: String) { file(id).delete(); metaFile(id).delete() }
}
