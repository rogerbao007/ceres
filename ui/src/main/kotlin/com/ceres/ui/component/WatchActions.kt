package com.ceres.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ceres.data.MarketMode
import com.ceres.ui.AppState
import com.ceres.ui.data.WatchlistStorage
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.Pal


@Composable
fun WatchAddButton(
    watching: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OsButton(
        text = if (watching) "已自选" else "加自选",
        onClick = onClick,
        modifier = modifier,
        icon = if (watching) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
        style = OsButtonStyle.Tonal,
    )
}

/**
 * 加自选后的分组选择面板（个股页 / 转债详情 / 基金详情共用一份实现，别三处各抄一套）。
 *
 * 放在页面底部，不挡内容；点分组即完成换组（没加过就先加进当前分组再搬过去）；
 * 「移出全部」= removeWatch；「关闭」= onDismiss。调用方负责把 picker 开关与 [WatchAddButton]
 * 接起来，并用 `Modifier.align(Alignment.BottomCenter)` 之类的定位。
 */
@Composable
fun WatchGroupPanel(
    state: AppState,
    secid: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    val watching = secid in state.watchlist
    val bookNow = remember(secid, watching, state.categories) {
        WatchlistStorage.load(MarketMode.fromKey(state.market))
    }
    // 这只票现在在哪个分组（刚 addWatch 过也能读到，addWatch 里已落盘）
    val currentGroup = bookNow.categories.entries.firstOrNull { secid in it.value }?.key
    val groups = state.categories.ifEmpty { listOf(WatchlistStorage.DEFAULT_CATEGORY) }
    // 卡片底走 `OsCard`（designscout 的 B8 机器门：裸 `.background(...)` 造卡算违规，材质三档会失效）。
    OsCard(
        modifier = modifier.fillMaxWidth(),
        padding = 10.dp,
        radius = 14.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (currentGroup != null) "已加入「$currentGroup」，可换个分组" else "选择分组",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "关闭",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                modifier = Modifier
                    .clip(OsShapes.thumb)
                    .clickable { onDismiss() }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            groups.forEach { g ->
                OsChip(
                    text = g,
                    selected = g == currentGroup,
                    modifier = Modifier,
                    onClick = {
                        // 没加过就先加（进当前分组），再搬到目标分组；
                        // moveToCategory 的 from 用落盘后的真实分组，避免押错。
                        if (secid !in state.watchlist) state.addWatch(secid)
                        val from = WatchlistStorage
                            .load(MarketMode.fromKey(state.market))
                            .categories.entries.firstOrNull { secid in it.value }?.key
                        if (from != null && from != g) state.moveToCategory(secid, from, g)
                        onDismiss()
                    },
                )
            }
            if (secid in state.watchlist) {
                OsChip(
                    text = "移出全部",
                    selected = false,
                    modifier = Modifier,
                    onClick = {
                        state.removeWatch(secid)
                        onDismiss()
                    },
                )
            }
        }
    }
}
