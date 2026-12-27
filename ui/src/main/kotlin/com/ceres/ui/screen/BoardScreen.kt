package com.ceres.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Quote
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.component.QuoteRow
import com.ceres.ui.component.NumText
import com.ceres.ui.component.rememberDataState
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.OsMetrics
import androidx.compose.ui.text.style.TextAlign
import java.util.Locale
import com.ceres.ui.marketHasCnOnly

/**
 * 板块详情 — every board card in 行情/发现 opens this. The list comes from
 * `MarketRepository.constituents(boardCode)`, which understands both 东财 BK codes and
 * 新浪 new_/gn_ codes (the industry cards come from 新浪, the concept cards from 东财).
 */
@Composable
fun BoardScreen(state: AppState, code: String, name: String) {
    val pal = Pal.current
    // 滚动期冻结（与自选/行情同一套机制，见 `ui/perf/ScrollFreeze.kt`）。
    // 成分股几百行，滚动时行内 sparkline 的 Path 重算与文字 reshaping 都是白干的活。
    val pinned = com.ceres.ui.perf.rememberPinnedList()
    // 三态取数：加载中 / 有数据 / 失败必须互斥（audit-e P1 #3：真失败时"加载中"永不消失）
    // 顶栏刷新与失败态重试都走 retryTick：进 key → rememberDataState 真的重取，
    // 不是只做视觉反馈（quant 的按钮审计 v1 #1/#2：失败态原本没有出口、顶栏没有刷新入口）。
    var retryTick by remember { mutableIntStateOf(0) }
    // 刷新按钮要能作废缓存再取（见 ui/data/Refresh.kt），协程作用域放在页面级
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // 用 `constituentsEx` 而不是 `constituents`：它多带一个 `total`，抬头才能写「共 86 只 · 取前 40 只」。
    // `total == -1` 表示这条腿只回了前 N 只、源没给总数 —— 那时只写「取前 40 只」，**不编总数**。
    val board = rememberDataState(
        "board-$code-$retryTick",
        com.ceres.data.Constituents(emptyList()),
        DisplayPrefs.boardRefreshSeconds,
    ) {
        state.repo.constituentsEx(code, 40)
    }
    val rows = board.value.rows
    val boardTotal = board.value.total
    val loaded = rows.isNotEmpty()
    // 「取前 N 只」只在**真的截断过**时说。旧写法 `boardTotal > 0` 一律加，于是 11 只全量的板块
    // 也印「成分股 11 只 · 取前 11 只」，读者会以为还有没显示的（r5s-02）。
    // 源没给总数（total=-1）时也不许编，如实说"源未给总数"（R1/R3 的既有纪律）。
    val countLine = if (rows.isEmpty()) "板块 · 成分股" else when {
        boardTotal > rows.size -> "板块 · 成分股 $boardTotal 只 · 取前 ${rows.size} 只"
        boardTotal > 0 -> "板块 · 成分股 $boardTotal 只 · 全部"
        else -> "板块 · 成分股 ${rows.size} 只（源未给总数，不等于全部）"
    }

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = MaterialTheme.colorScheme.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(
                    countLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = {
                // 整页强制刷新：作废缓存再取，否则 tick++ 只会拿到 stale-while-revalidate 的旧值
                scope.launch {
                    com.ceres.ui.data.forceRefreshPage(
                        state.repo,
                        com.ceres.data.Caller.BOARD,
                        com.ceres.data.MarketMode.CN,
                        reason = "板块成分股刷新",
                    )
                    retryTick++
                }
                Unit
            }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新成分股", tint = MaterialTheme.colorScheme.onSurface)
            }

            // 点了直接进分析页并按「板块」档自动开跑，标的预选成本页的板块。
            IconButton(onClick = { state.analyzeBoard(code, name) }) {
                Icon(Icons.Filled.AutoAwesome, contentDescription = "AI 分析这个板块", tint = pal.accent)
            }
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            state = pinned.state,
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
        ) {
            item {
                // 两张概览卡只在**真有数据**时渲染。
                // 失败/加载中时它们只剩两个破折号（领涨那格连名字都没有），
                // 看着像"数据坏了"而不是"还没到"——没有数据就不假装有格子，
                // 只留标题与下面那行可点的重试（lead：别换成"暂无数据"文字，那也是占位）。
                if (loaded) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    val ups = rows.count { it.isUp }
                    // 无价（集合竞价前/停牌）不算跌 —— 只有有价的才计跌，其余落进"平（含停牌）"
                    val downs = rows.count { it.hasPrice && !it.isUp && !it.isFlat }
                    // r7c-04：「19 涨 14 跌」对着「成分股 40 只」不闭合，差的那几只既没涨也没跌
                    // （平盘 / 停牌 / 该行没取到）。以前这两格都不计数，读者只能猜"剩下 7 只去哪了"——
                    // 页面自己造出来的不闭合，就得由页面补上（含停牌写在括号里，因为停牌 ≠ 平盘）。
                    val flats = (rows.size - ups - downs).coerceAtLeast(0)
                    // 卡片底走 `OsCard`：页面自己 `.background(...)` 造卡会把材质三档（玻璃/发丝线）关掉，
                    // 这两格是全页仅有的例外，改成组件后与成分股卡、相关基金卡同一套材质。
                    com.ceres.ui.component.OsCard(
                        modifier = Modifier.weight(1f),
                        padding = 12.dp,
                        radius = 12.dp,
                    ) {
                        // 口径必须写在卡名上：`rows` 来自 `constituentsEx(code, 40)`，而东财腿按涨幅降序
                        // （`EastmoneyRepository.kt:1908 fid=f3, po=1`）—— 这卡数的是"涨幅前 40 只"，
                        // 板块普涨时几乎必是「40 涨 0 跌」，不标范围就等于把有偏样本当全成分（r3s-21）。
                        Text(
                            // 截断判据要看 total：`rows.size >= 40` 会把"total 恰好 40 的全量板块"
                            // 也说成"涨幅前 40 只"（r5s-03，与 r3s-21 反向的另一半）。
                            if (rows.size >= 40 && boardTotal > rows.size) "成分涨跌（涨幅前 40 只）" else "成分涨跌",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.Bottom) {
                                // 数据没到就别写 0：0 涨 0 跌是在下结论，不是占位
                                Text("$ups", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = pal.up)
                                Spacer(Modifier.width(2.dp))
                                Text("涨", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(10.dp))
                                Text("$downs", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = pal.down)
                                Spacer(Modifier.width(2.dp))
                                Text("跌", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (flats > 0) {
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        "$flats",
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.width(2.dp))
                                    Text(
                                        "平（含停牌）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    com.ceres.ui.component.OsCard(
                        modifier = Modifier.weight(1f),
                        padding = 12.dp,
                        radius = 12.dp,
                    ) {
                            Text("领涨", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(4.dp))
                            // 只在有价的成分里挑领涨：无价行的 pct 按 0 算，混进来会抢走"领涨"且显示 +0.00%
                            val lead = rows.filter { it.hasPrice }.maxByOrNull { it.pct }
                            Text(
                                lead?.name ?: "—",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                color = if (lead != null && lead.isUp) pal.up else MaterialTheme.colorScheme.onSurface,
                            )
                            // 只有名字没有涨幅，跟左边「N 涨 N 跌」信息量不对称，也判断不了强不强
                            if (lead != null) {
                                val c = if (lead.isUp) pal.up else if (lead.isFlat) pal.flat else pal.down
                                NumText(
                                    String.format(Locale.US, "%+.2f%%", lead.pct),
                                    c,
                                    11.sp,
                                    FontWeight.Medium,
                                    modifier = Modifier.padding(top = 1.dp),
                                    align = TextAlign.Start,
                                )
                            }
                    }
                }
                Spacer(Modifier.height(18.dp))
                }
                // 相关基金：板块视角「谁重仓了这个板块」，放在成分股表**之前**——

                // 放在 `成分股` 标题下面就变成"成分股里夹着一张基金卡"，读起来没有归属。
                com.ceres.ui.component.FundMatchSection(
                    repo = state.repo,
                    target = com.ceres.data.fund.FundTarget.Board(code, name),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    // 同上：非 CN 市场不展示基金入口
                    onOpenFund = if (marketHasCnOnly(state.market)) {
                        { fundCode -> state.push(Route.Fund(fundCode)) }
                    } else null,
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    when {
                        loaded -> "成分股"
                        // 通达信板块是"这个源没有这项"，不是"取不到" —— 标题别跟着说错
                        com.ceres.ui.component.isTdxBoardCode(code) -> "成分股 · 该源不提供"
                        board.error != null -> "成分股 · 取不到数据"
                        else -> "成分股 · 加载中"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(Modifier.height(6.dp))
            }

            if (loaded) {
                item { BoardColumnHead() }
                items(rows, key = { it.secid }, contentType = { "quote" }) { q: Quote ->
                    com.ceres.ui.perf.ScrollFreeze.countRow()
                    QuoteRow(
                        quote = q,
                        showSpark = false,
                        onClick = { state.openSecurity(q.secid, q.name, rows.map { it.secid to it.name }) },
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 16.dp),
                        thickness = 0.6.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                    )
                }
            } else {
                item {
                    // 四态必须互斥：加载中 / 失败 / 真空 / 这个源没有成分股。
                    // 最后一种只在通达信板块出现（`881376` 这系只给板块自身涨跌，不给成分股），


                    val err = board.error
                    if (board.loading && err == null) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "正在取成分股…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        com.ceres.ui.component.ProblemRow(
                            problem = com.ceres.ui.component.boardConstituentsProblem(code, err),
                            onRetry = { retryTick++ },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 列头。板块页复用 QuoteRow，那行的中列是「成交额 / 成交量」、右列是「现价 / 涨跌」，
 * 但没有列头时没人知道「48.95亿 / 6.1万手」分别是什么 —— 同 app 的量化结果表是有列头的，
 * 口径应该一致。宽度与 QuoteRow 的内部列对齐（64dp / 88dp），左右内边距也跟着 compact 走。
 */
@Composable
private fun BoardColumnHead() {
    val c = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
    val h = if (DisplayPrefs.compact) 14.dp else 16.dp
    Row(
        Modifier.fillMaxWidth().padding(start = h, end = h, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "个股",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        Text(
            "金额/量",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.width(64.dp),
            maxLines = 1,
        )
        Text(
            "现价/涨跌",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.width(88.dp),
            textAlign = TextAlign.End,
            maxLines = 1,
        )
    }
}
