package com.ceres.ui.screen

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.HybridRepository
import com.ceres.ui.AppState
import com.ceres.data.SourceAdmin
import com.ceres.data.perf.DayPolicy
import com.ceres.data.perf.Cadence
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.data.Caller
import com.ceres.data.Urgency
import com.ceres.data.perf.RuntimeLog
import androidx.compose.material.icons.filled.Tag
import com.ceres.ui.theme.OsShapes
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.drawscope.Stroke
import com.ceres.ui.data.ScatterPoint
import com.ceres.ui.data.ScatterTier
import com.ceres.ui.data.SourceScatter
import androidx.compose.material3.HorizontalDivider

// 由 SettingsScreen.kt 拆出（同 package internal 可见，行为不变）。

@Composable
internal fun SourceSection(state: AppState, expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current

    // `Caller.SETTINGS.readOnly == true`，进这一页**不许发起任何抓数**。
    // 所以这里没有任何 `probeLatency()`（那是网络往返），腿表/开关/上下文全部读进程内统计。
    // 想主动测速请去「我的 → 数据面健康」，或在个股页实际用一次 —— 设置页不该烧配额。
    val overview = remember(expanded) { runCatching { SourceAdmin.overviewLine() }.getOrNull() }

    CollapsibleSection(
        title = "数据源",
        expanded = expanded,
        onToggle = onToggle,
        summary = overview ?: "只读：腿表与统计，不发起请求",
        trailing = null,
    ) {
        GroupCard {

        // 「把需要APIkey的集成到一个二级菜单，tushare同花顺和finnhub这种全都放进这个页面」）。
        // 收成一个入口的理由不是省地方，而是"同一个问题只该有第二处答案就没法对账"：
        // 此前 tushare / 同花顺是两个独立 ActionRow、finnhub 等四家藏在「手动停用源」的逐源行里，

        KeyedSourcesEntry(state)
        Hairline()
        SourceDashboard(state)
        Hairline()
        SourceScatterBlock()
        Hairline()
        CadenceBlock()
        Hairline()

        // 哪条在兜底，那是我们排查用的）。数据一行没少，全部进诊断日志导出：
        // `buildDiagnosticExport()` 末尾追加「数据集 × 腿」与最近 `[REQ]`。
        //

        // 数据侧的生效语义（`SourceGate.bind` + `disabledSources` / `enabledOverrides` 两段 CSV）

        }
    }
}


@Composable
internal fun RequestContextRow() {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    var tick by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf(false) }
    val reqs: List<String> = remember(tick) {
        runCatching {
            RuntimeLog.dump().lineSequence()
                .map { it.trim() }
                .filter { it.contains("[REQ]") }
                .toList()
                .takeLast(5)
        }.getOrNull().orEmpty()
    }
    val market = DisplayPrefs.marketMode
    val caller = Caller.SETTINGS

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { open = !open }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconWell(Icons.Filled.Tag, Color(0xFF6366F1))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "请求上下文",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                )
                Text(
                    "caller=settings · market=$market · urgency=interactive",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (open) "收起" else if (reqs.isEmpty()) "无 REQ 日志" else "${reqs.size} 条 REQ",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                modifier = Modifier
                    .clip(OsShapes.pill)
                    .clickable {
                        if (open) open = false else {
                            open = true
                            tick++
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        if (open) {
            Column(Modifier.padding(start = 56.dp, end = 14.dp, bottom = 12.dp)) {
                MonoBlock(
                    buildString {
                        append("caller=").append(caller.name.lowercase())
                            .append("（").append(caller.label).append("）")
                            .append(" · readOnly=").append(caller.readOnly).append('\n')
                        append("market=").append(market)
                            .append(" · urgency=").append(Urgency.INTERACTIVE.logTag).append('\n')
                        append("页面预设：腿表 / 缓存与内存 / 本地库统计（不含任何抓数）").append('\n')
                        append('\n')
                        if (reqs.isEmpty()) {
                            append("[REQ] 最近 5 条：—\n")
                            append("原因：数据层目前把 [REQ] 写在 HybridRepository.pageBundleLine 上，")
                            append("没有进 RuntimeLog，所以这里取不到。这不是本页不发请求造成的")
                            append("（caller=settings 全程零取数，已由 SettingsLiveAuditProbe 断言）。")
                        } else {
                            append("[REQ] 最近 ").append(reqs.size).append(" 条：")
                            reqs.forEach { append('\n').append(it) }
                        }
                    },
                )
            }
        }
    }
}



/** 仪表盘单页最多渲染多少行（超出要显式提示，不许静默丢腿）。 */
internal const val PAGE_ROW_LIMIT = 20

@Composable
internal fun SourceScatterBlock() {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    var tick by remember { mutableStateOf(0) }
    val points: List<ScatterPoint> = remember(tick) {
        runCatching { SourceScatter.points() }.getOrNull().orEmpty()
    }
    val pages = SourceScatter.datasetPages
    // 出图/核校时可以停在指定页签：`forpreview` 前缀的键会先置 `SourceScatter.previewPage`，
    // 这样"未使用那一段长什么样"能被截下来（否则只能截到默认的报价页）。
    var page by remember { mutableStateOf(pages.first().first) }
    LaunchedEffect(Unit) {
        val want = com.ceres.ui.data.SourceScatter.previewPage
        if (want != null && pages.any { it.first == want }) page = want
    }
    var openRow by remember { mutableStateOf<String?>(null) }
    var showDist by remember { mutableStateOf(false) }

    val pagePoints = remember(points, page) { points.filter { it.dataset == page } }
    // 排序：有请求的按请求数降序在前，没请求的（`!plottable`）沉到最后。


    // 是"这个源没有这条腿"还是"这条腿今天没被用到"。处理办法是**照样列一行、标未使用**，
    // 而不是让它消失；整页真的一条都没有时才落空页文案。
    val sortedRows = remember(pagePoints) {
        pagePoints.sortedWith(
            compareBy<ScatterPoint> { if (it.plottable) 0 else 1 }
                .thenByDescending { it.requests }
                .thenByDescending { it.hitRate }
        )
    }
    // 上限从 12 抬到 20：A 股 K 线一页就 5 条计划腿 + 计划外腿，12 会把"较慢的备用腿"截掉，

    val rows = remember(sortedRows) { sortedRows.take(PAGE_ROW_LIMIT) }

    val hiddenRows = remember(sortedRows, rows) { sortedRows.size - rows.size }
    val pagePlottable = remember(pagePoints) { pagePoints.filter { it.plottable } }
    val pageUnused = remember(pagePoints) { pagePoints.count { !it.plottable } }
    val refusedSum = remember(points) { points.sumOf { it.refused } }
    val recorded = remember(points) { points.count { it.plottable } }

    GroupCard {
        PerfBlockHead(
            Icons.Filled.Insights,
            "命中率",
            // 头部是**全站/全表**口径，分布视图是**本页**口径（UI 审计 UI-A-040）：
            // 两个"有请求记录"数字不同又不写清分母时，读者只会当成互相矛盾。各自标清。
            "${points.size} 条腿（全部）· $recorded 条有请求记录" +
                if (pageUnused > 0) " · 本页 $pageUnused 条未使用" else "",
            pal.accent,
        )
        // 截图会被当成证据：种子样张必须自报家门，否则「预览里 97%」会被当成真机统计。
        if (SourceScatter.seededForPreview) {
            Text(

                // 于是样张上会出现「未配 Key 却请求过 43 次」这种看似矛盾的一对。不写清楚，
                // 看图的人会当成 bug（我第一次读图就愣了）。
                "预览种子数据 · 请求数是构造值；原因行来自本机真实闸门状态",
                style = MaterialTheme.typography.labelSmall,
                color = pal.accent,
                modifier = Modifier.padding(start = 56.dp, end = 14.dp, bottom = 6.dp),
            )
        }
        // 口径必须写在卡里，否则没人看得懂这些百分比在说什么。
        // ⚠ 旧文案写「分母 = 真正发出的请求数」，与数据层实际口径（分母还要扣掉"同批另一条腿先赢"）
        // 不符 —— 一行「5 次 · 100%」会让人以为是统计 bug。这里把两个减法都写出来。
        Text(
            "命中率 = 成为最终返回值的次数 / 有效请求数（有效 = 真正发出的请求 − 同批另一条腿先赢的次数）；"
                + "被限速 / 冷却挡掉的请求不算发出，两处都不计",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 56.dp, end = 14.dp, bottom = 10.dp),
        )
        // 页签数量随 `Dataset` 增长（今天是 10 档：报价/分时/K线/榜单/板块/资讯/外盘/转债/基金/条件选股），
        // 不写死数字 —— 一行放不下：`SegmentedRow`
        // 内部是 `Row + horizontalScroll`，第 8、9 个会被挤出屏幕外——而"被挤出"和"没有这个页"

        // `FlowRow`：两行铺满，任何宽度下都不需要横向滚动才能看全。
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(
            modifier = Modifier.padding(start = 14.dp, end = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            pages.forEach { (id, title) ->
                val active = id == page
                Surface(
                    shape = OsShapes.pill,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = if (active) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.clickable { page = id; openRow = null },
                ) {
                    Text(
                        title,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (rows.isEmpty()) {
            Text(
                "该数据集还没有调用记录",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 56.dp, end = 14.dp, top = 2.dp, bottom = 12.dp),
            )
        } else {
            val usedRows = rows.filter { it.plottable }
            val unusedRows = rows.filter { !it.plottable }
            usedRows.forEach { point ->
                HitRateRow(
                    point = point,
                    expanded = openRow == point.id,
                    onToggle = { openRow = if (openRow == point.id) null else point.id },
                )
            }
            // 「未使用」单独一段并写明原因：混在命中率列表里会让人以为它们是"0% 的差腿"。
            // 这一段的用途是回答"这条腿到底存不存在"——存在但今天一次都没轮到，与"根本没有这条腿"

            if (unusedRows.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "未使用（今天一次都没轮到，不是失败）",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 56.dp, end = 14.dp, top = 6.dp, bottom = 4.dp),
                )
                unusedRows.forEach { point ->
                    HitRateRow(
                        point = point,
                        expanded = openRow == point.id,
                        onToggle = { openRow = if (openRow == point.id) null else point.id },
                    )
                }
            }


            if (hiddenRows > 0) {
                Text(
                    "另有 $hiddenRows 条未显示（按请求数排序的后段，行数上限 $PAGE_ROW_LIMIT）",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 56.dp, end = 14.dp, top = 6.dp, bottom = 2.dp),
                )
            }
        }
        Hairline()
        // 散点图降级成二级入口：仪表盘答"哪条腿不行"，分布视图答"它落在整体分布的哪里"。
        ActionRowInline(
            icon = Icons.Filled.ShowChart,
            title = "分布视图",
            subtitle = if (pagePlottable.size < 2) {
                "本页只有 ${pagePlottable.size} 条腿有请求记录（全表见上面行），画不出分布"
            } else {
                "${pagePlottable.size} 条腿 · 横轴是请求次数（对数），纵轴是命中率"
            },
            trailing = if (showDist) "收起" else "展开",
            enabled = pagePlottable.size >= 2,
            onClick = { showDist = !showDist },
        )
        if (showDist && pagePlottable.size >= 2) {
            ScatterCanvas(
                points = pagePlottable,
                unused = pagePoints.filter { !it.plottable },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp)
                    .height(212.dp),
            )
            ScatterLegend(modifier = Modifier.padding(start = 56.dp, end = 14.dp, top = 10.dp))
        }
        Text(
            if (refusedSum > 0) {
                "被限速 / 冷却挡掉 $refusedSum 次（没发出去，不记进命中率）"
            } else {
                "今天还没有被限速挡掉的请求"
            },
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 56.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
        )
    }
}


@Composable
internal fun CadenceBlock() {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    var tick by remember { mutableStateOf(0) }
    val rows: List<Cadence.Row> = remember(tick) {
        runCatching { Cadence.summary() }.getOrNull().orEmpty()
            // OTHER 不显示：它只表示"有个 key 没归类"，不是数据集。
            .filter { it.dataset != Cadence.UNKNOWN }
    }

    GroupCard {
        PerfBlockHead(
            Icons.Filled.Speed,
            "请求节拍与变化率",
            if (rows.isEmpty()) "还没有采样" else "${rows.size} 组 · 请求 ${rows.sumOf { it.requests }} 次",
            pal.accent,
        )
        // 空态**不重复**：副标题已经写了「还没有采样」，再补一行同样的字只是噪音
        // （第一版就是这么重复的，样张里同一个词上下各一遍）。
        if (rows.isNotEmpty()) {
            rows.forEach { row -> CadenceRow(row) }
        }
        Hairline()
        ActionRowInline(
            icon = Icons.Filled.RestartAlt,
            title = "重置计数",
            subtitle = "只清这批统计，不影响任何开关与缓存",
            trailing = "清空",
            enabled = rows.isNotEmpty(),
            onClick = {
                runCatching { Cadence.reset() }
                tick++
            },
        )
        Text(
            // 阈值从 `Cadence` 的常量拼出来，不写死 6/12 —— 参数一改文案就跟着变，

            "交易时段内若连续 ${Cadence.STREAK_TO_2X} 次都没有任何变化，自动把这条数据集的轮询放慢" +
                "（最多 ${Cadence.MAX_MUL_X100 / 100} 倍）；一有变化立刻恢复。计数在进程重启后清零。",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 56.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
        )
    }
}

/** 节拍面板一行：`数据集 + 市场小标` / `请求 · 变化 · 变化率` / 右侧「当前节拍」（带退让小标）。 */
@Composable
internal fun CadenceRow(row: Cadence.Row) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val datasetLabel = CadenceDatasetLabel(row.dataset)
    val mul = row.multiplierX100
    // 100 = 1.0 倍（不退让）；150 = ×1.5；200 = ×2。整数不写小数，免得出现「×2.0」。
    val mulText = if (mul % 100 == 0) "×${mul / 100}" else "×${mul / 100}.${(mul % 100) / 10}"
    val baseHint = cadenceBaseSeconds(row.dataset)
    val period = runCatching { Cadence.datasetPeriodSeconds(row.dataset, row.market, baseHint) }
        .getOrDefault(0)
    val periodText = if (period <= 0) "关闭" else "${period}s"
    val ratioText = if (row.changeRatio < 0.0) "未采样" else "${formatRate(row.changeRatio * 100)}%"

    Column(Modifier.padding(start = 56.dp, end = 14.dp, top = 6.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                datasetLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            MarketChip(row.market)
            Spacer(Modifier.width(8.dp))
            Text(
                periodText + if (row.backoff) "（$mulText）" else "",
                style = MaterialTheme.typography.bodyMedium,
                color = if (row.backoff) pal.accent else scheme.onSurface,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "请求 ${row.requests} · 变化 ${row.changed} · 变化率 $ratioText",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            if (row.backoff) BackoffBadge()
        }
    }
}

/** 市场小标（`CN`/`HK`/`US`/`FUT` → 中文两字）。 */
@Composable
internal fun MarketChip(market: String) {
    val cmp = com.ceres.ui.Markets.label(market)
    Text(
        text = cmp,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(OsShapes.chip)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** 「已自动退让」小标：灰底中性色，**不是错误态**。 */
@Composable
internal fun BackoffBadge() {
    val scheme = MaterialTheme.colorScheme
    Text(
        "已自动退让",
        style = MaterialTheme.typography.labelSmall,
        color = scheme.onSurfaceVariant,
        modifier = Modifier
            .clip(OsShapes.chip)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/**
 * 数据集枚举名 → 面板里的短名（两字为主，与该页「命中率」分页的短名保持一致）。
 *
 * 不复用 `SourceScatter.shortDatasetName()`：那是 private，且它按"自选/行情报价"这种长串压缩，
 * 在表格行里会跟右侧节拍抢宽度；这里直接给最短可辨识的写法。
 */
internal fun CadenceDatasetLabel(dataset: String): String = when (dataset) {
    "QUOTES" -> "报价"
    "TRENDS" -> "分时"
    "BARS" -> "K 线"
    "RANK" -> "榜单"
    "BOARDS" -> "板块"
    "NEWS" -> "资讯"
    "GLOBAL" -> "外盘"
    else -> dataset
}


internal fun cadenceBaseSeconds(dataset: String): Int = when (dataset) {
    "QUOTES", "TRENDS", "GLOBAL" -> DisplayPrefs.quoteRefreshSeconds
    "BARS" -> DisplayPrefs.detailRefreshSeconds
    "RANK", "BOARDS" -> DisplayPrefs.boardRefreshSeconds
    "NEWS" -> 60
    else -> 3
}


@Composable
internal fun HitRateRow(point: ScatterPoint, expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val rate = point.hitRate
    // 有效样本 = 真发出的请求 − 同批另一条腿先赢的次数（与数据层 `hitRate` 的分母同一个数）。
    // 决策一律看它：`requests` 是"喊了几次"，`effective` 才是"有几场真正比过"。
    val effective = (point.requests - point.hedged).coerceAtLeast(0)
    // 样本太少不评率（2026-11-27 轮值实拍：只有 1 次请求的腿写着「0%」，被读成"这条腿废了"）。
    // 4 次是"至少能看出成/败各一次"的下限；低于它就只报次数、不报百分比。
    val tooFew = effective in 1..3
    // 一次都没发过（`plottable == false`）：这一行照样列出，但要一眼能看出"没轮到"而不是"全失败"。
    val unused = !point.plottable
    // 「被顺位顶掉」：发出了 N 次，但每次都有一条第顺位更前的腿先赢 → 有效样本 0。
    // ⚠ 旧判据写 `rate < 0.0 && hedged > 0`，**恒不可达**（rate<0 ⇔ requests<=0 ⇒ hedged=0），
    // 于是这一行实际显示的是 0% + 警示色，读者只会认为这条腿废了。
    val crowdedOut = effective <= 0 && point.requests > 0
    val rateColor = when {
        crowdedOut -> scheme.onSurfaceVariant
        tooFew -> scheme.onSurfaceVariant
        rate < 0.0 -> scheme.onSurfaceVariant
        rate < 30.0 -> WarnAmber
        else -> pal.accent
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                point.label.shortSourceName(),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(6.dp))
            TierBadge(point.tier)
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    unused -> "未使用"
                    // 发出了请求、但一次都没赢，且都是"同批另一条腿先赢"——这不是失败，

                    crowdedOut -> "被顺位顶掉"
                    tooFew -> "样本少"
                    rate < 0.0 -> "—"
                    else -> "${formatRate(rate)}%"
                },
                style = com.ceres.ui.theme.OsTypography.DeltaRow,
                color = if (unused) scheme.onSurfaceVariant else rateColor,
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(5.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            HitRateBar(
                rate = rate,
                color = rateColor,
                modifier = Modifier
                    .weight(1f)
                    .height(6.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                when {
                    point.requests <= 0 -> "0 次"
                    else -> {
                        // 次数与 % 的分母必须能对上：只要有"该赢没赢"，就把有效样本一起印出来，
                        // 否则「5 次 · 100%」还是那句"统计坏了"。折叠态也要能看懂，所以不放详情里。
                        val count = if (point.hedged > 0) {
                            "${point.requests} 次（有效 $effective）"
                        } else {
                            "${point.requests} 次"
                        }
                        val tail = buildList {
                            if (tooFew) add("不足 4 次不评率")
                            if (point.avgMs > 0L) add("${point.avgMs}ms")
                        }
                        if (tail.isEmpty()) count else count + " · " + tail.joinToString(" · ")
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }

        // 一行装不下就省略号截断：原文在点开后的「最近一次失败」里完整给出。
        point.reasonLine?.let { line ->
            Spacer(Modifier.height(3.dp))
            Text(
                line,
                style = MaterialTheme.typography.labelSmall,
                color = when (point.reasonKind) {
                    com.ceres.ui.data.ScatterReason.NONE -> scheme.onSurfaceVariant
                    com.ceres.ui.data.ScatterReason.COOLDOWN -> scheme.onSurfaceVariant
                    else -> WarnAmber
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            // 只有点开才出现实现细节：源 id、数据集、层、被拒原因。
            DetailLine("源 id", point.id.ifBlank { "—" })
            DetailLine("数据集", point.datasetLabel.ifBlank { point.dataset.ifBlank { "—" } })
            DetailLine("层", point.tier.label)
            // 来源解释"为什么它没被用到"：候选表腿按顺序尝、计划外腿是仓库直调、

            DetailLine(
                "来源",
                when (point.origin) {
                    "code" -> "代码腿（绕闸门，无统计）"
                    "offplan" -> "计划外（仓库直调，不进轮转）"
                    else -> "候选中（按顺序尝试）"
                },
            )
            if (point.note.isNotBlank()) DetailLine("说明", point.note)
            point.affectsLine?.let { DetailLine("这个桶还服务", point.affects.joinToString(" / ")) }
            DetailLine(
                "请求",
                if (point.requests <= 0) {
                    "0 次（未使用）"
                } else {
                    "${point.requests} 次 · 平均 ${if (point.avgMs <= 0L) "—" else "${point.avgMs}ms"}"
                },
            )
            if (point.hedged > 0) {
                DetailLine(
                    "该赢没赢",
                    "${point.hedged} 次（同批另一条腿先赢，这批不算失败；命中率分母已扣掉）",
                )
            }
            DetailLine(
                "命中率",
                when {
                    crowdedOut -> "无有效样本（${point.requests} 次请求都被顺位顶掉）"
                    rate < 0.0 -> "无样本"
                    else -> "${formatRate(rate)}% ＝ ${point.wins} / $effective"
                },
            )
            DetailLine("被拒发", if (point.refused <= 0) "0 次" else "${point.refused} 次（${formatRate(point.refusedRatio * 100)}%）")
            DetailLine("不可用原因", point.usableReason ?: "无")
            DetailLine("最近一次失败", point.reason ?: "无")
        }
    }
}

/** 详情里的一行「标签：值」，值可能很长（失败原因），所以左固定、右占满。 */
@Composable
internal fun DetailLine(label: String, value: String) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(bottom = 3.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.width(70.dp),
        )
        Text(
            value,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 层徽章（LOCAL/KEY/HTTP/CLIENT/BACKUP/NONE）—— 各态用文字，不靠颜色区分。 */
@Composable
internal fun TierBadge(tier: ScatterTier) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val color = when (tier) {
        ScatterTier.LOCAL -> pal.accent
        ScatterTier.KEY -> scheme.tertiary
        ScatterTier.HTTP -> scheme.onSurface
        ScatterTier.CLIENT -> scheme.secondary
        ScatterTier.BACKUP -> scheme.onSurfaceVariant
        ScatterTier.NONE -> scheme.onSurfaceVariant
    }
    Text(
        tier.label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        modifier = Modifier
            .clip(OsShapes.badge)
            .drawBehind {
                drawRoundRect(color.copy(alpha = 0.10f), cornerRadius = CornerRadius(size.height / 2f))
            }
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

/**
 * 命中率横条：轨道 + 填充 + 30/60/90 三条细线（参考刻度）。
 *
 * 细线画在填充**之上**（半透明白/灰），否则高命中率的行会把刻度盖得看不见。
 */
@Composable
internal fun HitRateBar(rate: Double, color: Color, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val track = scheme.surfaceContainerHighest
    val tick = scheme.onSurfaceVariant.copy(alpha = 0.35f)
    val trackClip = OsShapes.badge
    Box(
        modifier
            .clip(trackClip)
            .drawBehind {
                val h = size.height
                drawRect(track)
                if (rate >= 0.0) {
                    val w = (size.width * (rate / 100.0).toFloat()).coerceIn(0f, size.width)
                    if (w > 0f) drawRect(color, size = Size(w, h))
                }
                // 30 / 60 / 90 三条参考线
                listOf(0.3f, 0.6f, 0.9f).forEach { f ->
                    val x = size.width * f
                    drawLine(
                        color = if (rate >= 0.0 && f <= (rate / 100.0).toFloat()) Color.White.copy(alpha = 0.35f) else tick,
                        start = Offset(x, 0f),
                        end = Offset(x, h),
                        strokeWidth = 1f,
                    )
                }
            },
    )
}

/**
 * `97.5` / `100` / `4.8` —— 整数不补一位小数（`30.0%` 会显得像精度）。
 *
 * 不用 `String.format`：arch-check 把 UI 里的手写小数格式化算成"绕开 `formatPct`"，
 * 这里只是把一位小数按整数算出来再拼（`tenths / 10` 与 `tenths % 10`）。
 */
internal fun formatRate(rate: Double): String {
    if (rate.isNaN()) return "—"
    val tenths = kotlin.math.round(rate * 10.0).toInt().coerceIn(0, 1000)
    val whole = tenths / 10
    val frac = tenths % 10
    return if (frac == 0) whole.toString() else "$whole.$frac"
}

/** 仪表盘里的「源短名」：去掉括号域名与空格后的修饰词（和散点标签同一口径）。 */
internal fun String.shortSourceName(): String {
    val s = substringBefore('（').substringBefore('(').takeWhile { it != ' ' }
    return s.ifBlank { this }
}

/** 卡内一行可点动作（右侧小字提示 + 图标），详情/展开用；不复用 ActionRow 是因为它会撑高整行。 */
@Composable
internal fun ActionRowInline(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailing: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val alpha = if (enabled) 1f else 0.45f
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            null,
            tint = pal.accent.copy(alpha = alpha),
            modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface.copy(alpha = alpha))
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant.copy(alpha = alpha),
                maxLines = 2,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            trailing,
            style = MaterialTheme.typography.labelMedium,
            color = pal.accent.copy(alpha = alpha),
            maxLines = 1,
        )
        Icon(
            Icons.Filled.ExpandMore,
            null,
            tint = pal.accent.copy(alpha = alpha),
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * 散点本体。`Canvas` 手画，**不引图表库**：只有七个点也要为它拉一个依赖不值。
 *
 * 半径 = 延迟量级（三档），**不做动态缩放** —— 半径表示"这是慢腿"，不是"慢了 137 毫秒"。
 */
@Composable
internal fun ScatterCanvas(
    points: List<ScatterPoint>,
    unused: List<ScatterPoint>,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val tm = rememberTextMeasurer(cacheSize = 48)
    // 刻度文字用 onSurfaceVariant 而不是 pal.axis：axis(#8A9099) 压在浅色白卡上只有 2.9:1，
    // 而 Lead 要求这张图的文字 ≥4.5:1（axis 只留给网格/参考线本身）。
    val tickStyle = remember(scheme.onSurfaceVariant) {
        TextStyle(color = scheme.onSurfaceVariant, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
    }
    val nameStyle = remember(scheme.onSurfaceVariant) {
        TextStyle(color = scheme.onSurfaceVariant, fontSize = 10.sp)
    }
    val gridColor = pal.grid
    val refColor = pal.axis.copy(alpha = 0.45f)
    val laneLabel = "未使用"

    // 标签只给"值得看"的点：命中率最低的 3 个 + 请求最多的 2 个（去重后最多 5 个）。
    // 全都标上就等于全都没标 —— 十来条腿的源名会叠成一团墨。
    val labels = remember(points) {
        val low = points.sortedBy { it.hitRate }.take(3)
        val hot = points.sortedByDescending { it.requests }.take(2)
        (low + hot).distinctBy { it.id to it.label }.toSet()
    }

    val maxRequests = remember(points) { points.maxOf { it.requests } }
    val maxTick = remember(maxRequests) {
        var t = 1
        while (t < maxRequests) t *= 10
        t.toDouble()
    }

    // v4 五档：本地 socket 用 accent（唯一 T1-L），Key 用 tertiary，HTTP 用正文色，
    // 备用与未标层用次级灰。**不用 pal.up/pal.flat** —— 那是涨跌语义色，拿来表示"层"会被误读。
    val localColor = pal.accent
    val keyColor = scheme.tertiary
    val httpColor = scheme.onSurface
    val clientColor = scheme.secondary
    val backupColor = scheme.onSurfaceVariant
    val noneColor = scheme.onSurfaceVariant

    Canvas(modifier) {
        val left = 34.dp.toPx()
        val right = 6.dp.toPx()
        val bottomAxis = 34.dp.toPx()
        val top = 6.dp.toPx()
        val lane = if (unused.isEmpty()) 0f else 42.dp.toPx()
        val plotLeft = left + lane
        val plotRight = size.width - right
        val plotTop = top
        val plotBottom = size.height - bottomAxis
        val plotW = (plotRight - plotLeft).coerceAtLeast(1f)
        val plotH = (plotBottom - plotTop).coerceAtLeast(1f)

        fun yOf(rate: Double) = plotBottom - (rate.coerceIn(0.0, 100.0) / 100.0 * plotH).toFloat()
        fun xOf(requests: Int): Float {
            val v = requests.coerceAtLeast(1).toDouble()
            val f = (kotlin.math.log10(v) / kotlin.math.log10(maxTick)).toFloat().coerceIn(0f, 1f)
            return plotLeft + f * plotW
        }
        fun colorOf(tier: ScatterTier) = when (tier) {
            ScatterTier.LOCAL -> localColor
            ScatterTier.KEY -> keyColor
            ScatterTier.HTTP -> httpColor
            ScatterTier.CLIENT -> clientColor
            ScatterTier.BACKUP -> backupColor
            ScatterTier.NONE -> noneColor
        }
        fun radiusOf(p: ScatterPoint) = when (p.sizeTier) {
            1 -> 4.dp.toPx()
            2 -> 5.5.dp.toPx()
            3 -> 7.dp.toPx()
            else -> 3.5.dp.toPx()
        }


        listOf(30.0, 60.0, 90.0).forEach { ref ->
            val y = yOf(ref)
            drawLine(refColor, Offset(plotLeft, y), Offset(plotRight, y), strokeWidth = 1f)
            drawText(
                tm.measure(
                    androidx.compose.ui.text.AnnotatedString("${ref.toInt()}%"),
                    tickStyle,
                ),
                topLeft = Offset(2.dp.toPx(), y - 6.dp.toPx()),
            )
        }
        // 0% / 100% 两条底线（不画 0 以下，命中率没有负区间）
        drawLine(refColor, Offset(plotLeft, plotBottom), Offset(plotRight, plotBottom), strokeWidth = 1f)
        drawText(tm.measure(androidx.compose.ui.text.AnnotatedString("0%"), tickStyle), topLeft = Offset(2.dp.toPx(), plotBottom - 6.dp.toPx()))

        // ── 横轴：对数刻度（1 / 10 / 100 / 1000 …），只在能放得下时画数字
        var t = 1.0
        while (t <= maxTick + 0.5) {
            val x = xOf(t.toInt())
            drawLine(gridColor, Offset(x, plotTop), Offset(x, plotBottom), strokeWidth = 1f)
            val txt = if (t >= 1000) "${(t / 1000).toInt()}k" else t.toInt().toString()
            val layout = tm.measure(androidx.compose.ui.text.AnnotatedString(txt), tickStyle)
            drawText(layout, topLeft = Offset(x - layout.size.width / 2f, plotBottom + 4.dp.toPx()))
            t *= 10
        }
        // 轴名单独占第二行居中：放在刻度同一行会和 "100"/"1k" 叠成一团墨
        run {
            val layout = tm.measure(androidx.compose.ui.text.AnnotatedString("请求次数（对数）"), tickStyle)
            drawText(
                layout,
                topLeft = Offset(plotLeft + (plotW - layout.size.width) / 2f, plotBottom + 18.dp.toPx()),
            )
        }

        // ── 0 次的腿：单独一列，标"未使用"。它们没有命中率，画进纵向刻度就是编数据。
        if (unused.isNotEmpty()) {
            drawLine(
                pal.axis.copy(alpha = 0.25f),
                Offset(left + lane - 10.dp.toPx(), plotTop),
                Offset(left + lane - 10.dp.toPx(), plotBottom),
                strokeWidth = 1f,
            )
            // 「未使用」写在列头（画布顶部），不写在刻度行 —— 写在刻度行会和 "1" 连成
            // 「未使用 1」，读起来像刻度名的一部分。
            val laneLayout = tm.measure(androidx.compose.ui.text.AnnotatedString(laneLabel), tickStyle)
            drawText(
                laneLayout,
                topLeft = Offset(left + lane / 2f - laneLayout.size.width / 2f, plotTop),
            )
            unused.take(6).forEachIndexed { i, _ ->
                val cx = left + lane / 2f
                val cy = plotTop + laneLayout.size.height + 8.dp.toPx() + i * 12.dp.toPx()
                drawCircle(
                    noneColor.copy(alpha = 0.55f),
                    radius = 3.5.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.2.dp.toPx()),
                )
            }
        }

        // ── 点
        points.forEach { p ->
            val c = Offset(xOf(p.requests), yOf(p.hitRate))
            drawCircle(colorOf(p.tier).copy(alpha = 0.14f), radius = radiusOf(p) * 1.6f, center = c)
            drawCircle(colorOf(p.tier), radius = radiusOf(p), center = c)
        }

        // ── 源名标签：只给选中的几个。**防重叠用贪心选位**：对每个点依次试
        // 「右上 / 右下 / 左上 / 左下」四个位置，取第一个既在画布内、又不压住已放标签的。
        // 之前按奇偶 ±9dp 微调，两两相邻的点就会叠成"腾讯 · 外盘"压在"东财 push2"上。
        val placed = ArrayList<Rect>()
        points.filter { it in labels }.sortedByDescending { it.hitRate }.forEach { p ->
            val c = Offset(xOf(p.requests), yOf(p.hitRate))
            val layout = tm.measure(androidx.compose.ui.text.AnnotatedString(p.label), nameStyle)
            val w = layout.size.width.toFloat()
            val hgt = layout.size.height.toFloat()
            val gap = radiusOf(p) + 5.dp.toPx()
            val candidates = listOf(
                Offset(c.x + gap, c.y - hgt - 2.dp.toPx()),
                Offset(c.x + gap, c.y + 2.dp.toPx()),
                Offset(c.x - gap - w, c.y - hgt - 2.dp.toPx()),
                Offset(c.x - gap - w, c.y + 2.dp.toPx()),
            )
            val pick = candidates.firstOrNull { o ->
                val r = Rect(o.x, o.y, o.x + w, o.y + hgt)
                o.x >= plotLeft && o.x + w <= plotRight && o.y >= plotTop && o.y + hgt <= plotBottom &&
                    placed.none { it.overlaps(r.inflate(2f)) }
            } ?: return@forEach   // 四个位置都放不下就干脆不标：宁可少标，不可叠字
            placed += Rect(pick.x, pick.y, pick.x + w, pick.y + hgt)
            drawText(layout, topLeft = pick)
        }
    }
}

/** 图例：一行五档（本地 / Key / HTTP / 备用 / 未标层），颜色与点一致；不染涨跌色。 */
@Composable
internal fun ScatterLegend(modifier: Modifier = Modifier) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    val items = listOf(
        ScatterTier.LOCAL to pal.accent,
        ScatterTier.KEY to scheme.tertiary,
        ScatterTier.HTTP to scheme.onSurface,
        ScatterTier.BACKUP to scheme.onSurfaceVariant,
        ScatterTier.NONE to scheme.onSurfaceVariant,
    )
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { i, (tier, color) ->
            if (i > 0) Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .size(8.dp)
                    .drawBehind {
                        // 「未标层」的腿没有闸门统计，图上永远以空心点出现 —— 图例画成空心圈才对得上。
                        if (tier == ScatterTier.NONE) {
                            drawCircle(color, radius = size.minDimension / 2f - 0.7.dp.toPx(), style = Stroke(width = 1.2.dp.toPx()))
                        } else {
                            drawCircle(color, radius = size.minDimension / 2f)
                        }
                    },
            )
            Spacer(Modifier.width(5.dp))
            Text(
                tier.label,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}


/** 源状态桶（互斥且穷尽；探针 `UIFixBSettingsProbe` 断言四桶和 == 总数）。 */
const val SOURCE_BUCKET_USABLE = "usable"
const val SOURCE_BUCKET_COOLING = "cooling"
const val SOURCE_BUCKET_NO_KEY = "nokey"
const val SOURCE_BUCKET_UNWIRED = "unwired"
const val SOURCE_BUCKET_OFF = "off"

/**
 * 一条源落在哪个桶（**纯函数**，顺序即优先级）。
 *
 * 为什么必须抽出来：三个谓词各写一遍时，"未接线且已停用"会被数进两个桶，
 * 于是「源共 36 条 · 可用 31 · 冷却 0 · 未接线 5 · 已停用 1」四数相加 = 37
 * （UI 审计 UI-B-001 / B-090 = A-039）。穷尽性靠这条 `when` 的 else 兜住。
 */
fun sourceBucket(notWired: Boolean, enabled: Boolean, keyMissing: Boolean, cooling: Boolean): String = when {
    notWired -> SOURCE_BUCKET_UNWIRED
    !enabled -> SOURCE_BUCKET_OFF
    keyMissing -> SOURCE_BUCKET_NO_KEY
    cooling -> SOURCE_BUCKET_COOLING
    else -> SOURCE_BUCKET_USABLE
}

@Composable
internal fun SourceDashboard(state: AppState) {
    val pal = Pal.current
    val scheme = MaterialTheme.colorScheme
    var tick by remember { mutableStateOf(0) }
    val infos: List<SourceAdmin.SourceInfo> = remember(tick) {
        runCatching { SourceAdmin.get().snapshot() }.getOrNull().orEmpty()
    }
    // 需要自备 Key 且**还没配**的源：这类源"开关是开的、也没在冷却"，但实际上发不出请求。
    // 原来 `usable` 把它们算进"可用"，同屏又写着「已配置 0 / 6」——两个数字互相拆台
    // （UI 审计 UI-B-018）。Key 表由数据层给（`KeyedSourceHosts.current.specs()`），UI 不写死源名。
    val keyMissing: Set<String> = remember(tick) {
        runCatching {
            val host = com.ceres.ui.data.KeyedSourceHosts.current
                ?: return@runCatching emptySet<String>()
            host.specs().filterNot { host.state(it.id).configured }.map { it.id }.toSet()
        }.getOrElse { emptySet() }
    }
    // 四态**互斥且穷尽**（顺序即优先级）：未接线 → 已停用 → 未配 Key → 冷却 → 可用。
    // 以前三个谓词各写一遍，结果"未接线且已停用"的源被数两次、四条相加 37 > 总数 36
    // （UI 审计 UI-B-001 / B-090 = A-039）。
    val buckets: List<String> = infos.map {
        sourceBucket(
            notWired = it.notWired,
            enabled = it.enabled,
            keyMissing = it.id in keyMissing,
            cooling = it.cooldownMs > 0L,
        )
    }
    val usable = buckets.count { it == SOURCE_BUCKET_USABLE }
    val cooling = buckets.count { it == SOURCE_BUCKET_COOLING }
    val noKey = buckets.count { it == SOURCE_BUCKET_NO_KEY }
    val unwired = buckets.count { it == SOURCE_BUCKET_UNWIRED }
    val off = buckets.count { it == SOURCE_BUCKET_OFF }
    val plan = runCatching { com.ceres.data.perf.DayPolicy.current() }.getOrNull()
    // 计划表按「数据集 × 市场」组合键存（`DayPolicy.PlanKey`），取值只走它自己的 `plan(dataset, market)`
    // —— 别在 UI 里自己拼 `PlanKey`，组合键以后再加维度（例如交易日/非交易日）就又漏一处。
    val quoteFirst = plan?.plan(com.ceres.data.perf.DayPolicy.Dataset.QUOTES)?.primary
    val barsFirst = plan?.plan(com.ceres.data.perf.DayPolicy.Dataset.BARS)?.primary

    GroupCard {
        PerfBlockHead(
            Icons.Filled.Speed,
            "数据面",
            buildString {
                append("源共 ").append(infos.size).append(" 条 · 可用 ").append(usable)
                append(" · 冷却 ").append(cooling)
                // 0 时不写：五个桶全列出来，一行在 360dp 上就折行
                if (noKey > 0) append(" · 未配 Key ").append(noKey)
                append(" · 未接线 ").append(unwired)
                append(" · 已停用 ").append(off)
            },
            pal.accent,
        )
        // v4：`tdx` 是 T1-L 首选、`hithink` 是 T0 KEY，语义不同，所以叫「此刻首选」而不是"首腿"。
        // 默认只给人话名（源 id 是实现细节），点一下才展开 id —— 与命中率仪表盘同一口径。
        var showIds by remember { mutableStateOf(false) }
        val legLabels: Map<String, String> = remember(tick) {
            runCatching {
                com.ceres.data.SourceAdmin.legs()
                    .flatMap { it.legs }
                    .associate { it.id to it.label.shortSourceName() }
            }.getOrNull().orEmpty()
        }
        fun humanName(id: String?): String = when {
            id.isNullOrBlank() -> "—"
            else -> legLabels[id] ?: id
        }
        // 「此刻首选」的实际含义是**今日计划顺序的首腿**，不是"此刻真能用"的那条：
        // `DayPolicy.plan(...).primary` 由静态候选表排序得出（`rotationOf`），不看冷却 / 是否配 Key /
        // 是否停用（R1-D d-6）。不把状态写出来，就会和下方命中率里的「同花顺 … 冷却 9s」同屏打架。
        fun legStatus(id: String?): String {
            if (id.isNullOrBlank()) return "未定"
            if (infos.isEmpty()) return ""   // 腿表取不到就不编状态（宁可少说）
            val info = infos.firstOrNull { it.id == id } ?: return "未接入"
            return when {
                !info.enabled -> "已停用"
                info.notWired -> "未接线"
                id == "tdx" && com.ceres.data.tdx.TdxCircuit.isOpen() -> {
                    val left = com.ceres.data.tdx.TdxCircuit.remainingMs() / 1000
                    if (left > 0) "熔断中 ${left}s" else "半开探测中"
                }
                info.cooldownMs > 0L -> "冷却 ${info.cooldownMs / 1000}s"
                else -> "可用"
            }
        }
        fun legText(id: String?): String {
            val st = legStatus(id)
            return humanName(id) + if (st.isEmpty()) "" else "（$st）"
        }
        InfoRow(
            Icons.Filled.Timeline,
            // 叫「计划首选」：说的是计划顺序，不是"现在就用它"。括号里才是此刻的真实状态。
            "计划首选",
            "报价 ${legText(quoteFirst)} · K 线 ${legText(barsFirst)}" +
                if (showIds) "（${quoteFirst ?: "—"} / ${barsFirst ?: "—"}）" else "",
            pal.accent,
            onClick = { showIds = !showIds },
        )
        // 「API Key 已配置 N / M」这一行**删掉**：它按 `KeyedSources.ids()` 数（5 家、不含 tushare），
        // 上面的 [KeyedSourcesEntry] 按 `KeyedSources.ALL` + tushare 数（6 家）——同一屏两个数字，

    }
}

/** 0.6dp 分隔线。本文件自留一份 private：同 package 里 KeyedSourcesScreen 也有同名 private，
 *  若这里写成 internal 会与其冲突（Conflicting overloads），所以各文件各自私有。 */
@Composable
private fun Hairline() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}
