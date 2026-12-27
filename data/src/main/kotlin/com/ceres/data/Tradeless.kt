package com.ceres.data

/**
 * "今天一笔都没成交"的唯一判定（停牌 / 全天无成交 / 退市整理的最后一天都落在这里）。
 *
 * 为什么要抽成一个函数：`quotesBatch()` 与 `detail()` 是**两个入口**，过去各自写了一份
 * `price <= 0` 的判断，结果同一只债在两个页面上一个显示"停牌"、一个显示"价格 0.00"。
 * 那不是数据错，是**两套口径**——同一个量只能有一个判定函数，这是这个文件的全部意义。
 *
 * 判定三条，缺一不可：
 * 1. 价格缺失（`price <= 0`）：源明确说"没有价"（东财 `f2 == "-"`、新浪空 payload）。
 * 2. 量额同时为 0：价格还能带出昨收价（很多源停牌时给昨收），这时只有量额能说明"今天没成交"。
 * 3. **开市时段内**：盘前/盘后所有票的量额天然是 0，不判时段就会把全市场标成停牌——那是另一种说谎。
 */
object Tradeless {

    /**
     * @param price 最新价（0 或负 = 源没给）
     * @param volume 成交量（**单位不敏感**，只判是否为 0）
     * @param amount 成交额（同上）
     * @param sessionOpen 当前是否在开市时段（默认实时取 `MarketClock`，测试可注入）
     */
    fun of(
        price: Double,
        volume: Double,
        amount: Double,
        sessionOpen: Boolean = com.ceres.data.clock.MarketClock.sessionState().isOpen,
    ): Boolean = price <= 0.0 || (volume <= 0.0 && amount <= 0.0 && sessionOpen)

    /**
     * 带昨收的版本：**收盘后/盘前**也能判出"今天一笔没成交"。
     *
     * 为什么需要它：上面 [of] 的 `sessionOpen` 限制是对的（盘前全市场量额天然为 0，
     * 不限定时段会把 5000 只全标停牌），但它同时把**收盘后**的判定一起关掉了 ——
     * 收盘后量额仍为 0 而价格停在昨收，含义是"今天真的一笔没成交"（停牌/退市整理/全天无成交），
     * 与"收盘了所以今天没有新成交"是两件事：后者**价格在动、量额是当天累计**。
     *
     * 2026-12-04 实测（15:21 收盘后）：南银转债 `price=144.967 prev=144.967 vol=0 amt=0`
     * 而 `suspended=false` —— 界面把它当"今天 144.967 收盘"的正常票。
     *
     * 判据：量额同时为 0 **且** 价格与昨收完全相同（两条同时成立才算）。
     * 只判量额为 0 会把"收盘后最早那几秒还没算完当日量"误杀成停牌（那种情况价格是动的）。
     * 开市时段走 [of]（那时"价格没动 + 量额为 0"确实可疑，但一开始就判停更准）。
     */
    fun ofSessionAware(
        price: Double,
        prevClose: Double,
        volume: Double,
        amount: Double,
    ): Boolean {
        if (price <= 0.0) return true
        val open = com.ceres.data.clock.MarketClock.sessionState().isOpen
        if (open) return volume <= 0.0 && amount <= 0.0
        // 非盘中：量额为 0 且价格一动不动 —— 今天确实没成交
        return volume <= 0.0 && amount <= 0.0 && prevClose > 0.0 &&
            kotlin.math.abs(price - prevClose) < 1e-9
    }

}
