package dev.dickey.hearth.data

import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.chat.SendLedger
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import kotlinx.coroutines.delay

sealed interface ReplyResult {
    /** The server has it, now or from an earlier try. */
    data object Sent : ReplyResult
    /** This message is on its way already. */
    data object Busy : ReplyResult
    /** It did not go, or nobody can know. [kept]: it is among the chat's messages that were not sent. False: the phone could not write it down, so it was not tried. */
    data class NotSent(val message: String, val kept: Boolean = true) : ReplyResult
}

/**
 * A message typed outside the app (the reply on a notification), over REST: the app may have no connection of its own then.
 *
 * It is on disk before the first try and marked [KeptSend.rest]: its id means something to this call only, not to the WebSocket,
 * so every later try, also Retry in the chat, comes back here with the same id and the server takes it once. It is kept as
 * "not sent" from the start: if Android ends the app in between, that is what the person finds, and nothing goes by itself.
 */
class ReplySender(
    private val api: ChatsApi, private val ledger: SendLedger, private val server: () -> String?, private val sessionOf: (chat: String) -> String,
    private val retryMs: List<Long> = listOf(700L, 2000L),
) {
    companion object {
        const val OFFLINE = "Couldn\u2019t reach the server."
        const val NOT_KEPT = "This phone couldn\u2019t save it."
        /** One notification and one text are one message, however often the receiver runs. The same words on a later notification are a new one. */
        fun requestId(notice: String, text: String): String = "reply-" + java.util.UUID.nameUUIDFromBytes("$notice\n$text".toByteArray())
    }

    suspend fun send(chat: String, profile: String, text: String, id: String): ReplyResult {
        if (!ledger.tryFly(id)) return ReplyResult.Busy
        return try {
            if (ledger.get(id) == null) {
                // Settled before in this run of the app: it was sent.
                if (ledger.hasLeft(id)) return ReplyResult.Sent
                val here = server() ?: return ReplyResult.NotSent(OFFLINE, kept = false)
                ledger.put(KeptSend(id, chat, sessionOf(chat), here, profile, text, state = KeptSend.UNSENT, rest = true)) ?: return ReplyResult.NotSent(NOT_KEPT, kept = false)
            }
            go(id)
        } finally { ledger.landed(id) }
    }

    /** Retry on such a message in its chat: the same call with the same id. */
    suspend fun again(id: String): ReplyResult {
        if (!ledger.tryFly(id)) return ReplyResult.Busy
        return try { if (ledger.get(id) == null) ReplyResult.Sent else go(id) } finally { ledger.landed(id) }
    }

    private suspend fun go(id: String): ReplyResult {
        val e = ledger.get(id) ?: return ReplyResult.Sent
        if (e.server != server()) return ReplyResult.NotSent("It was written for another server.")
        // From here on the server may have it.
        ledger.update(id) { it.copy(tried = true) } ?: return ReplyResult.NotSent(NOT_KEPT)
        var tries = 0
        while (true) {
            try {
                api.message(e.chat, e.profile.orEmpty(), e.text, id)
                ledger.remove(id)
                return ReplyResult.Sent
            } catch (x: ChatsException) {
                if (x.offline && tries < retryMs.size) { delay(retryMs[tries++]); continue }
                // An answer that is a refusal means the server does not have it.
                if (!x.offline && x.status < 500) ledger.update(id) { it.copy(tried = false) }
                return ReplyResult.NotSent(if (x.offline) OFFLINE else x.message.orEmpty())
            }
        }
    }
}
