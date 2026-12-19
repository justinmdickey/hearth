package dev.dickey.hearth.reply

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import dev.dickey.hearth.data.ChecksStore
import dev.dickey.hearth.net.FilesApi

/** What a reply's components need from the app. All of it is optional: a component without it still draws (screenshots, tests). */
data class ReplyEnv(
    val files: FilesApi? = null,
    val checks: ChecksStore? = null,
    val diagrams: DiagramSource? = null,
    /** Slider and stepper positions, table sort, the picked chart point, by "<message key>#<block>". Lives as long as the chat screen. */
    val state: SnapshotStateMap<String, String> = mutableStateMapOf(),
    val openCode: (lang: String, text: String) -> Unit = { _, _ -> },
    val openArtifact: (title: String, html: String) -> Unit = { _, _ -> },
    val openPicture: (title: String, bitmap: android.graphics.Bitmap) -> Unit = { _, _ -> },
    val saveFile: suspend (path: String, name: String) -> Boolean = { _, _ -> false },
    /** Reduce motion: no fades, words appear in place. */
    val reduceMotion: Boolean = false,
)

/** Which message a block belongs to: its list key and, once the server has stored it, the entry id the checklist ticks hang on. */
data class MsgCtx(val key: String = "", val entryId: String? = null, val streaming: Boolean = false)

val LocalReplyEnv = compositionLocalOf { ReplyEnv() }
val LocalMsg = compositionLocalOf { MsgCtx() }
