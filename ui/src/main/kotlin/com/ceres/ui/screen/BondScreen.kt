package com.ceres.ui.screen

import com.ceres.ui.chart.formatPriceTick

import com.ceres.ui.chart.chartPointsOf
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
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.bond.BondDetail
import com.ceres.data.bond.BondRepository
import com.ceres.data.bond.ConvertibleBond
import com.ceres.ui.component.sessionStamp
import com.ceres.ui.component.BOND_MISSING
import com.ceres.ui.bond.applyBondFilter
import com.ceres.ui.bond.BondInputs
import com.ceres.ui.bond.BondThresholds
import com.ceres.ui.bond.BondTier
import com.ceres.ui.bond.classify
import com.ceres.ui.AppState
import com.ceres.ui.chart.DefaultIntradayTicks
import com.ceres.ui.chart.IntradayChart
import com.ceres.ui.chart.Sparkline
import com.ceres.ui.component.EdgeFade
import com.ceres.ui.component.EdgeSide
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.component.SkeletonBlock
import com.ceres.ui.component.WatchAddButton
import com.ceres.ui.component.WatchGroupPanel
import com.ceres.data.bond.bondSecid
import com.ceres.ui.component.StatCell
import com.ceres.ui.component.formatAmount
import com.ceres.ui.component.rememberDataWithError
import com.ceres.ui.component.rememberDataState
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.Pal
import com.ceres.ui.chart.ChartPoint as ChartPoint
import com.ceres.ui.theme.LocalOsDarkTheme
import java.util.Locale
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics



/** 筛选口径。排序和筛选写在一起，因为每个 chip 的语义就是"按这个指标看" */
enum class BondFilter(val label: String) {
    ALL("全部"),
    LOW_PRICE("低价"),
    LOW_PREMIUM("低溢价"),
    HIGH_TURNOVER("高换手"),
    DOUBLE_LOW("双低"),
}

@Composable
fun BondScreen(state: AppState, initialFilter: BondFilter = BondFilter.ALL) {
    val pal = Pal.current
    // 手动刷新：tick 进 key，点一次就重建一次加载
    var tick by remember { mutableIntStateOf(0) }
    // 刷新按钮要能作废缓存再取（见 ui/data/Refresh.kt），协程作用域放在页面级
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var filter by remember { mutableStateOf(initialFilter) }
    // 详情页在本文件内部导航：App.kt 的路由表由 lead 维护，我不改它也能跑通
    var openedCode by remember { mutableStateOf<String?>(null) }
    var openedName by remember { mutableStateOf("") }
    // 首帧用本地库存着的转债快照（309 只、约 40KB），网络回来再替换
    val cachedBonds = remember { state.repo.cachedBonds() }
    // fb-6：改用三态（loading / error / value），才能把「本地快照首帧」与「刷新失败仍有旧数据」
    // 这两件事说出来 —— 以前 `rememberDataWithError` 只回值+error，副标题直写「N 只在交易」，
    // 磁盘快照被当成实时；而 `error` 只在 bonds 为空时才出卡，有缓存+取数失败时一个字都不说。
    val bondsState = rememberDataState("bond-list:$tick", cachedBonds) {
        BondRepository.list(force = tick > 0)
    }
    val bonds = bondsState.value
    val error = bondsState.error
    val base = remember(bonds, filter) { applyFilter(bonds, filter) }
    // ── 转债筛选（1.9.49）：与上面的"排序口径"独立，是**追加减条件**。
    // 口径全在 ui/bond/BondScreenFilter.kt（缺字段记 missing、未上市直接剔除）。
    var quick by remember(openedCode) { mutableStateOf(emptySet<String>()) }
    val quickFilters = remember(quick) { QUICK_FILTERS.filter { it.id in quick }.map { it.filter } }
    val applied = remember(base, quickFilters) {
        var list = base
        val miss = LinkedHashMap<String, List<String>>()
        quickFilters.forEach { f ->
            val r = list.applyBondFilter(f)
            list = r.kept
            r.missing.forEach { (k, v) -> miss[k] = (miss[k].orEmpty() + v).distinct() }
        }
        list to miss
    }
    val shown = applied.first
    val shownMissing = applied.second
    // 新浪兜底源只有价格/涨跌/成交额/换手：转股价值、溢价率、评级、正股、剩余规模整列为空。
    // 这是「该源不提供」，不是说这些字段等于 0；整屏铺破折号时要给一句能力说明。
    val sinaOnly = bonds.isNotEmpty() && bonds.none { it.source == "eastmoney" } && bonds.any { it.source == "sina" }

    val openCode = openedCode
    // 转债详情是本文件内的二级导航（不进路由栈）。系统返回键必须先关掉它，

    DisposableEffect(openCode) {
        if (openCode == null) {
            state.backInterceptor = null
        } else {
            state.backInterceptor = { openedCode = null; true }
        }
        onDispose { state.backInterceptor = null }
    }
    if (openCode != null) {
        BondDetailScreen(state, openCode, openedName, onBack = { openedCode = null })
        return
    }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(bottom = 28.dp),
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { state.back() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = MaterialTheme.colorScheme.onSurface)
                }
                Column(Modifier.weight(1f)) {
                    Text("转债池", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        when {
                            // 有数据时也要分清「实时」还是「本地快照」：首帧顶的是磁盘快照（fb-6）。
                            bonds.isNotEmpty() && error != null ->
                                "可转债 · ${bonds.count { it.traded }} 只有报价 · 刷新失败，显示本地快照"
                            bonds.isNotEmpty() && bondsState.loading ->
                                "可转债 · ${bonds.count { it.traded }} 只有报价 · 本地快照，正在刷新…"
                            // 闭市后不再自称"在交易"（UI 审计 UI-B-113）：`traded` 的判据是 `price > 0`，
                            // 与"有没有成交"无关；凌晨一点照样 300 只"在交易"。措辞改跟市场时钟走。
                            bonds.isNotEmpty() -> if (sessionOpenNow())
                                "可转债 · ${bonds.count { it.traded }} 只在交易"
                            else
                                "可转债 · ${bonds.count { it.traded }} 只有最后报价（当前非交易时段）"
                            // audit-e P1 #4：失败时副标题还写"加载中"，与下面的错误卡自相矛盾
                            error != null -> "可转债 · 取不到数据"
                            else -> "可转债 · 加载中"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = {
                    scope.launch {
                        com.ceres.ui.data.forceRefreshPage(
                            state.repo,
                            com.ceres.data.Caller.BOND,
                            com.ceres.data.MarketMode.CN,
                            reason = "转债刷新",
                        )
                        tick++
                    }
                    Unit
                }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "刷新", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        item {
            Spacer(Modifier.height(6.dp))
            when {
                bonds.isNotEmpty() -> BondOverview(bonds)
                // 失败时不要画骨架：骨架是"还在加载"的信号，和错误卡同屏会出现三态并存
                error != null -> {}
                else -> BondOverviewSkeleton()
            }
            Spacer(Modifier.height(12.dp))
            SegmentedRow(
                options = BondFilter.entries.toList(),
                selected = filter,
                label = { it.label },
                onSelect = { filter = it },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Spacer(Modifier.height(8.dp))
            // 筛选项超出屏宽时只有"硬切"、没有可横滚的提示（UI 审计 UI-B-070）：

            Box(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    QUICK_FILTERS.forEach { q ->
                    OsChip(
                        text = q.label,
                        selected = q.id in quick,
                        onClick = {
                            quick = if (q.id in quick) quick - q.id else quick + q.id
                            com.ceres.data.perf.RuntimeLog.i("bond.quick", "${q.id} → ${quick.size} 个附加条件")
                            },
                        )
                    }
                }
                EdgeFade(
                    EdgeSide.End,
                    Modifier.align(Alignment.CenterEnd),
                )
            }
            if (quickFilters.isNotEmpty()) {
                Text(
                    "附加条件：${quickFilters.joinToString(" · ") { it.summary() }} → 剩 ${shown.size} 只" +
                        (if (shownMissing.isNotEmpty()) "；${shownMissing.size} 只缺项未参与判定（见行内说明）" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = pal.flat,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (filter) {
                        BondFilter.ALL -> "按成交额排序 · ${shown.size} 只"
                        BondFilter.LOW_PRICE -> "价格 < 110 元，从低到高 · ${shown.size} 只"
                        BondFilter.LOW_PREMIUM -> "转股溢价率 < 20%，从低到高 · ${shown.size} 只"
                        BondFilter.HIGH_TURNOVER -> "换手率从高到低 · ${shown.size} 只"
                        BondFilter.DOUBLE_LOW -> "双低 = 价格 + 转股溢价率，从低到高 · ${shown.size} 只"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
        }

        if (bonds.isNotEmpty() && error != null) {
            // fb-6：有缓存但这次刷新失败，以前这里一句话都没有（错误卡只在 bonds 为空时出）。
            item {
                OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(
                        "这次刷新失败：$error",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "下面显示的是上次保存的本地快照，不一定是最新价；点右上角刷新可重试。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (sinaOnly) {
            item {
                Text(
                    "当前显示的是新浪兜底源数据：只有价格、涨跌、成交额与换手；转股价值、溢价率、评级、正股与剩余规模该源不提供（显示 —，不是 0）。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
        if (bonds.isEmpty() && error != null) {
            item { BondError(error) }
        } else if (bonds.isEmpty()) {
            items(8) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        SkeletonBlock(width = 96.dp, height = 14.dp)
                        Spacer(Modifier.height(6.dp))
                        SkeletonBlock(width = 132.dp, height = 10.dp)
                    }
                    SkeletonBlock(width = 62.dp, height = 16.dp)
                }
            }
        } else if (shown.isEmpty()) {
            item {
                // 筛选后为空也必须说话，不能留白屏
                Text(
                    "当前筛选（${filter.label}）没有符合条件的转债，换一个口径试试",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 28.dp),
                )
            }
        } else {
            item { BondColumnHead() }
            items(shown, key = { it.code }) { b ->
                BondRow(b, pal) {
                    openedCode = b.code
                    openedName = b.name
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    thickness = 0.6.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                )
            }
            item {
                Text(
                    "数据：东方财富转债报表（含行情快照）· 剩余规模由成交量/换手率反推 · 点击任意行进入详情",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
        }
    }
}


private data class BondQuickFilter(
    val id: String,
    val label: String,
    val filter: com.ceres.ui.bond.BondScreenFilter,
)

private val QUICK_FILTERS = listOf(
    BondQuickFilter("dl150", "双低≤150", com.ceres.ui.bond.BondScreenFilter(
        doubleLow = com.ceres.data.NumCond(max = 150.0),
    )),
    BondQuickFilter("prem20", "溢价≤20%", com.ceres.ui.bond.BondScreenFilter(
        premium = com.ceres.data.NumCond(max = 20.0),
    )),
    BondQuickFilter("ytm0", "YTM≥0", com.ceres.ui.bond.BondScreenFilter(
        ytm = com.ceres.data.NumCond(min = 0.0),
    )),
    BondQuickFilter("size1", "剩余≥1亿", com.ceres.ui.bond.BondScreenFilter(
        remainSizeYi = com.ceres.data.NumCond(min = 1.0),
    )),
    BondQuickFilter("noredeem", "排除公告强赎", com.ceres.ui.bond.BondScreenFilter(
        redeem = setOf(
            com.ceres.data.bond.RedeemStatus.NOT_TRIGGERED,
            com.ceres.data.bond.RedeemStatus.COUNTING,
        ),
    )),
)

private fun applyFilter(all: List<ConvertibleBond>, f: BondFilter): List<ConvertibleBond> = when (f) {
    BondFilter.ALL -> all.sortedByDescending { it.amount }
    BondFilter.LOW_PRICE -> all.filter { it.traded && it.price < 110 }.sortedBy { it.price }
    BondFilter.LOW_PREMIUM ->
        all.filter { it.traded && it.convValue > 0 && it.convPremium < 20 }.sortedBy { it.convPremium }
    BondFilter.HIGH_TURNOVER -> all.filter { it.turnover > 0 }.sortedByDescending { it.turnover }
    BondFilter.DOUBLE_LOW -> all.filter { it.traded && it.convValue > 0 }.sortedBy { it.doubleLow }
}

/**
 * 列头。转债行是三列（转债 / 正股 / 现价），不给列头的话「736.697」「+2.35%」只能靠约定去猜；
 * 量化页的结果表有列头，这里也该有。
 */
@Composable
private fun BondColumnHead() {
    val c = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "转债 / 换手",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.weight(1.25f),
            maxLines = 1,
        )
        Text(
            "正股",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        Text(
            "现价 / 涨跌",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.width(84.dp),
            textAlign = TextAlign.End,
            maxLines = 1,
        )
    }
}

/**
 * 换手后缀。转债 T+0，换手 100%+ 是常态，和正股（T+1，换手 5% 就算活跃）不是一把尺子，
 * 所以极端值直接标「(T+0)」，免得被当成脏数据。
 */
private fun turnoverSuffix(t: Double): String = when {
    t <= 0 -> ""
    t > 100 -> " · 换手 " + String.format(Locale.US, "%.1f", t) + "% (T+0)"
    else -> " · 换手 " + String.format(Locale.US, "%.2f", t) + "%"
}

/**
 * 概览卡：在交易/涨跌/溢价率中位数/总成交额。研究转债第一眼要这四个数。
 *
 * 为什么用「中位数」而不是平均数：全市场 309 只里既有 622.66% 这种妖债，也有 -1.36% 的折价债，
 * 简单平均被极端值拖到 81.61%（2026-11-20 收盘），而中位数是 67.32%——中位数才代表"典型的一只"。
 * 成交额加权平均更高（112.71%），说明高溢价债成交更活跃，这个口径会误导，所以不采用。
 */
@Composable
private fun BondOverview(list: List<ConvertibleBond>) {
    val pal = Pal.current
    val traded = list.filter { it.traded }
    val up = traded.count { it.isUp }
    val down = traded.count { it.isDown }
    val flat = traded.size - up - down
    // 口径：只要有转股价值就参与排序（NaN 表示算不出来，已被自检层置空，必须排除）
    val prem = traded.filter { it.convValue > 0 && !it.convPremium.isNaN() }.map { it.convPremium }.sorted()
    val medianPrem: Double? = if (prem.isEmpty()) null else prem[prem.size / 2]
    val totalAmount = traded.sumOf { it.amount }

    OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StatCell("在交易", "${traded.size} 只", Modifier.weight(1f))
            Column(Modifier.weight(1.2f)) {
                Text("涨 / 跌 / 平", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    NumText("$up", pal.up, 14.sp, FontWeight.SemiBold, align = TextAlign.Start)
                    Text(" / ", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    NumText("$down", pal.down, 14.sp, FontWeight.SemiBold, align = TextAlign.Start)
                    Text(" / ", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    NumText("$flat", pal.flat, 14.sp, FontWeight.SemiBold, align = TextAlign.Start)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth()) {
            StatCell(
                "转股溢价率中位数",
                medianPrem?.let { String.format(Locale.US, "%.2f%%", it) } ?: "—",
                Modifier.weight(1f),
                // 溢价率不是价格：>=40% 是「贵」的警示，用告警琥珀；
                // 以前借用 pal.down（绿），在红涨绿跌语境里会被读成"跌了很多"。
                // 破折号不染涨跌色：没有溢价率样本时走 onSurfaceVariant（不是 0%，也不是"便宜"）。
                valueColor = if (medianPrem == null) MaterialTheme.colorScheme.onSurfaceVariant
                else when {
                    medianPrem > 40 -> if (LocalOsDarkTheme.current) Color(0xFFF0A03C) else Color(0xFF8A5A00)
                    medianPrem <= 20 -> pal.up
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            StatCell(
                "总成交额",
                if (traded.isNotEmpty()) formatAmount(totalAmount) else "—",
                Modifier.weight(1f),
            )
        }
        if (prem.isEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                "转股溢价率中位数为空：当前源未提供转股价值/溢价率（不是 0）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BondOverviewSkeleton() {
    OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth()) {
            SkeletonBlock(width = 70.dp, height = 28.dp)
            Spacer(Modifier.width(18.dp))
            SkeletonBlock(width = 110.dp, height = 28.dp)
        }
        Spacer(Modifier.height(10.dp))
        SkeletonBlock(width = 180.dp, height = 14.dp)
    }
}

@Composable
private fun BondError(message: String) {
    OsCard(Modifier.fillMaxWidth().padding(16.dp)) {
        Text("转债数据暂不可用", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Text(
            "东财 datacenter 是主源，新浪 hskzz_z 是兜底；两个都失败通常是网络问题，点右上角刷新重试。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
        )
    }
}

/** 一行转债：左 转债+评级，中 正股+正股涨跌，右 现价+涨跌，第二行 溢价/转股价值/剩余。 */
@Composable
private fun BondRow(b: ConvertibleBond, pal: StockPalette, onClick: () -> Unit) {
    val compact = DisplayPrefs.compact
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    val priceColor = when {
        b.isUp -> pal.up
        b.isDown -> pal.down
        else -> pal.flat
    }
    val stockColor = when {
        b.stockPct > 0.001 -> pal.up
        b.stockPct < -0.001 -> pal.down
        else -> pal.flat
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = if (compact) 7.dp else 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1.25f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        b.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (b.rating.isNotBlank()) {
                        Spacer(Modifier.width(5.dp))
                        // 不用 Common.kt 的 Tag：它把底色设成"字色 ×14%"，字色和底色同源，
                        // 深色主题下字会糊进底色（截图里是空白块）。这里底色与字色分开取。
                        Text(
                            b.rating,
                            style = MaterialTheme.typography.labelSmall,
                            color = meta,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
                Spacer(Modifier.height(1.dp))
                // 抬头写「按成交额排序」，那这一列就必须在行里出现（UI 审计 UI-B-088）：

                Text(
                    b.code + turnoverSuffix(b.turnover) +
                        if (b.amount > 0.0) " · 成交额 " + formatAmount(b.amount) else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = meta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (b.stockName.isNotBlank()) b.stockName else "—",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (b.stockCode.isNotBlank()) b.stockCode else "正股",
                        style = MaterialTheme.typography.labelSmall,
                        color = meta,
                        maxLines = 1,
                    )
                    if (b.stockPct != 0.0) {
                        Spacer(Modifier.width(4.dp))
                        NumText(String.format(Locale.US, "%+.2f%%", b.stockPct), stockColor, 11.sp, align = TextAlign.Start)
                    }
                }
            }
            Column(Modifier.width(84.dp), horizontalAlignment = Alignment.End) {
                NumText(
                    b.priceText,
                    priceColor,
                    16.sp,
                    FontWeight.SemiBold,
                    align = TextAlign.End,
                )
                NumText(b.pctText, priceColor, 12.sp, FontWeight.Medium, align = TextAlign.End)
            }
        }
        Spacer(Modifier.height(3.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("溢价 ", style = MaterialTheme.typography.labelSmall, color = meta)
            NumText(
                b.premiumText,
                if (b.convPremium in -100.0..20.0 && b.convValue > 0) pal.up else meta,
                11.sp,
                align = TextAlign.Start,
            )
            Text(" · 转股价值 ", style = MaterialTheme.typography.labelSmall, color = meta)
            NumText(b.convValueText, meta, 11.sp, align = TextAlign.Start)

            // 近似标记放进**标签**（「剩余规模（估）」）而不是值的「≈」前缀：同屏还有「发行规模」，

            Text(
                if (b.remainEstimated) " · 剩余规模（估） " else " · 剩余规模 ",
                style = MaterialTheme.typography.labelSmall, color = meta,
            )
            NumText(b.remainText, meta, 11.sp, align = TextAlign.Start)
            // 「剩余 N 年」**不在这一行**：这一行已有三段（溢价 / 转股价值 / 剩余规模），
            // 1080 宽下第 4 段会把末段挤到 ~30dp 宽、折成「剩余 5.03」+ 换行「年」，
            // 那个孤立的「年」会盖到下一只转债的行首（样张 shots/bond.png 实测 y=635..667 的
            // ink 右界已经顶到 1079/1080，即贴着屏缘溢出）。剩余年限在详情页「关键条款」
            // 有完整一行（BondScreen.kt:921 ClauseRow("剩余年限", …)），列表不重复。
        }
    }
}

// ───────────────────────────── 详情页 ─────────────────────────────

/**
 * 转债详情：价格 hero → 现价 vs 转股价值 → 正股联动 → 分时图 → 条款。
 * 直接复用 [BondRepository.detail]（行情 + 纯债价值 + 分时 + 日K + 五档 + 条款原文）。
 */
@Composable
fun BondDetailScreen(state: AppState, code: String, title: String = "", onBack: (() -> Unit)? = null) {
    val pal = Pal.current
    var openClause by remember(code) { mutableStateOf(false) }
    val (detail, error) = rememberDataWithError("bond-detail:$code", null as BondDetail?) {
        BondRepository.detail(code)
    }

    // （未自选→立刻进当前分组并摊开分组面板；已自选→只开面板换组/移出）。
    // secid 口径只认 data 层的 bondSecid（11*→1.，12*→0.，与自选里转债行的写法一致）。
    val watchSecid = remember(code) { bondSecid(code) }
    val watching = watchSecid in state.watchlist
    var watchPicker by remember(code) { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (onBack != null) onBack() else state.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = MaterialTheme.colorScheme.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    detail?.bond?.name ?: title.ifBlank { code },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    "可转债 · $code" + (detail?.bond?.rating?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            WatchAddButton(
                watching = watching,
                onClick = {
                    if (!watching) state.addWatch(watchSecid)
                    watchPicker = true
                },
                modifier = Modifier.padding(end = 4.dp),
            )
        }

        when {
            detail != null -> BondDetailBody(state, detail, openClause) { openClause = !openClause }
            error != null -> BondError(error)
            else -> Column(Modifier.padding(16.dp)) {
                SkeletonBlock(width = 140.dp, height = 34.dp)
                Spacer(Modifier.height(10.dp))
                SkeletonBlock(height = 90.dp)
                Spacer(Modifier.height(10.dp))
                SkeletonBlock(height = 200.dp)
            }
        }
    }
    if (watchPicker) {
        WatchGroupPanel(
            state = state,
            secid = watchSecid,
            onDismiss = { watchPicker = false },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        )
    }
    }
}

@Composable
private fun BondDetailBody(state: AppState, d: BondDetail, openClause: Boolean, toggleClause: () -> Unit) {
    val pal = Pal.current
    val b = d.bond
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    val priceColor = when {
        b.isUp -> pal.up
        b.isDown -> pal.down
        else -> pal.flat
    }
    // 昨收由 现价/涨跌幅 反推：接口只给涨跌幅，hero 里"较昨收"必须自洽
    val prevClose = if (b.pct != -100.0) b.price / (1 + b.pct / 100.0) else 0.0
    // **必须带 time**：这行原来只传了 price/avg/volume，`ChartPoint.time` 留空 →
    // `sessionFractions` 一个时刻都解析不出 → 退回"按点等分"：10:12 就画满 09:30→15:00，
    // 量柱也按 plotW/(n-1) 变胖（lead 2026-11-26 报的转债样张就是这条）。
    val points = remember(d.trends) { chartPointsOf(d.trends) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 28.dp)) {
        item {
            // ── 价格 hero ──
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    NumText(b.priceText, priceColor, 34.sp, FontWeight.Bold, align = TextAlign.Start)
                    Spacer(Modifier.width(10.dp))
                    NumText(b.pctText, priceColor, 16.sp, FontWeight.SemiBold, align = TextAlign.Start)
                    Spacer(Modifier.width(8.dp))
                    NumText(

                        if (prevClose > 0) String.format(Locale.US, "%+.3f", b.price - prevClose) else "—",
                        if (prevClose > 0) priceColor else meta,
                        13.sp,
                        align = TextAlign.Start,
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
                Text(
                    "现价 元/张" + if (b.traded) " · 成交额 " + formatAmount(b.amount) + " · 换手 " + String.format(Locale.US, "%.2f", b.turnover) + "%"
                    else " · 停牌或未上市",
                    style = MaterialTheme.typography.labelSmall,
                    color = meta,
                )
            }
        }

        // ── 转股价值 vs 现价 ──
        item {
            OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text("现价 / 转股价值", style = MaterialTheme.typography.labelSmall, color = meta)
                Spacer(Modifier.height(8.dp))
                // 转债价格普遍 3 位小数：卡内与 hero `130.788`、分时轴必须同精度，否则同屏两个数被读成"对不上"（r5s-05）
                val bondDigits = priceDigitsOf(b.secid)
                BondValueBar("现价", b.price, maxOf(b.price, b.convValue), priceColor, bondDigits)
                Spacer(Modifier.height(6.dp))
                BondValueBar("转股价值", b.convValue, maxOf(b.price, b.convValue), pal.accent, bondDigits)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth()) {
                    StatCell(
                        "转股溢价率",
                        b.premiumText,
                        Modifier.weight(1f),
                        // 破折号不染涨跌色：没有转股价值时这一格是「缺」，不是「便宜」（<20% 绿）。
                        when {
                            b.convValueOrNull == null -> meta
                            b.convPremium < 20 -> pal.up
                            else -> pal.down
                        },
                    )
                    StatCell("纯债溢价率", d.bond.purePremium?.let { String.format(Locale.US, "%.2f%%", it) } ?: "—", Modifier.weight(1f))
                    StatCell("纯债价值", d.pureValue?.let { String.format(Locale.US, "%.2f", it) } ?: "—", Modifier.weight(1f))
                }
                // G-10/G-11：缺失字段要说清是「该源没有这一项」，不是 0，也不要只留一排 —。
                if (b.convValueOrNull == null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (b.source == "sina") "当前源（新浪降级）不提供转股价 / 转股价值 / 转股溢价率（显示 —，不是 0）"
                        else "当前源未提供转股价 / 转股价值 / 转股溢价率（显示 —，不是 0）",
                        style = MaterialTheme.typography.labelSmall,
                        color = meta,
                    )
                }
                val missingPure = buildList {
                    if (d.bond.purePremium == null) add("纯债溢价率")
                    if (d.pureValue == null) add("纯债价值")
                }
                if (missingPure.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "当前源未提供${missingPure.joinToString("、")}（不是 0）" +
                            if (b.source == "sina") "；新浪降级源只有价格 / 涨跌 / 成交额。"
                            else "；纯债价值取自详情源的历史估值报表，该表没有这只债或该列为空时缺失。",
                        style = MaterialTheme.typography.labelSmall,
                        color = meta,
                    )
                }
            }
        }


        // 转债不是低估值股票：PE/PB/ROE/市值一律不用，只看溢价率/转股价值/双低/规模年限/强赎评级。
        // 规则全部来自 `ui/bond/BondRules.kt`（quant 的纯函数 + 阈值 + 文案常量），这里只摆版面。
        item {
            val verdict = remember(b, d.pureValue) {
                classify(
                    BondInputs(
                        // `convPremium` 的 0.0 有两种含义：真平价 / 没数据。停牌或未上市时按"没数据"，
                        // 否则按平价 —— 这是本层唯一能拿到的区分依据（数据层还没有 is-present 标记）。
                        premiumPct = if (b.traded) b.convPremium else null,
                        convValue = b.convValue.takeIf { it > 0 },
                        bondFloor = d.pureValue,
                        // 这两格之前写死 null，于是分档卡说"缺剩余年限、剩余规模"，而同一页的「关键条款」
                        // 明明显示着「剩余 5.92 年 / ≈2.9 亿」——两处口径打架（2026-11-26 轮值抓到）。
                        // `remainSize` 是"成交量/换手率"反推的（误差 <1%），没有官方字段，所以界面文案带「估」。
                        // 单位就是亿元（同页「关键条款」印 `remainText` 也是亿元）：再除 100 会让每只债缩
                        // 100 倍、几乎全部落进 RISK 档（r3s-01，样张里「0.14 亿」对「14.0 亿」）。
                        yearsLeft = b.remainYears.takeIf { it > 0.0 },
                        scaleYi = bondScaleYi(b.remainSize),
                        redeemDays = null,
                        stockPct = if (b.traded) b.stockPct else null,
                        rating = b.rating.takeIf { it.isNotBlank() },
                        price = b.price.takeIf { it > 0 },
                    ),
                )
            }
            // RISK 用 amber，不用 `pal.down`：这套配色里绿色 = 下跌，用它标"风险"会被读成"在跌"。
            val amber = if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) Color(0xFF8A5A00) else Color(0xFFF0A03C)
            val tone = when (verdict.tier) {
                BondTier.DEEP_VALUE -> pal.up
                BondTier.BALANCED -> pal.accent
                BondTier.STOCK_LIKE -> pal.axis
                BondTier.RISK -> amber
            }
            OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("转债分档", style = MaterialTheme.typography.labelSmall, color = meta)
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier.background(tone.copy(alpha = 0.14f), OsShapes.badge)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(verdict.tier.label, style = MaterialTheme.typography.labelMedium, color = tone, fontWeight = FontWeight.SemiBold)
                    }
                }
                Spacer(Modifier.height(8.dp))
                // 一句话理由（带数字）；没有就明说"算不出来"，不编
                Text(
                    verdict.headline.ifBlank { "暂无可用的判定依据" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                val cardMissing = if (b.source == "sina") "—（该源不提供）" else BOND_MISSING
                Row(Modifier.fillMaxWidth()) {
                    StatCell(
                        "双低值",
                        verdict.doubleLow?.let { String.format(Locale.US, "%.2f", it) } ?: cardMissing,
                        Modifier.weight(1f),
                    )
                    // 「强赎进度」拿不到（redeem_count 恒 null，永久缺），所以这一格换成**能算出来的**
                    // 强赎触发价：触发价 × 现价 → 还差多少。永久缺的字段不占格子、也不写「—（缺数据）」。
                    val trig = b.redeemTriggerOrNull
                    if (trig != null) {
                        StatCell(
                            "强赎触发价",
                            // 强赎触发价 = 正股价 × 130%，属**股票价**口径，2 位；转债价才是 3 位。
                            String.format(Locale.US, "%.2f", trig),
                            Modifier.weight(1f),
                        )
                    }
                    StatCell("评级", b.rating.takeIf { it.isNotBlank() } ?: cardMissing, Modifier.weight(1f))
                }
                if (verdict.redeemProgress != null) {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier.fillMaxWidth().height(4.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(2.dp)),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(verdict.redeemProgress.coerceIn(0.0, 1.0).toFloat()).height(4.dp)
                                .background(amber.copy(alpha = 0.8f), RoundedCornerShape(2.dp)),
                        )
                    }
                }
                // 判定依据本身缺（现价/溢价率/评级）时双低值算不出来 —— 这和"缺某个说明字段"不是一回事，
                // 必须单独说一句，否则读者会以为 164 这类数字永远算得出。
                if (!verdict.doubleLowKnown) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (b.source == "sina") "当前源（新浪降级）不提供转股价值/溢价率，双低值算不出来（不是 0）；档位只是按其余维度给的粗判"
                        else "算不出双低值（缺现价或转股溢价率），档位只是按其余维度给的粗判",
                        style = MaterialTheme.typography.labelSmall,
                        color = amber.copy(alpha = 0.9f),
                    )
                }
                // 强赎进度有自己的一行（见下），不进通用缺项列表：同一张卡把同一件事说两遍
                // （"缺 强赎进度（已满足天数）" + "强赎进度：当前源不提供该字段"）是 UI 审计 UI-B-048。
                val missingButOwnLine = verdict.missing.filterNot { it == "redeemDays" }
                if (missingButOwnLine.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    // 缺字段必须显式标出来 —— 缺的维度不参与判定，不能让读者以为都用上了
                    Text(
                        "缺 ${missingButOwnLine.joinToString("、") { bondFieldLabel(it) }}，这些维度未参与判定（本卡不显示该维度）" +
                            if (b.source == "sina") "。当前是新浪降级源，这些字段是该源不提供，不是本次取数失败。" else "。",
                        style = MaterialTheme.typography.labelSmall,
                        color = meta.copy(alpha = 0.85f),
                    )
                }
                if (verdict.missing.contains("redeemDays")) {
                    Spacer(Modifier.height(4.dp))
                    // 强赎进度是当前源的永久缺口（redeem_count 恒 null），不是「这次取不到」，更不是 0 天。
                    Text(
                        "强赎进度（已满足天数）：当前源不提供该字段（不是 0 天，也不是本次取数失败）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = meta.copy(alpha = 0.85f),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(BondThresholds.NOT_ADVICE, style = MaterialTheme.typography.labelSmall, color = meta.copy(alpha = 0.7f))
            }
        }

        // ── 正股联动 ──
        item {
            OsCard(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                onClick = if (b.stockSecid.isNotBlank()) ({ state.openSecurity(b.stockSecid, b.stockName) }) else null,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("正股联动", style = MaterialTheme.typography.labelSmall, color = meta)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            (if (b.stockName.isNotBlank()) b.stockName else "—") + " " + b.stockCode,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        NumText(
                            if (b.stockPrice > 0) String.format(Locale.US, "%.2f", b.stockPrice) else "—",
                            // 正股停牌/未上市时两格都是「—」：破折号不染涨跌色（规则③）
                            if (b.stockPrice > 0) when {
                                b.stockPct > 0.001 -> pal.up
                                b.stockPct < -0.001 -> pal.down
                                else -> pal.flat
                            } else meta,
                            16.sp,
                            FontWeight.SemiBold,
                        )
                        NumText(
                            if (b.stockPrice > 0) String.format(Locale.US, "%+.2f%%", b.stockPct) else "—",
                            // 正股停牌/未上市时两格都是「—」：破折号不染涨跌色（规则③）
                            if (b.stockPrice > 0) when {
                                b.stockPct > 0.001 -> pal.up
                                b.stockPct < -0.001 -> pal.down
                                else -> pal.flat
                            } else meta,
                            12.sp,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (b.convPrice > 0) "转股价 ${String.format(Locale.US, "%.2f", b.convPrice)} 元 · 100 元面值可转 ${String.format(Locale.US, "%.2f", 100 / b.convPrice)} 股"
                    else "转股价暂缺",
                    style = MaterialTheme.typography.labelSmall,
                    color = meta,
                )
                if (b.stockPrice <= 0 && b.stockCode.isBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        if (b.source == "sina") "当前源（新浪降级）不提供正股行情与转股价（不是正股停牌）"
                        else "当前源未提供正股行情（不是正股停牌或 0 元）",
                        style = MaterialTheme.typography.labelSmall,
                        color = meta,
                    )
                }
            }
        }

        // ── 分时 ──
        item {
            OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), padding = 10.dp) {

                // 不带交易日，所以这里只能写「日期不可知」，不许猜成"今日分时"。
                val trendDay = remember(d.trends) { d.trends.firstOrNull { it.day.isNotBlank() }?.day ?: "" }
                val dayTip = sessionStamp(trendDay)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("分时", style = MaterialTheme.typography.labelSmall, color = meta)
                    Spacer(Modifier.width(6.dp))
                    Text(dayTip, style = MaterialTheme.typography.labelSmall, color = meta.copy(alpha = 0.72f))
                }
                Spacer(Modifier.height(6.dp))
                if (points.size > 2 && prevClose > 0) {
                    IntradayChart(
                        points = points,
                        identityKey = "bond:${b.secid}",
                        prevClose = prevClose,
                        // 转债价格普遍 3 位小数（130.788），漏传就落默认 2 位、hero 与轴/十字读数对不上（r3s-03）
                        priceDigits = priceDigitsOf(b.secid),
                        upColor = pal.up,
                        downColor = pal.down,
                        gridColor = pal.grid,
                        axisColor = pal.axis,

                        avgColor = pal.ma5,
                        modifier = Modifier.fillMaxWidth().height(200.dp),
                        xTicks = DefaultIntradayTicks,
                        volumeRatio = 0.22f,
                    )
                } else {
                    // 分时源（东财 push2his）被风控拦时会走到这里，明确告知而不是画一条假线
                    Box(
                        Modifier.fillMaxWidth().height(96.dp).clip(OsShapes.thumb)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (b.source == "sina") "当前源（新浪降级）不提供分时数据（不是当日无成交）"
                            else "分时数据暂不可用（东财分时接口被拦或该转债当日无成交）",
                            style = MaterialTheme.typography.labelSmall,
                            color = meta,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                }
            }
        }

        // ── 日K 收盘走势（90 日）──
        if (d.bars.size > 2) {
            item {
                OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("近 ${d.bars.size} 个交易日收盘", style = MaterialTheme.typography.labelSmall, color = meta, modifier = Modifier.weight(1f))
                        NumText(
                            String.format(Locale.US, "%.3f", d.bars.last().close),
                            if (d.bars.last().close >= d.bars.first().close) pal.up else pal.down,
                            13.sp,
                            FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Sparkline(
                        values = d.bars.map { it.close },
                        lineColor = if (d.bars.last().close >= d.bars.first().close) pal.up else pal.down,
                        fillColor = (if (d.bars.last().close >= d.bars.first().close) pal.up else pal.down).copy(alpha = 0.10f),
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    )
                }
            }
        } else {
            item {
                Text(
                    if (b.source == "sina") "当前源（新浪降级）不提供日K数据（不是该转债没有交易）"
                    else "日K数据这次没取到或该转债没有足够日线（不画空图）",
                    style = MaterialTheme.typography.labelSmall,
                    color = meta,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }

        // ── 关键条款 ──
        item {
            OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text("关键条款", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                // 缺值分两种：新浪降级源整段不提供这些字段（该源不提供），东财偶尔字段为空（缺数据）。
                // 两者都不写 0，也不互相冒充。
                val missingClause = if (b.source == "sina") "—（该源不提供）" else "—（缺数据）"
                ClauseRow("剩余年限", if (b.remainYears > 0) String.format(Locale.US, "%.2f 年", b.remainYears) else missingClause)
                ClauseRow(
                    if (b.remainEstimated) "剩余规模（估）" else "剩余规模",
                    // 近似标记已经在标签里（「剩余规模（估）」），值里不再重复挂「≈」；
                    // 保留推算方法是因为这个数字没有官方字段，读者需要知道它怎么来的
                    when {
                        b.remainSize <= 0 -> missingClause
                        b.remainEstimated -> b.remainText + "（成交量/换手率 推算）"
                        else -> b.remainText
                    },
                )
                // 标签带单位（「发行规模（亿元）」），值与标签同源不同口径的两格不会再混
                ClauseRow("发行规模（亿元）", if (b.issueSize > 0) String.format(Locale.US, "%.2f", b.issueSize) else missingClause)
                ClauseRow("换手率", if (b.turnover > 0) String.format(Locale.US, "%.2f%%", b.turnover) else missingClause)
                ClauseRow("转股价", if (b.convPrice > 0) String.format(Locale.US, "%.2f 元", b.convPrice) else missingClause)
                ClauseRow(
                    "强赎触发价",
                    if (b.redeemTrigger > 0) String.format(Locale.US, "%.2f 元", b.redeemTrigger)
                    else if (!b.isRedeemColumnPresent) "—（源未给这一列）"
                    else missingClause,
                )
                ClauseRow(
                    "回售触发价",
                    if (b.resaleTrigger > 0) String.format(Locale.US, "%.2f 元", b.resaleTrigger)
                    else if (!b.isSellbackColumnPresent) "—（源未给这一列）"
                    else missingClause,
                )
                ClauseRow("信用评级", b.rating.ifBlank { missingClause })
                ClauseRow("上市日期", b.listed.ifBlank { missingClause })
                // 三态：true=有条款 / false=确实没有 / null=源没给这一列（不能把"没说"写成"无"）。
                ClauseRow(
                    "赎回条款",
                    when (b.redeemClauseOrNull) {
                        true -> "有（到期赎回 + 有条件赎回）"
                        false -> "无"
                        null -> "—（源未给这一列，不能当作无）"
                    },
                )
                ClauseRow(
                    "回售条款",
                    when (b.resaleClauseOrNull) {
                        true -> "有（有条件回售 + 附加回售）"
                        false -> "无"
                        null -> "—（源未给这一列，不能当作无）"
                    },
                )
            }
        }

        // ── 条款原文（默认折叠：几百字会把页面拉得很长）──
        if (d.redeemClause.isNotBlank() || d.resaleClause.isNotBlank()) {
            item {
                OsCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), onClick = toggleClause) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("条款原文", style = MaterialTheme.typography.labelSmall, color = meta, modifier = Modifier.weight(1f))
                        Text(if (openClause) "收起" else "展开", style = MaterialTheme.typography.labelSmall, color = pal.accent)
                    }
                    if (openClause) {
                        if (d.redeemClause.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text("赎回条款", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                            Text(d.redeemClause, style = MaterialTheme.typography.bodySmall, color = meta)
                        }
                        if (d.resaleClause.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text("回售条款", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                            Text(d.resaleClause, style = MaterialTheme.typography.bodySmall, color = meta)
                        }
                    }
                }
            }
        }

        item {
            Text(
                "数据来源：" + d.notes.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = meta.copy(alpha = 0.8f),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

/** 现价 / 转股价值 的对比条：一眼看出价格里有多少是"转股之外"的溢价 */
@Composable
private fun BondValueBar(label: String, value: Double, max: Double, color: Color, digits: Int = 2) {
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    val frac = if (max > 0) (value / max).coerceIn(0.02, 1.0).toFloat() else 0.02f
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = meta, modifier = Modifier.width(56.dp))
        Box(
            Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Box(
                Modifier.fillMaxWidth(frac).fillMaxHeight().clip(RoundedCornerShape(4.dp))
                    .background(color.copy(alpha = 0.75f)),
            )
        }
        Spacer(Modifier.width(8.dp))
        // 「—」= 这一格现在没有值，不是"0"更不是"在涨/在跌"（lead 2026-11-26 规则③）
        NumText(
            if (value > 0) formatPriceTick(value, digits) else "—",
            if (value > 0) color else meta,
            12.sp, FontWeight.Medium, modifier = Modifier.width(56.dp),
        )
    }
}

@Composable
private fun ClauseRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        NumText(
            value,
            // 所有以「—」开头的缺值文案都走中性色（不染涨跌色）。
            if (value.startsWith("—")) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            13.sp, FontWeight.Medium, align = TextAlign.End,
        )
    }
}

// ───────────────────────────── 预览入口 ─────────────────────────────

/**
 * 截图入口（tools/shot.sh bond / bond-detail）。App.kt 的路由还没接时先靠它出图：
 * 数据仍走真实的 [BondRepository]，所以截出来的数字就是线上数字。
 */
@Composable
fun BondPreview(name: String) {

    val state = remember(name) { AppState(repo = com.ceres.ui.data.MockRepository()) }
    val filter = when {
        name.contains("lowprice") -> BondFilter.LOW_PRICE
        name.contains("lowpremium") -> BondFilter.LOW_PREMIUM
        name.contains("turnover") -> BondFilter.HIGH_TURNOVER
        name.contains("doublelow") -> BondFilter.DOUBLE_LOW
        else -> BondFilter.ALL
    }
    // 浅色必须显式处理：shot.sh 里含 bond 的名字全走这里，早期版本漏了 light- 前缀，
    // 于是 a-bond-light.png 与 a-bond.png 是同一张字节相同的图（浅色转债池成了审计盲区）。
    val dark = !name.contains("light")
    com.ceres.ui.theme.AppTheme(darkTheme = dark) {
        if (name.contains("detail")) BondDetailScreen(state, "123291", "佐力转债") else BondScreen(state, filter)
    }
}


private fun bondFieldLabel(key: String): String = when (key) {
    "premiumPct" -> "转股溢价率"
    "convValue" -> "转股价值"
    "bondFloor" -> "纯债价值"
    "yearsLeft" -> "剩余年限"
    "scaleYi" -> "剩余规模"
    "redeemDays" -> "强赎进度"
    "stockPct" -> "正股涨跌"
    "rating" -> "评级"
    "price" -> "现价"
    else -> key
}

/**
 * 分档卡「剩余规模」的取值口径（纯函数，供探针钉住）。
 *
 * `ConvertibleBond.remainSize` 的单位**就是亿元**（`data/bond/Bond.kt:21,52`；筛选
 * `remainSizeYi >= 1.0`、`BondRules.SCALE_MIN_YI = 1.0` 也都按亿元）。历史上这里写成
 * `(remainSize / 100.0)`，于是 14 亿的债被印成「0.14 亿（低于 1.00 亿）」、几乎全部落进 RISK 档，
 * 而同页「关键条款」还印着真值 14.0 亿（r3s-01，第三轮 P0）。≈0 视为缺数。
 */
internal fun bondScaleYi(remainSize: Double): Double? = remainSize.takeIf { it > 0.0 }
