package com.ceres.ui.component

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints


@Composable
fun ScrollChipRow(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
    spacing: Dp = 8.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    content: @Composable RowScope.() -> Unit,
) {
    val state = rememberScrollState()
    // 4dp 容差：deviation 像素级抖动也会让渐隐闪一下
    val canStart by remember(state) {
        derivedStateOf { state.value > 4 }
    }
    val canEnd by remember(state) {
        derivedStateOf { state.maxValue > 0 && state.value < state.maxValue - 4 }
    }
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(state)
                .padding(contentPadding),
            horizontalArrangement = Arrangement.spacedBy(spacing),
            verticalAlignment = verticalAlignment,
            content = content,
        )
        if (canStart) EdgeFade(EdgeSide.Start, Modifier.align(Alignment.CenterStart))
        if (canEnd) EdgeFade(EdgeSide.End, Modifier.align(Alignment.CenterEnd))
    }
}

/**
 * 「标题 → 值」的统一行（A-027 / B-002 / B-089）。
 *
 * 审计问题：标题列写死 88dp，360dp + 125% 字体或 6 字标题（"市盈率TTM"）时标题自己折行，
 * 变成"市盈 / 率TTM"两行竖排，值被挤到右边看不见（A-027）；同屏另一块又用 labelSmall，
 * 同一个"标题:值"在指标页里出现了三种排版（B-002）。
 *
 * 口径：
 *  - **窄到放不下就上下堆**（标题一行、值一行），绝不把标题折成竖排；
 *  - 值默认走 [NumCell]（数字按实际宽度选字号），文本值可 `numeric = false` 走普通 Text；
 *  - [labelWidth] 只在宽布局里生效（窄布局里标题不占固定宽）。
 */
@Composable
fun InfoRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    labelWidth: Dp = 96.dp,
    numeric: Boolean = true,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    valueStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    labelStyle: TextStyle = MaterialTheme.typography.labelMedium,
    emphasize: Boolean = false,
    footnote: String? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // 220dp 有效宽以下必堆叠：96dp 标题 + 至少 90dp 的值（6 位数字在 11sp 时约 46dp，
        // 但要留出"-3.34%"与符号的余量）
        val stack = maxWidth.value / fontScale.coerceIn(1f, 3f) < 220f
        if (stack) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    label,
                    style = labelStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (footnote != null) Text(footnote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
                if (numeric) {
                    NumCell(
                        text = value,
                        modifier = Modifier.fillMaxWidth(),
                        color = valueColor,
                        weight = if (emphasize) FontWeight.Bold else FontWeight.SemiBold,
                        maxSp = 16f,
                    )
                } else {
                    Text(value, style = valueStyle, color = valueColor, fontWeight = if (emphasize) FontWeight.Bold else FontWeight.Normal)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    style = labelStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(labelWidth),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (numeric) {
                        NumCell(
                            text = value,
                            modifier = Modifier.fillMaxWidth(),
                            color = valueColor,
                            weight = if (emphasize) FontWeight.Bold else FontWeight.SemiBold,
                            maxSp = 15f,
                            align = TextAlign.End,
                        )
                    } else {
                        Text(
                            value,
                            style = valueStyle,
                            color = valueColor,
                            fontWeight = if (emphasize) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.End,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (footnote != null) {
                Text(footnote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
            }
        }
    }
}
