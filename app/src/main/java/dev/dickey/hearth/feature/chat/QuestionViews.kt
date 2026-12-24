package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.data.QuestionsState
import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.Question
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.buttonLine
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/**
 * A question as the chat draws it. [sending] = the answer that is on its way. [note] = why the last one did not go, or, when the
 * question is not [open] any more, how it was settled elsewhere, with the [answered] one.
 */
data class QuestionCard(val asked: Asked, val open: Boolean = true, val sending: String? = null, val note: String? = null, val answered: String? = null) { val q: Question get() = asked.q }

object QuestionText {
    const val HEADING = "Question"
    const val ELSE = "Something else"

    /** What a chat shows of [s]: what waits, oldest first, then what was settled elsewhere while this phone was answering. */
    fun cards(s: QuestionsState, chat: String): List<QuestionCard> = if (chat.isEmpty()) emptyList() else
        s.waiting.values.filter { it.q.chatId == chat }.sortedBy { it.q.createdAt }.map { QuestionCard(it, sending = s.answering[it.q.id], note = s.notes[it.q.id]) } +
            s.closed.values.filter { it.asked.q.chatId == chat }.map { QuestionCard(it.asked, open = false, note = it.message, answered = it.answer) }

    /** "This question was already answered. Answer: Paper" */
    fun settled(message: String, answer: String?): String = listOfNotNull(message.trim().ifEmpty { null }, answer?.let { "Answer: " + ApprovalText.visible(it) }).joinToString(" ")
}

/** The question, its answers as full-width rows, and "Something else". Settled elsewhere it says so, with nothing to tap. */
@Composable
fun QuestionCardView(card: QuestionCard, enabled: Boolean, onAnswer: (String) -> Unit, onWrite: () -> Unit) {
    val c = Hearth.colors
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.surface).border(1.dp, if (card.open) c.accent else c.hairline, RoundedCornerShape(12.dp)).padding(16.dp).testTag("question-" + card.q.id),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(QuestionText.HEADING, style = HearthType.captionHeading, color = c.textMuted)
        Text(ApprovalText.visible(card.q.question), style = HearthType.title, color = if (card.open) c.text else c.textSecondary)
        if (!card.open) { Text(QuestionText.settled(card.note.orEmpty(), card.answered), style = HearthType.body, color = c.textSecondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }); return@Column }
        val free = enabled && card.sending == null
        card.q.answers.forEach { label ->
            val picked = card.sending == label
            val said = ApprovalText.visible(label)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(if (picked) c.accentMuted else c.block).buttonLine(RoundedCornerShape(14.dp)).alpha(if (free || picked) 1f else 0.4f)
                    .clickable(enabled = free, role = Role.Button, onClickLabel = "Answer") { onAnswer(label) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(said, style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
                if (picked) CircularProgressIndicator(Modifier.size(16.dp).semantics { contentDescription = "Sending" }, color = c.accentText, trackColor = c.track, strokeWidth = 2.dp)
            }
        }
        card.note?.let { Text(it, style = HearthType.body, color = c.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        PillButton(QuestionText.ELSE, onWrite, enabled = card.sending == null, quiet = true)
    }
}
