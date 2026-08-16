package com.echo.audio.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Spacing scale. Every gap in the app comes from here, on a 4 dp grid, so that
 * rhythm is consistent without any screen hard-coding a number.
 */
object EchoSpacing {
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 16.dp
    val lg: Dp = 24.dp
    val xl: Dp = 32.dp
    val xxl: Dp = 48.dp
}

/** Corner radii. Generous, in the Nothing/Arc idiom. */
object EchoRadius {
    val card: Dp = 24.dp
    val control: Dp = 16.dp

    /** Used for pill buttons; larger than any button height, so it stays round. */
    val pill: Dp = 999.dp
}

val LocalEchoPalette = staticCompositionLocalOf { EchoPalette() }
val LocalEchoTypography = staticCompositionLocalOf { EchoTypography() }

/**
 * Echo's theme.
 *
 * This deliberately does not use MaterialTheme. The brief calls for an interface
 * that is explicitly *not* Material, and inheriting Material's colour roles and
 * component defaults would mean fighting them in every component. Providing a
 * small purpose-built palette and type scale is less code than overriding
 * Material would be, and leaves no default styling to leak through.
 *
 * Echo is dark-only by design: it is a utility whose job is to be nearly
 * invisible while music plays. A light palette would be a second set of tokens
 * to maintain for a screen that is glanced at, not read. Adding one later means
 * selecting a different [EchoPalette] here; no call site changes.
 */
@Composable
fun EchoTheme(
    accent: EchoAccent = EchoAccent.Red,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalEchoPalette provides EchoPalette(accent = accent.color),
        LocalEchoTypography provides EchoTypography(),
        content = content,
    )
}

/** Shorthand accessors, so components read `EchoTheme.palette.accent`. */
object EchoThemeTokens {
    val palette: EchoPalette
        @Composable get() = LocalEchoPalette.current

    val typography: EchoTypography
        @Composable get() = LocalEchoTypography.current
}
