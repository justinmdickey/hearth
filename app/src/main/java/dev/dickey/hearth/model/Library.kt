package dev.dickey.hearth.model

/** The automation that made something: [id] is the brain automation id when the server knows one. */
data class Origin(val id: String?, val name: String)

/** One page the assistant built (a fenced `artifact` block in one of its messages). */
data class ArtifactItem(
    val id: String,
    val title: String,
    val created: String,
    val pinned: Boolean = false,
    val session: String? = null,
    val message: String? = null,
    val automation: Origin? = null,
    val deleted: Boolean = false,
)

/** One file in the assistant's files/ folder. [path] is relative to it and `/`-separated. */
data class FileItem(
    val path: String,
    val name: String,
    val type: String = "",
    val mime: String = "",
    val size: Long = 0,
    val modified: String = "",
    val pinned: Boolean = false,
    val session: String? = null,
    val message: String? = null,
    val automation: Origin? = null,
) {
    val isPicture get() = mime.startsWith("image/")
    val isPng get() = mime == "image/png"
}

data class LibraryPage<T>(val items: List<T>, val next: String?)

enum class LibSort(val wire: String, val label: String) {
    Newest("newest", "Newest"), Name("name", "Name"), Size("size", "Size");
    companion object { fun fromWire(s: String?) = entries.firstOrNull { it.wire == s } ?: Newest }
}

/** What the lists and viewers act on, whichever kind it is. */
sealed interface LibraryRef {
    val title: String
    val pinned: Boolean
    val session: String?
    val message: String?
    data class Artifact(val item: ArtifactItem) : LibraryRef {
        override val title get() = item.title; override val pinned get() = item.pinned
        override val session get() = item.session; override val message get() = item.message
    }
    data class File(val item: FileItem) : LibraryRef {
        override val title get() = item.name; override val pinned get() = item.pinned
        override val session get() = item.session; override val message get() = item.message
    }
}
