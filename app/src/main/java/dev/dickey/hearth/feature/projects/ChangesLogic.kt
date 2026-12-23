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
import java.time.LocalDate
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

/** What the card under a project chat shows. */
data class CardUi(
    val kind: Kind,
    /** [Kind.Line] and [Kind.NoRepo]: the one sentence. */
    val line: String? = null,
    val totals: ChangeTotals = ChangeTotals(),
    /** Up to two files, most changed first; [more] is how many are not listed. */
    val files: List<ChangedFile> = emptyList(), val more: Int = 0,
    val check: StateLine? = null, val checkDetail: String? = null,
    val failures: List<String> = emptyList(), val moreFailures: Int = 0,
    /** The small text button beside the checks row: "Run checks", "Review", or none. */
    val checkAction: CheckAction? = null,
    val testBuild: TestBuildRow? = null,
    val fix: Boolean = false, val ship: Boolean = false, val setUpShipping: Boolean = false,
    val note: String? = null,
    /** Offline: "Saved copy from 9:41 AM"; the buttons are off. */
    val saved: String? = null,
    val run: ShipRun? = null,
) {
    enum class Kind { Hidden, Line, NoRepo, Working, Changes, Ship }
    val header get() = ProjectLogic.files(totals.files) + "  +" + ChangesLogic.num(totals.additions) + " \u2212" + ChangesLogic.num(totals.deletions)
    val spoken get() = "Changes: " + ProjectLogic.files(totals.files) + ", ${ChangesLogic.num(totals.additions)} lines added, ${ChangesLogic.num(totals.deletions)} removed"
}
enum class CheckAction(val label: String) { Run("Run checks"), Review("Review"), Details("Details") }
data class TestBuildRow(val text: String, val tone: Tone, val installUrl: String? = null)

/** The Changes card, the diff pages and the ship card, as sentences and lists. No screen. */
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
    /** "…/settings/NotificationQuiet.kt": a path too long for its row loses its front, never the file name. */
    fun shortPath(path: String, max: Int = 34): String {
        if (path.length <= max) return path
        val name = fileName(path)
        if (name.length + 2 >= max) return "\u2026/$name"
        val room = max - name.length - 3
        val dir = path.dropLast(name.length + 1)
        val keep = dir.takeLast(room).substringAfter('/', dir.takeLast(room))
        return "\u2026/" + (if (keep.isEmpty()) "" else "$keep/") + name
    }

    // ---- the card

    private fun shipEnded(p: Project): ShipRun? = p.ship?.takeIf { !it.running && !it.done && p.state == ProjectState.NeedsYou && p.stateDetail in setOf("ship_failed", "ship_stopped", "ship_interrupted") }

    /**
     * The card for a project chat. [changes] and [checks] are the full answers when they are held (else the project's own summary is used);
     * [working] = a chat run is live in the project; [saved] = offline, the time of the copy; [noPlan] = the server said it has no way to ship this AGENTS.md.
     */
    fun card(p: Project, changes: ProjectChanges?, checks: ProjectChecks?, working: Boolean, saved: Long? = null, noPlan: Boolean = false, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): CardUi {
        if (p.archived || p.state == ProjectState.Cloning) return CardUi(CardUi.Kind.Hidden)
        if (changes != null && !changes.isRepo) return CardUi(CardUi.Kind.NoRepo, line = "This project\u2019s folder keeps no history, so Hearth can\u2019t show what changed or ship it.")
        val ship = p.ship
        if (ship != null && ship.running) return CardUi(CardUi.Kind.Ship, run = ship)
        shipEnded(p)?.let { return CardUi(CardUi.Kind.Ship, run = it) }
        val totals = changes?.totals ?: p.changes ?: return CardUi(CardUi.Kind.Hidden)
        if (totals.files == 0) {
            val s = p.lastShipped ?: return CardUi(CardUi.Kind.Hidden)
            return CardUi(CardUi.Kind.Line, line = "Nothing waiting to ship · last shipped ${s.version} ${ProjectLogic.onDay(s.at, today, zone)}")
        }
        val savedLine = saved?.let { "Saved copy from " + ProjectLogic.clock(it, zone) }
        val ordered = changes?.files?.let(::order).orEmpty()
        val files = ordered.take(2); val more = (totals.files - files.size).coerceAtLeast(0)
        if (working && p.state == ProjectState.Working) return CardUi(CardUi.Kind.Working, totals = totals, saved = savedLine)
        val status = checks?.status ?: p.checks.status
        val source = checks?.source ?: p.checks.source
        val summary = (checks?.summary ?: p.checks.summary)?.takeIf { it.isNotBlank() }
        val reason = checks?.reason ?: when { checks?.stale == true -> "stale"; source == "none" -> "not_set_up"; source == "ci" -> "ci_not_seen"; else -> "not_run" }
        val base = CardUi(CardUi.Kind.Changes, totals = totals, files = files, more = more, saved = savedLine, testBuild = testBuild(checks?.testBuild))
        val shipOn = !noPlan; val setUp = noPlan
        return when (status) {
            CheckStatus.Running -> base.copy(check = StateLine("Checks running", Tone.Live), note = "Ship appears when the checks pass.", testBuild = null)
            CheckStatus.Failed -> {
                val names = checks?.failures.orEmpty()
                base.copy(check = StateLine("Checks failed", Tone.Bad), checkDetail = summary, failures = names.take(3), moreFailures = (names.size - 3).coerceAtLeast(0),
                    checkAction = CheckAction.Details, fix = true, note = "Ship stays off until the checks pass.", testBuild = null)
            }
            CheckStatus.Passed -> base.copy(check = StateLine("Checks passed", Tone.Good), checkDetail = summary, checkAction = CheckAction.Details, ship = shipOn, setUpShipping = setUp)
            CheckStatus.Unknown -> when (reason) {
                "not_set_up" -> base.copy(check = StateLine("No checks set up"), checkDetail = "nothing is tested", ship = shipOn, setUpShipping = setUp, testBuild = null)
                "not_accepted" -> base.copy(check = StateLine("Checks are waiting for your OK", Tone.Act), checkDetail = "Hearth runs a command from AGENTS.md only after you have read it.", checkAction = CheckAction.Review, note = "Ship appears when the checks pass.", testBuild = null)
                "ci_not_seen", "ci_no_run" -> base.copy(check = StateLine("Checked by the repo, after it is sent"), note = "This repo runs its own checks, and they have not seen these files yet.", ship = shipOn, setUpShipping = setUp, testBuild = null)
                "stale" -> base.copy(check = StateLine("Not checked since the last change"), checkAction = if (source == "command") CheckAction.Run else null,
                    note = if (checks?.lastStatus == CheckStatus.Passed) "They passed before the latest change. Ship appears when they pass again." else "Ship appears when the checks pass.", testBuild = null)
                else -> base.copy(check = StateLine("Checks not run yet"), checkAction = if (source == "command") CheckAction.Run else null, note = "Ship appears when the checks pass.", testBuild = null)
            }
        }
    }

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
    /** "Checks failed, 2 of 44 tests": what TalkBack says when checks end while the chat is open. */
    fun announce(c: CardUi): String? = c.check?.takeIf { it.tone == Tone.Good || it.tone == Tone.Bad }?.let { it.text + (c.checkDetail?.let { d -> ", $d" } ?: "") }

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
