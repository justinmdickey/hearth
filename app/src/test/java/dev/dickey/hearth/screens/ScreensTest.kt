package dev.dickey.hearth.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.Base64
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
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
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.chat.CompactItem
import dev.dickey.hearth.feature.settings.EndpointContent
import dev.dickey.hearth.feature.brain.AutomationsContent
import dev.dickey.hearth.feature.brain.BrainContent
import dev.dickey.hearth.feature.brain.KnowledgeContent
import dev.dickey.hearth.feature.brain.MemoryContent
import dev.dickey.hearth.feature.brain.SkillsContent
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.VoiceModeContent
import dev.dickey.hearth.feature.chat.VoicePhase
import dev.dickey.hearth.feature.chat.VoiceUi
import dev.dickey.hearth.feature.server.ServerContent
import dev.dickey.hearth.feature.settings.SettingsContent
import dev.dickey.hearth.feature.settings.UpdatesContent
import dev.dickey.hearth.update.ReleaseInfo
import dev.dickey.hearth.update.UpdateState
import dev.dickey.hearth.model.Automation
import dev.dickey.hearth.model.Fact
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.Skill
import dev.dickey.hearth.model.Change
import dev.dickey.hearth.model.Note
import dev.dickey.hearth.feature.activity.ActivityContent
import dev.dickey.hearth.feature.settings.NotifyPrefs
import dev.dickey.hearth.feature.settings.SettingsActions
import dev.dickey.hearth.feature.settings.SettingsUi
import androidx.compose.foundation.layout.fillMaxSize
import dev.dickey.hearth.feature.settings.HomeAssistantContent
import dev.dickey.hearth.model.HaStatus
import dev.dickey.hearth.model.Access
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** Every screen, dark and light, with invented data. Record with `scripts/gradle.sh recordRoborazziDebug`; images land in docs/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class ScreensTest {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, dir: String = "1.4", content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 844.dp)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/$dir/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/$dir/$name-light.png", RoborazziOptions())
    }

    /** A tab with the bottom bar under it, as the app draws it. */
    private fun tabShot(name: String, route: String, content: @Composable () -> Unit) = shot(name, "1.5") {
        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) { content() }
            dev.dickey.hearth.ui.components.TabBar(route, {})
        }
    }

    private fun photo(): ImageData {
        val b = Bitmap.createBitmap(440, 330, Bitmap.Config.ARGB_8888)
        val p = Paint().apply { shader = LinearGradient(0f, 0f, 440f, 330f, AColor.rgb(94, 145, 80), AColor.rgb(58, 46, 36), Shader.TileMode.CLAMP) }
        Canvas(b).drawRect(0f, 0f, 440f, 330f, p)
        val o = ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.JPEG, 80, o)
        return ImageData(Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP), "image/jpeg")
    }

    private fun step(n: Int, kind: StepKind, name: String, input: String, status: StepStatus = StepStatus.Done, started: Long? = null) =
        StepItem("t:$n", kind, name, input = input, output = if (status == StepStatus.Done) "result" else null, status = status, startedAt = started)

    private fun chatState(away: Boolean) = ChatState(
        transcript = Transcript(
            items = listOf(
                UserItem("u1", "What are these brown spots on my monstera?", listOf(photo())),
                AssistantItem("a1", "That looks like **edge browning**, usually from underwatering or dry air.\n\n- Water when the top 5 cm are dry\n- Keep it away from the heater"),
                step(1, StepKind.Search, "web_search", """{"query":"monstera brown leaf edges"}"""),
                step(2, StepKind.Search, "web_search", """{"query":"monstera leaf spot fungus"}"""),
                step(3, StepKind.Read, "web_fetch", """{"url":"https://www.example.org/monstera"}"""),
                step(4, StepKind.Read, "web_fetch", """{"url":"https://plants.example.com/care"}"""),
                step(5, StepKind.Tool, "web_fetch", """{"url":"https://www.example.org/spots"}"""),
                AssistantItem("a2", "Here is what I found. The spots with a yellow halo point to a fungal infection, so remove those leaves and keep water off the foliage.", streaming = false),
                step(6, StepKind.Search, "web_search", """{"query":"best fungicide for houseplants"}""", StepStatus.Running, started = 1_000L),
                AssistantItem("a3", "Looking at the options", streaming = true),
            ),
            running = true,
        ),
        awayKey = if (away) "a2" else null, attached = true,
    )

    @Test fun chat() = shot("chat") { ChatContent(null, chatState(false), 14_000L, ComposerState(dictationAvailable = true), ChatActions()) }
    @Test fun chatLongRun() = shot("chat-away") { ChatContent("Reconnecting…", chatState(true), 14_000L, ComposerState(text = "Thanks, and one more thing", dictationAvailable = true), ChatActions()) }
    @Test fun chatEmpty() = shot("chat-empty") { ChatContent(null, ChatState(attached = true), 0L, ComposerState(dictationAvailable = true), ChatActions()) }
    @Test fun chatPhoto() = shot("chat-attachment") { ChatContent(null, ChatState(attached = true), 0L, ComposerState(attachments = listOf(photo()), text = "What is this plant?"), ChatActions()) }

    private fun mixed() = ChatState(attached = true, transcript = Transcript(items = listOf(
        UserItem("u:1764590000000", "Remind me what the plan was"),
        AssistantItem("a:1764590000000:0", "Water on Thursday, repot in spring."),
        CompactItem("c:1", "Plant care plan and the boiler service quote.", 48_000),
        UserItem("u:1764600000000", "Anything new?"),
        AssistantItem("a:1764600000001:0", "Two meetings today, nothing urgent.", automation = "Morning check"),
    )))
    @Test fun chatMarkers() = shot("chat-markers") { ChatContent(null, mixed(), 0L, ComposerState(dictationAvailable = true), ChatActions()) }
    @Test fun chatSlash() = shot("chat-slash") { ChatContent(null, mixed(), 0L, ComposerState(text = "/c", dictationAvailable = true), ChatActions()) }

    private fun approvalChat(vararg cards: ApprovalCard) = ChatState(attached = true, approvals = cards.toList(), transcript = Transcript(items = listOf(
        UserItem("u:1764600000000", "Run sudo true"),
        AssistantItem("a:1764600000001:0", "I'll try that now."),
    )))
    @Test fun approvalPending() = shot("chat-approval") { ChatContent(null, approvalChat(ApprovalCard("a", "run a command with elevated privileges", "sudo -n true; echo exit=$?")), 0L, ComposerState(dictationAvailable = true), ChatActions()) }
    @Test fun approvalDone() = shot("chat-approval-done") { ChatContent(null, approvalChat(
        ApprovalCard("a", "run a command with elevated privileges", "sudo -n true", ApprovalStatus.Denied),
        ApprovalCard("b", "run a command with elevated privileges", "sudo -n true", ApprovalStatus.Allowed),
        ApprovalCard("c", "delete a folder", "rm -r ~/old", ApprovalStatus.Expired),
    ), 0L, ComposerState(dictationAvailable = true), ChatActions()) }

    @Test fun approvalInPlace() = shot("chat-approval-in-place") { ChatContent(null, ChatState(attached = true,
        approvals = listOf(ApprovalCard("a", "delete a folder", "rm -r ~/test-old", after = "t:1")),
        transcript = Transcript(items = listOf(
            UserItem("u:1764600000000", "Clean up the old test folder"),
            StepItem("t:1", StepKind.Tool, "bash", input = "rm -r ~/test-old", status = StepStatus.Running),
            AssistantItem("a:1764600000001:0", "Waiting on you for that one."),
            UserItem("u:1764600000002", "Also, what's the weather?"),
            AssistantItem("a:1764600000003:0", "Light rain after lunch."),
        ))), 0L, ComposerState(dictationAvailable = true), ChatActions()) }
    @Test fun haConnected() = shot("ha-connected") { HomeAssistantContent(HaStatus(true, "http://homeassistant.local:8123", "Sam", null), null, false, null, {}, { _, _ -> }, {}) }
    @Test fun haNotConnected() = shot("ha-not-connected") { HomeAssistantContent(HaStatus(false, "http://homeassistant.local:8123", null, null), null, false, null, {}, { _, _ -> }, {}) }
    @Test fun haError() = shot("ha-error") { HomeAssistantContent(HaStatus(false, "http://homeassistant.local:8123", null, "Home Assistant rejected the saved token."), null, false, null, {}, { _, _ -> }, {}) }
    @Test fun haRefused() = shot("ha-refused") { HomeAssistantContent(HaStatus(false, "http://homeassistant.local:8123", null, null), null, false, "Home Assistant rejected the token. Create a new long-lived access token and try again.", {}, { _, _ -> }, {}) }

    @Test fun voice() = shot("voice-mode") { VoiceModeContent(VoiceUi(VoicePhase.Speaking, "Is it going to rain tomorrow?", "Light rain after lunch, about 3 mm."), true, {}, {}, {}) }
    @Test fun voiceNotSetUp() = shot("voice-mode-unset") { VoiceModeContent(VoiceUi(), false, {}, {}, {}) }

    private val changes = listOf(Change("c3", "2026-12-18T11:50:00Z", "Agent", "Add memory/allergic-to-penicillin"), Change("c2", "2026-12-18T10:20:00Z", "App", "Update skills/weekly-review"), Change("c1", "2026-12-17T09:00:00Z", "Agent", "Add memory/bin-day"))
    @Test fun tabChat() = tabShot("tab-chat", "chat") { ChatContent(null, chatState(false), 14_000L, ComposerState(dictationAvailable = true), ChatActions()) }
    @Test fun tabBrain() = tabShot("tab-brain", "brain") { BrainContent(15, 2, 1, 3, changes, {}) }
    @Test fun tabActivity() = tabShot("tab-activity", "activity") { ActivityContent(chatState(false).transcript.copy(running = true), 14_000L) }
    @Test fun tabActivityEmpty() = tabShot("tab-activity-empty", "activity") { ActivityContent(null, 0L) }
    @Test fun tabSettings() = tabShot("tab-settings", "settings") { SettingsContent(settingsUi(), SettingsActions()) }
    private fun settingsUi() = SettingsUi(ServerConfig("https://hearth.example.com", "t"), true, SttConfig("https://speech.example.com/v1"), TtsConfig("https://speech.example.com/v1"), NotifyPrefs(), Appearance(ThemeChoice.Dark, AccentChoice.Gold),
        access = mapOf(Access.Web to true, Access.Shell to true, Access.HomeAssistant to false, Access.HomelabRead to false, Access.HomelabAdmin to false), haValue = "Connected")

    @Test fun memory() = shot("memory") {
        MemoryContent(listOf(
            Fact("1", "Prefers metric units", "preference"), Fact("2", "Works from home on Tuesdays and Thursdays", "preference"), Fact("3", "Allergic to penicillin", "fact"),
            Fact("4", "Bin day is Thursday", "fact"), Fact("5", "Sam is my sister", "person"),
        ), {}, {}, { _, _ -> }, {}, {})
    }
    @Test fun memoryEmpty() = shot("memory-empty") { MemoryContent(emptyList(), {}, {}, { _, _ -> }, {}, {}) }

    @Test fun skills() = shot("skills") {
        SkillsContent(listOf(Skill("1", "Weekly review", "Summarises the week from my notes", enabled = true), Skill("2", "Trip planner", "Builds an itinerary from a few ideas", enabled = true), Skill("3", "Expense report", "Turns receipts into a table", enabled = false)), {}, {}, {}, {})
    }

    @Test fun automations() = shot("automations") {
        AutomationsContent(listOf(
            Automation("1", "Morning briefing", "Every day at 7:00 AM", enabled = true), Automation("2", "Check the washing is done", "Every hour", enabled = false),
            Automation("3", "Weekly backup check", "Mondays at 7:00 AM", enabled = true, failed = true),
        ), {}, {}, {}, {})
    }

    @Test fun knowledge() = shot("knowledge") {
        KnowledgeContent(listOf(
            Note("1", "Homelab notes", "How the house network is set up"), Note("2", "Recipes", "Things we cook often"), Note("3", "Reading list"),
        ), {}, {}, {}, {})
    }

    private val rel = ReleaseInfo("v1.4.0", "1.5.0", 5, "hearth-1.4.0.apk", "u", 8_400_000, "s", null, "Faster chat start.\nFixes a crash when the phone rotates.\n\n---\nsha256: abc")
    @Test fun updatesUpToDate() = shot("updates-current") { UpdatesContent(UpdateState.UpToDate(0), "1.5.0", {}) }
    @Test fun updatesAvailable() = shot("updates-available") { UpdatesContent(UpdateState.Available(rel), "1.5.0", {}) }
    @Test fun updatesDownloading() = shot("updates-downloading") { UpdatesContent(UpdateState.Downloading(rel, 3_100_000, 8_400_000), "1.5.0", {}) }
    @Test fun updatesOffline() = shot("updates-offline") { UpdatesContent(UpdateState.Failed(dev.dickey.hearth.update.GitHubUpdateSource.OFFLINE), "1.5.0", {}) }
    @Test fun sttEndpoint() = shot("endpoint-stt") {
        EndpointContent("Speech to text", true, "Connected", "https://speech.example.com/v1", {}, "whisper-1", {}, null, {}, "", {}, true, false, null, {}, {}, {})
    }
    @Test fun ttsEndpointRefused() = shot("endpoint-tts") {
        EndpointContent("Text to speech", false, "Saved", "https://speech.example.com/v1", {}, "tts-1", {}, "alloy", {}, "", {}, false, false, "That key was refused.", {}, {}, {})
    }

    @Test fun serverFirstRun() = shot("server-first-run") {
        ServerContent("Hearth", "", {}, "", {}, tokenSaved = false, saved = false, connected = null, checking = false, version = null, error = null, plainHttp = false, onConnect = {}, onSignOut = null, onBack = null)
    }
    @Test fun serverRefused() = shot("server-refused") {
        ServerContent("Hearth", "https://hearth.example.com", {}, "••••", {}, tokenSaved = false, saved = false, connected = null, checking = false, version = null, error = "That token was refused.", plainHttp = false, onConnect = {}, onSignOut = null, onBack = null)
    }
    @Test fun serverConnected() = shot("server") {
        ServerContent("Server", "https://hearth.example.com", {}, "", {}, tokenSaved = true, saved = true, connected = true, checking = false, version = "0.26.0", error = null, plainHttp = false, onConnect = {}, onSignOut = {}, onBack = {})
    }
}
