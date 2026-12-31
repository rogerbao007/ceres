package com.ceres.data.local

import com.ceres.data.TrendPoint
import com.ceres.data.clock.MarketClock


object TrendsCompleteness {

    /** 时刻宽容度（分钟）：源的时间戳只到分钟、落盘/解码还有几百毫秒延迟。 */
    const val FUTURE_TOLERANCE_MIN: Int = 2

    /** `"09:31"` / `"0931"` / `"093100"` → 分钟数；解析不出给 -1。 */
    fun minuteOfDay(t: String): Int {
        val digits = t.filter { it.isDigit() }
        if (digits.length < 4) return -1
        val h = digits.substring(0, 2).toIntOrNull() ?: return -1
        val m = digits.substring(2, 4).toIntOrNull() ?: return -1
        if (h !in 0..23 || m !in 0..59) return -1
        return h * 60 + m
    }

    /**
     * 该时段下分时"应该画到的最后一分钟"；`null` = 不设要求（正处在某一节里，或非交易日）。
     *
     * 从 [sessions] 推导而不是查 [MarketClock.Session]：那个枚举是 A 股口径（CLOSED/LUNCH_BREAK
     * 的时刻都按 A 股写死），港美用它会把"16:00 收"判成"15:00 收"。
     */
    fun requiredLastMinute(sessions: List<IntRange>, nowMinutes: Int?): Int? {
        val now = nowMinutes ?: return null
        if (sessions.isEmpty()) return null
        // 在某一节里：不设要求。
        if (sessions.any { now in it }) return null
        // 空档里 / 收盘后 / 开盘前：要求画到"已经结束的最后一节"的收盘那一分钟。
        // `sessions` 是**半开区间**（`start until end`，见 `MarketClock.MarketProfile` 的注释：
        // A 股实为 `570..689` / `780..899`，11:30 与 15:00 本身不在区间里）。
        // 而分时的末点恰恰就是 11:30 / 15:00 那一笔，所以要求值必须是 `last + 1`——
        // 写成 `last` 会让"画到 11:30 的完整数据"被判不完整，判据反过来冤枉好人。
        val ended = sessions.lastOrNull { now > it.last } ?: return null
        return ended.last + 1
    }

    /**
     * 盘上那份数据现在算不算可用。
     *
     * - 末点解析不出 ⇒ `false`（宁可回一次网络，也不拿看不出来的数据充数）；
     * - 末点晚于此刻 ⇒ `false`（它只能是上一场，见类注释判据二；**只在今天已开盘过时**才判，
     *   见 [maxAllowedLastMinute]）；
     * - 否则按判据一比对"应该画到的时刻"。
     */
    fun isComplete(
        lastTime: String,
        sessions: List<IntRange>,
        nowMinutes: Int?,
        /** 这份数据**应当**属于哪个交易日（`yyyy-MM-dd`）；调用方给 `MarketClock.sessionTradingDay()`。 */
        expectedDay: String? = null,
        /** 这份数据**自称**属于哪个交易日（`TrendPoint.day`）；老缓存为空。 */
        dataDay: String? = null,
    ): Boolean {
        val last = minuteOfDay(lastTime)
        if (last < 0) return false
        val now = nowMinutes ?: return true
        val cap = maxAllowedLastMinute(sessions, now)
        if (cap == null) {
            // 今天还没开盘（盘前/非交易日）：只接受"**上一交易日**那一段"。
            //
            // 光靠时刻不够 —— 08:00 打开一份"昨天收盘整段却标着今天日期"的缓存，末点 15:00
            // 在任何时刻上都合法，于是被无条件放行；1.9.29 那个「把昨天的曲线画成今天」的 bug
            // 只是换了个窗口复发（criterion-same 审计 2026-12-10 第一条，反例成立）。
            // 有日期就比日期（`expectedDay` 在盘前恰好就是上一交易日，见 `sessionTradingDay`），
            // 只有老缓存没有日期时才退回"时刻不设上限"。
            if (!dataDay.isNullOrBlank() && !expectedDay.isNullOrBlank()) return dataDay == expectedDay
            return true
        }
        if (last > cap + FUTURE_TOLERANCE_MIN) return false
        val need = requiredLastMinute(sessions, now) ?: return true
        return last >= need
    }


    fun maxAllowedLastMinute(sessions: List<IntRange>, nowMinutes: Int): Int? {
        val firstOpen = sessions.minOfOrNull { it.first } ?: return null
        // 今天还没开盘：不存在"今天的末点"这个概念，时刻比较失去意义。
        if (nowMinutes < firstOpen) return null
        return nowMinutes
    }

    // ── 网络腿闸门（2026-12-31）：与上面的盘上判据同一个入口/同一套常量 ──────────────────
    // 背景：TDX 分时不带日期、同花顺主腿不填 day、东财 trends2 的 d==1 丢日期、腾讯 parseMinute 不读 date，
    // 且 run() 没传 validate、Cache.store 按 keyDate 入库 → 昨日 240 点会被当今日分时显示。
    // 本闸门是 [isComplete] 的"网络腿入口"版：只看 末点/点数/日期 三条不变量，不依赖源是否给 day。
    //  - 点数闸只数**时段内**的点（THS 保留 09:15–09:25 集合竞价点，不能算进槽数）；
    //  - 末点不许晚于当前 +FUTURE_TOLERANCE_MIN；落后 >STALE_TOLERANCE_MIN 判拒（停牌 ≤2 点例外）；
    //  - 有 day 的首点必须等于该场交易日（盘前/竞价按上一交易日；竞价数据 day=today 例外放行）；
    //  - 多日（days>1）不处理；空表不处理（空由调用方 emptyIsFailure 管）。

    /** 落后宽容度（分钟）：盘中 10:11 的源如果只画到 09:50 就是旧场次。 */
    const val STALE_TOLERANCE_MIN: Int = 15

    /**
     * 纯函数：返回 null = 通过，否则拒因。
     *
     * @param sessions    当日有效时段（半开区间：`570..689` 表示 09:30..11:29，收盘分钟是 `last+1`）
     * @param nowMinutes  有效「当前」分钟（收盘后传收盘分钟；盘前/非交易日传 null 不查末点）
     * @param expectedDay 该场交易日（`MarketClock.sessionTradingKey`：盘前=上一交易日）
     * @param today       市场当地今天（竞价例外用）
     * @param phase       当前市场阶段
     */
    fun violation(
        points: List<TrendPoint>,
        sessions: List<IntRange>,
        nowMinutes: Int?,
        expectedDay: String?,
        today: String,
        phase: MarketClock.MarketPhase,
        days: Int,
    ): String? {
        if (days != 1) return null
        if (points.isEmpty() || sessions.isEmpty()) return null
        val mins = points.map { minuteOfDay(it.time.substringAfterLast(' ')) }
        if (mins.any { it < 0 }) return "时刻不可解析"

        val inSessionCount = mins.count { m -> sessions.any { m in it.first..(it.last + 1) } }
        val lastMin = mins.max()
        val firstMin = mins.min()

        val firstDay = points.firstOrNull { it.day.isNotBlank() }?.day
        if (firstDay != null && expectedDay != null && firstDay != expectedDay) {
            val auctionOk = (phase == MarketClock.MarketPhase.PRE_OPEN ||
                phase == MarketClock.MarketPhase.CALL_AUCTION ||
                phase == MarketClock.MarketPhase.AUCTION_GAP) &&
                firstDay == today && lastMin <= sessions.first().first
            if (!auctionOk) return "日期不符（$firstDay ≠ $expectedDay）"
        }

        if (nowMinutes != null) {
            if (lastMin > nowMinutes + FUTURE_TOLERANCE_MIN) {
                return "末点 ${hhmm(lastMin)} 晚于当前 ${hhmm(nowMinutes)}"
            }
            val slots = elapsedSlots(sessions, nowMinutes)
            if (inSessionCount > slots + 2) return "点数超槽（$inSessionCount > $slots+2）"
            val expectedLast = minOf(nowMinutes, lastTouchedSessionEnd(sessions, nowMinutes))
            if (expectedLast - lastMin > STALE_TOLERANCE_MIN && inSessionCount > 2) {
                return "末点落后 ${expectedLast - lastMin} 分（${hhmm(lastMin)} < ${hhmm(expectedLast)}）"
            }
        } else if (phase == MarketClock.MarketPhase.PRE_OPEN && firstDay == today && lastMin > firstMin) {
            // 盘前：数据若自称今天，只允许 ≤ 开盘分钟的竞价点（上一交易日整段应有 day=上一交易日）
            if (firstMin >= sessions.first().first || lastMin > sessions.first().first) return "盘前数据越过开盘"
        }
        return null
    }

    /** data 层包装：用市场时钟取 sessions / phase / expectedDay（A 股分时走 CN）。 */
    fun checkTrends(
        points: List<TrendPoint>,
        market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
        days: Int = 1,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        if (days != 1) return null
        if (points.isEmpty()) return null
        val c = MarketClock.at(nowMs, market)
        val ph = MarketClock.phase(c, market)
        val sessions = MarketClock.sessionsOn(c.date, market)
        val expectedDay = MarketClock.sessionTradingKey(c, market)
        val nowMin: Int? = when (ph) {
            MarketClock.MarketPhase.PRE_OPEN, MarketClock.MarketPhase.NON_TRADE_DAY -> null
            MarketClock.MarketPhase.CLOSED, MarketClock.MarketPhase.AFTER_HOURS -> sessions.last().last + 1
            else -> c.minutes
        }
        return violation(points, sessions, nowMin, expectedDay, c.date, ph, days)
    }

    private fun hhmm(min: Int): String = "%02d:%02d".format(min / 60, min % 60)

    /** 已走到的槽数：各时段从 start 到 min(now, end) 的分钟数之和（含端点）。 */
    private fun elapsedSlots(sessions: List<IntRange>, nowMinutes: Int): Int {
        var n = 0
        for (r in sessions) {
            val end = r.last + 1
            if (nowMinutes < r.first) continue
            n += (minOf(nowMinutes, end) - r.first + 1)
        }
        return n
    }

    /** 当前已走到的最后一个时段结束分钟（午休 → 11:30；盘前 → -1）。 */
    private fun lastTouchedSessionEnd(sessions: List<IntRange>, nowMinutes: Int): Int {
        var best = -1
        for (r in sessions) if (nowMinutes >= r.first) best = r.last + 1
        return best
    }
}
