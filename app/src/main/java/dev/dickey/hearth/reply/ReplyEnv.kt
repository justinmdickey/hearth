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
    /** The conversation these blocks belong to: with the message id and a block's position it names an artifact. */
    val session: String? = null,
    /** True when the server says this artifact was deleted: its card reads "Deleted". */
    val artifactGone: (id: String) -> Boolean = { false },
    /** A message to scroll to and tint for a moment (Show in chat), and the call that says it is done. */
    val focusEntry: String? = null,
    val focusDone: () -> Unit = {},
    /** Send a user message (a choices tap, a form submit). */
    val send: (String) -> Unit = {},
    /** An older version, only to read: nothing in it can be chosen or sent. */
    val readOnly: Boolean = false,
    /** The texts of the user's messages after the message with this list key, oldest first (locks for choices and forms). */
    val userAfter: (messageKey: String) -> List<String> = { emptyList() },
    /** What survives a restart: form drafts, step progress. */
    val blocks: BlockStore = MemoryBlockStore(),
    val devices: dev.dickey.hearth.net.DevicesApi? = null,
    /** Where downloaded audio goes. */
    val cacheDir: java.io.File? = null,
    /** Fire a maps intent. False when nothing can handle it. */
    val openMaps: (uri: String) -> Boolean = { false },
    /** Pages drawn inside a reply (feature/sealed). null = off: such a block is the card or the code it always was. */
    val sealed: dev.dickey.hearth.feature.sealed.SealedPool? = null,
)

/** Small key/value memory for what a person did to a block. */
interface BlockStore { fun get(id: String): String?; fun put(id: String, value: String?) }

class MemoryBlockStore : BlockStore {
    private val m = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(id: String) = m[id]
    override fun put(id: String, value: String?) { if (value == null) m.remove(id) else m[id] = value }
}

class PrefsBlockStore(context: android.content.Context) : BlockStore {
    private val p = context.getSharedPreferences("hearth_blocks", android.content.Context.MODE_PRIVATE)
    override fun get(id: String): String? = p.getString(id, null)
    override fun put(id: String, value: String?) { p.edit().apply { if (value == null) remove(id) else putString(id, value) }.apply() }
}

/** Which message a block belongs to: its list key and, once the server has stored it, the entry id the checklist ticks hang on. */
data class MsgCtx(val key: String = "", val entryId: String? = null, val streaming: Boolean = false)

val LocalReplyEnv = compositionLocalOf { ReplyEnv() }
val LocalMsg = compositionLocalOf { MsgCtx() }
