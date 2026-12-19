package dev.dickey.hearth.data

import dev.dickey.hearth.model.Access
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.BrainException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The access switches. A toggle shows at once, then reverts with a message if the server refuses it. */
class AccessRepository(private val api: BrainApi) {
    private val _state = MutableStateFlow<Map<Access, Boolean>?>(null)
    /** null until the first load. */
    val state: StateFlow<Map<Access, Boolean>?> = _state.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private fun decode(m: Map<String, Boolean>) = Access.entries.associateWith { m[it.key] == true }

    suspend fun refresh() {
        try { _state.value = decode(api.access()); _error.value = null } catch (e: BrainException) { _error.value = e.message }
    }

    suspend fun set(level: Access, on: Boolean) {
        val before = _state.value ?: return
        _state.update { it?.plus(level to on) }
        try { _state.value = decode(api.setAccess(mapOf(level.key to on))); _error.value = null }
        catch (e: BrainException) { _state.value = before; _error.value = e.message }
    }

    fun dismissError() { _error.value = null }
}
