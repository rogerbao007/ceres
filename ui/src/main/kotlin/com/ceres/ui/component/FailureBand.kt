package com.ceres.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.theme.OsSpacing
// OsButton/OsButtonStyle 在本包的 Common.kt 里（同包免 import）

import com.ceres.ui.theme.Pal


@Composable
fun FailureBand(
    failed: List<String>,
    totalBlocks: Int,
    lastOkLabel: String?,
    onRetryAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (failed.isEmpty()) return
    val pal = Pal.current
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = OsSpacing.pageHorizontal)
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = failureBandText(failed, totalBlocks, lastOkLabel),
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                modifier = Modifier.weight(1f),
                lineHeight = 18.sp,
            )
            OsButton("全部重试", onClick = onRetryAll, style = OsButtonStyle.Tonal)
        }
        Text(

            "页面会按刷新间隔自己重试；点「全部重试」会立刻把没取到的块一起重拉",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 一行字：哪几块 + 影响面 + 上次成功（不知道就省掉这一段）。纯函数，探针直接断言。 */
internal fun failureBandText(failed: List<String>, totalBlocks: Int, lastOkLabel: String?): String {
    if (failed.isEmpty()) return ""
    val names = failed.distinct().joinToString("、")
    val head = if (failed.size >= totalBlocks) {
        "这一页 $totalBlocks 块全都没取到：$names"
    } else {
        "$totalBlocks 块里 ${failed.size} 块没取到：$names（其余照常显示）"
    }
    return if (lastOkLabel.isNullOrBlank()) head else "$head · 上次成功 $lastOkLabel"
}


@Composable
fun BlockFailedMark(reason: String?, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Text(
        text = "这一块没取到" + (reason?.takeIf { it.isNotBlank() }?.let { "：${it.take(48)}" } ?: "") +
            " · 用上方的「全部重试」",
        style = MaterialTheme.typography.labelSmall,
        color = cs.onSurfaceVariant,
        fontWeight = FontWeight.Normal,
        modifier = modifier.fillMaxWidth().padding(vertical = 6.dp),
        lineHeight = 16.sp,
    )
}


internal fun bandClockLabel(epochMs: Long?): String? {
    if (epochMs == null || epochMs <= 0L) return null
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = epochMs }
    val h = cal.get(java.util.Calendar.HOUR_OF_DAY)
    val m = cal.get(java.util.Calendar.MINUTE)
    val hh = if (h < 10) "0$h" else "$h"
    val mm = if (m < 10) "0$m" else "$m"
    return "$hh:$mm"
}
