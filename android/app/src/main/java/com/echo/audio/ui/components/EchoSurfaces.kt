package com.echo.audio.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.echo.audio.ui.theme.EchoRadius
import com.echo.audio.ui.theme.EchoSpacing
import com.echo.audio.ui.theme.EchoThemeTokens
import androidx.compose.material3.Text

/**
 * The app's one container primitive: a soft, hairline-outlined card.
 *
 * Elevation is expressed with a 1 px outline rather than a drop shadow. On a
 * near-black background a Material shadow is invisible, so an outline is what
 * actually separates the surface from the page — and it reads as the crisp
 * glass edge the design language calls for.
 */
@Composable
fun EchoCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = EchoThemeTokens.palette
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(EchoRadius.card))
            .background(palette.surface)
            .border(1.dp, palette.outline, RoundedCornerShape(EchoRadius.card))
            .padding(EchoSpacing.lg),
        content = content,
    )
}

/**
 * A small uppercase caption. Used for every field label so that the eye can
 * skip them and land on the values.
 */
@Composable
fun EchoLabel(text: String, modifier: Modifier = Modifier) {
    val palette = EchoThemeTokens.palette
    Text(
        text = text.uppercase(),
        style = EchoThemeTokens.typography.label,
        color = palette.textTertiary,
        modifier = modifier,
    )
}

/**
 * A label/value pair laid out on one line, for compact detail rows.
 */
@Composable
fun EchoDetailRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val palette = EchoThemeTokens.palette
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EchoLabel(label)
        Text(
            text = value,
            style = EchoThemeTokens.typography.body,
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
