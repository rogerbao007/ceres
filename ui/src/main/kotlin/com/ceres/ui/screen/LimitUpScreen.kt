// gate: full
package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Result
import com.ceres.data.hithink.DragonTigerList
import com.ceres.data.hithink.DragonTigerRow
import com.ceres.data.hithink.LadderRow
import com.ceres.data.hithink.LimitUpLadder
import com.ceres.data.units.Units
import com.ceres.ui.AppState
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.ProblemRow
import com.ceres.ui.component.ScreenBackdrop
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.component.classifyProblem
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsMetrics


@Composable
fun LimitUpScreen(
    state: AppState,
    /** 预览用：`dragon` 直接定格到龙虎榜那一个 tab（两个 tab 的行形态不同，要各有一张样张）。 */
    initialTab: String? = null,
) {
    LimitUpDerivedProbe.recompositions.incrementAndGet()
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    var tab by remember { mutableStateOf(if (initialTab == "dragon") LimitTab.DRAGON else LimitTab.LADDER) }
    var tick by remember { mutableIntStateOf(0) }
    // 这两个数据集只有 A 股（同花顺特色数据）：港美/期货进来要明说，而不是给一个空列表
    // （空列表会被读成"今天没有连板票"，那是假话 —— 见 `data-truthfulness` 的"缺≠空"）。
    val mode = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode)

    val (ladder, ladderErr) = rememberDataWithRetry<LimitUpLadder?>(
        "ladder:$tick", null, refreshSeconds = 0,
        dataset = com.ceres.data.perf.DayPolicy.Dataset.RANK,
    ) {
        when (val r = state.repo.limitUpLadder()) {
            is Result.Ok -> Result.Ok(r.value)
            is Result.Err -> Result.Err(r.message)
        }
    }
    val (dragon, dragonErr) = rememberDataWithRetry<DragonTigerList?>(
        "dragon:$tick", null, refreshSeconds = 0,
        dataset = com.ceres.data.perf.DayPolicy.Dataset.RANK,
    ) {
        when (val r = state.repo.dragonTiger()) {
            is Result.Ok -> Result.Ok(r.value)
            is Result.Err -> Result.Err(r.message)
        }
    }

    // 反向通道：这两段最典型的失败是"没配同花顺 Key"，而 `HybridRepository` 对它们是
    // 直接 `Result.Err` 说明要 Key、**根本不进腿竞争**的 —— 后端自己不会重试。

    LaunchedEffect(tick, ladder, dragon) {
        if (ladder == null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.MARKET, mode, "ladder", have = 0, why = "连板天梯没拿到",
            )
        }
        if (dragon == null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.MARKET, mode, "dragon", have = 0, why = "龙虎榜没拿到",
            )
        }
    }


    // 天梯一次就回了整个窗口，再按日期打一遍源纯属浪费额度）。
    var pickDate by remember { mutableStateOf("") }

    // 整屏铺页面底色：交给 `ScreenBackdrop`（页面不许自己 `.background(`）。
    // 这里是**纵向**页面根，所以用 Column 而不是 Box 的内容槽 —— ScreenBackdrop 只负责底色，
    // 子内容仍然是原来的 Column。
    ScreenBackdrop {
        Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = cs.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text("涨停与龙虎", fontSize = 22.sp, fontWeight = FontWeight.Medium, color = cs.onSurface)
                Text(
                    when (tab) {


                        LimitTab.LADDER -> ladder?.let { "连板天梯 · ${pickDate.ifEmpty { it.dates.firstOrNull().orEmpty() }.ifEmpty { "—" }}" } ?: "连板天梯"
                        LimitTab.DRAGON -> dragon?.let { "龙虎榜 · ${it.tradeDate}" } ?: "龙虎榜"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }
            Text(
                "刷新",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                // 文字按钮热区 <48dp（UI 审计 UI-B-049）：minimumInteractiveComponentSize 只扩热区，
                // 视觉尺寸不变（8dp padding 的观感保持）。
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable { tick++ }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }

        if (mode != com.ceres.data.MarketMode.CN) {
            OsCard(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Text("${mode.label}没有连板天梯与龙虎榜", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
                Spacer(Modifier.height(4.dp))
                Text(
                    "这两份数据是同花顺的 A 股特色数据（涨停梯队 / 营业部席位），港股美股没有对应口径。" +
                        "切回 A 股（左上角市场）再进来。",
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        SegmentedRow(
            options = LimitTab.entries.toList(),
            selected = tab,
            label = { if (it == LimitTab.LADDER) "连板天梯" else "龙虎榜" },
            onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        Spacer(Modifier.height(6.dp))

        if (mode != com.ceres.data.MarketMode.CN) {
            // 非 A 股：上面那张卡已经说清了，这里不再渲染任何列表（留白比假列表诚实）
            Spacer(Modifier.weight(1f))
            return@Column
        }

        // A-11：下面两处派生原来写在 LazyColumn 的 DSL 里 —— DSL 每次重组整段重跑，于是每次
        // （3s 刷新 / 切日期 / 开关展开 / 任何父级状态变化）都重新 `groupBy + toSortedMap(reverseOrder())`
        // 与 `groupBy + sortedBy`。提到组合体里按输入 remember：同一份数据（引用不变）只算一次，
        // 产出结构的引用相等（`===`），供 LimitUpDerivedProbe 断言；DSL 里只消费结果。
        val ladderView = remember(ladder, pickDate) {
            ladder?.let {
                val day = pickDate.ifEmpty { it.dates.firstOrNull().orEmpty() }
                LimitLadderView(
                    day = day,
                    dates = it.dates,
                    rows = it.rows.filter { r -> r.date == day },
                )
            }
        }
        val ladderGroups = remember(ladderView) {
            LimitUpDerivedProbe.ladderGroupBuilds.incrementAndGet()
            ladderView?.rows?.groupBy { it.boardNum }?.toSortedMap(reverseOrder()).orEmpty()
        }
        val dragonGrouped = remember(dragon) {
            LimitUpDerivedProbe.dragonGroupBuilds.incrementAndGet()
            dragon?.rows?.groupBy { it.secid }?.values?.map { rows -> rows.sortedBy { it.rangeDays ?: 1 } }.orEmpty()
        }

        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 40.dp),
        ) {
            if (tab == LimitTab.LADDER) {
                val err = ladderErr
                val data = ladder
                if (data == null) {
                    item { if (err != null) ProblemRow(classifyProblem(err), onRetry = { tick++ }) else LoadingText("正在取连板天梯…") }
                } else {
                    // 家数卡必须放在"选定日期"之后：`window.board_caps` 是**30 日窗口的合计**，
                    // 不是当日（实测 2026-11-27 当日 22/3/3/0/1/0，而 caps 给的是 4/4/3/2/2/1，
                    // 两者对不上 —— 直接印 caps 会让人读成"今天 3 板的只有 4 只"）。
                    // 「窗口外」与「那天真的空」是两件事（UI 审计 UI-B-046）：天梯一次只回 30 日窗口，

                    val view = ladderView!!
                    val shownDay = view.day
                    // 保留逐字判定（UiPureSuite 守护 B-046 的源码守卫就查这一行），语义与
                    // LimitLadderView.day 同一来源（data.dates.firstOrNull() 或 pickDate）。
                    val dayInWindow = shownDay in data.dates
                    val shownRows = view.rows
                    item {
                        LadderCaps(shownRows, shownDay)
                        // 数据层在 `note` 里写明的口径必须上屏（"样张数据（演示用，非实时）"这类）：
                        // 不印出来，演示数据就会冒充实时行情 —— 这是本项目最硬的产品口径。
                        if (data.note.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                data.note,
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    // 日期条：窗口内的真实交易日（源顺序新→旧）
                    item {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            // 30 个交易日无论如何塞不进 1080 宽 —— 第一版用 Row 直接排，
                            // 从第 6 个日期开始被屏幕边缘裁掉（实测 `shots/live-limitup.png`
                            // 右侧出现一列竖排的半截字符）。横向滚动 + 空间间隔才是正解。
                            // 端部留 24dp：右缘被截断时至少给出"还能滚"的可见余量（UI 审计 A-016）
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                                .padding(start = 16.dp, end = 24.dp, top = 6.dp, bottom = 6.dp),
                        ) {
                            view.dates.forEach { d ->
                                val on = (if (pickDate.isEmpty()) view.dates.first() else pickDate) == d
                                Text(
                                    // `yy/MM/dd`（26/12/25）既费宽又难读，和资讯页 `MM-dd HH:mm` 是两套（UI 审计 A-016）。
                                    // 统一成 `MM-dd`：年份由页头「连板天梯 · 2026-12-25」与窗口范围承担。
                                    d.takeIf { it.length == 10 }?.substring(5) ?: d,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (on) pal.accent else cs.onSurfaceVariant,
                                    modifier = Modifier
                                        .clickable { pickDate = d }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                    val rowsOfDay = shownRows
                    if (rowsOfDay.isEmpty()) {
                        item {
                            Text(
                                if (!dayInWindow && data.dates.isNotEmpty())
                                    "所选交易日 $shownDay 不在本次窗口内（窗口 ${data.dates.lastOrNull()}–${data.dates.firstOrNull()}）：" +
                                        "行集为空是「没取到这一天」，不是「那天没有连板」；刷新会重新取数"
                                else "该交易日没有连板数据（$shownDay）",
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 12.dp),
                            )
                        }
                    }
                    // 按梯队从高到低分组；每组第一行是标题「6 板 · N 只」
                    ladderGroups.forEach { (num, rows) ->
                        item(key = "h$shownDay$num") {
                            SectionHeader(
                                if (num >= 7) "7 板以上 · ${rows.size} 只" else "$num 板 · ${rows.size} 只",
                            )
                        }
                        items(rows, key = { "r$shownDay${it.secid}$num" }) { row ->
                            LadderRowView(row) { state.openSecurity(row.secid, row.name, rows.map { it.secid to it.name }) }
                        }
                    }
                }
            } else {
                val err = dragonErr
                val data = dragon
                if (data == null) {
                    item { if (err != null) ProblemRow(classifyProblem(err), onRetry = { tick++ }) else LoadingText("正在取龙虎榜…") }
                } else if (data.rows.isEmpty()) {
                    item {
                        Text(
                            "该交易日（${data.tradeDate}）龙虎榜没有记录" + data.note.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.onSurfaceVariant,
                        )
                    }
                } else {
                    item {
                        // ⚠️ 这里**必须**把 + 串整体括起来（fb-1）：`"…只上榜" + if (c) "…" else "" + note`
                        // 的优先级是 `"…" + (if (c) "…" else ("" + note))` —— note 只在 else 分支里出现，
                        // 于是"多条记录"那半边永远吞掉 note（而它会写「含 X 条 T+1 口径」这类关键说明）。
                        val countNote =
                            (if (data.rows.size > (data.stockCount ?: data.rows.size)) "（${data.rows.size} 条记录）" else "") +
                                data.note.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                        Text(
                            "${data.tradeDate} · ${data.stockCount ?: data.rows.map { it.secid }.distinct().size} 只上榜$countNote",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )
                    }
                    // 同一只票在源里可能有多条记录（实测 2026-11-27 的 `002685` 有两条：
                    // 「1 日累计 -4208.5 万」和「3 日累计 -1.32 亿」）——**这是两种统计口径，
                    // 不是重复行，也不能相加**。所以按 secid 合并成一只票，票内把每条口径
                    // 各列一行小字；而不是让它在列表里出现两次（第一版就是这样，看起来像重复 bug）。
                    val grouped = dragonGrouped
                    itemsIndexed(grouped, key = { _, rows -> "d" + rows.first().secid }) { _, rows ->
                        DragonRowView(rows) { state.openSecurity(rows.first().secid, rows.first().name, grouped.map { it.first().secid to it.first().name }) }
                    }
                }
            }
        }
        }
    }
}

private enum class LimitTab { LADDER, DRAGON }

/** 天梯视图（A-11）：把「选日 → 窗口判定 → 当日行集」从 DSL 提到组合体的 remember 结果。 */
private data class LimitLadderView(
    val day: String,
    val dates: List<String>,
    val rows: List<com.ceres.data.hithink.LadderRow>,
)

/**
 * A-11 计数探针：LimitUpScreen 里两处派生 remember 的 calculation 真正执行次数。
 *
 * 放在生产文件（与 `ChartLegendProbe` / `StockDerivedProbe` 同惯例）：只做一次 `incrementAndGet()`，
 * 不读取、不参与任何结果。判据见 `tools/smoke/com/ceres/preview/LimitUpDerivedProbe.kt`：
 * 同输入强制重组（切 tab/切日期/无关状态）→ 分组计数 Δ0；换数据（刷新拿到新对象）→ Δ1。
 */
object LimitUpDerivedProbe {
    val recompositions = java.util.concurrent.atomic.AtomicInteger()
    val ladderGroupBuilds = java.util.concurrent.atomic.AtomicInteger()
    val dragonGroupBuilds = java.util.concurrent.atomic.AtomicInteger()
    fun reset() {
        recompositions.set(0); ladderGroupBuilds.set(0); dragonGroupBuilds.set(0)
    }
    fun snapshot(): Map<String, Int> = linkedMapOf(
        "recompositions" to recompositions.get(),
        "ladderGroups" to ladderGroupBuilds.get(),
        "dragonGroups" to dragonGroupBuilds.get(),
    )
}

@Composable
private fun LoadingText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )
}

/**
 * 当日梯队分布：家数**按当日行数现算**，不印 `window.board_caps`。
 *
 * 为什么不用源给的 caps：实测同花顺 `board_caps` 是**整个 30 日窗口的合计口径**
 * （2026-11-27 那天真实是 22/3/3/0/1/0 只，caps 却给 4/4/3/2/2/1），直接印会让人读成
 * "今天 3 板的只有 4 只"。能自己算出来的数就自己算，算不出来的才问源要口径。
 */
@Composable
private fun LadderCaps(rows: List<LadderRow>, day: String) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    // **首板必须在档里**（2026-12-11 出图实测）：档从 2 板起，而 `rows` 含首板，

    // 数字对不上的报表比没有报表更糟：它让整块统计失去可信度。
    val buckets = listOf(
        1 to "首板", 2 to "2 板", 3 to "3 板", 4 to "4 板", 5 to "5 板",
        6 to "6 板", 7 to "7 板+",
    )
    // 每档计数走**一个**纯函数：末档是 `>=7`（不是 `==7`）。原来七个档都用 `== num`，
    // 于是 8/9/10 板既不在「7 板+」档、也没有别的档收容 —— 抬头写「共 12 只」而七档加起来 9 只，
    // 同时列表里却有分组标题「7 板以上 · 3 只」（UI 审计 UI-B-038，P0）。
    val ladderCounts = limitUpLadderCounts(rows.map { it.boardNum })
    OsCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("梯队分布", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
            Spacer(Modifier.width(8.dp))
            Text(day, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            Box(Modifier.weight(1f))
            Text("共 ${rows.size} 只", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            buckets.forEach { (num, label) ->
                val n = ladderCounts[num] ?: 0
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        n.toString(),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (n > 0) pal.up else cs.onSurfaceVariant,
                    )
                    Text(label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * 天梯档计数（纯函数，探针 `UIFixBQuantProbe` 断言"各档之和 == 票数"）。
 *
 * `boardNum` 是券商给的连板数（样例里出现过 10）。档表末档写「7 板+」，所以它的谓词必须是
 * `>= 7`；用 `== 7` 会让高连板票从所有档里消失。
 */
fun limitUpLadderCounts(boardNums: List<Int>): Map<Int, Int> {
    val out = LinkedHashMap<Int, Int>()
    out[1] = boardNums.count { it == 1 }
    for (n in 2..6) out[n] = boardNums.count { it == n }
    out[7] = boardNums.count { it >= 7 }
    return out
}

@Composable
private fun LadderRowView(row: LadderRow, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                row.name.ifBlank { row.code },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(row.code, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        }
        Text(
            if (row.boardNum >= 7) "7板+" else "${row.boardNum} 板",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = pal.up,
            modifier = Modifier.width(56.dp),
        )
    }
}

@Composable
private fun DragonRowView(rows: List<DragonTigerRow>, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    val head = rows.first()
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    head.name.ifBlank { head.code },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                Text(head.code, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
            // 口径标签每行一个：`1 日累计` / `3 日累计`。
            // **只有多口径时才在左边印金额** —— 单口径那行右边已经就是同一个数，
            // 左边再印一遍等于同一行写两次 `3.63亿`（第一版就是这样，看着像排版 bug）。
            rows.forEach { r ->
                Spacer(Modifier.height(2.dp))
                Text(
                    listOfNotNull(
                        r.rangeDays?.let { if (it <= 1) "当日累计" else "${it} 日累计" } ?: "当日",
                        r.netValue.takeIf { rows.size > 1 }?.let { Units.fmtAmount(it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (head.limitReason.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    head.limitReason,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                head.pct?.let { Units.fmtPct(it) } ?: "—",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    head.pct == null -> cs.onSurfaceVariant
                    head.pct > 0 -> pal.up
                    head.pct < 0 -> pal.down
                    else -> pal.flat
                },
            )
            Spacer(Modifier.height(2.dp))
            Text(
                // 多口径时右列**不印净额**（UI 审计 UI-B-086）：左列已经按口径逐条列出，
                // 右列再印第一条的同一个数（实测「当日累计 · 2.14亿」与右侧 2.14亿 同时出现），
                // 读者会把它当成"另一个口径的数"。单口径才在右边印净额。
                if (rows.size > 1) "${rows.size} 条口径"
                else head.netValue?.let { Units.fmtAmount(it) } ?: "净额 —",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}
