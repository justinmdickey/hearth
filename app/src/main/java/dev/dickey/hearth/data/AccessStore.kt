package dev.dickey.hearth.data

import dev.dickey.hearth.feature.profiles.AccessLogic
import dev.dickey.hearth.model.ProfileAccess
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AccessState(
    val access: ProfileAccess? = null, val loading: Boolean = false,
    /** Why the list could not be read, or why a switch could not be moved. */
    val problem: String? = null,
    /** Switches on their way to the server, with where they are going: shown as already moved, put back if refused. */
    val moving: Map<String, Boolean> = emptyMap(),
) {
    fun isOn(provider: String): Boolean = moving[provider] ?: (access?.providers?.firstOrNull { it.id == provider }?.enabled == true)
}

/** 1.29: which providers each profile may use, and its logins. The server owns the switches; the phone shows them and asks. */
class AccessStore(private val api: ProjectsApi) {
    private val _state = MutableStateFlow<Map<String, AccessState>>(emptyMap())
    val state: StateFlow<Map<String, AccessState>> = _state.asStateFlow()
    private fun edit(profile: String, f: (AccessState) -> AccessState) = _state.update { it + (profile to f(it[profile] ?: AccessState())) }

    suspend fun load(profile: String, refresh: Boolean = false) {
        edit(profile) { it.copy(loading = true) }
        try { val a = api.access(profile, refresh); edit(profile) { it.copy(access = a, loading = false, problem = null) } }
        catch (e: Exception) {
            if (e is CancellationException) throw e
            val ex = e as? ProjectsException
            edit(profile) { it.copy(loading = false, problem = if (ex == null || ex.offline) "Couldn\u2019t load the switches: no connection." else (ex.message ?: "Couldn\u2019t load the switches.")) }
        }
    }

    /** Move one switch. Returns how many chats were using the provider (0 when switched on), or null when the server refused: the switch is back where it was and [AccessState.problem] says why. */
    suspend fun set(profile: String, provider: String, enabled: Boolean): Int? {
        edit(profile) { it.copy(moving = it.moving + (provider to enabled), problem = null) }
        return try {
            val a = api.setProvider(profile, provider, enabled)
            edit(profile) { it.copy(access = a, moving = it.moving - provider) }
            if (enabled) 0 else a.chatsUsing[provider] ?: 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val ex = e as? ProjectsException
            edit(profile) { it.copy(moving = it.moving - provider, problem = AccessLogic.switchFailed(ex == null || ex.offline, ex?.message)) }
            null
        }
    }
}
