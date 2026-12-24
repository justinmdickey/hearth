package dev.dickey.hearth.feature.sealed

import android.widget.FrameLayout
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupLabel
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

object SealTestText {
    const val TITLE = "Test the page seal"
    const val WHAT = "Hostile test pages try to get out of the app. Everything stays on this phone."
    const val LONG = "About 3 minutes. Stay on Wi-Fi and keep this open."
    const val OLD = "Android System WebView is too old. Pages stay off."
    const val FAILED = "The test couldn't run"
    const val BLIND = "This test can't see DNS lookups."
}

sealed interface SealTestState {
    data object Idle : SealTestState
    data object TooOld : SealTestState
    data class Running(val done: Int, val of: Int) : SealTestState
    data class Done(val result: SealResult) : SealTestState
    data object Failed : SealTestState
}

/** Settings, About, Test the page seal. [about]: versions, so that a picture of this page says what was tested. */
@Composable
fun SealTestPage(state: SealTestState, about: String, onBack: () -> Unit, onStart: () -> Unit, box: @Composable () -> Unit = {}) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader(SealTestText.TITLE, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val side = Modifier.padding(horizontal = 28.dp)
            when (state) {
                SealTestState.TooOld -> Text(SealTestText.OLD, style = HearthType.body, color = c.text, modifier = side.padding(top = 12.dp))
                SealTestState.Idle, SealTestState.Failed -> Column(side.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state == SealTestState.Failed) Text(SealTestText.FAILED, style = HearthType.title, color = c.text)
                    Text(SealTestText.WHAT, style = HearthType.body, color = c.text)
                    Text(SealTestText.LONG, style = HearthType.caption, color = c.textMuted)
                    PillButton(if (state == SealTestState.Failed) "Try again" else "Start", onStart)
                }
                is SealTestState.Running -> Column(side.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Testing ${minOf(state.done + 1, state.of)} of ${state.of}", style = HearthType.body, color = c.text)
                    LinearProgressIndicator({ state.done / state.of.toFloat() }, Modifier.fillMaxWidth(), color = c.accentText, trackColor = c.track, drawStopIndicator = {})
                    Text(SealTestText.LONG, style = HearthType.caption, color = c.textMuted)
                    box()
                }
                is SealTestState.Done -> Result(state.result, about, onStart)
            }
        }
    }
}

@Composable
private fun Result(r: SealResult, about: String, onAgain: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.padding(horizontal = 28.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(r.verdict.title, style = HearthType.sectionTitle, color = when (r.verdict) { SealResult.Verdict.Sealed -> c.success; SealResult.Verdict.Open -> c.error; SealResult.Verdict.Unknown -> c.text })
        Text(r.line, style = HearthType.body, color = c.text)
        Text(SealTestText.BLIND, style = HearthType.caption, color = c.textMuted)
        Text(about, style = HearthType.caption, color = c.textMuted)
    }
    for ((label, names) in listOf("Got through" to r.out, "Not tested" to r.untested, "Held" to r.held)) if (names.isNotEmpty()) {
        GroupLabel(label)
        Group(Modifier.padding(horizontal = GROUP_SIDE)) {
            Text(names.joinToString("\u00a0· "), style = HearthType.body, color = if (names === r.out) c.error else if (names === r.held) c.textSecondary else c.text, modifier = Modifier.fillMaxWidth().padding(16.dp))
        }
    }
    PillButton("Test again", onAgain, Modifier.padding(horizontal = 28.dp, vertical = 12.dp), quiet = true)
}

@Composable
fun SealTestRoute(version: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val activity = LocalActivity.current ?: ctx
    val c = Hearth.colors
    val frame = remember { runCatching { ctx.assets.open("sealed/frame.json").use { it.readBytes().decodeToString() } }.getOrNull()?.let(PageFrame::read) }
    var state by remember { mutableStateOf(if (SealKit.canSeal) SealTestState.Idle else SealTestState.TooOld) }
    var run by remember { mutableIntStateOf(0) }
    var box by remember { mutableStateOf<FrameLayout?>(null) }
    val about = remember { "Hearth $version · WebView ${SealKit.version(ctx) ?: "?"} · Android ${android.os.Build.VERSION.RELEASE}" }
    LaunchedEffect(run, box) {
        val into = box ?: return@LaunchedEffect
        if (run == 0) return@LaunchedEffect
        state = try {
            into.keepScreenOn = true
            SealTestState.Done(SealTest(activity, into, frame ?: error("No frame"), PageLook(pageTheme(c), c.background.toArgb(), false, 1f)) { done, of -> state = SealTestState.Running(done, of) }.run())
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { SealTestState.Failed }
    }
    SealTestPage(state, about, onBack, { run++; state = SealTestState.Running(0, 1) }) {
        // The pages have to be on the screen to run at all.
        Box(Modifier.fillMaxWidth().height(48.dp)) { AndroidView({ FrameLayout(it).also { f -> box = f } }, Modifier.fillMaxSize(), onRelease = { if (box === it) box = null }) }
    }
}
