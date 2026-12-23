package dev.dickey.hearth.feature.profiles

import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.model.AccessLogin
import dev.dickey.hearth.model.AccessProvider
import dev.dickey.hearth.model.LimitWindow
import dev.dickey.hearth.model.ModelInfo
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** One provider on the profile page: what it says under its name, and whether its switch can be moved. */
data class AccessRow(val id: String, val title: String, val line: String, val tone: Tone, val on: Boolean, val canSwitch: Boolean, val spoken: String, val switchLabel: String)
data class LimitUi(val title: String, val used: String, val fraction: Float?, val resets: String?, val spoken: String)

/** Every sentence of "Models and logins", without a screen. Nothing here decides access: the server does. */
object AccessLogic {
    const val FOOT = "A provider that is off can\u2019t be used by any chat in this profile. Only you can change these switches; nothing in a chat can."
    const val CLAUDE_FOOT = "One Claude account for the whole server. Its limits and its sign-in are the same in every profile; only the switch at the top is this profile\u2019s own."
    const val CLAUDE_FOOT_CONNECTORS = "One Claude account for the whole server. Its limits and its sign-in are the same in every profile; the switches are this profile\u2019s own."
    const val NO_SIGN_IN = "Sign in once on the server. It can\u2019t be done from the phone."

    private fun plural(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"
    private fun weekday(at: Long, zone: ZoneId, style: TextStyle) = Instant.ofEpochMilli(at).atZone(zone).dayOfWeek.getDisplayName(style, Locale.US)
    private fun days(at: Long, now: Long, zone: ZoneId) = ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), Instant.ofEpochMilli(at).atZone(zone).toLocalDate()).toInt()

    /** "back 3:40 AM" today, "back Thu 9:00 AM" on another day. */
    fun back(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        "back " + (if (days(at, now, zone) == 0) "" else weekday(at, zone, TextStyle.SHORT) + " ") + ProjectLogic.clock(at, zone)

    /** "Sign-in ends in 3 days" / "tomorrow" / "today"; null when it is more than a week away, unknown, or already past (the server then says not signed in). */
    fun endsSoon(expiresAt: Long?, now: Long, zone: ZoneId = ZoneId.systemDefault()): String? {
        expiresAt ?: return null
        if (expiresAt < now) return null
        return when (val d = days(expiresAt, now, zone)) { 0 -> "Sign-in ends today"; 1 -> "Sign-in ends tomorrow"; in 2..7 -> "Sign-in ends in $d days"; else -> null }
    }

    /** "Jan 17 · in 25 days". */
    fun endsOn(expiresAt: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val d = Instant.ofEpochMilli(expiresAt).atZone(zone).toLocalDate()
        val n = days(expiresAt, now, zone)
        val day = d.month.getDisplayName(TextStyle.SHORT, Locale.US) + " " + d.dayOfMonth + (if (d.year != Instant.ofEpochMilli(now).atZone(zone).year) ", ${d.year}" else "")
        return day + " · " + when { n < 0 -> "ended"; n == 0 -> "today"; n == 1 -> "tomorrow"; else -> "in $n days" }
    }

    private fun claudeLine(p: AccessProvider, now: Long, zone: ZoneId): Pair<String, Tone> {
        val a = p.account
        return when {
            p.status == "unavailable" -> (p.message?.takeIf { it.isNotBlank() } ?: "Not installed on the server") to Tone.Quiet
            p.status == "not_signed_in" || a?.signedIn == false -> "Not signed in" to Tone.Bad
            p.status == "unreachable" -> "Not answering right now" to Tone.Act
            a?.windows?.exhausted == "weekly" -> ("This week\u2019s limit is used up" + (a.windows.weekly?.resetsAt?.let { " · " + back(it, now, zone) } ?: "")) to Tone.Act
            a?.windows?.exhausted == "fiveHour" -> ("The 5-hour limit is used up" + (a.windows.fiveHour?.resetsAt?.let { " · " + back(it, now, zone) } ?: "")) to Tone.Act
            endsSoon(a?.expiresAt, now, zone) != null -> endsSoon(a?.expiresAt, now, zone)!! to Tone.Act
            !p.enabled -> "" to Tone.Quiet
            else -> (if (a?.shared == true) "Signed in · one account for every profile" else "Signed in") to Tone.Quiet
        }
    }

    fun row(p: AccessProvider, profile: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): AccessRow {
        val claude = p.kind == "claude"
        val (line, tone) = when {
            claude -> claudeLine(p, now, zone)
            p.status == "unavailable" -> (p.message?.takeIf { it.isNotBlank() } ?: "Can\u2019t be used on this server") to Tone.Quiet
            p.status == "no_key" -> "No key saved" to Tone.Quiet
            p.status == "not_signed_in" -> "Not signed in" to Tone.Bad
            p.status == "unreachable" -> "Not answering right now" to Tone.Act
            !p.enabled -> "" to Tone.Quiet
            p.id == "llm-collective" -> (plural(p.modelCount, "model") + " · on your server") to Tone.Quiet
            p.keyHint != null -> (plural(p.modelCount, "model") + " · key ends " + p.keyHint.takeLast(4)) to Tone.Quiet
            else -> plural(p.modelCount, "model") to Tone.Quiet
        }
        // Off is said even when there is something else to say: the switch is the first thing the row is about.
        val shown = when { p.enabled -> line; line.isEmpty() -> "Off in $profile"; else -> "Off in $profile · $line" }
        val can = p.status != "unavailable" || p.enabled
        return AccessRow(p.id, p.name, shown, tone, p.enabled, can, "${p.name}. ${shown.replace(" · ", ", ")}. Opens details.", "Use ${p.name} in $profile")
    }

    fun loginLine(l: AccessLogin): Pair<String, Tone> = when (l.status) {
        "signed_in" -> (l.account?.takeIf { it.isNotBlank() } ?: "Signed in") to Tone.Good
        "error" -> "Not working" to Tone.Bad
        else -> "Not set up" to Tone.Quiet
    }
    fun loginDetail(l: AccessLogin): String = l.message?.takeIf { it.isNotBlank() } ?: when (l.status) {
        "signed_in" -> "Signed in" + (l.account?.let { " as $it" } ?: "") + ". ${l.usedFor ?: "Used for adding and shipping repos"}."
        "error" -> "${l.name} didn\u2019t accept the saved login. It is fixed on the server."
        else -> "Not set up. It is added on the server."
    }

    fun switchedOff(provider: String, profile: String, chats: Int): String =
        "$provider is off in $profile." + when (chats) { 0 -> ""; 1 -> " 1 chat was using it."; else -> " $chats chats were using it." }
    fun blockedDefault(model: String?) = (model?.takeIf { it.isNotBlank() } ?: "The model new chats start with") + " is switched off. Pick another."
    fun switchFailed(offline: Boolean, message: String?) = if (offline) "Couldn\u2019t change the switch: no connection. It is as it was." else (message?.takeIf { it.isNotBlank() } ?: "Couldn\u2019t change the switch. It is as it was.")

    fun limit(title: String, w: LimitWindow?, zone: ZoneId = ZoneId.systemDefault()): LimitUi? {
        w ?: return null
        val used = w.usedPercent?.let { "$it% used" } ?: if (w.exhausted) "Used up" else "Not known yet"
        val resets = w.resetsAt?.let { "Starts again ${weekday(it, zone, TextStyle.FULL)} at ${ProjectLogic.clock(it, zone)}" }
        return LimitUi(title, used, w.usedPercent?.let { it / 100f }, resets, listOfNotNull(title, w.usedPercent?.let { "$it percent used" } ?: used.lowercase(), resets?.replaceFirstChar { it.lowercase() }).joinToString(", "))
    }

    /** Why the chat's own model cannot answer now, for the line above the message box; null when it can (or the server did not say). */
    fun chatBlocked(m: ModelInfo?, provider: String, profile: String): String? {
        if (m == null || m.usable != false) return null
        return when (m.reasonCode) {
            "off_for_profile" -> "$provider is switched off for $profile."
            "no_key" -> "$provider has no key saved."
            "not_signed_in" -> "Claude isn\u2019t signed in on the server."
            "unreachable" -> null // The server still lets a message through; its own failure says so.
            else -> m.reason?.takeIf { it.isNotBlank() } ?: "$provider can\u2019t be used right now."
        }?.let { "$it Pick another model to carry on." }
    }

    fun today(): LocalDate = LocalDate.now()
}
