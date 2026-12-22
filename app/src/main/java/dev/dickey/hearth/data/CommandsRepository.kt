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
class CommandsRepository(private val api: ProfilesApi) {
    private val _byProfile = MutableStateFlow<Map<String, List<CommandEntry>>>(emptyMap())
    /** Usable commands by profile id ("" = the server default profile). */
    val byProfile: StateFlow<Map<String, List<CommandEntry>>> = _byProfile.asStateFlow()

    fun commandsFor(profile: String?): List<CommandEntry> = _byProfile.value[profile.orEmpty()] ?: SlashCommands.BUILTIN

    /** Ask the server again. Returns what the profile now uses. */
    suspend fun load(profile: String?, chat: String? = null): List<CommandEntry> {
        val key = profile.orEmpty()
        val list = try {
            SlashCommands.usable(api.commands(profile, chat?.takeIf { it.isNotEmpty() }).commands)
        } catch (e: ProfileException) {
            if (e.status == 404) SlashCommands.BUILTIN               // an older server (or a profile it doesn't know): the built-in pair
            else _byProfile.value[key] ?: SlashCommands.BUILTIN    // offline or a server error: the last good list
        }
        _byProfile.update { it + (key to list) }
        return list
    }

    /** A usage or status panel; on failure one plain line for the sheet. */
    suspend fun panel(name: String, profile: String?, chat: String?): Result<Panel> = try {
        Result.success(api.panel(name, profile, chat?.takeIf { it.isNotEmpty() }))
    } catch (e: ProfileException) {
        Result.failure(Exception(if (e.offline) "Offline" else if (e.status == 404) "This server has no $name panel" else (e.message ?: "Couldn't load $name")))
    }
}
