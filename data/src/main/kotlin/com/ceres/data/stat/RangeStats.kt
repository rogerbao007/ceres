package com.ceres.data.stat

import com.ceres.data.Bar

/**
 * 区间统计（52 周高低、N 日涨跌）——**口径写进名字，算一次给全端用**。
 *
 * 为什么要有这个文件：同一个"52 周最高"在 UI 里各算一遍，分母就会有人用 `high` 有人用 `close`，
 * "距高点还有多少"这种百分比立刻出现两个版本。所以数据层出数、名字里带窗口与分母口径，UI 只做格式化。
 */
object RangeStats {

    /** 一年交易日（A 股 242、美股 252，统一取 252 —— 表示"近 252 根日 K"，不是自然年）。 */
    const val WINDOW_252D = 252

    /**
     * 近 [window] 根日 K 的最高/最低（**用 K 线自己的 high/low**，不是收盘价）。
     *
     * 至少 [minBars] 根才算数：上市 10 天的新股拿 10 天算"52 周高低"是假的，宁可空着。
     */
    fun highLow(bars: List<Bar>, window: Int = WINDOW_252D, minBars: Int = 60): Pair<Double, Double>? {
        if (bars.size < minBars) return null
        val tail = bars.takeLast(window)
        var hi = 0.0
        var lo = 0.0
        for (b in tail) {
            if (b.high > hi) hi = b.high
            if (b.low > 0.0 && (lo == 0.0 || b.low < lo)) lo = b.low
        }
        return if (hi > 0.0 && lo > 0.0 && hi >= lo) hi to lo else null
    }

    /**
     * 现价距 [high] 的百分比（**负数=低于高点**，0=正好在高点）。分母固定是"区间最高价"。
     */
    fun offHighPct(price: Double, high: Double): Double =
        if (price <= 0.0 || high <= 0.0) 0.0 else (price - high) / high * 100.0

    /**
     * 近 [n] 个交易日涨跌幅（%），输入按时间升序。不足 n+1 个点返回 null
     * （**不许"有多少算多少"**：那会把"近 60 日"变成"近 12 日"还照样标 60 日）。
     */
    fun changeNd(values: List<Double>, n: Int): Double? {
        if (n <= 0 || values.size < n + 1) return null
        val last = values[values.size - 1]
        val base = values[values.size - 1 - n]
        if (last <= 0.0 || base <= 0.0) return null
        return (last - base) / base * 100.0
    }
}
