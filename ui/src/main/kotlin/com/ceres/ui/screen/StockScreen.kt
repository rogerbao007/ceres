package com.ceres.ui.screen

import com.ceres.ui.chart.chartPointsOf
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import com.ceres.ui.marketHasCnOnly
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.clipRect
import com.ceres.data.LimitState
import com.ceres.data.MarketMode
import com.ceres.data.NewsItem
import com.ceres.data.Bar
import com.ceres.data.VolumeUnit
import com.ceres.data.Capital
import com.ceres.data.BookLevel
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.SkeletonFrame
import com.ceres.data.StockDetail
import com.ceres.data.StockProfile
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.data.clock.MarketClock
import com.ceres.ui.chart.DefaultIntradayTicks
import com.ceres.ui.chart.intradayTicksFor
import com.ceres.ui.chart.CandleStyle
import com.ceres.ui.chart.chartAxisInk
import com.ceres.ui.chart.IntradayChart
import com.ceres.ui.chart.dayStartIndexes
import com.ceres.ui.chart.isDateTick
import com.ceres.ui.chart.KLineChart
import com.ceres.ui.chart.OverlayMode
import com.ceres.ui.chart.multiDayTicks
import com.ceres.ui.component.FreshnessLabel
import com.ceres.ui.component.rememberSessionState
import com.ceres.ui.component.rememberDataWithError
import com.ceres.ui.component.rememberDataState
import com.ceres.data.perf.DayPolicy
import com.ceres.data.DataTier
import com.ceres.ui.component.flashDirection
import com.ceres.ui.component.priceFlashHero
import com.ceres.ui.component.staleDim
import com.ceres.ui.component.sessionStamp
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.MarketBadge
import com.ceres.ui.component.limitKind
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.WatchGroupPanel
import com.ceres.ui.component.marketTag
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.TrendAnalysisCard
import com.ceres.ui.component.analyzeTrend
import com.ceres.ui.component.srConfigFromPrefs
import com.ceres.ui.component.StatCell
import com.ceres.ui.component.Tag
import com.ceres.ui.component.formatAmount
import com.ceres.ui.component.formatHands
import com.ceres.ui.component.formatPrice
import com.ceres.ui.component.rememberData
import com.ceres.ui.data.rememberPageFetch
import com.ceres.ui.component.rememberLiveData
import com.ceres.ui.component.currencyCode
import com.ceres.ui.component.formatVolume
import com.ceres.ui.component.isShareUnit
import com.ceres.ui.component.saneHands
import com.ceres.ui.indicator.SubIndicator
import com.ceres.ui.indicator.supportResistance
import com.ceres.ui.theme.LocalOsScale
import com.ceres.ui.theme.glassSurface
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.OsAnimatedContent
import com.ceres.ui.theme.Pal
import com.ceres.ui.chart.ChartPoint as ChartPoint
import kotlin.math.abs
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.mutableFloatStateOf
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.component.PullRefreshHost
import com.ceres.ui.component.LocalLayoutPlan
import com.ceres.ui.component.chartHeightFor

/**
 * 个股页图表周期。K 线周期映射到东财 klt：日 101 / 周 102 / 月 103 / 60 分 60 / 30 分 30。
 *
 * 公开给 App.kt 的预览入口用（previewState 里的 "stock-intraday" 之类就是传它），
 * 所以不要收回成 private。
 */
enum class ChartPeriod(val label: String, val klt: Int, val days: Int, val limit: Int) {
    MINUTE("分时", 101, 1, 60),
    FIVE_DAY("五日", 101, 5, 60),
    DAY("日K", 101, 1, 120),
    WEEK("周K", 102, 1, 120),
    MONTH("月K", 103, 1, 120),
    MIN60("60分", 60, 1, 120),
    MIN30("30分", 30, 1, 120),
    ;

    val isKline: Boolean get() = this != MINUTE && this != FIVE_DAY

    companion object {
        /** 从设置页存的枚举名还原；认不出（旧版本存了别的、或空串）就退回分时。 */
        fun of(name: String?): ChartPeriod =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: MINUTE
    }


    fun availableFor(secid: String): Boolean =
        (this != MIN60 && this != MIN30) || com.ceres.data.MarketMode.of(secid) == com.ceres.data.MarketMode.CN
}

/** 每次抓取的 K 线根数（一页）与上限：拖到最左再要一页，最多翻到 1200 根。 */
private const val KLINE_PAGE = 240
private const val KLINE_MAX = 1200


private const val TRADES_PREVIEW = 15

/**
 * 「今年是哪一年」的年度常量（A-06）：股息率脚注原来每次重组都 `Calendar.getInstance().get(YEAR)`
 * （8–14 次/重组里的一处时钟读数）。进程内跨年不影响口径（只是"年度比去年还老"的启发式多宽容一年），
 * 且本 App 的进程不会跨年常驻。
 */
private val DERIVED_YEAR: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

/**
 * A-06 探针计数（与 `QuantRowProbe` / `ScrollFreeze` 同惯例：**只在 remember 的 calculation 里**
 * 自增一次，生产零含义、无锁无分配）。判据见 `StockDerivedProbe.kt`：同输入重组（只切无关状态）→
 * 各计数 Δ0；换输入 → 对应计数 Δ>0。
 */
object StockDerivedProbe {
    /** 整个 StockScreen 组合函数重新执行的次数（只在函数体第一行 +1；证明「确实重组过」）。 */
    val recompositions = java.util.concurrent.atomic.AtomicInteger()
    val dividendTextBuilds = java.util.concurrent.atomic.AtomicInteger()
    val fundamentalsBuilds = java.util.concurrent.atomic.AtomicInteger()
    val tradingBuilds = java.util.concurrent.atomic.AtomicInteger()
    val volRatioBuilds = java.util.concurrent.atomic.AtomicInteger()
    val allNewsBuilds = java.util.concurrent.atomic.AtomicInteger()
    val distinctNewsBuilds = java.util.concurrent.atomic.AtomicInteger()
    val bookAsksBuilds = java.util.concurrent.atomic.AtomicInteger()
    val ohlcStripBuilds = java.util.concurrent.atomic.AtomicInteger()
    val intradayLegendBuilds = java.util.concurrent.atomic.AtomicInteger()
    val toneColorsBuilds = java.util.concurrent.atomic.AtomicInteger()

    fun reset() {
        recompositions.set(0)
        dividendTextBuilds.set(0)
        fundamentalsBuilds.set(0)
        tradingBuilds.set(0)
        volRatioBuilds.set(0)
        allNewsBuilds.set(0)
        distinctNewsBuilds.set(0)
        bookAsksBuilds.set(0)
        ohlcStripBuilds.set(0)
        intradayLegendBuilds.set(0)
        toneColorsBuilds.set(0)
    }

    fun snapshot(): Map<String, Int> = linkedMapOf(
        "recompositions" to recompositions.get(),
        "dividendText" to dividendTextBuilds.get(),
        "fundamentals" to fundamentalsBuilds.get(),
        "trading" to tradingBuilds.get(),
        "volRatio" to volRatioBuilds.get(),
        "allNews" to allNewsBuilds.get(),
        "distinctNews" to distinctNewsBuilds.get(),
        "bookAsks" to bookAsksBuilds.get(),
        "ohlcStrip" to ohlcStripBuilds.get(),
        "intradayLegend" to intradayLegendBuilds.get(),
        "toneColors" to toneColorsBuilds.get(),
    )
}

/**
 * 指数还是个股：指数 secid 是「市场.代码」，上证系列在市场 1 且代码 000xxx（1.000001 上证、1.000300 沪深300），
 * 深证系列在市场 0 且代码 399xxx（0.399001 深证成指、0.399006 创业板指）。
 * 个股 000001 平安银行在市场 0，所以不会误判成指数。
 */
/**
 * secid → 交易所（分时横轴的时段表按它取）。
 *
 * 港股 `116.*`、美股 `105.*`、期货 `113.*`，其余一律按 A 股（含转债/北交所——它们的
 * 交易时段与 A 股一致）。早先分时横轴写死 A 股 240 槽，美股 16:00 收盘会被画到 15:00。
 */
private fun clockMarketOf(secid: String): MarketClock.ClockMarket =
    com.ceres.ui.component.clockMarketOfSecid(secid)

// 港美按「股」、A 股按「手」的判据现在只在 `Common.kt` 的 `isShareUnit()` 里有**一份**
// （列表行、详情、指标页、图表量柱、分析文案共用它），这里不再复制。


/**
 * 是否指数 —— 判据收敛到数据层 `Units.kindOf`（2026-11-26 裁决：指数判据原来三份，
 * `StockScreen`/`QuantFilter`/`MetricsScreen` 各一套）。这里只做转调，不再自己按前缀猜。
 */
private fun isIndexSecid(secid: String): Boolean =
    com.ceres.data.units.Units.kindOf(secid) == com.ceres.data.units.SecurityKind.INDEX


internal fun displayNameOf(routeName: String, sourceName: String?): String? {
    val route = routeName.takeIf { it.isNotBlank() }
    val src = sourceName?.takeIf { it.isNotBlank() }
    return when {
        route == null -> src
        src == null -> route
        // 只剔除**除权类临时前缀**（XD/DR/XR）后再比长度：它们每天都有、且正是把名字挤掉末字的元凶。
        // 不剔的话「XD贵州茅」（5 字）会以"更长"为由盖掉路由名「贵州茅台」（4 字）—— 就是要修的截断。
        // 反过来 ST / *ST / N / S **不剔**：这些是状态变更（摘帽、戴帽、新股首日），必须能盖过旧路由名，

        stripNameMarkers(src).length > route.length -> src
        else -> route
    }
}

/**
 * 去掉**除权类**临时前缀（见 [displayNameOf]）。
 *
 * 只认 XD（除息）、DR（除权除息）、XR（除权）三种：它们每天贴、且会让名字别长一格。
 * ST / *ST / N / S 故意不在表里 —— 那是状态变更，得让源名赢。
 */
private val NameMarkers = listOf("XD", "DR", "XR")

internal fun stripNameMarkers(name: String): String {
    val n = name.trim()
    val hit = NameMarkers.firstOrNull { n.startsWith(it) && n.length > it.length } ?: return n
    return n.substring(hit.length)
}

/** 指数所属市场的中文名（副标题「指数 · 上证」用）。 */
private fun indexMarketName(secid: String): String = if (secid.substringBefore('.') == "1") "上证" else "深证"

/** 个股详情 — hero price, chart tabs, order book, fundamentals, news, sticky actions. */
@Composable
fun StockScreen(
    state: AppState,
    secid: String,
    name: String,
    initialPeriod: ChartPeriod? = null,
    // 预览定格：非 null 时把图表窗口固定在给定状态（离屏渲染无法做手势），真机为 null 即纯手势驱动
    previewVisibleBars: Int? = null,
    previewPan: Float = 0f,
    previewHasMore: Boolean = false,
    /**
     * 离屏预览：把十字光标钉在可见窗口第几根（null = 不显示）。离屏跑不了长按手势，
     * 只能靠这个参数把十字线画出来自查。
     */
    previewCrosshairIndex: Int? = null,
    /**
     * 上级列表（自选/板块/选股/预警/热力图）里的兄弟股票，用于左右滑动切股。
     * App.kt 负责按 `Route.Stock` 的来路算出这个列表并传进来。
     */
    siblings: List<Pair<String, String>> = emptyList(),
    /** 滑动切到列表第 index 只（只换 secid，周期与指标由页面自己保留）。 */
    onSwipeTo: (index: Int) -> Unit = {},
    /**
     * 已经滑到列表头/尾时的反馈：delta = -1 表示想往「上一只」（列表更靠前）滑但没有，
     * +1 表示想往「下一只」滑但没有。页面自己也会抖一记并弹提示，这个回调留给上层做埋点/音效。
     */
    onEdgeBounce: (delta: Int) -> Unit = {},
    /** 图表右上角「全屏」按钮：路由由 App.kt 负责，这里只把意图抛出去。 */
    onOpenFullScreen: (() -> Unit)? = null,
    previewShowTd: Boolean? = null,

    previewHotzone: Boolean = false,

    previewTradesOpen: Boolean = false,
) {
    StockDerivedProbe.recompositions.incrementAndGet()
    val pal = Pal.current
    var refreshTick by remember(secid) { mutableIntStateOf(0) }
    val plan = com.ceres.ui.component.LocalLayoutPlan.current
    val pullScope = rememberCoroutineScope()
    var pulling by remember { mutableStateOf(false) }
    val pullRefresh: () -> Unit = {
        pulling = true
        pullScope.launch {
            runCatching { state.repo.manualRefresh(listOf(secid)) }
            refreshTick++
            pulling = false
        }
    }
    // 个股所属市场的交易时段：详情/资金/量比/趋势的轮询档位、以及顶部时段标签都要用它。
    // 与分时横轴用的是同一份 clockMarketOf(secid)，避免两处判出不同市场。
    val clockMarket = clockMarketOf(secid)

    // 不该先看到一片骨架再"跳"成真实数字。seed 只当 initial，不进 key（进 key 会让切票多一次重组）。
    val detailSeed = remember(secid) { state.repo.cachedDetail(secid) }
    // 个股页走 detailRefresh 档（默认 10s，0 = 不自动刷新）；rememberLiveData 用的是全局
    // quoteRefreshSeconds，那是行情列表的档位，个股页跟着它会让「设置里的个股刷新间隔」变死键。

    // 拿不到（数据源还没实现页面级入口，或整体 Err）就回落到下面的逐项调用 —— 回落只发生在这一处，
    // 判定条件写在 ui/data/PageLoad.kt 里，四个页面共用同一套。
    val pageFetch = rememberPageFetch(
        repo = state.repo,
        caller = com.ceres.data.Caller.STOCK,
        market = com.ceres.data.MarketMode.of(secid),
        secids = listOf(secid),
        reason = "个股页首屏",
        refreshSeconds = DisplayPrefs.detailRefreshSeconds,
        refreshTick = refreshTick,
    )

    // 探针里 600519 就命中过）页面只剩标题与几块零散数据，而且**一句解释都没有**——
    // `GapReport` 只写日志不上屏。这里改用三态版取数，把 Err 原文带到界面。
    val detailState = rememberDataState<com.ceres.data.StockDetail?>(
        "detail:$secid:$refreshTick", detailSeed, DisplayPrefs.detailRefreshSeconds, market = clockMarket,
    ) {
        when (val r = state.repo.detail(secid)) {
            is Result.Ok -> Result.Ok(r.value as com.ceres.data.StockDetail?)
            is Result.Err -> Result.Err(r.message)
        }
    }
    val rawDetail: com.ceres.data.StockDetail? = detailState.value
    val rawDetailErr: String? = detailState.error
    // 港美资讯是个"分两处落"的坑：`PageBundle.news` 有值（`GlobalRepository` 的 news 腿真的取到了），
    // 但同一份 bundle 里的 `detail.news` 是 `emptyList()`（`GlobalRepository.kt` 港股美股的 detail() 只填
    // 行情/分时/K 线/公司资料，资讯留空）。页面只读 `detail.news`，于是 AAPL 明明有 8 条资讯却印出

    // 这里优先 bundle 的资讯腿，再退回 detail 自带的（A 股走后者）。
    val bundleNews = pageFetch.bundle?.news.orEmpty()
    // 港美这条路**根本没人为资讯发过请求**：`PagePlan.required(STOCK)` 里没有 NEWS 这一项，
    // 而港美 `detail()` 把 `news` 写死成 `emptyList()`（`GlobalRepository.kt` 那个 StockDetail）。
    // 于是"源明明有 8 条"被渲染成"近期没有相关资讯"——数据面没取，展示面说成"确实没有"。

    val ownNewsMarket = marketTag(secid) == "港" || marketTag(secid) == "美"
    val (ownNewsRaw, ownNewsErr) = rememberDataWithError(
        "news:$secid", emptyList<com.ceres.data.NewsItem>(),
        dataset = com.ceres.data.perf.DayPolicy.Dataset.NEWS,
    ) {
        if (ownNewsMarket) state.repo.news(secid, 20) else Result.Ok(emptyList())
    }
    val newsProblems = if (ownNewsErr != null) {
        mapOf(com.ceres.data.parts.Parts.NEWS.id to ownNewsErr)
    } else {
        emptyMap()
    }
    val ownNews: List<com.ceres.data.NewsItem> = ownNewsRaw


    // 契约 `newsPage(page, limit, secid)`：page 从 1 开始，**返回空列表 = 到尽头**（不是失败）；

    var newsPageNo by remember(secid) { mutableIntStateOf(1) }
    var extraNews by remember(secid) { mutableStateOf<List<com.ceres.data.NewsItem>>(emptyList()) }
    var newsMoreErr by remember(secid) { mutableStateOf<String?>(null) }
    var newsExhausted by remember(secid) { mutableStateOf(false) }
    var newsLoading by remember(secid) { mutableStateOf(false) }
    val newsScope = rememberCoroutineScope()
    val baseDetail = remember(pageFetch.bundle, rawDetail, ownNews) {
        val d = pageFetch.bundle?.detail ?: rawDetail
        val extra = (bundleNews + ownNews).distinctBy { it.id }
        if (d != null && d.news.isEmpty() && extra.isNotEmpty()) d.copy(news = extra) else d
    }
    // 骨架首帧：保留骨架显示直到网络刷新返回新数据。`refreshDetail` 绕过 skeletonGate 走真实网络七段；
    // 新结果没有 skeleton（网络帧），到达后整段替换本帧。刷新结果绑定到触发它的骨架时间戳，
    // 骨架换代/变成网络帧时旧刷新结果自动作废，不盖住后续页面轮询的新 `baseDetail`。
    var refreshedDetail by remember(secid) {
        mutableStateOf<Pair<Long, com.ceres.data.StockDetail>?>(null)
    }
    val skeletonAt = baseDetail?.skeleton?.at
    val detail = if (skeletonAt != null && refreshedDetail?.first == skeletonAt) {
        refreshedDetail!!.second
    } else {
        baseDetail
    }
    val skeletonPending: Set<String> = detail?.skeleton?.pending ?: emptySet()
    // key 用 baseDetail 的骨架时间：刷新结果写回后 key 不变，保证只触发一次。
    LaunchedEffect(secid, skeletonAt) {
        if (skeletonAt != null) {
            when (val r = refreshDetailFor(state.repo, secid)) {
                is Result.Ok -> (r.value as? StockDetail)?.let { refreshedDetail = skeletonAt to it }
                is Result.Err -> {
                    // 失败时保留骨架帧（不抹掉已有价格/五档），由页面轮询继续补取。
                    com.ceres.data.diag.RuntimeLog.event(
                        kind = com.ceres.data.diag.RuntimeLog.Kind.REQ,
                        api = "skeleton-wait",
                        detail = "个股 $secid 骨架首帧后的网络刷新失败：${r.message}",
                        ms = 0,
                    )
                }
            }
        }
    }
    // 注意 key 只认 initialPeriod、不认 secid：左右切股时 App 会把当前 Route.Stock 的 period

    // 参数为 null（App 没指定）时读设置页的「默认周期」；两者都变了才重置，预览定格依旧有效。
    val chartTag = marketTag(secid)
    var tab by remember(initialPeriod, DisplayPrefs.defaultPeriod, chartTag) {
        val want = initialPeriod ?: ChartPeriod.of(DisplayPrefs.defaultPeriod)
        mutableStateOf(if (want.availableFor(secid)) want else ChartPeriod.DAY)
    }



    // 要立刻跟着变（B7：原来 `remember {}` 无 key，只在首次组合读一次，改设置等于无效）。
    var overlay by remember(DisplayPrefs.mainOverlay) { mutableStateOf(OverlayMode.of(DisplayPrefs.mainOverlay)) }
    var sub by remember(DisplayPrefs.subIndicator) { mutableStateOf(SubIndicator.of(DisplayPrefs.subIndicator)) }
    // 九转/支撑阻力都是主图上的叠加标记，不属于指标选择，所以不进 DisplayPrefs（避免污染设置页）

    var showTd by remember(DisplayPrefs.showTd) { mutableStateOf(DisplayPrefs.showTd) }
    // 公司资料默认收起：一屏的信息密度已经很高，默认展开会把「相关资讯」推到第二屏
    var profileOpen by remember(secid) { mutableStateOf(false) }
    var showSr by remember(DisplayPrefs.srEnabled) { mutableStateOf(DisplayPrefs.srEnabled) }

    val rawQuote = detail?.quote?.takeIf { it.secid == secid }
    val security = com.ceres.ui.component.observeSecurity(secid, rawQuote)
    val referenceOnly = security?.referenceOnly(rawQuote) == true
    val noSession = security?.status?.blocksTrading == true
    // 旧报价只供参考；不能作为当日量额、涨幅、图表补值、股息率或预警初始价。
    val q = if (referenceOnly) rawQuote?.copy(price = 0.0, amount = 0.0, volume = 0.0) else rawQuote
    // CBG-2 页面数字 dump：抬头那三块数字（现价/昨收/涨幅）就是 C11 的"同一只票在两页同价"。
    // 抬头**不印**涨跌幅字段时按公式算 —— `Quote.pct` 与公式同源，但契约调试器要自己校验
    // 闭合，所以这里给 `formula` 口径：它验的正是 (price-prev)/prev 与 pct 是否一致。
    LaunchedEffect(q?.secid, q?.price, q?.prevClose, q?.pct, q?.stale) {
        val qq = q
        if (com.ceres.ui.data.PageDump.enabled && qq != null && qq.price > 0) {
            com.ceres.ui.data.PageDump.row(
                page = "stock",
                secid = qq.secid,
                price = qq.price,
                prevClose = qq.prevClose,
                pct = null,
                stale = qq.stale,
            )
        }
    }
    val isIndex = isIndexSecid(secid)
    // 主力资金：拿到就画，拿去不到（Result.Err / 该源没有这个字段）整张卡不渲染 ——
    // 资金数据错一个数量级比不显示更糟，绝不拿 0 元冒充「没有流入」。
    // 失败原因要留给界面（见下面的"资金动向不可用"那块）：以前一律写成「该数据源没有资金流」，

    val rawCapitalErr = remember { arrayOfNulls<String>(1) }
    val rawCapital = rememberLiveData<Capital?>("capital:$secid", null as Capital?, market = clockMarket) {
        when (val r = state.repo.capital(secid)) {
            is Result.Ok -> Result.Ok(r.value as Capital?)
            is Result.Err -> { rawCapitalErr[0] = r.message; Result.Ok(null) }
        }
    }
    val capital = pageFetch.bundle?.capital ?: rawCapital
    // 口径自检：只有当卡上是**厂商口径**（东财/新浪，都是按委托单汇总）时，才去看一眼同一天的**逐笔分档**
    // （成交口径），相对差 > 10% 就在小字后标一句「口径差异较大」。
    // 这是"如实呈现"，不是修正：不平均、不拿逐笔覆盖东财——一旦覆盖，卡里的数和来源标签就对不上。
    // 已在逐笔口径时不必再查（同一份数比它自己永远是 0 差异）；口径未知时不查（不知道该跟谁比）。
    // 只在 A 股（港美/指数没有逐笔全天）才发这一条请求（热 ~0.4s / 冷 ~1.3s）。
    val capitalCaliber = capital?.let { capitalCaliberOfCapital(it) } ?: CapitalCaliber.UNKNOWN
    val needCrossCaliber = capital != null && !isIndex && currencyCode(secid) == null &&
        (capitalCaliber == CapitalCaliber.EASTMONEY || capitalCaliber == CapitalCaliber.SINA)
    // 逐笔快照**一条请求两处用**（契约↔UI 门 2026-11-29）：
    //   ① 口径自检（厂商口径 vs 成交口径差 > 10% 标一句"口径差异较大"，原来只取 `mainNet`）；
    //   ② 资金卡里的「主买/主卖手数比」（`FlowSnapshot.buyRatioByLots`，数据层一直在算、
    //      探针在读，界面从没显示——它比金额比更抗高价股失真，见 `Model.kt:691`）。
    // 两处原本若各发一次，就是同一份逐笔拉两遍；这里只拉一次，谁用谁取字段。
    val needFlow = capital != null && !isIndex && currencyCode(secid) == null
    val flowSnap = rememberData<com.ceres.data.FlowSnapshot?>(
        "flow-snap:$secid",
        null as com.ceres.data.FlowSnapshot?,
        market = clockMarket,
    ) {
        if (!needFlow) {
            Result.Ok(null)
        } else {
            when (val r = state.repo.flowSnapshot(secid)) {
                is Result.Ok -> Result.Ok(r.value as com.ceres.data.FlowSnapshot?)
                // 拿不到就不提差异，卡片照常显示东财的数（不降级、不提示"未知"）。
                else -> Result.Err("逐笔口径不可用")
            }
        }
    }
    val crossCaliberMain: Double? =
        if (needCrossCaliber) flowSnap?.mainNet else null
    // 情绪打分与资金/趋势同源：都吃 detail 里的资讯标题，不额外发请求。
    val sentiment = remember(detail) { sentimentOf(detail?.news.orEmpty()) }

    // 量比 = 今日量 / 前 5 日均量。只取 6 根日线，命中本地缓存时几乎零成本。
    val volBase = rememberData(
        "volbase:$secid", state.repo.cachedBars(secid, 101).takeLast(6), DisplayPrefs.detailRefreshSeconds,
        market = clockMarket,
    ) {
        // 页面级整包已经取过 101/240 的日K：对得上班次就直接用（省一次请求），
        // `barsFor` 会在周期/条数对不上时返回 null ⇒ 回落逐项调用。
        pageFetch.bundle?.barsFor(secid, 101, 6)?.let { com.ceres.data.Result.Ok(it) }
            ?: state.repo.bars(secid, 101, 6)
    }.chronological()
    // ── A-06：个股页派生值的字段级记忆 ─────────────────────────────────────────────
    // 现状代价（改前）：下面这些值原来在 LazyColumn 的 DSL 里现算 —— 每次重组（2s 报价刷新或
    // 任何一次页面重组）都会重跑 8–14 次 `String.format`、新建 3 个 List（fundamentals / trading /
    // allNews）、一次 `distinctBy`、一次 `asReversed` 视图与数段 `AnnotatedString`。
    // 改后：每个派生只按它真正读到的字段做 key —— 字段不变就不重算；价格/涨跌这些高频字段只
    // 影响必须跟着变的那些（如股息率）。计数进 `StockDerivedProbe`（探针 `StockDerivedProbe.kt`）。
    val secTag = chartTag                       // marketTag(secid)；chartTag 只随 secid 变（见上方 chartTag）
    val ccSuffix = remember(secid) { currencyCode(secid) }
    val isFutures = secTag == "期"
    // 股息率：数据层只给「每股分红 + 会计年度」，率必须用**现价**现算 —— 缓存里存率会和屏幕上的
    // 价格对不上（每秒钟都在变）。所以 key 含 q?.price（现价变 → 率变 → 文案变）；其余字段
    // （pe/pb/涨跌停/换手/振幅/股息口径）盘中不变，不随 2s 报价刷新重算。
    val dps = detail?.dividendPerShare ?: 0.0
    val dividendYear = detail?.dividendYear ?: 0
    val dividendKnown = detail?.dividendKnown == true && !referenceOnly && q?.hasPrice == true
    val dividendYield = remember(dividendKnown, dps, q?.price) {
        if (dividendKnown && dps > 0 && q != null && q.price > 0) dps / q.price * 100.0 else null
    }
    // key：dividendYield（现价变才变）, dividendKnown
    val dividendText = remember(dividendYield, dividendKnown) {
        StockDerivedProbe.dividendTextBuilds.incrementAndGet()
        when {
            dividendYield != null -> String.format(java.util.Locale.US, "%.2f%%", dividendYield)
            dividendKnown -> "0.00%"
            else -> "—"
        }
    }
    // 年度比「去年」还老 = 披露过但近年没现金分红（万科A、不少周期股）；
    // 这一年也正好是股民会怀疑"这率还能不能用"的那一年，所以必须标出来。
    // key：dividendKnown, dividendYear, dps（年度提示/每股分红文案）
    val dividendNote = remember(dividendKnown, dividendYear, dps) {
        when {
            // 拿不到年度也要说清楚"这个率是最近一个已实施年度的"，不能只留一个裸百分比
            // （数据侧在"只在中期分过红/次新股"时会退化成 year=0）。
            dividendKnown && dividendYear <= 0 && dps > 0 ->
                "股息率按最近一个已实施年度分红计算（年度未标注）"
            !dividendKnown || dividendYear <= 0 -> null
            else -> {
                if (DERIVED_YEAR - dividendYear > 1) {
                    "股息率按 $dividendYear 年度分红计算，此后未分红"
                } else {
                    "股息率按 $dividendYear 年度分红（每股 ${dpsText(dps)} 元）计算"
                }
            }
        }
    }
    // 港美的市值是原币种：裸「4.98万亿」会被读成人民币（AAPL 是 USD，差 7 倍）
    // 期货没有市值/市盈率/市净率这三类股票的估值字段（制度上没有）：
    // 真源这几项恒 0，本来就进不来；但 mock 会凭空造出来，于是样张上会出现
    // 「螺纹钢主力 市盈率TTM 19.8」这种一眼假的数（2026-11-26 读图发现）。
    // key（字段级）：q?.marketCap / q?.floatCap / q?.pe / q?.pb、dividendKnown、dividendYield、
    // dividendText（港元/美元限制的股息率格）、secTag（港/美判定）、isFutures。
    val fundamentals = remember(
        q?.marketCap, q?.floatCap, q?.pe, q?.pb,
        dividendKnown, dividendYield, dividendText, secTag, isFutures,
    ) {
        if (q == null || isFutures) emptyList() else buildList {
            StockDerivedProbe.fundamentalsBuilds.incrementAndGet()
            if (q.marketCap > 0) add("总市值" to formatAmount(q.marketCap))
            if (q.floatCap > 0) add("流通市值" to formatAmount(q.floatCap))
            // PE 三态：>0 数值 / <0 真亏损（东财 f9 可能为负，实测 1.688180 = -134.49）/
            // ==0 该源不给这一列（`Quote.pe` 的 0 是"没有"）。0 印「—」而不是不占格：

            if (q.pe != 0.0) {
                // 与 Metrics 页同口径：`q.pe` = 主源 f9 = 市盈率(动)，备用腿才补 TTM，
                // 同一格可能混两种口径，所以标签不写 TTM（r3s-23 / 第二轮 m-1 同型未落地处）。
                add("市盈率" to if (q.pe > 0) String.format(java.util.Locale.US, "%.1f", q.pe) else "亏损")
            }
            if (q.pb > 0) add("市净率" to String.format(java.util.Locale.US, "%.2f", q.pb))
            // 只有「查到了」才占一个格子：查不到时占位会让人以为这票 0% 分红。
            // 港美再收紧一档（2026-11-26 lead 裁决）：那边腿常常把「没这个字段」报成
            // `dividendKnown = true + 每股分红 0`（AAPL 就出现过一次 `股息率 0.00%`），
            // 而 0.00% 读起来是"这票不分红"——与事实相反。所以港美只在**真算出收益率**
            // （每股分红 > 0 且价格 > 0）时才占这一格，算不出就整格不占位。
            val divCellAllowed = dividendKnown && (
                dividendYield != null || (secTag != "港" && secTag != "美")
                )
            if (divCellAllowed) add("股息率" to dividendText)

        }
    }
    // key（字段级）：q?.limitUp / q?.limitDown / q?.amplitude / q?.turnover、
    // q?.openInterest / q?.settle（期货两格）、isFutures、secTag、referenceOnly。
    val trading = remember(
        q?.limitUp, q?.limitDown, q?.amplitude, q?.turnover,
        q?.openInterest, q?.settle, isFutures, secTag, referenceOnly,
    ) {
        if (q == null || referenceOnly) emptyList() else buildList {
            StockDerivedProbe.tradingBuilds.incrementAndGet()
            if (q.limitUp > 0) add("涨停价" to formatPrice(q.limitUp))
            if (q.limitDown > 0) add("跌停价" to formatPrice(q.limitDown))
            if (q.amplitude > 0) add("振幅" to String.format(java.util.Locale.US, "%.2f%%", q.amplitude))
            // 期货没有换手率这个字段（制度上没有），腿就算给了数也不能信；
            // 这一格与下方「期货没有换手率与涨跌停」的说明必须一致，否则一屏里两处口径打架。
            if (q.turnover > 0 && secTag != "期") {
                add("换手率" to String.format(java.util.Locale.US, "%.2f%%", q.turnover))
            }
            // ── 期货专属两格（2026-11-26 数据层新增 `openInterest` / `settle`）──
            // 持仓量=收盘后还留着多少手，与「成交量=今天成交多少手」是两个概念，所以分两格。
            // 结算价 0 表示该源没给（连续合约盘中确实不提供），这时写「—」并另起一行解释，
            // 绝不印 `0.00`——那个 0 会被读成"结算价为零"，比不显示更糟。
            // 持仓量用**全数字 + 千分位**（`Units.fmtAmountFull` 就是这个格式）：

            // 缩成「111.60万手」就四舍五入了（真值 1,115,963 手）。
            // 期货这两格**固定占位**：腿没给就写「—」，不能因为 0 就把格子抽掉
            // （否则期货详情会掉进"只有一格"的薄卡，而薄卡又会把「—」念成「仅有结算价 —」）。
            if (isFutures) {
                add("持仓量" to if (q.openInterest > 0) {
                    com.ceres.data.units.Units.fmtAmountFull(q.openInterest) + " 手"
                } else {
                    "—"
                })
                add("结算价" to if (q.settle > 0) {
                    com.ceres.data.units.Units.fmtPrice(
                        q.settle, com.ceres.data.units.SecurityKind.FUTURES,
                    )
                } else {
                    "—"
                })
            } else if (q.openInterest > 0) {
                add("持仓量" to com.ceres.data.units.Units.fmtAmountFull(q.openInterest) + " 手")
            }
        }
    }
    // 量比 = 今日量 / 前 5 日均量（只跟 volBase 有关，不随 2s 报价刷新重算）
    val volRatio = remember(volBase) {
        StockDerivedProbe.volRatioBuilds.incrementAndGet()
        volumeRatio(volBase)
    }
    // 相关资讯 = detail.news + 翻页追加；去重列表也一起记忆（原来每次重组 distinctBy 一次）
    val allNews = remember(detail?.news, extraNews) {
        StockDerivedProbe.allNewsBuilds.incrementAndGet()
        (if (detail != null) detail.news else emptyList()) + extraNews
    }
    val distinctNews = remember(allNews) {
        StockDerivedProbe.distinctNewsBuilds.incrementAndGet()
        allNews.distinctBy { it.id }
    }
    // 卖盘倒序视图（原来每次重组 `book.asks.asReversed()` 新建一个视图）
    val bookAsksDesc = remember(detail?.book) {
        StockDerivedProbe.bookAsksBuilds.incrementAndGet()
        detail?.book?.asks?.asReversed() ?: emptyList()
    }
    // 趋势分析卡只挂日K/周K/月K：分时与五日看的是当天走势，多空结论没有意义。
    // 与 KLineBlock 用同一个 key+limit，命中同一份数据，不额外发请求。
    // B-013：趋势分析必须**用它自己那个周期**的 K 线。原来固定 101（日线），
    // 于是切到周K/月K时卡片仍是日线结论（支撑位/结构全是日线尺度），标题也不说周期。
    val trendLabel = when (tab) {
        ChartPeriod.DAY -> "日K"
        ChartPeriod.WEEK -> "周K"
        ChartPeriod.MONTH -> "月K"
        else -> null
    }
    val trendBars = if (trendLabel != null) {
        rememberData("bars:$secid:${tab.klt}:240", emptyList<Bar>(), DisplayPrefs.detailRefreshSeconds, market = clockMarket) {
            pageFetch.bundle?.barsFor(secid, tab.klt, 240)?.let { com.ceres.data.Result.Ok(it) }
                ?: state.repo.bars(secid, tab.klt, 240)
        }
            .chronological()
    } else {
        emptyList()
    }
    val trendSr = remember(trendBars, DisplayPrefs.srEnabled, DisplayPrefs.srLevels, DisplayPrefs.srBinWidth) {
        if (DisplayPrefs.srEnabled && trendBars.size >= 60) supportResistance(trendBars, srConfigFromPrefs()) else emptyList()
    }
    val verdict = remember(trendBars, trendSr, DisplayPrefs.paEnabled, DisplayPrefs.paSensitivity) {
        if (DisplayPrefs.paEnabled) analyzeTrend(trendBars, trendSr) else null
    }
    val watching = state.isWatching(secid)
    // 「分析」按钮的状态：已在分析列表里就显示"分析中"（点一次仍然重新开跑，方便刷新结论）
    val inAnalysis = state.isInAnalysis(secid)

    // 切股：只在左右边缘 24dp 里拦截横向拖动。不用 HorizontalPager 整页滑 ——
    // 图表自己就要吃横向拖动（平移/十字光标），整页滑会把两个手势搅在一起。
    val curIdx = remember(siblings, secid) { siblings.indexOfFirst { it.first == secid } }

    // 越界提示只活 1.2 秒：手势区与顶栏都不该被这行字长期占位

    var groupPicker by remember(secid) { mutableStateOf(false) }
    var edgeHint by remember { mutableStateOf<String?>(null) }
    // 反向通道：个股页不知道"这一只缺了分时/日K/资金"，只知道 detail 里哪段是空的。
    // 只在**真的缺**时报（`detail` 有、但某段 null），齐全时一个字都不喊 ——
    // 否则每帧都报一次，后端只能靠节流兜着，等于把界面变成放大器。
    // 键带上 detail 与 secid：切股或 detail 换代时重报一次，块内状态变化不重复触发。
    LaunchedEffect(secid, detail, rawCapital) {
        val d = detail
        val sym = com.ceres.data.MarketMode.of(secid)
        if (d == null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.STOCK, sym, "detail", have = 0, why = "个股详情整段没拿到",
            )
        } else {
            val sk = d.skeleton
            if (sk != null) {
                // 骨架 pending 只是"还没补到"，记为骨架等待（诊断行），**不算真实缺口**。
                com.ceres.data.diag.RuntimeLog.event(
                    kind = com.ceres.data.diag.RuntimeLog.Kind.REQ,
                    api = "skeleton-wait",
                    detail = "个股 $secid 骨架首帧：已有[${sk.present.joinToString(",")}] 等待补取[${sk.pending.joinToString(",")}]",
                    ms = 0,
                )
            }
            val pending = sk?.pending ?: emptySet()
            if (d.trends.isEmpty() && SkeletonFrame.TRENDS !in pending) {
                com.ceres.ui.data.GapReport.segment(
                    com.ceres.data.Caller.STOCK, sym, "trends", have = 0, why = "详情里没有分时",
                )
            }
            if (d.bars.isEmpty() && SkeletonFrame.BARS !in pending) {
                com.ceres.ui.data.GapReport.segment(
                    com.ceres.data.Caller.STOCK, sym, "bars", have = 0, why = "详情里没有日K",
                )
            }
        }
        if (rawCapital == null) {
            com.ceres.ui.data.GapReport.segment(
                com.ceres.data.Caller.STOCK, sym, "capital", have = 0, why = "资金流出不来",
            )
        }
    }
    LaunchedEffect(edgeHint) {
        if (edgeHint != null) {
            delay(com.ceres.ui.component.DisplayThresholds.EDGE_HINT_MS)
            edgeHint = null
        }
    }
    fun swipeTo(step: Int) {
        if (siblings.size < 2 || curIdx < 0) return
        val target = curIdx + step
        if (target !in siblings.indices) {
            com.ceres.ui.data.Haptics.heavy()
            onEdgeBounce(step)
            edgeHint = if (step < 0) "已经是第一只" else "已经是最后一只"
            return
        }
        com.ceres.ui.data.Haptics.click()
        onSwipeTo(target)
    }

    // 切股的 120ms 位移淡入：用 Animatable 只驱动一个图层（graphicsLayer 单独成层），
    // 不动任何状态，所以整页不会为此重组；动画期间也不阻塞新页面的数据请求。
    val swipeShift = remember { Animatable(0f) }
    var lastSwipeIdx by remember { mutableIntStateOf(curIdx) }
    LaunchedEffect(curIdx) {
        val dir = if (curIdx >= 0 && lastSwipeIdx >= 0) (curIdx - lastSwipeIdx).coerceIn(-1, 1) else 0
        lastSwipeIdx = curIdx
        if (dir != 0) {
            // 往列表后面切（dir>0）时新页从右侧滑入，往前面切则从左侧滑入
            swipeShift.snapTo(-dir * 18f)
            swipeShift.animateTo(0f, tween(120))
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .widthIn(max = OsMetrics.contentMaxWidth)
                .fillMaxSize()
                .graphicsLayer {
                    translationX = swipeShift.value * density
                    alpha = 1f - (abs(swipeShift.value) / 72f)
                }
                .statusBarsPadding(),
        ) {
            // ── top bar
            // 切票手势（1.9.7）：从"整页横滑"收到"标题栏中间空白区"。
            // 为什么：整页横滑与图表平移、十字光标长按、周期 chip 横滚、资讯列表横滚全都抢手势，

            // 三个可点件，名称右侧那片空白本来没有任何交互，拿它当热区既不误触也不丢功能。
            // 高度按 56dp 给（含上下 padding），比跟着文字走的 ~40dp 好按；上下越界到 48–56dp 不拦 LazyColumn。
            val canNav = siblings.size > 1 && curIdx >= 0
            val navHintPx = with(androidx.compose.ui.platform.LocalDensity.current) { 6.dp.toPx() }
            // 拖动中的横向累计位移（px）：既用来判松手方向，也用来让标题轻微跟着手指走，给"手在生效"的反馈
            var navDrag by remember { mutableFloatStateOf(0f) }
            var navDragging by remember { mutableStateOf(false) }
            Row(
                // 固定 56dp：这里不能写 heightIn(min) + 子项 fillMaxHeight —— Row 的高度约束是"最多整屏"，
                // 子项 fillMaxHeight 会把这一行撑成整屏高，下面的 LazyColumn 直接被挤没（实拍踩过）。
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { state.back() }) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            // 只有 24dp 以内的轻推，晃动的量说明"手势被吃到了"，但不会让文字跳走
                            translationX = (navDrag * 0.35f).coerceIn(-24f * density, 24f * density)
                        }
                        .then(
                            if (!canNav) Modifier else Modifier
                                .semantics { contentDescription = "左右滑动切换股票" }
                                .pointerInput(siblings, curIdx) {
                                    val threshold = 24.dp.toPx()
                                    val flingVelocity = 800.dp.toPx()
                                    val tracker = VelocityTracker()
                                    var total = 0f
                                    fun commit(step: Int) {
                                        navDrag = 0f
                                        navDragging = false
                                        if (step != 0) swipeTo(step)
                                    }
                                    detectHorizontalDragGestures(
                                        onDragStart = { offset ->
                                            total = 0f
                                            navDrag = 0f
                                            navDragging = true
                                            tracker.resetTracking()
                                            tracker.addPosition(offset.x.toLong(), offset)
                                        },
                                        onDragCancel = {
                                            navDrag = 0f
                                            navDragging = false
                                        },
                                        onDragEnd = {

                                            val vx = tracker.calculateVelocity().x
                                            val step = when {
                                                abs(total) >= threshold -> if (total > 0) -1 else 1
                                                abs(vx) >= flingVelocity -> if (vx > 0) -1 else 1
                                                else -> 0
                                            }
                                            commit(step)
                                        },
                                    ) { change, delta ->
                                        total += delta
                                        navDrag = total
                                        tracker.addPosition(change.uptimeMillis, change.position)
                                    }
                                },
                        ),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            // 标题回退链：**路由已知名（name 参数）优先** → 行情 name → 公司资料全称 → 代码。
                            // r7s-07：TDX 的名字字段是 16 字节 GBK，除权日的「XD贵州茅台」会从第 6 个字起


                            // 所以默认用它；**源名只在更长时覆盖**（正是为了补上被截断的尾巴）。
                            // R11：统一出口（路由名 → 归档 → 源名），归档里更全的名字优先，
                            // 否则原样显示源名；`displayNameOf` 仍是它的纯函数内核（探针在断言）。
                            com.ceres.ui.data.NameArchive.display(secid, q?.name, name)
                                ?: name.takeIf { it.isNotBlank() }
                                ?: detail?.profile?.fullName?.takeIf { it.isNotBlank() }
                                // 第四级：本地缓存里上次拿到的名字（首页/自选点进来时通常已有）
                                ?: state.repo.cachedDetail(secid)?.quote?.name?.takeIf { it.isNotBlank() }
                                // 第五级：市场默认自选里的中文名（期货/港股这类腿只回 secid 的时候，
                                // 从自选点进来有 name，但从搜索结果或重启恢复路由进来只有 secid ——
                                // 2026-11-25 期货轮值样张里标题曾直接显示「113.rbm」）
                                ?: MarketMode.nameHint(secid)?.takeIf { it.isNotBlank() }
                                ?: secid.substringAfter('.'),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        // 名称旁挂一枚市场小标（沪/深/北/三板/港/美/期/指）：整页只在这一处标，
                        // 免得每个卡片都挂一枚小药丸，反而看不出重点。
                        marketTag(secid)?.let {
                            Spacer(Modifier.width(5.dp))
                            MarketBadge(it)
                        }
                    }
                    Text(

                        // 手指正在标题栏拖动时，这行临时换成切票提示：热区是不可见控件，

                        when {
                            navDragging && abs(navDrag) > navHintPx -> "← 上一只 · 下一只 →"
                            isIndex -> "指数 · ${indexMarketName(secid)}"
                            else -> q?.code ?: ""
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (navDragging) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 调试热区高亮：`debug-` 前缀打开，只在预览/联调时出现
                if (previewHotzone) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            // 只描边不填色：填色会把「股票名/代码」压灰，调试图反而看不清热区里的内容
                            .border(1.5.dp, pal.accent, OsShapes.thumb),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Row(
                            Modifier
                                // 药丸挂在热区框下沿外侧：贴在框内会把「600519」这行副标题压掉，
                                // 调试图反而看不出热区里到底是什么（深/浅两张实拍都这样）。
                                .offset(y = 11.dp)
                                .background(pal.accent.copy(alpha = 0.9f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                if (canNav) "← 滑动切票热区 56dp →" else "← 切票热区 56dp（无兄弟列表）→",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.surface,
                            )
                        }
                    }
                }
                }
                IconButton(
                    onClick = {
                        // 星标翻转＝一次成功/取消的状态改变：轻点档（同 CLICK）
                        com.ceres.ui.data.Haptics.click()
                        state.toggleWatch(secid)
                    },
                    // 无障碍：按钮要能自述状态（读屏会念「移出自选，已加入自选」）。
                    // 只改语义，不动图标/颜色/点击逻辑。
                    modifier = Modifier.semantics {
                        contentDescription = if (watching) "移出自选" else "加入自选"
                        stateDescription = if (watching) "已加入自选" else "未加入自选"
                    },
                ) {
                    Icon(
                        imageVector = if (watching) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                        contentDescription = null,
                        tint = if (watching) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            // 下拉刷新（B-117）：个股页失败/空态文案写着"下拉刷新或稍后再试"，此前没有手势。
            PullRefreshHost(isRefreshing = pulling, onRefresh = pullRefresh, modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize(),
                // 底部留 96dp：底栏是浮动药丸，内容（关键指标/资讯）不能被它压住
                // 128dp：底部粘性操作条（56dp）+ 安全区 + 半个卡片高，否则五档最后一行会被压住
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 128.dp),
            ) {
                // A-02 保活页旧数据契约：个股页被单槽保活（或切后台）回来时，先显示的是离开前的旧值；
                // 在恢复后的首轮刷新成功之前（DataState.stale）必须同屏说清「旧数据 + 数据时间」，
                // 不能拿旧价当新价。quoteAt == 0 是 TDX 协议无时间戳，不编钟点；刷到新值立刻消失。
                if (detailState.stale) {
                    item("resume-stale") {
                        val quoteAt = q?.quoteAt ?: 0L
                        val stamp = remember(quoteAt) {
                            if (quoteAt > 0) {
                                java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(quoteAt))
                            } else {
                                null
                            }
                        }
                        Text(
                            if (stamp != null) "旧数据 · 更新于 $stamp · 正在刷新…" else "旧数据 · 正在刷新…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
                        )
                    }
                }
                item {
                    if (security != null) {
                        val label = security.summary(rawQuote)
                        if (label.isNotEmpty()) Text(label, style = MaterialTheme.typography.titleMedium,
                            color = if (security.risk != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        if (referenceOnly) {
                            val reference = security.referencePrice(secid, rawQuote)
                                ?: if (security.status?.kind == com.ceres.data.status.SecurityKind.PRE_IPO) null
                                else volBase.lastOrNull { it.close.isFinite() && it.close > 0.0 }?.close
                            Text(reference?.let { "参考价 ${formatPrice(it)} · 非实时" } ?: "暂无报价 —",
                                style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val evidence = security.evidence()
                        if (evidence.isNotEmpty()) Text(evidence, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (q != null && !referenceOnly) HeroBlock(q, state, isIndex, secid)
                    Spacer(Modifier.height(14.dp))
                }

                // 骨架首帧必须自报家门：只靠 Quote.stale 的「缓存」标签说不清"这一帧只有价格/五档"。
                // 骨架到达即显示，网络刷新成功（detail.skeleton == null）后自动消失。
                detail?.skeleton?.let { sk ->
                    item("skeleton-frame") {
                        SkeletonFrameBanner(sk)
                        Spacer(Modifier.height(10.dp))
                    }
                }



                if (rawDetail == null && rawDetailErr != null) {
                    item("detail-missing") {
                        com.ceres.ui.component.CapabilityNote(
                            title = "这一只的详情这次没取到",
                            detail = rawDetailErr + "。分时/K 线/资金流是各自单独取的，它们能出来就说明页面没跳错；" +
                                "详情这一整包会在下一次刷新时再取，源恢复后会自动补上。",
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }

                item {
                    // 周期行 + 右侧固定的全屏按钮：按钮必须钉住（不能塞进横向滚动里，

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f)) {
                            ChipRow(
                                options = ChartPeriod.entries.filter { it.availableFor(secid) },
                                selected = tab,
                                label = { it.label },
                                onSelect = { tab = it },
                            )
                        }
                        if (!noSession || tab.isKline) IconButton(
                            onClick = onOpenFullScreen ?: { state.push(Route.ChartFull(secid, name, tab)) },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                Icons.Filled.Fullscreen,
                                contentDescription = "全屏看图表",
                                tint = pal.axis,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (tab.isKline) {
                        ChipRow(
                            options = OverlayMode.entries,
                            selected = overlay,
                            label = { it.label },
                            onSelect = {
                                overlay = it
                                DisplayPrefs.mainOverlay = it.name
                                DisplayPrefs.save()
                            },
                            prefix = "主图",
                            trailing = {
                                ChipPill("九转", showTd) {
                                    showTd = !showTd
                                    DisplayPrefs.showTd = showTd
                                    DisplayPrefs.save()
                                }
                                Spacer(Modifier.width(6.dp))
                                ChipPill("支撑阻力", showSr) {
                                    showSr = !showSr
                                    DisplayPrefs.srEnabled = showSr
                                    DisplayPrefs.save()
                                }
                            },
                        )
                        Spacer(Modifier.height(4.dp))
                        ChipRow(
                            options = SubIndicator.entries,
                            selected = sub,
                            label = { it.label },
                            onSelect = {
                                sub = it
                                DisplayPrefs.subIndicator = it.name
                                DisplayPrefs.save()
                            },
                            prefix = "副图",
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    if (noSession && !tab.isKline) {
                        com.ceres.ui.component.CapabilityNote(
                            title = "当前没有交易时段数据",
                            detail = "不展示旧分时、盘口和逐笔成交。历史行情可切换到日 K 查看。",
                            compact = true, modifier = Modifier.fillMaxWidth(),
                        )
                    } else ChartArea(
                        // 大屏主图高度（B-107）：按 LayoutPlan 的宽高比上限反算，手机不受影响（见 chartHeightFor）。
                        chartHeight = chartHeightFor(
                            plan.contentMaxWidth - 32.dp,
                            plan,
                        ),
                        state = state,
                        secid = secid,
                        bundle = pageFetch.bundle,
                        tab = tab,
                        problems = detail?.problems ?: emptyMap(),
                        skeletonPending = skeletonPending,
                        overlay = overlay,
                        sub = sub,
                        showTd = previewShowTd ?: showTd,
                        showSr = showSr,
                        prevClose = q?.prevClose ?: 0.0,
                        quoteAmount = q?.amount ?: 0.0,
                        quoteHands = q?.let { saneHands(it) } ?: 0.0,
                        // 只在**快照完整**时核对（r7s-04 的误报守卫）：港股这张样张的快照缺
                        // 昨收/成交量/成交额，`high` 只是等于现价的占位值，拿它对账会把正常分时
                        // 报成"两条腿不一致"。成交额 > 0 是"这份快照真取到了"最便宜的判据。
                        quoteHigh = q?.takeIf { it.amount > 0 && it.high > 0 }?.high ?: 0.0,
                        quotePrice = q?.takeIf { it.amount > 0 && it.price > 0 }?.price ?: 0.0,
                        // 分时量的量纲：数据层在 `Quote.volumeUnit` 里申报，图表只按它格式化（B11）。
                        // 缺省**按市场**兜底（r7s-05）：港股/美股是股，A 股/转债是手。
                        // 以前缺省一律 HANDS，港股快照一旦缺量字段（本次样张成交量就是「—」），
                        // 分时量轴那串"股"就被印成「手」——同一页两个单位，读者没法对账。
                        // 港美**一律**股：这两个市场的源给的就是股（`Quote.volumeUnit` 也这么申报），
                        // 但快照腿降级时（本次样张成交量/成交额都是「—」）会把单位带成缺省的手，
                        // 于是分时量轴印「手」而 hero 印「股」。按市场钉死比信一份降级快照可靠。
                        volumeUnit = if (com.ceres.ui.component.isShareUnit(secid)) VolumeUnit.SHARES
                        else (q?.volumeUnit ?: VolumeUnit.HANDS),
                        previewVisibleBars = previewVisibleBars,
                        previewPan = previewPan,
                        previewHasMore = previewHasMore,
                        previewCrosshairIndex = previewCrosshairIndex,
                    )
                    Spacer(Modifier.height(16.dp))
                }

                // 盘口只在真有五档时出现：指数（1.000001 等）没有买卖盘，
                // 硬渲染就是一张「卖5—…买5—」的空卡，整块跳过
                val book = detail?.book
                // isIndex 这一层是**防御性**的：数据层已经拒发（`HybridRepository.book` 对指数返 Err），
                // 但旧版本写进磁盘/缓存的 StockDetail 里仍带着那份伪五档（bid1=447003.12），
                // 升级后第一次打开指数页会命中旧缓存 —— 界面这层必须自己也能拦住。
                if (!noSession && !isIndex && book != null && (book.bids.isNotEmpty() || book.asks.isNotEmpty())) {
                    item {
                        OsCard(Modifier.fillMaxWidth()) {
                            Row {
                                OrderBookSide(bookAsksDesc, "卖", pal.down, descending = true, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(14.dp))
                                OrderBookSide(book.bids, "买", pal.up, descending = false, modifier = Modifier.weight(1f))
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                }
                // 没有五档时必须说话（2026-11-28 港美期货专项 T1）：
                // 港美期货的 `book()` 恒 Err、`detail().book` 是 null，旧写法整块不渲染 ——

                // 能力差异（港美期）与取数失败（A 股这一轮没拿到）文案不同，且**都不给重试**：
                // 能力差异重试必然同样结果；取数失败由页面自动刷新兜。
                if (!noSession && !isIndex && (book == null || (book.bids.isEmpty() && book.asks.isEmpty()))) {
                    val (capTitle, capDetail) = bookCapabilityCopy(secid)
                    item("book-capability") {
                        SectionHeader("五档盘口")
                        com.ceres.ui.component.CapabilityNote(
                            title = capTitle,
                            detail = capDetail,
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(16.dp))
                    }
                }

                // 逐笔成交整块（含"没拿到也要说话"的分支）抽成 LazyListScope 扩展：
                // 这个 composable 已经很大，IR lowering 曾在它上面 OOM（GC overhead limit），
                // 把可选区块搬出去既减小栈、也让这段有自己的作用域。
                if (!noSession) tradesSection(
                    secid = secid,
                    isIndex = isIndex,
                    clockMarket = clockMarket,
                    detail = detail,
                    skeletonPending = skeletonPending,
                    previewTradesOpen = previewTradesOpen,
                    pal = pal,
                )

                // 关键指标派生（dps/股息率/股息率脚注/fundamentals/trading）已上移到 StockScreen 体内，
                // 按字段级 key remember（A-06）：同输入重组不重建、2s 报价刷新不重跑 String.format。
                if (fundamentals.isNotEmpty() || trading.isNotEmpty()) {
                    item {
                        SectionHeader(
                            "关键指标",
                            trailing = {

                                Text(
                                    "详情 ›",
                                    color = pal.accent,
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier
                                        .clip(OsShapes.thumb)
                                        .clickable { state.push(Route.Metrics(secid, name)) }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            },
                        )

                        OsCard(
                            Modifier.fillMaxWidth(),
                            onClick = { state.push(Route.Metrics(secid, name)) },
                        ) {
                            // 四列固定栅格：加了「股息率」之后基本面能到 5 格，
                            // 全塞一行会把「市盈率TTM 24.1」挤成两行（1080 宽实测），所以按 4 个换行、空位补 Spacer。
                            if (fundamentals.isNotEmpty()) {
                                fundamentals.chunked(4).forEach { line ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        line.forEach { (label, value) ->
                                            // 只有金额三格（总市值/流通市值/股息率不是金额，股息率单独看）
                                            StatCell(
                                                label, value, Modifier.weight(1f),
                                                // 币种后缀**不加在市值格上**（2026-11-27 美股实拍）：
                                                // 「5.18万亿 USD」在 1/4 栏宽里被裁成「5.18万亿 US」，
                                                // 而卡上方已有一行「币种 USD · 按美元原价显示」——
                                                // 同一个事实说两遍，第二遍还把数字挤坏。
                                                suffix = ccSuffix?.takeIf {
                                                    label == "成交额" || label == "净流入"
                                                },
                                            )
                                        }
                                        repeat(4 - line.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                            // 52 周高低单独一行：它是"高 / 低"两个数（`633.70 / 343.20`），
                            // 塞进 4 列栅格会被省略成「633.70 / …」（live-hk 实拍）。
                            // 两个都 > 0 才画；任一为 0 = 这条腿没给（指数/期货恒 0），整行不占位。
                            // 只给港美加（lead 2026-11-26 范围：港美详情补这一格）。
                            // A 股这边本来就有「振幅/换手」等一套格子，多一格会挤动既有排版。
                            if (q != null && (marketTag(secid) == "港" || marketTag(secid) == "美") &&
                                q.weekHigh52 > 0 && q.weekLow52 > 0
                            ) {
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val hi = com.ceres.data.units.Units.fmtPriceFor(secid, q.weekHigh52)
                                    val lo = com.ceres.data.units.Units.fmtPriceFor(secid, q.weekLow52)
                                    StatCell("52 周高低", "$hi / $lo", Modifier.weight(1f))
                                    Spacer(Modifier.weight(1f))
                                    // 2026-11-29（契约↔UI 门首轮）：`StockDetail.high252d/low252d/offHighPct`
                                    // 数据层一直在算（`GlobalRepository.kt:1531`），界面却只读源声称的
                                    // `Quote.weekHigh52`，「距离 52 周高点 -12%」这一格从来没上过屏——
                                    // 而 `Model.kt:545-560` 的注释明确要求"两个口径分开、不许混用"。
                                    // 放在同一行右半：同屏对照"我们自己算的 252 日"与"源声称的 52 周"。
                                    // 只在两者**数值确实不同**时补这一格，避免同一件事印两遍（视觉规范 §4.1 ④）。
                                    val d = detail
                                    if (d != null && d.high252d > 0 && d.low252d > 0 &&
                                        (d.high252d != q.weekHigh52 || d.low252d != q.weekLow52)
                                    ) {
                                        val hi2 = com.ceres.data.units.Units.fmtPriceFor(secid, d.high252d)
                                        val lo2 = com.ceres.data.units.Units.fmtPriceFor(secid, d.low252d)
                                        StatCell("近 252 日高低", "$hi2 / $lo2", Modifier.weight(1f))
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                                // 第三组：Finnhub 自己声称的 52 周（`srcHigh52w/srcLow52w`，仅美股且配了 Key）。
                                // 它和上面「52 周高低」（东财给的）不是同一家源，和「近 252 日」（我们按 K 线算的）
                                // 也不是同一口径 —— `Model.kt:560-563` 要求三者分开、不许混用。

                                val d3 = detail
                                if (d3 != null && d3.srcHigh52w > 0 && d3.srcLow52w > 0 &&
                                    d3.high252d > 0 &&
                                    (kotlin.math.abs(d3.srcHigh52w - d3.high252d) / d3.high252d > 0.02 ||
                                        kotlin.math.abs(d3.srcLow52w - d3.low252d) / d3.low252d > 0.02)
                                ) {
                                    val hiS = com.ceres.data.units.Units.fmtPriceFor(secid, d3.srcHigh52w)
                                    val loS = com.ceres.data.units.Units.fmtPriceFor(secid, d3.srcLow52w)
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "Finnhub 声称 52 周 " + hiS + " / " + loS +
                                            "（与近 252 日口径不同，仅美股且配了 Key 时才有）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                    )
                                }
                                // 距高点单独一格：负数是低于高点。分母由数据层定（`offHighPct`），

                                val d2 = detail
                                if (d2 != null && d2.offHighPct < 0 && d2.offHighPct.isFinite()) {
                                    Spacer(Modifier.height(10.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        StatCell(
                                            "距 252 日高点",
                                            com.ceres.data.units.Units.fmtPct(d2.offHighPct),
                                            Modifier.weight(1f),
                                            valueColor = Color.Unspecified,
                                        )
                                        Spacer(Modifier.weight(3f))
                                    }
                                }
                            }
                            // 只有一个格子的卡不如不画：港美拿不到市值/PE/涨跌停，只剩一格「换手率」

                            if (fundamentals.isEmpty() && trading.size <= 1) {
                                Text(
                                    // 措辞按标的类型分：指数本来就没有这些字段（不是"这个市场不给"），
                                    // 港美则确实是我们这条腿没拿到 —— 两种情况的读法完全不同。
                                    (if (isIndex) "指数没有市值 / PE / 涨跌停等字段"
                                     else if (marketTag(secid) == "期")
                                         "期货合约没有市值 / PE / 涨跌停，上面的开盘 / 最高 / 最低与昨结算就是全部字段"
                                     else if (marketTag(secid) == "港" || marketTag(secid) == "美")
                                         "该市场免费通道不提供市值 / PE / 涨跌停（不是没取到，是没有这项）"
                                     else "本次数据源未返回市值 / PE / 涨跌停等字段") +
                                        (trading.firstOrNull()?.let { "，仅有${it.first} ${it.second}" } ?: ""),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                                )
                            }
                            if (trading.isNotEmpty() && !(fundamentals.isEmpty() && trading.size <= 1)) {
                                if (fundamentals.isNotEmpty()) Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    trading.forEach { (label, value) ->
                                        StatCell(
                                            label, value, Modifier.weight(1f),
                                            when (label) {
                                                "涨停价" -> pal.up
                                                "跌停价" -> pal.down
                                                else -> Color.Unspecified
                                            },
                                        )
                                    }
                                }
                            }
                            // 市盈率这格的口径必须自证：主源 `q.pe` 是东财 f9（动态 PE，按当期年化折算），
                            // 备用腿补的是 TTM —— 同一格可能两种口径混着来，所以标签只写「市盈率」，
                            // 口径放在这行脚注里（与 Metrics 页同一句，r3s-23 / 第二轮 m-1 同型未落地处）。
                            if (fundamentals.any { it.first == "市盈率" }) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "市盈率取自主源 f9（动态 PE，按当期年化折算）；主源为空时由备用源补 TTM —— 两种口径可能混在同一格，所以这里不标 TTM。",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 14.sp),
                                )
                            }
                            // 结算价缺失要说清"为什么没有"，否则「—」会被当成掉数据
                            if (marketTag(secid) == "期" && q != null && q.settle <= 0) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "连续合约盘中不提供结算价（收盘后才有）；涨跌幅的基准是昨结算价。",
                                    // 口径脚注是正文级文字（9.5sp），浅色下 `pal.axis`(#8A9099) 只有 3.2:1、
                                    // 叠 alpha 0.7 更低到 2.15:1，读不清就把"缺数解释"当结论读（r3d-12）。
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 14.sp),
                                )
                            }
                            // 股息率的口径说明放整张卡最后一行：它是**脚注**，夹在「股息率」和
                            // 「换手率」中间会把两个数字栅格切断（实拍过，看着像换手率的注解）。
                            if (dividendNote != null) {
                                Spacer(Modifier.height(9.dp))
                                Text(
                                    dividendNote,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                )
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }
                }

                // 资讯情绪卡：只用本地词表给已有标题打分，不编造、不说成预测。
                // 样本不足（< 3 条可打分标题）或一条资讯都没有时整张卡不渲染 ——
                // 「没有数据」比「显示 50 分」诚实。
                sentiment?.let { s ->
                    item {
                        Spacer(Modifier.height(16.dp))
                        SentimentCard(s, modifier = Modifier.fillMaxWidth())
                    }
                }

                // 逐笔近似（origin=tdx）不当"主力净流入"展示：它与东财/同花顺的口径不同，
                // 今天同一只票甚至会出现符号相反（600519：东财 -0.99 亿 vs 逐笔 +6.15 亿）。

                val approxCapital = capital?.takeIf { it.origin == "tdx" }
                if (!noSession && approxCapital != null && !isIndex) {
                    item {
                        Spacer(Modifier.height(16.dp))
                        SectionHeader("资金动向")
                        com.ceres.ui.component.CapabilityNote(
                            title = "只有逐笔近似，不是厂商口径",
                            detail = "东财资金分档这次没取到。逐笔近似的主力净额 " +
                                signedAmount(approxCapital.mainNet) + "（按成交额分档、成交方向判定，和券商软件口径不同，" +
                                "不要用它对照同花顺/东财的数字）。下拉刷新或稍后再试会重新请求东财。",
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (!noSession && capital == null && !isIndex) {

                    // 卡片不在、也没有任何解释，看起来像页面缺了一块。这里给一行原因，不算图表、不给重试。
                    // 2026-11-28 港美期货专项 T1：期货原来落进 `currencyCode == null` 的 else 分支，
                    // 被说成「这次没有取到资金分档」—— 期货是**制度上没有**主力资金这个概念，

                    val capCopy = capitalCapabilityCopy(secid, rawCapitalErr[0])
                    item {
                        Spacer(Modifier.height(16.dp))
                        SectionHeader("资金动向")
                        com.ceres.ui.component.CapabilityNote(
                            title = capCopy.first,
                            detail = capCopy.second,
                            compact = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (!noSession && capital != null && approxCapital == null) {
                    item {
                        Spacer(Modifier.height(16.dp))
                        CapitalFlowCard(
                            cap = capital,
                            amount = q?.amount ?: 0.0,
                            changePct = if (q != null && q.hasPrice && q.prevClose > 0) (q.price / q.prevClose - 1) * 100 else 0.0,
                            priceKnown = q != null && q.hasPrice && q.prevClose > 0,
                            volRatio = volRatio,
                            currency = currencyCode(secid),
                            crossMainNet = crossCaliberMain,
                            flow = flowSnap,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // 相关基金：「谁在买这只票」和上面的资金动向是同一族证据，所以紧挨着放。
                // 数据层拿不到（`fundMatch` 默认 Err / 网络失败）时 FundMatchSection 整块不渲染，
                // 有数据但没匹配时它自己给一句「没找到匹配的基金（持仓来自季报…）」。
                // 指数不查基金拟合：拟合的基准是「重仓股交集 / 净值相关」，指数没有持仓也没有净值，
                // 查出来必然是一句「没找到匹配的基金」——那不是"没查到"，是这个问题对指数不成立。
                if (!isIndex) {
                    item {
                        Spacer(Modifier.height(16.dp))
                        com.ceres.ui.component.FundMatchSection(
                            repo = state.repo,
                            target = com.ceres.data.fund.FundTarget.Stock(secid, name),
                            modifier = Modifier.fillMaxWidth(),
                            // 非 CN 无基金页：个股页的"同名基金"入口直接在源头不接（不是点了再弹兜底页）
                            onOpenFund = if (marketHasCnOnly(state.market)) {
                                { code -> state.push(Route.Fund(code)) }
                            } else null,
                        )
                    }
                }

                if (tab == ChartPeriod.DAY || tab == ChartPeriod.WEEK || tab == ChartPeriod.MONTH) {
                    item {
                        // 卡片自带「趋势分析」标题，这里不再套 SectionHeader，免得两行同名标题
                        TrendAnalysisCard(verdict, Modifier.fillMaxWidth(), periodLabel = trendLabel)
                        Spacer(Modifier.height(16.dp))
                    }
                }

                // 公司资料：折叠卡放在「相关资讯」之前。只有 profile 非空才渲染（不给空壳卡片）。
                // 卡片自带「公司资料」标题，这里不再套 SectionHeader（套了会出现两行同名标题，
                // 趋势分析卡当时就是这个毛病，已统一成「折叠卡自带标题」）。
                detail?.profile?.let { pf ->
                    item {
                        ProfileCard(pf, open = profileOpen, onToggle = { profileOpen = !profileOpen })
                        Spacer(Modifier.height(16.dp))
                    }
                }
                if (detail != null && detail.profile == null &&
                    SkeletonFrame.PROFILE in skeletonPending &&
                    detail.problems["profile"].isNullOrBlank()
                ) {
                    item("profile-waiting") {
                        SectionHeader("公司资料")
                        Text(
                            "正在补取…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }

                // 资讯**取失败**与"确实没有"必须说成两句话（R0.4 分区契约 T2）。
                // 这里不再自己拼文案：`Parts.NEWS` 是唯一声明（标签/空态/是否必需），
                // `stateOf(...).note(spec)` 是唯一造句入口 —— 于是"所有页面同一件事同一句话"。
                if (detail != null && detail.news.isEmpty()) {
                    val newsProblemMap = newsProblems + detail.problems
                    val newsState = com.ceres.data.parts.stateOf(
                        com.ceres.data.parts.Parts.NEWS,
                        hasData = false,
                        // 数据层自己写了原因就用它的（`+` 右边覆盖左边）
                        problems = newsProblemMap,
                    )
                    val realNewsProblem = newsProblemMap[com.ceres.data.parts.Parts.NEWS.id]
                        ?.takeIf { it.isNotBlank() }
                    // 骨架 pending 且没有真实错误 → "正在补取…"；有 problems 才显示失败原因。
                    val newsLine = if (SkeletonFrame.NEWS in skeletonPending && realNewsProblem == null) {
                        "正在补取…"
                    } else {
                        newsState.note(com.ceres.data.parts.Parts.NEWS)
                    }
                    newsLine?.let { line ->
                        item("news-problem") {
                            SectionHeader("相关资讯")
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                    }
                }
                val allNews = (if (detail != null) detail.news else emptyList()) + extraNews
                if (allNews.isNotEmpty()) {
                    item { SectionHeader("相关资讯") }
                    items(distinctNews, key = { it.id }) { n ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    state.push(
                                        Route.News(
                                            url = n.url,
                                            title = n.title,
                                            source = n.source,
                                            time = n.time,
                                            stockName = name,
                                            related = allNews.filter { it.id != n.id }.take(4),
                                        ),
                                    )
                                }
                                .padding(vertical = 10.dp),
                        ) {
                            Text(n.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                            Spacer(Modifier.height(3.dp))
                            Row {
                                // 来源**只在有时才印**：东财个股资讯接口本来就不回媒体名
                                 // （见 `EastmoneyEndpoints.stockNews` 的注释），以前靠默认值「东方财富」
                                 // 让 20 行每行都印同一句话——既不是来源，又把聚合渠道说成了报道方。
                                 // 有真来源（如发现页 `mediaName`）照常印，没有就只留时间。
                                 if (n.source.isNotBlank()) {
                                     Text(
                                         n.source,
                                         style = MaterialTheme.typography.labelSmall,
                                         color = MaterialTheme.colorScheme.onSurfaceVariant,
                                     )
                                     Spacer(Modifier.width(8.dp))
                                 }
                                Text(
                                    n.time,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                )
                            }
                        }
                        HorizontalDivider(thickness = 0.6.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    }

                    // 还能翻。**"没有更多"不是错误**（契约：空列表 = 到尽头），所以那句话用中性色、不带重试。
                    item("news-more") {
                        val label = when {
                            newsLoading -> "正在加载…"
                            newsExhausted -> "已到最新"
                            newsMoreErr != null -> newsMoreErr!!
                            else -> "加载更多资讯"
                        }
                        val canMore = !newsLoading && !newsExhausted && newsMoreErr == null
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = canMore) {
                                    newsScope.launch {
                                        newsLoading = true
                                        val r = state.repo.newsPage(newsPageNo + 1, 20, secid)
                                        // `Result.Err` 的字段叫 `message`（不是 reason），且它没有类型参数
                                        val err = (r as? com.ceres.data.Result.Err)?.message
                                        if (err != null) {

                                            newsMoreErr = err
                                        } else {
                                            @Suppress("UNCHECKED_CAST")
                                            val next = (r as? com.ceres.data.Result.Ok<List<com.ceres.data.NewsItem>>)
                                                ?.value.orEmpty()
                                            // 两种都算"到底"：源真回空列表，或者回的全是已经在屏幕上的条目

                                            //  这时必须如实写「已到最新」，不能让人以为按钮坏了）。
                                            val fresh = next.filter { n -> allNews.none { it.id == n.id } }
                                            if (fresh.isEmpty()) {
                                                newsExhausted = true
                                            } else {
                                                extraNews = extraNews + fresh
                                                newsPageNo++
                                            }
                                        }
                                        newsLoading = false
                                    }
                                }
                                .padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            }
        }



        // 自选页保留那种边缘切票（那里没有图表要吃横向拖动）。

        // ── 越界提示（1.2s 自动消失），压在图表上方居中，不挡 top bar 与底栏
        edgeHint?.let { msg ->
            Text(
                msg,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 44.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, OsShapes.pill)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }



        // 全屏遮罩会把节奏打断；这条面板不挡顶栏、不挡图表，点一下分组即完成换组，
        // 不点就保持"已进当前分组"，等于是给默认路径加了个可选出口。
        // 面板实现抽到 component/WatchActions.kt，转债/基金详情右上角的「加自选」共用同一份

        if (groupPicker) {
            WatchGroupPanel(
                state = state,
                secid = secid,
                onDismiss = { groupPicker = false },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom = 78.dp),
            )
        }

        // ── sticky action bar
        // 页面级材质位（StickyBar）：粘条是"浮在滚动内容之上"的元素，允许走 220ms 换档过渡，
        // 但参数仍在绘制期读取（见 Glass.kt 的注释）。OFF 档逐像素等于旧的纯色底。
        if (q != null) {
            val stickyLevel = com.ceres.ui.component.effectiveMaterialLevel()
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .then(
                        if (stickyLevel == com.ceres.ui.theme.MaterialLevel.OFF) {
                            Modifier.background(MaterialTheme.colorScheme.surfaceContainer)
                        } else {
                            Modifier.glassSurface(
                                com.ceres.ui.theme.GlassKind.StickyBar,
                                androidx.compose.ui.graphics.RectangleShape,
                                stickyLevel,
                            )
                        },
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 三个按钮（各 1/3 宽）：自选 / 分析 / 预警。

                // 所以给它 Filled 样式（主色块），自选与预警降为 Tonal，视觉上不抢。
                OsButton(
                    text = if (watching) "已自选" else "加自选",

                    // 一下就把票加进当前分组（和以前一样秒进），紧接着在底栏上方摊开一个

                    // 已经自选的票点这里也是开面板（用来换组/移出），不再直接取消关注。
                    onClick = {
                        if (!watching) state.addWatch(secid)
                        groupPicker = true
                    },
                    modifier = Modifier.weight(1f),
                    icon = if (watching) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    style = OsButtonStyle.Tonal,
                )
                OsButton(
                    text = if (inAnalysis) "分析中" else "分析",
                    onClick = { state.analyzeStock(secid, name) },
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.Insights,
                    style = OsButtonStyle.Filled,
                )
                OsButton(
                    text = "预警",
                    // 1.9.x：这里以前只是跳转到预警页（页面上也没有"为这只票新建"的入口，

                    onClick = {
                        // 把现价一起带过去（预警页手上可能没有这只票的报价）
                        state.pendingAlertTarget = Triple(secid, name, q?.price ?: 0.0)
                        state.push(com.ceres.ui.Route.Alerts)
                    },
                    modifier = Modifier.weight(1f),
                    icon = Icons.Filled.Notifications,
                    style = OsButtonStyle.Tonal,
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────── 图表区

@Composable
private fun ChartArea(
    state: AppState,
    secid: String,
    /** 页面级整包（`pageFetch.bundle`）：只用来给 KLineBlock 省一次日K 请求，可为 null。 */
    bundle: com.ceres.data.PageBundle? = null,
    tab: ChartPeriod,
    // 数据层逐段写的原因（`StockDetail.problems`：trends/bars/book/news/trades/dividend）。
    // 只在"这一段没有数据"时用来造句，正常有数据时一个字符都不显示。
    problems: Map<String, String> = emptyMap(),
    // 骨架首帧待补取的段（`StockDetail.skeleton.pending`）：对应段空态显示「正在补取…」。
    skeletonPending: Set<String> = emptySet(),
    overlay: OverlayMode,
    sub: SubIndicator,
    showTd: Boolean,
    showSr: Boolean = false,
    prevClose: Double,
    quoteAmount: Double = 0.0,
    quoteHands: Double = 0.0,
    // 快照的最高价 / 现价：只用来核对"分时和快照是不是一套数"（r7s-04），不参与绘图
    quoteHigh: Double = 0.0,
    quotePrice: Double = 0.0,
    volumeUnit: VolumeUnit = VolumeUnit.HANDS,
    previewVisibleBars: Int? = null,
    previewPan: Float = 0f,
    previewHasMore: Boolean = false,
    previewCrosshairIndex: Int? = null,
    /**
     * 主图高度（大屏自适应用；0.dp = 走原来的 228dp×DPI 固定值）。
     *
     * B-107 的病根是"宽度跟着屏走、高度钉死"：800dp 下主图 720×228 = 3.2:1，
     * 横拿平板时更扁。修法不是给高度加个更大的常量（那只是把手机也拉的高），
     * 而是由页面按 `LayoutPlan.chartMaxAspect` 反算：高度 = max(最小高度, 宽/比例)。
     */
    chartHeight: androidx.compose.ui.unit.Dp = 0.dp,
) {
    // 切周期做淡出淡入（designscout §7.5：220ms，退出比进入快，避免两张图叠着抢视线）
    // OsAnimatedContent 内部是 Box：两个 block 都会发出多个兄弟节点（OHLC 行 + 图例 + 画布），
    // 不套 Column 会被上下叠在一起（实测 OHLC 行和 MA 图例压成一行）
    OsAnimatedContent(targetState = tab, modifier = Modifier.fillMaxWidth()) { t ->
        Column(Modifier.fillMaxWidth()) {
        when (t) {
            ChartPeriod.MINUTE, ChartPeriod.FIVE_DAY -> IntradayBlock(
                state = state,
                secid = secid,
                days = t.days,
                problems = problems,
                skeletonPending = skeletonPending,
                prevClose = prevClose,
                quoteHigh = quoteHigh,
                quotePrice = quotePrice,
                volumeUnit = volumeUnit,
                previewVisiblePoints = previewVisibleBars,
                previewPan = previewPan,
                previewCrosshairIndex = previewCrosshairIndex,
                chartHeight = chartHeight,
            )
            else -> KLineBlock(
                state = state,
                secid = secid,
                bundle = bundle,
                tab = t,
                problems = problems,
                skeletonPending = skeletonPending,
                overlay = overlay,
                sub = sub,
                showTd = showTd,
                showSr = showSr,
                prevClose = prevClose,
                quoteAmount = quoteAmount,
                quoteHands = quoteHands,
                previewVisibleBars = previewVisibleBars,
                previewPan = previewPan,
                previewHasMore = previewHasMore,
                previewCrosshairIndex = previewCrosshairIndex,
            )
        }
        }
    }
}


@Composable
private fun IntradayBlock(
    state: AppState,
    secid: String,
    days: Int,
    problems: Map<String, String> = emptyMap(),
    skeletonPending: Set<String> = emptySet(),
    prevClose: Double,
    // 快照的最高价 / 现价（r7s-04 的一致性核对用，0 = 没拿到，跳过核对）
    quoteHigh: Double = 0.0,
    quotePrice: Double = 0.0,
    // `ChartPoint` 没有单位字段（分时量的量纲由数据层按标的申报，见 `Bar.volumeUnit`），
    // 所以页面把同标的的申报单位传进来，图表层不再按市场猜。
    volumeUnit: VolumeUnit = VolumeUnit.HANDS,
    previewVisiblePoints: Int? = null,
    previewPan: Float = 0f,
    previewCrosshairIndex: Int? = null,
    chartHeight: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val pal = Pal.current
    // 同理：分时先画本地缓存，再刷实时；A-13a：种子只取纯内存层（组合期不读盘/不解码），
    // 内存未命中的票首帧为空（显示「正在补取…」占位），真实/磁盘数据由下面的取数补齐。
    val trendSeed = remember(secid, days) { state.repo.cachedTrendsMemory(secid, days) }
    var trendRetry by remember(secid, days) { mutableIntStateOf(0) }

    // 这个页面（交易时段 10s 一档）**每次自动刷新都绕过缓存直轰源**，一直轰到离开页面为止。
    // 重试的语义是"这一次别给我旧值"，不是"以后都别用缓存"。
    val trendForced = remember(secid, days) { mutableIntStateOf(0) }
    val (raw, trendErr) = rememberDataWithRetry(
        "trends:$secid:$days:$trendRetry", trendSeed, DisplayPrefs.detailRefreshSeconds,
        dataset = com.ceres.data.perf.DayPolicy.Dataset.TRENDS, market = clockMarketOf(secid),
    ) {

        // 屏幕上一个字都不变，看起来就是"点了没反应"（午休 60s 一档、收盘后档位 0，也不会自己再刷）。
        // 判据在调用时读 `trendForced` 现值（`forceOncePerRetry` 的注释写了为什么不能读组合期快照）。
        if (forceOncePerRetry(trendForced, trendRetry)) {
            state.repo.refreshTrends(secid, days)
        } else {

            state.repo.trendsLive(secid, days)
        }
    }
    val points = remember(raw) { chartPointsOf(raw) }
    // 分时取不到时把原因摆出来（网络/限流/该标的没有分时），别只画一句「暂无分时数据」。
    // 原文优先取数据层逐条写的 `problems["TRENDS"]`，其次才是这条腿的 Err 串——
    // 少了这一步，源说"只给到上一场"会被归类层读成网络故障（AAPL 收盘后的画面，2026-11-27）。
    val trendRealProblem = problems[com.ceres.data.parts.Parts.TRENDS.id]?.takeIf { it.isNotBlank() }
    // 骨架首帧缺分时且没有真实错误：显示「正在补取…」，不把"还没到"说成"取不到/没有"。
    if (points.isEmpty() && SkeletonFrame.TRENDS in skeletonPending && trendRealProblem == null) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                "分时行情",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "正在补取…",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    if (points.isEmpty() && trendErr != null) {
        val raw = trendRealProblem ?: trendErr
        PartFailure(
            problem = com.ceres.ui.component.classifyProblem(raw, "分时行情"),
            onRetry = { trendRetry++ },
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
        return
    }
    // 「取到了、但确实为空」：美股在北京时间下午就是这样（美东还没开盘，当天没有分时点）。

    if (points.isEmpty()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                com.ceres.ui.component.emptyTitle("分时行情"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                // 数据层如果逐段写了原因（`problems["trends"]`），就用它造句——
                // 不然 UI 只能猜"今天没成交"，而真相可能是"这个源这条腿坏了"。
                com.ceres.ui.component.emptyHint(
                    "分时行情",
                    problems[com.ceres.data.parts.Parts.TRENDS.id]?.takeIf { it.isNotBlank() }
                        ?: intradayEmptyWhy(secid),
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    // 「只回了一个现价」的占位序列（C-1，2026-11-27）：数据层曾为指数造
    // `MiniSeries(listOf(TrendPoint("", price, price, vol)))` —— 一个点、没有时刻。
    // 画出来是一条铺满画框的无刻度平线，读起来就是"今天一动不动"（违反我们自己的规矩：
    // 没数据不许画成平线）。这种直接说清楚，一个像素都不画。
    if (!com.ceres.ui.chart.hasAnyTime(points)) {
        com.ceres.ui.component.CapabilityNote(
            title = problems[com.ceres.data.parts.Parts.TRENDS.id]?.takeIf { it.isNotBlank() }
                ?: "分时这次没有取到（数据源只给了现价）",
            detail = "画不出一条有时刻的曲线：源只回了最新价，没有给分时点。稍后会自动刷新。",
            compact = true,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
        return
    }
    // 刻度按交易所走：A 股 09:30…15:00（午休合写成一条）、港股到 16:00 且 12:00/13:00 两点合一、
    // 美股到 16:00 中间不断开。写死 A 股口径的话，美股图上 16:00 的收盘价会被摆到 15:00 的位置。
    val clockMarket = remember(secid) { clockMarketOf(secid) }
    val ticks = remember(raw, days, clockMarket) {
        // 降级成单日时用**本市场的时段刻度**：multiDayTicks 拿到的是一整天的时刻，
        // 硬跑多日分支只会退回默认刻度，不如直接按市场取（港股 16:00、美股无午休）。
        if (days > 1 && raw.size > MarketClock.profile(clockMarket).totalMinutes + 8) {
            multiDayTicks(raw.map { it.time })
        } else {
            // 期货夜盘是另一张时段表（21:00–02:30），不传 night 的话刻度会按日盘算，
            // 凌晨的分时轴会写成 09:00…15:00 而曲线全在左边（B2）。
            intradayTicksFor(clockMarket, night = com.ceres.ui.chart.isNightSeries(raw.map { it.time }))
        }
    }
    val base = prevClose
    // ── 多日档但只取到一天：**不许按 N 天宽度摊开**（live 五日图实拍：曲线只占左边 1/5，
    // 剩下 80% 是空的，横轴却写着五日）。一天的点数 ≈ sessionTotal+1，超一点点就是两天以上。
    val perDayPoints = remember(clockMarket) { MarketClock.profile(clockMarket).totalMinutes }
    val onlyOneDay = days > 1 && raw.size <= perDayPoints + 8
    val drawDays = if (onlyOneDay) 1 else days
    // 换天点：五日接口不给日期时，靠「时刻回退」判断（15:00 → 09:3x）
    val dayStarts = remember(raw, days) { if (days > 1) dayStartIndexes(raw.map { it.time }) else emptyList() }
    // 图例：五日接口常常不给日期，这时轴上只有交易时段，必须在这里说清「这是多日的图」，

    val hasDates = remember(ticks) { ticks.any { isDateTick(it.second) } }

    // 数据层已放行并把场次日期带在首点（`TrendPoint.day`），但**只有这里知道现在是不是盘中**，
    // 所以"这是哪一场"必须由界面说出来：顶着「今日分时」画昨天的曲线就是骗人。
    val sessionOpen = MarketClock.sessionState(clockMarket).isOpen
    // 午休也要算"今天的分时"：11:30 那笔就是本场的上午收，判据一（`TrendsCompleteness`）
    // 已经保证盘上数据必须画到 11:30 才会被放行，所以午休时画出来的**必然**是今天上午这一段。

    // "这是昨天缓存的吧"，虽然那时确实是旧数据（另修），但这行字本身也该说清"这是本场"。
    val sessionNow = MarketClock.sessionState(clockMarket).session
    val inTodaySession = sessionOpen || sessionNow == MarketClock.Session.LUNCH_BREAK
    // 市场本地日期（**不是** `MarketClock.todayKey()`：那个恒用上海时区，港美会差一天）
    val localToday = MarketClock.now(clockMarket).date
    // 场次日期：优先 `TrendPoint.day`（契约字段）；**退一支**：有些腿把日期拼在 `time` 里
    // （「12-18 09:31」，11 字符），日期其实在图上，只是没进 day 字段（r7s-01 的另一半）。
    // 年用本市场本地的今天补：跨年边界（12-31 → 01-01）会差一年，但那时 `day` 字段已经有值了，
    // 走不到这一支；真走到也不编造（补的是"本地年份"这个最接近的事实）。
    val servedDay = remember(raw, localToday) {
        val dd = raw.firstOrNull { it.day.isNotBlank() }?.day?.take(10).orEmpty()
        if (dd.isNotEmpty()) dd else {
            val t = raw.firstOrNull()?.time.orEmpty()
            val p = t.take(5)
            val looksLikeDate = t.length >= 6 && p.length == 5 && p[2] == '-' &&
                p.substring(0, 2).all { it.isDigit() } && p.substring(3, 5).all { it.isDigit() }
            if (looksLikeDate) "${localToday.take(4)}-$p" else ""
        }
    }
    val tag = when {
        days <= 1 && inTodaySession && servedDay.isNotBlank() && servedDay != localToday ->
            sessionStamp(servedDay)          // 日期自证不是今天（旧场次被放行的兜底说法）
        days <= 1 && inTodaySession -> "今日分时"
        days <= 1 && servedDay.isNotBlank() -> sessionStamp(servedDay)
        // 盘前/盘后/非交易日拿不到日期：不许猜成今天，只能说不知道是哪一场
        days <= 1 -> sessionStamp("")
        onlyOneDay -> "多日未取到 · 按今日分时铺满"
        hasDates -> "多日"
        else -> "多日（无日期）"
    }
    // A-06：图例 AnnotatedString 记住（key：tag + 墨色）。原来每次重组都 buildAnnotatedString 一次。
    // pal.axis 在浅色只有 ~2.8:1，这行 9.5sp 小字必须走和坐标轴同一套墨色。
    val legendInk = remember(pal.axis, pal.grid) { chartAxisInk(pal.axis, pal.grid) }
    val legendText = remember(tag, legendInk) {
        StockDerivedProbe.intradayLegendBuilds.incrementAndGet()
        buildAnnotatedString {
            withStyle(SpanStyle(color = legendInk, fontSize = 9.5.sp, fontFeatureSettings = "tnum")) { append(tag) }
            append("  ")
            withStyle(SpanStyle(color = legendInk, fontSize = 9.5.sp, fontFeatureSettings = "tnum")) { append("均价") }
        }
    }
    Text(
        text = legendText,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
        style = TextStyle(fontSize = 9.5.sp, lineHeight = 12.sp),
        modifier = Modifier.fillMaxWidth().height(14.dp),
    )
    // ── r7s-04：分时与快照是**两条腿**，对不上时不许装作没看见。
    // 除权日、盘中卡住不刷新、两条腿各取另一场次时，曲线峰值会高于页顶写的最高价、
    // 末点会不等于页顶写的现价（R7 联网排查实测 1526 > 1522、末点 1524 ≠ 1516.44）。
    // 规则是不夹曲线、不换腿，只把"两边不一致"说出来（证明不了就别替源圆谎）。
    val skew = remember(raw, quoteHigh, quotePrice) {
        com.ceres.ui.chart.intradaySkewOf(raw.map { it.price }, quoteHigh, quotePrice)
    }
    if (skew != com.ceres.ui.chart.IntradaySkew.NONE) {
        val valid = raw.map { it.price }.filter { it > 0.0 && it.isFinite() }
        val note = buildString {
            append("分时与上方快照对不上")
            if (skew != com.ceres.ui.chart.IntradaySkew.LAST_NOT_PRICE) {
                append("：分时峰值 ${formatPrice(valid.max())}（快照最高 ${formatPrice(quoteHigh)}）")
            }
            if (skew != com.ceres.ui.chart.IntradaySkew.PEAK_ABOVE_HIGH) {
                append("：分时末点 ${formatPrice(valid.last())}（现价 ${formatPrice(quotePrice)}）")
            }
        }
        Text(
            note + "——两条腿给的数不一样，别拿它当同一场看。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 13.sp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        )
    }
    // ── r7s-03：指数不画分钟量。
    // 指数没有"股数"这个量：各源给的分钟量差 36 倍（实测上证同日 sum=6,204万 vs
    // hero 171.4万手，前者是 TDX 的分钟口径、后者是 `Units.indexVolumeHands` 用成交额反推的），

    if (isIndexSecid(secid)) {
        Text(
            "指数不画分钟量（各源分钟量口径互不一致，同一指数实测差 36 倍）；总量看上方「成交额」",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 13.sp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        )
    }
    IntradayChart(
        points = points,
        identityKey = "stock:$secid:${drawDays}:${clockMarket.name}",
        prevClose = base,
        upColor = pal.up,
        downColor = pal.down,
        gridColor = pal.grid,
        axisColor = chartAxisInk(pal.axis, pal.grid),

        avgColor = pal.ma5,
        backdrop = MaterialTheme.colorScheme.surfaceContainerLow,
        previewCrosshairIndex = previewCrosshairIndex,
        // 分时卡整体高度跟 DPI 走：OsMetrics.scale 在 xxhdpi = 1.00，与改动前逐像素一致。
        modifier = Modifier.fillMaxWidth().height(
            // 大屏传入的 chartHeight 优先；手机上仍是 228dp×DPI（逐像素不变）
            if (chartHeight > 0.dp) chartHeight * LocalOsScale.current else 228.dp * LocalOsScale.current,
        ),
        xTicks = ticks,
        volumeRatio = 0.24f,
        // 指数没有可对账的"量"（见上面那行说明），量副图整块不画
        showVolume = !isIndexSecid(secid),
        visiblePoints = previewVisiblePoints,
        panFraction = previewPan,
        // 单位由数据层声明（`Bar.volumeUnit`），港美=股、A股/转债=手，UI 不再按市场 if。
        volumeUnit = volumeUnit.zh,
        days = drawDays,
        market = clockMarket,
        dayStarts = if (onlyOneDay) emptyList() else dayStarts,
        // 轴上的价格位数跟正文一致：转债最小变动 0.001，印 2 位会让相邻 tick 看起来一样
        priceDigits = priceDigitsOf(secid),
    )
}

/**
 * 价格刻度位数：与 `Units.fmtPrice` 同源（转债 4 位、ETF 3 位、期货按品种 1–2 位），
 * 但轴只有 38dp 宽，最多用 3 位；再多就不是"更精确"，而是被裁成半个数字。
 */
internal fun priceDigitsOf(secid: String): Int {
    val kind = com.ceres.data.units.Units.kindOf(secid)
    val digits = if (kind == com.ceres.data.units.SecurityKind.FUTURES) {
        com.ceres.data.units.Units.futuresDigits(secid)
    } else {
        kind.digits
    }
    return digits.coerceIn(2, 3)
}

/**
 * 「分时为空」的具体原因（每个市场开盘时间不同，写一句"暂无数据"等于没说）。
 * 只写能确定的：该市场的开盘时刻 + 当前是否在交易时段。
 */

@Composable
private fun PartFailure(
    problem: com.ceres.ui.component.Problem,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (problem.kind == com.ceres.ui.component.ProblemKind.CAPABILITY) {
        com.ceres.ui.component.CapabilityNote(
            title = problem.title,
            detail = listOfNotNull(problem.hint, problem.raw.takeIf { it.isNotBlank() && it.trim() != problem.title.trim() })
                .joinToString("\n"),
            modifier = modifier,
            compact = true,
        )
    } else {
        com.ceres.ui.component.ProblemRow(problem = problem, onRetry = onRetry, modifier = modifier)
    }
}


fun forceOncePerRetry(forced: MutableIntState, retry: Int): Boolean {
    if (retry <= 0 || forced.intValue == retry) return false
    forced.intValue = retry
    return true
}

private fun intradayEmptyWhy(secid: String): String {
    val market = clockMarketOf(secid)
    val st = MarketClock.sessionState(market)
    val open = MarketClock.profile(market).sessions.firstOrNull()?.first ?: 0
    val openText = String.format(java.util.Locale.US, "%02d:%02d", open / 60, open % 60)
    return if (st.isOpen) "当前是交易时段，但这条腿还没吐分时点，稍等会自动补上"
    else "${market.label}当前未开盘（开盘 $openText），今天还没有分时点"
}

/**
 * 统一成「旧→新」。东财的分钟线与日线接口回来是「新→旧」，直接按顺序画会得到一张镜像图：
 * 最老的 K 线画在最右边、最新价胶囊标在左侧，横轴日期也就跟着倒着走。
 * 只比较首末 date 字符串（同格式定长，字典序即时间序），不做全量排序，避免把重复日期搅乱。
 */
private fun List<Bar>.chronological(): List<Bar> =
    if (size < 2 || first().date <= last().date) this else asReversed()

@Composable
private fun KLineBlock(
    state: AppState,
    secid: String,
    /** 页面级整包（可能为 null）：日K 且条数够时直接采用，否则由 `barsFor` 判 null 后回落。 */
    bundle: com.ceres.data.PageBundle? = null,
    tab: ChartPeriod,
    problems: Map<String, String> = emptyMap(),
    skeletonPending: Set<String> = emptySet(),
    overlay: OverlayMode,
    sub: SubIndicator,
    showTd: Boolean,
    showSr: Boolean = false,
    prevClose: Double,
    quoteAmount: Double = 0.0,
    quoteHands: Double = 0.0,
    previewVisibleBars: Int? = null,
    previewPan: Float = 0f,
    previewHasMore: Boolean = false,
    previewCrosshairIndex: Int? = null,
) {
    val pal = Pal.current
    // 每页根数取设置页 klinePageSize（30/60/120，默认 60）；一屏至少三页才有得翻，
    // 所以首屏先要 max(240, 页大小×2) 根，往左翻一次再补一页。
    val pageSize = DisplayPrefs.klinePageSize.coerceIn(30, 240)
    var limit by remember(secid, tab.klt, pageSize) {
        mutableIntStateOf(maxOf(KLINE_PAGE, pageSize * 2))
    }
    var loadingMore by remember(secid, tab.klt) { mutableStateOf(false) }
    // 只有日K（klt=101）有直读快路径；其它周期首次会等索引加载（~160ms），
    // 为它把首帧拖慢不划算，所以只给 101 做 seed。
    val barSeed = remember(secid, tab.klt) {
        if (tab.klt == 101) state.repo.cachedBars(secid, 101) else emptyList()
    }
    // 取数改成 `rememberDataWithRetry`（同包内）：它会把 `Result.Err.message` 交出来，

    var barsRetry by remember(secid, tab.klt) { mutableIntStateOf(0) }
    // 哪一次重试已经强制刷过了（避免"点过一次之后每次自动刷新都绕过缓存"）
    val barForced = remember(secid, tab.klt) { mutableIntStateOf(0) }
    // 契约↔UI 门 2026-11-29：`MarketRepository.manualRefreshBars()` 一直只有实现、没有入口。
    // 它和 `bars()` 的区别是**故意跳过 `trendsLocal()`/`RepoCache` 直问源并用新值回灌**
    // （`HybridRepository.kt:2578` 的注释写明）。所以这里的分工是：

    //   · 平时的自动刷新仍走 `bars()`，不然每次 10s 一跳都在轰源。
    val (bars, barsErr) = rememberDataWithRetry(
        "bars:$secid:${tab.klt}:$limit:$barsRetry", barSeed, DisplayPrefs.detailRefreshSeconds,
        dataset = com.ceres.data.perf.DayPolicy.Dataset.BARS, market = clockMarketOf(secid),
    ) {
        // **每次点重试只强制一次**：`barsRetry` 点了之后一直 > 0，若写成"只要 > 0 就强制"，
        // 后面每 10s 的自动刷新都会绕过缓存直轰源（`trendRetry` 那条老分支就是这个毛病，
        // 只是走势图刷新间隔长、没人发现）。
        // 判据在**调用时**读 `barForced` 的现值（`forceOncePerRetry` 注释里写了为什么不能在组合期抄快照：
        // 这个 block 被同一个 `while` 循环反复调用，组合期抄的 Int 拷贝会永远停在 0，于是又变成每轮强制）。
        if (forceOncePerRetry(barForced, barsRetry)) {
            state.repo.manualRefreshBars(secid, tab.klt, limit)
        }
        // 整包只覆盖 (101, 240)：日K 首屏（limit ≤ 240）可直接采用；
        // 周K/月K/分钟（周期不同）或往前翻到 >240 根时 `barsFor` 返回 null，回落逐项调用。
        bundle?.barsFor(secid, tab.klt, limit)?.let { com.ceres.data.Result.Ok(it) }
            ?: state.repo.bars(secid, tab.klt, limit)
    }
    // 换 limit 重新拉时旧数据要留着，否则整块图会闪一下空占位。
    // 但「留着」只能留**同一只票、同一周期**的：B-009 报的就是这里 `remember` 没带键——
    // 切票/切周期（周K→日K）时旧序列还在，新票取数失败时 `shown` 回落到旧票的 K 线，
    // 屏幕上是「$secid 的标题 + 上一只票的图」。键里带上 secid 与 klt，切票即清空。
    val keep = remember(secid, tab.klt) { mutableStateOf(emptyList<Bar>()) }
    LaunchedEffect(bars) {
        if (bars.isNotEmpty()) {
            keep.value = bars.chronological()
            loadingMore = false
        }
    }
    // 失败时不回落到旧序列：`barsErr != null` 说明这一次取数真的失败了，
    // 此时把上一轮的同票同周期数据继续画出来，等于**拿旧数据冒充这次的取数**
    // （B-009 的另一半：失败时停在旧图上、错误也不显示）。失败走下面的空态 + PartFailure。
    val shown = if (bars.isNotEmpty()) bars.chronological() else if (barsErr == null) keep.value else emptyList()
    // 支撑阻力只依赖可见数据，切换开关才重算（密度剖面 100 桶 × 40 根，成本很低，但没必要每帧算）
    val srLevels = remember(shown, showSr, DisplayPrefs.srEnabled, DisplayPrefs.srLevels, DisplayPrefs.srBinWidth) {
        if (showSr && DisplayPrefs.srEnabled) supportResistance(shown, srConfigFromPrefs()) else emptyList()
    }
    val hasMore = shown.size >= maxOf(KLINE_PAGE, pageSize * 2) && limit < KLINE_MAX
    // 拖动后 OHLC 行要显示窗口末根，而不是永远显示最新一根
    val shownSize = shown.size
    // A-05：窗口按身份记住，数据根数变化不再重置窗口（来自 KLineChart.onWindow 回写）；
    // 但数据缩短时必须把越界的 winEnd 钳回合法区间，否则 OHLC 行会取不到末根。
    var winEnd by remember(secid, tab.klt) { mutableIntStateOf(shownSize) }
    LaunchedEffect(secid, tab.klt, shownSize) {
        if (winEnd !in 0..shownSize) winEnd = shownSize.coerceAtLeast(0)
    }

    if (shown.isEmpty()) {
        // 空图不能只留一块灰：要么是取数失败（说清哪种失败 + 重试），要么是这一周期确实没有 K 线
        Box(
            Modifier.fillMaxWidth().height(320.dp * LocalOsScale.current)
                .clip(OsShapes.chip)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            val barsRealProblem = problems[com.ceres.data.parts.Parts.BARS.id]?.takeIf { it.isNotBlank() }
            val skeletonWaiting = SkeletonFrame.BARS in skeletonPending && barsRealProblem == null
            if (skeletonWaiting) {
                Text(
                    "正在补取…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (barsErr != null) {
                val raw = barsRealProblem ?: barsErr
                PartFailure(
                    problem = com.ceres.ui.component.classifyProblem(raw, "K 线"),
                    onRetry = { barsRetry++ },
                    modifier = Modifier.padding(vertical = 10.dp),
                )
            } else {
                Text(
                    // 同上：数据层写了原因就照它说（"源限流""该周期不提供"），
                    barsRealProblem ?: "本次未取到这个周期的 K 线，可下拉刷新或切换周期",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }
    // 参照价用「前一根收盘」：周/月/分钟线的 quote.prevClose 根本不是一个量级
    val shownBar = shown.getOrNull((winEnd - 1).coerceIn(0, shown.lastIndex)) ?: shown.last()
    val shownPrev = shown.getOrNull((winEnd - 2).coerceIn(0, shown.lastIndex))?.close ?: prevClose
    OhlcStrip(
        shownBar, shownPrev, quoteAmount, quoteHands,
        currency = currencyCode(secid),
        // 只有窗口停在最后一根（= 当下这根）才拿当前报价兜底，历史蜡烛缺量就写「—」（B-014）
        liveFallback = winEnd >= shown.size,
    )
    Spacer(Modifier.height(4.dp))
    // A-06：叠加线色的列表实例按四色记住（原来每次重组新建 listOf → KLineChart 的 tones remember
    // key 每次都是新实例；A-07 的 tones key 依赖这里稳定）。
    val toneColors = remember(pal.ma5, pal.ma10, pal.ma20, pal.ma60) {
        StockDerivedProbe.toneColorsBuilds.incrementAndGet()
        listOf(pal.ma5, pal.ma10, pal.ma20, pal.ma60)
    }
    KLineChart(
        bars = shown,
        identityKey = "stock:$secid:${tab.klt}",
        overlay = overlay,
        sub = sub,
        upColor = pal.up,
        downColor = pal.down,
        gridColor = pal.grid,
        axisColor = chartAxisInk(pal.axis, pal.grid),
        backdrop = MaterialTheme.colorScheme.surfaceContainerLow,
        toneColors = toneColors,
        ma60Color = pal.ma60,
        volumeUnit = (shown.lastOrNull()?.volumeUnit ?: VolumeUnit.HANDS).zh,
        showTd = showTd,
        onWindow = { _, e -> if (e != winEnd) winEnd = e },
        hintBgColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        visibleBars = previewVisibleBars ?: pageSize.coerceAtMost(shown.size.coerceAtLeast(1)),
        panFraction = previewPan,
        klt = tab.klt,
        // C-9：指标包复用要按「票 + 周期 + 首根日期」判身份，光看根数会把上一只票的指标留在新版面上
        secid = secid,
        // C-2：画布上的空态文案与上面那条 Compose 文案同源（`problems["BARS"]` 优先）
        emptyText = if (shown.size <= 1) {
            problems[com.ceres.data.parts.Parts.BARS.id]?.takeIf { it.isNotBlank() }
                ?: "这个周期只回了 ${shown.size} 根 K 线"
        } else {
            "窗口内不足 2 根 · 左右拖动看看"
        },
        srLevels = srLevels,
        previewCrosshairIndex = previewCrosshairIndex,
        gridAlpha = DisplayPrefs.chartGridAlpha,
        candleStyle = CandleStyle.of(DisplayPrefs.candleStyle),
        crosshairEnabled = DisplayPrefs.crosshair,
        hasMore = hasMore || previewHasMore,
        loadingMore = loadingMore,
        onRequestMore = {
            if (!loadingMore && limit < KLINE_MAX) {
                loadingMore = true
                limit = (limit + pageSize).coerceAtMost(KLINE_MAX)
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** 同花顺风格的一行 OHLC：9.5sp，标签灰、数值按涨跌着色。 */
@Composable
private fun OhlcStrip(
    bar: Bar,
    prevClose: Double,
    /** 兜底数据：部分周期/指数的 bar.amount、bar.volume 会给 0（TDX 只对日线填全） */
    quoteAmount: Double = 0.0,
    quoteHands: Double = 0.0,
    /** 港美金额是原币种 —— 与 Hero 同一套口径（成交量单位改由 bar.volumeUnit 声明，不再按市场猜） */
    currency: String? = null,
    /**
     * B-014：只有**看的是最后一根（当下这根）**时，才允许用当前报价的额/量兜底。
     *
     * 原来不分这一格是哪根就直接回落 `quoteAmount/quoteHands`：周K的某根 2024 年老蜡烛
     * `bar.volume == 0`（TDX 只对日线填全），于是那根蜡烛下面印的是**今天的成交量/成交额**。
     * 十字光标停在哪根、数字就跟着变，但值和这根没关系 —— 这是"拿当前量冒充历史量"。
     */
    liveFallback: Boolean = false,
) {
    val pal = Pal.current
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    fun tint(v: Double) = when {
        prevClose <= 0.0 -> dim
        v > prevClose -> pal.up
        v < prevClose -> pal.down
        else -> dim
    }
    // A-06：读数行 AnnotatedString 记住（key = 这一行真正读到的全部输入：bar、prevClose、兜底量额、
    // 币种、是否最后一根兜底、涨跌色/中性墨色）。原来每次重组（含 2s 报价刷新）都重建一次。
    val text = remember(
        bar, prevClose, quoteAmount, quoteHands, currency, liveFallback, pal.up, pal.down, dim,
    ) {
        StockDerivedProbe.ohlcStripBuilds.incrementAndGet()
        buildAnnotatedString {
        fun seg(label: String, value: String, color: Color) {
            withStyle(SpanStyle(color = dim, fontSize = 10.sp)) { append(label) }
            withStyle(SpanStyle(color = color, fontSize = 10.sp, fontFeatureSettings = "tnum")) { append(value) }
            append("  ")
        }
        seg("开", formatPrice(bar.open), tint(bar.open))
        seg("高", formatPrice(bar.high), tint(bar.high))
        seg("低", formatPrice(bar.low), tint(bar.low))
        seg("收", formatPrice(bar.close), tint(bar.close))

        val hands = bar.volume.takeIf { it > 0 } ?: quoteHands.takeIf { liveFallback } ?: 0.0
        // 单位由数据层声明（`Bar.volumeUnit`）：A 股/ETF/转债是手，港美是股。
        // 旧写法"港美一律 ×100 当手换算"是错的——数据层给的港美量本来就是股，再乘一次就成了 100 倍。
        // `quoteHands` 只是兜底（bar.volume 为 0 时用它），口径跟调用方一致，不再二次换算。
        seg("量", if (hands > 0) formatVolume(hands, bar.volumeUnit) else "—", dim)
        val amt = bar.amount.takeIf { it > 0 } ?: quoteAmount.takeIf { liveFallback } ?: 0.0
        withStyle(SpanStyle(color = dim, fontSize = 10.sp)) { append("额") }
        withStyle(SpanStyle(color = dim, fontSize = 10.sp, fontFeatureSettings = "tnum")) {
            append(
                when {
                    amt <= 0 -> "—"
                    currency != null -> formatAmount(amt) + " " + currency
                    else -> formatAmount(amt)
                },
            )
        }
        }
    }
    Text(text, maxLines = 1, softWrap = false, style = TextStyle(fontSize = 10.sp, lineHeight = 13.sp))
}

/** 紧凑选择器：11sp 药丸，比 SegmentedRow 窄一半，8 个指标也能一屏塞下大部分。 */
@Composable
private fun <T> ChipRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    prefix: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (prefix != null) {
            Text(
                prefix,
                fontSize = 9.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(24.dp),
            )
        }
        options.forEach { opt ->
            // 统一走 Common.kt 的 OsChip（固定 28dp 高、单行、半透明底先 compositeOver），
            // 免得各页面自己拼药丸出现"高度飘、文字被裁"的差异。
            OsChip(text = label(opt), selected = opt == selected, onClick = { onSelect(opt) })
        }
        if (trailing != null) {
            Spacer(Modifier.width(4.dp))
            trailing()
        }
        // 末尾留白：整行是 horizontalScroll 的，没这段时最后一项会被裁掉半个字，

        Spacer(Modifier.width(12.dp))
    }
}

/** 单开一个开关药丸（九转这种非指标切换的）。样式与 ChipRow 保持一致。 */
@Composable
private fun ChipPill(label: String, active: Boolean, onClick: () -> Unit) =
    OsChip(text = label, selected = active, onClick = onClick)


// ─────────────────────────────────────────────────────────────── 头图 / 盘口


@Composable
private fun ProfileCard(pf: StockProfile, open: Boolean, onToggle: () -> Unit) {
    val meta = MaterialTheme.colorScheme.onSurfaceVariant
    OsCard(Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(OsShapes.chip)
                .clickable { onToggle() }
                .padding(vertical = 2.dp),
        ) {
            Text("公司资料", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (pf.industry.isNotBlank()) {
                Text(
                    " · " + pf.industry,
                    style = MaterialTheme.typography.bodySmall,
                    color = meta,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.weight(1f))
            Icon(
                if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (open) "收起公司资料" else "展开公司资料",
                tint = meta,
                modifier = Modifier.size(18.dp),
            )
        }
        if (open) {
            val rows = buildList {
                if (pf.fullName.isNotBlank()) add("公司全称" to pf.fullName)
                if (pf.business.isNotBlank()) add("主营业务" to pf.business)
                if (pf.listDate.isNotBlank()) add("上市日期" to pf.listDate)
                if (pf.region.isNotBlank()) add("所属地域" to pf.region)
            }
            Spacer(Modifier.height(8.dp))
            rows.forEachIndexed { idx, (label, value) ->
                if (idx > 0) Spacer(Modifier.height(7.dp))
                Row {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = meta,
                        modifier = Modifier.width(56.dp),
                    )
                    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

/** 每股分红：≥1 元按 2 位（51.98），小于 1 元按 3 位（0.325）—— 一元以下再砍到两位就失真了。 */
private fun dpsText(v: Double): String =
    if (v >= 1.0) String.format(java.util.Locale.US, "%.2f", v) else String.format(java.util.Locale.US, "%.3f", v)

/** 强制详情刷新（骨架首帧后的真实网络补取）：实现在 data 层 `forceDetailRefresh`（避免页面直调 detail）。 */
private suspend fun refreshDetailFor(
    repo: com.ceres.data.MarketRepository,
    secid: String,
): Result<StockDetail> = com.ceres.data.forceDetailRefresh(repo, secid)

@Composable
private fun SkeletonFrameBanner(sk: SkeletonFrame) {
    // 这一帧是磁盘骨架而不是完整详情：必须明确写出"含什么、还缺什么正在补"，
    // 不能只靠 hero 上 Quote.stale 的「缓存」小标签。
    val presentLabels = listOf(
        SkeletonFrame.QUOTE to "价格",
        SkeletonFrame.BOOK to "五档",
        SkeletonFrame.NEWS to "资讯",
        SkeletonFrame.PROFILE to "公司资料",
        SkeletonFrame.DIVIDEND to "分红",
    ).filter { it.first in sk.present }.map { it.second }
        .ifEmpty { listOf("价格/五档") }
    val pendingLabels = listOf(
        SkeletonFrame.TRENDS to "分时",
        SkeletonFrame.BARS to "K线",
        SkeletonFrame.TRADES to "逐笔",
        SkeletonFrame.NEWS to "资讯",
        SkeletonFrame.PROFILE to "公司资料",
        SkeletonFrame.DIVIDEND to "分红",
        SkeletonFrame.BOOK to "五档",
    ).filter { it.first in sk.pending }.map { it.second }
    val pendingText = if (pendingLabels.isEmpty()) "" else "（${pendingLabels.joinToString("/")}补取中）"
    androidx.compose.material3.Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = OsShapes.chip,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "骨架首帧：${presentLabels.joinToString("/")}$pendingText",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun HeroBlock(q: Quote, state: AppState, isIndex: Boolean = false, secid: String = "") {
    val pal = Pal.current
    // 涨跌停封板：价格用 limitUp/limitDown 的专用色，右侧给「涨停 / 跌停」pill。
    // 判据统一走 limitKind(q) → Quote.limitState（优先用行情源给的涨跌停价，缺了按板块幅度推），
    // 不要自己写 `q.limitUp > 0 && price >= limitUp` —— 真实行情里 limitUp 常常是 0，
    // 这条判断在涨幅榜的 +20% 票上全部落空（实测）。
    val lim = if (DisplayPrefs.limitHighlight) limitKind(q) else 0
    val color = when {
        // 无价（集合竞价前/停牌/源缺列）：中性灰 —— 不许因 price=0<prevClose 落进 pal.down
        !q.hasPrice -> pal.flat
        lim > 0 -> pal.limitUp
        lim < 0 -> pal.limitDown
        q.isUp -> pal.up
        q.isFlat -> pal.flat
        else -> pal.down
    }
    Column(Modifier.fillMaxWidth().padding(top = 2.dp)) {
        // 陈旧快照（骨架磁盘化）：标题价格压到 70%、右侧标「上次 15:00」，实时到达自动消失。
        // 不用红绿区分 —— 那是涨跌色的语义，混用会读错方向。
        val heroStale = q.stale
        Row(verticalAlignment = Alignment.Bottom) {
            // 价格 + 涨跌共用一个底闪 pill（与列表行同一套，见 PriceFlash.kt）：只闪底、不动字色。
            // flashKey 带上 secid —— 切股票时价格可能恰好相同，只比价格会误判成"没变"。
            val heroDir = flashDirection(q)
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier
                    .priceFlashHero(
                        value = q.secid to q.price,
                        direction = heroDir,
                        color = if (heroDir < 0) pal.down else pal.up,
                        enabled = DisplayPrefs.motionLevel != "REDUCED",
                    )
                    .alpha(staleDim(heroStale)),
            ) {
                NumText(
                    if (q.hasPrice) formatPrice(q.price) else "—", color, 40.sp, FontWeight.Bold,
                    align = TextAlign.Start,
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.padding(bottom = 6.dp)) {
                    NumText(q.changeText, color, 15.sp, FontWeight.SemiBold, align = TextAlign.Start)
                    NumText(q.pctText, color, 15.sp, FontWeight.SemiBold, align = TextAlign.Start)
                }
            }
            Spacer(Modifier.weight(1f))
            when {
                // 市场小标（沪A/深A/港股…）**不再重复**：标题栏已经有 `MarketBadge`，
                // 这里再挂一个会白占 60px，把右边的新鲜度文案挤成「更新于 02:34 · …」。
                isIndex -> Tag("指数", color)
                lim > 0 -> Tag("涨停", pal.limitUp)
                lim < 0 -> Tag("跌停", pal.limitDown)
                // 市场标签跟顶部的 MarketBadge 必须一致：港股标「港股」、美股标「美股」、
                // 北交所标「北交所」——写死「沪深A」在 116./105. 的票上就是自相矛盾。
                else -> Unit   // 市场小标见标题栏 MarketBadge（不重复渲染）
            }
        }

        // 只有"这一屏其实是缓存"这件事值得说，而且不必带钟点——写成一个小标签即可。
        if (q.stale) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp)) {
                Spacer(Modifier.weight(1f))
                Tag("缓存", pal.flat)
            }
        }
        Spacer(Modifier.height(10.dp))
        // 期货免费腿常常只回最新价：`open/high/low` 会被填成与现价相同的值、`volume/amount` 是 0。
        // 直接画出来就是「今开=最高=最低=现价 + 0手0额」，读起来像数据坏了（2026-11-26 期货详情样张）。
        // 判据：期货 + 三个价位彼此相等 + 无成交量 → 认为这四个字段这次没拿到，改一句话说明。
        val futuresOnlyLast = marketTag(secid) == "期" &&
            q.open == q.high && q.high == q.low && q.volume <= 0.0
        if (futuresOnlyLast) {
            Text(
                "该合约这次只回了最新价：今开 / 最高 / 最低 / 成交量没有给（数据层在接持仓量与结算价）。" +
                    "下面的分时与 K 线是完整可用的。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 14.sp),
            )
            Spacer(Modifier.height(8.dp))
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // 0 = 这一刻源没给（集合竞价前/刚开盘）：显示「—」而不是 0.00（会把"没数据"读成"开盘 0 元"）
                StatCell("今开", if (q.open > 0) formatPrice(q.open) else "—", Modifier.weight(1f), tint(q.open, q.prevClose))
                StatCell("最高", if (q.high > 0) formatPrice(q.high) else "—", Modifier.weight(1f), tint(q.high, q.prevClose))
                StatCell("最低", if (q.low > 0) formatPrice(q.low) else "—", Modifier.weight(1f), tint(q.low, q.prevClose))
                // 昨收缺失（期货合约换月/新合约）不写 0.00 —— 那个 0 会被当成"昨天收在 0"
                StatCell("昨收", if (q.prevClose > 0) formatPrice(q.prevClose) else "—", Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(8.dp))
        // 指数没有换手率（0），这类 cell 直接不占位，否则一排 0.00% 看着像掉数据
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // 港美量纲是股、金额是原币种：不分开写会出现「40.72万手」和裸「130.68亿」
            // 指数没有"成交量"这个量（数据层 `indexVolumeHands` 是拿成交额反推的**代理值**）：
            // 它和分时量轴的口径互不相等，并排印出来就是两个互相矛盾的数字（r7s-03）。
            // 指数只保留成交额，量的口径说明见分时卡上方那行。
            if (!isIndex) {
                StatCell(
                    "成交量",
                    if (q.volume > 0) formatVolume(q.volume, q.volumeUnit) else "—",
                    Modifier.weight(1f),
                )
            }
            StatCell(
                "成交额",
                if (q.amount > 0) formatAmount(q.amount) + (currencyCode(secid)?.let { " $it" } ?: "") else "—",
                Modifier.weight(1f),
            )
            // 同上：期货不显示换手率（mock 会凭空造一个 4.59%，真源不会给）
            if (q.turnover > 0 && marketTag(secid) != "期") {
                StatCell("换手", String.format(java.util.Locale.US, "%.2f%%", q.turnover), Modifier.weight(1f))
            }
            if (q.amplitude > 0) StatCell("振幅", String.format(java.util.Locale.US, "%.2f%%", q.amplitude), Modifier.weight(1f))
        }
        // 期货的"没有换手率/涨跌停"是**制度不存在**，不是这次没取到：按规则②整块说明，
        // 而不是让这两格以「—」的形式混在栅格里（会被读成"数据掉了"）。
        if (marketTag(secid) == "期") {
            Spacer(Modifier.height(8.dp))
            com.ceres.ui.component.CapabilityNote(
                title = "期货没有换手率与涨跌停",
                detail = "这两个是股票制度的字段；连续合约给的是成交量、成交额、持仓量与结算价（结算价收盘后才有）。",
                compact = true,
            )
        }
        // 港美价格是**原币种**：不加这一行，HK$ 320 会被读成人民币 320。
        // 币种先按 market 硬编码（data 层的 Quote.currency 契约还没落地），落进 Quote 后改成读字段。
        currencyNote(secid)?.let { note ->
            Spacer(Modifier.height(6.dp))
            Text(
                note,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
            )
        }
    }
}


/** 港/美股的原币种提示；A 股与期货（人民币计价）不需要。 */
private fun currencyNote(secid: String): String? = when (marketTag(secid)) {
    "港" -> "币种 HKD · 按港币原价显示，未折算人民币"
    "美" -> "币种 USD · 按美元原价显示，未折算人民币"
    else -> null
}

/**
 * 五档盘口不可用时的两句话（2026-11-28 港美期货专项 T1）。
 *
 * 分两种事，不能压成一句：
 *  - **这个市场没有这项**（港/美/期）：能力差异，重试必然同样结果；
 *  - **这一轮没取到**（A 股）：数据面原因，页面会自己再取。
 *
 * 港美期的判据用 `marketTag`（与全文件其它地方同一份口径），不用 `detail.problems`：
 * 港美期的 `detail()` 根本没往 problems 里写 BOOK（`book = null` 是数据层有意为之），
 * 拿 problems 判会落进"取不到"的错误归因。
 */
private fun bookCapabilityCopy(secid: String): Pair<String, String> = when (marketTag(secid)) {
    "港", "美" -> "港股/美股免费通道没有五档盘口" to
        "交易所的五档快照不在免费通道里（港美的延迟行情只给最新价与成交）。这不是取数失败，重试也不会有。"
    "期" -> "期货没有五档盘口" to
        "国内期货行情只给最新价、买卖价与买卖量，没有凑齐五档的委买委卖队列；这一页的持仓量与结算价在「关键指标」里。"
    else -> "这次没有取到五档盘口" to
        "A 股的盘口来自交易所快照，这一轮没拿到（源没回包或在限流）；页面会按刷新间隔自己再取一次，也可以下拉刷新。"
}


private fun capitalCapabilityCopy(secid: String, rawErr: String?): Pair<String, String> = when (marketTag(secid)) {
    "港", "美" -> "该市场没有资金流数据" to
        "港美的免费通道不提供主力与四档净额（东财资金流接口对港美回空包）。这不是取数失败，重试也不会有；" +
        "页面上的成交量与成交额仍然可信。"
    "期" -> "期货没有资金流分档" to
        "主力资金是股票的委托单口径（按单笔金额分档统计买卖方向）；期货行情没有这层数据，" +
        "怎么看资金看这一页的持仓量（收盘后的持仓变化）与成交量。"
    else -> "这次没有取到资金分档" to
        (rawErr?.takeIf { it.isNotBlank() }
            ?: "数据源没有返回主力与四档净额；这不是「没有流入」，是没拿到。")
}

@Composable
private fun tint(value: Double, prevClose: Double): Color {
    val pal = Pal.current
    return when {
        // 0 = 没给值（不是 0 元）：不上涨跌色，交给 StatCell 的 "—" 中性规则
        value <= 0.0 || prevClose <= 0.0 -> Color.Unspecified
        value > prevClose -> pal.up
        value < prevClose -> pal.down
        else -> Color.Unspecified
    }
}

@Composable
private fun OrderBookSide(
    levels: List<BookLevel>,
    prefix: String,
    color: Color,
    descending: Boolean,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    val maxVol = (levels.maxOfOrNull { it.volume } ?: 1.0).coerceAtLeast(1.0)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (levels.isEmpty()) return@Column
        levels.take(5).forEachIndexed { i, lv ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    // asks read 卖5 → 卖1 top-down, bids read 买1 → 买5 (买1 sits next to the spread)
                    "$prefix${if (descending) levels.size - i else i + 1}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(24.dp),
                )
                Box(Modifier.weight(1f)) {
                    // depth bar grows from the right
                    Box(
                        Modifier
                            .fillMaxWidth(fraction = (lv.volume / maxVol).toFloat().coerceIn(0.05f, 1f))
                            .height(16.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(color.copy(alpha = 0.10f)),
                    )
                    // 集合竞价前/盘口未生成时档位量价全 0：显「—」中性色，不画 0.00 红绿价
                    val lvMeta = MaterialTheme.colorScheme.onSurfaceVariant
                    NumText(
                        if (lv.price > 0.0) formatPrice(lv.price) else "—",
                        if (lv.price > 0.0) color else lvMeta,
                        12.sp, FontWeight.Medium, align = TextAlign.Start,
                    )
                }
                NumText(
                    if (lv.volume > 0.0) String.format(java.util.Locale.US, "%.0f", lv.volume) else "—",
                    MaterialTheme.colorScheme.onSurfaceVariant, 11.sp, FontWeight.Normal,
                )
            }
        }
    }
}

// ── 主力资金动向 ───────────────────────────────────────────────────────────
/**
 * 量比：今日量 / 前 5 日均量。样本不足（<4 根）返回 null —— 宁可不说，也不拿三根平均冒充 5 日。
 */
private fun volumeRatio(bars: List<Bar>): Double? {
    if (bars.size < 5) return null
    val today = bars.last().volume
    val base = bars.dropLast(1).takeLast(5).map { it.volume }.filter { it > 0 }
    if (base.size < 4 || today <= 0) return null
    return today / base.average()
}

/** 带符号的金额：+9.71亿 / -2.10亿 / 0。formatAmount 只认正数，符号在这层加。 */
private fun signedAmount(v: Double): String = when {
    v > 0 -> "+" + formatAmount(v)
    v < 0 -> "-" + formatAmount(-v)
    else -> "0"
}

/**
 * 「当日资金解读」：四个条件（净流入符号、超大/大单谁主导、涨跌幅、量比）拼一句话。
 * 只用真的有的数据：量比没有就不提量能，成交额缺失就不算占比。
 */
/**
 * 逐笔覆盖率（0..2 的**比例**，不是百分数）→ 两位内不带符号的百分比文案。
 *
 * 单独抽出来是因为这里是唯一一处「比例 → 百分比」的换算：`Units.fmtPctBare` 收的是
 * 百分数（同屏其它涨跌幅都是百分数），直接传比例会印成 `1.00%` 而不是 `100%`。
 */
private fun coverPct(cover: Double): String =
    com.ceres.data.units.Units.fmtPctBare(cover * 100.0, digits = 0)

internal fun capitalReadout(
    cap: Capital,
    changePct: Double,
    volRatio: Double?,
    /**
     * 这一轮**有没有拿到当日报价**（B-015/B-082）。
     *
     * 停牌 / 无价 / 源只回了资金流时 `changePct` 被上层兜成 0.0，读出来就是
     * 「主力净流入 0.00亿 … 股价基本走平」——把一个"没数据"写成了"持平"。
     * 这里显式传"报价是否已知"，未知时整句退回"不判方向"，不再拼出假的涨跌。
     */
    priceKnown: Boolean = true,
): String {
    val main = cap.mainNet
    val superAbs = kotlin.math.abs(cap.superNet)
    val largeAbs = kotlin.math.abs(cap.largeNet)
    val lead = when {
        main >= 0 -> "主力净流入 " + formatAmount(main)
        else -> "主力净流出 " + formatAmount(-main)
    }
    // 谁主导：超大单与自身阵营同向才算「主导」，不然是内部对冲
    val dominant = when {
        superAbs >= largeAbs * 1.15 && cap.superNet * main > 0 -> "以超大单为主"
        largeAbs >= superAbs * 1.15 && cap.largeNet * main > 0 -> "以大单为主"
        else -> "大单与超大单意见分歧"
    }
    if (!priceKnown) {
        // 报价未知：金额照样说（资金流是另一条腿，它自己有没有值由 cap 决定），但涨跌**不下结论**
        val sign = if (main >= 0) "净流入 " else "净流出 "
        return "主力" + sign + formatAmount(kotlin.math.abs(main)) +
            "，" + dominant + "；缺少有效当日报价，涨跌方向未知，不判多空"
    }
    val price = when {
        changePct > 0.05 -> "股价 +" + String.format(java.util.Locale.US, "%.2f%%", changePct)
        changePct < -0.05 -> "股价 " + String.format(java.util.Locale.US, "%.2f%%", changePct)
        else -> "股价基本走平"
    }
    val vol = volRatio?.let { "量能为 5 日均值 " + String.format(java.util.Locale.US, "%.1f", it) + " 倍" }
    // 量能基准缺失（不足 6 根日线：次新股 / 停牌复牌 / 该源没给够历史）时**不许提"放量/缩量"**。
    // 原来这里用 `(volRatio ?: 1.0)` 兜底，于是拿不到基准时会照样写出「属缩量上行」「缩量阴跌」——
    // 那是拿默认值当证据（审计 ui-truthfulness 第六条的同类问题：未知不能画成结论）。
    val burst = volRatio?.takeIf { it >= 1.15 } != null
    val verdict = when {
        volRatio == null -> when {
            main > 0 && changePct > 0.05 -> "属上行（缺量能基准，未判放缩量）"
            main > 0 && changePct < -0.05 -> "下跌中仍有承接，属逆势吸筹"
            main < 0 && changePct > 0.05 -> "股价上涨但主力在派发，注意高位风险"
            main < 0 && changePct < -0.05 -> "阴跌（缺量能基准，未判放缩量）"
            else -> "多空拉锯，方向未明"
        }
        main > 0 && changePct > 0.05 && burst -> "属放量上攻"
        main > 0 && changePct > 0.05 -> "属缩量上行，流入多为被动承接"
        main > 0 && changePct < -0.05 -> "下跌中仍有承接，属逆势吸筹"
        main < 0 && changePct > 0.05 -> "股价上涨但主力在派发，注意高位风险"
        main < 0 && changePct < -0.05 && burst -> "属放量下杀"
        main < 0 && changePct < -0.05 -> "缩量阴跌，抛压不算重"
        else -> "多空拉锯，方向未明"
    }
    return listOf(lead, dominant, price, vol, verdict).filterNotNull().joinToString("，")
}

// ---------------------------------------------------------------------------
// 资讯情绪（本地词表打分）
//
// 为什么是词表而不是模型：个股页手里只有 `NewsItem(title, summary, source, time)`，

// 比给一个来路不明的分数诚实的多 —— 命中词会逐个显示出来。
//
// 三条红线（评审定的）：
//   1. 不编造：一条可打分的标题都没有就整张卡不渲染，绝不显示「50 分 中性」这种假数据；

//   3. 不宣称预测：脚注写清「按标题词表打分，非预测，样本 N 条」。
// ---------------------------------------------------------------------------

/** 情绪词表条目：词 + 权重（正=利好，负=利空）。权重按"事件强度"给，不是拍脑袋：3=确定性事件、2=明显倾向、1=语气词。 */
private val SENTIMENT_WORDS: List<Pair<String, Int>> = listOf(
    // 利好（3 档：有确定结果的事件）
    "中标" to 3, "预增" to 3, "扭亏" to 3, "涨停" to 3, "回购" to 3, "增持" to 3,
    "突破" to 3, "创新高" to 3, "超预期" to 3, "获批" to 3, "分红" to 3, "签订" to 3,
    // 利好（2 档）
    "净买入" to 2, "加仓" to 2, "上调" to 2, "买入评级" to 2, "目标价" to 2, "放量" to 2,
    "流入" to 2, "增长" to 2, "受益" to 2, "利好" to 2, "提价" to 2, "扩产" to 2,
    "合作" to 2, "订单" to 2, "反弹" to 2, "走强" to 2, "领涨" to 2, "新高" to 2,
    // 利好（1 档：语气）
    "上涨" to 1, "回升" to 1, "回暖" to 1, "看好" to 1, "改善" to 1, "企稳" to 1, "活跃" to 1,
    // 利空（3 档）
    "跌停" to -3, "退市" to -3, "立案" to -3, "处罚" to -3, "亏损" to -3, "减持" to -3,
    "违约" to -3, "下调" to -3, "预亏" to -3, "暴雷" to -3, "造假" to -3, "停牌" to -3,
    // 利空（2 档）
    "净卖出" to -2, "减仓" to -2, "卖出评级" to -2, "风险" to -2, "诉讼" to -2, "质押" to -2,
    "流出" to -2, "利空" to -2, "下滑" to -2, "萎缩" to -2, "商誉" to -2, "解禁" to -2,
    "调查" to -2, "问询" to -2, "警示" to -2, "走弱" to -2, "领跌" to -2, "承压" to -2,
    // 利空（1 档）
    "下跌" to -1, "回落" to -1, "低迷" to -1, "谨慎" to -1, "放缓" to -1, "收窄" to -1,
)


private data class Sentiment(
    val score: Int,          // 0..100，50 = 中性
    val label: String,       // 偏多 / 中性 / 偏空
    val hits: List<Pair<String, Int>>,
    val sample: Int,         // 命中词表的条目数（真正参与打分的）
    val total: Int,          // 一共看了多少条资讯 —— 两个数都给，「样本 3/4 条」才不会让人以为只有 3 条新闻
)

private fun sentimentOf(news: List<NewsItem>): Sentiment? {
    if (news.isEmpty()) return null
    var pos = 0
    var neg = 0
    var sample = 0
    val hitWeights = LinkedHashMap<String, Int>()
    for (n in news) {
        // 标题 + 摘要一起看：很多标题只有「某公司公告」，方向词在摘要里
        val text = n.title + " " + n.summary
        var hit = false
        for ((w, weight) in SENTIMENT_WORDS) {
            if (!text.contains(w)) continue
            hit = true
            if (weight > 0) pos += weight else neg += -weight
            // 同一个词在多条资讯里重复命中只记一次强度，但计分按条数累计（越多人说越一致）
            hitWeights[w] = (hitWeights[w] ?: 0) + weight
        }
        if (hit) sample++
    }
    // 样本太少不给结论：1~2 条标题打出来的分是噪声，宁可整张卡不出现
    if (sample < 3) return null
    // 平滑到 10..90：`+ 2` 让 1:0 这种极窄样本不会直接顶到 100 分
    val raw = 50.0 + 50.0 * (pos - neg) / (pos + neg + 2)
    val score = raw.coerceIn(10.0, 90.0).toInt()
    val label = when {
        score >= 58 -> "偏多"
        score <= 42 -> "偏空"
        else -> "中性"
    }
    val hits = hitWeights.entries
        .sortedByDescending { kotlin.math.abs(it.value) }
        .take(5)
        .map { it.key to it.value }
    return Sentiment(score, label, hits, sample, news.size)
}

@Composable
private fun SentimentCard(s: Sentiment, modifier: Modifier = Modifier) {
    val pal = Pal.current
    val tone = when {
        s.score >= 58 -> pal.up
        s.score <= 42 -> pal.down
        else -> pal.flat
    }
    Column(modifier) {
        SectionHeader("资讯情绪")
        OsCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("情绪值", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                NumText(s.score.toString(), tone, 19.sp, FontWeight.Bold, align = TextAlign.Start)
                Spacer(Modifier.width(6.dp))
                Tag(s.label, tone)
                Spacer(Modifier.weight(1f))
                Text(
                    "样本 ${s.sample}/${s.total} 条",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
            Spacer(Modifier.height(9.dp))
            // 50 为中轴的刻度条：左红右绿（随 upIsRed 自动反转，颜色只取 pal）。
            // Canvas 的 draw lambda 里读不到 MaterialTheme，颜色必须在组合期先取出来。
            val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            val knobColor = MaterialTheme.colorScheme.surface
            Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                val r = size.height / 2f
                drawLine(trackColor, Offset(0f, r), Offset(size.width, r), strokeWidth = size.height, cap = StrokeCap.Round)
                val x = size.width * (s.score / 100f)
                // 已越过中轴的幅度用涨/跌色点出来，未越过的一侧留空
                val mid = size.width / 2f
                drawLine(tone.copy(alpha = 0.9f), Offset(minOf(mid, x), r), Offset(maxOf(mid, x), r), strokeWidth = size.height, cap = StrokeCap.Round)
                drawCircle(knobColor, radius = r * 1.15f, center = Offset(x, r))
                drawCircle(tone, radius = r * 0.95f, center = Offset(x, r))
            }
            Spacer(Modifier.height(10.dp))
            if (s.hits.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    s.hits.forEach { (w, weight) ->
                        val c = if (weight > 0) pal.up else pal.down
                        Text(
                            "$w ${if (weight > 0) "+" else "−"}${kotlin.math.abs(weight)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = c,
                            modifier = Modifier
                                .clip(OsShapes.thumb)
                                .background(c.copy(alpha = 0.12f))
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Text(
                "按标题词表打分 · 命中词已列出 · 非预测",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun CapitalFlowCard(
    cap: Capital,
    amount: Double,
    changePct: Double,
    volRatio: Double?,
    /** 当日报价是否已知（停牌/无价时 false）——见 `capitalReadout` 的 B-015/B-082 说明。 */
    priceKnown: Boolean = true,
    /** 港美的资金流是原币种（HKD/USD）：净流入与四档都要挂后缀，否则 19 亿会被读成人民币。 */
    currency: String? = null,
    /**
     * 用**另一个口径**算出的同日"主力净额"（拿不到为 null）。
     *
     * 只用来判断要不要在小字后加一句「口径差异较大」——**不参与任何计算**，
     * 卡里的数字永远来自 [cap] 这一个口径（见 `CapitalCaliber.kt` 的说明）。
     */
    crossMainNet: Double? = null,
    /**
     * 逐笔快照（A 股且这条腿可用时才有）。只用它算「主买/主卖手数比」——
     * `FlowSnapshot.buyRatioByLots` 是数据层算好的口径（高价股不会被单价放大），
     * 界面**不许**再拿金额比替代：两者在有高价股参与时结论会相反（`Model.kt:691`）。
     */
    flow: com.ceres.data.FlowSnapshot? = null,
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current
    val caliber = capitalCaliberNote(cap, crossMainNet)
    val mainTone = if (cap.mainNet >= 0) pal.up else pal.down
    val buckets = listOf(
        "超大单" to cap.superNet,
        "大单" to cap.largeNet,
        "中单" to cap.mediumNet,
        "小单" to cap.smallNet,
    )
    val maxAbs = buckets.maxOf { kotlin.math.abs(it.second) }.coerceAtLeast(1.0)
    val amountPct = if (amount > 0) cap.mainNet / amount * 100 else null

    SectionHeader("资金动向")
    OsCard(modifier) {
        // 0. 五档全 0 = 该源没给数据（不是"没有流入"）。
        // 港美资金卡曾因此显示过「0.00 亿 流入」：数字有、含义是假的，比空白更糟。
        if (!caliber.showNumbers) {
            Text(
                "该源暂未给出分档数据（${cap.source.ifBlank { "来源未标注" }}）",
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "${caliber.label} · 金额单位 ${currency ?: "元"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            )
            return@OsCard
        }

        // ① 主力净流入 + 占成交额比例
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "主力净流入",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            NumText(
                signedAmount(cap.mainNet),
                color = mainTone,
                size = 19.sp,
                weight = FontWeight.Bold,
                align = TextAlign.Start,
            )
            if (currency != null) {
                Text(
                    " " + currency,
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Spacer(Modifier.weight(1f))
            if (amountPct != null) {
                Text(
                    String.format(java.util.Locale.US, "%.1f%% 成交额", amountPct),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ② 双向条：中线向右=净流入（红），向左=净流出（绿），四档按同一比例尺堆叠，
        // 与下面四行一一对应 —— 一眼能看出「钱主要来自哪一档」。
        Spacer(Modifier.height(8.dp))
        val centerLineColor = MaterialTheme.colorScheme.outlineVariant
        Canvas(Modifier.fillMaxWidth().height(9.dp)) {
            val cx = size.width / 2f
            // 两侧各自铺满半幅：若按「单档最大值为满格」缩放，负的四档累加会跑出画布
            // （实拍过：中单+小单合计 9.7 亿，左半边整条被推出屏幕，看起来像没有流出）。
            val posSum = buckets.sumOf { if (it.second > 0) it.second else 0.0 }
            val negSum = buckets.sumOf { if (it.second < 0) -it.second else 0.0 }
            val scale = (size.width / 2f) / kotlin.math.max(posSum, negSum).coerceAtLeast(1.0).toFloat()
            var right = 0f
            var left = 0f
            buckets.forEachIndexed { i, (_, v) ->
                val w = (kotlin.math.abs(v) * scale).toFloat().coerceAtLeast(0f)
                val alpha = 0.95f - i * 0.16f
                if (v >= 0) {
                    drawRect(
                        color = pal.up.copy(alpha = alpha),
                        topLeft = Offset(cx + right, 0f),
                        size = Size(w, size.height),
                    )
                    right += w
                } else {
                    drawRect(
                        color = pal.down.copy(alpha = alpha),
                        topLeft = Offset(cx - left - w, 0f),
                        size = Size(w, size.height),
                    )
                    left += w
                }
            }
            drawRect(
                color = centerLineColor,
                topLeft = Offset(cx - 0.5f, 0f),
                size = Size(1f, size.height),
            )
        }

        // ③ 四档明细：标签 + 极细比例条 + 数值
        Spacer(Modifier.height(6.dp))
        buckets.forEach { (label, v) ->
            val tone = if (v >= 0) pal.up else pal.down
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 2.dp),
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(42.dp),
                )
                // B-081：四档条原来一律从**左端**长出来 —— 负值（净流出）也往右画，
                // 与上面那条「左=流出(跌色) / 右=流入(涨色)」的总条方向相反，读起来像符号反了。
                // 改成中轴对称：正数从中心向右、负数从中心向左，方向与总条同一套。
                com.ceres.ui.component.BucketBar(
                    value = v,
                    maxAbs = maxAbs,
                    inflow = pal.up,
                    outflow = pal.down,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    signedAmount(v),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = tone,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(66.dp),
                )
            }
        }

        // ③b 主买/主卖手数比（逐笔口径专属）。只在两侧都有方向时给，主卖为 0 是 `Infinity`
        //     ——那种情况印「—」而不是「∞」，也不印成"0"（`Model.kt:687` 的老坑）。
        val lots = flow?.takeIf { it.trades > 0 }?.buyRatioByLots?.takeIf { it.isFinite() && it > 0 }
        if (lots != null) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "主买/主卖手数比",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    com.ceres.data.units.Units.fmtPrice(lots),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = if (lots >= 1) pal.up else pal.down,
                )
                Spacer(Modifier.weight(1f))
                Text(

                    "逐笔口径 · 另附金额比 " + (if (cap.mainNet != 0.0) "见上方分档" else "—"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }
        }

        // ④ 当日资金解读（规则化一句话）
        Spacer(Modifier.height(8.dp))
        Text(
            capitalReadout(cap, changePct, volRatio, priceKnown = priceKnown),
            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            caliber.label + " · 主力 = 超大单 + 大单" +
                (caliber.diffHint?.let { " · $it" } ?: "") +
                (currency?.let { " · 金额单位 $it" } ?: ""),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        )
        // ③c 逐笔是否真的翻到了全天（`FlowSnapshot.tradedAmount` 存在的唯一目的，

        //     而这种缺**不会报错**——只有把"逐笔合计 / 快照成交额"摆出来才是自证的。

        val traded = flow?.tradedAmount ?: 0.0
        if (traded > 0 && amount > 0) {
            val cover = (traded / amount).coerceIn(0.0, 2.0)
            Spacer(Modifier.height(3.dp))
            Text(
                if (cover >= 0.95) "逐笔覆盖 " + coverPct(cover) + " 成交额"
                else "逐笔只覆盖 " + coverPct(cover) + " 成交额（分档可能偏低）",
                style = MaterialTheme.typography.labelSmall,
                color = if (cover >= 0.95) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                else pal.down.copy(alpha = 0.85f),
            )
        }
    }
}

/**
 * 逐笔成交（A 股个股专属）。
 *
 * 抽成 `LazyListScope` 扩展而不是写在 [StockScreen] 里：主函数已经接近 Kotlin 后端的
 * 单方法上限（`Couldn't transform method node ... OutOfMemoryError` 就是在这里炸的），
 * 逐笔又整块是"存在才出现"的可选信息，搬出去对阅读也是加分。
 */
private fun LazyListScope.tradesSection(
    secid: String,
    isIndex: Boolean,
    clockMarket: MarketClock.ClockMarket,
    detail: com.ceres.data.StockDetail?,
    skeletonPending: Set<String> = emptySet(),
    previewTradesOpen: Boolean,
    pal: com.ceres.ui.theme.StockPalette,
) {
    // 逐笔成交：只有 A 股个股有（港美/指数不渲染，数据层也没给）。
    // 用 `detail.trades`（数据层一次取 60 笔）：界面**默认收起**，点标题右侧「展开 15 笔」

    // 逐笔是"绝大多数时候不看"的信息，多铺 15 行会把关键指标继续往下顶。
    val trades = if (isIndex || clockMarket != MarketClock.ClockMarket.CN) emptyList() else detail?.trades.orEmpty()
    // 逐笔量的单位跟**市场**走，不写死「手」：这个列表当前只对 A 股渲染，但写死 HANDS 等于把
    // "港股逐笔也存在" 这件事焊死成 100 倍错误。判据仍只有 `isShareUnit()` 一份（Common.kt）。
    val tradeVolUnit = if (isShareUnit(secid)) VolumeUnit.SHARES else VolumeUnit.HANDS
    // 逐笔：拿到 0 笔也要说话，不许整块消失（2026-11-25 出图时发现过一次：
    // 腿返回空但没写 problem，于是"逐笔成交"这一节凭空不见了，看着像被移除的功能）。
    // 只有 A 股个股才谈这件事——指数没有逐笔成交、港美我们还没接逐笔腿，
    // 那是"没有这项"，不是"取不到"，所以整块不出现。
    if (trades.isEmpty() && detail != null && !isIndex && clockMarket == MarketClock.ClockMarket.CN) {
        val trState = com.ceres.data.parts.stateOf(
            com.ceres.data.parts.Parts.TRADES,
            hasData = false,
            problems = detail.problems,
        )
        val tradesRealProblem = detail.problems[com.ceres.data.parts.Parts.TRADES.id]
            ?.takeIf { it.isNotBlank() }
        val tradesWaiting = SkeletonFrame.TRADES in skeletonPending && tradesRealProblem == null
        item("trades-note") {
            SectionHeader("逐笔成交")
            Text(
                if (tradesWaiting) "正在补取…" else trState.note(com.ceres.data.parts.Parts.TRADES).orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
    // 港美期货没有逐笔腿（`trades()` 恒 Err，见 GlobalRepository）。
    // 2026-11-28 前这里是整块静默消失：页面里既没有标题也没有一句解释，
    // 与「源这一轮没回包」长得一模一样 —— 港美期货专项 T1 的静默空洞 P0。
    // 能力差异，所以不给重试、不写"稍后再试"，只说明这一项本来就没有。
    if (trades.isEmpty() && detail != null && !isIndex && clockMarket != MarketClock.ClockMarket.CN) {
        item("trades-capability") {
            SectionHeader("逐笔成交")
            com.ceres.ui.component.CapabilityNote(
                title = "该市场没有逐笔成交",
                detail = "逐笔明细来自交易所的成交回报，只有 A 股有这条通道；" +
                    "港美与期货的免费行情只给最新价与当日成交汇总，没有逐笔可画。",
                compact = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
    if (trades.isNotEmpty()) {
        item {

            // 不渲染再折叠的原因：折叠态也要组合与测量一次，而逐笔是"绝大多数时候不看"的信息，
            // 页面里前面还有 hero/图表/盘口，多铺 15 行会把关键指标继续往下顶。
            var tradeOpen by remember(secid, previewTradesOpen) { mutableStateOf(previewTradesOpen) }
            val shownTrades = trades.take(TRADES_PREVIEW)
            SectionHeader(
                "逐笔成交",
                trailing = {
                    Text(
                        if (tradeOpen) "收起" else "展开 $TRADES_PREVIEW 笔",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                        modifier = Modifier
                            .clip(OsShapes.thumb)
                            .clickable { tradeOpen = !tradeOpen }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                },
            )
            if (tradeOpen) OsCard(Modifier.fillMaxWidth()) {
                // 表头：三列定宽对齐，价格走 tabular（切数字时不抖）
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                    // 表头是文字（labelSmall），`pal.axis` 在浅色 #FFFFFF 上只有 3.22:1（r5d-03，r3d-12 同型残留）
                    Text("时间", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(72.dp))
                    Text("价格", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(80.dp))
                    // 表头跟着市场走：港美这一列是**股**，写死「手」等于给数字配错单位。
                    Text(
                        "量(手)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(72.dp),
                    )
                    Text("方向", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                shownTrades.forEach { t ->
                    // key 用「时间+价格+量」：逐笔本身没有 id，只用下标的话刷新插新笔会让状态错位
                    androidx.compose.runtime.key(t.time, t.price, t.volume) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(t.time.takeLast(8), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(72.dp))
                            NumText(formatPrice(t.price), if (t.side > 0) pal.up else if (t.side < 0) pal.down else MaterialTheme.colorScheme.onSurface, 12.sp, align = TextAlign.Start, modifier = Modifier.width(80.dp), columnWidth = 80.dp)
                            // 逐笔 volume 的单位 = 这个市场的单位（A 股手 / 港美股），由 tradeVolUnit 给；
                            // 2026-11-26 之前港美 `volume` 是手、要 ×100，那条规则已经作废（数据层直接给股）。
                            NumText(formatVolume(t.volume, tradeVolUnit), MaterialTheme.colorScheme.onSurfaceVariant, 11.sp, align = TextAlign.Start, modifier = Modifier.width(72.dp), columnWidth = 72.dp)
                            Text(
                                when { t.side > 0 -> "买"; t.side < 0 -> "卖"; else -> "平" },
                                style = MaterialTheme.typography.labelSmall,
                                color = when { t.side > 0 -> pal.up; t.side < 0 -> pal.down; else -> MaterialTheme.colorScheme.onSurfaceVariant },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
