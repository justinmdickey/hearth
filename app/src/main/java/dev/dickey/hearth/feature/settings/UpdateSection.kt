package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.update.UpdateState

/** What the update section at the bottom of Settings decides. Pure. */
object UpdateLogic {
    /** A finished check is good for this long: opening Settings again sooner does not ask GitHub again. */
    const val RECHECK_AFTER_MS = 6 * 3_600_000L

    /**
     * Opening Settings is the ask: check when nothing was checked yet in this run of the app, or the last "up to date" is old.
     * Never while something is in progress or an update is already on offer, and a failed check waits for "Try again".
     */
    fun checkOnOpen(s: UpdateState, now: Long): Boolean = when (s) {
        UpdateState.Idle -> true
        is UpdateState.UpToDate -> now - s.checkedAtMillis >= RECHECK_AFTER_MS
        else -> false
    }

    /** The release notes, short: what is above the checksum rule, at most [lines] lines and 400 letters, with "…" when cut. */
    fun shortNotes(text: String, lines: Int = 6): String {
        val all = text.substringBefore("\n---").trim().lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        val kept = all.take(lines).joinToString("\n")
        val cut = if (kept.length > 400) kept.take(400).trimEnd() else kept
        return if (cut.length < kept.length || all.size > lines) "$cut…" else cut
    }

    /** 0..1 while downloading; null when the size is not known. */
    fun fraction(s: UpdateState.Downloading): Float? = if (s.total > 0) (s.done.toFloat() / s.total).coerceIn(0f, 1f) else null

    /** "Downloading 1.29.0 · 37%". */
    fun downloadLine(s: UpdateState.Downloading): String = "Downloading ${s.info.version}" + (fraction(s)?.let { " · ${(it * 100).toInt()}%" } ?: "")
}

/**
 * The last section of Settings: the installed version, the check (it runs by itself when Settings opens), and the whole update
 * in place: the new version, short notes, one Update button that downloads, checks the sha256 and opens Android's installer.
 */
@Composable
fun UpdateSection(
    state: UpdateState, version: String,
    onCheck: () -> Unit = {}, onInstall: () -> Unit = {}, onAllow: () -> Unit = {}, onConfirm: () -> Unit = {},
) {
    val c = Hearth.colors
    SettingsSection("App update") {
        InfoRow("Installed version", version)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (state) {
                UpdateState.Disabled -> Text("Updates are off in debug builds.", style = HearthType.body, color = c.textSecondary)
                UpdateState.Idle -> { Text("Looks for a newer release on GitHub.", style = HearthType.body, color = c.textSecondary); TextAction("Check now", onCheck) }
                UpdateState.Checking -> Text("Checking for updates…", style = HearthType.body, color = c.textSecondary)
                is UpdateState.UpToDate -> { Text("Up to date", style = HearthType.body, color = c.text); TextAction("Check again", onCheck) }
                is UpdateState.Available -> {
                    Text("Version ${state.info.version} is available", style = HearthType.title, color = c.text)
                    UpdateLogic.shortNotes(state.info.notes).takeIf { it.isNotEmpty() }?.let { Text(it, style = HearthType.body, color = c.textSecondary, maxLines = 8, overflow = TextOverflow.Ellipsis) }
                    PillButton("Update", onInstall)
                }
                is UpdateState.Downloading -> {
                    Text(UpdateLogic.downloadLine(state), style = HearthType.body, color = c.text)
                    ProgressLine(UpdateLogic.fraction(state))
                }
                is UpdateState.NeedsInstallPermission -> {
                    Text("Android needs your OK before Hearth may install the update. Allow it, then come back: the install goes on by itself.", style = HearthType.body, color = c.text)
                    PillButton("Allow installs", onAllow)
                    TextAction("Install ${state.info.version}", onInstall)
                }
                is UpdateState.Installing -> { Text("Version ${state.info.version} is downloaded and checked. Opening the installer…", style = HearthType.body, color = c.text); ProgressLine(1f) }
                is UpdateState.AwaitingConfirmation -> {
                    Text("Version ${state.info.version} is ready. Android asks once before it installs.", style = HearthType.body, color = c.text)
                    PillButton("Install now", onConfirm)
                }
                is UpdateState.Failed -> {
                    Text(state.message.ifBlank { "The update did not work." }, style = HearthType.body, color = c.error)
                    PillButton("Try again", if (state.info != null) onInstall else onCheck)
                }
            }
            Text(
                "Releases are signed with the same key. Hearth checks the sha256 of the download before it installs, and only when you tap.",
                style = HearthType.caption, color = c.textMuted,
            )
        }
    }
}

/** A thin bar: filled to [fraction], or a plain track when the size is not known. */
@Composable
private fun ProgressLine(fraction: Float?) {
    val c = Hearth.colors
    Box(
        Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(c.track)
            .semantics { progressBarRangeInfo = if (fraction == null) ProgressBarRangeInfo.Indeterminate else ProgressBarRangeInfo(fraction, 0f..1f) },
    ) {
        if (fraction != null) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(c.accentText))
    }
}
