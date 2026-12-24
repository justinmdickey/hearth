package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.SentFile
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Messages taken back from the queue, as one for the message box: the texts under each other, then every picture and file. */
data class Cleared(val text: String, val images: List<ImageData> = emptyList(), /** The running Claude had one of them already. */ val mayBeRead: Boolean = false) {
    companion object {
        /** `messages` of the clear_queue answer (PROTOCOL.md "Files on a message"). */
        fun of(messages: JsonArray): Cleared {
            val l = messages.mapNotNull { it as? JsonObject }
            return Cleared(
                l.mapNotNull { m -> m.str("text")?.takeIf { it.isNotBlank() } }.joinToString("\n\n"),
                l.flatMap { m -> m.arr("images").orEmpty().mapNotNull { i -> (i as? JsonObject)?.let { o -> o.str("data")?.let { ImageData(it, o.str("mimeType") ?: "image/jpeg") } } } + SentFile.ofMessage(m).map(ImageData::of) },
                l.any { it.bool("mayBeRead") == true },
            )
        }
    }
}
