package dev.dickey.hearth.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.graphics.Paint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.net.FilesApi
import dev.dickey.hearth.reply.DiagramSource
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.components.TabBar
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.6 screenshots (fake data), light and dark: the twelve reply components, every composer state, the Live view. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class Screens16Test {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 844.dp)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.6/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.6/$name-light.png", RoborazziOptions())
    }

    private fun tab(content: @Composable () -> Unit): @Composable () -> Unit = { Column(Modifier.fillMaxSize()) { Box(Modifier.weight(1f)) { content() }; TabBar("chat", {}) } }

    private val diagram = object : DiagramSource {
        override suspend fun render(source: String, dark: Boolean, textColor: Int): Bitmap {
            val b = Bitmap.createBitmap(900, 220, Bitmap.Config.ARGB_8888); val c = Canvas(b)
            val p = Paint().apply { color = textColor; style = Paint.Style.STROKE; strokeWidth = 4f; isAntiAlias = true; textSize = 34f }
            listOf(40f, 360f, 680f).forEach { x -> c.drawRoundRect(x, 60f, x + 190f, 160f, 14f, 14f, p) }
            p.style = Paint.Style.FILL; c.drawText("Phone", 80f, 120f, p); c.drawText("Server", 395f, 120f, p); c.drawText("Brain", 725f, 120f, p)
            p.style = Paint.Style.STROKE; c.drawLine(230f, 110f, 360f, 110f, p); c.drawLine(550f, 110f, 680f, 110f, p)
            return b
        }
    }
    private val files = object : FilesApi(OkHttpClient(), { null }) {
        override suspend fun bytes(path: String, maxBytes: Long): ByteArray {
            val b = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888); val c = Canvas(b)
            c.drawColor(AColor.rgb(218, 170, 60)); val p = Paint().apply { color = AColor.rgb(40, 30, 10); textSize = 56f; isAntiAlias = true }
            c.drawText("You're invited", 150f, 190f, p)
            return java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        }
    }
    private fun env() = ReplyEnv(files = files, diagrams = diagram)

    private fun reply(question: String, md: String, composer: ComposerState = ComposerState(dictationAvailable = true), e: ReplyEnv = env()) = tab {
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(UserItem("u:1", question), AssistantItem("a:2:0", md, entryId = "e1")))), 0L, composer, ChatActions(), e)
    }

    @Test fun code() = shot("reply-code", reply("Script to rename my photos by the date they were taken",
        "This reads each photo's capture time and renames the file to it.\n\n```python\nfrom pathlib import Path\nfrom PIL import Image\n\ndef taken(path):\n    # EXIF 36867 is the capture time\n    exif = Image.open(path).getexif()\n    return exif.get(36867, \"unknown\")\n\nfor f in Path(\"Photos\").glob(\"*.jpg\"):\n    stamp = taken(f).replace(\":\", \"-\")\n    f.rename(f.with_name(stamp + \".jpg\"))\n```\n\nTry it on a copy of the folder first."))

    @Test fun tableAndChart() = shot("reply-table-chart", reply("Which of the three electricity plans is cheapest for us?",
        "**Night saver**, by about \$165 a year, because the car charges overnight.\n\n| Plan | Day | Night | Year |\n|---|--:|--:|--:|\n| Fixed 12 | 28¢ | 28¢ | \$1,310 |\n| Flex | 31¢ | 19¢ | \$1,240 |\n| Night saver | 34¢ | 12¢ | \$1,145 |\n\n```chart bar\n| Plan | Year |\n|---|---|\n| Fixed 12 | 1310 |\n| Flex | 1240 |\n| Night saver | 1145 |\n```"))

    @Test fun lineChartAndCard() = shot("reply-line-card", reply("What will the loan cost?",
        "About \$348 a month, \$2,879 in interest over the term.\n\n```card\nPayment: \$347.99 a month\nInterest: \$2,879\nTerm: 60 months\n```\n\n```chart line\n| Month | Balance |\n|---|---|\n| 0 | 18500 |\n| 12 | 15100 |\n| 24 | 11600 |\n| 36 | 7900 |\n| 48 | 4100 |\n| 60 | 0 |\n```"))

    @Test fun checklistCalloutMath() = shot("reply-checklist-callout-math", reply("What's left before Friday's trip?",
        "Four things, and the passport matters most.\n\n- [x] Check in online\n- [x] Charge the power bank\n- [ ] Print the parking pass\n- [ ] Pack chargers\n\n> [!WARNING]\n> Passport expires in May.\n\n\$\$M = P \\frac{r(1+r)^n}{(1+r)^n - 1}\$\$\n\nThe rate \$r\$ is monthly, so \$x^2\$ here is only an example."))

    @Test fun calcCard() = shot("reply-calc", reply("Scale my pancake recipe",
        "Here it is for any number of people; slide to change it.\n\n```calc\nServings = slider 1 to 12, start 4\nGuests = stepper 1 to 20, start 6\nFlour: {Servings * 60} g\nEggs: {ceil(Servings / 2)}\nPizzas for guests: {ceil(guests / 3)}\n```"))

    @Test fun diagramPictureFileArtifact() = shot("reply-diagram-picture-file-artifact", reply("Show me how it fits together, and make the invite",
        "Here is the flow, the invite and the guest list.\n\n```mermaid\nflowchart LR\n  A[Phone] --> B[Server] --> C[Brain]\n```\n\n![Birthday invite](files/invite.png)\n\n[guests.csv](files/guests.csv)\n\n```artifact Cabin cost splitter\n<!doctype html><p>hi</p>\n```"))

    @Test fun brokenBlocksAreShownAsCode() = shot("reply-fallback", reply("A reply the model got wrong",
        "Here you go.\n\n```chart bar\n| Plan | Year |\n|---|---|\n| Fixed | about 1300 |\n| Flex | lots |\n```\n\n```calc\nX = slider 1 to 5\nY: {X * foo()}\n```\n\n```card\nno colon\n```"))

    // ---- composer states ----
    private fun state(name: String, composer: ComposerState, connection: String? = null, running: Boolean = false, elapsed: Long? = null, text: String = "Okay, switch us to night saver and remind me to read the meter on Friday.") =
        shot("composer-$name", tab {
            ChatContent(connection, ChatState(attached = true, transcript = Transcript(running = running, items = listOf(UserItem("u:1", "Which plan is cheapest?"), AssistantItem("a:2:0", "Night saver, by about \$165 a year.")))), 0L, composer, ChatActions(), env(), runElapsedSec = elapsed)
        })

    @Test fun composerEmpty() = state("empty", ComposerState(dictationAvailable = true))
    @Test fun composerTyping() = state("typing", ComposerState(text = "Remind me to read the meter", dictationAvailable = true))
    @Test fun composerDictating() = state("dictating", ComposerState(dictationAvailable = true, dictating = true, dict = DictView("", "Okay, switch us to Night saver and remind me to", "read the meter on", "", level = 0.08f)))
    @Test fun composerDictatingEmpty() = state("dictating-empty", ComposerState(dictationAvailable = true, dictating = true, dict = DictView("", "", "", "", level = 0.02f)))
    @Test fun composerLiveModelDown() = state("live-model-down", ComposerState(dictationAvailable = true, dictating = true, dict = DictView("", "", "", "", fallback = true)))
    @Test fun composerRunLive() = state("run-live", ComposerState(dictationAvailable = true), running = true, elapsed = 13)
    @Test fun composerRunLiveTyping() = state("run-live-typing", ComposerState(text = "And one more thing", dictationAvailable = true), running = true, elapsed = 13)
    @Test fun composerOffline() = state("offline", ComposerState(text = "Remind me to read the meter", dictationAvailable = true), connection = "Offline")
    @Test fun composerOfflineQueued() = state("offline-queued", ComposerState(dictationAvailable = true, outbox = listOf("Remind me to read the meter")), connection = "Offline")
    @Test fun composerNoMic() = state("no-mic-permission", ComposerState(dictationAvailable = true, micDenied = true, notice = ChatLogic.MIC_OFF))
    @Test fun composerSttNotSet() = state("stt-not-set", ComposerState(dictationAvailable = false))
    @Test fun composerError() = state("notice", ComposerState(dictationAvailable = true, notice = "That photo is too large"))

    // ---- Live ----
    @Test fun liveListening() = shot("live-listening", { VoiceModeContent(VoiceUi(VoicePhase.Listening, yours = "Which of the three electricity plans is cheapest for us?", level = 0.05f), true, {}, {}) })
    @Test fun liveSpeaking() = shot("live-speaking", { VoiceModeContent(VoiceUi(VoicePhase.Speaking, "Which of the three electricity plans is cheapest for us?", "Night saver, by about \$165 a year, because the car charges overnight.", spoken = 0.45f, holds = "Table and chart"), true, {}, {}) })
    @Test fun liveAfter() = shot("live-after", tab {
        ChatContent(null, ChatState(attached = true, liveMarks = listOf(LiveMark(0, 1)), transcript = Transcript(items = listOf(
            UserItem("u:1", "Which of the three electricity plans is cheapest for us?"),
            AssistantItem("a:2:0", "**Night saver**, by about \$165 a year, because the car charges overnight.\n\n| Plan | Year |\n|---|--:|\n| Flex | \$1,240 |\n| Night saver | \$1,145 |")))), 0L, ComposerState(dictationAvailable = true), ChatActions(), env())
    })
}
