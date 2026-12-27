// gate: quick 20
package com.ceres.preview

import com.ceres.data.clock.MarketClock
import com.ceres.data.clock.MarketClock.ClockMarket
import com.ceres.data.perf.DayPolicy.Dataset
import com.ceres.ui.component.PollPolicy

fun main() {
    val clock = MarketClock.now(ClockMarket.CN).copy(isTradeDay = true)
    var pass = 0
    var fail = 0
    fun checkSlot(market: ClockMarket, minute: Int, want: Int, trade: Boolean = true) {
        val st = MarketClock.sessionState(clock.copy(minutes = minute, isTradeDay = trade), market)
        for (dataset in listOf(null, Dataset.QUOTES, Dataset.TRENDS, Dataset.BARS)) {
            val actual = PollPolicy.effectivePeriod(2, st, dataset)
            if (actual == want) pass++ else {
                println("FAIL $market $minute ${st.session} $dataset expected=$want actual=$actual")
                fail++
            }
        }
    }
    checkSlot(ClockMarket.CN, 145, 0)
    checkSlot(ClockMarket.CN, 549, 0)
    checkSlot(ClockMarket.CN, 550, 60)
    checkSlot(ClockMarket.CN, 555, 20)
    checkSlot(ClockMarket.CN, 565, 20)
    checkSlot(ClockMarket.CN, 570, 2)
    checkSlot(ClockMarket.CN, 690, 0)
    checkSlot(ClockMarket.CN, 780, 2)
    checkSlot(ClockMarket.CN, 900, 0)
    checkSlot(ClockMarket.CN, 600, 0, false)
    for (market in ClockMarket.values()) {
        val p = MarketClock.profile(market)
        val start = p.auction?.first ?: p.sessions.first().first
        checkSlot(market, start - 6, 0)
        checkSlot(market, start - 5, 60)
        checkSlot(market, p.sessions.first().first, 2)
        checkSlot(market, p.sessions.last().last + 1, 0)
    }
    checkSlot(ClockMarket.FUT, 21 * 60 + 10, 2)
    println("RESULT pass=$pass fail=$fail")
    ProbeGate.exit(fail)
}
