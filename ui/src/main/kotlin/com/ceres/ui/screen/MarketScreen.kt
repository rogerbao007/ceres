package com.ceres.ui.screen

import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import com.ceres.data.perf.DayPolicy
import com.ceres.data.DataTier
import com.ceres.ui.data.rememberPageFetch
import com.ceres.ui.component.flashDirection
import com.ceres.ui.component.priceFlashBox
import com.ceres.ui.component.staleDim
import com.ceres.ui.component.formatAmount
import com.ceres.ui.chart.Sparkline
import com.ceres.ui.chart.HeatDistribution
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import com.ceres.data.units.Units
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.Quote
import com.ceres.data.RankKind
import com.ceres.data.Result
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.chart.MarketDial
import com.ceres.ui.component.SessionPill
import com.ceres.ui.component.clockText
import com.ceres.ui.component.dialLabel
import com.ceres.ui.component.zoneLabel
import com.ceres.ui.component.rememberSessionState
import com.ceres.data.clock.MarketClock
import com.ceres.ui.component.NumText
import com.ceres.ui.component.SemanticDot
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.platform.LocalDensity
import com.ceres.ui.component.NumTier
import com.ceres.ui.component.numTier
import com.ceres.ui.component.NumCell
import androidx.compose.foundation.layout.BoxWithConstraints
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.PctText
import com.ceres.ui.component.quotePctRawText
import com.ceres.ui.component.quoteTone
import com.ceres.ui.component.QuoteRow
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.component.Tag
import com.ceres.ui.component.formatPrice
import com.ceres.ui.component.rememberData
import com.ceres.ui.component.rememberLiveData
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.component.PullRefreshHost
import com.ceres.ui.marketHasCnOnly

private val rankLabels = listOf(
    RankKind.GAINERS to "涨幅榜",
    RankKind.LOSERS to "跌幅榜",
    RankKind.TURNOVER to "换手率",
    RankKind.AMOUNT to "成交额",
    RankKind.NET_INFLOW to "净流入",
)

/** 行情 — market overview, sector heat, and the ranking boards. */
@Composable
fun MarketScreen(state: AppState) {
    val pal = Pal.current
    // 手动重试：key 里拼一个 tick，点「重试」就 +1，取数逻辑因 key 变化重新跑一遍。
    // 这样不必去改 Load.kt（那是 lead 的文件），也不用给每个页面发明一套新的重试机制。
    var retryTick by remember { mutableIntStateOf(0) }
    // 手动刷新：先 force 真取一次（绕过缓存），再 bump tick（理由同自选页）
    val refreshScope = rememberCoroutineScope()
    val manualRefresh: () -> Unit = {
        refreshScope.launch {
            runCatching {
                val mode = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode)
                val ids = mode.indices.map { it.secid }

                state.repo.refreshPage(
                    com.ceres.data.PageRequest(
                        caller = com.ceres.data.Caller.MARKET,
                        market = mode,
                        secids = ids,
                        urgency = com.ceres.data.Urgency.INTERACTIVE,
                        reason = "手动刷新",
                    ),
                )
                state.repo.manualRefresh(ids)
            }
            // 先作废、后 bump：与自选页同一条纪律（见 `ui/data/Refresh.kt` 头注释）。

            retryTick++
        }
        Unit
    }

    // 少了 state 就没有 isScrollInProgress 可判，少了 contentType 就会在数据刷新时全量重建行。
    val pinned = com.ceres.ui.perf.rememberPinnedList()
    // 市场必须跟着「行情页当前市场」走：港股/美股用的是自己的时区与时段表，

    val clockMarket = com.ceres.ui.component.clockMarketOfMarketMode(DisplayPrefs.marketMode)

    // 市场能力决定"哪些整块该画"。美股/港股/期货没有板块、榜单、涨跌家数（数据源本来就不提供），
    // 以前三块都会渲染成「这个源没有数据 + 重试」，一屏三联像页面坏了；非 A 股直接不画。
    // 判据只认枚举（`MarketMode.supports`），不在 UI 里写市场名的 if。
    val marketMode = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode)
    val showBreadth = marketMode.supports(com.ceres.data.MarketFeature.BREADTH)
    val showBoards = marketMode.supports(com.ceres.data.MarketFeature.BOARDS)
    val showRank = marketMode.supports(com.ceres.data.MarketFeature.RANK)
    // 代理板块是独立能力：港美期货没有真实行业板块（`boards()` 恒 Err），但有 SPDR ETF / 等权代理。
    val showProxyBoards = marketMode.supports(com.ceres.data.MarketFeature.PROXY_BOARDS)
    val session = rememberSessionState(clockMarket)
    // 档位（LIVE/HOURLY/…）由数据层按「数据集 + 当前会话」定；这里只取会话枚举供 DataTier.of 用。
    // 页面不再自己判"是否过期"或手写"上次 HH:mm"（R0.4）。
    val clockSession = session.session
    // 与 DataTier 判龄用的"现在"保持同一来源（冻结预览时墙钟会把刚收盘的快照判成旧数据）
    val clockNowMs = com.ceres.data.clock.MarketClock.now(clockMarket).epochMillis


    // key 里带 marketMode（B7 同型）：在「我的」页切市场时本页不会重进，无 key 的话
    // 指数卡会一直用上一个市场的快照（A 股三个指数挂在港股页上）。
    val cachedIndices = remember(DisplayPrefs.marketMode) {
        state.repo.cachedQuotes(com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode).indices.map { it.secid })
    }
    // 取数一律带 error：rememberData 会把 Result.Err 吞掉，失败时页面只是一直空着，

    val (rawIndices, indicesErr) = rememberDataWithRetry("indices:$retryTick", cachedIndices, DisplayPrefs.quoteRefreshSeconds, dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES, market = clockMarket, retainKey = "market:indices:${clockMarket.name}") {
        state.repo.indices()
    }

    // 没给的组（数据源尚未实现页面级入口时是全部）回落到下面的逐项调用。
    val pageFetch = rememberPageFetch(
        repo = state.repo,
        caller = com.ceres.data.Caller.MARKET,
        market = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode),
        secids = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode).indices.map { it.secid },
        reason = "行情页首屏",
        refreshSeconds = DisplayPrefs.quoteRefreshSeconds,
        retainKey = "market:page:${clockMarket.name}",
    )
    // 港美/期货的整包把代理板块放在 `marketBoards`（A 股放 `boards`）：
    // 先取出来给下面的 `proxyBoards` 用 —— 整包已经付过这一次请求，别让它再打一遍。
    val bundleBoards = pageFetch.bundle?.marketBoards
    // 板块代理：港美/期货拿不到行业板块，只能拼代理（SPDR ETF / 代表股等权 / 同品种等权）。
    // A 股走上面的真实 `boards()`，所以这里只在"三块能力都没有"的市场里取。
    val proxyBoards = rememberLiveData(
        key = "marketBoards:${marketMode.name}:${bundleBoards != null}",
        initial = com.ceres.data.MarketBoards(),
        market = clockMarket,
        retainKey = "market:proxyBoards:${clockMarket.name}",
    ) {
        // 整包（`Caller.MARKET` → `PageBundle.marketBoards`）先给；拿不到才自己取。
        // 港美的整包 `BOARDS` 段就是代理板块（`GlobalRepository.kt:291` → `marketBoards()`），
        // 整包已经付过这一次请求了，页面再调 `repo.marketBoards()` 等于同一个数据拉两遍
        // （2026-12-04 实测：港美模式下 `bundle?.marketBoards` 全库 0 命中）。
        val fromBundle = bundleBoards
        if (fromBundle != null) {
            com.ceres.data.Result.Ok(fromBundle)
        } else if (!showProxyBoards) {
            com.ceres.data.Result.Ok(com.ceres.data.MarketBoards())
        } else {
            when (val r = state.repo.marketBoards()) {
                is com.ceres.data.Result.Ok -> r
                // 没接入就是"没这个能力"，不是失败：转成 known=false + 人话，交给页面写能力说明。
                is com.ceres.data.Result.Err -> com.ceres.data.Result.Ok(
                    com.ceres.data.MarketBoards(known = false, note = r.message ?: ""),
                )
            }
        }
    }
    var boardKind by remember { mutableStateOf(BoardKind.INDUSTRY) }
    val (rawBoards, boardsErr) =
        rememberDataWithRetry(
            "boards:${boardKind.name}:$retryTick", emptyList(), DisplayPrefs.boardRefreshSeconds, dataset = com.ceres.data.perf.DayPolicy.Dataset.BOARDS, market = clockMarket,
            retainKey = "market:boards:${clockMarket.name}:${boardKind.name}",
        ) {
            state.repo.boards(boardKind, 10)
        }
    var rankKind by remember { mutableStateOf(RankKind.GAINERS) }
    val (rawRanked, rankedErr) =
        rememberDataWithRetry(
            "rank:${rankKind.name}:$retryTick", emptyList(), DisplayPrefs.boardRefreshSeconds, dataset = com.ceres.data.perf.DayPolicy.Dataset.RANK, market = clockMarket,
            retainKey = "market:rank:${clockMarket.name}:${rankKind.name}",
        ) {
            state.repo.rank(rankKind)
        }

    // 整包优先：给了就用整包的，没给就用上面逐项拿到的（数据源未实现页面级入口时一律走这里）。
    val indices = pageFetch.bundle?.indices ?: rawIndices
    // 整包只能按一个固定榜/一个大类取，所以**必须按"与当前选择一致"才采用**：
    // 无条件优先用整包的话，切到「换手率」「概念板块」看到的还是涨幅榜/行业板块，

    val boards = pageFetch.bundle?.takeIf { it.boardKind == boardKind }?.boards ?: rawBoards
    // 这一档到底有多少个板块：首屏 chip 只有 10 个，标题必须说清"这 10 个是挑出来的"。
    // 全量数来自 `boardGroups(kind)` 的 count 之和（`boards(kind, 500)` 的同一份数据分组后相加），
    // 取不到就退回"这 10 个"——先后次序是"能写总数就写，写不出就只写看到的"，不编数。
    var boardTotal by remember(boardKind) { mutableIntStateOf(0) }   // 首帧 0 = 还不知道
    LaunchedEffect(boardKind) {
        boardTotal = when (val g = state.repo.boardGroups(boardKind)) {
            is com.ceres.data.Result.Ok -> g.value.sumOf { it.count }
            is com.ceres.data.Result.Err -> 0
        }
    }
    // 总数未知时**不许**把"这 10 个"写成"共 10 个"（R4 C-05）：那是在用"我看到的"冒充"全部"。
    // 取不到 `boardGroups` 时只交代"已取到 N 个"，总数缺就明说缺。
    // 「共 总数未知（已取到 8 个）」读起来像病句（旧写法在标题里已自带"共"）。
    // 现在标题只拼一次：有总数就给总数，没有就说"已取到几个（总数未知）"。
    val boardTotalText = if (boardTotal > 0) "共 $boardTotal 个" else "已取到 ${boards.size} 个（总数未知）"
    val ranked = pageFetch.bundle?.takeIf { it.rankKind == rankKind }?.rank ?: rawRanked
    // 这一屏的"板块"是不是代理（美股 SPDR / 港股代表股等权 / 期货同类合约等权）：

    val proxyOnly = proxyBoards.rows.any { it.proxy != "index" }
    // 榜单行的 sparkline：与自选行/指数卡同一个入口（SparkFeed.kt 的 rememberSparkSeries）
    val rankSpark = rememberSparkSeries(state.repo, ranked.map { it.secid }.take(40), clockMarket, retryTick, retainKey = "market:rankSpark:${clockMarket.name}:${rankKind.name}")
    // 交易时段/时钟必须自己走：早期用 remember{now()} 直接冻结在首次组合的那一刻，

    // 时段与倒计时统一走 SessionPill 的 rememberSessionState：交易时段 15s 一跳、收盘后 60s 一跳，
    // 非交易日干脆不 tick（见 component/SessionPill.kt 的 tickMillisFor）。
    // 种子用 null 而不是 Breadth(0,0,0,0,0)：全零会被读成「跌停 0 / 上涨 0」的真实值，

    val (rawBreadth, breadthErr) =
        rememberDataWithRetry<com.ceres.data.Breadth?>(
            "breadth:$retryTick", null, DisplayPrefs.quoteRefreshSeconds, market = clockMarket,
            // 涨跌家数是**榜单/板块量级**的数据（东财推送 15s 一变），不是报价 3s ——
            // 不传就按 QUOTES 档轮询，等于每 3 秒打一次家数接口（2026-12-05 修）。
            dataset = com.ceres.data.perf.DayPolicy.Dataset.RANK,
            retainKey = "market:breadth:${clockMarket.name}",
        ) {
            state.repo.breadth()
        }
    val breadth = pageFetch.bundle?.breadth ?: rawBreadth
    // 三大指数的分时，同花顺/通达信那种"指数联排小图"；键里带 secid 便于缓存命中

    // 反向通道：行情页有四段"有就画、没有就空"的整块数据，缺的时候只有界面知道
    // （后端那轮 `pageBundle` 已经返回了、且不会因为某一格空着重试）。
    val marketModeNow = DisplayPrefs.marketMode
    LaunchedEffect(retryTick, indices.size, rawBoards.size, rawRanked.size, rawBreadth, marketModeNow) {
        val sym = com.ceres.data.MarketMode.fromKey(marketModeNow)
        if (indices.isEmpty()) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.MARKET, sym, "indices", have = 0, why = "指数卡全空",
            )
        }
        if (rawBoards.isEmpty()) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.MARKET, sym, "boards", have = 0, why = "板块列表空（${boardKind.name}）",
            )
        }
        if (rawRanked.isEmpty()) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.MARKET, sym, "rank", have = 0, why = "榜单空（${rankKind.name}）",
            )
        }
        if (rawBreadth == null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.MARKET, sym, "breadth", have = 0, why = "涨跌家数没拿到",
            )
        }
    }
    // 三大指数走势：统一入口（SparkFeed.kt）。收盘后不接日线兜底（宁可不画，也不拿近期收盘冒充今天走势）。
    val indexSparkRaw = rememberSparkSeries(state.repo, indices.take(3).map { it.secid }, clockMarket, retryTick, retainKey = "market:indexSpark:${clockMarket.name}")
    val openNow = MarketClock.sessionState(clockMarket).isOpen
    val indexSpark = remember(indexSparkRaw, openNow) {
        if (openNow) indexSparkRaw else indexSparkRaw.filterValues { it.xs != null }
    }
    // 三条指数走势必须共用一把尺子：各自除以自己的昨收换成百分比，再共用同一个 y 范围。
    // 原来每条线各自归一化到自身 min/max，三条画出来都是一路波浪，谁强谁弱完全看不出来（审计 P2）。
    val normSeries = remember(indexSpark, indices) {
        indices.take(3).associate { q ->
            val series = indexSpark[q.secid]
            val values = series?.values ?: emptyList()
            // `xs == null` 就是"分时没取到、退回日线"的那条（fallback 分支不给位置）。
            // 日线序列不能拿昨收当基准：32 根收盘除以昨收会得出「纳指 +6.51%」这种月度涨幅，

            val daily = series != null && series.xs == null
            val base = if (daily) values.firstOrNull() ?: 0.0
            else if (q.prevClose > 0) q.prevClose else q.price
            q.secid to values.map { p -> if (base > 0) (p / base - 1.0) * 100.0 else 0.0 }
        }
    }
    // 哪一行是「日线兜底」（`xs == null` 且真有序列）：逐行标记 + 标题带「N/M 行」分母。
    // 原来用 `anyDaily` 一刀切，三行里只要一条退化成日线，另两条的真实分时也被这句话否掉了

    val dailyById = remember(indexSpark, indices) {
        indices.take(3).associate { q ->
            val s = indexSpark[q.secid]
            q.secid to (s != null && s.xs == null && (s.values?.size ?: 0) >= 2)
        }
    }
    // 分子/分母都留着，别只留一个布尔：「均无分时」和「1/3 行无分时」是两句不同的话，

    val dailyFlags = remember(dailyById) { dailyById.values.toList() }
    val sparkNote = remember(dailyFlags) { sparkNoteText(dailyFlags) }
    val allDaily = dailyFlags.isNotEmpty() && dailyFlags.all { it }
    // 零轴（昨收）一定落在范围内，否则「到底涨没涨」看不出来
    val normRange = remember(normSeries) {
        val all = normSeries.values.flatten()
        if (all.isEmpty()) 0.0 to 0.0 else {
            val lo = minOf(all.min(), 0.0)
            val hi = maxOf(all.max(), 0.0)
            val pad = maxOf((hi - lo) * 0.08, 0.05)
            (lo - pad) to (hi + pad)
        }
    }

    // 滚动中攥住上一帧的榜单（见 `rememberPinned`）：冻结期数据更新不交给组合，

    // LazyListScope 的 lambda 不是 @Composable，里面不能调 @Composable 函数。
    val pinnedRanked = com.ceres.ui.perf.rememberPinned(pinned.frozen, ranked)

    // 平板/横屏（sw600dp 起）把内容收进 720dp 居中列；手机竖屏 392dp < 720dp，widthIn 不生效。
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    // 下拉刷新（B-117）：复用本页已有的 manualRefresh（refreshPage 作废整页 → manualRefresh → 返回后 bump）。
    PullRefreshHost(isRefreshing = false, onRefresh = manualRefresh, modifier = Modifier.fillMaxSize()) {
    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        state = pinned.state,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 90.dp),
    ) {
        item {
            // B-080：一页 5 块（大盘 / 指数走势 / 涨跌家数 / 板块 / 榜单）失败时原来各印一次

            // 说清哪几块、影响面、上次成功时间，一个「全部重试」把整片 tick 一起推进。
            val failedBlocks = buildList {
                if (indicesErr != null) {
                    add("大盘")
                    add("指数走势")
                }
                if (breadthErr != null) add("涨跌家数")
                if (boardsErr != null) add("板块")
                if (showRank && rankedErr != null) add("榜单")
            }
            // 时刻取"这条数据自己的时间戳"里最新的那个（行情带 quoteAt）：
            // 不知道就不写，绝不编一个"刚刚"
            val lastOk = com.ceres.ui.component.bandClockLabel(
                (indices.map { it.quoteAt } + ranked.map { it.quoteAt })
                    .filter { it > 0 }
                    .maxOrNull(),
            )
            com.ceres.ui.component.FailureBand(
                failed = failedBlocks,
                totalBlocks = 5,
                lastOkLabel = lastOk,
                onRetryAll = { retryTick++ },
            )
            // ui-size-ok: 聚合带与下面第一张卡之间的 4dp 光学间距（无令牌，与页内其它 4dp 同档）
            Spacer(Modifier.height(4.dp))
        }
        item {
            // A-035 同型（360dp）：标题列被右侧「非交易日 · 下个交易日 12-28 09:30」那颗 pill 挤到
            // 只剩一格字宽，于是「行情」被逐字换成**竖排两行**。窄档把 pill 挪到标题下面单独一行。
            BoxWithConstraints {
            val headerCramped = numTier(maxWidth.value, LocalDensity.current.fontScale) == NumTier.CRAMPED
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "行情", fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp,
                        maxLines = 1, softWrap = false,
                    )

                    Text(
                        run {
                            val name = when (clockMarket) {
                                MarketClock.ClockMarket.HK -> "港股"
                                MarketClock.ClockMarket.US -> "美股"
                                MarketClock.ClockMarket.FUT -> "期货"
                                else -> "沪深京 A 股"
                            }
                            // 只写这一屏真的有的东西：美股模式没有板块/榜单时还挂着「板块与榜单」就是骗人。
                            val blocks = buildList {
                                // 代理板块也算"有板块"，但必须标出来：美股/港股/期货的"板块"
                                // 是 SPDR ETF / 代表股等权 / 同类合约等权，不是官方行业指数（2026-11-26）。
                                if (boards.isNotEmpty() || proxyBoards.rows.isNotEmpty()) {
                                    add(if (proxyOnly) "板块代理" else "板块")
                                }
                                if (ranked.isNotEmpty()) add("榜单")
                            }
                            if (blocks.isEmpty()) "$name · 板块未接入"
                            else "$name · ${blocks.joinToString("与")}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (marketHasCnOnly(state.market)) IconButton(onClick = { state.push(Route.Heatmap) }) {
                    Icon(
                        Icons.Filled.GridView,
                        contentDescription = "热力图",
                        tint = pal.accent,
                    )
                }
                // 手动刷新：四个 loader 的 key 都带了 `:$retryTick`，改 tick 等于整片重取，
                // 不需要动 loader 本身。失败态的「点此重试」走的是同一个 tick。
                // 刷新按钮的色**必须与其它页一致**（自选/转债/基金都用 `colorScheme.primary`）。


                // 而它其实一直是可点的（`onClick = manualRefresh` 会强制刷新整页）。
                // 「看起来不可用」等于「不可用」——同一个动作在不同页面两种观感就是缺陷。
                IconButton(onClick = manualRefresh) {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = "刷新行情",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.width(2.dp))
                if (!headerCramped) SessionPill(session, market = clockMarket)
            }
            if (headerCramped) {
                // ui-size-ok: 标题与时间 pill 折行后的行距（与标题栏其它 6dp 同档）
                Spacer(Modifier.height(6.dp))
                SessionPill(session, market = clockMarket)
            }
            }
            Spacer(Modifier.height(14.dp))
        }

        item {
            OsCard(Modifier.fillMaxWidth()) {

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("大盘", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    staleTagText(indices.count { it.stale }, indices.size)?.let { Tag(it, pal.flat) }
                    // 刷新失败但屏上还有旧数（R4 C-04）：以前只在"一只都没有"时才摆错误，

                    // 这里补一条轻提示（不占整行、不遮数据），说清"这批是旧的"。
                    if (indices.isNotEmpty() && indicesErr != null) {
                        Tag("刷新失败", pal.flat)
                    }
                }
                Spacer(Modifier.height(10.dp))
                // 一只指数都没有：先把失败原因（数据层给的中文）摆出来，而不是留一张空卡
                if (indices.isEmpty() && indicesErr != null) {
                    // B-080：块内不再挂自己的重试按钮（五个块五个按钮，点哪个都只救回一块）
                    com.ceres.ui.component.BlockFailedMark(indicesErr)
                }
                SessionDialRow(session, clockMarket, indices) { q ->
                    state.openSecurity(q.secid, q.name, indices.map { it.secid to it.name })
                }
                if (indices.size > 3) {
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    Spacer(Modifier.height(8.dp))
                    // 两个一列：三列时 "22617.73 -5.02%" 放不下，涨跌幅会被截成 "-5...."
                    // 大屏（≥600dp）改用 `LayoutPlan.indexTilesPerRow`：600–839dp 一排 3 张、≥840dp 一排 4 张。
                    // 这一条修 B-108 的"800dp 下指数卡间距大"：两列在 760dp 上每格 370dp，字还是 13sp，
                    // 中间空出一条手掌宽的缝；一排多一格才是平板该有的密度。
                    val tilesPerRow = com.ceres.ui.component.LocalLayoutPlan.current.let { plan ->
                        if (plan.indexTilesPerRow > 0) plan.indexTilesPerRow else 2
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // 原来 take(4)，第 8 只（道指）被静默丢掉（审计 P1-4）；8 条指数时
                        // 剩 5 只 → 2/2/1 三行，最后一行留半格空着也比凭空少一个市场好。
                        indices.drop(3).chunked(tilesPerRow).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                pair.forEach { q ->
                                    Column(
                                        Modifier
                                            .weight(1f)
                                            .clip(OsShapes.chip)
                                            .clickable {
                                                state.openSecurity(q.secid, q.name, indices.map { it.secid to it.name })
                                            },
                                    ) {
                                        Text(
                                            q.name,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.height(1.dp))
                                        Row(verticalAlignment = Alignment.Bottom) {
                                            NumText(
                                                if (q.hasPrice) formatPrice(q.price) else "—", MaterialTheme.colorScheme.onSurface, 13.sp, FontWeight.SemiBold,
                                                align = TextAlign.Start, modifier = Modifier.alpha(staleDim(q.stale)),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            PctText(q.pct, 10.sp, modifier = Modifier.alpha(staleDim(q.stale)), rawText = quotePctRawText(q))
                                        }
                                    }
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        item {
            // 骨架磁盘化后隔夜也能画，所以「无分时」必须说清是**几行**，不是一个布尔：
            // 分子/分母都印出来，读者才知道另外那几行是不是真有分时（此前 `idxStale` 是死变量，
            // 算出来从没被读，标题只按 allDaily 一刀切——「部分当全部」的同型问题）。
            SectionHeader("指数走势", trailing = {
                if (sparkNote != null) {
                    Text(
                        sparkNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            })
            OsCard(Modifier.fillMaxWidth()) {
                val list = indices.take(3)
                if (list.isEmpty()) {
                    if (indicesErr != null) {
                        com.ceres.ui.component.BlockFailedMark(indicesErr)
                    } else {
                        Text("正在读取指数分时…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                list.forEachIndexed { i, q ->
                    if (i > 0) Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(OsShapes.chip)
                            .clickable { state.openSecurity(q.secid, q.name, indices.map { it.secid to it.name }) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.width(88.dp)) {
                            Text(q.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.Bottom) {
                                NumText(
                                    if (q.hasPrice) formatPrice(q.price) else "—", MaterialTheme.colorScheme.onSurface, 13.sp, FontWeight.SemiBold,
                                    align = TextAlign.Start, modifier = Modifier.alpha(staleDim(q.stale)),
                                )
                            }
                        }
                        val c = if (q.pct > 0) pal.up else if (q.pct < 0) pal.down else pal.flat
                        // 用「相对昨收 %」序列 + 三条共用的 y 范围画，横向可比（审计 P2）；
                        // 没有分时数据时画淡虚线占位，不留白也不伪造曲线。
                        NormSpark(
                            values = normSeries[q.secid].orEmpty(),
                            xs = indexSpark[q.secid]?.xs,
                            lo = normRange.first,
                            hi = normRange.second,
                            lineColor = c,
                            gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                            modifier = Modifier.weight(1f).height(40.dp).padding(horizontal = 8.dp),
                        )
                        Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(62.dp)) {
                            // 逐行标注：这一行画的是近期日线收盘（当天没有分时），不是今天的走势。
                            // 判据在 sparkRowNote 里：只有**混合**状态才逐行标（三行全无分时时

                            sparkRowNote(dailyById[q.secid] == true, allDaily)?.let { note ->
                                Text(
                                    note,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                    maxLines = 1,
                                )
                            }
                            // A-03：这一列是定宽 62dp 的 wrap-content 槽 → intrinsic 缓存（布局宽度 = 墨迹宽）。
                            PctText(
                                q.pct,
                                13.sp,
                                modifier = Modifier.alpha(staleDim(q.stale)),
                                rawText = quotePctRawText(q),
                                wrapMaxWidth = 62.dp,
                            )

                        }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        // 非 A 股市场（港美/期货）：没有真实行业板块、榜单、涨跌家数。
        //   · 板块代理（`MarketBoards`，SPDR ETF / 恒生代表股 / 同品种等权）能拼出来就画，
        //     标题必须带 `proxyLabel()`，不许让人误认成官方行业指数；
        //   · 拼不出来（`known=false`）或者压根没有这块能力，就**只在一处**写一圈能力说明
        //     （以前每块各写一句「这个源没有数据 + 重试」，一屏三联像页面坏了）。
        if (!showBoards && !showRank && !showBreadth && showProxyBoards) item {
            val boardsProxy = proxyBoards
            if (boardsProxy.known && boardsProxy.rows.isNotEmpty()) {
                ProxyBoardsCard(
                    mode = marketMode,
                    rows = boardsProxy.rows,
                    note = boardsProxy.note,
                    clockSession = clockSession,
                    clockNowMs = clockNowMs,
                )
            } else {
                // 直接调组件，不经私有转发层（lead 2026-11-26 P2）：转发层的参数表会跟组件分叉。
                // 市场相关的那两句文案留在本地纯函数里——组件不可能知道"美股免费通道只有指数"。
                val (capTitle, capDetail) = marketCapabilityCopy(
                    marketMode, boardsProxy.note.takeIf { it.isNotBlank() },
                )
                com.ceres.ui.component.CapabilityNote(
                    title = capTitle,
                    detail = capDetail,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
        if (showBreadth) item {
            SectionHeader("市场情绪", trailing = {
                if (breadth?.stale == true) Tag("缓存", pal.flat)
            })
            OsCard(Modifier.fillMaxWidth()) {
                val b = breadth
                if (b == null) {
                    // 未取到就给明确的"正在读"，而不是 0/0/0/0/0 让人误以为是真实家数；
                    // 取数失败则把数据层的中文原因 + 重试按钮摆出来（审计 P1-6）
                    if (breadthErr != null) {
                        com.ceres.ui.component.BlockFailedMark(breadthErr)
                    } else {
                        Text(
                            "正在读取涨跌家数…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    // CBG-2 页面数字 dump：吐**界面上这三个数字本身**（不是重算的），
                    // C07 拿它跟快照 band() 的统计逐项相减，差一个数就红。
                    com.ceres.ui.data.PageDump.counts(b.up, b.down, b.flat)
                    // 顺序与自选页温度条统一：跌在左、涨在右（同花顺涨跌家数的读法），

                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.alpha(staleDim(b.stale))) {
                        BreadthCell("跌停", b.limitDown, pal.limitDown, Modifier.weight(1f))
                        BreadthCell("下跌", b.down, pal.down, Modifier.weight(1f))
                        BreadthCell("平盘", b.flat, pal.flat, Modifier.weight(1f))
                        BreadthCell("上涨", b.up, pal.up, Modifier.weight(1f))
                        BreadthCell("涨停", b.limitUp, pal.limitUp, Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(10.dp))
                    // 涨跌家数比例条：五段宽度按家数加权，一眼看出多空强弱。
                    // 用 `chart/Charts.kt` 的 HeatDistribution 而不是自己在页面里拼 Row+background：
                    // 两处实现会让「段宽怎么算、是否跨段留缝、圆角在哪一层」各写一套。
                    HeatDistribution(
                        buckets = listOf(
                            "跌停" to b.limitDown,
                            "跌" to b.down,
                            "平" to b.flat,
                            "涨" to b.up,
                            "涨停" to b.limitUp,
                        ),
                        colors = listOf(pal.limitDown, pal.down, pal.flat, pal.up, pal.limitUp),
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        corner = 4f,
                    )
                    // 两市成交额：数据源没给（东财被拦、走新浪兜底时 totalAmount=0）时，**只加沪、深两个综指**
                    // 的成交额 —— 顶上那 4 张指数卡里还有创业板指/科创50，它们与深证/上证是**重叠**的，
                    // 4 个相加会把同一笔成交算两遍，"两市成交"凭空翻倍（R4 C-01）。
                    // 两个综指缺一个就不显示这一行：宁可少一行，也不给一个错数字。
                    val amount = if (b.totalAmount > 0) b.totalAmount else run {
                        val sh = indices.firstOrNull { it.secid == "1.000001" || it.code == "000001" }
                        val sz = indices.firstOrNull { it.secid == "0.399001" || it.code == "399001" }
                        if (sh != null && sz != null) sh.amount + sz.amount else 0.0
                    }
                    if (amount > 0) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("两市成交", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            NumText(formatAmount(amount), MaterialTheme.colorScheme.onSurface, 13.sp, FontWeight.SemiBold, align = TextAlign.Start)
                        }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        if (showBoards) item {
            // 标题右侧给「全部」入口：这一块只画 10 个 chip（`boards(kind)` 默认 limit=12 的
            // 首屏档），而全量是 行业 49 + 概念 172 + 地区 33 = 254 个。没有这个入口时，


            // 「共 N 个」只回答"有多少"，不回答"这是几点的"：磁盘/内存命中旧值时 chip 上
            // 的涨跌幅会冻住而没有任何时间信息（`data-truthfulness-ui` 的"旧≠新"）。
            // 这里把**数据时刻**写进标题，并在陈旧时明说（`boardFreshText` 是纯函数，探针可断言）。
            // 标题只留「板块」：原来的「共 N 个 · 缓存 k/N（最新 HH:mm）」把标题挤满，

            // 改放到副标题那一行（见下方「按成交额（热度）从高到低」）。
            SectionHeader("板块", trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "全部 ›",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        // 触控面积：8dp 横内边距 + 6dp 纵内边距，与发现页同一枚尺寸（探针 TouchTarget 同一判据）
                        modifier = Modifier
                            .clickable {
                                state.push(
                                    Route.Boards(
                                        when (boardKind) {
                                            BoardKind.CONCEPT -> "concept"
                                            BoardKind.REGION -> "region"
                                            BoardKind.INDUSTRY -> "industry"
                                        },
                                    ),
                                )
                            }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            })
            SegmentedRow(
                options = listOf(BoardKind.INDUSTRY, BoardKind.CONCEPT, BoardKind.REGION),
                selected = boardKind,
                label = { when (it) { BoardKind.INDUSTRY -> "行业"; BoardKind.CONCEPT -> "概念"; BoardKind.REGION -> "地域" } },
                onSelect = { boardKind = it },
            )
            Spacer(Modifier.height(10.dp))
            if (boards.isEmpty()) {
                // 空 + 失败要看得见：板块接口失败时这里原来是一片空白（审计 P1-6）
                if (boardsErr != null) {
                    com.ceres.ui.component.BlockFailedMark(boardsErr)
                } else {
                    Text(
                        "正在读取板块行情…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {

                Text(
                    "按成交额（热度）从高到低 · $boardTotalText" + boardFreshText(boards),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                BoardChips(boards) { b -> state.push(Route.Board(b.code, b.name)) }
            }
            Spacer(Modifier.height(18.dp))
        }

        if (showRank) item {
            // 「涨幅榜」三个字单独出现时会被读成"这就是全市场涨幅排名的全部"，而 rank() 默认

            SectionHeader(
                if (ranked.isEmpty()) "榜单" else "榜单 · 前 ${ranked.size} 名",
                trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    staleTagText(ranked.count { it.stale }, ranked.size)?.let { Tag(it, pal.flat) }
                    // 连板天梯 / 龙虎榜的入口（只有 A 股有，港股美股就藏在支撑判断里）。
                    // 放在榜单标题右侧而不是首页底栏：这两份数据是"榜单的自然延伸"（谁连着涨停、

                    if (marketMode == com.ceres.data.MarketMode.CN) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "连板天梯 ›",
                            style = MaterialTheme.typography.labelMedium,
                            color = pal.accent,
                            modifier = Modifier
                                .clickable { state.push(Route.LimitUp()) }
                                .padding(start = 4.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
                        )
                    }
                }
            })
            SegmentedRow(
                options = rankLabels.map { it.first },
                selected = rankKind,
                label = { k -> rankLabels.first { it.first == k }.second },
                onSelect = { rankKind = it },
            )
            Spacer(Modifier.height(4.dp))
        }

        if (showRank && ranked.isEmpty()) {
            item {
                // 榜单空着时必须说清是「在取」还是「取不到」，并给重试入口（审计 P1-6）
                if (rankedErr != null) {
                    com.ceres.ui.component.BlockFailedMark(rankedErr)
                } else {
                    Text(
                        "正在读取榜单…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            }
        }

        if (showRank) itemsIndexed(
            pinnedRanked,
            key = { _, q -> q.secid },
            // contentType：榜单行只有一种形态（序号 + 行情 + 迷你走势）。显式声明后，
            // 数据刷新时 Compose 才敢复用行槽位而不是整屏重建（此前全项目 0 处 contentType）。
            contentType = { _, _ -> "rank" },
        ) { index, q ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(30.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "${index + 1}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (index < 3) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        fontWeight = if (index < 3) FontWeight.Bold else FontWeight.Normal,
                    )
                }
                QuoteRow(
                    quote = q,
                    modifier = Modifier.weight(1f),
                    spark = rankSpark[q.secid]?.values,
                    sparkXs = rankSpark[q.secid]?.xs,
                    // 榜单不显示成交额列：30dp 序号 + 70dp 额列 + 分时缩略 + 88dp 价格会把名字挤成
                    // 「易天…」两个字（真实涨幅榜前三名全看不见名字）。额是次要信息，让位给名字与 pill。
                    showAmount = false,

                    // 「从换手率这一类开始突然没有 sparkline」。没有分时的行由 Sparkline
                    // 画虚线占位（尺寸固定，不会把行挤塌），不是把整个位置删掉。
                    showSpark = true,
                    // 净流入分类：数值为 0 说明源没给这列，要写「净流入 —」而不是 0.00
                    netInflowFallback = rankKind == RankKind.NET_INFLOW,
                    onClick = { state.openSecurity(q.secid, q.name, ranked.map { it.secid to it.name }) },
                )
            }
            com.ceres.ui.perf.ScrollFreeze.countRow()
            HorizontalDivider(
                modifier = Modifier.padding(start = 46.dp),
                thickness = 0.6.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
            )
        }
    }
    }
    }
}


@Composable
private fun SessionDialRow(
    session: MarketClock.SessionState,
    clockMarket: MarketClock.ClockMarket,
    indices: List<Quote>,
    onOpen: (Quote) -> Unit,
) {
    val pal = Pal.current
    // A-033（360dp×125%）：这里是「名称 86dp + 价格 weight + 涨跌 58dp + 表盘 84dp」的硬拼盘，
    // 360dp 加 125% 字体时 = 86*1.25 名字 + 58*1.25 涨跌 + 84 表盘 > 可用宽，
    // 剩下的价格只能被压成 `1.9…`，名称从 6 字变 2 字（样张 audit-a/360c-125/market.png）。
    // 修法：整排先量可用宽 → 定档；窄档整体缩（表盘 84→68、名字列 86→60 且允许两行、涨跌列 58→44），
    // 价格格交给 NumCell 按实际宽度选字号（不再写死 16.sp）。
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cramped = numTier(maxWidth.value, fontScale) == NumTier.CRAMPED
        val dialSize = if (cramped) 68.dp else 84.dp
        val nameWidth = if (cramped) 60.dp else 86.dp
        val nameLines = if (cramped) 2 else 1
        val pctWidth = if (cramped) 44.dp else 58.dp
        val pctSp = if (cramped) 10f else 12f
        Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            indices.take(3).forEach { q ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(OsShapes.chip)
                        .clickable { onOpen(q) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        q.name,
                        style = MaterialTheme.typography.bodyMedium,
                        // 72dp 装不下 6 个汉字：「恒生科技指数」被截成「恒生科技指」（2026-11-26 轮值）。
                        // 86dp = 6×14sp 的墨迹宽 + 余量；再长的名字（如「沪深300ETF」）走省略号。
                        modifier = Modifier.width(nameWidth),
                        maxLines = nameLines,
                        lineHeight = if (nameLines > 1) 14.sp else TextUnit.Unspecified,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val rowDir = flashDirection(q)
                    // 价格 + 涨跌幅共用一个闪光池：key 必须带上 secid，否则一行闪三行跟着闪。
                    // 压暗（stale）在外层 alpha，闪光在内层 box —— 叠在一起只会得到 0.7×1，不会 0.49。
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .priceFlashBox(
                                value = q.secid to q.price,
                                direction = rowDir,
                                color = if (rowDir < 0) pal.down else pal.up,
                                enabled = DisplayPrefs.motionLevel != "REDUCED",
                            )
                            .alpha(staleDim(q.stale)),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NumCell(
                            text = if (q.hasPrice) formatPrice(q.price) else "—",
                            modifier = Modifier.weight(1f),
                            color = quoteTone(q, pal),
                            weight = FontWeight.SemiBold,
                            maxSp = 16f,
                            minSp = 11f,
                        )
                        // fixed-width, end-aligned column so the three rows' percentages line up
                        Box(Modifier.width(pctWidth), contentAlignment = Alignment.CenterEnd) {
                            PctText(q.pct, pctSp.sp, rawText = quotePctRawText(q))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        MarketDial(
            progress = session.progress,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            activeColor = pal.accent,
            accentColor = pal.accent,
            closed = !session.isOpen,
            modifier = Modifier.size(dialSize),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(clockText(session), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                // 表盘中心只说"是不是在交易"，不复述药丸的倒计时（两处都写会变成"交易中 … 交易中"）。
                // 颜色不再借 pal.up：红=涨，拿红说"开市"会被读成"在大涨"。
                Text(
                    dialLabel(session),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 时区归属：港股/美股的表盘数字是当地交易所时间，必须写清是哪一边的钟，
                // 否则「14:53」会被读成本地（北京）时间，与右上角的系统时间打架。
                Text(
                    clockMarket.zoneLabel(),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, lineHeight = 11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
        }
        }
    }
}

/** Two-line chips: sector name + change, with the leader underneath. */
@Composable
private fun BoardChips(boards: List<Board>, onClick: (Board) -> Unit) {
    val pal = Pal.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        boards.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                pair.forEach { b ->
                    val c = if (b.pct > 0) pal.up else if (b.pct < -0.001) pal.down else pal.flat
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(OsShapes.small)

                            // 原先涨 10% / 跌 8% 是不对称的：跌的底比涨的更淡，等于用颜色强度二次表达方向，
                            // 而这层底只承担"这一格是某个板块"的分组作用，方向由右侧百分比文字说。
                            .background(c.copy(alpha = 0.12f))
                            .clickable { onClick(b) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {

                            // 板块身份色要 `Board.category`（东财 f100），而 `data/.../Model.kt:396` 的
                            // `Board` 还没有这个字段 —— 拿名称关键词凑一个映射会和"看起来在做其实没接线"

                            // 有 category 就把上面的 `c` 换成 lerp(BoardColors[…], #0F1114, 0.45f)（浅色必须压暗，

                            SemanticDot(color = c)
                            Spacer(Modifier.width(6.dp))
                            Text(b.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, modifier = Modifier.weight(1f))
                            NumText(Units.fmtPct(b.pct), c, 13.sp, FontWeight.SemiBold,
                                modifier = Modifier.alpha(staleDim(b.stale)))
                        }
                        Spacer(Modifier.height(3.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (b.leaderName.isNotBlank()) {
                                Tag(b.leaderName, c)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                if (b.upCount + b.downCount > 0) "涨${b.upCount} 跌${b.downCount}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Boards come back either as 东财 `BK0475` or as a 新浪 `new_jrhy` code. Only the former is a valid secid. */
internal fun boardSecid(code: String): String? =
    if (code.startsWith("BK")) "90." + code else null



internal fun breadthCountText(count: Int): String = if (count < 0) "—" else count.toString()

@Composable
private fun BreadthCell(label: String, count: Int, color: Color, modifier: Modifier = Modifier) {
    val known = count >= 0
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        NumText(
            breadthCountText(count),
            if (known) color else MaterialTheme.colorScheme.onSurfaceVariant,
            16.sp, FontWeight.SemiBold, align = TextAlign.Start,
        )
    }
}

/**
 * 带错误上报的轮询取数（三页共用，放在本包内）。
 *
 * 为什么不用 `Load.kt:52` 的 `rememberDataWithError`：它只在「有旧值」时保留旧值，
 * 而且不轮询；这里把「轮询」和「把 Result.Err 的 message 交出来」两件事合在一起，
 * 上层就能在「空数据 + 失败」时显示原因，而不是让页面一直空白（审计 P1-6）。
 * 明确不改 `ui/component/Load.kt`（那是 lead 的文件），要重试就让 key 里的 tick 变化。
 */
@Composable
internal fun <T> rememberDataWithRetry(
    key: Any?,
    initial: T,
    refreshSeconds: Int = 0,
    /** 哪个市场的时段决定轮询档位（切美股时按 A 股时段降频 = 盘中不再刷新）。 */
    market: com.ceres.data.clock.MarketClock.ClockMarket = com.ceres.data.clock.MarketClock.ClockMarket.CN,
    /**
     * 这份数据属于哪个数据集。它决定两件事：轮询档位按哪条数据算（板块 15s、报价 3s），
     * 以及**只被与它相关的 `DataPulse` 叫醒**（T5 作用域）。默认 `QUOTES` 是"老行为"，
     * 但每处调用都应显式传——不传就回到"任何页面成功都来叫醒我"。
     */
    dataset: com.ceres.data.perf.DayPolicy.Dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
    /**
     * A 方案（页面保活）的稳定键：非空才参与「离开再回来首帧不重取」。
     * 必须稳定、含市场与类别/标的、**不含** retryTick/size；null = 老行为。
     */
    retainKey: String? = null,
    block: suspend () -> Result<T>,
): Pair<T, String?> {
    val pageGate = com.ceres.ui.component.LocalPageGate.current
    val rk = retainKey?.takeIf { com.ceres.ui.component.PageRetain.enabled }
    val retained = remember(rk) {
        if (rk == null) null else com.ceres.ui.component.PageRetain.getWithTime(rk)?.takeIf { (_, at) ->
            com.ceres.ui.component.shouldSkipFirstFetch(true, market, at, System.currentTimeMillis())
        }
    }
    @Suppress("UNCHECKED_CAST")
    var value by remember(key, rk) { mutableStateOf(if (retained != null) retained.first as T else initial) }
    var error by remember(key, rk) { mutableStateOf<String?>(null) }
    val skipConsumed = remember(rk) { booleanArrayOf(false) }
    val period = refreshSeconds.coerceAtLeast(0)
    // A-01/A-13b 收口：与 Load.kt 的 rememberData 同一套唤醒式等待 —— 隐藏 tab 挂起在
    // awaitPageActive（切回即醒），切后台/锁屏挂起在 awaitVisible（回前台即醒），
    // 不再每 2 秒醒一次空转。owner==null（离屏预览/探针）一律视为可见，绝不死等。
    val visGate = remember(key) { com.ceres.ui.component.VisibilityGate() }
    val lifecycleOwner = runCatching { androidx.lifecycle.compose.LocalLifecycleOwner.current }.getOrNull()
    val latestBlock by androidx.compose.runtime.rememberUpdatedState(block)
    LaunchedEffect(key, period, dataset, market, rk) {
        var first = true
        var misses = 0
        while (true) {
            if (pageGate?.active == false || !visGate.isVisible(lifecycleOwner?.lifecycle)) {
                com.ceres.ui.component.awaitPageActive(pageGate)
                visGate.awaitVisible(lifecycleOwner?.lifecycle)
            }
            val st = com.ceres.data.clock.MarketClock.sessionState(market)
            val eff = com.ceres.ui.component.PollPolicy.effectivePeriod(period, st, dataset, market)
            if (first && rk != null && !skipConsumed[0] && retained != null) {
                // 回页首帧：保活值已晚于最近收盘、市场不在动 → 不取数（A 方案）
                skipConsumed[0] = true
                first = false
                com.ceres.data.perf.StartupSignal.markReady("load-retained")
            } else if (!first && eff <= 0 && misses !in 1..2) {
                delay(com.ceres.ui.component.PollPolicy.waitMs(0, st))
                continue
            } else {
                val epochAt = com.ceres.ui.component.PageRetain.epoch
                val r = withContext(Dispatchers.IO) { latestBlock() }
                misses = if (r is Result.Err) misses + 1 else 0
                when (r) {
                    is Result.Ok -> {
                        value = r.value
                        error = null
                        if (rk != null && com.ceres.ui.component.PageRetain.epoch == epochAt) {
                            com.ceres.ui.component.PageRetain.put(rk, r.value, com.ceres.ui.component.PageRetain.now())
                        }
                    }
                    // 失败不覆盖旧值：屏幕上的数字继续保持上一次成功的快照（先本地再刷新）
                    is Result.Err -> error = r.message
                }
                // 冷启动缓冲（2026-12-23）：首屏首轮取数结算即算"就绪"（成功/失败都算），
                // 开屏浮层的 isReady 读这个信号。
                if (first) {
                    com.ceres.data.perf.StartupSignal.markReady(if (r is Result.Ok) "load" else "load-err")
                    first = false
                    skipConsumed[0] = true
                }
            }
            val sleep = com.ceres.ui.component.PollPolicy.nextWaitMs(eff, st, misses)
            if (eff <= 0 || st.session != com.ceres.data.clock.MarketClock.Session.TRADING) {
                delay(sleep)
                continue
            }
            // **数据脉冲**（T5）：数据层换腿成功 / 补取缺项 / 预取把缓存填好时会 bump 一次
            // `DataPulse.tick`；这里最多等满原定间隔，脉冲一到就提前醒来重取一次（缓存已热、

            // 作用域过滤：只醒与自己这个数据集有关的脉冲，避免同屏五个页面一起重组。
            val seen = com.ceres.data.DataPulse.tick.value
            withTimeoutOrNull(sleep) {
                com.ceres.data.DataPulse.tick.first {
                    it != seen && com.ceres.data.DataPulse.datasetMatches(dataset.name)
                }
            }
        }
    }
    return value to error
}


@Composable
internal fun LoadErrorRow(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    com.ceres.ui.component.ProblemRow(
        problem = com.ceres.ui.component.classifyProblem(message),
        onRetry = onRetry,
        modifier = modifier,
    )
}

/**
 * 「缓存」标签的文案：**部分陈旧不许说成整卡陈旧**。
 *
 * 原来这里一律写「列表里只要有任何一个陈旧就 Tag 一格『缓存』」—— 20 个板块里只有 1 个是
 * 昨夜的骨架数据，整张卡就被标成「缓存」，另外 19 个刚取的实时值也被一句话否掉了。这和
 * 「东财名单被截到 100 行时算出『100 涨 0 跌』」是同一个病：把**部分**当成**全部**。
 *
 * 口径：
 * - `total <= 0`（还没数据）或 `count <= 0`（全都新鲜）→ 不标，返回 null；
 * - `count == total` → 整卡确实陈旧，写「缓存」；
 * - 其余 → 「缓存 3/20」，分子分母都印，读者自己判断该不该信。
 *
 * 抽成纯函数是为了让探针能钉住它：Composable 里的 if 没法在 JVM 上断言。
 */
/**
 * 「板块」这块的数据时刻与陈旧说明（纯函数，挂在标题后面）。
 *
 * 三条规矩（与 [staleTagText] 同源，都是"不许把旧的说成新的"）：
 * - 一条新鲜数据都没有 → 不写时刻（没有"数据时刻"可言）；
 * - 有陈旧条目 → 写「缓存 k/N」并给出**最新那一条的时刻**（"缓存"的分子分母与 Tag 一致）；
 * - 全新鲜且有 `at` → 写「数据 HH:mm」。
 *
 * `at` 是数据层给的落盘/取数时刻（`Board.at`，0 = 实时源没给），所以只在 >0 时才写 ——
 * 拿 0 当"1970 年"印出来是另一种谎。
 */
internal fun boardFreshText(boards: List<Board>): String {
    if (boards.isEmpty()) return ""
    val stale = boards.count { it.stale }
    val newest = boards.map { it.at }.filter { it > 0L }.maxOrNull() ?: return if (stale > 0) " · 缓存 $stale/${boards.size}" else ""
    val hhmm = com.ceres.data.clock.MarketClock.hhmmOf(newest)
    return if (stale > 0) " · 缓存 $stale/${boards.size}（最新 $hhmm）" else " · 数据 $hhmm"
}

internal fun staleTagText(count: Int, total: Int): String? = when {
    total <= 0 || count <= 0 -> null
    // 「缓存」两个字看不出是"7 条陈旧"还是"7 条来自缓存"（UI 审计 UI-B-110）：把语义写全。
    // 时刻与"哪几条"仍拿不到（数据层只给 `stale: Boolean`，没有 per-row 时刻），
    // 需要新增字段才能补 —— 已在报告 §5 记为 blocked 前置。
    count >= total -> "全部为缓存旧值"
    else -> "$count/$total 条为缓存旧值"
}


internal fun sparkNoteText(daily: List<Boolean>): String? {
    if (daily.isEmpty()) return null
    val n = daily.count { it }
    if (n <= 0 || n < daily.size) return null
    return "$n/${daily.size} 行无分时 · 按近期收盘"
}

/**
 * 单行的「日线兜底」小字：**只有混合状态才逐行标**。
 *
 * 三行全退化时标题已经统一说过一次（[sparkNoteText] 给「3/3 行无分时」），再逐行重复三遍
 * 就是噪音；一行都没退化时当然不该标。剩下「有的有分时、有的没有」这一种，正是必须逐行
 * 区分的情况——把有分时的那行也标上，等于用一行的问题给另一行作伪证。
 *
 * @param isDaily 这一行走的是日线兜底（`SparkSeries.xs == null` 且序列点数 ≥ 2）
 * @param allDaily 三行**全部**是日线兜底
 */
internal fun sparkRowNote(isDaily: Boolean, allDaily: Boolean): String? =
    if (isDaily && !allDaily) "近期收盘" else null

/**
 * 共用刻度的小走势线：[values] 是「相对昨收的百分比」序列，[lo]/[hi] 是三条线共用的 y 范围。
 *
 * 为什么不用 `Sparkline`：它按序列自身 min/max 归一化，三条指数各自拉满，看起来都是同样的波浪；
 * 想横向比较必须共用一把尺子。0% 处画一条淡虚线＝昨收，谁在线上谁是涨。
 */
@Composable
private fun NormSpark(
    values: List<Double>,
    /** 每个点的横轴位置（0..1 整天）；null = 按点数等分。 */
    xs: List<Float>? = null,
    lo: Double,
    hi: Double,
    lineColor: Color,
    gridColor: Color,
    modifier: Modifier = Modifier,
) {
    val tm = androidx.compose.ui.text.rememberTextMeasurer(cacheSize = 4)
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        // 空序列要先画空槽再 return：三条都空时 normRange 是 0..0，若先做 (hi-lo) 判空就整块留白，
        // 字也出不来（视觉审计 P0-6 第一版就踩在这）。
        if (values.size < 2) {
            val layout = tm.measure(
                androidx.compose.ui.text.AnnotatedString("无分时"),
                androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = lineColor.copy(alpha = 0.55f)),
            )
            this.drawText(
                layout,
                topLeft = androidx.compose.ui.geometry.Offset((w - layout.size.width) / 2f, (h - layout.size.height) / 2f),
            )
            return@Canvas
        }
        if (hi - lo < 1e-9) return@Canvas
        fun yOf(v: Double) = (h * (1.0 - (v - lo) / (hi - lo))).toFloat()
        if (0.0 >= lo && 0.0 <= hi) {
            val y0 = yOf(0.0)
            drawLine(
                color = gridColor,
                start = Offset(0f, y0),
                end = Offset(w, y0),
                strokeWidth = 1f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)),
            )
        }
        val path = Path()
        val pos = xs?.takeIf { it.size == values.size }
        values.forEachIndexed { i, v ->
            val x = w * (pos?.get(i) ?: (i / (values.size - 1).toFloat()))
            val y = yOf(v).coerceIn(0f, h)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = lineColor, style = Stroke(width = 1.5f, cap = StrokeCap.Round))
    }
}


/**
 * 「这个市场本来就没有这三块」的文案（标题 + 一句人话）。
 *
 * 纯函数、不画东西：调用点直接把它喂给 `component/CapabilityNote`，
 * 不再包一层同名 Composable —— 那层以前只是把参数原样传下去，组件的参数一改就悄悄分叉
 * （lead 2026-11-26 P2）。市场相关的措辞只有这里知道，所以留在 UI 而不进组件。
 */
private fun marketCapabilityCopy(
    mode: com.ceres.data.MarketMode,
    detail: String? = null,
): Pair<String, String> {
    val (title, fallback) = when (mode) {
        com.ceres.data.MarketMode.US -> "美股不提供行业板块与榜单" to
            "免费通道给指数、个股行情与个股资讯，没有行业板块/榜单/涨跌家数。这一页是主要指数走势 + 你的自选；个股明细与资讯从自选点进去看。"
        com.ceres.data.MarketMode.HK -> "港股不提供行业板块与涨跌家数" to
            "免费通道给指数、个股行情与个股资讯，没有行业板块/涨跌家数/榜单。这一页是主要指数走势 + 你的自选；个股明细与资讯从自选点进去看。"
        com.ceres.data.MarketMode.FUT -> "期货不提供板块与榜单" to
            "免费通道只有合约报价与 K 线（另有按品种等权的代理涨跌）。品种走势在下面的自选里，点进去能看分时（含夜盘 21:00–02:30）。"
        else -> "该市场不提供板块与榜单" to "当前数据源不提供这三块，页面只保留能拿到的内容。"
    }
    // 数据层给了人话（`MarketBoards.note`）就照抄它，它比我们编的准。
    return title to (detail ?: fallback)
}


@androidx.compose.runtime.Composable
private fun ProxyBoardsCard(
    mode: com.ceres.data.MarketMode,
    rows: List<com.ceres.data.BoardQuote>,
    note: String,
    clockSession: MarketClock.Session,
    clockNowMs: Long,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    com.ceres.ui.component.OsCard(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp),
        padding = 12.dp,
        radius = 14.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "板块",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                // 代理来源写在标题里，不做小字脚注——小字会被当成"免责声明"跳过不看。
                com.ceres.data.MarketBoards.proxyLabel(mode),
                style = MaterialTheme.typography.labelSmall,
                color = pal.accent,
            )
            Spacer(Modifier.weight(1f))
        }
        // 数据层那句话常常以代理名开头（「行业代表股等权组合（恒生行业指数取不到）…」），
        // 标题已经把代理名写了，正文里把这段前缀剥掉，别同一句说两遍。
        val label = com.ceres.data.MarketBoards.proxyLabel(mode)
        val body = note.removePrefix(label).trim().removePrefix("（").let { trimmed ->
            when {
                trimmed.isEmpty() -> ""
                // 剥掉代理名后若以括号起头，把括号补回去：「（恒生行业指数取不到），不是官方行业指数」
                note.startsWith(label) -> "（" + trimmed
                else -> note
            }
        }
        body.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(4.dp))
            Text(
                it,
                style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(6.dp))
        rows.forEach { b ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    b.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // ETF / 行业指数代理的"成员"就是它自己：写「领涨 XLK」是假的（它就是板块本身），
                // 所以这里只显示代理代码；代表股等权（basket）与同类合约等权（category）才写「领涨 X」。
                val leadText = when {
                    b.proxy == "etf" || b.proxy == "index" ->
                        b.code.substringAfterLast('.').substringAfterLast('/')
                    b.leaderName.isNotBlank() -> "领涨 ${b.leaderName}"
                    else -> ""
                }
                if (leadText.isNotBlank()) {
                    Text(
                        leadText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    if (b.members == 0 && b.pct == 0.0) "—" else com.ceres.data.units.Units.fmtPct(b.pct),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = when {
                        b.members == 0 && b.pct == 0.0 -> MaterialTheme.colorScheme.onSurfaceVariant
                        b.pct > 0 -> pal.up
                        b.pct < 0 -> pal.down
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }
        }
    }
}
