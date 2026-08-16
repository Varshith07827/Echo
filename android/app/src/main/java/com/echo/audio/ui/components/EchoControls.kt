package com.echo.audio.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.echo.audio.ui.theme.EchoRadius
import com.echo.audio.ui.theme.EchoSpacing
import com.echo.audio.ui.theme.EchoThemeTokens

/** Visual weight of a [PillButton]. */
enum class PillStyle {
    /** Filled with the accent. At most one of these is on screen at a time. */
    Primary,

    /** Outlined. Everything else. */
    Secondary,
}

/**
 * The app's only button.
 *
 * Presses animate a subtle scale-down on a spring rather than a ripple. A ripple
 * is a Material signature, and on a monochrome dark surface it reads as a smudge;
 * a physical squash communicates the same "I got that" more quietly and matches
 * the macOS/Arc feel the brief asks for.
 */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Primary,
    enabled: Boolean = true,
) {
    val palette = EchoThemeTokens.palette
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "pillScale",
    )

    val containerColor by animateColorAsState(
        targetValue = when {
            !enabled -> palette.surfaceElevated
            style == PillStyle.Primary -> palette.accent
            else -> Color.Transparent
        },
        label = "pillContainer",
    )

    val contentColor = when {
        !enabled -> palette.textTertiary
        style == PillStyle.Primary -> Color.White
        else -> palette.textPrimary
    }

    Box(
        modifier = modifier
            .scale(scale)
            .clip(RoundedCornerShape(EchoRadius.pill))
            .background(containerColor)
            .then(
                if (style == PillStyle.Secondary && enabled) {
                    Modifier.border(1.dp, palette.outline, RoundedCornerShape(EchoRadius.pill))
                } else {
                    Modifier
                },
            )
            .clickable(
                interactionSource = interactionSource,
                // No ripple: the scale animation is the entire press affordance.
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = EchoSpacing.xl, vertical = EchoSpacing.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = EchoThemeTokens.typography.button,
            color = contentColor,
        )
    }
}

/**
 * Segmented accent picker.
 *
 * Each option is rendered in its own colour, so the control previews the choice
 * instead of describing it — no label is needed to explain what "Red" means.
 */
@Composable
fun <T> EchoSegmentedControl(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    tint: (T) -> Color,
    modifier: Modifier = Modifier,
) {
    val palette = EchoThemeTokens.palette

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(EchoRadius.control))
            .background(palette.surfaceElevated)
            .padding(EchoSpacing.xs),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val background by animateColorAsState(
                targetValue = if (isSelected) tint(option) else Color.Transparent,
                label = "segmentBackground",
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(EchoRadius.control - EchoSpacing.xs))
                    .background(background)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.RadioButton,
                        onClick = { onSelect(option) },
                    )
                    .padding(vertical = EchoSpacing.sm),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(option),
                    style = EchoThemeTokens.typography.label,
                    color = if (isSelected) Color.White else palette.textSecondary,
                )
            }
        }
    }
}

/** Convenience wrapper for a full-width primary action. */
@Composable
fun PrimaryAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    style: PillStyle = PillStyle.Primary,
) {
    PillButton(
        text = text,
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        style = style,
        enabled = enabled,
    )
}
