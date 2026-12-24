package dev.dickey.hearth.model

import kotlinx.serialization.Serializable

/** One row of sessions.list. Every field is optional: unknown keys are ignored, missing ones default. */
@Serializable
data class SessionInfo(
    val id: String,
    val name: String? = null,
    /** The server's own readable title (name, else a summary of the first message). Not deployed everywhere yet. */
    val title: String? = null,
    val cwd: String? = null,
    val created: String? = null,
    val modified: String? = null,
    val messageCount: Int = 0,
    val firstMessage: String = "",
    val running: Boolean = false,
    val status: String = "idle",
    val toolsProfile: String? = null,
    /** The server leaves test conversations out of its list; if it ever sends them, this is set. */
    val hidden: Boolean = false,
)

/** What hello.ok tells us that the app uses. */
data class HelloInfo(
    val daemonVersion: String = "",
    val durableSessions: Boolean = false,
    val images: Boolean = true,
    val workspaces: List<String> = emptyList(),
    val assistantDir: String? = null,
)

/** The saved server. The token never leaves encrypted storage except to build the upgrade header. */
data class ServerConfig(val address: String, val token: String)

/**
 * What goes with a message: an image, already downscaled, as it goes on the wire; or, with [file], a file the server already
 * holds, which the message only names (then [base64] is empty).
 */
data class ImageData(val base64: String, val mimeType: String, val file: SentFile? = null) {
    companion object {
        fun of(f: SentFile) = ImageData("", f.type, f)
        /** What a message of files alone is called: the names of its files. */
        fun names(l: List<ImageData>) = l.mapNotNull { it.file?.name }.joinToString(", ")
    }
}
