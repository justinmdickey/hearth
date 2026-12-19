package dev.dickey.hearth.data

import dev.dickey.hearth.model.HaStatus
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.BrainException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The Home Assistant connection. Live status from the server; the token is sent once and never kept here. */
class HaRepository(private val api: BrainApi) {
    private val _status = MutableStateFlow<HaStatus?>(null)
    /** null until the first load. */
    val status: StateFlow<HaStatus?> = _status.asStateFlow()
    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    suspend fun refresh() {
        try { _status.value = api.ha(); _loadError.value = null } catch (e: BrainException) { _loadError.value = e.message }
    }

    /** Returns null when connected, else the server's plain-English reason (nothing changed on the server). */
    suspend fun connect(url: String, token: String): String? = try {
        _status.value = api.connectHa(url.trim().takeIf { it.isNotEmpty() }, token.trim().takeIf { it.isNotEmpty() }); _loadError.value = null; null
    } catch (e: BrainException) { e.message ?: "The server had a problem" }

    suspend fun disconnect(): String? = try { _status.value = api.disconnectHa(); null } catch (e: BrainException) { e.message ?: "The server had a problem" }
}
