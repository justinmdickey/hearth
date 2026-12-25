package dev.dickey.hearth.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Line icons from the design: 24 grid, 1.75 stroke, round caps. */
private fun line(name: String, vararg paths: String, filled: List<String> = emptyList(), stroke: Float = 1.75f): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        paths.forEach {
            addPath(
                pathData = addPathNodes(it), stroke = SolidColor(Color.Black), strokeLineWidth = stroke,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
        }
        filled.forEach { addPath(pathData = addPathNodes(it), fill = SolidColor(Color.Black)) }
    }.build()

object HIcons {
    val Back = line("back", "M15 5l-7 7 7 7")
    val More = line("more", filled = listOf("M12 3.8a1.4 1.4 0 1 0 0 2.8 1.4 1.4 0 0 0 0-2.8z", "M12 10.6a1.4 1.4 0 1 0 0 2.8 1.4 1.4 0 0 0 0-2.8z", "M12 17.4a1.4 1.4 0 1 0 0 2.8 1.4 1.4 0 0 0 0-2.8z"))
    val Search = line("search", "M11 5a6 6 0 1 0 0 12 6 6 0 0 0 0-12z", "M16 16l4.5 4.5")
    /** The arch with its ember: opens Brain. */
    val Arch = line("arch", "M5 20v-8a7 7 0 0 1 14 0v8", filled = listOf("M12 14.2a2 2 0 1 0 0 4 2 2 0 0 0 0-4z"))
    val Chat = line("chat", "M4 5h16v11H9l-5 4z")
    val Pulse = line("pulse", "M3 12h4l2.5-6 4 12 2.5-6h5", stroke = 2f)
    val Gear = line("gear", "M12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6z", "M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M5.6 18.4l2.1-2.1M16.3 7.7l2.1-2.1")
    val Plus = line("plus", "M12 5v14", "M5 12h14")
    val Mic = line("mic", "M12 3.5a3 3 0 0 1 3 3V12a3 3 0 0 1-6 0V6.5a3 3 0 0 1 3-3z", "M6 11a6 6 0 0 0 12 0", "M12 17v3.5")
    val Wave = line("wave", "M4 10v4", "M8 6.5v11", "M12 3.5v17", "M16 7.5v9", "M20 10v4")
    val Send = line("send", "M12 19V6", "M6 11.5l6-6 6 6", stroke = 2.2f)
    val Stop = line("stop", filled = listOf("M8 7h8a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H8a1 1 0 0 1-1-1V8a1 1 0 0 1 1-1z"))
    val Close = line("close", "M6 6l12 12", "M18 6L6 18")
    val Chevron = line("chevron", "M9 5l7 7-7 7")
    val ChevronUp = line("chevron-up", "M5 15l7-7 7 7")
    val ChevronDown = line("chevron-down", "M5 9l7 7 7-7")
    val Check = line("check", "M5 12.5l4.5 4.5L19 7.5", stroke = 2.2f)
    val Trash = line("trash", "M5 7h14", "M10 7V5h4v2", "M7 7l1 12h8l1-12")
    val Edit = line("edit", "M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z")
    val Globe = line("globe", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z", "M3 12h18", "M12 3c3 3 3 15 0 18", "M12 3c-3 3-3 15 0 18")
    val Tool = line("tool", "M14.5 6.5a4 4 0 0 0-5 5L4 17l3 3 5.5-5.5a4 4 0 0 0 5-5l-2.5 2.5-2.5-.5-.5-2.5z")
    val Thought = line("thought", "M7 17a4 4 0 0 1 .5-8 5 5 0 0 1 9.5 1.5A3.5 3.5 0 0 1 16.5 17z")
    val Doc = line("doc", "M7 3.5h7l4 4V20a.5.5 0 0 1-.5.5h-10.5a.5.5 0 0 1-.5-.5V4a.5.5 0 0 1 .5-.5z", "M14 3.5V8h4")
    val Minus = line("minus", "M5 12h14")
    val Copy = line("copy", "M9 9h10a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1V10a1 1 0 0 1 1-1z", "M5 15V5a1 1 0 0 1 1-1h10")
    val Expand = line("expand", "M4 9V4h5", "M20 9V4h-5", "M4 15v5h5", "M20 15v5h-5")
    val Wrap = line("wrap", "M4 7h16", "M4 12h12a3 3 0 0 1 0 6h-4", "M14 16l-2 2 2 2", "M4 17h4")
    val Download = line("download", "M12 4v11", "M7 11l5 5 5-5", "M5 20h14")
    val Pin = line("pin", "M9 4h6l-1 6 3 3H7l3-3z", "M12 13v7")
    val Share = line("share", "M12 15V4", "M7.5 8.5L12 4l4.5 4.5", "M5 13v6a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-6")
    val Sort = line("sort", "M4 7h16", "M7 12h10", "M10 17h4")
    val Clock = line("clock", "M12 4a8 8 0 1 0 0 16 8 8 0 0 0 0-16z", "M12 8v4.5l3 1.5")
    /** A page with a bar across the top: the Artifacts tab. */
    val Artifacts = line("artifacts", "M5 4.5h14a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-13a1 1 0 0 1 1-1z", "M4 9h16")
    val Inbox = line("inbox", "M4 13l2.5-8h11L20 13v5.5a.5.5 0 0 1-.5.5h-15a.5.5 0 0 1-.5-.5z", "M4 13h4.5a3.5 3.5 0 0 0 7 0H20")
    /** What is taken hold of to move a line. */
    val Grip = line("grip", "M5 9h14", "M5 15h14")
    val Menu = line("menu", "M4 7h16", "M4 12h16", "M4 17h10")
    val NewChat = line("new-chat", "M12 5H6a2 2 0 0 0-2 2v11a2 2 0 0 0 2 2h11a2 2 0 0 0 2-2v-6", "M17.5 3.5a2.1 2.1 0 0 1 3 3L12 15l-4 1 1-4z")
    val Retry = line("retry", "M4 12a8 8 0 1 0 2.5-5.8", "M4 4v4h4")
    val Speak = line("speak", "M4 9.5v5h3.5l4.5 4v-13l-4.5 4z", "M15.5 9a4 4 0 0 1 0 6", "M18 6.5a8 8 0 0 1 0 11")
    val Shield = line("shield", "M12 3l7 3v5c0 4.5-3 8.5-7 10-4-1.5-7-5.5-7-10V6z")
    val Book = line("book", "M5 4.5h10a3 3 0 0 1 3 3V20H8a3 3 0 0 1-3-3z", "M5 17a3 3 0 0 1 3-3h10")
    val File = line("file", "M7 3.5h7l4 4V20a.5.5 0 0 1-.5.5h-10.5a.5.5 0 0 1-.5-.5V4a.5.5 0 0 1 .5-.5z", "M14 3.5V8h4", "M9 13h6", "M9 16.5h6")
    val Cloud = line("cloud", "M7 18a4 4 0 0 1-.5-8 5.5 5.5 0 0 1 10.6 1.5A3.3 3.3 0 0 1 17 18z")
    val Server = line("server", "M5 4.5h14a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z", "M5 12.5h14a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1v-5a1 1 0 0 1 1-1z", "M8 8h.01", "M8 16h.01")
    val Home = line("home", "M4 11l8-7 8 7", "M6 10v9a1 1 0 0 0 1 1h10a1 1 0 0 0 1-1v-9")
    val Folder = line("folder", "M3.5 7.5a2 2 0 0 1 2-2h3.6l2 2.2h7.4a2 2 0 0 1 2 2v7.8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z")
    val Lock = line("lock", "M6 11h12v8.5H6z", "M8.5 11V8a3.5 3.5 0 0 1 7 0v3")
    val Branch = line("branch", "M7 4.5v15", "M17 4.5v3a4 4 0 0 1-4 4H7", "M7 4.6a1.2 1.2 0 1 0 0-.1", "M17 4.6a1.2 1.2 0 1 0 0-.1", "M7 19.6a1.2 1.2 0 1 0 0-.1")
    val Briefcase = line("briefcase", "M4 8h16v11H4z", "M9 8V5h6v3", "M4 13h16")
    val Image = line("image", "M5 5h14a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z", "M4 16l5-5 4 4 2-2 5 5")
}

@Composable
fun HIcon(icon: ImageVector, description: String?, tint: Color, size: Dp = 24.dp, modifier: Modifier = Modifier) {
    Icon(icon, contentDescription = description, tint = tint, modifier = modifier.size(size))
}
