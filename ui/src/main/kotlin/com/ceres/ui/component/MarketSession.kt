package com.ceres.ui.component

import com.ceres.data.clock.MarketClock

/**
 * 交易时段适配层 —— **只是壳，真值全部来自 [MarketClock]**。
 *
 * 历史包袱：这个对象原本自己算时间（只看周末、不看节假日；`570..690` 把 11:30 和 15:00
 * 当闭区间仍报"交易中"；`isOpen = mins < 900` 少算 15:00 整那一分钟；label 只有 5 档），
 * 和 `data.clock.MarketClock` 的七档体系打架。**不要**再往这里加任何时间判断。
 *
 * 目前仍被两个不是我的文件引用（所以不能删）：
 * - `ui/src/main/kotlin/com/ceres/ui/chart/Charts.kt:294` → `!MarketSession.now().isOpen`
 *   （图表"已收盘就停笔"），改成走 MarketClock 后节假日也能正确停笔。
 * - `ui/src/main/kotlin/com/ceres/ui/analysis/Environment.kt:81` → 分析报告的"当日市场环境"，
 *   节假日会从错误的"未开盘"变成正确的 `NON_TRADE_DAY`。
 * 这两处换掉之后本文件即可删除。
 */
object MarketSession {

    data class Phase(
        /** 短标签：未开盘 / 集合竞价 / 待开盘 / 交易中 / 午间休市 / 已收盘 / 非交易日 */
        val label: String,
        val isOpen: Boolean,
        /** 0..1，按 240 个交易分钟算，午休停在 0.5 */
        val progress: Float,
        /** "HH:mm" 交易所本地时间 */
        val clock: String,
    )

    /** @param market 哪个市场的时段（行情页/表盘要跟着当前市场走，默认 A 股保持旧行为）。 */
    fun now(market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN): Phase =
        of(MarketClock.sessionState(market))

    fun of(state: MarketClock.SessionState): Phase = Phase(
        label = dialLabel(state),
        isOpen = sessionGroup(state.session) == SessionGroup.LIVE,
        progress = state.progress,
        clock = clockText(state),
    )
}
