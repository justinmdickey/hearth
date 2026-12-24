package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.BoxFile
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.SentFile
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Messages taken back from the queue, as one for the message box: the texts under each other, then every picture and file. */
data class Cleared(val text: String, val images: List<ImageData> = emptyList(), /** The running Claude had one of them already. */ val mayBeRead: Boolean = false) {
    /** The same, message by message: Undo sends them again as they were. */
    var each: List<Cleared> = emptyList(); private set

    companion object {
        /** `messages` of the clear_queue answer (PROTOCOL.md "Files on a message"). */
        fun of(messages: JsonArray): Cleared = of(messages.mapNotNull { it as? JsonObject }.map { m ->
            Cleared(
                m.str("text").orEmpty(),
                m.arr("images").orEmpty().mapNotNull { i -> (i as? JsonObject)?.let { o -> o.str("data")?.let { ImageData(it, o.str("mimeType") ?: "image/jpeg") } } } + SentFile.ofMessage(m).map(ImageData::of),
                m.bool("mayBeRead") == true,
            )
        })
        fun of(each: List<Cleared>): Cleared = Cleared(each.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n"), each.flatMap { it.images }, each.any { it.mayBeRead })
            .also { c -> c.each = each.filter { it.text.isNotBlank() || it.images.isNotEmpty() } }
    }
}

/** Clear was tapped: what the box held before, and what it holds with the messages that came back. Undo is there while the box still holds just that. */
data class TookBack(
    val each: List<Cleared>, val text: String, val attachments: List<ImageData>, val files: List<BoxFile>,
    val textBefore: String, val attachmentsBefore: List<ImageData>, val filesBefore: List<BoxFile>,
) {
    fun stillIn(s: ComposerState): Boolean = s.text == text && s.attachments == attachments && s.files == files
    fun undo(s: ComposerState): ComposerState = s.copy(text = textBefore, attachments = attachmentsBefore, files = filesBefore, tookBack = null)

    companion object {
        const val LINE = "Back in the message box"
        /** Null when nothing came back, or when Claude may have read it already: sent again it could be answered twice. */
        fun of(before: ComposerState, after: ComposerState, c: Cleared): TookBack? =
            if (c.mayBeRead || c.each.isEmpty()) null else TookBack(c.each, after.text, after.attachments, after.files, before.text, before.attachments, before.files)
    }
}
