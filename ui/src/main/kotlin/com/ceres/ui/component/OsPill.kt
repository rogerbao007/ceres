package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.theme.OsShapes


@Composable
fun OsPill(
    text: String,
    modifier: Modifier = Modifier,
    minWidth: Dp = OsPillMetrics.MIN_WIDTH,
    height: Dp = OsPillMetrics.HEIGHT,
    fontSize: TextUnit = OsPillMetrics.FONT_SIZE,
    fill: Color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    emphasized: Boolean = false,
    horizontalPadding: Dp = OsPillMetrics.H_PADDING,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .widthIn(min = minWidth)
            .height(height)
            .clip(OsShapes.pill)
            .background(fill)
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(OsPillMetrics.LEADING_GAP))
        }
        Text(
            text = text,
            modifier = Modifier.fillMaxWidth(),
            color = contentColor,
            fontSize = fontSize,
            lineHeight = OsPillMetrics.LINE_HEIGHT,
            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


object OsPillMetrics {
    val MIN_WIDTH: Dp = 96.dp
    val HEIGHT: Dp = 30.dp
    val HEIGHT_DENSE: Dp = 24.dp
    val H_PADDING: Dp = 14.dp
    val FONT_SIZE: TextUnit = 12.sp
    val LINE_HEIGHT: TextUnit = 16.sp
    val LEADING_GAP: Dp = 6.dp
}
