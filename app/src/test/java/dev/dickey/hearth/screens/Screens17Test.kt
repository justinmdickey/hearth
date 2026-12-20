package dev.dickey.hearth.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.LibState
import dev.dickey.hearth.feature.brain.BrainContent
import dev.dickey.hearth.feature.chat.ContextUsage
import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.feature.library.*
import dev.dickey.hearth.model.ArtifactItem
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibSort
import dev.dickey.hearth.model.Origin
import dev.dickey.hearth.net.artifactId
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.components.HeaderMenuItem
import dev.dickey.hearth.ui.components.LocalHeaderMenu
import dev.dickey.hearth.ui.components.TabBar
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.7 screenshots (fake data), light and dark: the Artifacts tab, the Files page, search, sort, actions, viewers, Brain, the chat card. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class Screens17Test {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 844.dp).background(Hearth.colors.background)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.7/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.7/$name-light.png", RoborazziOptions())
    }

    private val menu = listOf(HeaderMenuItem("Files") {})
    private fun tab(route: String, content: @Composable () -> Unit): @Composable () -> Unit = {
        CompositionLocalProvider(LocalHeaderMenu provides menu) { Column(Modifier.fillMaxSize()) { Box(Modifier.weight(1f)) { content() }; TabBar(route, {}) } }
    }
    private fun page(content: @Composable () -> Unit): @Composable () -> Unit = { Column(Modifier.fillMaxSize()) { Box(Modifier.weight(1f)) { content() } } }

    private fun a(n: Int, title: String, day: String, pinned: Boolean = false, auto: String? = null, msg: String? = "m$n") =
        ArtifactItem("a_$n", title, "2026-12-${day}T10:00:00Z", pinned, "s1", msg, auto?.let { Origin("x", it) })
    private val artifacts = listOf(
        a(1, "Cabin cost splitter", "18", pinned = true), a(2, "Seed starting calendar", "17"), a(3, "Weekly power report", "13", auto = "Sunday report"),
        a(4, "Paint colour picker", "11"), a(5, "Bike gear ratio chart", "09"), a(6, "Sourdough timer", "06"), a(7, "Packing list, cabin weekend", "02"),
        a(8, "Overpayment calculator", "01"), a(9, "Reading tracker 2026", "01"), a(10, "Tyre pressure table", "01"),
    )
    private fun f(path: String, mime: String, size: Long, day: String, auto: String? = null, pinned: Boolean = false) =
        FileItem(path, path.substringAfterLast('/'), path.substringAfterLast('.', ""), mime, size, "2026-12-${day}T10:00:00Z", pinned, null, null, auto?.let { Origin("x", it) })
    private val files = listOf(
        f("invite.png", "image/png", 212_000, "18"), f("guests.csv", "text/csv", 4_096, "18"), f("power-week-50.pdf", "application/pdf", 88_000, "13", "Sunday report"),
        f("garden-plan.png", "image/png", 1_400_000, "11"), f("backup-check.txt", "text/plain", 2_000, "11", "Morning check"), f("cabin-quote.pdf", "application/pdf", 310_000, "09"),
        f("doorbell-chime.wav", "audio/wav", 640_000, "06"), f("recipes-export.zip", "application/zip", 18_000_000, "02"), f("seed-order.csv", "text/csv", 3_000, "01"), f("fence-sketch.png", "image/png", 900_000, "01"),
    )
    private fun picture(w: Int, h: Int, base: Int, text: String? = null): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = Canvas(b); c.drawColor(base)
        if (text != null) { val p = Paint().apply { color = AColor.rgb(231, 220, 195); textSize = h / 9f; isAntiAlias = true; textAlign = Paint.Align.CENTER }; c.drawText(text, w / 2f, h / 2f, p) }
        return b
    }
    private val thumb: suspend (FileItem) -> Bitmap? = { f -> if (!f.isPicture) null else picture(160, 160, if (f.name.startsWith("invite")) AColor.rgb(47, 74, 60) else if (f.name.startsWith("garden")) AColor.rgb(81, 104, 58) else AColor.rgb(120, 104, 80)) }

    private fun artifactList(state: LibState<ArtifactItem>, problem: String? = null, search: Boolean = false, text: String = "") = tab("artifacts") {
        LibraryListContent("Artifacts", state, listOf(LibSort.Newest, LibSort.Name), "No artifacts yet", null, {}, {}, {}, problem, {}, search, text) { it, i, n -> ArtifactRow(it, i, n, {}, {}) }
    }
    private fun fileList(state: LibState<FileItem>, search: Boolean = false, text: String = "") = page {
        LibraryListContent("Files", state, listOf(LibSort.Newest, LibSort.Name, LibSort.Size), "No files yet", {}, {}, {}, {}, null, {}, search, text) { it, i, n -> FileRow(it, i, n, thumb, {}, {}) }
    }

    @Test fun artifactsList() = shot("artifacts", artifactList(LibState(artifacts, loaded = true)))
    @Test fun artifactsSearch() = shot("artifacts-search", artifactList(LibState(artifacts.filter { it.title.contains("cabin", true) }, loaded = true, query = "cabin"), search = true, text = "cabin"))
    @Test fun artifactsNothingFound() = shot("artifacts-nothing-found", artifactList(LibState(emptyList(), loaded = true, query = "zebra"), search = true, text = "zebra"))
    @Test fun artifactsEmpty() = shot("artifacts-empty", artifactList(LibState<ArtifactItem>(emptyList(), loaded = true)))
    @Test fun artifactsOffline() = shot("artifacts-offline", artifactList(LibState(artifacts, loaded = true, offline = true)))
    @Test fun artifactsDeleted() = shot("artifacts-deleted-undo", artifactList(LibState(artifacts.filter { it.id != "a_6" }, loaded = true, pendingTitle = "Sourdough timer")))
    @Test fun filesList() = shot("files", fileList(LibState(files, loaded = true)))
    @Test fun filesSearch() = shot("files-search", fileList(LibState(files.filter { it.name.contains("csv") }, loaded = true, query = "csv"), search = true, text = "csv"))
    @Test fun filesEmpty() = shot("files-empty", fileList(LibState<FileItem>(emptyList(), loaded = true)))
    @Test fun filesOffline() = shot("files-offline", fileList(LibState(files, loaded = true, offline = true)))

    private fun sheet(pinned: Boolean, offline: Boolean, canShow: Boolean, list: @Composable () -> Unit): @Composable () -> Unit = {
        Box(Modifier.fillMaxSize()) {
            list()
            Box(Modifier.fillMaxSize().background(Hearth.colors.scrim))
            Column(Modifier.align(Alignment.BottomCenter).background(Hearth.colors.surface, androidx.compose.foundation.shape.RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.padding(vertical = 8.dp).size(32.dp, 4.dp).background(Hearth.colors.track, androidx.compose.foundation.shape.RoundedCornerShape(2.dp)))
                ActionRows(pinned, offline, canShow, {}, {}, {}, {}, {})
            }
        }
    }

    @Test fun actionsArtifactPinned() = shot("actions-artifact-pinned", sheet(true, false, true, artifactList(LibState(artifacts, loaded = true))))
    @Test fun actionsFileNoMessage() = shot("actions-file-no-message", sheet(false, false, false, fileList(LibState(files, loaded = true))))
    @Test fun actionsOffline() = shot("actions-offline", sheet(false, true, true, artifactList(LibState(artifacts, loaded = true, offline = true))))

    @Test fun brainWithoutChanges() = shot("brain", tab("brain") { BrainContent(12, 4, 3, {}, {}) })

    private fun viewer(title: String, body: @Composable () -> Unit): @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            androidx.compose.foundation.layout.Row(Modifier.size(390.dp, 48.dp), verticalAlignment = Alignment.CenterVertically) {
                dev.dickey.hearth.ui.components.IconTap(dev.dickey.hearth.ui.components.HIcons.Back, "Back", Hearth.colors.text, {})
                androidx.compose.material3.Text(title, style = dev.dickey.hearth.ui.theme.HearthType.title, color = Hearth.colors.text, modifier = Modifier.weight(1f))
                dev.dickey.hearth.ui.components.IconTap(dev.dickey.hearth.ui.components.HIcons.More, "Menu", Hearth.colors.textSecondary, {})
            }
            Box(Modifier.weight(1f)) { body() }
        }
    }
    @Test fun viewerPicture() = shot("viewer-picture", viewer("invite.png") { ZoomPicture(picture(900, 1100, AColor.rgb(47, 74, 60), "You are invited")) })
    @Test fun viewerText() = shot("viewer-text", viewer("guests.csv") { TextBody("name,nights,diet\nRowan,3,none\nImke,3,vegetarian\nTavi,1,none\nOdalys,3,none\n".toByteArray()) })
    @Test fun viewerOther() = shot("viewer-other", viewer("recipes-export.zip") { OtherFileContent(files[7], {}) })
    @Test fun viewerOtherError() = shot("viewer-other-error", viewer("doorbell-chime.wav") { OtherFileContent(files[6], {}, "No app on this phone opens that") })

    private fun chatCard(gone: Boolean) = tab("chat") {
        val id = artifactId("s1", "m1", 0)
        val env = ReplyEnv(session = "s1", artifactGone = { gone && it == id })
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(
            UserItem("u:1", "Can you make something to split the cabin costs?"),
            AssistantItem("a:2:0", "Here is a splitter. Change the total or the head count and it works out each share.\n\n```artifact Cabin cost splitter\n<p>x</p>\n```", entryId = "m1"),
        ))), 0L, ComposerState(), ChatActions(), env)
    }
    @Test fun chatCardOpen() = shot("chat-artifact-card", chatCard(false))
    @Test fun chatCardDeleted() = shot("chat-artifact-card-deleted", chatCard(true))

    // ---- two-row composer, context ring, compaction ----
    private fun chatWith(name: String, composer: ComposerState, usage: ContextUsage? = ContextUsage(42000, 200000, 21.0), running: Boolean = false, compacting: Boolean = false, elapsed: Long? = null, connection: String? = null) =
        shot("composer-$name", tab("chat") {
            ChatContent(connection, ChatState(attached = true, usage = usage, compactingSince = if (compacting) 1L else null, transcript = Transcript(running = running, items = listOf(UserItem("u:1", "Which plan is cheapest?"), AssistantItem("a:2:0", "Night saver, by about \$165 a year.")))), 0L, composer, ChatActions(), runElapsedSec = elapsed)
        })
    private val longText = "Okay, here is the whole situation. The cabin booking moved to the second weekend, the guests list changed twice, and I still need the shopping list split by store, with the sourdough timer note kept at the top. Then remind me to read the meter on Friday morning and to call the plumber about the kitchen tap before noon, because the leak is getting worse."
    @Test fun composerEmpty() = chatWith("empty", ComposerState(dictationAvailable = true))
    @Test fun composerLong() = chatWith("long-text", ComposerState(text = longText, dictationAvailable = true))
    @Test fun composerRingAmber() = chatWith("ring-amber", ComposerState(dictationAvailable = true), ContextUsage(150000, 200000, 75.0))
    @Test fun composerRingRed() = chatWith("ring-red", ComposerState(text = "Continue", dictationAvailable = true), ContextUsage(190000, 200000, 95.0))
    @Test fun composerRingNoData() = chatWith("ring-no-data", ComposerState(dictationAvailable = true), null)
    @Test fun composerCompacting() = chatWith("compacting", ComposerState(dictationAvailable = true), ContextUsage(190000, 200000, 95.0), running = true, compacting = true, elapsed = 9)
    @Test fun composerWorking() = chatWith("working", ComposerState(text = "And one more thing", dictationAvailable = true), running = true, elapsed = 13)
    @Test fun composerOfflineGrey() = chatWith("offline", ComposerState(text = "Remind me to read the meter", dictationAvailable = true), null, connection = "Offline")
    @Test fun composerLongDictation() = chatWith("long-dictation", ComposerState(dictationAvailable = true, dictating = true, dict = DictView("", "$longText Okay and one more thing about the", "garden hose before", "", level = 0.08f)))
}
