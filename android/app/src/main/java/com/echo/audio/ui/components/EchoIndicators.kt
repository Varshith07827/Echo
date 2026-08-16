package com.echo.audio.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.echo.audio.ui.theme.EchoSpacing
import com.echo.audio.ui.theme.EchoThemeTokens
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.sin

/**
 * A small state dot with a slow breathing pulse when live.
 *
 * The pulse is what distinguishes "connected right now" from "was connected" at
 * a glance, without any text changing.
 */
@Composable
fun StatusDot(
    color: Color,
    live: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 8.dp,
) {
    val transition = rememberInfiniteTransition(label = "statusPulse")
    val pulse by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "statusPulseAlpha",
    )

    Box(
        modifier = modifier
            .size(size)
            .alpha(if (live) pulse else 1f)
            .clip(CircleShape)
            .background(color),
    )
}

/**
 * A labelled metric, e.g. "LATENCY / 46 ms".
 *
 * The unit is a separate, dimmer run of text so the number itself stays the
 * thing the eye lands on.
 */
@Composable
fun MetricTile(
    label: String,
    value: String,
    unit: String? = null,
    modifier: Modifier = Modifier,
) {
    val palette = EchoThemeTokens.palette
    val typography = EchoThemeTokens.typography

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(EchoSpacing.sm)) {
        EchoLabel(label)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(text = value, style = typography.metric, color = palette.textPrimary)
            if (unit != null) {
                Text(
                    text = " $unit",
                    style = typography.body,
                    color = palette.textSecondary,
                )
            }
        }
    }
}

/**
 * A scrolling level meter driven by the real peak amplitude of the audio being
 * captured.
 *
 * This is fed by [com.echo.audio.streaming.StreamingState.outputLevel] rather
 * than being a decorative loop, so it doubles as diagnostics: flat bars while a
 * track is playing means the source app has opted out of playback capture, which
 * is the single most common support question this project will get.
 */
@Composable
fun Waveform(
    level: Float,
    active: Boolean,
    modifier: Modifier = Modifier,
    barCount: Int = 48,
) {
    val palette = EchoThemeTokens.palette

    // A fixed-length history, oldest first, scrolled one slot per sample. Keyed
    // on barCount so the buffer is rebuilt rather than left the wrong length if
    // a caller ever varies it.
    val history = remember(barCount) {
        mutableStateListOf<Float>().apply { repeat(barCount) { add(0f) } }
    }

    // Idle animation phase, used only when nothing is streaming.
    val transition = rememberInfiniteTransition(label = "waveIdle")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "waveIdlePhase",
    )

    // The sampling loop must not restart every time the level changes — that
    // would reset the scroll 25 times a second. But a plain capture of `level`
    // inside a LaunchedEffect keyed only on `active` would freeze at whatever
    // value was current when the effect started. rememberUpdatedState gives the
    // long-lived coroutine a live view of the latest value instead.
    val currentLevel by rememberUpdatedState(level)

    // Sampling on a timer rather than on every recomposition keeps the scroll
    // speed constant and independent of how often the engine happens to publish.
    LaunchedEffect(active) {
        while (true) {
            history.removeAt(0)
            history.add(if (active) currentLevel else 0f)
            delay(40)
        }
    }

    Canvas(modifier = modifier.fillMaxWidth().height(72.dp)) {
        val slotWidth = size.width / barCount
        val barWidth = slotWidth * 0.45f
        val centerY = size.height / 2f
        val minHeight = 2.dp.toPx()

        history.forEachIndexed { index, sample ->
            // Taper the leading edge so bars fade in rather than pop.
            val ageFade = (index + 1f) / barCount

            val amplitude = if (active) {
                sample
            } else {
                // A barely-there idle ripple: the interface stays alive without
                // implying audio is flowing.
                (sin(phase + index * 0.35f) * 0.5f + 0.5f) * 0.06f
            }

            val barHeight = max(minHeight, amplitude * size.height * 0.9f)
            val x = index * slotWidth + (slotWidth - barWidth) / 2f

            drawRoundRect(
                color = if (active) palette.accent else palette.textTertiary,
                topLeft = Offset(x, centerY - barHeight / 2f),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                alpha = if (active) 0.35f + 0.65f * ageFade else 0.5f,
            )
        }
    }
}

/**
 * Nothing-style dot matrix, used sparingly as a texture accent.
 *
 * Drawn on a Canvas rather than composed from Boxes: a 20×6 grid would be 120
 * layout nodes for something that is purely decorative and never interactive.
 */
@Composable
fun DotMatrix(
    modifier: Modifier = Modifier,
    columns: Int = 24,
    rows: Int = 4,
    dotRadius: Dp = 1.5.dp,
) {
    val palette = EchoThemeTokens.palette

    Canvas(modifier = modifier.fillMaxSize()) {
        val radius = dotRadius.toPx()
        val stepX = size.width / columns
        val stepY = size.height / max(1, rows)

        for (row in 0 until rows) {
            for (column in 0 until columns) {
                // Fade toward the trailing edge so the texture dissolves rather
                // than stopping at a hard line.
                val fade = 1f - (column.toFloat() / columns) * 0.85f
                drawCircle(
                    color = palette.textTertiary,
                    radius = radius,
                    center = Offset(
                        x = stepX * column + stepX / 2f,
                        y = stepY * row + stepY / 2f,
                    ),
                    alpha = 0.5f * fade,
                )
            }
        }
    }
}
