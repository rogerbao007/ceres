package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.ceres.data.units.Units
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.clock.MarketClock
import com.ceres.ui.data.FundWatch
import com.ceres.ui.data.FundWatchStorage
import com.ceres.data.clock.MarketClock.Session
import com.ceres.data.fund.FundBrief
import com.ceres.data.fund.FundDetail
import com.ceres.data.fund.FundEstimatePoint
import com.ceres.data.fund.FundHolding
import com.ceres.data.fund.FundNavPoint
import com.ceres.data.fund.FundResult
import com.ceres.data.fund.FundTagGroup
import com.ceres.ui.AppState
import com.ceres.ui.chart.Sparkline
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.WatchAddButton
import com.ceres.ui.component.WatchGroupPanel
import com.ceres.data.Markets
import com.ceres.ui.component.formatPct
import com.ceres.ui.data.FundHosts
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.OsShapes
import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange


private val TRADING_STATES = setOf(Session.CALL_AUCTION, Session.AUCTION_GAP, Session.TRADING)

@Composable
fun FundScreen(state: AppState, initialCode: String? = null) {
    val pal = Pal.current
    // 从别处（自选行/搜索/持仓）直接带 code 进来时，这一页本身就是「详情」——返回应回到来处
    // （state.back() 弹出 Route.Fund）。原实现一律 code = null → 退成热门基金列表，等于

    val openedFromOutside = initialCode != null
    var code by remember { mutableStateOf(initialCode) }
    var tick by remember { mutableIntStateOf(0) }
    // 基金自选只在进程内一处：列表页要显示「我的基金」，详情页要能加/取消，
    // 放在 FundScreen 顶层持有、往下传，避免两处各 load 一份互相看不见。
    var watch by remember { mutableStateOf(FundWatchStorage.load()) }

    // 进的是主自选（AppState.watchlist，和股票/ETF/转债同一份），不是「我的基金」(FundWatchStorage)。
    var watchPicker by remember(code) { mutableStateOf(false) }
    // 自选 secid 的口径：自选里已经有同 code 的条目（例如搜索加进来的 `150.161725`）就用它原有的
    // secid，避免同一个基金出现 0.xxx 与 150.xxx 两种写法；没有才按代码前缀还原（Markets.fundSecidOf）。
    val watchSecid = remember(code, state.watchlist.toList()) {
        code?.let { c ->
            state.watchlist.firstOrNull { it.substringAfter('.') == c } ?: Markets.fundSecidOf(c)
        }
    }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        FundTopBar(
            title = code?.let { c -> "基金 $c" } ?: "基金",
            onBack = { if (code != null && !openedFromOutside) code = null else state.back() },
            onRefresh = { tick++ },
            watching = watchSecid != null && state.isWatching(watchSecid!!),
            onAddWatch = watchSecid?.let { sid ->
                {
                    if (!state.isWatching(sid)) state.addWatch(sid)
                    watchPicker = true
                }
            },
        )
        if (code == null) {
            HotList(
                pal = pal,
                tick = tick,
                watch = watch,
                onRefresh = { tick++ },
                onOpen = { code = it },
                onToggleWatch = { item -> watch = FundWatchStorage.toggle(watch, item) },
            )
        } else {
            FundDetailBody(
                code = code!!,
                tick = tick,
                pal = pal,
                market = state.repo,
                watched = watch.any { it.code == code },
                onToggleWatch = { name, type -> watch = FundWatchStorage.toggle(watch, FundWatch(code!!, name, type)) },
                onRefresh = { tick++ },
            )
        }
    }
    if (watchPicker && watchSecid != null) {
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
private fun FundTopBar(
    title: String,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    watching: Boolean = false,
    onAddWatch: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = MaterialTheme.colorScheme.primary)
        }
        Text(
            title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onAddWatch != null) {
            WatchAddButton(watching = watching, onClick = onAddWatch, modifier = Modifier.padding(end = 4.dp))
        }
        IconButton(onClick = onRefresh) {
            Icon(Icons.Filled.Refresh, contentDescription = "刷新", tint = MaterialTheme.colorScheme.primary)
        }
    }
}

// ------------------------------------------------------------------ 列表

/**
 * 热门基金列表的一批行数据。
 *
 * 和自选页 `RowBatch` 同一个坑：`List<FundBrief>` 在 Compose 眼里是不稳定类型，
 * 一旦被 `items()` 的 item lambda 直接捕获，父级每次重组它都判不等 —— 于是
 * 「刷新一次 tick」会把整屏行全部重新组合一遍。包成 @Immutable 后引用不变即跳过。
 * 基金按日更新，没有"滚动中每秒刷新"的问题，所以这里**不需要**滚动冻结。
 */
@Immutable
private class FundRowBatch(val list: List<FundBrief>)

@Composable
private fun HotList(
    pal: StockPalette,
    tick: Int,
    watch: List<FundWatch>,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    onToggleWatch: (FundWatch) -> Unit,
) {
    var items by remember { mutableStateOf<List<FundBrief>>(emptyList()) }
    var err by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    // 热门榜接口只给"代码/名称/类型"，**没有净值也没有当日涨幅** —— 于是这一屏以前只有名字，
    // 看不出谁涨谁跌。这里用旁路富化：热门榜到货后并发拉 detail（并发 4），拿到就补「净值 + 日涨幅」，
    // 拿不到就保持"净值 —"，不编数字。detail 有 24h 缓存，翻页/重进不会重复打网络。
    var facts by remember { mutableStateOf<Map<String, Pair<Double, Double>>>(emptyMap()) }
    LaunchedEffect(tick) {
        loading = true
        err = null
        // 不再在这里清空 facts：清空动作归下面那个按 (factCodes, tick) 重启的 effect 自己处理。
        // 原来清空挂在这里、回填却只挂 `LaunchedEffect(factCodes)` —— 榜单结构相等（含断网刷新
        // items 保持旧值）时后者的 key 不变，effect 不重启，净值/日涨幅就**永久停在「—」**（r3s-11）。
        when (val r = FundHosts.current().hot(force = tick > 0)) {
            is FundResult.Ok -> items = r.value
            is FundResult.Err -> err = r.reason
        }
        loading = false
    }
    // 净值/日涨幅对**我的基金 + 热门榜**一起取：只给热门榜补、自选卡还是干巴巴一行名字，

    val factCodes = remember(items, watch) {
        (watch.map { it.code } + items.map { it.code }).distinct()
    }
    LaunchedEffect(factCodes, tick) {
        if (factCodes.isEmpty()) return@LaunchedEffect
        // 本次刷新先清空再回填：同一个 effect 里做，避免"清空的先跑、回填的后跑又把它清掉"的竞态。
        facts = emptyMap()
        val repo = FundHosts.current()
        val out = HashMap<String, Pair<Double, Double>>()
        // 每批 4 只并发（与 NetGate 的交互预算一致），批间串行 —— 不用 Semaphore，
        // 少一个协程同步原语，也不必担心取消时许可泄漏。
        factCodes.chunked(4).forEach { batchCodes ->
            val batchFacts = batchCodes.map { c ->
                launch(Dispatchers.IO) {
                    (repo.detail(c) as? FundResult.Ok)?.value?.let { d ->
                        if (d.nav > 0.0) synchronized(out) { out[c] = d.nav to d.dailyPct }
                    }
                }
            }
            batchFacts.joinAll()
            facts = HashMap(out)
        }
    }
    // B-096（Lead 拍板）：热门榜保留"市场榜"语义，但**已在我的基金**的条目不重复占首屏；

    val skippedMine = remember(items, watch) { items.count { f -> watch.any { it.code == f.code } } }
    val shownItems = remember(items, watch) { items.filterNot { f -> watch.any { it.code == f.code } } }
    val batch = remember(shownItems) { FundRowBatch(shownItems) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 100.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (watch.isNotEmpty()) {
            item("watch-head") {
                Text(
                    "我的基金 · ${watch.size} 只",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            items(count = watch.size, key = { i -> "w-" + watch[i].code }) { i ->
                val f = watch[i]
                OsCard(onClick = { onOpen(f.code) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                fundLabel(f.name, f.code),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                listOfNotNull(f.code, f.type.ifBlank { null }).joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val fact = facts[f.code]
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                // 净值 4 位（基金口径）；取不到画破折号，不写 0.0000
                                fact?.let { Units.fmtFundNav(it.first) } ?: "—",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                fact?.let { pctText(it.second) } ?: "",
                                style = MaterialTheme.typography.labelMedium,
                                color = fact?.let { pctColor(it.second, pal) }
                                    ?: MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { onToggleWatch(f) }) {
                            Icon(
                                Icons.Filled.Star,
                                contentDescription = "从我的基金移除",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
        item("head") {
            Column(Modifier.padding(top = 2.dp, bottom = 2.dp)) {
                Text(
                    if (watch.isEmpty()) "热门基金" else "热门基金",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    // 失败时 items 必然为空，印「共 0 只」等于把"没取到"说成"一只都没有"（UI 审计 UI-B-042）
                    if (err != null && items.isEmpty())
                        "取数失败 · 数据来源：小倍养基公开接口 · 净值按日更新"
                    // 「净值按日更新」被读成"净值日期就在列表里"（UI 审计 UI-A-018）：
                    // 列表条目没有 navDate 字段（`FundQuote` 才有），所以明说日期在详情页。
                    else "共 ${shownItems.size} 只 · 数据来源：小倍养基公开接口 · 净值按日更新（日期见详情）" +
                        (if (skippedMine > 0) " · 已略过我的基金 $skippedMine 只" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (err != null) {
            item("err") { FundErrorRow(err!!) { onRefresh() } }
        } else if (loading && items.isEmpty()) {
            item("loading") { FundNoteRow("读取中…") }
        }
        items(
            count = batch.list.size,
            key = { i -> batch.list[i].code },
        ) { i ->
            val f = batch.list[i]
            OsCard(onClick = { onOpen(f.code) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            fundLabel(f.name, f.code),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "${f.code} · ${f.investType}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val fact = facts[f.code]
                        Spacer(Modifier.height(3.dp))
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                // 净值 4 位小数（基金口径）；没拿到就画破折号，不写 0.0000
                                fact?.let { Units.fmtFundNav(it.first) } ?: "—",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                fact?.let { pctText(it.second) } ?: "",
                                style = MaterialTheme.typography.labelMedium,
                                color = fact?.let { pctColor(it.second, pal) }
                                    ?: MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val starred = watch.any { it.code == f.code }
                    IconButton(onClick = { onToggleWatch(FundWatch(f.code, f.name, f.investType)) }) {
                        Icon(
                            if (starred) Icons.Filled.Star else Icons.Filled.StarBorder,
                            contentDescription = if (starred) "从我的基金移除" else "加入我的基金",
                            tint = if (starred) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item("foot") {
            Text(
                "本页只展示公开数据，不含申购/赎回操作，也不构成投资建议。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

// ------------------------------------------------------------------ 详情

@Composable
private fun FundDetailBody(
    code: String,
    tick: Int,
    pal: StockPalette,
    /** 只用来给「前十大重仓」补当日涨跌幅（基金源本身只有季度披露的权重）。 */
    market: com.ceres.data.MarketRepository,
    watched: Boolean,
    onToggleWatch: (name: String, type: String) -> Unit,
    onRefresh: () -> Unit,
) {
    val repo = FundHosts.current()
    var detail by remember(code) { mutableStateOf<FundDetail?>(null) }
    var navs by remember(code) { mutableStateOf<List<FundNavPoint>>(emptyList()) }
    var est by remember(code) { mutableStateOf<List<FundEstimatePoint>>(emptyList()) }
    // 三态（G-10）：loading / 成功但空 / 取数失败。旧写法把 Err 吞成空列表，
    // 失败与"今天没有估值"混成同一句，强制刷新失败也看不出来。
    var estErr by remember(code) { mutableStateOf<String?>(null) }
    var estLoaded by remember(code) { mutableStateOf(false) }
    var holds by remember(code) { mutableStateOf<List<FundHolding>>(emptyList()) }
    // 持仓取数失败的原因（与"该基金未披露持仓"分开说，见 r5s-01）
    var holdsErr by remember(code) { mutableStateOf<String?>(null) }
    var tags by remember(code) { mutableStateOf<List<FundTagGroup>>(emptyList()) }
    var tagsErr by remember(code) { mutableStateOf<String?>(null) }
    var tagsLoaded by remember(code) { mutableStateOf(false) }
    var holdPct by remember(code) { mutableStateOf<Map<String, Double>>(emptyMap()) }
    var err by remember(code) { mutableStateOf<String?>(null) }
    var navErr by remember(code) { mutableStateOf<String?>(null) }
    // 与 estLoaded 同型（UI 审计 UI-B-043）：只有 navErr 没有"加载完"标记时，
    // 「成功但空」会被 `navs.isEmpty()` 判成"还在读取中"，页面永远转圈。
    var navLoaded by remember(code) { mutableStateOf(false) }
    var range by remember(code) { mutableStateOf(1) } // 0=近3月 1=近1年 2=全部

    LaunchedEffect(code, tick) {
        err = null
        navErr = null
        navLoaded = false
        estErr = null
        estLoaded = false
        tagsErr = null
        tagsLoaded = false
        when (val r = repo.detail(code, force = tick > 0)) {
            is FundResult.Ok -> detail = r.value
            is FundResult.Err -> err = r.reason
        }
        when (val r = repo.navHistory(code, force = tick > 0)) {
            is FundResult.Ok -> navs = r.value
            is FundResult.Err -> navErr = r.reason
        }
        navLoaded = true
        when (val r = repo.estimate(code, force = tick > 0)) {
            is FundResult.Ok -> { est = r.value; estErr = null }
            is FundResult.Err -> { est = emptyList(); estErr = r.reason.ifBlank { "接口未返回原因" } }
        }
        estLoaded = true
        // 持仓三态：Ok(空) 与 Err 是两件事。旧写法 `as? Ok)?.value.orEmpty()` 把失败吞成空列表，
        // 再由下面 `if (holds.isNotEmpty())` 整段隐藏 → 「前十大重仓」无声消失（r5s-01，同型 r3s-09 但更重）。
        when (val r = repo.holdings(code, force = tick > 0)) {
            is FundResult.Ok -> { holds = r.value; holdsErr = null }
            is FundResult.Err -> { holds = emptyList(); holdsErr = r.reason }
        }
        when (val r = repo.tags(code)) {
            is FundResult.Ok -> { tags = r.value; tagsErr = null }
            is FundResult.Err -> { tags = emptyList(); tagsErr = r.reason.ifBlank { "接口未返回原因" } }
        }
        tagsLoaded = true
        // 重仓股当日涨跌：基金源的 `stockChange` 常为 0（季度披露里没有价格），
        // 这里按持仓代码去行情腿取一次；**取不到就不显示、显示「—」**，绝不补 0（那会被读成"平盘"）。
        holdPct = if (holds.isEmpty()) emptyMap() else {
            // **必须传 secid，不能传 6 位代码**（2026-12-11 读图审计：茅台在基金页显示 +0.17%、
            // 在个股页 +1.72%，中芯基金页 -2.68%、其他页 +4.63%）。
            // 传裸代码会让契约侧认不出标的、整批丢，于是这里退回基金季报里那个 `stockChange`
            // （旧值/0），同一只票在同一台手机上出现两个涨跌幅。沪市 6/9/5 开头，其余归深/北。
            val holdingSecids = holds.map { h ->
                if (h.code.startsWith("6") || h.code.startsWith("9") || h.code.startsWith("5")) "1.${h.code}"
                else "0.${h.code}"
            }
            when (val r = market.quotes(holdingSecids)) {
                is com.ceres.data.Result.Ok ->
                    r.value.associate { it.secid.substringAfter('.') to it.pct }
                        .filterValues { it.isFinite() }
                is com.ceres.data.Result.Err -> emptyMap()
            }
        }
    }

    val d = detail
    if (err != null && d == null) {
        LazyColumn(contentPadding = PaddingValues(14.dp)) { item { FundErrorRow(err!!) { onRefresh() } } }
        return
    }
    if (d == null) {
        LazyColumn(contentPadding = PaddingValues(14.dp)) { item { FundNoteRow("读取中…") } }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 100.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item("head") {
            OsCard {
                Text(fundLabel(d.name, d.code), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    listOfNotNull(
                        d.code,
                        d.investType,
                        d.investStyle,
                        d.investWorth,
                        d.fundFirstClass,
                        if (d.isIndexFund) "指数基金" else null,
                        if (d.isQdii) "QDII" else null,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        Units.fmtFundNav(d.nav),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        pctText(d.dailyPct),
                        style = MaterialTheme.typography.titleMedium,
                        color = pctColor(d.dailyPct, pal),
                    )
                }
                Text(
                    "单位净值 · ${d.navDate ?: "—"}${if (d.setupDate != null) " · 成立于 ${d.setupDate}" else ""}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (watched) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = null,
                        tint = if (watched) pal.up else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (watched) "已在「我的基金」，点此移除" else "加入「我的基金」",
                        modifier = Modifier.clickable { onToggleWatch(d.name, d.investType) },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (watched) pal.up else MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        item("returns") {
            OsCard {
                Text("区间收益", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                val cells = listOf(
                    "近1周" to d.weekPct,
                    "近1月" to d.monthPct,
                    "近3月" to d.quarterPct,
                    "近半年" to d.halfYearPct,
                    "近1年" to d.yearPct,
                    "近3年" to d.threeYearPct,
                    "今年" to d.thisYearPct,
                    "成立以来" to d.sinceFoundPct,
                )
                cells.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth()) {
                        row.forEach { (label, v) ->
                            Column(Modifier.weight(1f)) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    if (v == null) "—" else pctText(v),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = if (v == null) MaterialTheme.colorScheme.onSurfaceVariant else pctColor(v, pal),
                                )
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                val downs = listOfNotNull(
                    d.maxDownYearPct?.let { "近1年最大回撤 ${pctText(it)}" },
                    d.maxDownThreeYearPct?.let { "近3年最大回撤 ${pctText(it)}" },
                )
                if (downs.isNotEmpty()) {
                    Text(
                        downs.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item("navchart") {
            OsCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("单位净值走势", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    listOf("近3月" to 0, "近1年" to 1, "全部" to 2).forEach { (label, i) ->
                        val on = range == i
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(OsShapes.thumb)
                                .clickable { range = i }
                                .background(if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                }
                Spacer(Modifier.height(8.dp))
                when {
                    navErr != null -> FundNoteRow(navErr!!)
                    !navLoaded -> FundNoteRow("读取中…")
                    // 加载完且一条都没有 = 源没给，不是"还在读取中"（UI 审计 UI-B-043）
                    navs.isEmpty() -> FundNoteRow("该基金没有净值记录（数据源未提供，不是加载中）")
                    else -> {
                        // 点列要 remember：Sparkline 吃的是 List<Double>，每次组合重建引用
                        // 会让它每次都重画（`slice.map` 是 O(n) 且必然造新实例）。
                        val window = remember(navs, range) {
                            val sl = when (range) {
                                0 -> navs.takeLast(62)
                                2 -> navs
                                else -> navs.takeLast(244)
                            }
                            sl to sl.map { it.unit }
                        }
                        val slice = window.first
                        val values = window.second
                        val first = values.firstOrNull() ?: 0.0
                        val lastV = values.lastOrNull() ?: 0.0
                        val up = lastV >= first
                        Box(Modifier.fillMaxWidth().height(120.dp)) {
                            Sparkline(
                                values = values,
                                lineColor = when (up) { null -> pal.flat; true -> pal.up; false -> pal.down },
                                fillColor = (if (up) pal.up else pal.down).copy(alpha = 0.14f),
                                modifier = Modifier.fillMaxSize(),
                                strokeWidth = 1.6f,
                                baselineAsFirst = true,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Row {
                            Text(
                                slice.firstOrNull()?.date ?: "—",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.weight(1f))
                            // 区间涨幅的口径＝**相对区间首个净值**（清单②）。拿不到首个净值就印「—」，
                            // 以前印 0.00% 会被读成"这一段没涨没跌"，比缺数据更误导。
                            val span = pctChange(lastV, first, PctBasis.REF)
                            Text(
                                "区间 ${span?.let { pctText(it) } ?: "—"} · ${slice.lastOrNull()?.date ?: "—"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (span != null) pctColor(span, pal) else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // 场外基金净值按 A 股交易日/时段估算，显式传 CN（不是漏参）。
        val trading = MarketClock.sessionState(MarketClock.ClockMarket.CN).session in TRADING_STATES
        if (est.isEmpty()) {
            // G-10：失败态与空态分开写。
            //  - 失败（含强制刷新失败）：永远明说「取数失败：原因」，不是「暂无估值」；
            //  - 成功但空：交易时段内说「接口未返回」，非交易时段不渲染（那时本来就没有，写出来是噪音）；
            //  - 还在读：交易时段内给出读取中，避免页面像没加载完。
            when {
                estErr != null -> item("est-err") {
                    FundNoteRow("今日估值取数失败：$estErr（点刷新重试）")
                }
                !estLoaded && trading -> item("est-loading") { FundNoteRow("今日估值：读取中…") }
                trading -> item("est-empty") {
                    FundNoteRow("今日估值：接口返回为空（该基金今日暂无逐分钟估值，不是 0）")
                }
            }
        }
        if (est.isNotEmpty()) {
            item("est") {
                OsCard {
                    Text("今日估值（逐分钟）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    val values = remember(est) { est.map { it.unit } }
                    // 缺值不许被 `?: 0.0` 染成涨色（UI 审计 UI-B-047）：没有涨跌就画中性色
                    val up: Boolean? = est.lastOrNull()?.change?.let { it >= 0 }
                    Box(Modifier.fillMaxWidth().height(80.dp)) {
                        Sparkline(
                            values = values,
                            lineColor = when (up) { null -> pal.flat; true -> pal.up; false -> pal.down },
                            fillColor = Color.Transparent,
                            modifier = Modifier.fillMaxSize(),
                            strokeWidth = 1.4f,
                            baselineAsFirst = true,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${est.size} 点 · ${est.first().time} → ${est.last().time} · 最新 ${Units.fmtFundNav(values.last())}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (holds.isNotEmpty()) {
            item("holdhead") {
                Text(
                    "前十大重仓",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp, start = 2.dp),
                )
            }
            item("hold") {
                OsCard(padding = 4.dp) {
                    // **标题写"前十大"就必须只画 10 行**（2026-12-11 读图审计：样张给了 12 条，
                    // 于是这一节列了 12 行，与标题和"季度披露只给前十大"的口径都对不上）。
                    holds.take(10).forEachIndexed { i, h ->
                        if (i > 0) HorizontalDivider(Modifier.padding(start = 10.dp, end = 10.dp))
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    h.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${h.code}${h.industry?.let { " · $it" } ?: ""}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    // 权重是"占净值比"，不是涨跌幅：不带符号、2 位（`fmtPctBare` 已定 2 位）
                                    Units.fmtPctBare(h.weightPct) + "%",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                // 只认"最近行情"那一份（holdPct）：季报里的 `stockChange` 是**披露时点**的涨跌，
                                // 拿它顶替"最近涨跌"就是造数（同型事故：2026-12-11 茅台基金页 +0.17% vs 个股页 +1.72%）。
                                // 取不到就印「—」，与下方脚注承诺一致（r3s-10）。
                                val pct = holdPct[h.code]
                                Text(
                                    if (pct == null) "—" else pctText(pct),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (pct == null) MaterialTheme.colorScheme.onSurfaceVariant else pctColor(pct, pal),
                                )
                            }
                        }
                    }
                    Text(
                        "权重来自基金披露的持仓数据（非实时）；涨跌幅为最近行情，取不到显示「—」。" +
                            (if (holds.size > 10) " 源给了 ${holds.size} 条，按「前十大」只列前 10。" else ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
        } else {
            // 没持仓时不能整段消失：要么"源没披露"，要么"这次失败"，两句话完全不同（r5s-01）
            item("holdempty") {
                Text(
                    "前十大重仓",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp, start = 2.dp),
                )
                Spacer(Modifier.height(4.dp))
                FundNoteRow(
                    if (holdsErr != null) "持仓取不到：$holdsErr（点刷新重试）"
                    else "这只基金这次没有披露持仓明细（不是 0 只，是没有这项数据）",
                )
            }
        }

        if (tags.isNotEmpty()) {
            item("tags") {
                OsCard {
                    Text("评价标签", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        "来源：小倍养基公开接口，原样引用；我们不做加工也不背书。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    tags.forEach { t ->
                        Row(Modifier.padding(vertical = 3.dp)) {
                            Text(
                                if (t.kind == "manager") "经理" else "基金",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(OsShapes.badge)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(t.text, style = MaterialTheme.typography.bodySmall)
                                t.tips.forEach {
                                    Text(
                                        it,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // G-10：标签失败 / 读取中 / 成功但空 三态分开，不再整段静默消失。
            item("tags-gap") {
                Text(
                    "评价标签",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 2.dp, start = 2.dp),
                )
                Spacer(Modifier.height(4.dp))
                val tagReason = tagsErr
                val msg = when {
                    tagReason != null -> buildString {
                        append("标签取数失败：").append(tagReason)
                        // 数据层把"真的没有标签"也包成 Err("该基金没有评价标签")：
                        // 保留「标签取数失败」前缀（Err 不等于成功空），同时说清它其实不是网络故障。
                        if (tagReason.contains("没有评价标签")) {
                            append("（源明确表示该基金没有评价标签，不是网络故障）")
                        } else {
                            append("（点刷新重试）")
                        }
                    }
                    !tagsLoaded -> "评价标签读取中…"
                    else -> "这只基金没有评价标签（源里确实没有这项内容，不是取数失败）"
                }
                FundNoteRow(msg)
            }
        }

        item("foot") {
            Text(
                "数据来源：小倍养基公开接口 · 本页不提供申购/赎回，也不构成投资建议。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ------------------------------------------------------------------ 小组件

@Composable
private fun FundErrorRow(reason: String, onRetry: () -> Unit) {
    OsCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text("基金数据取不到", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "重试",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(OsShapes.chip)
                    .clickable { onRetry() }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun FundNoteRow(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp),
    )
}

// 原来手写「+ 号 + %.2f(format 默认 Locale) + %」：逗号小数区会显示 `+1,23%`，NaN 会显示 `NaN%`，
// 而平盘（0.00）还会被当成"涨"带上正号。统一走 formatPct：非有限值给「—」、平盘不带符号、小数位跟设置。
private fun pctText(v: Double): String = formatPct(v)

private fun pctColor(v: Double, pal: StockPalette): Color = when {
    v > 0 -> pal.up
    v < 0 -> pal.down
    else -> pal.flat
}


private fun fundLabel(name: String, code: String): String =
    if (name.isBlank() || name == code) code else "$name（$code）"
