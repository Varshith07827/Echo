package com.echo.audio.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Echo's palette.
 *
 * Monochrome by default, with a single accent that carries every piece of
 * meaning in the interface. Restricting colour to one hue is what lets state be
 * read at a glance: if something is coloured, it is live.
 */
object EchoColors {
    val Background = Color(0xFF0A0A0A)
    val Surface = Color(0xFF111111)

    /** One step up from [Surface], for controls resting on a card. */
    val SurfaceElevated = Color(0xFF1A1A1A)

    /** Hairline separators. Low alpha so they read as an edge, not a line. */
    val Outline = Color(0x14FFFFFF)

    val TextPrimary = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFF9A9A9A)
    val TextTertiary = Color(0xFF5A5A5A)

    /** Nothing's signature red. */
    val AccentRed = Color(0xFFD71921)

    /** macOS system blue. */
    val AccentBlue = Color(0xFF0A84FF)

    val Success = Color(0xFF32D74B)
    val Warning = Color(0xFFFF9F0A)
    val Error = Color(0xFFFF453A)
}

/** The two accents the user can choose between, per the product brief. */
enum class EchoAccent(val label: String, val color: Color) {
    Red("Nothing Red", EchoColors.AccentRed),
    Blue("macOS Blue", EchoColors.AccentBlue),
}

/**
 * Semantic colour roles, resolved once per theme and read through
 * [LocalEchoPalette]. Components reference roles ("accent", "textSecondary")
 * rather than raw values, so changing the accent is a single swap here.
 */
@Immutable
data class EchoPalette(
    val background: Color = EchoColors.Background,
    val surface: Color = EchoColors.Surface,
    val surfaceElevated: Color = EchoColors.SurfaceElevated,
    val outline: Color = EchoColors.Outline,
    val textPrimary: Color = EchoColors.TextPrimary,
    val textSecondary: Color = EchoColors.TextSecondary,
    val textTertiary: Color = EchoColors.TextTertiary,
    val accent: Color = EchoColors.AccentRed,
    val success: Color = EchoColors.Success,
    val warning: Color = EchoColors.Warning,
    val error: Color = EchoColors.Error,
)
