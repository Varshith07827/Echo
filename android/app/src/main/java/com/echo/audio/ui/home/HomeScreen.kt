package com.echo.audio.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.echo.audio.protocol.PayloadCodec
import com.echo.audio.streaming.StreamingStatus
import com.echo.audio.ui.components.DotMatrix
import com.echo.audio.ui.components.EchoCard
import com.echo.audio.ui.components.EchoDetailRow
import com.echo.audio.ui.components.EchoLabel
import com.echo.audio.ui.components.EchoSegmentedControl
import com.echo.audio.ui.components.MetricTile
import com.echo.audio.ui.components.PillStyle
import com.echo.audio.ui.components.PrimaryAction
import com.echo.audio.ui.components.StatusDot
import com.echo.audio.ui.components.Waveform
import com.echo.audio.ui.theme.EchoAccent
import com.echo.audio.ui.theme.EchoRadius
import com.echo.audio.ui.theme.EchoSpacing
import com.echo.audio.ui.theme.EchoThemeTokens

/**
 * The whole phone interface: one scrolling column, no navigation.
 *
 * Echo has a single job, so it gets a single screen. Anything that would become
 * a second screen (settings, stats) is instead a section here, revealed only
 * when it has something to say.
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    qrCode: ImageBitmap?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onAccentSelected: (EchoAccent) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * A transient message owned by the Activity — a denied permission or a
     * cancelled consent dialog. Kept separate from engine failures because it
     * describes something that happened *before* the engine was involved.
     */
    notice: String? = null,
) {
    val palette = EchoThemeTokens.palette
    val typography = EchoThemeTokens.typography
    val streaming = state.streaming

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = EchoSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(EchoSpacing.md),
    ) {
        Spacer(Modifier.height(EchoSpacing.xl))

        Header()

        StatusCard(state = state)

        // Metrics only exist once there is something to measure. Showing "—"
        // placeholders while idle would add visual weight with no information.
        AnimatedVisibility(
            visible = streaming.isStreaming,
            enter = fadeIn(tween(220)) + expandVertically(tween(220)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(160)),
        ) {
            MetricsCard(state = state)
        }

        AnimatedVisibility(
            visible = streaming.isStreaming && (streaming.httpUrl != null),
            enter = fadeIn(tween(220)) + expandVertically(tween(220)),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(160)),
        ) {
            ConnectionCard(
                url = streaming.httpUrl.orEmpty(),
                ipAddress = streaming.ipAddress.orEmpty(),
                port = streaming.port,
                qrCode = qrCode,
            )
        }

        // An engine failure outranks a UI notice: if capture actually broke,
        // that is the more useful thing to read.
        val problem = (streaming.status as? StreamingStatus.Failed)?.message ?: notice
        problem?.let { ErrorCard(message = it) }

        Spacer(Modifier.height(EchoSpacing.xs))

        ActionButtons(
            isStreaming = streaming.isStreaming,
            isBusy = streaming.isBusy,
            onStart = onStart,
            onStop = onStop,
        )

        AppearanceCard(
            accent = state.accent,
            onAccentSelected = onAccentSelected,
        )

        Waveform(
            level = streaming.outputLevel,
            active = streaming.isStreaming,
            modifier = Modifier.padding(vertical = EchoSpacing.sm),
        )

        Text(
            text = if (streaming.isStreaming) {
                "Streaming ${formatUptime(streaming.uptimeMs)}"
            } else {
                "Local network only · nothing leaves your Wi-Fi"
            },
            style = typography.body,
            color = palette.textTertiary,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(EchoSpacing.xl))
    }
}

@Composable
private fun Header() {
    val palette = EchoThemeTokens.palette

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Echo",
            style = EchoThemeTokens.typography.display,
            color = palette.textPrimary,
        )
        Spacer(Modifier.width(EchoSpacing.md))
        // The dot matrix fills the space beside the wordmark, giving the header
        // its Nothing-flavoured texture without adding another element to read.
        DotMatrix(
            modifier = Modifier
                .weight(1f)
                .height(28.dp),
            columns = 18,
            rows = 3,
        )
    }
}

@Composable
private fun StatusCard(state: HomeUiState) {
    val palette = EchoThemeTokens.palette
    val typography = EchoThemeTokens.typography
    val streaming = state.streaming

    val (dotColor, statusText) = when (streaming.status) {
        is StreamingStatus.Idle -> palette.textTertiary to "Not streaming"
        is StreamingStatus.Starting -> palette.warning to "Starting…"
        is StreamingStatus.Streaming -> when {
            state.clients.isEmpty() -> palette.warning to "Waiting for a device"
            else -> palette.success to "Connected"
        }
        is StreamingStatus.Failed -> palette.error to "Stopped"
    }

    EchoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color = dotColor, live = streaming.isStreaming)
            Spacer(Modifier.width(EchoSpacing.sm))
            Text(text = statusText, style = typography.title, color = palette.textPrimary)
        }

        Spacer(Modifier.height(EchoSpacing.md))

        EchoDetailRow(
            label = "Device",
            value = state.primaryClient?.displayName ?: "None",
        )

        if (state.clients.size > 1) {
            Spacer(Modifier.height(EchoSpacing.sm))
            EchoDetailRow(
                label = "Also listening",
                value = "${state.clients.size - 1} more",
            )
        }
    }
}

@Composable
private fun MetricsCard(state: HomeUiState) {
    val streaming = state.streaming
    val latency = state.primaryClient?.latencyMs

    EchoCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MetricTile(
                label = "Latency",
                // Null until the browser has completed a round trip; an em dash
                // is honest, where "0 ms" would be a lie.
                value = latency?.toString() ?: "—",
                unit = if (latency != null) "ms" else null,
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "Bitrate",
                value = formatBitrate(streaming.bitrateBps),
                unit = "kbps",
                modifier = Modifier.weight(1f),
            )
        }

        state.primaryClient?.let { client ->
            Spacer(Modifier.height(EchoSpacing.md))
            client.qualityPreset?.let { preset ->
                EchoDetailRow(label = "Preset", value = preset.replaceFirstChar(Char::uppercase))
                Spacer(Modifier.height(EchoSpacing.sm))
            }
            EchoDetailRow(
                label = "Codec",
                // Worth showing because it is the one property of the stream
                // the user cannot hear: 128 kbps Opus and raw PCM sound alike,
                // but they mean very different things for battery and bandwidth.
                value = when (client.codec) {
                    // The effective bitrate, not the default: a listener may
                    // have requested a lower one, and showing the default would
                    // contradict what the browser is displaying.
                    PayloadCodec.OPUS ->
                        streaming.opusBitrateBps
                            ?.let { "Opus · ${it / 1000} kbps" }
                            ?: "Opus"
                    PayloadCodec.PCM_S16LE -> "PCM · uncompressed"
                },
            )
        }

        if (streaming.droppedPackets > 0) {
            Spacer(Modifier.height(EchoSpacing.md))
            EchoDetailRow(
                label = "Dropped",
                value = "${streaming.droppedPackets} packets",
            )
        }
    }
}

@Composable
private fun ConnectionCard(
    url: String,
    ipAddress: String,
    port: Int,
    qrCode: ImageBitmap?,
) {
    val palette = EchoThemeTokens.palette
    val typography = EchoThemeTokens.typography

    EchoCard {
        EchoLabel("Open on your Mac")
        Spacer(Modifier.height(EchoSpacing.sm))
        Text(text = url, style = typography.mono, color = palette.textPrimary)

        Spacer(Modifier.height(EchoSpacing.lg))

        if (qrCode != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = EchoSpacing.xxl),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = qrCode,
                    contentDescription = "QR code linking to $url",
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        // White plate behind the code: scanners need the quiet
                        // zone to be light, and the card surface is near-black.
                        .clip(RoundedCornerShape(EchoRadius.control))
                        .background(androidx.compose.ui.graphics.Color.White)
                        .padding(EchoSpacing.md),
                    contentScale = ContentScale.Fit,
                )
            }
            Spacer(Modifier.height(EchoSpacing.md))
        }

        EchoDetailRow(label = "IP address", value = ipAddress)
        Spacer(Modifier.height(EchoSpacing.sm))
        EchoDetailRow(label = "Port", value = port.toString())
    }
}

@Composable
private fun ErrorCard(message: String) {
    val palette = EchoThemeTokens.palette

    EchoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(RoundedCornerShape(EchoRadius.pill))
                    .background(palette.error),
            )
            Spacer(Modifier.width(EchoSpacing.sm))
            EchoLabel("Something went wrong")
        }
        Spacer(Modifier.height(EchoSpacing.sm))
        Text(
            text = message,
            style = EchoThemeTokens.typography.body,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun ActionButtons(
    isStreaming: Boolean,
    isBusy: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    // One button, not two. Start and Stop are the same affordance in opposite
    // states, and a permanently disabled Stop button would be visual noise for
    // the majority of the app's life.
    if (isStreaming) {
        PrimaryAction(
            text = "Stop streaming",
            onClick = onStop,
            style = PillStyle.Secondary,
        )
    } else {
        PrimaryAction(
            text = if (isBusy) "Starting…" else "Start streaming",
            onClick = onStart,
            enabled = !isBusy,
        )
    }
}

@Composable
private fun AppearanceCard(
    accent: EchoAccent,
    onAccentSelected: (EchoAccent) -> Unit,
) {
    EchoCard {
        EchoLabel("Accent")
        Spacer(Modifier.height(EchoSpacing.md))
        EchoSegmentedControl(
            options = EchoAccent.entries.toList(),
            selected = accent,
            onSelect = onAccentSelected,
            label = { it.label },
            tint = { it.color },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ------------------------------------------------------------- formatting

/** Bits per second → whole kbps. Sub-kbps precision is noise at 1.5 Mbps. */
private fun formatBitrate(bitsPerSecond: Int): String = (bitsPerSecond / 1000).toString()

private fun formatUptime(millis: Long): String {
    val totalSeconds = millis / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "for %d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "for %d:%02d".format(minutes, seconds)
    }
}
