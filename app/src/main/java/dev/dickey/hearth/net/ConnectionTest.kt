package dev.dickey.hearth.net

import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

sealed interface ConnectResult {
    data class Ok(val version: String) : ConnectResult
    /** One line for the Server screen. */
    data class Failed(val line: String) : ConnectResult
}

object ConnectionTest {
    fun lineFor(t: Throwable?): String = when {
        t is SSLException || t?.cause is SSLException -> "Secure connection failed."
        t is UnknownHostException || t is ConnectException || t is SocketTimeoutException -> "Can't reach the server. Check the address."
        t?.message?.contains("CLEARTEXT", ignoreCase = true) == true -> "Use https, or a local address."
        else -> "Can't reach the server. Check the address."
    }

    /** Real handshake with what is typed: upgrade, hello, hello.ok. Saves nothing. */
    suspend fun run(http: OkHttpClient, config: ServerConfig, timeoutMs: Long = 8_000): ConnectResult {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val c = PiHostClient(http, scope, sleep = { delay(it) })
        try {
            c.connect(config)
            val end: LinkState? = withTimeoutOrNull(timeoutMs) {
                var found: LinkState? = null
                while (found == null) {
                    val s = c.state.value
                    found = when (s) {
                        LinkState.Connected, LinkState.Refused, is LinkState.Incompatible -> s
                        is LinkState.Reconnecting -> if (c.lastError != null) s else null
                        else -> null
                    }
                    if (found == null) delay(50)
                }
                found
            }
            return when (end) {
                LinkState.Connected -> ConnectResult.Ok(c.hello.value?.daemonVersion.orEmpty())
                LinkState.Refused -> ConnectResult.Failed("That token was refused.")
                is LinkState.Incompatible -> ConnectResult.Failed(end.reason)
                else -> ConnectResult.Failed(lineFor(c.lastError))
            }
        } finally { c.disconnect(); scope.cancel() }
    }
}
