package dev.dickey.hearth.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.dickey.hearth.MainActivity
import dev.dickey.hearth.R

object NotifyLogic {
    /** The server's test-conversation rule: the name, ignoring leading spaces and case, starts with `test-` or `e2e-` or is exactly `test` or `e2e`. */
    fun isTest(name: String?): Boolean {
        val n = name.orEmpty().trimStart().lowercase()
        return n.startsWith("test-") || n.startsWith("e2e-") || n.trim() == "test" || n.trim() == "e2e"
    }

    /**
     * Only the owner's main conversation and automation runs may notify; never a test conversation, whatever its name or flag.
     * [info] is the server's row for it (null when the server does not list it, which is what hidden ones look like).
     */
    fun mayNotify(id: String, current: String?, info: dev.dickey.hearth.model.SessionInfo?, automation: Boolean): Boolean {
        if (info != null && (info.hidden || isTest(info.name))) return false
        if (id == current) return true
        return automation && info != null
    }

    /** First line of the answer, trimmed for a notification. */
    /** What a finished run says: the first sentence with all markup removed; a reply with no sentence names what it holds. */
    fun summary(text: String?): String = if (text.isNullOrBlank()) "" else dev.dickey.hearth.reply.ReplySpeech.notification(text).take(140)

    fun firstLine(text: String?): String = text.orEmpty().lineSequence().map { it.trim().trimStart('#', '*', '-', ' ') }.firstOrNull { it.isNotEmpty() }?.take(140).orEmpty()

    /** "Hearth wants to: run a command" -> "run a command". */
    fun approvalSummary(title: String): String = dev.dickey.hearth.feature.chat.ApprovalText.headline(title)

    /**
     * What the notification of an approval shows and offers. Allow is there for a whole shell command, long or short; where the
     * notification shows only part of it, it says how much more there is. A cut one, or one with hidden characters, gets Open and Deny, and the chat shows the exact text.
     */
    fun approvalNote(card: dev.dickey.hearth.model.ApprovalCard): ApprovalNote {
        val t = dev.dickey.hearth.feature.chat.ApprovalText
        // A connector is named, and always opened first: its text does not fit a notification, whatever its tool is called.
        card.connector?.let { c -> return ApprovalNote(dev.dickey.hearth.feature.profiles.ConnectorLogic.askTitle(c)?.let { "Use a connector: $it" } ?: ("Use a connector: " + t.visible(card.summary).replace('\n', ' ')), "", false) }
        val whole = t.noteMayAllow(card.detail, card.truncated, card.tool)
        return ApprovalNote(t.visible(card.summary).replace('\n', ' '), if (whole) card.detail else "", whole)
    }

    // ---- 1.29: a chat that belongs to a project is named after the project.
    fun runningTitle(project: String?): String = project?.takeIf { it.isNotBlank() }?.let { "$it is working" } ?: "Hearth"
    fun approvalTitle(project: String?): String = project?.takeIf { it.isNotBlank() }?.let { "$it needs your OK" } ?: "Hearth needs your OK"
    /**
     * Title and text when a run ends. In a project with changed files it says what the checks say, and never calls them passed
     * unless the server did; anywhere else it is the first sentence of the answer, as before.
     */
    fun doneNote(project: dev.dickey.hearth.model.Project?, answer: String): Pair<String, String> {
        val name = project?.name?.takeIf { it.isNotBlank() } ?: return "Hearth" to answer
        val n = project.changes?.files ?: 0
        if (n <= 0) return "$name is done" to answer
        val files = if (n == 1) "1 file changed." else "$n files changed."
        return when (project.checks.status) {
            dev.dickey.hearth.model.CheckStatus.Passed -> "$name is ready to ship" to "$files Checks passed."
            dev.dickey.hearth.model.CheckStatus.Failed -> "$name: checks failed" to (project.checks.summary?.takeIf { it.isNotBlank() } ?: "$files Checks failed.")
            dev.dickey.hearth.model.CheckStatus.Running -> "$name is done" to "$files Checks running."
            dev.dickey.hearth.model.CheckStatus.Unknown -> if (dev.dickey.hearth.feature.projects.ProjectLogic.nothingToShip(project)) "$name is done" to files else if (project.checks.source == "none") "$name is ready to ship" to "$files No checks are set up." else "$name is done" to "$files Checks haven’t run yet."
        }
    }
    /** The widget's top line: "Personal · Soda tracker". */
    fun widgetTop(profile: String?, project: String?): String = listOfNotNull(profile?.takeIf { it.isNotBlank() }, project?.takeIf { it.isNotBlank() }).joinToString(" · ").ifEmpty { "Hearth" }

    fun questionTitle(project: String?): String = project?.takeIf { it.isNotBlank() }?.let { "$it has a question" } ?: "Hearth has a question"
    /** Android shows three buttons at most: with more answers than that the first two are there, then Open. */
    /** Room is left for a typed reply when there are two answers. With three or four, "Something else" is in the chat. */
    fun replyFits(answers: List<String>): Boolean = answers.size <= 2

    const val SENDING = "Sending\u2026"
    const val NOTHING = "Nothing was typed."
    fun sent(text: String): String = "Sent: $text"
    fun notSent(why: String, kept: Boolean, text: String): String = listOf("Not sent.", why, if (kept) "Try again in the chat." else "").filter { it.isNotBlank() }.joinToString(" ") + "\n" + text

    fun questionButtons(answers: List<String>): Pair<List<String>, Boolean> = if (answers.size <= 3) answers to answers.isEmpty() else answers.take(2) to true
    /** The question, and under it every answer when the buttons cannot hold them all. [note] = why the last answer did not go. */
    fun questionText(q: dev.dickey.hearth.model.Question, note: String? = null): String {
        val t = dev.dickey.hearth.feature.chat.ApprovalText
        val all = if (questionButtons(q.answers).second) q.answers.joinToString("") { "\n\u2022 " + t.visible(it) } else ""
        return listOfNotNull(note, t.visible(q.question)).joinToString("\n") + all
    }

    const val FAILED = "Failed"
    /** A failed run is titled like a finished one: the project, or Hearth. */
    fun failedTitle(project: String?): String = project?.takeIf { it.isNotBlank() } ?: "Hearth"

    fun runningText(step: String?, minutes: Int): String = step ?: if (minutes < 1) "Working" else "Working · $minutes min"
}

/** An approval as a notification: the headline, and the command itself only when [canAllow] (then it is the whole command). */
data class ApprovalNote(val summary: String, val command: String, val canAllow: Boolean)

/** What the app says to the person while it is not on screen. A seam, so tests need no Android. */
interface Alerts {
    fun done(sessionId: String, title: String, text: String)
    /** A reply that holds a picture shows the picture. */
    fun donePicture(sessionId: String, title: String, text: String, picture: android.graphics.Bitmap) { done(sessionId, title, text) }
    fun automation(sessionId: String, name: String, text: String)
    fun approval(sessionId: String, approvalId: String, summary: String)
    /** 1.29: the same, titled after the project the chat belongs to. */
    fun approvalIn(project: String, sessionId: String, approvalId: String, summary: String) = approval(sessionId, approvalId, summary)
    /** The same with what may be offered: Allow only when [note] says the whole command is on show. [project] may be empty. */
    fun approvalAsk(project: String, sessionId: String, approvalId: String, note: ApprovalNote) =
        if (project.isBlank()) approval(sessionId, approvalId, note.summary) else approvalIn(project, sessionId, approvalId, note.summary)
    fun clearApproval(approvalId: String)
    /** The agent asked something and waits. [note] = why an answer given here did not go. */
    fun question(project: String, a: dev.dickey.hearth.model.Asked, note: String? = null, silent: Boolean = false) {}
    /** Settled, wherever that was. */
    fun clearQuestion(questionId: String) {}
    /** An answer given here came too late: [line] says what was answered. */
    fun questionSettled(project: String, a: dev.dickey.hearth.model.Asked, line: String) {}
    /** A reminder came. The newest of a chat takes the place of the one before. */
    fun reminder(w: dev.dickey.hearth.data.WaitingReminder, silent: Boolean = false) {}
    /** Seen, settled or put off, wherever that was. */
    fun clearReminder(chat: String) {}
    /** What became of a reply typed in the notification [to]: [line] takes its place. [sent]: it goes away by itself soon. */
    fun replyState(to: ReplyTo, line: String, sent: Boolean) {}
    /** 1.29: a project's Ship or download ended. [key] names what it is about, so a newer result replaces the older one; a tap opens [chatId]. */
    fun project(key: String, chatId: String?, title: String, text: String) = done(chatId ?: key, title, text)
}

class Notifier(private val ctx: Context) : Alerts {
    companion object {
        const val CH_RUNS = "runs"
        const val CH_DONE = "done"
        const val CH_ASK = "ask"
        const val CH_LISTEN = "listen"
        const val ID_LISTEN = 1003
        const val EXTRA_APPROVAL = "approval"
        const val ACTION_ALLOW = "dev.dickey.hearth.ALLOW"
        const val ACTION_DENY = "dev.dickey.hearth.DENY"
        const val ID_RUN = 1001
        const val ID_LIVE = 1002
        const val EXTRA_SESSION = "session"
        const val ACTION_STOP = "dev.dickey.hearth.STOP"
        const val ACTION_END_LIVE = "dev.dickey.hearth.END_LIVE"
        /** The chat a notification was tapped for, once: a rotation after that must not open it again. */
        fun takeSession(i: Intent?): String? = i?.getStringExtra(EXTRA_SESSION)?.also { i.removeExtra(EXTRA_SESSION) }
    }

    /** The name of the profile a chat belongs to, shown small beside the app's name. Null = say nothing (one profile, or unknown). */
    @Volatile var profileOf: (sessionId: String?) -> String? = { null }

    /** The chat and the profile a reply typed under this session's notification goes to. Null = no reply is offered. */
    @Volatile var replyIn: (sessionId: String) -> Pair<String, String>? = { null }

    private fun replyAction(to: ReplyTo): NotificationCompat.Action {
        val tap = PendingIntent.getBroadcast(ctx, "reply:${to.noteId}".hashCode(), ReplyReceiver.write(Intent(ctx, ReplyReceiver::class.java).setAction(ReplyReceiver.ACTION_REPLY), to),
            // Android puts the typed text into this intent, so it has to be one that can be added to. It names the receiver, which nobody outside the app can call.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Action.Builder(0, "Reply", tap).setAuthenticationRequired(true).setAllowGeneratedReplies(false).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(androidx.core.app.RemoteInput.Builder(ReplyReceiver.KEY_TEXT).setLabel("Message").build()).build()
    }
    private fun NotificationCompat.Builder.reply(sessionId: String, title: String, noteId: Int, asked: dev.dickey.hearth.model.Asked? = null) = apply {
        replyIn(sessionId)?.let { (chat, profile) -> addAction(replyAction(ReplyTo(chat, profile, title, java.util.UUID.randomUUID().toString(), noteId, asked))) }
    }

    override fun replyState(to: ReplyTo, line: String, sent: Boolean) {
        if (!canPost()) return
        val nm = NotificationManagerCompat.from(ctx)
        // A question still waits when the reply did not go: its answers stay.
        if (to.asked != null && !sent) return nm.notify(to.noteId, questionNotification(to.title, to.asked, line, silent = false, titled = true))
        val n = NotificationCompat.Builder(ctx, if (to.asked != null) CH_ASK else CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(to.title).setContentText(line).setStyle(NotificationCompat.BigTextStyle().bigText(line)).setAutoCancel(true).setSilent(sent || line == NotifyLogic.SENDING).setContentIntent(open(to.chat)).setSubText(profileOf(to.chat))
        if (sent) n.setTimeoutAfter(4_000)
        nm.notify(to.noteId, n.build())
    }

    init {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RUNS, ctx.getString(R.string.channel_runs), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, ctx.getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_ASK, ctx.getString(R.string.channel_ask), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_LISTEN, ctx.getString(R.string.channel_listen), NotificationManager.IMPORTANCE_LOW))
    }

    private fun open(sessionId: String?): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (sessionId != null) i.putExtra(EXTRA_SESSION, sessionId)
        return PendingIntent.getActivity(ctx, sessionId.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun running(sessionId: String?, title: String, text: String): Notification {
        val stop = PendingIntent.getService(ctx, 7, Intent(ctx, RunService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_SESSION, sessionId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(ctx, CH_RUNS)
            .setSmallIcon(R.drawable.ic_stat_hearth).setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(sessionId)).setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(0, "Stop", stop).build()
    }

    /** The lasting notification of a live chat: tap to return, End to hang up. */
    fun live(): Notification {
        val end = PendingIntent.getService(ctx, 8, Intent(ctx, LiveService::class.java).setAction(ACTION_END_LIVE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(ctx, CH_RUNS)
            .setSmallIcon(R.drawable.ic_stat_hearth).setContentTitle("Hearth").setContentText("Live chat")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(null)).setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, "End", end).build()
    }

    fun updateRunning(n: Notification) { if (canPost()) NotificationManagerCompat.from(ctx).notify(ID_RUN, n) }

    /** The lasting "Hearth is listening" notification of the background connection. Quiet, no sound, no badge. */
    fun listening(): Notification = NotificationCompat.Builder(ctx, CH_LISTEN)
        .setSmallIcon(R.drawable.ic_stat_hearth).setContentTitle("Hearth is listening")
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false).setContentIntent(open(null)).setCategory(NotificationCompat.CATEGORY_SERVICE).build()

    override fun automation(sessionId: String, name: String, text: String) = done(sessionId, name.ifBlank { "Automation" }, text)

    // Without the command there is nothing whole to show: Open and Deny.
    override fun approval(sessionId: String, approvalId: String, summary: String) = approvalIn("", sessionId, approvalId, summary)
    override fun approvalIn(project: String, sessionId: String, approvalId: String, summary: String) = approvalAsk(project, sessionId, approvalId, ApprovalNote(summary, "", false))
    override fun approvalAsk(project: String, sessionId: String, approvalId: String, note: ApprovalNote) {
        if (!canPost()) return
        NotificationManagerCompat.from(ctx).notify(approvalId.hashCode(), approvalNotification(project, sessionId, approvalId, note))
    }

    /**
     * Allow is offered only for a whole command, and only on an unlocked phone (it asks to unlock first).
     * Otherwise the buttons are Open and Deny. Deny never needs the phone unlocked.
     */
    fun approvalNotification(project: String, sessionId: String, approvalId: String, note: ApprovalNote): Notification {
        fun act(action: String, code: Int) = PendingIntent.getBroadcast(ctx, approvalId.hashCode() + code,
            Intent(ctx, ApprovalReceiver::class.java).setAction(action).putExtra(EXTRA_APPROVAL, approvalId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val (text, whole) = if (note.canAllow) dev.dickey.hearth.feature.chat.ApprovalText.noteText(note.command) else note.summary to note.summary
        val first = if (note.canAllow) NotificationCompat.Action.Builder(0, "Allow", act(ACTION_ALLOW, 1)).setAuthenticationRequired(true).build()
            else NotificationCompat.Action.Builder(0, "Open", open(sessionId)).build()
        return NotificationCompat.Builder(ctx, CH_ASK).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(NotifyLogic.approvalTitle(project)).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(whole))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setAutoCancel(true).setContentIntent(open(sessionId)).setSubText(profileOf(sessionId))
            .addAction(first).addAction(0, "Deny", act(ACTION_DENY, 2)).build()
    }

    override fun clearApproval(approvalId: String) { NotificationManagerCompat.from(ctx).cancel(approvalId.hashCode()) }

    override fun question(project: String, a: dev.dickey.hearth.model.Asked, note: String?, silent: Boolean) {
        if (canPost()) NotificationManagerCompat.from(ctx).notify(questionId(a.q.id), questionNotification(project, a, note, silent))
    }

    /** The answers are buttons, behind the lock screen like Allow: an answer sets the agent to work. */
    fun questionNotification(project: String, a: dev.dickey.hearth.model.Asked, note: String? = null, silent: Boolean = false, titled: Boolean = false): Notification {
        val title = if (titled) project else NotifyLogic.questionTitle(project)
        val (labels, more) = NotifyLogic.questionButtons(a.q.answers)
        val text = NotifyLogic.questionText(a.q, note)
        val b = NotificationCompat.Builder(ctx, CH_ASK).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(title).setContentText(note ?: dev.dickey.hearth.feature.chat.ApprovalText.visible(a.q.question)).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(silent).setContentIntent(open(a.q.chatId)).setSubText(profileOf(a.q.chatId))
        labels.forEachIndexed { i, label ->
            val tap = PendingIntent.getBroadcast(ctx, "question:${a.q.id}:$i".hashCode(), QuestionReceiver.write(Intent(ctx, QuestionReceiver::class.java).setAction(QuestionReceiver.ACTION_ANSWER), a, label), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(NotificationCompat.Action.Builder(0, dev.dickey.hearth.feature.chat.ApprovalText.visible(label), tap).setAuthenticationRequired(true).build())
        }
        // Not beside a reply that has just failed: that text waits in the chat, and typing it again would make two of it.
        if (!titled && NotifyLogic.replyFits(a.q.answers)) b.reply(a.q.chatId, title, questionId(a.q.id), a)
        if (more) b.addAction(NotificationCompat.Action.Builder(0, "Open", open(a.q.chatId)).build())
        return b.build()
    }

    override fun clearQuestion(questionId: String) { NotificationManagerCompat.from(ctx).cancel(questionId(questionId)) }

    override fun questionSettled(project: String, a: dev.dickey.hearth.model.Asked, line: String) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_ASK).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(NotifyLogic.questionTitle(project)).setContentText(line).setStyle(NotificationCompat.BigTextStyle().bigText(line)).setAutoCancel(true).setSilent(true).setContentIntent(open(a.q.chatId)).setSubText(profileOf(a.q.chatId)).build()
        NotificationManagerCompat.from(ctx).notify("question-settled:${a.q.id}".hashCode(), n)
    }

    override fun reminder(w: dev.dickey.hearth.data.WaitingReminder, silent: Boolean) {
        if (canPost()) NotificationManagerCompat.from(ctx).notify(reminderId(w.chat.id), reminderNotification(w, silent))
    }
    /** The reminder's own words, whole. A reply goes into its chat: "again on Monday". */
    fun reminderNotification(w: dev.dickey.hearth.data.WaitingReminder, silent: Boolean = false, now: Long = System.currentTimeMillis()): Notification {
        val text = dev.dickey.hearth.feature.inbox.InboxLogic.reminderText(w.reminder, now)
        return NotificationCompat.Builder(ctx, CH_ASK).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle("Reminder").setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setWhen(w.reminder.at).setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setAutoCancel(true).setSilent(silent).setContentIntent(open(w.chat.id)).setSubText(profileOf(w.chat.id))
            .reply(w.chat.id, "Reminder", reminderId(w.chat.id)).build()
    }
    override fun clearReminder(chat: String) { NotificationManagerCompat.from(ctx).cancel(reminderId(chat)) }
    private fun reminderId(chat: String) = "reminder:$chat".hashCode()

    private fun questionId(id: String) = "question:$id".hashCode()

    override fun project(key: String, chatId: String?, title: String, text: String) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(open(chatId)).setSubText(profileOf(chatId)).build()
        NotificationManagerCompat.from(ctx).notify(("project:$key").hashCode(), n)
    }

    override fun done(sessionId: String, title: String, text: String) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(title).setContentText(text.ifEmpty { "Finished" }).setAutoCancel(true).setContentIntent(open(sessionId)).setSubText(profileOf(sessionId)).reply(sessionId, title, sessionId.hashCode()).build()
        NotificationManagerCompat.from(ctx).notify(sessionId.hashCode(), n)
    }

    override fun donePicture(sessionId: String, title: String, text: String, picture: android.graphics.Bitmap) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth).setLargeIcon(picture)
            .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as android.graphics.Bitmap?))
            .setContentTitle(title).setContentText(text.ifEmpty { "Picture" }).setAutoCancel(true).setContentIntent(open(sessionId)).setSubText(profileOf(sessionId)).reply(sessionId, title, sessionId.hashCode()).build()
        NotificationManagerCompat.from(ctx).notify(sessionId.hashCode(), n)
    }

    private fun canPost() = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
