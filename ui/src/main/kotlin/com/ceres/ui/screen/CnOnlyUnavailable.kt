package com.ceres.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.CnOnly
import com.ceres.ui.Markets
import com.ceres.ui.component.CapabilityNote
import com.ceres.ui.component.OsCard
import com.ceres.ui.theme.OsMetrics


@Composable
fun CnOnlyUnavailable(state: AppState, feature: CnOnly, onBack: () -> Unit) {
    val marketLabel = Markets.label(state.market)
    Column(
        Modifier
            .widthIn(max = OsMetrics.contentMaxWidth)
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                feature.title,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
        OsCard {
            Text(
                "当前是$marketLabel，这一块只覆盖 A 股",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                feature.why,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(

                // 「沪深 A 股」去列表里找，找不到那颗 chip（2026-12-27 文案审计）。
                "把市场切回「${Markets.label(Markets.CN)}」就能用。入口在这个市场下已经隐藏，所以正常操作不会再走进来。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        CapabilityNote(
            title = "不是故障，是市场口径不同",
            detail = "这一页没有请求失败，也没有数据缺失——是这套判据在这个市场本来就不成立。",
            compact = true,
        )
    }
}
