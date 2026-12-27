package com.ceres.data.baostock

import com.ceres.data.diag.RuntimeLog


object BaostockCalendar {

    /** 交叉校验结果。`mismatches` 为空表示两边逐日一致。 */
    data class CrossCheck(
        val days: Int,
        val matched: Int,
        val mismatches: List<Mismatch>,
        /** 两边都认为开市的日子（用于"月历挡掉了某个开市日"这类排查）。 */
        val openDays: List<String>,
    ) {
        val consistent: Boolean get() = mismatches.isEmpty()
    }

    /** 某一天两边结论不同。 */
    data class Mismatch(val date: String, val exchangeSaysOpen: Boolean, val baostockSaysOpen: Boolean)

    /**
     * 纯函数比对：`exchangeOpenDays` 是月历给出的开市日集合（`yyyy-MM-dd`），
     * `baostockRows` 是 `tradeDates()` 的 `(date, isTradingDay)` 序列。
     *
     * 只比对**两边都覆盖到的日期**：区间端点常常一边有一边没有，那不算不一致。
     */
    fun compare(exchangeOpenDays: Set<String>, baostockRows: List<Pair<String, Boolean>>): CrossCheck {
        val bs = baostockRows.associate { it.first to it.second }
        val common = bs.keys.filter { it in exchangeOpenDays || isWeekday(it) }
        val mism = ArrayList<Mismatch>()
        var matched = 0
        for (day in common) {
            val exOpen = day in exchangeOpenDays
            val bsOpen = bs[day] ?: continue
            if (exOpen == bsOpen) matched++ else mism += Mismatch(day, exOpen, bsOpen)
        }
        return CrossCheck(
            days = bs.size,
            matched = matched,
            mismatches = mism.sortedBy { it.date },
            openDays = bs.filterValues { it }.keys.sorted(),
        )
    }

    /**
     * 比对并把结果写进 `RuntimeLog`（一条，不刷屏）。
     *
     * 返回值给调用方决定"要不要在 `MarketClock.tradeDaySource()` 里标成 DEGRADED"——
     * 那个入口归 perf/clock，我不越界，只把判据和日志准备好。
     */
    fun logIfInconsistent(range: String, cc: CrossCheck): Boolean {
        if (cc.consistent) return true
        val head = cc.mismatches.take(5).joinToString("；") {
            "${it.date} 月历=${if (it.exchangeSaysOpen) "开市" else "休市"} / baostock=${if (it.baostockSaysOpen) "开市" else "休市"}"
        }
        RuntimeLog.warn(
            "BAOSTOCK",
            "交易日历与深交所月历不一致（$range，共 ${cc.mismatches.size} 天）：$head" +
                " → 沿用月历，但请核对长假安排",
        )
        return false
    }

    private fun isWeekday(day: String): Boolean {
        val (y, m, d) = day.split("-").mapNotNull { it.toIntOrNull() }.plus(listOf(0, 0, 0)).take(3)
        if (y == 0) return false
        // 用日序号推星期：1970-01-01 是周四
        val epoch = daysFromCivil(y, m, d)
        val dow = ((epoch % 7) + 7 + 4) % 7 // 0=周日
        return dow != 0 && dow != 6
    }

    private fun daysFromCivil(y0: Int, m: Int, d: Int): Int {
        var y = y0
        if (m <= 2) y -= 1
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = if (m > 2) m - 3 else m + 9
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }
}
