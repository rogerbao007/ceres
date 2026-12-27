package com.ceres.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import com.ceres.data.DataTier
import com.ceres.data.FreshnessLabel


@Composable
fun FreshnessLabel(
    tier: DataTier,
    asOfMs: Long,
    modifier: Modifier = Modifier,
    nowMs: Long = System.currentTimeMillis(),

    liveSuffix: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = 1,
) {
    val text = FreshnessLabel.of(tier, asOfMs, nowMs, liveSuffix)
    Row(modifier, horizontalArrangement = Arrangement.Start) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
