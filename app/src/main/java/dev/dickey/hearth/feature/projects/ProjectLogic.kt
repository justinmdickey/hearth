package dev.dickey.hearth.feature.projects

import dev.dickey.hearth.model.ChangeTotals
import dev.dickey.hearth.model.CheckStatus
import dev.dickey.hearth.model.CheckSummary
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectChecks
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.model.ShipRun
import dev.dickey.hearth.model.ShipStep
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** How a line of state is drawn. [Act] and [Live] are the only accent-coloured ones; [Bad] is the error colour; [Good] the green dot. */
enum class Tone { Quiet, Act, Live, Bad, Good }

data class StateLine(val text: String, val tone: Tone = Tone.Quiet)

/** Every sentence the projects screens say about a project, in one place and without a screen. */
object ProjectLogic {
    /** "12:46 AM". Times shown to people are 12-hour. */
    fun clock(at: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val z = Instant.ofEpochMilli(at).atZone(zone); val h = z.hour
        return "${(h % 12).let { if (it == 0) 12 else it }}:${"%02d".format(z.minute)} ${if (h < 12) "AM" else "PM"}"
    }

    /** "today", "yesterday", "Tuesday" within a week, else "Dec 19" (with the year when it is another one). */
    fun day(at: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String {
        val d = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val days = java.time.temporal.ChronoUnit.DAYS.between(d, today)
        return when {
            days <= 0 -> "today"
            days == 1L -> "yesterday"
            days < 7 -> d.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
            else -> d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH) + " " + d.dayOfMonth + if (d.year != today.year) ", ${d.year}" else ""
        }
    }

    /** "Sunday", "today", "Dec 19": the day with "on" only where English wants it. */
    fun onDay(at: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String = day(at, today, zone).let { if (it == "today" || it == "yesterday") it else "on $it" }

    /** "now", "4 min", "2 hr", "3 days": how long something has been going on. */
    fun span(ms: Long): String {
        val min = ms / 60_000
        return when {
            min < 1 -> "just now"
            min < 60 -> "$min min"
            min < 60 * 24 -> "${min / 60} hr"
            else -> (min / (60 * 24)).let { if (it == 1L) "1 day" else "$it days" }
        }
    }

    fun files(n: Int) = if (n == 1) "1 file" else "$n files"

    /** A plain folder: no repo, no checks, never shipped and no ship run. Its changes are nobody's to ship, so nothing calls it ready. */
    fun nothingToShip(p: Project) = p.repo == null && p.checks.source == "none" && p.lastShipped == null && p.ship == null
    /** The state to show: "ready to ship" only where there is something to ship. */
    fun shownState(p: Project): ProjectState = if (p.state == ProjectState.ReadyToShip && nothingToShip(p)) ProjectState.Idle else p.state

    /** The second line of a project's row in the side menu. */
    fun stateLine(p: Project, now: Long = System.currentTimeMillis(), today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): StateLine {
        if (p.archived) return StateLine("Archived")
        return when (shownState(p)) {
            ProjectState.Cloning -> {
                val c = p.clone
                if (c?.failed == true) StateLine("Needs you · download failed", Tone.Act)
                else StateLine("Downloading" + (c?.percent?.let { " · $it%" } ?: ""), Tone.Live)
            }
            ProjectState.Working -> {
                val ship = p.ship
                if (ship != null && ship.running) {
                    val at = ship.steps.indexOfFirst { it.status == "running" }.let { if (it >= 0) it + 1 else ship.steps.count { st -> st.status == "done" || st.status == "skipped" } + 1 }
                    StateLine("Shipping" + if (ship.steps.isNotEmpty()) " · step ${at.coerceAtMost(ship.steps.size)} of ${ship.steps.size}" else "", Tone.Live)
                }
                else StateLine("Working" + (p.stateSince?.let { since -> (now - since).takeIf { it >= 60_000 }?.let { " · " + span(it) } } ?: ""), Tone.Live)
            }
            // "Needs you" always says why.
            ProjectState.NeedsYou -> when (p.stateDetail) {
                "clone_failed" -> StateLine("Needs you · download failed", Tone.Act)
                "ship_failed", "ship_interrupted" -> StateLine("Needs you · shipping failed", Tone.Act)
                "ship_stopped" -> StateLine("Needs you · shipping stopped", Tone.Act)
                "checks_failed" -> StateLine("Needs you · checks failed", Tone.Act)
                else -> StateLine("Needs you · waiting for your OK", Tone.Act)
            }
            ProjectState.ReadyToShip -> StateLine("Ready to ship", Tone.Act)
            ProjectState.Idle -> {
                val shipped = p.lastShipped; val worked = p.lastWorkedAt
                when {
                    shipped != null && (p.changes?.files ?: 0) == 0 && (worked == null || shipped.at >= worked) -> StateLine("Shipped ${shipped.version} · " + day(shipped.at, today, zone).replaceFirstChar { it.uppercase() })
                    worked != null -> StateLine("Last worked " + onDay(worked, today, zone))
                    else -> StateLine("New · no changes yet")
                }
            }
        }
    }

    /** Most urgent first: needs you, ready to ship, working, downloading, then the latest activity. */
    fun order(projects: List<Project>): List<Project> = projects.sortedWith(
        compareBy<Project> { when (shownState(it)) { ProjectState.NeedsYou -> 0; ProjectState.ReadyToShip -> 1; ProjectState.Working -> 2; ProjectState.Cloning -> 3; ProjectState.Idle -> 4 } }
            .thenByDescending { maxOf(it.lastWorkedAt ?: 0L, it.updatedAt, it.createdAt) }.thenBy { it.id })

    /** The side menu shows this many; the rest are behind "All projects". */
    const val MENU_PROJECTS = 5

    /** Archive is off while something runs in the project. */
    fun canArchive(p: Project) = !p.archived && p.state != ProjectState.Working && !(p.state == ProjectState.Cloning && p.clone?.failed != true) && p.ship?.running != true

    /** Turning back into chats is not offered for a download that never finished: it has no chats, and the server refuses. */
    fun canToChats(p: Project, features: dev.dickey.hearth.model.ServerFeatures) = features.projectToChats && p.state != ProjectState.Cloning && p.clone?.failed != true && p.stateDetail != "clone_failed"
    /** What happens to the chats and the files, before the person agrees. */
    fun toChatsAsk(p: Project): String = when (p.chatCount) {
        0 -> "There are no chats in it."
        1 -> "Its chat moves to Chats with everything in it."
        else -> "Its ${p.chatCount} chats move to Chats with everything in them."
    } + " The files stay on the server." + if (p.archived) "" else " The project goes to the archive."
    fun toChatsDone(p: Project, moved: Int): String = when (moved) { 0 -> "${p.name} archived"; 1 -> "1 chat moved to Chats"; else -> "$moved chats moved to Chats" }

    /** What the person should know about a chat's files before it becomes a project. */
    fun fileNotes(d: dev.dickey.hearth.model.ProjectDraft?): List<String> = listOfNotNull(
        "The AGENTS.md this chat wrote is not brought along. The project has its own.".takeIf { d?.filesAgents != null },
        "There may be files Hearth can't see. Those are not brought along.".takeIf { d?.filesComplete == false },
    )

    /** A search of the side menu: projects whose name matches, then archived ones that do. A project is never in both. */
    fun search(query: String, all: List<Project>, archived: List<Project>): Pair<List<Project>, List<Project>> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList<Project>() to emptyList()
        val live = all.filter { !it.archived && it.name.contains(q, ignoreCase = true) }
        val ids = live.map { it.id }.toSet()
        return live to (archived + all.filter { it.archived }).filter { it.id !in ids && it.name.contains(q, ignoreCase = true) }.distinctBy { it.id }
    }

    /** The card on a project whose repo could not be made. */
    fun repoNotMade(said: String, trying: Boolean = false) = "The project was made, the GitHub repo was not. " + said.trim() + if (trying) " Trying again\u2026" else ""

    /** The project's files are on the server: not still downloading, and not a download that failed. */
    fun hasFiles(p: Project) = p.state != ProjectState.Cloning && p.clone == null
    /** A chat needs files to work in, and an archived project runs nothing. */
    fun canNewChat(p: Project) = !p.archived && hasFiles(p)
    /** Checks are shown where they can run. */
    fun showsChecks(p: Project) = !p.archived && hasFiles(p)

    /** The starter AGENTS.md. The server reads commands from the fenced blocks under the last two headings. */
    fun starterAgents(name: String) = "# $name\n\n## How to work here\n\n\n## Checks\n\n```sh\n```\n\n## How to ship\n\n```sh\n```\n"

    /** "5 files changed", or what is true when there are none. Null totals = not known yet: never "No changes". */
    fun changesLine(t: ChangeTotals?): String = when {
        t == null -> "Changes not read yet"
        t.files == 0 -> "No changes"
        else -> files(t.files) + " changed"
    }

    /** Under the project's name in a chat's header: the chat, then what is going on. */
    fun subtitle(p: Project, chatTitle: String?, chatIsNew: Boolean): String {
        val what = run {
            val ship = p.ship
            when {
                ship != null && ship.running -> "shipping" + (ship.version?.let { " $it" } ?: "")
                p.state == ProjectState.NeedsYou && p.stateDetail == "ship_stopped" -> "shipping stopped"
                p.state == ProjectState.NeedsYou && (p.stateDetail == "ship_failed" || p.stateDetail == "ship_interrupted") -> "shipping failed"
                p.state == ProjectState.NeedsYou && p.stateDetail == "checks_failed" -> "checks failed"
                p.state == ProjectState.Cloning -> if (p.clone?.failed == true) "download failed" else "downloading"
                p.changes == null -> null
                // How many files changed is on the project page.
                p.changes.files > 0 -> null
                else -> "nothing changed yet"
            }
        }
        val who = when {
            chatIsNew && p.chatCount == 0 -> "New project"
            chatIsNew -> "New chat"
            else -> chatTitle?.takeIf { it.isNotBlank() } ?: "Chat"
        }
        if (chatIsNew && p.chatCount == 0 && (what == null || what == "nothing changed yet")) return "New project · no chats yet"
        return if (what == null) who else "$who · $what"
    }

    /** The checks row. Unknown is said as unknown; it is never the passed line. */
    fun checksLine(status: CheckStatus, summary: String?, source: String = "command", stale: Boolean = false): StateLine {
        val tail = summary?.let { " · $it" } ?: ""
        return when {
            stale && status != CheckStatus.Running -> StateLine("Checks are out of date · files changed since", Tone.Quiet)
            status == CheckStatus.Passed -> StateLine("Checks passed$tail", Tone.Good)
            status == CheckStatus.Failed -> StateLine("Checks failed$tail", Tone.Bad)
            status == CheckStatus.Running -> StateLine("Checks running$tail", Tone.Live)
            source == "none" -> StateLine("No checks set up", Tone.Quiet)
            else -> StateLine("Checks not run yet", Tone.Quiet)
        }
    }
    fun checksLine(c: CheckSummary) = checksLine(c.status, c.summary, c.source)
    fun checksLine(c: ProjectChecks) = checksLine(c.status, c.summary, c.source, c.stale)

    /** One word for the project page's Checks row. */
    fun checksWord(c: CheckSummary): StateLine = when (c.status) {
        CheckStatus.Passed -> StateLine("Passed", Tone.Good)
        CheckStatus.Failed -> StateLine("Failed", Tone.Bad)
        CheckStatus.Running -> StateLine("Running", Tone.Live)
        CheckStatus.Unknown -> StateLine(if (c.source == "none") "Not set up" else "Not run yet")
    }

    /** May the Ship button be pressed? Only with changes, passed checks and nothing running. Unknown checks keep it off. */
    fun canAskToShip(p: Project): Boolean = !p.archived && p.state != ProjectState.Cloning && p.ship?.running != true && p.checks.status == CheckStatus.Passed && (p.changes?.files ?: 0) > 0

    /** Why Ship is off, in one line; null when it is on. */
    fun shipOffReason(p: Project): String? = when {
        p.archived -> "This project is archived. Restore it to ship."
        p.ship?.running == true -> null
        p.state == ProjectState.Cloning -> "Ship is off until the download finishes."
        p.changes == null -> "Ship is off until the changes are read."
        p.changes.files == 0 -> "Nothing to ship yet."
        p.checks.status == CheckStatus.Failed -> "Ship stays off until the checks pass."
        p.checks.status == CheckStatus.Running -> "Ship is off while the checks run."
        p.checks.status == CheckStatus.Unknown -> if (p.checks.source == "none") "Ship is off: this project has no checks set up." else "Ship is off until the checks have run."
        else -> null
    }

    /** The head line of a ship card. */
    fun shipTitle(run: ShipRun, zone: ZoneId = ZoneId.systemDefault()): StateLine {
        val v = run.version?.let { " $it" } ?: ""
        return when (run.status) {
            "running" -> StateLine(if (run.stopRequested) "Stopping$v" else "Shipping$v", Tone.Live)
            "done" -> StateLine("Shipped$v" + (run.finishedAt?.let { " · " + clock(it, zone) } ?: ""), Tone.Good)
            "failed" -> StateLine("Ship failed$v", Tone.Bad)
            "stopped" -> StateLine("Ship stopped$v", Tone.Quiet)
            "interrupted" -> StateLine("Ship was cut short$v", Tone.Bad)
            else -> StateLine("Ship: ${run.status}$v", Tone.Quiet)
        }
    }

    /** What to do after a ship that did not finish. */
    fun shipNext(run: ShipRun): String? = when (run.status) {
        "failed" -> "Nothing after the failed step ran. Read the step, fix it in the chat, then ship again."
        "stopped" -> "You stopped it. Steps already done stay done; ship again to carry on."
        "interrupted" -> "The server restarted while shipping. Check the steps, then ship again."
        else -> null
    }

    /** A step's mark: done, running, failed, skipped or waiting. An unknown status is waiting, never done. */
    fun stepTone(s: ShipStep): Tone = when (s.status) { "done" -> Tone.Good; "running" -> Tone.Live; "failed" -> Tone.Bad; else -> Tone.Quiet }
    fun stepWord(s: ShipStep): String = when (s.status) { "done" -> "Done"; "running" -> "Running"; "failed" -> "Failed"; "skipped" -> "Skipped"; else -> "Waiting" }

    /** A name the server will take: 1 to 60 characters once trimmed. Returns what to say, or null when fine. */
    fun nameProblem(name: String): String? = name.trim().let { if (it.isEmpty()) "Give it a name" else if (it.length > 60) "Keep the name under 60 characters" else null }

    /** "GitHub", "Forgejo" or the word as given. */
    fun sourceName(source: String) = when (source) { "github" -> "GitHub"; "forgejo" -> "Forgejo"; "other" -> "Git"; else -> source.replaceFirstChar { it.uppercase() } }

    /** The project page's chats: what the page call returned, kept fresh by the chat list (which wins), newest first. A chat that moved to another project or was deleted leaves. */
    fun pageChats(fromPage: List<dev.dickey.hearth.data.ChatSummary>?, fromList: List<dev.dickey.hearth.data.ChatSummary>, projectId: String): List<dev.dickey.hearth.data.ChatSummary> {
        val live = fromList.filter { it.projectId == projectId }
        val known = fromList.map { it.id }.toSet()
        val rest = fromPage.orEmpty().filter { it.id !in known }
        return (live + rest).filter { it.deletedAt == null }.sortedWith(compareByDescending<dev.dickey.hearth.data.ChatSummary> { it.lastAt }.thenBy { it.id })
    }

    /** "GitHub · private · changed Sunday". */
    fun repoLine(r: dev.dickey.hearth.model.RepoItem, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String =
        listOfNotNull(sourceName(r.source), if (r.private) "private" else "public", r.updatedAt?.let { "changed " + day(it, today, zone) }).joinToString(" · ")

    /** What to say for the sources that could not be searched; empty when all are fine. */
    fun sourceNotes(sources: List<dev.dickey.hearth.model.RepoSource>): List<String> = sources.filter { it.status != "ok" }.map { s ->
        s.message?.takeIf { it.isNotBlank() }?.let { m -> if (m.contains(s.name, ignoreCase = true)) m else "${s.name}: $m" } ?: if (s.status == "not_signed_in") "${s.name} is not signed in for this profile. It is added on the server." else "${s.name} couldn't be searched. Try again."
    }

    /** The folder name the server will most likely make from [name]: shown as a preview, the server decides. */
    fun slug(name: String): String = name.trim().lowercase(Locale.ENGLISH).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60)

    /** "Personal / recipe-box" for a name being typed, from the draft's label. */
    fun folderPreview(draftLabel: String, draftName: String, name: String): String {
        if (name.trim() == draftName.trim() || !draftLabel.contains(" / ")) return draftLabel
        return draftLabel.substringBeforeLast(" / ") + " / " + slug(name).ifEmpty { "…" }
    }
}
