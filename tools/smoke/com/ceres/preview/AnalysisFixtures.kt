package com.ceres.preview

import com.ceres.data.Bar
import com.ceres.data.Board
import com.ceres.data.Breadth
import com.ceres.data.Capital
import com.ceres.data.FinancialReport
import com.ceres.data.FinancialRow
import com.ceres.data.MarketRepository
import com.ceres.data.NewsItem
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.StockDetail
import com.ceres.ui.analysis.AnalysisContext
import com.ceres.ui.analysis.AnalysisOptions
import com.ceres.ui.analysis.MarketEnvironment
import com.ceres.ui.data.MockRepository
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 「AI 分析团队」探针的合成数据与假仓库。
 *
 * 为什么全部手搓而不复用 `MockRepository`：
 * 1) 探针要**可复现**——MockRepository 的行情随版本改动，断言会跟着飘；
 * 2) 探针要**造病态数据**（缺财报、缺资金、全失败、慢响应），Mock 没有这些开关；
 * 3) 探针要**数调用次数**——「关掉的维度不该联网」只能靠计数验证，光看结果看不出来。
 *
 * 所以这里给一份确定性的行情/K线/资金/财报/资讯，加一个能注错、能延迟、能记次数的
 * [FxRepo]。所有数值都写死在函数里，同一个 seed 永远同一组 K 线。
 */

// ─────────────────────────────────────────────── 合成数据

/** 一天一根的确定性 K 线：sin 波 + 线性漂移，避免"单调上涨"这种一看就假的形态。 */
fun fxBars(
    n: Int = 120,
    start: Double = 20.0,
    drift: Double = 0.0016,
    amp: Double = 0.018,
    seed: Int = 7,
): List<Bar> {
    val out = ArrayList<Bar>(n)
    var prev = start
    for (i in 0 until n) {
        val wave = sin((i + seed) * 0.37) * amp + sin((i + seed) * 0.11) * amp * 0.45
        val close = (prev * (1.0 + drift + wave)).coerceAtLeast(1.0)
        val open = prev * (1.0 + wave * 0.35)
        val high = maxOf(open, close) * 1.006
        val low = minOf(open, close) * 0.994
        out += Bar(
            date = fxDate(i),
            open = fx2(open),
            close = fx2(close),
            high = fx2(high),
            low = fx2(low),
            volume = (8_000 + i * 37) * 100.0,
            amount = fx2(close * (8_000 + i * 37) * 100.0),
        )
        prev = close
    }
    return out
}

/** 从 start 起 120 个"日期"：只用于排序/时间衰减，不要求是真实交易日。 */
private fun fxDate(i: Int): String {
    val month = 1 + (i / 28) % 12
    val day = 1 + i % 28
    return "2025-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
}

private fun fx2(v: Double) = (v * 100.0).roundToInt() / 100.0

fun fxQuote(
    secid: String = "1.600519",
    name: String = "测试股",
    price: Double = 100.0,
    prevClose: Double = 98.0,
    turnover: Double = 2.4,
    pe: Double = 22.0,
    limitUp: Double = 0.0,
    limitDown: Double = 0.0,
): Quote {
    val bars = fxBars(60, start = price * 0.92)
    return Quote(
        secid = secid,
        code = secid.substringAfter('.'),
        name = name,
        price = price,
        prevClose = prevClose,
        open = prevClose * 1.002,
        high = price * 1.01,
        low = prevClose * 0.99,
        volume = 152_000.0,
        amount = fx2(price * 152_000.0),
        turnover = turnover,
        pe = pe,
        pb = 3.1,
        marketCap = 1.2e12,
        floatCap = 9.8e11,
        amplitude = abs(price / prevClose - 1.0) * 100.0 + 1.2,
        limitUp = limitUp,
        limitDown = limitDown,
    ).also { if (bars.isEmpty()) error("bars") }
}

fun fxCapital(mainNet: Double = 8.6e7, secid: String = "1.600519") = Capital(
    secid = secid,
    mainNet = mainNet,
    superNet = mainNet * 0.55,
    largeNet = mainNet * 0.45,
    mediumNet = -mainNet * 0.3,
    smallNet = -mainNet * 0.7,
    source = "东方财富",
)

/** 八期财报，营收/净利逐年 +18% / +22%，毛利率稳、ROE 稳 —— 用来测"同比/环比能不能算对"。 */
fun fxFinancials(rows: Int = 8): FinancialReport {
    val list = ArrayList<FinancialRow>(rows)
    for (i in 0 until rows) {
        val year = 2025 - i / 2
        val quarter = if (i % 2 == 0) "Q4" else "Q2"
        list += FinancialRow(
            period = "$year-$quarter",
            revenue = 1.0e10 / (1.18.pow(i)),
            netProfit = 2.4e9 / (1.22.pow(i)),
            grossMargin = 61.5 - i * 0.4,
            roe = 18.2 - i * 0.3,
            debtRatio = 24.0 + i * 0.5,
            eps = 2.15 / (1.22.pow(i)),
            ocf = 2.1e9 / (1.15.pow(i)),
        )
    }
    return FinancialReport(rows = list, source = "合成财报")
}

private fun Double.pow(n: Int): Double {
    var r = 1.0
    repeat(n) { r *= this }
    return r
}

fun fxNews(bullish: Boolean = true, n: Int = 6): List<NewsItem> = (0 until n).map { i ->
    NewsItem(
        id = "fx-$i",
        title = if (bullish) "公司中标 ${(i + 1) * 3} 亿元订单，机构上调评级" else "公司股东减持 ${(i + 1)}%，监管问询",
        summary = if (bullish) "订单增长带动明年业绩预期上修" else "减持与问询叠加，短期承压",
        source = "合成资讯",
        time = "11-21 09:${(10 + i).toString().padStart(2, '0')}",
    )
}

/** 市场环境：bullish=true 普涨（涨 3200 跌 1800、涨停 60），false 普跌（涨 900 跌 4600、跌停 40）。 */
fun fxEnv(bullish: Boolean = true): MarketEnvironment = if (bullish) {
    MarketEnvironment(
        label = "普涨",
        breadthUp = 3200,
        breadthDown = 1800,
        limitUp = 60,
        limitDown = 4,
        amountYuan = 1.1e12,
        indices = listOf("上证" to 0.86, "深成" to 1.12, "创业板" to 1.44),
        hotBoards = listOf("半导体" to 3.2, "算力" to 2.7),
        note = "合成环境：普涨",
    )
} else {
    MarketEnvironment(
        label = "普跌",
        breadthUp = 900,
        breadthDown = 4600,
        limitUp = 6,
        limitDown = 40,
        amountYuan = 7.2e11,
        indices = listOf("上证" to -1.32, "深成" to -1.88, "创业板" to -2.41),
        hotBoards = listOf("黄金" to 0.9),
        note = "合成环境：普跌",
    )
}

fun fxCtx(
    quote: Quote? = fxQuote(),
    bars: List<Bar> = fxBars(),
    capital: Capital? = fxCapital(),
    financials: FinancialReport? = fxFinancials(),
    news: List<NewsItem> = emptyList(),
    environment: MarketEnvironment = fxEnv(true),
    options: AnalysisOptions = AnalysisOptions(),
    name: String = quote?.name ?: "测试股",
): AnalysisContext = AnalysisContext(
    secid = quote?.secid ?: "1.600519",
    name = name,
    quote = quote,
    detail = quote?.let { StockDetail(quote = it, bars = bars) },
    bars = bars,
    capital = capital,
    financials = financials,
    news = news,
    environment = environment,
    options = options,
)

/** 「什么都没给」的上下文：五路分析师都应该中性降权而不是崩。 */
fun fxEmptyCtx(options: AnalysisOptions = AnalysisOptions()): AnalysisContext = AnalysisContext(
    secid = "1.600519",
    name = "空数据股",
    quote = null,
    bars = emptyList(),
    capital = null,
    financials = null,
    news = emptyList(),
    environment = MarketEnvironment(),
    options = options,
)

// ─────────────────────────────────────────────── 假仓库

/**
 * 可注错、可延迟、可计数的仓库。
 *
 * 用 `MarketRepository by MockRepository()` 委托：接口以后加方法不用改这里（免疫契约增长），
 * 只覆写探针真正关心的方法。所有调用都写进 [calls]，用来断言"关掉的维度根本不发请求"。
 */
class FxRepo(
    private val quoteMap: Map<String, Quote> = mapOf("1.600519" to fxQuote()),
    private val barList: List<Bar>? = fxBars(),
    private val capitalValue: Capital? = fxCapital(),
    private val finReport: FinancialReport? = fxFinancials(),
    private val newsList: List<NewsItem> = fxNews(true),
    private val breadthValue: Breadth? = Breadth(limitDown = 4, down = 1800, flat = 120, up = 3200, limitUp = 60, totalAmount = 1.1e12),
    private val boardsValue: List<Board> = listOf(
        Board("BK0447", "半导体", 3.2, upCount = 42, downCount = 8, leaderName = "测试龙头", leaderPct = 10.0, netInflow = 8.6e8),
        Board("BK0896", "白酒", -0.8, upCount = 6, downCount = 24, leaderName = "测试酒", leaderPct = 2.1, netInflow = -3.2e8),
    ),
    private val constituentsValue: List<Quote> = listOf(
        fxQuote("1.600519", "测试股", 100.0, 98.0),
        fxQuote("0.300750", "测试二号", 50.0, 49.0),
    ),
    /** 每次取数前 sleep 多少毫秒：给取消测试用。 */
    private val delayMs: Long = 0,
    /** 所有取数都失败：给"缺数据也不许整体失败"的测试用。 */
    private val failAll: Boolean = false,
) : MarketRepository by MockRepository() {

    val calls: MutableMap<String, Int> = ConcurrentHashMap()

    private fun hit(name: String) {
        calls[name] = (calls[name] ?: 0) + 1
    }

    private suspend fun gate(name: String) {
        hit(name)
        if (delayMs > 0) delay(delayMs)
    }

    private fun <T> fail(): Result<T> = Result.Err("合成失败：$failAll")

    override suspend fun indices(): Result<List<Quote>> {
        gate("indices")
        if (failAll) return fail()
        return Result.Ok(listOf(fxQuote("1.000001", "上证指数", 3533.79, 3520.0)))
    }

    override suspend fun quotes(secids: List<String>): Result<List<Quote>> {
        gate("quotes")
        if (failAll) return fail()
        val got = secids.mapNotNull { quoteMap[it] }
        return if (got.isEmpty()) Result.Err("合成行情缺失") else Result.Ok(got)
    }

    override suspend fun bars(secid: String, klt: Int, limit: Int): Result<List<Bar>> {
        gate("bars")
        if (failAll) return fail()
        val list = barList ?: return Result.Err("合成无 K 线")
        return Result.Ok(list.takeLast(limit))
    }

    override suspend fun capital(secid: String): Result<Capital> {
        gate("capital")
        if (failAll) return fail()
        return capitalValue?.let { Result.Ok(it) } ?: Result.Err("合成无资金流")
    }

    override suspend fun financials(secid: String): Result<FinancialReport> {
        gate("financials")
        if (failAll) return fail()
        return finReport?.let { Result.Ok(it) } ?: Result.Err("合成无财报")
    }

    override suspend fun news(secid: String?, limit: Int): Result<List<NewsItem>> {
        gate("news")
        if (failAll) return fail()
        return Result.Ok(newsList.take(limit))
    }

    override suspend fun detail(secid: String): Result<StockDetail> {
        gate("detail")
        if (failAll) return fail()
        val q = quoteMap[secid] ?: return Result.Err("合成无详情")
        return Result.Ok(StockDetail(quote = q, bars = barList.orEmpty()))
    }

    override suspend fun breadth(): Result<Breadth> {
        gate("breadth")
        if (failAll) return fail()
        return breadthValue?.let { Result.Ok(it) } ?: Result.Err("合成无涨跌分布")
    }

    override suspend fun boards(kind: com.ceres.data.BoardKind, limit: Int): Result<List<Board>> {
        gate("boards")
        if (failAll) return fail()
        return Result.Ok(boardsValue.take(limit))
    }

    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> {
        gate("constituents")
        if (failAll) return fail()
        return if (boardCode.isBlank()) Result.Err("合成板块代码为空") else Result.Ok(constituentsValue.take(limit))
    }

    override suspend fun rank(kind: com.ceres.data.RankKind, limit: Int): Result<List<Quote>> {
        gate("rank")
        if (failAll) return fail()
        return Result.Ok(quoteMap.values.take(limit))
    }

    fun count(name: String): Int = calls[name] ?: 0
}
