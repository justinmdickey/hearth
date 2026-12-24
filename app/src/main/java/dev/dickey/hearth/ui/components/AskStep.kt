package dev.dickey.hearth.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** What is asked before something goes: the question, what it is about (null when the question says it), what then is true, and the word on the button. */
data class Ask(val question: String, val name: String?, val note: String, val verb: String)

/** Every question asked before something is lost, in one place, so they read alike. */
object Asks {
    const val NO_UNDO = "You can\u2019t undo this."
    fun recording(count: Int) = if (count > 1) Ask("Delete these recordings?", "$count recordings", NO_UNDO, "Delete") else Ask("Delete this recording?", null, NO_UNDO, "Delete")
    fun memory(text: String) = Ask("Remove this memory?", text, NO_UNDO, "Remove")
    fun setAside() = Ask("Delete this copy?", null, "It is only on this phone. $NO_UNDO", "Delete")
    fun providerKey(provider: String) = Ask("Remove this key?", provider, "Models that need it stop working until you add it again.", "Remove")
    fun speech(address: String, keySaved: Boolean) = Ask("Remove this address?", address, if (keySaved) "Its key is removed too." else "You can add it again.", "Remove")
    fun liveCard(title: String) = Ask("Delete this live card?", title, "Its values and history are deleted too. $NO_UNDO", "Delete")
    /** The server only reads these folders (it never writes or deletes in them): taking one off the list touches no file. */
    fun folder(path: String, profile: String) = Ask("Remove this folder?", path, "The files stay on the server. Chats in $profile can no longer read them.", "Remove")
}

/** The step before something goes. It is what a sheet holds, alone or in place of the sheet's rows. */
@Composable
fun AskStep(ask: Ask, onYes: () -> Unit, onCancel: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 4.dp, bottom = 16.dp)) {
        // Said by TalkBack when it takes the place of the rows.
        Text(ask.question, style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
        if (ask.name != null) Text(ask.name, style = HearthType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 12.dp))
        Text(ask.note, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(top = if (ask.name != null) 4.dp else 12.dp, bottom = 16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("Cancel", onCancel, Modifier.weight(1f), quiet = true)
            PillButton(ask.verb, onYes, Modifier.weight(1f), danger = true)
        }
    }
}
