package com.ceres.ui.analysis

import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange

import com.ceres.data.Bar
import com.ceres.data.clock.MarketClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ln
import kotlin.math.sqrt


object NewsBriefMarket {

    /** 与发现页大盘卡同口径：上证 / 深成指 / 创业板指。 */
    val INDEX_SECIDS = listOf("1.000001", "0.399001", "0.399006")
    val INDEX_NAMES = mapOf("1.000001" to "上证指数", "0.399001" to "深证成指", "0.399006" to "创业板指")

    const val BARS_NEEDED = 400
    const val YEAR_WINDOW = 250

    enum class DayMode { INTRADAY, PRE, CLOSED_TODAY, CLOSED_STALE }

    data class QuarterPct(val label: String, val pct: Double?)

    /** 单指数派生统计。null = 样本不足（不是 0）。 */
    data class IndexStat(
        val secid: String,
        val name: String,
        val lastDate: String,
        val lastClose: Double,
        val dayPct: Double?,
        val pct5: Double?,
        val pct20: Double?,
        val volRatio5to20: Double?,
        val ytdPct: Double?,
        val quarterPct: Double?,
        val quarters: List<QuarterPct>,
        val yearPct: Double?,
        val yearHigh: Double?,
        val yearLow: Double?,
        val maxDrawdown: Double?,
        val vol20AnnualPct: Double?,
        val barsUsed: Int,
        /** true = 这一行用了盘中未完成日线（[intradayStatOf]）：lastDate=today、dayPct=现价 vs 昨收。 */
        val live: Boolean = false,
    )

    /** 三个指数的整块 + 口径说明（页面与 prompt 都渲染这一块）。 */
    data class Block(
        val atMs: Long,
        val mode: DayMode,
        val today: String,
        val sessionLabel: String,
        /** 一句话口径，页面与 prompt 共用：`盘中（…），日线未完成，以下均基于 2026-12-19 收盘（共 120 根已完成日线）`。 */
        val basis: String,
        val stats: List<IndexStat>,
        val missing: List<String>,
    ) {
        val usable: Boolean get() = stats.isNotEmpty()
    }

    private val CN_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    private fun fmt(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = CN_TZ }
    private fun day(ms: Long) = fmt("yyyy-MM-dd").format(Date(ms))

    fun todayKey(atMs: Long): String = day(atMs)

    /** 交易日（跨周末/节假日由 MarketClock 判，不用日历猜）。 */
    fun tradingDate(atMs: Long): String {

        // 与 `Bar.date`（`2026-12-21`）直接比较永远不等 → 盘中未完成末根丢不掉（探针第 1 组因此红）。
        val raw = MarketClock.sessionTradingDate(MarketClock.at(atMs))
        return if (raw.length == 8 && raw.all { it.isDigit() }) {
            raw.substring(0, 4) + "-" + raw.substring(4, 6) + "-" + raw.substring(6)
        } else raw
    }

    /**
     * 裁成"已完成日线"：返回（已完成根, 口径模式）。
     *
     * 边界：`bars` 为空 → `(空, PRE)`；末根日期与交易日不同时一律不丢（源自己慢了一天的情形由 mode 表达）。
     */
    fun completed(bars: List<Bar>, atMs: Long): Pair<List<Bar>, DayMode> {
        val sorted = bars.sortedBy { it.date }
        if (sorted.isEmpty()) return emptyList<Bar>() to DayMode.PRE
        val clock = MarketClock.at(atMs, MarketClock.ClockMarket.CN)
        val st = MarketClock.sessionState(clock, MarketClock.ClockMarket.CN)
        val trading = tradingDate(atMs)
        val last = sorted.last()
        return when (st.session) {
            MarketClock.Session.TRADING, MarketClock.Session.LUNCH_BREAK, MarketClock.Session.CALL_AUCTION ->
                if (last.date == trading) sorted.dropLast(1) to DayMode.INTRADAY else sorted to DayMode.INTRADAY
            MarketClock.Session.PRE_OPEN, MarketClock.Session.AUCTION_GAP, MarketClock.Session.NON_TRADE_DAY ->
                sorted to DayMode.PRE
            MarketClock.Session.CLOSED ->
                if (last.date == trading) sorted to DayMode.CLOSED_TODAY else sorted to DayMode.CLOSED_STALE
        }
    }

    /** 单指数统计（[bars] 必须是已完成根；本函数不再裁）。样本 <2 根返回 null。 */
    fun statOf(secid: String, bars: List<Bar>): IndexStat? {
        val b = bars.sortedBy { it.date }
        if (b.size < 2) return null
        val n = b.size
        val last = b[n - 1]
        fun pct(from: Double?, to: Double?): Double? =
            if (from != null && to != null) pctChange(to, from, PctBasis.PREV_CLOSE) else null
        fun closeAt(idx: Int): Double? = if (idx in 0 until n) b[idx].close else null

        val v5 = if (n >= 5) b.takeLast(5).sumOf { it.volume } / 5.0 else null
        val v20 = if (n >= 20) b.takeLast(20).sumOf { it.volume } / 20.0 else null
        val volRatio = if (v5 != null && v20 != null && v20 > 0) v5 / v20 else null

        val year = last.date.substring(0, 4).toIntOrNull()
        val ytd = if (year != null) {
            val base = b.lastOrNull { (it.date.substring(0, 4).toIntOrNull() ?: year) < year }
            pct(base?.close, last.close)
        } else null

        val month = last.date.substring(5, 7).toIntOrNull() ?: 0
        val qStart = if (month > 0) String.format(Locale.US, "%s-%02d-01", last.date.substring(0, 4), quarterStartMonth(month)) else null
        val quarterPct = if (qStart != null) pct(b.lastOrNull { it.date < qStart }?.close, last.close) else null

        val quarters = quartersOf(b, year ?: 0, month, last.close)

        val oneYearAgo = if (n >= 2) {
            runCatching { fmt("yyyy-MM-dd").format(Date(parseDay(last.date)!! - 365L * 24 * 3_600_000)) }.getOrNull()
        } else null
        val yBase = oneYearAgo?.let { ago -> b.lastOrNull { it.date <= ago } }
        val yearPct = pct(yBase?.close, last.close)

        val win = b.takeLast(YEAR_WINDOW)
        val yHigh = if (win.size >= 20) win.maxOf { it.high } else null
        val yLow = if (win.size >= 20) win.minOf { it.low } else null
        val dd = if (win.size >= 20) maxDrawdown(win) else null
        val vol20 = if (n >= 21) annualVol(b.takeLast(21)) else null

        return IndexStat(
            secid = secid,
            name = INDEX_NAMES[secid] ?: secid.substringAfter('.'),
            lastDate = last.date,
            lastClose = last.close,
            dayPct = pct(b[n - 2].close, last.close),
            pct5 = pct(closeAt(n - 6), last.close),
            pct20 = pct(closeAt(n - 21), last.close),
            volRatio5to20 = volRatio,
            ytdPct = ytd,
            quarterPct = quarterPct,
            quarters = quarters,
            yearPct = yearPct,
            yearHigh = yHigh,
            yearLow = yLow,
            maxDrawdown = dd,
            vol20AnnualPct = vol20,
            barsUsed = n,
        )
    }


    fun intradayStatOf(secid: String, withToday: List<Bar>, done: List<Bar>): IndexStat? {
        val st = statOf(secid, withToday) ?: return null
        val base = statOf(secid, done)
        return st.copy(
            volRatio5to20 = base?.volRatio5to20,
            vol20AnnualPct = base?.vol20AnnualPct,
            live = true,
        )
    }

    /** 近 4 个季度的季度涨跌（含当前未完成季度，其"季末"取最后一根已完成日线）。 */
    private fun quartersOf(b: List<Bar>, year: Int, month: Int, lastClose: Double): List<QuarterPct> {
        if (year <= 0 || month <= 0) return emptyList()
        val curQ = (month - 1) / 3 + 1
        val labels = ArrayList<Pair<Int, Int>>(4)
        var y = year
        var q = curQ
        repeat(4) {
            labels.add(y to q)
            q -= 1
            if (q <= 0) { q = 4; y -= 1 }
        }
        labels.sortWith(compareBy({ it.first }, { it.second }))
        val out = ArrayList<QuarterPct>(4)
        for ((yy, qq) in labels) {
            val start = String.format(Locale.US, "%04d-%02d-01", yy, quarterStartMonth(qq * 3 - 2))
            val next = nextQuarterStart(yy, qq)
            val base = b.lastOrNull { it.date < start }?.close
            val end = b.lastOrNull { it.date >= start && it.date < next }?.close
                ?: if (yy == year && qq == curQ) lastClose else null
            val p = if (base != null && end != null) pctChange(end, base, PctBasis.PREV_CLOSE) else null
            out.add(QuarterPct("${yy}Q$qq", p))
        }
        return out
    }

    internal fun quarterStartMonth(q: Int): Int = ((q - 1) / 3) * 3 + 1

    private fun nextQuarterStart(y: Int, q: Int): String =
        if (q >= 4) String.format(Locale.US, "%04d-01-01", y + 1) else String.format(Locale.US, "%04d-%02d-01", y, q * 3 + 1)

    /** 最大回撤（peak→后续最低点），返回正百分比；只涨不跌返回 0.0。 */
    fun maxDrawdown(bars: List<Bar>): Double? {
        if (bars.isEmpty()) return null
        var peak = bars.first().close
        var worst = 0.0
        for (bar in bars) {
            if (bar.close > peak) peak = bar.close
            val dd = pctChange(bar.close, peak, PctBasis.PREV_CLOSE)
            if (dd != null) worst = maxOf(worst, -dd)
        }
        return worst
    }

    /** 日收益年化波动率：std(ln(c_t/c_{t-1})) × √250 × 100(%)。 */
    fun annualVol(bars: List<Bar>): Double? {
        if (bars.size < 3) return null
        val rets = ArrayList<Double>(bars.size - 1)
        for (i in 1 until bars.size) {
            val a = bars[i - 1].close
            val c = bars[i].close
            if (a > 0 && c > 0) rets.add(ln(c / a))
        }
        if (rets.size < 2) return null
        val mean = rets.sum() / rets.size
        val varr = rets.sumOf { (it - mean) * (it - mean) } / (rets.size - 1)
        return sqrt(varr) * sqrt(250.0) * 100.0
    }

    private fun parseDay(s: String): Long? = runCatching { fmt("yyyy-MM-dd").parse(s)?.time }.getOrNull()

    /** 组装整块；缺的指数进 [Block.missing]，不猜。 */
    fun block(atMs: Long, barsBySecid: Map<String, List<Bar>>): Block {
        val clock = MarketClock.at(atMs, MarketClock.ClockMarket.CN)
        val st = MarketClock.sessionState(clock, MarketClock.ClockMarket.CN)
        val today = tradingDate(atMs)
        val missing = ArrayList<String>()
        val stats = ArrayList<IndexStat>(3)
        val histDates = ArrayList<String>(3)
        var mode: DayMode? = null
        var doneCount = 0
        for (secid in INDEX_SECIDS) {
            val raw = barsBySecid[secid]
            if (raw.isNullOrEmpty()) { missing += INDEX_NAMES[secid] ?: secid; continue }
            val (done, m) = completed(raw, atMs)
            if (mode == null) { mode = m; doneCount = done.size }
            done.lastOrNull()?.date?.let { histDates += it }
            val sorted = raw.sortedBy { it.date }
            val hasToday = m == DayMode.INTRADAY && sorted.lastOrNull()?.date == today
            val s = if (hasToday) intradayStatOf(secid, sorted, done) else statOf(secid, done)
            if (s == null) missing += INDEX_NAMES[secid] ?: secid else stats += s
        }
        val mm = mode ?: DayMode.PRE
        val histLast = histDates.minOrNull()?.takeIf { it.isNotEmpty() } ?: "—"
        val statLast = stats.map { it.lastDate }.minOrNull() ?: "—"
        val liveN = stats.count { it.live }
        val basis = when (mm) {
            DayMode.INTRADAY -> when {
                liveN == 0 ->
                    "盘中（${st.label}），日线未完成，以下均基于 $histLast 收盘（共 $doneCount 根已完成日线）"
                liveN == stats.size ->
                    "盘中（${st.label} ${clock.hhmm}），今日日线未完成（以现价计）：日涨跌/5日/年初至今/本季按现价对历史收盘算；历史截至 $histLast 收盘（共 $doneCount 根已完成日线）；量比/20日波动只用已完成根"
                else ->
                    "盘中（${st.label} ${clock.hhmm}），部分指数今日日线未完成（以现价计，$liveN/${stats.size}）：其余截至 $histLast 收盘（共 $doneCount 根已完成日线）"
            }
            DayMode.PRE -> "盘前/未开盘（${st.label}），基于 $statLast 收盘（共 $doneCount 根已完成日线）"
            DayMode.CLOSED_TODAY -> "已收盘，含今日（$statLast）收盘"
            DayMode.CLOSED_STALE -> "已收盘，但日线源仍停在 $statLast（不是今日），以下均基于该日收盘"
        }
        return Block(atMs, mm, today, st.label, basis, stats, missing)
    }

    /** 给 prompt / 页面的一行：数字全部来自本块，缺就省略（文案层会写"缺"）。 */
    fun line(stat: IndexStat): String {
        val parts = ArrayList<String>(9)
        parts += "${stat.name} ${price(stat.lastClose)}"
        stat.dayPct?.let { parts += "日 ${pct(it)}" }
        stat.pct5?.let { parts += "5日 ${pct(it)}" }
        stat.pct20?.let { parts += "20日 ${pct(it)}" }
        stat.ytdPct?.let { parts += "年初至今 ${pct(it)}" }
        stat.quarterPct?.let { parts += "本季 ${pct(it)}" }
        stat.yearPct?.let { parts += "近1年 ${pct(it)}" }
        stat.maxDrawdown?.let { parts += "近1年最大回撤 -${pct(it)}" }
        stat.vol20AnnualPct?.let { parts += "20日年化波动 ${pct(it)}" }
        return parts.joinToString("；")
    }

    // 数字格式全走全站唯一实现（`component/Common.kt` 的 formatPrice/formatPct + `Units` 的 fmtPctBare）；
    // 这里原来手写 `String.format`，被 `tools/format_check.py` 的棘轮拦下（同一只票三种写法是真事故源）。
    private fun price(v: Double): String = com.ceres.ui.component.formatPrice(v)

    /** 百分比统一 `+1.23%` / `-0.45%`。 */
    fun pct(v: Double): String = com.ceres.ui.component.formatPct(v)
}
