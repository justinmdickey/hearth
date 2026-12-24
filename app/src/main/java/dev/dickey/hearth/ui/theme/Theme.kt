package dev.dickey.hearth.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ripple
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.unit.dp

/** Design system tokens, dark first. Names match tokens.json. */
@Immutable
class HearthColors(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val raised: Color,
    val hairline: Color,
    val track: Color,
    val text: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentText: Color,
    val onAccent: Color,
    val accentMuted: Color,
    val scrim: Color,
    val error: Color,
    val destructive: Color,
    val success: Color,
    val warning: Color,
    val info: Color,
    /** Low-saturation state tints for block-level callouts and notices (treatment D, issue #5): the state colour at ~13-14% alpha. */
    val errorTint: Color,
    val successTint: Color,
    val warningTint: Color,
    val infoTint: Color,
    /** These are the colors on a sheet ([onSheet]). */
    val sheet: Boolean = false,
) {
    /** What lies in a group and is set apart from it. In light nothing is lighter than white, so it is a step darker. */
    val block: Color get() = if (sheet) raised else if (isDark) hairline else background
    /** Around a button that has no fill: a hairline is for groups, and cannot be told from one. */
    val buttonLine: Color get() = track

    /**
     * The same colors one step up, for what lies over the page: a sheet is as light as a group on the page, so its edge can be seen, and
     * fields and groups on it are a step lighter again. A sheet over a sheet looks the same.
     */
    fun onSheet(): HearthColors = if (sheet) this else HearthColors(
        isDark, background = surface, surface = raised, raised = if (isDark) hairline else background, hairline = if (isDark) track else hairline, track, text, textSecondary, textMuted, accent, accentText, onAccent, accentMuted, scrim,
        error, destructive, success, warning, info, errorTint, successTint, warningTint, infoTint, sheet = true,
    )
}

enum class ThemeChoice(val label: String) {
    System("System"), Light("Light"), Dark("Dark");

    companion object {
        /** Unknown means Dark (design system rule). */
        fun from(name: String?): ThemeChoice = entries.firstOrNull { it.name == name } ?: Dark
    }
}

enum class AccentChoice(val label: String, val value: Long, val textLight: Long) {
    Gold("Gold", 0xFFE9B949, 0xFF8A6100),
    Orange("Orange", 0xFFF08A4B, 0xFFAC5002),
    Red("Red", 0xFFE5646E, 0xFFC53046),
    Pink("Pink", 0xFFE883B5, 0xFFB0417D),
    Purple("Purple", 0xFFA98BFF, 0xFF7950D2),
    Blue("Blue", 0xFF5B9BF5, 0xFF1A68CC),
    Teal("Teal", 0xFF3CC4B5, 0xFF03776D),
    Green("Green", 0xFF6CC56F, 0xFF017C1C);

    companion object {
        fun from(name: String?): AccentChoice = entries.firstOrNull { it.name == name } ?: Gold
    }
}

fun hearthColors(dark: Boolean, accent: AccentChoice): HearthColors {
    val acc = Color(accent.value)
    return if (dark) HearthColors(
        isDark = true,
        background = Color(0xFF000000), surface = Color(0xFF0E0E0E), raised = Color(0xFF141414),
        hairline = Color(0xFF1A1A1A), track = Color(0xFF262626),
        text = Color(0xFFF2F2F2), textSecondary = Color(0xFFA6A6A6), textMuted = Color(0xFF8C8C8C),
        accent = acc, accentText = acc, onAccent = Color.Black, accentMuted = acc.copy(alpha = 0.16f),
        scrim = Color.Black.copy(alpha = 0.6f),
        error = Color(0xFFCF6679), destructive = Color(0xFFB3261E),
        success = Color(0xFF22C55E), warning = Color(0xFFF59E0B), info = Color(0xFF3B82F6),
        errorTint = Color(0xFFCF6679).copy(alpha = 0.14f), successTint = Color(0xFF22C55E).copy(alpha = 0.14f),
        warningTint = Color(0xFFF59E0B).copy(alpha = 0.13f), infoTint = Color(0xFF3B82F6).copy(alpha = 0.14f),
    ) else HearthColors(
        isDark = false,
        background = Color(0xFFF1F1EE), surface = Color(0xFFF9F9F7), raised = Color(0xFFFFFFFF),
        hairline = Color(0xFFE4E4E0), track = Color(0xFFD6D6D1),
        text = Color(0xFF161616), textSecondary = Color(0xFF575757), textMuted = Color(0xFF696969),
        accent = acc, accentText = Color(accent.textLight), onAccent = Color.Black, accentMuted = acc.copy(alpha = 0.20f),
        scrim = Color.Black.copy(alpha = 0.4f),
        error = Color(0xFFB3261E), destructive = Color(0xFFB3261E),
        success = Color(0xFF157A3C), warning = Color(0xFFA3530A), info = Color(0xFF1F5FCC),
        // Same state colours and alphas as dark; the light-theme state colours are darker for contrast.
        errorTint = Color(0xFFB3261E).copy(alpha = 0.14f), successTint = Color(0xFF157A3C).copy(alpha = 0.14f),
        warningTint = Color(0xFFA3530A).copy(alpha = 0.13f), infoTint = Color(0xFF1F5FCC).copy(alpha = 0.14f),
    )
}

val LocalHearthColors = compositionLocalOf { hearthColors(true, AccentChoice.Gold) }

object Hearth {
    val colors: HearthColors @Composable @ReadOnlyComposable get() = LocalHearthColors.current
    val type = HearthType
}

object Space {
    val s1 = 4.dp
    val s2 = 8.dp
    val s3 = 12.dp
    val s4 = 16.dp
    val s5 = 20.dp
    val s6 = 24.dp
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HearthTheme(theme: ThemeChoice, accent: AccentChoice, content: @Composable () -> Unit) {
    val dark = when (theme) {
        ThemeChoice.Dark -> true
        ThemeChoice.Light -> false
        ThemeChoice.System -> isSystemInDarkTheme()
    }
    val colors = remember(dark, accent) { hearthColors(dark, accent) }
    val scheme = remember(colors) {
        val base = if (colors.isDark) darkColorScheme() else lightColorScheme()
        base.copy(
            primary = colors.accent, onPrimary = colors.onAccent,
            background = colors.background, onBackground = colors.text,
            surface = colors.surface, onSurface = colors.text,
            surfaceVariant = colors.surface, onSurfaceVariant = colors.textSecondary,
            surfaceContainer = colors.raised, surfaceContainerHigh = colors.raised, surfaceContainerHighest = colors.raised,
            surfaceContainerLow = colors.surface, surfaceContainerLowest = colors.background,
            outline = colors.track, outlineVariant = colors.hairline,
            error = colors.error, onError = colors.text, scrim = Color.Black,
        )
    }
    CompositionLocalProvider(LocalHearthColors provides colors) {
        MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography) {
            // A root background and a default content colour: no black-on-black text.
            CompositionLocalProvider(LocalContentColor provides colors.text) {
                Box(Modifier.fillMaxSize().background(colors.background)) { content() }
            }
        }
    }
}
