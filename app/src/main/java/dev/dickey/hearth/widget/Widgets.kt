package dev.dickey.hearth.widget

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import dev.dickey.hearth.MainActivity
import dev.dickey.hearth.R
import dev.dickey.hearth.notify.Notifier

/** The widgets' colours: the app's OLED black and warm light, following the system theme; the accent follows the profile. */
object WColors {
    val bg = ColorProvider(day = Color(0xFFF1F1EE), night = Color(0xFF000000))
    val surface = ColorProvider(day = Color(0xFFF9F9F7), night = Color(0xFF0E0E0E))
    val track = ColorProvider(day = Color(0xFFD6D6D1), night = Color(0xFF262626))
    val text = ColorProvider(day = Color(0xFF161616), night = Color(0xFFF2F2F2))
    val secondary = ColorProvider(day = Color(0xFF575757), night = Color(0xFFA6A6A6))
    val muted = ColorProvider(day = Color(0xFF696969), night = Color(0xFF8C8C8C))
    val success = ColorProvider(day = Color(0xFF22C55E), night = Color(0xFF157A3C))
    val error = ColorProvider(day = Color(0xFFCF6679), night = Color(0xFFB3261E))
    fun accent(argb: Long): androidx.glance.unit.ColorProvider = androidx.glance.unit.ColorProvider(Color(argb))
    fun accentMuted(argb: Long) = ColorProvider(day = Color(argb).copy(alpha = 0.18f), night = Color(argb).copy(alpha = 0.16f))
}

object WidgetIntents {
    const val EXTRA_ACTION = "widget_action"
    const val EXTRA_SESSION = "widget_session"
    const val NEW = "new"; const val LIVE = "live"; const val TRANSCRIBE = "transcribe"

    fun action(ctx: Context, what: String): Intent = Intent(ctx, MainActivity::class.java).setAction("dev.dickey.hearth.WIDGET_$what")
        .putExtra(EXTRA_ACTION, what).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    fun open(ctx: Context, session: String?): Intent = Intent(ctx, MainActivity::class.java).setAction("dev.dickey.hearth.WIDGET_OPEN")
        .apply { if (session != null) putExtra(EXTRA_SESSION, session) }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}

/** New chat, Live and Transcribe, straight into that mode for the current profile. From 2x1 (icons) up to 4x2 (labels and the profile). */
class ActionsWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(110.dp, 40.dp), DpSize(110.dp, 90.dp), DpSize(250.dp, 90.dp)))
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val flow = WidgetStore(context).flow()
        provideContent { val st by flow.collectAsState(); ActionsContent(st, WidgetIntents.action(context, WidgetIntents.NEW), WidgetIntents.action(context, WidgetIntents.LIVE), WidgetIntents.action(context, WidgetIntents.TRANSCRIBE)) }
    }
}

class ActionsWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = ActionsWidget() }

@Composable
fun ActionsContent(st: WidgetState, newIntent: Intent, liveIntent: Intent, micIntent: Intent) {
    val size = LocalSize.current
    val tall = size.height >= 80.dp
    val accent = WColors.accent(st.accent)
    Column(GlanceModifier.fillMaxSize().appWidgetBackground().background(WColors.bg).cornerRadius(22.dp).padding(if (tall) 10.dp else 6.dp)) {
        if (tall && size.width >= 200.dp && !st.profile.isNullOrBlank()) {
            Text(st.profile, style = TextStyle(color = WColors.secondary, fontSize = 12.sp), maxLines = 1, modifier = GlanceModifier.padding(start = 6.dp, bottom = 4.dp))
        }
        Row(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            ActionButton(R.drawable.ic_w_plus, "New chat", tall, accent, newIntent, GlanceModifier.defaultWeight())
            Spacer(GlanceModifier.width(6.dp))
            ActionButton(R.drawable.ic_w_wave, "Live", tall, accent, liveIntent, GlanceModifier.defaultWeight())
            Spacer(GlanceModifier.width(6.dp))
            ActionButton(R.drawable.ic_w_mic, "Transcribe", tall, accent, micIntent, GlanceModifier.defaultWeight())
        }
    }
}

@Composable
private fun ActionButton(icon: Int, label: String, labelled: Boolean, accent: androidx.glance.unit.ColorProvider, intent: Intent, modifier: GlanceModifier) {
    Column(modifier.fillMaxHeight().background(WColors.surface).cornerRadius(16.dp).clickable(actionStartActivity(intent)), verticalAlignment = Alignment.CenterVertically, horizontalAlignment = Alignment.CenterHorizontally) {
        Image(ImageProvider(icon), label, GlanceModifier.size(24.dp), colorFilter = ColorFilter.tint(accent))
        if (labelled) Text(label, style = TextStyle(color = WColors.text, fontSize = 12.sp, fontWeight = FontWeight.Medium), maxLines = 1, modifier = GlanceModifier.padding(top = 4.dp))
    }
}

/** What Hearth is doing right now (the step, the tool, how long, a status chip), or its last reply. Tap opens that conversation. */
class LiveWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(110.dp, 110.dp), DpSize(250.dp, 110.dp), DpSize(250.dp, 250.dp)))
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val flow = WidgetStore(context).flow()
        provideContent { val st by flow.collectAsState(); val open = WidgetIntents.open(context, WidgetShow.work(st)?.let { it.chatId } ?: st.sessionId); LiveContent(st, open, timeText = { DateFormat.getTimeFormat(context).format(java.util.Date(it)) }) { ms -> Elapsed(ms) } }
    }
}

class LiveWidgetReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = LiveWidget() }

/** The elapsed time as a Chronometer the launcher counts by itself: no updates from us while a run goes on. */
@Composable
private fun Elapsed(startedAt: Long) {
    val ctx = LocalContext.current
    val night = (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    val rv = RemoteViews(ctx.packageName, R.layout.widget_chrono).apply {
        setChronometer(R.id.widget_chrono, android.os.SystemClock.elapsedRealtime() - (System.currentTimeMillis() - startedAt).coerceAtLeast(0), null, true)
        setTextColor(R.id.widget_chrono, if (night) 0xFFA6A6A6.toInt() else 0xFF575757.toInt())
    }
    AndroidRemoteViews(rv)
}

fun stepIcon(kind: String): Int = when (kind) { "search" -> R.drawable.ic_w_search; "read" -> R.drawable.ic_w_globe; "thought" -> R.drawable.ic_w_thought; else -> R.drawable.ic_w_tool }

@Composable
fun LiveContent(st: WidgetState, open: Intent, timeText: (Long) -> String = { "" }, elapsed: @Composable (Long) -> Unit = {}) {
    val size = LocalSize.current
    val big = size.height >= 200.dp
    val wide = size.width >= 200.dp
    val accent = WColors.accent(st.accent)
    val running = st.phase == WidgetState.Phase.Running || st.phase == WidgetState.Phase.NeedsInput
    val work = WidgetShow.work(st)
    val done = work == null && st.phase == WidgetState.Phase.Idle && !st.replyLine.isNullOrBlank()
    Column(GlanceModifier.fillMaxSize().appWidgetBackground().background(WColors.bg).cornerRadius(22.dp).padding(12.dp).clickable(actionStartActivity(open))) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(GlanceModifier.size(8.dp).background(if (running || work?.kind == "shipping") accent else if (done) WColors.muted else WColors.track).cornerRadius(4.dp)) {}
            Spacer(GlanceModifier.width(6.dp))
            Text(dev.dickey.hearth.notify.NotifyLogic.widgetTop(st.profile, work?.project ?: st.project.takeIf { st.phase != WidgetState.Phase.None }), style = TextStyle(color = WColors.secondary, fontSize = 12.sp), maxLines = 1, modifier = GlanceModifier.defaultWeight())
            when {
                st.phase == WidgetState.Phase.NeedsInput -> Chip("Needs you", true, st.accent)
                st.phase == WidgetState.Phase.Running -> Chip("Working", false, st.accent)
                work != null -> Chip(work.chip, false, st.accent, muted = true)
                done -> Chip("Done", false, st.accent, muted = true)
            }
        }
        Spacer(GlanceModifier.height(8.dp))
        when {
            running -> {
                if (st.subagents.isNotEmpty()) {
                    Column(GlanceModifier.fillMaxWidth().background(WColors.surface).cornerRadius(14.dp).padding(10.dp)) {
                        Text("Subagents", style = TextStyle(color = WColors.secondary, fontSize = 12.sp), maxLines = 1)
                        Spacer(GlanceModifier.height(8.dp))
                        st.subagents.forEachIndexed { index, subagent ->
                            if (index > 0) Spacer(GlanceModifier.height(8.dp))
                            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(GlanceModifier.size(8.dp).background(when (subagent.state) { "running" -> accent; "done" -> WColors.success; "failed" -> WColors.error; "queued" -> WColors.track; else -> WColors.muted }).cornerRadius(4.dp)) {}
                                Spacer(GlanceModifier.width(8.dp))
                                Column(GlanceModifier.defaultWeight()) {
                                    Text(subagent.description, style = TextStyle(color = WColors.text, fontSize = 14.sp, fontWeight = FontWeight.Medium), maxLines = 1)
                                    if (subagent.state == "running") {
                                        subagent.step?.takeIf { it.isNotBlank() }?.let { Text(it, style = TextStyle(color = WColors.secondary, fontSize = 12.sp), maxLines = 1) }
                                    }
                                }
                                Text(subagent.meta, style = TextStyle(color = WColors.muted, fontSize = 11.sp), maxLines = 1)
                            }
                        }
                    }
                } else {
                    Row(GlanceModifier.fillMaxWidth().background(WColors.surface).cornerRadius(14.dp).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Image(ImageProvider(if (st.phase == WidgetState.Phase.NeedsInput) R.drawable.ic_w_ask else stepIcon(st.stepKind)), null, GlanceModifier.size(20.dp), colorFilter = ColorFilter.tint(accent))
                        Spacer(GlanceModifier.width(8.dp))
                        Column(GlanceModifier.defaultWeight()) {
                            Text(if (st.phase == WidgetState.Phase.NeedsInput) "Waiting for your OK" else st.step ?: "Working", style = TextStyle(color = WColors.text, fontSize = 14.sp, fontWeight = FontWeight.Medium), maxLines = if (big || wide) 3 else 2)
                        }
                    }
                }
                Spacer(GlanceModifier.defaultWeight())
                if (st.startedAt > 0) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("for ", style = TextStyle(color = WColors.muted, fontSize = 12.sp))
                    elapsed(st.startedAt)
                }
            }
            work != null -> {
                Text(work.main, style = TextStyle(color = WColors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium), maxLines = 2)
                Spacer(GlanceModifier.defaultWeight())
                Text(work.small, style = TextStyle(color = WColors.muted, fontSize = 12.sp), maxLines = 2)
            }
            st.phase == WidgetState.Phase.Idle && !st.replyLine.isNullOrBlank() -> {
                Text(st.replyLine, style = TextStyle(color = WColors.text, fontSize = 15.sp), maxLines = if (big) 8 else if (wide) 4 else 3)
                Spacer(GlanceModifier.defaultWeight())
                if (st.replyAt > 0) Text(timeText(st.replyAt), style = TextStyle(color = WColors.muted, fontSize = 12.sp))
            }
            else -> {
                Text("Idle", style = TextStyle(color = WColors.text, fontSize = 15.sp))
                Spacer(GlanceModifier.defaultWeight())
                Text("Tap to open", style = TextStyle(color = WColors.muted, fontSize = 12.sp))
            }
        }
    }
}

/** A chat that is working or asking comes first; then a project that is shipping or ready to ship. */
object WidgetShow {
    fun work(st: WidgetState): WidgetWork? = st.work.takeIf { st.phase != WidgetState.Phase.Running && st.phase != WidgetState.Phase.NeedsInput }
}

@Composable
private fun Chip(label: String, attention: Boolean, accent: Long, muted: Boolean = false) {
    Box(GlanceModifier.background(if (muted) WColors.track else WColors.accentMuted(accent)).cornerRadius(10.dp).padding(horizontal = 8.dp, vertical = 2.dp)) {
        Text(label, style = TextStyle(color = if (muted) WColors.secondary else WColors.accent(accent), fontSize = 11.sp, fontWeight = FontWeight.Medium), maxLines = 1)
    }
}
