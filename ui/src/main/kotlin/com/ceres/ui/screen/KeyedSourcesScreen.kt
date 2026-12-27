package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.component.OsCard
import com.ceres.ui.data.HithinkCaps
import com.ceres.ui.data.KeyedSourceHosts
import com.ceres.ui.data.KeyedSourceSpec
import com.ceres.ui.data.KeyedSourceState
import com.ceres.ui.data.TushareCaps
import com.ceres.ui.data.maskToken
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsMetrics


@Composable
fun KeyedSourcesScreen(state: AppState) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme

    // 通用 Key 源（数据层唯一一份表）。拿不到宿主（离线/未注入）就是空表，界面写清而不是画假行。
    val keyed: List<KeyedSourceSpec> = remember { runCatching { KeyedSourceHosts.current?.specs() }.getOrNull().orEmpty() }
    val keyedStates: Map<String, KeyedSourceState> = remember(keyed) {
        keyed.associate { it.id to keyStateOf(it.id) }
    }
    val tushareConfigured = DisplayPrefs.tushareToken.isNotEmpty()
    // 同花顺在 keyed 表里（`KeyedSources.ALL` 含 hithink），所以总数 = tushare(1) + keyed.size，
    // **不要再 +1**（那会与键表对不上，界面上就会看到"2/7"而实际只有 6 家）。
    val configured = (if (tushareConfigured) 1 else 0) +
        keyed.count { keyedStates[it.id]?.configured == true }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = scheme.onSurface)
            }
            Spacer(Modifier.width(2.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "API Key",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                )
                Text(
                    if (keyed.isEmpty()) "读不到 Key 源清单" else "已配置 $configured / ${1 + keyed.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                "这些源要你自己去官网申请 Key。没配不影响其它数据；配错的 Key 不会拖慢别的源。" +
                    "凭据只存在本机，不进备份、不进日志。",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            )
            Spacer(Modifier.height(6.dp))

            OsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    // tushare：有自己的一页（token 体检有 9 个接口的能力表，不能塞进通用页）
                    KeyedSourceRow(
                        name = "tushare",
                        subtitle = run {
                            val token = DisplayPrefs.tushareToken
                            val caps = TushareCaps.decode(DisplayPrefs.tushareCaps)
                            val line = TushareCaps.summaryLine(caps, token.isNotEmpty())
                            if (token.isEmpty() || caps.isNotEmpty()) line else "$line · ${maskToken(token)}"
                        },
                        configured = tushareConfigured,
                        masked = if (tushareConfigured) maskToken(DisplayPrefs.tushareToken) else null,
                        forceUnconfigured = true,
                    ) { state.push(Route.TushareLogin) }
                    Hairline()
                    // 同花顺也在这张表里（`KeyedSources.ALL` 含 hithink），所以**不能再单独列一行**：
                    // 一图两行那个坑是实拍抓到的 —— 上面那行按 `DisplayPrefs.hithinkApiKey` 判"未配置"，
                    // 下面那行按 `KeyStore` 判"已配置 ****fZfa"，同一个 Key 两个结论。
                    // 现在统一：只留一行，状态一律走 `keyStateOf`（它经 `KeyStore.get` 带文件兜底，
                    // 真机上 Key 落在 `~/.ceres/hithink.key` 也能认出来），
                    // 但点击仍进它自己的体检页（137 端点那条结论只有那页展示得下）。
                    keyed.forEach { spec ->
                        Hairline()
                        val st = keyedStates[spec.id]
                        val isHithink = spec.id == "hithink"
                        KeyedSourceRow(
                            name = if (isHithink) "同花顺官方 API" else spec.name,
                            subtitle = if (isHithink) {
                                HithinkCaps.summaryLine(
                                    caps = HithinkCaps.decode(DisplayPrefs.hithinkCaps),
                                    hasKey = st?.configured == true,
                                )
                            } else {
                                spec.freeTierNote.ifBlank { spec.rateLimitNote }
                            },
                            configured = st?.configured == true,
                            masked = st?.masked,
                        ) {
                            if (isHithink) state.push(Route.HithinkLogin) else state.push(Route.KeyedSourceKey(spec.id))
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }
}

/** 一行：源名 + 现状（已配置 · 尾 4 位 / 未配置）+ 右侧箭头。整行可点。 */
@Composable
private fun KeyedSourceRow(
    name: String,
    subtitle: String,
    configured: Boolean,
    masked: String?,
    forceUnconfigured: Boolean = false,
    onClick: () -> Unit,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    // tushare 的令牌存在 `DisplayPrefs.tushareToken`（它不进 KeyStore 表），所以调用方传
    // `forceUnconfigured = true` 兜住它（否则 `state(id)` 恒 false 而列表标题却在数它）。
    // 判 green 只在**一处**算，绿勾/右侧文案/副标题永远同一个结论。
    val on = configured && !forceUnconfigured
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (on) Icons.Filled.CheckCircle else Icons.Filled.VpnKey,
            contentDescription = null,
            tint = if (on) pal.accent else scheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp).height(18.dp).width(18.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface, maxLines = 1)
            Text(
                subtitle.ifBlank { if (on) "已配置" else "未配置" },
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        // 右侧只写结论：要么"已配置 ****a7f3"，要么"未配置"。不写成功率（那是数据面的事，
        // 这里回答的是"我有没有填对地方"）。
        Text(
            if (on) (masked ?: "已配置") else "未配置",
            style = MaterialTheme.typography.labelSmall,
            color = if (on) pal.accent else scheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** 「数据与刷新 → 数据源」组里那一行入口（点进 [KeyedSourcesScreen]）。 */
@Composable
internal fun KeyedSourcesEntry(state: AppState) {
    val pal = Pal.current
    val keyed = remember { runCatching { KeyedSourceHosts.current?.specs() }.getOrNull().orEmpty() }
    val keyedStates = remember(keyed) { keyed.map { it.id to keyStateOf(it.id) } }
    val configured = (if (DisplayPrefs.tushareToken.isNotEmpty()) 1 else 0) +
        keyedStates.count { it.second.configured }
    val total = 1 + keyed.size
    // 「还差谁」必须**按实际缺的算**，不准写死名字：写死过一次 `（tushare / 同花顺 / Finnhub …）`，
    // 而当时同花顺已经配着 Key、tushare 没配 —— 副标题与二级页当场打架。
    val missingNames = buildList {
        if (DisplayPrefs.tushareToken.isEmpty()) add("tushare")
        keyedStates.filter { !it.second.configured }.forEach { (id, _) ->
            add(if (id == "hithink") "同花顺" else (keyed.firstOrNull { it.id == id }?.name?.substringBefore(' ') ?: id))
        }
    }
    ActionRow(
        icon = Icons.Filled.VpnKey,
        title = "API Key 与登录",
        subtitle = when {
            keyed.isEmpty() -> "已配置 $configured / $total · 数据层未注入 Key 源表"
            missingNames.isEmpty() -> "已配置 $configured / $total · 全部配好"
            // 列 3 家时宽度必然吃掉最后一家（实测 "tushare / FTShare / Tiin…" 断在半截英文，
            // 而抬头写"还差 4 家"→ 只列出 3 个、第 3 个还没写完，UI 审计 UI-B-064）。
            // 规则：最多列 2 家 + 「等」，保证"说明了几家"与"列了几家"对得上，也不会被宽度截断。
            else -> "已配置 $configured / $total · 还差 ${missingNames.size} 家：" +
                missingNames.take(2).joinToString(" / ") +
                if (missingNames.size > 2) " 等" else ""
        },
        tint = pal.accent,
    ) { state.push(Route.KeyedSources) }
}

/** 已配置与否 + 遮罩串；拿不到宿主就当作"未配置"，不画假绿。 */
internal fun keyStateOf(id: String): com.ceres.ui.data.KeyedSourceState =
    runCatching { KeyedSourceHosts.current?.state(id) }.getOrNull()
        ?: com.ceres.ui.data.KeyedSourceState(false, null)

@Composable
private fun Hairline() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}
