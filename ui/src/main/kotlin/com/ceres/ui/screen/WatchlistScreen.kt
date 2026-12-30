package com.ceres.ui.screen

import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.getOrNull
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.chart.HeatDistribution
import com.ceres.ui.chart.Sparkline
import androidx.compose.runtime.Immutable
import com.ceres.ui.perf.probeLayout
import com.ceres.ui.perf.rememberPinned
import com.ceres.ui.perf.rememberScrollFrozen
import com.ceres.ui.component.IndexTile
import com.ceres.ui.component.PctText
import com.ceres.ui.component.quotePctRawText
import com.ceres.ui.component.quoteTone
import com.ceres.ui.component.PriceText
import com.ceres.ui.component.clockOf
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.NumCell
import com.ceres.ui.component.PullRefreshHost
import com.ceres.ui.component.PillSearchBar
import com.ceres.ui.component.QuoteRow
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.component.formatAmount
import com.ceres.data.MarketMode
import com.ceres.data.MissingQuote
import com.ceres.data.markets.FuturesQuote
import com.ceres.data.SwitchableRepository
import com.ceres.data.markets.GlobalFuturesSource
import com.ceres.ui.component.Tag
import com.ceres.ui.component.clockMarketOfMarketMode
import com.ceres.ui.data.QuoteBook
import com.ceres.ui.data.rememberPageFetch
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.fadeSlideIn
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics

private enum class MarketFilter(val label: String) {
    ALL("全部"), STOCK("个股"), SH("沪A"), SZ("深A"), BOND("债券"), INDEX("指数"),


    GLOBAL("外盘")
}


private fun isBondSecid(secid: String): Boolean {
    val head = secid.substringBefore('.', "")
    val code = secid.substringAfter('.', "")
    return (head == "1" && code.startsWith("11")) || (head == "0" && code.startsWith("12"))
}

/**
 * A 股才谈"沪A/深A"；港股/美股只有"全部/个股/指数"三档；
 * 期货多一档「外盘」（见 [MarketFilter.GLOBAL] 的注释）。
 */
private fun filtersFor(mode: MarketMode): List<MarketFilter> = when (mode) {
    MarketMode.CN -> listOf(
        MarketFilter.ALL, MarketFilter.SH, MarketFilter.SZ, MarketFilter.BOND, MarketFilter.INDEX,
    )
    MarketMode.FUT -> listOf(
        MarketFilter.ALL, MarketFilter.STOCK, MarketFilter.INDEX, MarketFilter.GLOBAL,
    )
    else -> listOf(MarketFilter.ALL, MarketFilter.STOCK, MarketFilter.INDEX)
}

/**
 * 自选 — the landing tab: index pulse, market temperature, then the watchlist itself.
 *
 * @param previewDragIndex 预览专用：把第 N 行直接置成"被长按拖起"的状态（离屏渲染点不出长按）。
 *   `drag-N` 这类预览前缀由 App.kt 接线；真机永远是 null。
 * @param previewDragShift 预览专用：拖起后往上/下走过多少行（正数=往上）。用来截"移到顶部后"。
 */
@Composable
fun WatchlistScreen(
    state: AppState,
    previewDragIndex: Int? = null,
    previewDragShift: Int = 0,
    /** 离屏渲染专用：把下拉指示器钉在一个位移上（真机恒为 null）。 */
    previewPullPx: Float? = null,
) {
    val pal = Pal.current
    // 「重试」＝把 tick 加一，key 变了取数就重跑（不依赖 Load.kt 的内部行为）
    var retryTick by remember { mutableIntStateOf(0) }
    // 手动刷新必须**真的发请求**：只把 tick 加一是不够的，取数会命中增量/骨架/缓存

    // 所以先 force 拉一次并重建基线，再 bump tick 让界面重画。
    val refreshScope = rememberCoroutineScope()
    // 下拉指示器的"刷新中"态：与请求真实同寿（请求返回才落回 false），不是定时器。
    var refreshing by remember { mutableStateOf(false) }
    val manualRefresh: () -> Unit = {
        // 自选页没有"下拉刷新手势"（只有标题栏按钮/悬浮球/自动轮询），所以刷新触发点在这里。
        com.ceres.ui.data.Haptics.click()
        refreshScope.launch {
            refreshing = true
            // 整页强制刷新：作废这一页用到的缓存（报价/指数/家数）再取，而不是只丢报价增量基线。

            runCatching {
                state.repo.refreshPage(
                    com.ceres.data.PageRequest(
                        caller = com.ceres.data.Caller.WATCHLIST,
                        market = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode),
                        secids = state.watchlist.toList(),
                        urgency = com.ceres.data.Urgency.INTERACTIVE,
                        reason = "手动刷新",
                    ),
                )
                // 兜底：`refreshPage` 未实现的市场仍走老的 force 路径
                state.repo.manualRefresh(state.watchlist.toList())
            }
            // **先作废、后 bump**（顺序反了就是"点了刷新数字不动"）：
            // tick 一变各块就立刻重取，若此时缓存还没作废，重取命中的是 stale-while-revalidate 的旧值，

            // 这里必须在 `refreshPage` **返回之后**才 bump，与热力图/板块/转债三个入口对齐。
            retryTick++
            refreshing = false
        }
        Unit
    }
    // 自选页的轮询档位跟着**当前市场**的交易时段走：切到美股后如果还按 A 股时段降频，

    val wlMarket = clockMarketOfMarketMode(DisplayPrefs.marketMode)
    // 排序提示（非「手动」档长按 / 「全部」视图长按）：1.6s 自动消失（时长登记在 DisplayThresholds）。
    // 提到函数作用域是因为提示胶囊贴在外层 Box 的底部，而列表在自己的 Column 里。
    var reorderHint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reorderHint) {
        if (reorderHint != null) {
            kotlinx.coroutines.delay(com.ceres.ui.component.DisplayThresholds.REORDER_HINT_MS)
            reorderHint = null
        }
    }
    // 首帧先用本地数据库里的快照（LocalStore 直读，无网络、无索引），网络回来再整体替换：

    // key 里带 marketMode（B7 同型）：切市场后本页不再重进，无 key 会一直拿上一个市场的指数快照。
    val cachedIndices = remember(DisplayPrefs.marketMode) {
        state.repo.cachedQuotes(MarketMode.fromKey(DisplayPrefs.marketMode).indices.map { it.secid })
    }
    // A-13b：`state.watchlist` 是 SnapshotStateList —— 直接 `.toList()` 每次重组都新建 List，
    // 让下游 `remember(watchIds)`/`joinToString` 的 key 每次都是新引用。derivedStateOf 只在
    // 元素真的变化时重算并给出同一个 List 引用（父级无关状态重组时命中缓存、不分配）。
    val watchIds by androidx.compose.runtime.derivedStateOf { state.watchlist.toList() }
    val cachedQuotes = remember(watchIds) { state.repo.cachedQuotes(watchIds) }

    // 实测 A/B（冷缓存各清一次）：三次独立调用 = 3 次 http / 2151ms；一个整包 = 2 次 http / 686ms。
    // 同一屏的指数、报价、家数本来就该一次取 —— 下面三处逐项取数因此退化成**兜底**。
    val pageFetch = rememberPageFetch(
        repo = state.repo,
        caller = com.ceres.data.Caller.WATCHLIST,
        market = MarketMode.fromKey(state.market),
        secids = watchIds,
        reason = "自选列表",
        refreshSeconds = DisplayPrefs.quoteRefreshSeconds,
        retainKey = "watch:page:${wlMarket.name}:${watchIds.joinToString(",")}",
    )
    val bundleNow = pageFetch.bundle
    // 指数卡取数也带 error：四个指数卡全空时得说清是「在取」还是「取不到」
    val idxFromBundle = bundleNow?.indices
    val (indicesFetched, indicesErr) =
        rememberDataWithRetry(
            "indices:$retryTick:${idxFromBundle?.size ?: -1}",
            cachedIndices,
            DisplayPrefs.quoteRefreshSeconds,
            dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
            market = wlMarket,
            retainKey = "watch:indices:${wlMarket.name}",
        ) {
            if (idxFromBundle != null) com.ceres.data.Result.Ok(idxFromBundle) else state.repo.indices()
        }
    val indices = idxFromBundle ?: indicesFetched
    // 「成交额/成交量列闪过就变 --」的兜底：源侧某次刷新不带这两个字段时，沿用同一交易日的上一值。
    // 价格/涨跌幅永远用新值，这里只兜单调的成交量额，见 QuoteMemory 注释。
    // 注意用的是进程级 QuoteBook（不是 remember{QuoteMemory()}）：页面重建不能丢记忆，
    // 否则"切走再回来成交额变 --"会复现。
    // 用 `quotesBatch` 而不是 `quotes`：一条"取不到"的票也是一等公民（数据层补了 name/code/reason），
    // UI 拿到的是「有价格的行」+「知道它没有价格的行」两份清单，而不是一个悄悄少几行的列表。
    val quotesFromBundle = bundleNow?.quotes
    val missingFromBundle = bundleNow?.missing
    val (quoteBatchFetched, quotesErr) =
        rememberDataWithRetry(
            "quotes:$retryTick:$watchIds:${quotesFromBundle?.size ?: -1}",
            com.ceres.data.QuoteBatch(cachedQuotes, emptyList()),
            DisplayPrefs.quoteRefreshSeconds,
            dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
            market = wlMarket,
            retainKey = "watch:quotes:${wlMarket.name}:${watchIds.joinToString(",")}",
        ) {
            if (quotesFromBundle != null) {
                com.ceres.data.Result.Ok(
                    com.ceres.data.QuoteBatch(quotesFromBundle, missingFromBundle.orEmpty()),
                )
            } else {
                state.repo.quotesBatch(watchIds)
            }
        }
    val rawQuotes = quotesFromBundle ?: quoteBatchFetched.rows
    val missingQuotes = missingFromBundle ?: quoteBatchFetched.missing
    // 反向通道：自选是"要 N 只、拿到 M 只"最典型的页面 —— 缺的票**有行号、有 secid**，
    // 后端拿到就能只补那几只，而不是重拉整张表。放进 LaunchedEffect 是因为它在组合期之外，
    // 一屏重组十几次也只报一次（`PageGapBus` 另有 5 秒节流兜底）。
    LaunchedEffect(watchIds, rawQuotes.size, missingQuotes.size) {
        val lack = missingQuotes.filter { it.secid.isNotBlank() }.map { it.secid }
        com.ceres.ui.data.GapReport.counts(
            com.ceres.data.Caller.WATCHLIST,
            MarketMode.fromKey(state.market),
            part = "quotes",
            want = watchIds.size,
            have = rawQuotes.size,
            missing = lack,
            why = "自选列表缺 ${watchIds.size - rawQuotes.size} 只",
        )
        if (indices.isEmpty()) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.WATCHLIST,
                MarketMode.fromKey(state.market),
                part = "indices",
                have = 0,
                why = "指数卡全空",
            )
        }
    }
    val quotes = remember(rawQuotes) { QuoteBook.merge(rawQuotes) }
    val breadthFromBundle = bundleNow?.breadth
    val (breadthFetched, breadthErr) =
        rememberDataWithRetry<com.ceres.data.Breadth?>(
            "breadth:$retryTick:${if (breadthFromBundle != null) "bundle" else "own"}",
            null,
            DisplayPrefs.quoteRefreshSeconds,
            market = wlMarket,
            // 同行情页：涨跌家数按榜单档轮询（15s），不跟报价的 3s（2026-12-05 修）。
            dataset = com.ceres.data.perf.DayPolicy.Dataset.RANK,
            retainKey = "watch:breadth:${wlMarket.name}",
        ) {
            if (breadthFromBundle != null) com.ceres.data.Result.Ok(breadthFromBundle) else state.repo.breadth()
        }
    val breadth = breadthFromBundle ?: breadthFetched
    // 自选行的 sparkline：统一走 `rememberSparkSeries`（见 SparkFeed.kt，唯一实现）。
    // 首帧用磁盘/内存分时种子先画，网络按「缺口补齐 / 回前台·换时段整体补刷 / 常态轮转」刷新。
    val sparks = rememberSparkSeries(state.repo, quotes.map { it.secid }, wlMarket, retryTick, retainKey = "watch:spark:${wlMarket.name}")
    val sparkStaleMap: Map<String, String> = remember(sparks) {
        buildMap { for ((sid, s) in sparks) s.staleFrom?.let { put(sid, it) } }
    }

    // 指数卡也走同一个入口（分时 → 60分 → 日线 → 美股指数 四档降级都在 sparkSeriesDetail 里）
    val indexSparks = rememberSparkSeries(state.repo, indices.map { it.secid }, wlMarket, retryTick, retainKey = "watch:indexSpark:${wlMarket.name}")

    val mode = MarketMode.fromKey(state.market)
    val filterOptions = filtersFor(mode)
    // 切市场后原来的档位可能不存在（沪A 在美股下没有意义），顺手复位到"全部"
    var filter by remember(mode) { mutableStateOf(MarketFilter.ALL) }
    val indexSecids = remember(mode) { mode.indices.map { it.secid }.toSet() }

    // 排序必须放在过滤之后、且不能改动 quotes 本身（那样会把服务端返回顺序也搅乱）。
    val sortMode = DisplayPrefs.sortMode

    // ---- 外盘期货（只在「外盘」档取数）----
    // 不在 quotes() 里：外盘走新浪 hf_*（`repo.globalFutures()`），一次拉全部 live 合约（22 个）。

    val showGlobal = mode == MarketMode.FUT && filter == MarketFilter.GLOBAL
    // 走哪条腿：期货模式下的 active() 是 `GlobalRepository(FUT)`（国内期货），它没有新浪 hf_*
    // 这条腿（`globalFutures()` 用默认实现返回空列表），所以外盘必须问 CN 腿的 HybridRepository。
    val futuresRepo = remember(state) {
        (state.repo as? SwitchableRepository)?.repoFor(MarketMode.CN) ?: state.repo
    }
    val (futures, futuresErr) = rememberDataWithRetry<List<FuturesQuote>>(
        "globalFutures:$retryTick:$showGlobal",
        emptyList(),
        DisplayPrefs.quoteRefreshSeconds,
        market = wlMarket,
        retainKey = "watch:globalFutures:${wlMarket.name}:$showGlobal",
    ) {
        if (showGlobal) futuresRepo.globalFutures() else Result.Ok(emptyList())
    }
    // 按交易所分组、组内保持合约表顺序：`byExchange()` 只给「交易所有哪些合约」，
    // 真正的价格来自 futures，两边按 symbol 对齐（某合约没行情时整天跳过，不补 0）。
    val futuresGroups: List<Pair<String, List<Pair<FuturesQuote, GlobalFuturesSource.Contract>>>> =
        remember(futures) {
            val bySymbol = futures.associateBy { it.symbol }
            GlobalFuturesSource.byExchange().mapNotNull { (exchange, contracts) ->
                val rows = contracts.mapNotNull { c -> bySymbol[c.symbol]?.let { it to c } }
                if (rows.isEmpty()) null else exchange to rows
            }
        }

    val shown = remember(quotes, filter, indexSecids, sortMode) {
        val filtered = when (filter) {
            MarketFilter.ALL -> quotes
            MarketFilter.STOCK -> quotes.filter { it.secid !in indexSecids }
            // 债券是独立一档：沪A/深A 里原来会把转债一起装进去（`1.113xxx` 也以 "1." 开头），

            MarketFilter.SH -> quotes.filter { it.secid.startsWith("1.") && it.secid !in indexSecids && !isBondSecid(it.secid) }
            MarketFilter.SZ -> quotes.filter { it.secid.startsWith("0.") && it.secid !in indexSecids && !isBondSecid(it.secid) }
            MarketFilter.BOND -> quotes.filter { isBondSecid(it.secid) }
            MarketFilter.INDEX -> quotes.filter { it.secid in indexSecids }
            // 外盘合约不是 Quote，走 futuresGroups 那条渲染分支，这里给空列表兜住
            MarketFilter.GLOBAL -> emptyList()
        }
        when (sortMode) {
            "PCT" -> filtered.sortedByDescending { it.pct }
            "PCT_ASC" -> filtered.sortedBy { it.pct }
            "AMOUNT" -> filtered.sortedByDescending { it.amount }


            // 不在自选里的行（理论上不会有）排到末尾，靠 indexOf 的 -1 兜住。
            else -> {
                val order = watchIds.withIndex().associate { (i, id) -> id to i }
                filtered.sortedBy { order[it.secid] ?: Int.MAX_VALUE }
            }
        }
    }

    // 名字归档：把这一批**渲染出来的**源名喂给 NameArchive（R11）。不带临时前缀的名字
    // 会被记下来，下次除权日就能顶替「XD贵州茅」；带前缀的会被忽略，不会把好名字挤掉。
    LaunchedEffect(shown) {
        shown.forEach { com.ceres.ui.data.NameArchive.observe(it.secid, it.name) }
    }
    // CBG-2 页面数字 dump：自选页是 C02（涨跌幅闭合）与 C11（跨页同价）的主战场。
    // 只吐**真的进了列表**的那些行（`shown` 之后），并且 `pct` 用页面实际印出来的
    // `Quote.pct`（`ui` 口径），不让契约调试器拿我们重算的数去对账自己。
    LaunchedEffect(shown) {
        if (com.ceres.ui.data.PageDump.enabled) {
            shown.forEach { q ->
                com.ceres.ui.data.PageDump.row(
                    page = "watchlist",
                    secid = q.secid,
                    price = q.price,
                    prevClose = q.prevClose,
                    pct = q.pct,
                    stale = q.stale,
                )
            }
            // 自选页没有"扫描"概念：扫=本次取到的行情条数，命中=过滤后进入列表的条数。
            com.ceres.ui.data.PageDump.page("watchlist", quotes.size, shown.size, shown.size)
        }
    }
    // ---- 滚动冻结开关（必须在 `shown` 之前拿到）----
    // 1.10.0：冻结的**不只是 sparkline 画法**，还包括"把新数据交给组合"这件事。
    // 行情每秒刷一次，若那一帧正好在滑，LazyColumn 的可见行会整屏重组 → 整屏数字重新 shaping
    // （TextPainter 只有 8 条 LRU，价格每次都不同，必然 miss）。滚动期间先攥住旧数据，

    val listState = rememberLazyListState()
    val scrollFrozen = rememberScrollFrozen(listState)

    var swipedSecid by remember { mutableStateOf<String?>(null) }
    // 切市场 / 切分类 / 换筛选档时收起，避免展开状态落在换出来的另一行上
    LaunchedEffect(state.market, state.category, filter) { swipedSecid = null }
    // 冻结期间用旧的引用渲染；解冻那一帧才换成新数据（这一帧会重组一次，是必要成本）
    // 滚动期要冻住的不只是数据，还有 **捕获这份数据的 lambda**：
    // `shown` 是 `List<Quote>`（不稳定类型），只要它被 item lambda 捕获，父级一重组
    // Compose 就无法把 lambda 判等 → 可见行全部重排文字。包一层 @Immutable 的
    // `RowBatch` 后，冻结期引用不变 → lambda 判等成功 → 滚动期零行重组、零文字重排。
    // 缺失行跟着当前筛选档走：切到「指数」时不该把一只取不到的股票列出来。
    // 判据与 `shown` 的过滤**同源**（marketTag / isBondSecid），不写第二套口径。
    fun absentPasses(secid: String): Boolean = when (filter) {
        MarketFilter.ALL -> true
        // 与 `shown` 的过滤同源（见上面那段 when）：沪/深按 secid 前缀 + 排除指数与转债。
        MarketFilter.SH -> secid.startsWith("1.") && !isBondSecid(secid)
        MarketFilter.SZ -> secid.startsWith("0.") && !isBondSecid(secid)
        MarketFilter.BOND -> isBondSecid(secid)
        MarketFilter.INDEX -> secid.startsWith("1.000") || secid.startsWith("0.399")
        else -> true
    }
    val absentRows = remember(missingQuotes, filter, mode) {
        if (mode == MarketMode.FUT && filter == MarketFilter.GLOBAL) emptyList()
        else missingQuotes.filter { absentPasses(it.secid) }
    }
    val watchRows = remember(shown, absentRows, rawQuotes) {
        val original = rawQuotes.associateBy { it.secid }
        shown.map<Quote, WatchRow> { WatchRow.Present(it, original[it.secid] ?: it) } + absentRows.map { WatchRow.Absent(it) }
    }
    val batch = rememberPinned(scrollFrozen, RowBatch(watchRows, sparks, sparkStaleMap))

    // 平板/横屏（sw600dp 起）把内容收进 720dp 居中列；手机竖屏 392dp < 720dp，widthIn 不生效。
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("自选", fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)


                    Text(
                        "共 ${state.watchlist.size} 只",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }


                if (absentRows.isNotEmpty()) {
                    MissingPill(absentRows)
                }

                // 手动刷新（设置 → 刷新与网络 → 手动刷新按钮位置）：
                // TOP 在标题右侧、FAB 在右下角（见本文件末尾那个 Box 里的 FloatingActionButton）、
                // OFF 两个都不显示。点了就 bump retryTick —— 它会进 rememberDataWithRetry 的 key，
                // 四组数据（指数/自选/涨跌家数/分时）一起重取。
                //
                // **必须留在上面这个 Row 里**：放到 Row 外面会让 48dp 的图标独占一整行
                // （截图里会出现「自选 / 一个孤零零的刷新图标 / 搜索框」三行，占掉 60dp 首屏）。

                // 原来那条 46dp 胶囊搜索框占掉一整行（≈54dp），自选只够露出 6 行；
                // 改成标题右侧的图标按钮后，首屏多出一行行情。搜索本身是全屏页面，点谁进来都一样。
                IconButton(onClick = { state.push(Route.Search) }) {
                    Icon(
                        Icons.Filled.Search,
                        contentDescription = "搜索股票",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }


                // 放在刷新按钮**之前**：刷新是次要动作，分析是入口，不能排到次要动作后面。
                IconButton(onClick = { state.push(Route.Analysis()) }) {
                    Icon(
                        Icons.Filled.Insights,
                        contentDescription = "AI 分析团队",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }


                // 页面又没有下拉手势 → 手动模式下完全没有刷新途径，只能等自动轮询，而 OFF 恰恰
                // 把自动轮询也关了）。所以「OFF」只关自动轮询与 FAB，不关这一颗。
                // 2026-12-10：这里原来只 `retryTick++`（= 同一个 key 再取一次），

                // 他报的就是「自选页面按刷新键，股票页面的内容根本没刷新」。
                // 刷新按钮的语义必须是 `manualRefresh`（作废整页缓存 + 强制取数 + 回来后再 bump），
                // 不能是"再读一遍缓存"。三颗入口（标题栏 / 悬浮球 / 错误行重试）现在统一到它。
                // B-076：手动刷新期间这里原来毫无变化（图标不动、按钮还能再点一次），

                IconButton(onClick = manualRefresh, enabled = !refreshing) {
                    if (refreshing) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = "刷新",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            // B-079：**一条聚合失败带**。原来指数条与批量报价各印一条「取不到数据」，

            // 这里由聚合带一次性说清：哪几块、影响多少只、数据是什么时候的，一个「全部重试」。
            run {
                val failedBlocks = buildList {
                    if (indices.isEmpty() && indicesErr != null) add("指数条")
                    if (quotes.isEmpty() && quotesErr != null) add("自选报价")
                    // 外盘档才请求期货（`futuresRepo.globalFutures()` 只在这一档发）
                    if (showGlobal && futuresErr != null) add("外盘合约")
                }
                if (failedBlocks.isNotEmpty()) {
                    val at = quotes.maxOfOrNull { it.quoteAt }?.takeIf { it > 0 }
                    com.ceres.ui.component.FailureBand(
                        failed = failedBlocks.map { b ->
                            if (b == "自选报价") "$b（${state.watchlist.size} 只）" else b
                        },
                        totalBlocks = 3,
                        lastOkLabel = com.ceres.ui.component.bandClockLabel(at),
                        onRetryAll = manualRefresh,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    // ui-size-ok: 聚合带与指数条之间的 6dp 间距（与标题栏其它 6dp 同档）
                    Spacer(Modifier.height(6.dp))
                }
            }

            // 两处都失败时只报一次：指数条与列表用的是同一个数据源，同一条原因打印两遍
            // 看着像两个独立故障（`fail-watchlist` 样张就是这样），交给列表那句报。
            // 失败时**只留错误行**：原来要求 `quotesErr == null` 才报，两个腿都挂时这条不报、

            // 注意：这条只管"指数条自己空 + 自己错"，同一原因在列表那边不再重复渲染（见下面 failed 分支）。
            if (indices.isEmpty() && indicesErr != null) {
                // B-079：重试统一到顶部聚合带，块内只留轻标记（原来这里和批量报价各一个横幅、

                com.ceres.ui.component.BlockFailedMark(
                    indicesErr,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            } else {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(indices, key = { it.secid }) { q ->
                        IndexTile(
                            quote = q,
                            onClick = { state.openSecurity(q.secid, q.name, indexPairs(indices)) },
                            spark = indexSparks[q.secid]?.values,
                            sparkXs = indexSparks[q.secid]?.xs,
                        )
                    }
                }
            }

            breadth?.let { b ->
                // 整卡可点：情绪后面一定有细节（榜单、板块），点进行情页
                val src = remember { MutableInteractionSource() }
                OsCard(
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .pressScale(src)
                        .clickable(interactionSource = src, indication = null) { state.tab(Route.Market) },
                    padding = 0.dp,
                ) {

                    // 压缩三处：外上下的 12→8dp、内 14→11dp、数字行 20sp→18sp + 行间距 8→5dp，
                    // 总高约 100dp → 73dp。信息一个没删（涨/跌/涨停/情绪/两市成交/五段条都还在）。
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("市场温度", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.weight(1f))
                            Text(
                                if (b.totalAmount > 0) "两市成交 ${formatAmount(b.totalAmount)}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(5.dp))
                        // 一根有效报价都没有（盘前 TDX 全 0、或两条腿都只给了空壳）：整行写「—」，
                        // 不写 0 —— 0 是"今天没有一只股票涨"，那是造事实。1.9.22 之前这里在 09:03

                        val breadthEmpty = b.up + b.down + b.flat == 0
                        // 「—」不染涨跌色（lead 2026-11-26 规则③）：红/绿破折号会被读成"0 家"甚至"在涨"。
                        val dashInk = MaterialTheme.colorScheme.onSurfaceVariant
                        Row(verticalAlignment = Alignment.Bottom) {
                            // A-034：这一行原来是「涨 → 跌」，而**紧贴下面的五段条**是「跌 … 涨」，

                            // 统一成「跌 → 涨」，与行情页涨跌家数与自选温度条同一方向。
                            NumText(
                                if (breadthEmpty) "—" else "${b.down}",
                                if (breadthEmpty) dashInk else pal.down,
                                18.sp, FontWeight.Bold,
                                align = androidx.compose.ui.text.style.TextAlign.Start,
                            )
                            Text(" 跌", style = MaterialTheme.typography.labelSmall, color = pal.down)
                            Spacer(Modifier.width(12.dp))
                            NumText(
                                if (breadthEmpty) "—" else "${b.up}",
                                if (breadthEmpty) dashInk else pal.up,
                                18.sp, FontWeight.Bold,
                                align = androidx.compose.ui.text.style.TextAlign.Start,
                            )
                            Text(" 涨", style = MaterialTheme.typography.labelSmall, color = pal.up)
                            Spacer(Modifier.width(12.dp))
                            // 未知（-1）写「—」，理由同行情页 BreadthCell
                            NumText(
                                if (b.limitUpKnown) "${b.limitUp}" else "—",
                                if (b.limitUpKnown) pal.limitUp else dashInk, 14.sp, FontWeight.SemiBold,
                                align = androidx.compose.ui.text.style.TextAlign.Start,
                            )
                            Text(" 涨停", style = MaterialTheme.typography.labelSmall, color = pal.limitUp)
                            Spacer(Modifier.weight(1f))
                            Text(
                                when {
                                    breadthEmpty -> "暂无涨跌家数"
                                    b.up > b.down -> "情绪偏多"
                                    // r3m-06：涨家数 == 跌家数（如 1500 涨 1500 跌）原来落进 else，
                                    // 被写成「情绪偏空」——而同一张卡的五段条里明明白白画着「平」那一段。
                                    // 持平就是持平：既不是偏多也不是偏空。
                                    b.up < b.down -> "情绪偏空"
                                    else -> "涨跌持平"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    breadthEmpty -> MaterialTheme.colorScheme.onSurfaceVariant
                                    b.up > b.down -> pal.up
                                    b.up < b.down -> pal.down
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        Spacer(Modifier.height(5.dp))
                        HeatDistribution(
                            buckets = listOf(
                                "跌停" to b.limitDown, "跌" to b.down, "平" to b.flat,
                                "涨" to b.up, "涨停" to b.limitUp,
                            ),
                            colors = listOf(
                                pal.limitDown, pal.down.copy(alpha = 0.55f), pal.flat.copy(alpha = 0.45f),
                                pal.up.copy(alpha = 0.55f), pal.limitUp,
                            ),
                            modifier = Modifier.fillMaxWidth().height(5.dp),
                            corner = 3f,
                        )
                    }
                }
            }

            // 二级分类页签（全部 / 自定义分类 / 新建），比过滤档位高一层
            Spacer(Modifier.height(2.dp))
            WatchlistCategoryBar(state)
            Spacer(Modifier.height(8.dp))

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SegmentedRow(
                    options = filterOptions,
                    selected = filter,
                    label = { it.label },
                    onSelect = { filter = it },
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))

                // 与设置里的「默认排序」同一个键 sortMode，这里改完立刻落盘 —— 两处不会打架。
                SortMenu(sortMode = sortMode, onPick = { DisplayPrefs.sortMode = it; DisplayPrefs.save() })
            }

            // ---- 手动拖拽排序（1.9.6）----
            // 语义：只有「手动」档 + 选中了具体分类（`category != null`）时才允许拖。
            // 「全部」是跨分类合并视图，顺序由各分类决定，在那里拖会变成"这只票跨组漂移"，

            val manualMode = sortMode == "MANUAL"
            val canDrag = manualMode && state.category != null && shown.size > 1
            // listState / scrollFrozen 提到 `shown` 之前了（那里要拿它冻数据），这里不再重复声明
            // 拖起的那一行（在 `shown` 里的下标）与它相对手指的位移。
            // 预览钩子：`previewDragIndex` 直接落成抬起态（离屏渲染点不出长按），真机恒为 null。
            var dragFrom by remember { mutableIntStateOf(previewDragIndex ?: -1) }
            // 预览时行高还没量到，直接用自选行的典型高度（62dp），否则 `dragTo` 恒等于 `dragFrom`
            var dragRowH by remember {
                mutableFloatStateOf(if (previewDragIndex != null) 62f * 2.75f else 0f)
            }
            var dragDy by remember {
                // 预览时行高还没量到，先用自选行的典型高度（62dp）折算位移
                val fallback = 62f * 2.75f
                mutableFloatStateOf(-previewDragShift * fallback)
            }
            var autoSpeed by remember { mutableFloatStateOf(0f) }

            // 落点：按位移除以行高四舍五入。行高在拖起时量一次（自选行结构一致，
            // 逐帧重算反而会让换位点抖动）。
            // 空列表时 `shown.lastIndex == -1`，直接 coerceIn(0, -1) 会抛 IllegalArgumentException
            // （实测崩过：预览注入 dragIndex 而远端数据还没回来）
            val dragTo = if (dragFrom < 0 || dragRowH <= 0f || shown.size < 2) dragFrom
            else (dragFrom + (dragDy / dragRowH).roundToInt()).coerceIn(0, shown.lastIndex)

            // 拖到上下边缘自动滚动：按距离给速度，滚动多少就从 dragDy 里扣掉多少，
            // 这样"行跟着手指走"这条直觉在列表滚动时依然成立（否则一滚行就飞走了）。
            LaunchedEffect(dragFrom, autoSpeed) {
                if (dragFrom < 0 || autoSpeed == 0f) return@LaunchedEffect
                while (dragFrom >= 0 && autoSpeed != 0f) {
                    val consumed = listState.scrollBy(autoSpeed)
                    if (consumed == 0f) break
                    dragDy -= consumed
                    withFrameNanos { }
                }
            }


            // 「下拉或稍等刷新」，以前根本没有下拉手势（`WatchlistScreen.kt:178/499` 的注释自陈）。
            // 这里挂上真手势；`onRefresh` 复用**同一个**强制刷新出口 `manualRefresh`（refreshPage +
            // manualRefresh + 作废后 bump tick），不新造第二条刷新路径。
            PullRefreshHost(
                isRefreshing = refreshing,
                onRefresh = manualRefresh,
                previewDragPx = previewPullPx,
                modifier = Modifier.fillMaxSize(),
            ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(top = 6.dp, bottom = if (DisplayPrefs.manualRefresh == "FAB") 168.dp else 96.dp),
            ) {
                // 「外盘」档是另一条数据线与另一种行：分组标题 + 合约行（名称/交易所小标/价格/单位/涨跌幅）。
                // 与下面的 Quote 行互斥，用 if/else 而不是混排，避免「一半有涨跌幅一半空白」。
                if (showGlobal) {
                    futuresGroups.forEachIndexed { gi, (exchange, rows) ->
                        item(key = "ghead-$exchange") {
                            FuturesGroupHeader(exchange, rows.size, first = gi == 0)
                        }
                        items(rows, key = { (q, _) -> "gf-" + q.symbol }) { pair ->
                            // 暂不可点：外盘合约没有个股详情页能用的 secid（`repo.detail()` 走东财/腾讯，
                            // 新浪 hf_* 没有对应接口），点了进去只会是一张空页 —— 宁可不给点击，

                            FuturesRow(quote = pair.first, contract = pair.second)
                        }
                    }
                    if (futuresGroups.isEmpty()) {
                        item {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                // 失败态不能静默空列表：原因交给 ProblemRow 归类（网络/限流/源没这项），
                                // 归类成功时不再额外压一句「取不到」—— 那句话把三种原因又说成一种。
                                if (futuresErr != null) {
                                    LoadErrorRow(futuresErr, onRetry = manualRefresh)
                                    Spacer(Modifier.height(12.dp))
                                } else {
                                    Text(
                                        "暂无外盘行情",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                }
                                Text(
                                    "外盘合约来自新浪财经（GC 纽约黄金、CL 纽约原油…）；休市时价格沿用上一结算价",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                )
                            }
                        }
                    }
                } else {
                // 6.1 contentType：同一类行才能跨票复用槽位（我们之前全项目 0 处 contentType，
                // LazyColumn 于是把"指数行"和"个股行"当成不同槽位，滚动时反复重建）。
                // 判据与下面 `asIndexRow` **同源**（`indexSecids` / 期货整页走指数行），不写第二套。
                fun rowTypeOf(q: Quote): String = when {
                    q.secid in indexSecids -> "index"
                    mode == MarketMode.FUT -> "futures"
                    else -> "quote"
                }
                items(
                    count = batch.rows.size,
                    key = { i -> batch.rows[i].secid },
                    contentType = { i ->
                        when (val r = batch.rows[i]) {
                            is WatchRow.Present -> rowTypeOf(r.quote)
                            is WatchRow.Absent -> "absent"
                        }
                    },
                ) { i ->
                    // 取不到的票：标题用数据层补的真名（`title` 永不回 secid），副行给人话原因。
                    val row = batch.rows[i]
                    if (row is WatchRow.Absent) {
                        // 早退，所以这一行**拿不到下面那套长按拖动 pointerInput** —— 缺失票不参与长按拖动


                        val sid = row.missing.secid
                        SwipeToDeleteBox(
                            key = sid,
                            open = swipedSecid == sid,
                            onOpen = { swipedSecid = sid },
                            onClose = { if (swipedSecid == sid) swipedSecid = null },
                            onDelete = {
                                swipedSecid = null
                                state.removeWatch(sid)
                                state.say("已从自选删除「${row.missing.title}」")
                            },
                            modifier = Modifier.fadeSlideIn(
                                i,
                                enabled = DisplayPrefs.motionLevel != "REDUCED" && !scrollFrozen,
                            ),
                        ) { swipeMod ->
                            Box(swipeMod.clickable(enabled = sid.isNotBlank()) {
                                state.openSecurity(sid, row.missing.title)
                            }) { MissingQuoteRow(row.missing) }
                        }
                        return@items
                    }
                    val q = (row as WatchRow.Present).quote
                    // 行内容被组合的次数（探针读它：滚动期这个数不涨 = 没有每帧重组）
                    com.ceres.ui.perf.ScrollFreeze.countRow()

                    // `dragTo` 是每帧按 `dragDy * 行高` 重算的**普通值**，而下面的 `pointerInput`
                    // 只在 keys（canDrag/manualMode/i/secid/shown.size）变化时才重建协程 ——
                    // 拖动过程中这几个 key 一个都不变，于是 `onDragEnd` 里读到的 `dragTo` 是
                    // **拖起之前**那份闭包，值恒为 -1（dragFrom 也是 -1），`to >= 0` 永远不成立，
                    // 视觉上抬起了、让位了，一松手却什么都没落盘。
                    // 修法：用一个每次重组都会刷新的 State 托住它，回调里读 `.value`。
                    val dragToNow = rememberUpdatedState(dragTo)
                    // 拖动中的视觉三件套：被拖的行浮起（阴影+轻放大+抬起层），
                    // 中间的行走位让出空间（按行高整体平移），松手后 `state.moveWatch` 一次落位。
                    // 只改 `graphicsLayer`，不重组行内容 —— 这是"长按不抖"的关键：
                    // 行的 `key` 始终是 secid，`itemsIndexed` 的顺序直到松手都不变。
                    val lifted = i == dragFrom
                    val shiftPx = when {
                        dragFrom < 0 || lifted -> 0f
                        dragTo > dragFrom && i in (dragFrom + 1)..dragTo -> -dragRowH
                        dragTo < dragFrom && i in dragTo until dragFrom -> dragRowH
                        else -> 0f
                    }
                    // 行与分隔线必须同一个 Column 一起入场，否则线先出现、行后出现，露出缝。

                    // （SwipeToDeleteBox 传下来的 swipeMod）；长按拖动仍是内层 pointerInput，
                    // 两者各管一个方向/触发条件（横向过 slop 才消费，纵向滚动照旧交给列表）。
                    SwipeToDeleteBox(
                        key = q.secid,
                        open = swipedSecid == q.secid,
                        onOpen = { swipedSecid = q.secid },
                        onClose = { if (swipedSecid == q.secid) swipedSecid = null },
                        onDelete = {
                            swipedSecid = null
                            state.removeWatch(q.secid)
                            state.say("已从自选删除「${q.name}」")
                        },
                        modifier = Modifier
                            // 拖动期间关掉入场动画：fadeSlideIn 每帧改 alpha 会和抬起态打架
                            // 6.2 入场动画与滚动冻结相与：`fadeSlideIn` 是每行一个 Animatable，
                            // 滚动时它还在跑（每帧改 alpha = 每帧重组+重绘），纯浪费。
                            .fadeSlideIn(i, enabled = DisplayPrefs.motionLevel != "REDUCED" && dragFrom < 0 && !scrollFrozen)
                            .zIndex(if (lifted) 1f else 0f),
                    ) { swipeMod ->
                    // R10R-02（2026-12-22 性能实测）：这个 `graphicsLayer` 以前是**每行常挂**——
                    // 没在拖动时它也建一层 RenderNode，一屏 10 行就是 10 个行级图层、滚动时每帧都要提交变换。

                    // `SwipeToDeleteBox`）UI 线程 p50 = 32.1ms；自选页（多这两层）= 62.5–70.7ms。
                    // 现在只在**拖动进行中**才挂（`dragFrom >= 0`）：`shiftPx` 只在拖动期非 0，
                    // 抬起态的缩放/阴影本来就 `lifted` 才生效 ⇒ 静止与滚动期 **0 个行级图层**。
                    val rowDragLayer = rowNeedsDragLayer(dragFrom)
                    Column(
                        swipeMod
                            .then(
                                if (rowDragLayer) {
                                    Modifier.graphicsLayer {
                                        translationY = if (lifted) dragDy else shiftPx
                                        if (lifted) {
                                            scaleX = 1.015f
                                            scaleY = 1.015f
                                            // 深色主题里阴影几乎看不见，所以抬起态再补一圈强调色描边，
                                            // 两套主题下都能一眼看出"这一行被拿起来了"
                                            shadowElevation = 12.dp.toPx()
                                            shape = OsShapes.chip
                                            clip = false
                                        }
                                    }
                                } else {
                                    Modifier
                                },
                            )
                            .background(
                                if (lifted) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
                            )
                            .then(
                                if (lifted) {
                                    Modifier.border(1.dp, pal.accent.copy(alpha = 0.45f), OsShapes.chip)
                                } else {
                                    Modifier
                                },
                            )
                            .pointerInput(canDrag, manualMode, i, q.secid, shown.size) {
                                if (manualMode && !canDrag) {
                                    // 非「手动」档（或「全部」视图）拖不动，但要说清为什么，

                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            reorderHint =
                                                if (state.category == null) "先选一个分组，才能在组内调顺序"
                                                else "切换到「手动」才能调顺序"
                                        },
                                        onDrag = { change, _ -> change.consume() },
                                        onDragEnd = {},
                                        onDragCancel = {},
                                    )
                                } else if (canDrag) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            // 「抓住了」＝重震一下：这是拖拽开始的确认，后面跨行才是轻的 TICK
                                            com.ceres.ui.data.Haptics.heavy()
                                            dragFrom = i
                                            dragDy = 0f
                                            dragRowH = listState.layoutInfo.visibleItemsInfo
                                                .firstOrNull { it.index == i }?.size?.toFloat()
                                                ?: (62.dp.toPx())
                                            reorderHint = null
                                        },
                                        onDrag = { change, delta ->
                                            change.consume()
                                            val before = dragToNow.value
                                            dragDy += delta.y
                                            // 边缘自动滚动：只看被拖行的可视位置距上下边多远
                                            val vp = listState.layoutInfo.viewportSize.height
                                            val top = listState.layoutInfo.visibleItemsInfo
                                                .firstOrNull { it.index == dragFrom }?.offset?.toFloat()
                                            val edge = 56.dp.toPx()
                                            autoSpeed = when {
                                                top == null || vp <= 0 -> 0f
                                                top + dragDy < edge -> -6.dp.toPx()
                                                top + dragDy > vp - edge -> 6.dp.toPx()
                                                else -> 0f
                                            }
                                            // 跨过一行 = TICK（一格一格的手感）；到顶/到底再拖 = HEAVY（"到头了"）
                                            val afterDragTo = dragToNow.value
                                            if (afterDragTo != before) {
                                                if (afterDragTo == 0 || afterDragTo == shown.lastIndex) {
                                                    com.ceres.ui.data.Haptics.heavy()
                                                } else {
                                                    com.ceres.ui.data.Haptics.tick()
                                                }
                                            }
                                        },
                                        onDragEnd = {
                                            val to = dragToNow.value
                                            // 落位按 secid 而不是下标：`shown` 里某只票这一轮没行情就不会有行，
                                            // 下标会与 `watchlist` 错位（按下标移会把别的票挪走）。
                                            val moving = shown.getOrNull(dragFrom)
                                            if (to >= 0 && to != dragFrom && moving != null) {
                                                // `to > dragFrom` 时目标位置在后项之前，先把后项取出来
                                                val before = shown.getOrNull(to + if (to > dragFrom) 1 else 0)
                                                    ?.takeIf { it.secid != moving.secid }
                                                state.moveWatchTo(moving.secid, before?.secid)
                                                // 落位成功才响；放下原位（顺序没变）不震，否则"什么都没发生却震了"
                                                com.ceres.ui.data.Haptics.confirm()
                                            }
                                            dragFrom = -1
                                            dragDy = 0f
                                            autoSpeed = 0f
                                        },
                                        onDragCancel = {
                                            dragFrom = -1
                                            dragDy = 0f
                                            autoSpeed = 0f
                                        },
                                    )
                                }
                            },
                    ) {
                        // 指数走专门的行走法：QuoteRow 的副标题是「代码 · 换手 · 振幅」，
                        // 指数的换手率没有意义（审计 P2），改成「成交额 · 成交量」。
                        // 期货整页都用指数行走法：换手率/振幅对合约没有意义，而主力合约同时
                        // 又是该市场的「指数卡」，混用两种行会让 10 行里 4 行突然少一列数字。
                        val asIndexRow = q.secid in indexSecids || mode == MarketMode.FUT
                        if (asIndexRow) {
                            IndexListRow(
                                quote = q,
                                // 期货的「指数卡」就是主力合约本身，它们同时出现在自选里 ——
                                // 不给指数行走势，期货自选就会出现"4 行有曲线、4 行没有"的混排。
                                spark = batch.sparks[q.secid]?.values,
                                sparkXs = batch.sparks[q.secid]?.xs,
                                sparkStale = batch.stale[q.secid],
                                onClick = { state.openSecurity(q.secid, q.name, indexPairs(shown)) },
                            )
                        } else {
                            // QuoteRow 还没接「陈旧」形参（Common.kt 冻结期归 perf 改 CachedNumText，
                            // 两人同时动同一个签名必踩），所以在**外面**盖一个 9sp 的「旧」字：
                            // 贴走势图右上角（右侧价格列 88dp + 行内边距 16dp），不碰 QuoteRow 内部。
                            // 完整原因（末根日期）仍走 Sparkline 的无障碍文案。
                            val stale = batch.stale[q.secid]
                            Box {
                                QuoteRow(
                                    quote = q,
                                    originalQuote = row.original,
                                    spark = batch.sparks[q.secid]?.values,
                                    sparkXs = batch.sparks[q.secid]?.xs,
                                    onClick = { state.openSecurity(q.secid, q.name, indexPairs(shown)) },
                                )
                                if (stale != null) {
                                    Text(
                                        "旧",
                                        style = MaterialTheme.typography.labelSmall
                                            .copy(fontSize = 9.sp, lineHeight = 10.sp),
                                        color = quoteTone(q, Pal.current)
                                            .copy(alpha = 0.7f),
                                        // 178dp ≈ 行内边距 16 + 价格列 88 + 右侧「上次 HH:mm」列 + 走势槽尾部留白，
                                        // 实测这一档正好落在走势槽右上角（112dp 会压住「144.967」的末位数字）。
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(top = 2.dp, end = 178.dp),
                                    )
                                }
                            }
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 16.dp),
                            thickness = 0.6.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                        )
                    }
                    }
                }
                }
                // 筛选后一只都没有（比如切到「指数」但自选里没有指数）要说清楚，

                // 「外盘」档的空态/失败态在上面那个 if (showGlobal) 分支里已经给过了，
                // 这里只看 A 股/港美/国内期货那套 Quote 行。
                if (!showGlobal && shown.isEmpty()) {
                    item {
                        // A-042：空态原来钉在列表顶部、下面一大片空黑。占住半屏高度并垂直居中，
                        // 让"这一屏是空的"落在视线中心，而不是让人以为下面还有内容没加载。
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .fillParentMaxHeight(0.6f)
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            // 有自选但一只都没取到 → 原因交给 ProblemRow 归类（网络/限流/源没这项/确实为空），

                            // 失败但手里有缓存：**明写「以下为 X 分钟前缓存」**，不假装是实时
                            if (quotesErr != null && quotes.isNotEmpty()) {
                                val at = quotes.maxOfOrNull { it.quoteAt } ?: 0L
                                val mins = if (at > 0) {
                                    ((com.ceres.data.clock.MarketClock.now().epochMillis - at) / 60_000L)
                                        .coerceAtLeast(0L)
                                } else -1L
                                Text(
                                    if (mins >= 0) "刷新失败，以下是 $mins 分钟前的缓存 · ${quotesErr.take(40)}"
                                    else "刷新失败，以下是缓存行情 · ${quotesErr.take(40)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = pal.accent,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                                )
                            }
                            val failed = quotes.isEmpty() && quotesErr != null
                            if (failed) {
                                com.ceres.ui.component.BlockFailedMark(quotesErr!!)
                                Spacer(Modifier.height(10.dp))
                                // B-078：失败时原来整段列表消失，只剩一条错误 —— 头部的「共 24 只」还在，

                                // 名字与报价都要靠这一轮请求，所以不能假装有行；但**身份**是本地就有的（secid），

                                val missed = state.watchlist.take(24)
                                if (missed.isNotEmpty()) {
                                    Text(
                                        "这一轮没取到行情的 ${state.watchlist.size} 只（自选本身没丢）：",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        missed.joinToString(" · ") { it.substringAfter('.', it) } +
                                            if (state.watchlist.size > missed.size) " …" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                        lineHeight = 17.sp,
                                    )
                                    Spacer(Modifier.height(10.dp))
                                }
                            }
                            if (!failed) {
                                // 空态必须分清**三种空**（2026-12-16 夜间排查 a1）：自选里根本没有票 /
                                // 有票但这轮没取到数 / 有票也有数、只是被筛选档筛空了。此前一律写

                                Text(
                                    when {
                                        state.watchlist.isEmpty() -> "自选里还没有股票（共 0 只，暂无数据可取）"
                                        quotes.isEmpty() -> "自选共 ${state.watchlist.size} 只，这一轮还没取到行情"
                                        else -> "当前筛选下没有股票（自选 ${state.watchlist.size} 只，已取到 ${quotes.size} 只）"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(6.dp))
                            }
                            Text(
                                when {
                                    failed -> "上面的原因来自数据源；页面会按刷新间隔自动重试，也可以点「重试」立刻再拉"
                                    quotes.isEmpty() -> "下拉或稍等刷新，也可以先在行情页添加自选"
                                    else -> "换一个筛选档，或在下方添加自选"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                        }
                    }
                }
                // 新建 lives as a ghost row at the tail (NeriPlayer has no FAB either, and a FAB
                // covered the last row's price)
                // 外盘档不显示它：那里列的是新浪的固定合约表，加不了自选（加了也没有 secid 可查）。
                if (!showGlobal) {
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { state.push(Route.Search) }
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Add,
                            contentDescription = null,
                            tint = pal.accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "添加自选",
                            style = MaterialTheme.typography.bodyMedium,
                            color = pal.accent,
                        )
                    }
                }
                }
            }
            }
        }

        // 排序提示（1.9.6）：非「手动」档长按、或「全部」视图里长按时给一句话，
        // 1.6s 自动消失。不弹 Toast/Dialog —— 长按本来就只是"试一下"，不该打断。
        reorderHint?.let { text ->
            Text(
                text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (DisplayPrefs.manualRefresh == "FAB") 150.dp else 104.dp)
                    .clip(OsShapes.card)
                    .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        // 手动刷新按钮的第三档：右下角浮起（设置 → 刷新与网络 → 手动刷新按钮位置 = FAB）。
        // 列表底部已经预留 168dp contentPadding，所以它不会压住最后一行价格（1.5.0 那个坑）。
        // 放在 Box 里而不是 Column 里，横/竖屏、平板居中列都贴同一角落。
        if (DisplayPrefs.manualRefresh == "FAB") {
            // 宽度跟着内容列（`OsMetrics.contentMaxWidth`），不是整个窗口：
            // 横屏/平板下内容列居中、两侧是留白，FAB 若贴窗口右下角就会孤零零掉在屏幕角落，

            // 这层 Box 只做对齐、不吃点击（没有 clickable），加 `clearAndSetSemantics` 也没必要。
            Box(
                Modifier
                    .fillMaxSize()
                    .widthIn(max = OsMetrics.contentMaxWidth),
                contentAlignment = Alignment.BottomEnd,
            ) {
            FloatingActionButton(
                onClick = manualRefresh,
                modifier = Modifier
                    .padding(end = 16.dp, bottom = 88.dp)   // 88 = 底栏 64 + 12 边距 + 12 呼吸
                    .size(48.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新行情")
            }
            }
        }
    }
}

/** 个股页左右滑动的同组列表：(secid, name)，顺序与界面一致。 */
private fun indexPairs(list: List<com.ceres.data.Quote>) = list.map { it.secid to it.name }

/**
 * 「刚刚更新 / 12:03:41 更新 / 本地快照」—— 行情新鲜度文案。
 *
 * 格式化器提到文件级复用：这条文案每轮刷新都会被调用，而 `SimpleDateFormat` 的构造要初始化
 * 一张 `Calendar`/`NumberFormat` 表，是 buildsmith 静态巡检点名的 P2（每行一次不贵，但没必要）。
 * 只在主线程（组合期）调用，没有线程安全问题。
 */
private val FRESHNESS_FMT = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)



@Composable
private fun FuturesGroupHeader(exchange: String, count: Int, first: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = if (first) 4.dp else 14.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            exchange,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "$count 个合约",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        )
    }
}

/**
 * 外盘合约行：名称 + 交易所小标 + 价格（带报价单位）+ 涨跌幅（相对昨结算）。
 *
 * 两个硬约束：
 * 1. **成交/持仓一律显示 `—`**：新浪 `hf_*` 不给外盘的量额，写 0 会被当成"零成交"（审计点名）。
 * 2. **涨跌幅的基准是「昨结算」不是「昨收」**：期货按结算价结算，用昨收算出来的涨跌幅和交易所
 *    公布的对不上。`FuturesQuote.pct` 已经是按 `prevSettle` 算好的，这里不再自己减。
 *
 * 单位/币种来自 `GlobalFuturesSource.Contract`（静态合约规格），不在 UI 里写死——
 * `currency == "USX"` 表示价格字段本身就是美分，只标清楚，不再 /100。
 */
@Composable
private fun FuturesRow(quote: FuturesQuote, contract: GlobalFuturesSource.Contract) {
    val pal = Pal.current
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    val tone = when {
        quote.pct > 0 -> pal.up
        quote.pct < 0 -> pal.down
        else -> pal.flat
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    quote.name.ifEmpty { contract.name },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(6.dp))
                Tag(contract.exchange, pal.accent)
            }
            Spacer(Modifier.height(1.dp))
            // 量/持仓给「—」而不是 0：源不给这两个数（见 GlobalFutures.kt 顶部关于 volume=0 的说明）
            Text(
                "成交量 — · 持仓 —",
                style = MaterialTheme.typography.labelSmall,
                color = meta.copy(alpha = 0.8f),
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Row(verticalAlignment = Alignment.Bottom) {
                NumText(
                    text = futuresPrice(quote.price, contract.tick),
                    color = tone,
                    size = 15.sp,
                    weight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    contract.unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = meta.copy(alpha = 0.85f),
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
            // PctText 自带涨跌配色（按 pct 正负），不再传色。
            // FuturesQuote 用「昨结算」当参照；上一交易日没有结算价时它的 pct 也是 0.0，
            // 直接画就成了「0.00%」（说"平盘"，其实是算不出来）→ 显「—」。
            PctText(
                quote.pct,
                rawText = if (quote.prevSettle <= 0) "—" else null,
            )
        }
    }
}

/**
 * 外盘价格小数位按「最小变动价位」定：tick=0.1 → 2 位、tick=0.005 → 3 位。
 * 统一 2 位会把 ES（6960.562）压成 6960.56、把 GC（3535.39）露出多余位数。
 */
private fun futuresPrice(price: Double, tick: Double): String {
    if (price <= 0.0) return "—"
    val digits = when {
        tick >= 1.0 -> 0
        tick >= 0.1 -> 2
        tick >= 0.01 -> 2
        else -> 3
    }
    return String.format("%.${digits}f", price)
}

/**
 * 自选列表里的「指数」行。
 *
 * 指数没有换手率，成交额/成交量才是能看的东西，所以不复用 `QuoteRow`（它的副标题是
 * 「代码 · 换手 · 振幅」，指数会显示出一个无意义的换手率，审计 P2 点名）。
 * 其余列（价格、涨跌幅、右对齐宽度）与 `QuoteRow` 保持一致，混排时基线不跳。
 */
@Composable
private fun IndexListRow(
    quote: Quote,
    spark: List<Double>? = null,
    sparkXs: List<Float>? = null,
    sparkStale: String? = null,
    onClick: () -> Unit,
) {
    com.ceres.ui.perf.ScrollFreeze.countRow()
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .probeLayout()
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    // 显示名走统一出口（R11）：先归档（昨天见过的「贵州茅台」）后源名，
                    // 拿不到更全的名字就原样显示「XD贵州茅」，不编、不去前缀造半截名。
                    com.ceres.ui.data.NameArchive.resolve(quote.secid, quote.name) ?: quote.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 1.dp),
            ) {
                // 成交额缺失时用 量×价 兜底，**只在"量确实是手"的标的上**成立。
                // 早先不分单位一律 ×100：期货（手数×100 就是假数）、港美（股）都会多算/少算 100 倍（R4 C-06）。
                val amt = when {
                    quote.amount > 0 -> quote.amount
                    quote.volume > 0 && quote.price > 0 &&
                        quote.volumeUnit == com.ceres.data.VolumeUnit.HANDS ->
                        quote.volume * 100.0 * quote.price
                    else -> 0.0
                }
                val lots = if (quote.volume > 0) quote.volume else if (amt > 0 && quote.price > 0) amt / (quote.price * 100.0) else 0.0
                // A-029（360dp×125%）：原来是「成交额 …」+「 · 」+「成交量 …」三段定宽文字硬排，
                // 窄屏/大字号时右段被整段切掉（样张 audit-a/360c-125/watchlist.png 里只剩「万」）。
                // 改成一条单行文本，由 NumCell 按实际宽度降字号，不再让成交量那半截被裁成碎片。
                NumCell(
                    text = "成交额 " + if (amt > 0) formatAmount(amt) else "—",
                    modifier = Modifier.fillMaxWidth(),
                    color = meta.copy(alpha = 0.85f),
                    weight = FontWeight.Normal,
                    maxSp = 11f,
                    minSp = 9f,
                    ellipsize = true,
                )
            }
        }
        // 曲线槽**恒定占位**（和 `QuoteRow` 同一口径）：数据没到时画虚线占位，而不是整槽消失。
        // 之前是「没取到就整槽不占位」，结果体现在三件事上：

        //   2) 曲线到货那一刻行的左半边宽度突变，价格列横向跳一次；

        // 三档源都拿不到时画虚线（`Sparkline` 对空序列画虚线）。两种"空"要分清：
        // 「暂无走势」= 真的没取到；「走势数据陈旧（末根 …）」= 取到了但末根超过 30 个自然日，
        // 自选里画出来会被读成当日走势（转债 `1.113050` 的日线停在 2025-07-14）。
        if (DisplayPrefs.showSparkline) {
            val pal = Pal.current
            val c = quoteTone(quote, pal)
            // 「数据陈旧」与「没数据」在静态图上都是虚线，必须给看得见的区别：
            // 陈旧时在角落压一个 9sp 的「旧」字（颜色沿用涨跌色，透明度退到 0.7），
            // 完整原因走无障碍文案（读屏会念「走势数据陈旧（末根 2025-07-14）」）。
            Box(contentAlignment = Alignment.Center) {
                Sparkline(
                    values = spark.orEmpty(),
                    lineColor = c,
                    fillColor = Color.Transparent,
                    modifier = Modifier
                        .width(58.dp)
                        // ui-size-ok: 自选行 sparkline 的固定高度（58×28 与行高同一档，改它要动整行布局）
                        .height(28.dp)
                        .padding(end = 8.dp),
                    positions = sparkXs,
                    emptyNote = if (sparkStale != null) "走势数据陈旧（末根 $sparkStale）" else "暂无走势",
                )
                if (sparkStale != null) {
                    Text(
                        "旧",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, lineHeight = 10.sp),
                        color = c.copy(alpha = 0.7f),
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 1.dp, end = 5.dp),
                    )
                }
            }
        }
        // 与 QuoteRow 一致的右侧 88dp 价格列，保证混排时数字对齐
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(88.dp)) {
            // 磁盘骨架行：价格/涨跌压到 70% 不透明度（与 QuoteRow 同一口径，不用红绿，
            // 免得和涨跌色撞车），刷新到实时后自动恢复实色
            val staleAlpha = if (quote.stale) 0.7f else 1f
            // 88dp 定宽 + End 对齐 → 走 NumText 的段落缓存路径（省 35% 文字排版，像素 0 差异）
            PriceText(quote, 16.sp, modifier = Modifier.alpha(staleAlpha), columnWidth = 88.dp)
            // ui-size-ok: 价格与涨跌之间的 1dp 光学间距（不是可配置尺寸）
            Spacer(Modifier.height(1.dp))
            PctText(
                quote.pct,
                12.sp,
                modifier = Modifier.alpha(staleAlpha),
                rawText = quotePctRawText(quote),
                // 同价的 88dp 列，也走段落缓存（涨跌幅和价格在同一列宽里对齐）
                columnWidth = 88.dp,
            )
        }

        // 再挂一句时间会把 24 行的列表挤得满，而"这份数据什么时候更新的"标题栏已经写了
        // （「共 24 只 · 12:10:48 更新」）。陈旧仍然看得出来——整行压暗 70%，另有标题栏提示。
    }
}

// sparkline 的预算/并发常量已统一到 SparkFeed.kt（SPARK_FETCH_BUDGET 等）。



@Immutable
private sealed interface WatchRow {
    val secid: String
    data class Present(val quote: Quote, val original: Quote = quote) : WatchRow {
        override val secid: String get() = quote.secid
    }
    data class Absent(val missing: MissingQuote) : WatchRow {
        override val secid: String get() = missing.secid
    }
}

@Immutable
private class RowBatch(
    val rows: List<WatchRow>,
    val sparks: Map<String, SparkSeries>,
    /** secid → 陈旧曲线的末根日期：自选里降级成占位虚线，并把原因写进无障碍文案。 */
    val stale: Map<String, String>,
)

// SparkSeries / sparkSeriesOf / sparkSeriesDetail / sparkStaleLabel 已统一到 SparkFeed.kt。




@Composable
private fun SortMenu(sortMode: String, onPick: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val current = SORT_OPTIONS.firstOrNull { it.first == sortMode } ?: SORT_OPTIONS.first()
    Box {
        Row(
            Modifier
                .clip(RoundedCornerShape(9.dp))
                .background(cs.surfaceContainerHighest)
                .clickable { open = true }
                .padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.SwapVert, contentDescription = "排序", modifier = Modifier.size(14.dp), tint = cs.onSurfaceVariant)
            Spacer(Modifier.width(3.dp))
            Text(current.second, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant, maxLines = 1)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SORT_OPTIONS.forEach { (key, label) ->
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (key == sortMode) cs.primary else cs.onSurface,
                        )
                    },
                    onClick = { open = false; onPick(key) },
                )
            }
        }
    }
}

/** 排序档位：(键, 文案)。键与 DisplayPrefs.sortMode / 设置页「默认排序」共用。 */
private val SORT_OPTIONS = listOf(
    "PCT" to "涨幅",
    "PCT_ASC" to "跌幅",
    "AMOUNT" to "成交额",
    "MANUAL" to "手动",
)


@Composable
private fun MissingPill(rows: List<MissingQuote>) {
    var open by remember { mutableStateOf(false) }
    val groups = remember(rows) { rows.groupingBy { it.reason }.eachCount().toList().sortedByDescending { it.second } }
    Box {
        OsChip(
            text = "${rows.size} 只缺失",
            selected = false,
            onClick = { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            groups.forEach { (reason, n) ->
                DropdownMenuItem(
                    text = { Text("$reason · $n 只", style = MaterialTheme.typography.bodySmall) },
                    onClick = { open = false },
                )
            }
        }
    }
}

/** 左滑后露出的「删除」按钮宽度（dp）。 */
internal const val WATCH_SWIPE_ACTION_DP = 84f

/**
 * 左滑松开后「保持展开」的判据：位移越过按钮宽度一半。
 * 抽成纯函数是为了能被离线探针直接钉住（不依赖触摸事件）。
 */
internal fun swipeDeleteShouldOpen(offsetPx: Float, actionPx: Float): Boolean =
    actionPx > 0f && offsetPx <= -actionPx * 0.5f

/**
 * 行内拖拽排序的 `graphicsLayer` 要不要挂：`dragFrom >= 0` 表示"有一行正被按住"。
 *
 * 抽成**纯函数**是为了可断言的判据（探针 `PerfRenderProbe` 跑真值表，而不是 grep 源码）：
 * 拖动期整行需要 `translationY = shiftPx` 让位、被按住那行需要放大 + 阴影，都不可能在
 * 没有 `dragFrom` 时发生；反过来说 `dragFrom < 0` 时这一层只是恒等变换。
 */
internal fun rowNeedsDragLayer(dragFrom: Int): Boolean = dragFrom >= 0


@Composable
private fun SwipeToDeleteBox(
    key: String,
    open: Boolean,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val actionPx = with(LocalDensity.current) { WATCH_SWIPE_ACTION_DP.dp.toPx() }
    val swipeX = remember(key) { Animatable(if (open) -actionPx else 0f) }
    val scope = rememberCoroutineScope()
    val target = if (open) -actionPx else 0f
    LaunchedEffect(open) {
        if (swipeX.value != target) swipeX.animateTo(target, tween(160))
    }
    Box(modifier.fillMaxWidth()) {
        if (swipeX.value < -0.5f) {
            Row(Modifier.matchParentSize(), horizontalArrangement = Arrangement.End) {
                // 底色/圆角交给 Surface（骨架组件），不在 screen 里裸 .background(（arch-check ④）
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .width(WATCH_SWIPE_ACTION_DP.dp)
                        .fillMaxHeight()
                        .clickable {
                            com.ceres.ui.data.Haptics.confirm()
                            onDelete()
                        },
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            "删除",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        }
        content(
            Modifier
                // R10R-02b（2026-12-22 二改，评审打回后）：位移必须在**布局期**，不能只靠绘制期 transform。
                //
                // 为什么"只改绘制"是漏洞：内容列（`QuoteRow` 的 `Modifier.clickable`，`Common.kt:570`）
                // 在 Box 里声明在删除按钮 Row **之后**、z 序更高，命中区仍是整行 [0, width]。
                // 只把绘制平移过去而不动命中区，展开态点右侧「删除」区会**先命中内容行的 clickable**
                // → 跳个股页而不是删除（上面那层"点内容 = 收起"的透明 clickable 又按 end=84dp 扣掉了删除区，
                // 拦不住这一下）。旧 `graphicsLayer.translationX` 是把命中区一起移走的，所以旧版没这个 bug。
                //
                // `Modifier.offset { }`：placement-only（不建 RenderNode、不新增图层），
                // 且**命中区跟着位移走** —— 与旧 `graphicsLayer` 在"能点到哪"这件事上等价。
                // 代价：左滑/回弹的 160ms 里只有这一行多跑几帧布局（其它行不动，滚动期恒为 0 位移）。
                .offset { IntOffset(swipeX.value.roundToInt(), 0) }
                .pointerInput(key) {
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            scope.launch {
                                swipeX.snapTo((swipeX.value + dragAmount).coerceIn(-actionPx, 0f))
                            }
                        },
                        onDragEnd = {
                            val shouldOpen = swipeDeleteShouldOpen(swipeX.value, actionPx)
                            if (shouldOpen) onOpen() else onClose()
                            scope.launch { swipeX.animateTo(if (shouldOpen) -actionPx else 0f, tween(160)) }
                        },
                        onDragCancel = {
                            val shouldOpen = swipeDeleteShouldOpen(swipeX.value, actionPx)
                            if (shouldOpen) onOpen() else onClose()
                            scope.launch { swipeX.animateTo(if (shouldOpen) -actionPx else 0f, tween(160)) }
                        },
                    )
                },
        )
        if (open) {
            // 展开时点内容 = 收起（不让这一下穿透到行的 clickable 跳去个股页）。
            // **必须扣掉右侧的删除按钮宽度**：叠加层原来盖满整行，连「删除」按钮也一起盖住，
            // 真机上点删除变成"收起"（2026-12-21 实测踩到）。
            Box(
                Modifier.matchParentSize()
                    .padding(end = WATCH_SWIPE_ACTION_DP.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onClose() },
            )
        }
    }
}


@Composable
internal fun MissingQuoteRow(missing: MissingQuote) {
    val security = com.ceres.ui.component.observeSecurity(missing.secid, null)
    val reference = security?.referencePrice(missing.secid, null)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                missing.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 副行只在**标题是真名**时带代码：标题已经回退成代码时再写一遍

                val hasRealName = missing.name?.isNotBlank() == true
                val code = missing.code?.takeIf { it.isNotBlank() }
                Text(
                    buildString {
                        if (hasRealName && code != null) append(code).append(" · ")
                        append(security?.summary(null) ?: "取不到行情")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // 价格位：与 QuoteRow 的 88dp 同宽，显示 `—`（不印 0.00，那会被读成平盘/跌停）

        Column(Modifier.width(88.dp), horizontalAlignment = Alignment.End) {
            Text(
                reference?.let { com.ceres.ui.component.formatPrice(it) } ?: "—",
                style = MaterialTheme.typography.titleMedium,
                // 占位破折号也是文字：`pal.axis` 浅色 3.22:1 不达 AA（r5d-03）
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier.fillMaxWidth(),
            )
            if (reference != null) Text("参考·非实时", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
