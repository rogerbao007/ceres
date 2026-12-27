package com.ceres.data.local

import com.ceres.data.clock.MarketClock
import com.ceres.data.localdb.BarsFreshness
import com.ceres.data.localdb.LocalDbFormat


object BarsGate {

    /** 复权口径：不复权 / 前复权 / 后复权（与 `LocalDbFormat.ADJUST_*` 同值，直接透传）。 */
    const val ADJUST_NONE = LocalDbFormat.ADJUST_NONE
    const val ADJUST_QFQ = LocalDbFormat.ADJUST_QFQ
    const val ADJUST_HFQ = LocalDbFormat.ADJUST_HFQ

    /**
     * 重叠交易日比价容差。**沿用 TDX 侧的 0.5%**：正常的价格修正极少超过它，
     * 而前复权/后复权切换、除权除息会让整段历史整体平移，通常远超它。
     */
    const val REBASE_TOLERANCE = BarsFreshness.REBASE_TOLERANCE

    /** 判定结果。字段与 `BarsFreshness.Verdict` 一一对应，只是把"哪个腿在用"也带上，便于日志对齐。 */
    data class Decision(
        val action: BarsFreshness.Action,
        /** 该向服务器要多少根（UP_TO_DATE / NOT_APPLICABLE 时为 0）。 */
        val fetchBars: Int,
        /** 需要补的起点（日序号，`LocalDbFormat` 口径）；其余情况 -1。 */
        val fromDay: Int,
        val partialToday: Boolean,
        val keepLocalTail: Boolean,
        val reason: String,
        /** 触发整份重拉的自证判据命中情况（null = 没命中）。 */
        val rebasePct: Double? = null,
    ) {
        val upToDateOrNA: Boolean
            get() = action == BarsFreshness.Action.UP_TO_DATE || action == BarsFreshness.Action.NOT_APPLICABLE
    }

    /**
     * 主判据。
     *
     * @param period TDX/LocalDb 周期码（4=日、5=周、6=月、10=季、11=年；0/1/2/3/7/8=分钟类，分钟类直接 NOT_APPLICABLE）
     * @param lastLocalDay 本地最后一根的日序号（-1 = 没有）。日序号用 `LocalDbFormat.dayOf("2026-11-20")` 算。
     * @param expectedSettledDay 最近一个已定稿交易日（日序号），由 `BarsFreshness.expectedSettledDay(clock)` 算
     * @param adjust 本次请求的复权口径
     * @param clock 市场时钟（调用方传 `MarketClock.now()`，探针可造任意时刻）
     * @param localAdjust 本地那份数据存储时的复权口径（三腿都应传；不明时传 [adjust]）
     * @param overlapMismatchPct 重叠交易日的收盘价比价差（0.02 = 2%）。传 null 表示没比过；
     *   超过 [REBASE_TOLERANCE] 时**无视其它结论**强制 [BarsFreshness.Action.FULL_RELOAD]。
     */
    fun judge(
        period: Int,
        lastLocalDay: Int,
        expectedSettledDay: Int,
        adjust: Int,
        clock: MarketClock.ClockNow,
        localAdjust: Int = adjust,
        overlapMismatchPct: Double? = null,
        /**
         * 本地那份是不是**原始价**（`LocalDbFormat.FLAG_ADJ_RAW`）。默认 false = 旧行为。
         *
         * 存在的唯一目的：让体检日志能打出 `FETCH_FACTORS`（"K 线已最新、只是因子要补"）。
         * 这条判据之前只在仓库层补，`BarsGate.line()` 的日志里看不到，属于**可见性缺口**。
         */
        rawStore: Boolean = false,

        factorLastDay: String? = null,
    ): Decision {
        if (overlapMismatchPct != null && overlapMismatchPct > REBASE_TOLERANCE) {
            return Decision(
                action = BarsFreshness.Action.FULL_RELOAD,
                fetchBars = BarsFreshness.MAX_BARS_PER_REQUEST,
                fromDay = -1,
                partialToday = false,
                keepLocalTail = true,
                reason = "重叠交易日收盘价差 ${pct(overlapMismatchPct)} > ${pct(REBASE_TOLERANCE)}：判定复权基准已变，整份重拉",
                rebasePct = overlapMismatchPct,
            )
        }
        val v = BarsFreshness.judge(
            period = period,
            lastLocalDay = lastLocalDay,
            expectedSettledDay = expectedSettledDay,
            adjust = adjust,
            clock = clock,
            localAdjust = localAdjust,
            rawStore = rawStore,
            factorLastDay = dayOf(factorLastDay),
        )
        return Decision(
            action = v.action,
            fetchBars = v.fetchBars,
            fromDay = v.fromDay,
            partialToday = v.partialToday,
            keepLocalTail = v.keepLocalTail,
            reason = v.reason,
        )
    }


    fun judgeFromLastBar(
        period: Int,
        lastBarDate: String?,
        adjust: Int,
        clock: MarketClock.ClockNow = MarketClock.now(),
        localAdjust: Int = adjust,
        overlapMismatchPct: Double? = null,
        rawStore: Boolean = false,
        factorLastDay: String? = null,
    ): Decision = judge(
        period = period,
        lastLocalDay = dayOf(lastBarDate),
        expectedSettledDay = BarsFreshness.expectedSettledDay(clock).day,
        adjust = adjust,
        clock = clock,
        localAdjust = localAdjust,
        overlapMismatchPct = overlapMismatchPct,
        rawStore = rawStore,
        factorLastDay = factorLastDay,
    )


    fun dayOf(raw: String?): Int {
        if (raw.isNullOrBlank()) return -1
        val d = raw.trim()
        val iso = when {
            d.length >= 10 && d[4] == '-' -> d.substring(0, 10)
            d.length >= 8 && d.all { it.isDigit() } ->
                d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6, 8)
            d.length >= 10 && d[4] == '/' -> d.substring(0, 4) + "-" + d.substring(5, 7) + "-" + d.substring(8, 10)
            else -> return -1
        }
        return LocalDbFormat.dayOf(iso)
    }

    /** 日序号 → `yyyy-MM-dd`（本地库与日志统一用这个写法）。 */
    fun dateOf(day: Int): String = LocalDbFormat.dateOf(day)

    /** 一行摘要（日志/诊断用）。 */
    fun line(d: Decision): String {
        val pct = d.rebasePct?.let { " rebase=${pct(it)}" } ?: ""
        return "${d.action} fetch=${d.fetchBars} from=${if (d.fromDay >= 0) dateOf(d.fromDay) else "-"} " +
            "partialToday=${d.partialToday} keepTail=${d.keepLocalTail}$pct · ${d.reason}"
    }

    private fun pct(v: Double) = String.format(java.util.Locale.US, "%.2f%%", v * 100)
}
