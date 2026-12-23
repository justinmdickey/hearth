package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ModelRef
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 1.15: what was picked on the new chat before its first message (a model, an effort). The chat is created with them.
 * The effort is for that one chat: it is forgotten once the chat exists. Both are forgotten when the active profile changes,
 * since the other profile may run another engine with other models and levels.
 */
class DraftPicks {
    val model = MutableStateFlow<ModelRef?>(null)
    val effort = MutableStateFlow<String?>(null)
    private var profile: String? = null

    /** The chat was created with the picks. */
    fun created() { effort.value = null }

    /** The active profile is now [id] (the first call only records it). */
    fun profileIs(id: String?) {
        if (profile != null && id != profile) { model.value = null; effort.value = null }
        profile = id
    }
}
