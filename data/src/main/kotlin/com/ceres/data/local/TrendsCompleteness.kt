package com.ceres.data.local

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
}
