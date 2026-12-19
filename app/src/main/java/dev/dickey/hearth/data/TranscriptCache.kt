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

    fun save(id: String, entries: List<JsonObject>) {
        dir.mkdirs()
        val tmp = File(dir, "${file(id).name}.tmp")
        tmp.writeText(JsonArray(entries).toString()); tmp.renameTo(file(id))
    }

    fun delete(id: String) { file(id).delete() }
}
