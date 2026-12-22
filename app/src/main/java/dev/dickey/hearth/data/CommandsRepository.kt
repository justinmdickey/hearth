package dev.dickey.hearth.data

import dev.dickey.hearth.feature.chat.SlashCommands
import dev.dickey.hearth.model.CommandEntry
import dev.dickey.hearth.model.Panel
import dev.dickey.hearth.net.ProfileException
import dev.dickey.hearth.net.ProfilesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 1.15: the slash commands per profile (`GET /api/commands`) and the server-built panels. An older server (404) or no connection
 * gives the built-in /new and /compact; a profile that answered once keeps its last good list while the server can't be reached.
 */
class CommandsRepository(private val api: ProfilesApi, private val zone: () -> String = { java.util.TimeZone.getDefault().id }) {
    private val _byProfile = MutableStateFlow<Map<String, List<CommandEntry>>>(emptyMap())
    /** Usable commands by profile id, `chat:<id>` for a chat whose profile is not known here, or "" for the server's default. */
    val byProfile: StateFlow<Map<String, List<CommandEntry>>> = _byProfile.asStateFlow()

    private fun key(profile: String?, chat: String?) = ProfilesRepository.modelKey(profile, chat).orEmpty()

    fun commandsFor(profile: String?, chat: String? = null): List<CommandEntry> = _byProfile.value[key(profile, chat)] ?: SlashCommands.BUILTIN

    /**
     * Ask the server again. Returns what the chat now uses. [profile] is sent only when the chat's profile is known here; otherwise
     * just [chat], and the server finds the profile from the chat (it wins when both are sent and disagree).
     */
    suspend fun load(profile: String?, chat: String? = null): List<CommandEntry> {
        val c = chat?.takeIf { it.isNotEmpty() }
        val key = key(profile, c)
        val list = try {
            SlashCommands.usable(api.commands(profile, c).commands)
        } catch (e: ProfileException) {
            if (e.status == 404) SlashCommands.BUILTIN               // an older server (or a profile it doesn't know): the built-in pair
            else _byProfile.value[key] ?: SlashCommands.BUILTIN    // offline or a server error: the last good list
        }
        _byProfile.update { it + (key to list) }
        return list
    }

    /** A usage or status panel, with the phone's time zone; on failure one plain line for the sheet. */
    suspend fun panel(name: String, profile: String?, chat: String?): Result<Panel> = try {
        Result.success(api.panel(name, profile, chat?.takeIf { it.isNotEmpty() }, zone()))
    } catch (e: ProfileException) {
        Result.failure(Exception(PanelErrors.line(name, e)))
    }
}

/** The one line a panel sheet shows when the panel can't be loaded. */
object PanelErrors {
    fun line(name: String, e: ProfileException): String = when {
        e.offline -> "Offline"
        e.unsupported -> "This server has no $name panel"                                   // an older server: no such route
        e.status == 404 -> "${name.replaceFirstChar { it.uppercase() }} isn't available for this chat"   // the server doesn't know the chat or profile
        else -> e.message ?: "Couldn't load $name"
    }
}
