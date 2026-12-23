package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** A link out of an artifact page: what the "Open in browser?" question shows. */
object LinkAsk {
    /** More than this after the "?" or "#", or an address this long overall, is called out: it can carry data away. */
    const val LONG_TAIL = 200
    const val LONG_ALL = 500

    /**
     * The site an http(s) address really goes to, the way a browser reads it: what follows the last "@" of the part before the
     * first "/", "?" or "#", without the port. null when there is none, or when it holds anything that is not a plain host name:
     * such an address is not offered at all.
     */
    fun host(url: String): String? {
        val start = when {
            url.startsWith("https://", ignoreCase = true) -> 8
            url.startsWith("http://", ignoreCase = true) -> 7
            else -> return null
        }
        val authority = url.substring(start).takeWhile { it != '/' && it != '?' && it != '#' && it != '\\' }
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) { if (']' in hostPort) hostPort.substringBefore(']') + "]" else return null } else hostPort.substringBefore(':')
        return host.lowercase().takeIf { h -> h.isNotEmpty() && h.all { it in 'a'..'z' || it in '0'..'9' || it in ".-_[]:" } }
    }

    /** Characters after the first "?" or "#". */
    fun tail(url: String): Int = url.indexOfFirst { it == '?' || it == '#' }.let { if (it < 0) 0 else url.length - it - 1 }

    fun long(url: String) = tail(url) > LONG_TAIL || url.length > LONG_ALL

    /** The line that calls out a long address, or null. */
    fun longNote(url: String): String? = if (long(url)) "Long address · ${"%,d".format(java.util.Locale.US, url.length)} characters" else null
}

/**
 * Decides whether a page's navigation may raise the question. It takes a real tap, one question per tap: a page cannot raise it by
 * itself, raise a second one behind the first, or raise it again after Cancel without a new tap.
 */
class LinkGate(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private var armed = false
    private var open = false
    private var closedAt: Long? = null

    /** A finger went down on the page. */
    fun touched() { armed = true }

    /** True when the question may be shown for [url]; it then counts as open until [closed]. */
    fun offer(url: String, gesture: Boolean, mainFrame: Boolean): Boolean {
        if (!gesture || !mainFrame || open || LinkAsk.host(url) == null) return false
        // No touch seen (a screen reader activates a link without one): allowed, but never soon after the last question closed,
        // which is as long as a page keeps the credit of one tap.
        val quiet = closedAt?.let { now() - it >= QUIET_MS } ?: true
        if (!armed && !quiet) return false
        armed = false; open = true
        return true
    }

    fun closed() { open = false; closedAt = now() }

    companion object { const val QUIET_MS = 6_000L }
}

/** "Open in browser?": the site large, the whole address below it (it scrolls), a long address called out. */
@Composable
fun LinkAskDialog(url: String, onOpen: () -> Unit, onCancel: () -> Unit) {
    Dialog(onDismissRequest = onCancel) { LinkAskCard(url, onOpen, onCancel) }
}

@Composable
fun LinkAskCard(url: String, onOpen: () -> Unit, onCancel: () -> Unit) {
    val c = Hearth.colors
    val shown = remember(url) { ApprovalText.visible(url) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.raised).padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Open in browser?", style = HearthType.label, color = c.textSecondary)
        Text(LinkAsk.host(url).orEmpty(), style = HearthType.title.copy(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold), color = c.text, modifier = Modifier.testTag("link-host"))
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.surface).heightIn(max = 152.dp).testTag("link-address").verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text(shown, style = HearthType.code, color = c.textSecondary)
        }
        LinkAsk.longNote(url)?.let { Text(it, style = HearthType.caption, color = c.warning) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            TextAction("Cancel", onCancel, color = c.textSecondary)
            TextAction("Open", onOpen)
        }
    }
}
