package com.ceres.data.clock

import com.ceres.data.clock.MarketClock.ClockMarket
import com.ceres.data.clock.MarketClock.ClockNow


object CacheRevalidate {


    fun isMarketLive(now: ClockNow): Boolean =
        MarketClock.isLiveQuote(MarketClock.phase(now, ClockMarket.CN))

    /** 指定市场的「正在动」判定（epoch ms 入口；[market] 决定时段表与时区）。 */
    fun isMarketLive(nowMs: Long, market: ClockMarket = ClockMarket.CN): Boolean =
        MarketClock.isLiveQuote(MarketClock.phase(MarketClock.at(nowMs, market), market))

    /**
     * 最近一次"已经过去的收盘时刻"（epoch ms，A 股 15:00）。
     *
     * 三种情形都要落到"某个交易日的 15:00"：
     * - 今天是交易日且已过 15:00 → 今天 15:00；
     * - 今天是交易日但还没到 15:00（含早盘/午休/未开盘）→ 上一个交易日的 15:00；
     * - 今天不是交易日（周末/节假日）→ 上一个交易日的 15:00。
     *
     * 用 [MarketClock.prevTradeDay] 而不是"减 1 天"：跨周末/长假时减一天会落到休市日，
     * 那个时刻从来没有收盘，判据会把"周五收盘后的数据"误判成过期。
     */
    fun lastCloseBefore(nowMs: Long, market: ClockMarket = ClockMarket.CN): Long =
        MarketClock.lastCloseBefore(nowMs, market)

    /**
     * 要不要在后台再验证一次。
     *
     * @param storedAtMs 盘上/内存里那份数据的**取数时刻**（`Entry.at`）
     * @param nowMs 现在
     */
    fun shouldRevalidate(storedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        // 时钟回拨/未来时间戳：判不了"新旧"，宁可刷一次（刷失败也只是保留旧值，见 scheduleRefresh）。
        if (storedAtMs > nowMs) return true
        val now = MarketClock.at(nowMs)
        if (isMarketLive(now)) return true
        return storedAtMs < lastCloseBefore(nowMs)
    }

}
