package com.ceres.data.clock

import com.ceres.data.clock.MarketClock.ClockMarket
import com.ceres.data.clock.MarketClock.ClockNow
import com.ceres.data.clock.MarketClock.Session


object CacheRevalidate {


    fun isMarketLive(now: ClockNow): Boolean = when (MarketClock.sessionState(now, ClockMarket.CN).session) {
        Session.CALL_AUCTION, Session.TRADING -> true
        else -> false
    }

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
    fun lastCloseBefore(nowMs: Long): Long {
        val c = MarketClock.at(nowMs)
        val closing = c.minutes >= MarketClock.CLOSE
        val day = if (c.isTradeDay && closing) c.date else MarketClock.prevTradeDay(c.date)
        return startOfDayMs(day) + MarketClock.CLOSE * 60_000L
    }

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

    /** `yyyy-MM-dd` 当天 00:00（市场时区）的毫秒：[MarketClock.at] 的分钟数 0 就是它。 */
    private fun startOfDayMs(date: String): Long = MarketClock.at(date, 0).epochMillis
}
