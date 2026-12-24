package dev.dickey.hearth.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.net.ChatsException

/** Opens an older chat. Provided once, for the whole app; unlike a [LocalUriHandler] it also reaches into dialogs and sheets. */
val LocalOpenChat = staticCompositionLocalOf<(ChatLink) -> Unit> { {} }

/** Links to chats stay in the app, everything else goes where it always went. */
@Composable
fun linkHandler(): UriHandler {
    val out = LocalUriHandler.current; val open = LocalOpenChat.current
    return remember(out, open) { object : UriHandler { override fun openUri(uri: String) { val chat = Links.chat(uri); if (chat != null) open(chat) else out.openUri(uri) } } }
}

object ChatLinks {
    const val GONE = "That chat is gone"
    const val ELSEWHERE = "That chat is in another profile"

    /** Opens [l] in the profile on the screen. A link never changes the profile. Returns a line to show when it stays closed. */
    suspend fun open(c: AppContainer, l: ChatLink): String? {
        val me = c.profiles.state.value.active
        if (c.chatIndex.chats.value.none { it.id == l.chat && (me == null || it.profileId == null || it.profileId == me) }) {
            val chat = try { c.chatsApi.get(l.chat) } catch (e: ChatsException) { return if (e.status == 404) GONE else e.message }
            if (chat.deletedAt != null) return GONE
            if (me != null && chat.profileId != null && chat.profileId != me) return ELSEWHERE
        }
        // Another profile was chosen while the server was asked.
        if (c.profiles.state.value.active != me) return ELSEWHERE
        c.inboxReturn.value = null; c.projectReturn.value = null
        c.chatFocus.value = l.takeIf { it.message != null }
        c.sessions.openChat(l.chat)
        return null
    }
}
