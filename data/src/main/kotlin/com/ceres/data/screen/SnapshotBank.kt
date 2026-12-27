package com.ceres.data.screen

import com.ceres.data.Quote
import com.ceres.data.clock.MarketClock


object SnapshotBank {


    const val TRADING_TTL_MS = 5 * 60_000L

    @Volatile private var rows: List<Quote>? = null
    @Volatile private var at: Long = 0L
    /** 这份快照所属的「交易日键」：盘中=今天；非交易时段=最近一场收盘的交易日（yyyy-MM-dd）。 */
    @Volatile private var dayKey: String = ""
    /** 财务覆盖口径 `n/m`（Phase 3：部分覆盖要能一路传到界面 note）。 */
    @Volatile private var coverage: String? = null
    /** 本次扫描翻了多少页（水位记录）。 */
    @Volatile private var pages: Int = 0
    @Volatile private var hits: Long = 0
    @Volatile private var misses: Long = 0

    /** 是否交易时段（与 `screenMemoTtl` / `QuantMemo.ttlMs` 同一判据：交易日 09:15–15:05）。 */
    fun isTradingWindow(c: MarketClock.ClockNow): Boolean =
        c.isTradeDay && c.minutes in 9 * 60 + 15..15 * 60 + 5

    /** 「最近一场收盘」的交易日：交易日 15:00 之后算今天，否则退回上一交易日。 */
    fun closeSessionOf(c: MarketClock.ClockNow): String =
        if (c.isTradeDay && c.minutes >= MarketClock.CLOSE) c.date else MarketClock.prevTradeDay(c.date)

    /** 在 [at] 这一刻写下的快照该记在哪个交易日键上（盘中=今天；非交易时段=最近一场收盘）。 */
    fun sessionKeyFor(at: Long): String = runCatching {
        val c = MarketClock.at(at)
        if (isTradingWindow(c)) c.date else closeSessionOf(c)
    }.getOrDefault("")

    /**
     * 过期判定唯一实现。返回 true = 这份快照「未过期」，直接用。
     * 时钟拿不到时返回 false（宁可选"去取"，不许把过期数据当整场有效）。
     */
    fun isFresh(at: Long, sessionKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val c = runCatching { MarketClock.at(nowMs) }.getOrNull() ?: return false
        if (isTradingWindow(c)) return nowMs - at <= TRADING_TTL_MS
        val want = closeSessionOf(c)
        if (sessionKey != want) return false
        val closeAt = runCatching { MarketClock.at(want, MarketClock.CLOSE).epochMillis }.getOrNull() ?: return false
        return at >= closeAt
    }

    /**
     * 一份快照相对"现在"的三种命运（R12 Phase 2）。
     *
     * - [FRESH]：可直接当实时用（盘中 5 分钟内 / 非交易时段的本场收盘快照）；
     * - [USABLE_STALE]：**旧盘可用** —— 仍是 ≤[USABLE_STALE_SESSIONS] 个交易日内的一场收盘/盘中快照。
     *   可以立刻拿它出结论（必须标"旧盘 + 场次 + 落盘时刻 + 后台刷新中"），同时后台刷新；
     * - [DEAD]：太老，宁可等首扫也不许拿它出结论（"把昨天的数当今天的"比"转圈"更坏）。
     */
    enum class Verdict { FRESH, USABLE_STALE, DEAD }


    const val USABLE_STALE_SESSIONS = 2

    /** 当前应当显示的场次键（盘中=今天；非交易时段=最近一场收盘）。 */
    fun sessionKeyNow(nowMs: Long = System.currentTimeMillis()): String = sessionKeyFor(nowMs)

    /**
     * 旧盘可用判据（纯函数，探针直接断言）。
     *
     * 口径：`sessionKey` 必须等于 [sessionKeyNow]，或等于**往前 1~[USABLE_STALE_SESSIONS] 个交易日**的
     * 收盘场次键（交易日按 `MarketClock.prevTradeDay` 推算，周末/节假日自然跳过）。
     * 不看 `at` 的时长（盘中 5 分钟 TTL 只管 FRESH；"旧盘"本来就是"这一场但已经凉了"）。
     */
    fun isUsableStale(at: Long, sessionKey: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (at <= 0L || sessionKey.isBlank()) return false
        if (at > nowMs) return false                       // 时钟回拨/未来时间戳：不认
        val cur = sessionKeyNow(nowMs)
        if (cur.isBlank()) return false
        if (sessionKey == cur) return true
        var d = cur
        repeat(USABLE_STALE_SESSIONS) {
            d = runCatching { MarketClock.prevTradeDay(d) }.getOrNull() ?: return false
            if (sessionKey == d) return true
        }
        return false
    }

    /** 三态判定唯一实现：先问 [isFresh]，再问 [isUsableStale]。 */
    fun verdict(at: Long, sessionKey: String, nowMs: Long = System.currentTimeMillis()): Verdict = when {
        isFresh(at, sessionKey, nowMs) -> Verdict.FRESH
        isUsableStale(at, sessionKey, nowMs) -> Verdict.USABLE_STALE
        else -> Verdict.DEAD
    }

    /**
     * 读内存里的行并给出三态（**不要求 fresh**）：量化页要"先出旧盘、再后台刷新"，
     * 所以不能只留 [peek] 那个"fresh 才算数"的入口。
     */
    fun peekUsable(nowMs: Long = System.currentTimeMillis()): Pair<Snapshot, Verdict>? {
        val r = rows ?: return null
        val v = verdict(at, dayKey, nowMs)
        if (v == Verdict.DEAD) return null
        val c = runCatching { MarketClock.at(nowMs) }.getOrNull()
        return Snapshot(r, at, dayKey, c != null && isTradingWindow(c), coverage, pages) to v
    }

    /** 当前这批行是否可直接复用；不可用则返回 null（调用方去读盘或去取）。 */
    fun peek(): Snapshot? {
        val r = rows ?: return null.also { misses++ }
        val now = System.currentTimeMillis()
        val c = runCatching { MarketClock.at(now) }.getOrNull()
        val trading = c != null && isTradingWindow(c)
        if (c == null || !isFresh(at, dayKey, now)) { misses++; return null }
        hits++
        return Snapshot(r, at, dayKey, trading, coverage, pages)
    }

    /** 写内存（唯一合法写入者：`TdxRepository.quantSnapshot`，行必须带估值/财务）。 */
    fun put(
        list: List<Quote>,
        atMillis: Long = System.currentTimeMillis(),
        sessionKey: String = sessionKeyFor(atMillis),
        coverage: String? = null,
        pages: Int = 0,
    ) {
        if (list.isEmpty()) return
        rows = list
        at = atMillis
        // 覆盖口径随行一起存：界面 note 与探针靠它分清"完整盘"与"部分覆盖"（Phase 3）。
        this.coverage = coverage
        this.pages = pages
        dayKey = sessionKey
    }

    fun reset() { rows = null; at = 0; dayKey = "" }

    /** 诊断用：命中/未命中 + 当前这批的规模与时刻。 */
    fun state(): String {
        val r = rows
        if (r == null) return "快照库：空（命中 $hits / 未命中 $misses）"
        val age = (System.currentTimeMillis() - at) / 1000
        return "快照库：${r.size} 只 · ${age}s 前 · 交易日 $dayKey（命中 $hits / 未命中 $misses）"
    }

    data class Snapshot(
        val rows: List<Quote>,
        val at: Long,
        val dayKey: String,
        val trading: Boolean,
        /** 财务覆盖口径 `n/m`（null = 老盘/未知）。 */
        val coverage: String? = null,
        /** 本次翻页数（0 = 命中缓存/未知）。 */
        val pages: Int = 0,
    ) {
        fun label(): String =
            // R9-TZ：原来是 `Calendar.getInstance()`（= 设备时区），GMT 真机上印「03:25」。
            // 快照时刻是**交易所墙上的时间**，只能走 MarketClock 的唯一出口。
            com.ceres.data.clock.MarketClock.hhmmOf(at)
    }
}
