package dev.dickey.hearth.feature.projects

import dev.dickey.hearth.model.ChangeBase
import dev.dickey.hearth.model.ChangeTotals
import dev.dickey.hearth.model.ChangedFile
import dev.dickey.hearth.model.CheckStatus
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectChanges
import dev.dickey.hearth.model.ProjectChecks
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.model.ShipRun
import dev.dickey.hearth.model.ShipStep
import dev.dickey.hearth.model.TestBuild
import java.time.ZoneId
import java.util.Locale

/** One drawn piece of a file's changes. */
sealed interface DiffPiece {
    /** "Lines 12 to 24": where the next lines are in the file as it is now. */
    data class Place(val label: String) : DiffPiece
    /** "41 lines not changed" between two places. */
    data class Gap(val lines: Int) : DiffPiece { val label get() = if (lines == 1) "1 line not changed" else "${ChangesLogic.num(lines)} lines not changed" }
    data class Line(val sign: Char, val text: String) : DiffPiece
}

/** The quiet line above the message box of a project chat. [bad] is the part that failed: the only words in the error colour. */
data class ChatLineUi(val text: String, val bad: String? = null)

/** What the project page offers for the changes: Ship, Set up shipping or Fix the checks, [note] why Ship is not there, or a ship [run] that is going on or did not finish. */
data class ShipOffer(val ship: Boolean = false, val setUpShipping: Boolean = false, val fix: Boolean = false, val note: String? = null, val run: ShipRun? = null)
data class TestBuildRow(val text: String, val tone: Tone, val installUrl: String? = null)

/** The line above the message box, the diff pages and a ship run, as sentences and lists. No screen. */
object ChangesLogic {
    fun num(n: Int): String = String.format(Locale.US, "%,d", n)

    /** Most changed lines first; files that are not text last. */
    fun order(files: List<ChangedFile>): List<ChangedFile> = files.sortedWith(compareBy<ChangedFile> { it.binary }.thenByDescending { it.additions + it.deletions }.thenBy { it.path })

    fun fileName(path: String) = path.trimEnd('/').substringAfterLast('/')
    /** "screens/" or "top folder". */
    fun folder(path: String) = path.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "top folder" else "$it/" }

    fun tag(f: ChangedFile): String? = when {
        f.status == "added" || f.status == "untracked" -> "New"
        f.status == "deleted" -> "Deleted"
        f.status == "renamed" -> "Renamed"
        f.binary -> "Not text"
        else -> null
    }
    /** Under a file's name in the list. */
    fun fileLine(f: ChangedFile): String = folder(f.path) + if (f.status == "renamed" && f.oldPath != null) " · was " + fileName(f.oldPath) else ""
    fun counts(f: ChangedFile): String = if (f.binary) "" else "+${num(f.additions)} \u2212${num(f.deletions)}"
    fun spokenFile(f: ChangedFile): String = fileName(f.path) + ", in " + folder(f.path).trimEnd('/') + (tag(f)?.let { ", ${it.lowercase()}" } ?: "") +
        (if (f.binary) "" else ", ${f.additions} lines added, ${f.deletions} removed") + ". Opens the changes."

    fun listSubtitle(name: String, t: ChangeTotals) = "$name · ${ProjectLogic.files(t.files)} · +${num(t.additions)} \u2212${num(t.deletions)}"

    private fun where(source: String?) = when (source) { "github" -> "GitHub"; "forgejo" -> "Forgejo"; null, "" -> "the server it came from"; else -> source.replaceFirstChar { it.uppercase() } }
    /** What the files were compared with, and when. Null when there is nothing to compare with. */
    fun footer(base: ChangeBase?, at: Long?, source: String?, zone: ZoneId = ZoneId.systemDefault()): String? {
        val t = at?.let { " · " + ProjectLogic.clock(it, zone) } ?: ""
        return when (base?.kind) {
            "default-branch" -> "Compared with the main copy$t"
            "upstream" -> "Compared with the copy on ${where(source)}$t"
            "head" -> "Changes since the last save point$t"
            else -> null
        }
    }

    /** The second line of a file's own page. */
    fun fileSubtitle(f: ChangedFile, lines: Int? = null): String {
        val counts = when {
            f.binary -> "changed"
            f.status == "added" || f.status == "untracked" -> "new file · " + lineCount(lines ?: f.additions)
            f.status == "deleted" -> "deleted · " + lineCount(lines ?: f.deletions)
            else -> "+${num(f.additions)} \u2212${num(f.deletions)}"
        }
        return folder(f.path) + " · " + counts
    }
    fun lineCount(n: Int) = if (n == 1) "1 line" else "${num(n)} lines"

    private val HUNK = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@")
    /** A line longer than this is cut, with a link to the rest. */
    const val LONG_LINE = 400
    /** More changed lines than this and the file starts folded. */
    const val BIG_FILE = 400

    /** The server's diff text as places, folded stretches and lines. File headers are left out; anything unreadable is kept as plain lines. */
    fun pieces(diff: String): List<DiffPiece> {
        val out = ArrayList<DiffPiece>()
        var nextNew = 1
        for (l in diff.lines()) {
            if (l.startsWith("diff ") || l.startsWith("index ") || l.startsWith("--- ") || l.startsWith("+++ ") || l.startsWith("new file") || l.startsWith("deleted file") || l.startsWith("similarity ") || l.startsWith("rename ") || l.startsWith("old mode") || l.startsWith("new mode") || l.startsWith("\\ No newline")) continue
            val m = HUNK.find(l)
            if (m != null) {
                val start = m.groupValues[3].toIntOrNull() ?: 1
                val count = m.groupValues[4].toIntOrNull() ?: 1
                val gap = start - nextNew
                if (gap > 0 && start > 0) out += DiffPiece.Gap(gap)
                out += DiffPiece.Place(if (count <= 1) "Line ${num(maxOf(start, 1))}" else "Lines ${num(start)} to ${num(start + count - 1)}")
                nextNew = start + count
                continue
            }
            if (l.isEmpty() && out.isEmpty()) continue
            out += when {
                l.startsWith("+") -> DiffPiece.Line('+', l.drop(1))
                l.startsWith("-") -> DiffPiece.Line('-', l.drop(1))
                else -> DiffPiece.Line(' ', l.removePrefix(" "))
            }
        }
        while (out.isNotEmpty() && (out.last() as? DiffPiece.Line)?.let { it.sign == ' ' && it.text.isEmpty() } == true) out.removeAt(out.lastIndex)
        return out
    }
    fun changedLines(p: List<DiffPiece>) = p.count { it is DiffPiece.Line && it.sign != ' ' }
    fun spokenLine(l: DiffPiece.Line) = when (l.sign) { '+' -> "Added: " + l.text; '-' -> "Removed: " + l.text; else -> l.text }
    // ---- the line in the chat, and what the project page offers

    private fun shipEnded(p: Project): ShipRun? = p.ship?.takeIf { !it.running && !it.done && p.state == ProjectState.NeedsYou && p.stateDetail in setOf("ship_failed", "ship_stopped", "ship_interrupted") }

    /**
     * The line above the message box; null = nothing to say. While a ship runs [shipLine] has the place.
     * After a ship it says how that ended, until the project moves on (files change, or somebody works in it again).
     */
    fun chatLine(p: Project, noPlan: Boolean = false): ChatLineUi? {
        if (p.archived || p.state == ProjectState.Cloning || p.ship?.running == true) return null
        shipEnded(p)?.let { return if (it.status == "stopped") ChatLineUi("Shipping stopped") else ChatLineUi("", bad = "Shipping failed") }
        if (ProjectLogic.nothingToShip(p)) return null
        val n = p.changes?.files ?: 0
        if (n <= 0) return p.ship?.takeIf { it.done && (p.lastWorkedAt == null || it.finishedAt == null || p.lastWorkedAt <= it.finishedAt) }?.let { ChatLineUi(listOfNotNull("Shipped", it.version).joinToString(" ")) }
        val files = ProjectLogic.changesLine(p.changes)
        // "Ready" needs checks that passed, or a project where nothing here can check it. Checks that have not run are never ready.
        val ready = !noPlan && p.state != ProjectState.Working && (p.checks.status == CheckStatus.Passed ||
            (p.checks.status == CheckStatus.Unknown && (p.checks.source == "none" || (p.checks.source == "ci" && p.state == ProjectState.ReadyToShip))))
        return when {
            p.checks.status == CheckStatus.Running -> ChatLineUi("$files · Checks running")
            p.checks.status == CheckStatus.Failed -> ChatLineUi(files, bad = "Checks failed")
            ready -> ChatLineUi("$files · Ready to ship")
            else -> ChatLineUi(files)
        }
    }

    /**
     * What the project page offers. [changes] and [checks] are the full answers when they are held (else the project's own summary is used);
     * [noPlan] = the server said it has no way to ship this AGENTS.md.
     */
    fun offer(p: Project, changes: ProjectChanges?, checks: ProjectChecks?, noPlan: Boolean = false): ShipOffer {
        if (p.archived || p.state == ProjectState.Cloning) return ShipOffer()
        if (changes != null && !changes.isRepo) return ShipOffer(note = "This project\u2019s folder keeps no history, so Hearth can\u2019t show what changed or ship it.")
        p.ship?.takeIf { it.running }?.let { return ShipOffer(run = it) }
        shipEnded(p)?.let { return ShipOffer(run = it) }
        if ((changes?.totals ?: p.changes ?: return ShipOffer()).files == 0 || p.state == ProjectState.Working) return ShipOffer()
        val on = ShipOffer(ship = !noPlan, setUpShipping = noPlan)
        return when (checks?.status ?: p.checks.status) {
            CheckStatus.Running -> ShipOffer(note = "Ship appears when the checks pass.")
            CheckStatus.Failed -> ShipOffer(fix = true, note = "Ship stays off until the checks pass.")
            CheckStatus.Passed -> on
            CheckStatus.Unknown -> when (checks?.reason ?: when { checks?.stale == true -> "stale"; (checks?.source ?: p.checks.source) == "none" -> "not_set_up"; (checks?.source ?: p.checks.source) == "ci" -> "ci_not_seen"; else -> "not_run" }) {
                "not_set_up" -> on
                "ci_not_seen", "ci_no_run" -> on.copy(note = "This repo runs its own checks, and they have not seen these files yet.")
                "stale" -> ShipOffer(note = if (checks?.lastStatus == CheckStatus.Passed) "They passed before the latest change. Ship appears when they pass again." else "Ship appears when the checks pass.")
                else -> ShipOffer(note = "Ship appears when the checks pass.")
            }
        }
    }

    /** The chat "Fix the checks" goes to: the one the person came from when it is this project's, else the project's last one. Null = the project has no chat. */
    fun fixChat(chats: List<dev.dickey.hearth.data.ChatSummary>, p: Project, current: String?): dev.dickey.hearth.data.ChatSummary? =
        chats.firstOrNull { it.id == current } ?: chats.firstOrNull { it.id == p.lastChatId } ?: chats.firstOrNull()

    /** The test build row; none while nothing real is known. */
    fun testBuild(t: TestBuild?): TestBuildRow? = when (t?.status) {
        "ready" -> TestBuildRow("Test build" + (t.version?.let { " $it" } ?: ""), Tone.Good, t.installUrl ?: t.url)
        "building" -> TestBuildRow("Building a test build\u2026", Tone.Live)
        "failed" -> TestBuildRow(t.message?.takeIf { it.isNotBlank() } ?: "The test build failed.", Tone.Bad)
        else -> null
    }

    /** What "Fix the checks" sends as an ordinary message. */
    fun fixMessage(checks: ProjectChecks?, summary: String?): String {
        val what = checks?.failures?.takeIf { it.isNotEmpty() }?.joinToString("; ") ?: checks?.summary?.takeIf { it.isNotBlank() } ?: summary?.takeIf { it.isNotBlank() }
        return if (what == null) "The checks failed. Find the cause and fix it." else "The checks failed: ${what.trimEnd('.')}. Find the cause and fix it."
    }
    // ---- ship

    /** "Steps 1 to 3 are done and were not undone." */
    fun doneSentence(done: Int): String = when (done) {
        0 -> "Nothing was done."
        1 -> "Step 1 is done and was not undone."
        2 -> "Steps 1 and 2 are done and were not undone."
        else -> "Steps 1 to $done are done and were not undone."
    }
    fun doneCount(run: ShipRun) = run.steps.count { it.status == "done" }
    /** "2 min", "1 hr 5 min"; under a minute: "under a minute". */
    fun elapsed(ms: Long): String { val min = ms / 60_000; return when { min < 1 -> "under a minute"; min < 60 -> "$min min"; else -> "${min / 60} hr" + (min % 60).let { if (it == 0L) "" else " $it min" } } }

    data class ShipCardUi(val caption: String, val tone: Tone, val right: String, val steps: List<Pair<ShipStep, String>>, val bad: String?, val excerpt: String?, val neutral: String?, val again: Boolean, val output: String?)

    /** Whatever the server calls a step's state, as one word. Unknown is "Not started", never done. */
    fun stepWord(s: ShipStep, run: ShipRun, now: Long): String = when (s.status) {
        "done" -> "Done"
        "running" -> s.startedAt?.let { elapsed((now - it).coerceAtLeast(0)) } ?: "Running"
        "failed" -> "Failed"
        else -> if (run.running && run.stopRequested) "Won\u2019t start" else if (run.running) "" else "Not started"
    }

    fun shipCard(run: ShipRun, now: Long, zone: ZoneId = ZoneId.systemDefault()): ShipCardUi {
        val v = run.version.orEmpty()
        val time = run.finishedAt?.let { ProjectLogic.clock(it, zone) }
        val right = listOfNotNull(v.ifEmpty { null }, time.takeIf { !run.running }).joinToString(" · ")
        val steps = run.steps.map { it to stepWord(it, run, now) }
        val done = doneCount(run)
        val failed = run.steps.firstOrNull { it.status == "failed" }
        val output = (failed ?: run.steps.lastOrNull { it.output.isNotBlank() })?.output?.takeIf { it.isNotBlank() }
        return when (run.status) {
            "running" -> ShipCardUi(if (run.stopRequested) "Stopping" else "Shipping", Tone.Live, right, steps, null, null, null, false, null)
            "done" -> ShipCardUi("Shipped", Tone.Good, right, steps, null, null, null, false, output)
            "stopped" -> ShipCardUi("Shipping stopped", Tone.Quiet, right, steps, null, null,
                (if (done == 0) "You stopped it before anything was done." else "You stopped it after step $done. ") .let { if (done == 0) it else it + doneSentence(done) }, true, output)
            "failed" -> ShipCardUi("Shipping failed", Tone.Bad, right, steps,
                failed?.let { "Step ${it.n} failed: ${it.title.trimEnd('.')}." } ?: run.message ?: "Shipping failed.", failed?.output?.trim()?.lines()?.takeLast(3)?.joinToString("\n")?.takeIf { it.isNotBlank() },
                doneSentence(done) + (failed?.let { " Nothing after step ${it.n} ran." } ?: ""), true, output)
            "interrupted" -> ShipCardUi("Shipping interrupted", Tone.Bad, time.orEmpty(), steps, run.message ?: "The server restarted while shipping.", null, doneSentence(done) + " Look before shipping again.", true, output)
            else -> ShipCardUi("Shipping: " + run.status, Tone.Quiet, right, steps, run.message, null, doneSentence(done), true, output)
        }
    }

    /** The line above the message box while a ship runs; the flag says whether Stop is offered. */
    fun shipLine(run: ShipRun, now: Long): Pair<String, Boolean>? {
        if (!run.running) return null
        if (run.stopRequested) { val cur = run.steps.firstOrNull { it.status == "running" }; return (if (cur != null) "Stopping when \u201c${cur.title}\u201d finishes" else "Stopping") to false }
        return ("Shipping" + (run.startedAt?.let { " · " + elapsed((now - it).coerceAtLeast(0)) } ?: "")) to true
    }

    /** Why a plan was refused at the last moment; null = not one of those. */
    fun staleReason(code: String?): String? = when (code) {
        "tree_changed" -> "Files changed after the plan was made, so nothing was shipped."
        "plan_expired" -> "This plan was made more than 15 minutes ago, so nothing was shipped."
        "checks_failed" -> "The checks no longer pass, so nothing was shipped."
        else -> null
    }
    /** Three numbers with dots. */
    fun versionOk(v: String) = Regex("^\\d+\\.\\d+\\.\\d+$").matches(v.trim())
}
