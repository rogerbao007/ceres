package com.ceres.data.screen

import com.ceres.data.Quote
import com.ceres.data.ScreenFilter
import com.ceres.data.Tri
import com.ceres.data.clock.MarketClock
import com.ceres.data.status.SecurityKind
import com.ceres.data.status.SecurityStatusStore
import com.ceres.data.status.isResumedQuote


object LocalScreen {

    // 单票判定也会在大批量评分中反复调用；场次只需按分钟换算一次。
    @Volatile private var session: Pair<Long, String>? = null

    fun liveDay(): String {
        val now = System.currentTimeMillis()
        val minute = now / 60_000L
        session?.takeIf { it.first == minute }?.let { return it.second }
        return SnapshotBank.sessionKeyNow(now).also { session = minute to it }
    }

    /** 结果缓存（包括空命中）绑定实际有效状态，不用进程内序号代替跨重启的口径。
     * 旧盘最多回退两场；旧盘所属日后来补到的停牌证据也必须使成品失效。 */
    fun statusKey(): String = buildString {
        var day = liveDay()
        repeat(SnapshotBank.USABLE_STALE_SESSIONS + 1) { i ->
            if (day.isBlank()) return@buildString
            append(day).append(':').append(SecurityStatusStore.fingerprint(day)).append(';')
            if (i < SnapshotBank.USABLE_STALE_SESSIONS) day = MarketClock.prevTradeDay(day)
        }
    }

    /** 实时筛选准入，不等于交易状态认证。旧行情位仅提示报价不可用，不能反证停牌。 */
    fun accepts(q: Quote, suspended: Tri = Tri.ANY, day: String = liveDay()): Boolean {
        if (!q.price.isFinite() || q.price <= 0.0) return false
        val status = SecurityStatusStore.lookup(q.secid, day)
        if (suspended == Tri.YES) return status?.kind == SecurityKind.SUSPENDED
        if (status == null || status.kind == SecurityKind.UNKNOWN) return !q.suspended
        // 复牌公告不是成交；TDX 无报价时间的快照只能参考，不能拿落盘时间补证。
        if (status.kind == SecurityKind.RESUMED) return isResumedQuote(q, day)
        return !status.blocksTrading
    }

    /** 返回按"筛选主字段"排好序的命中（`take(limit)` 由调用方做）。 */
    fun filter(source: List<Quote>, f: ScreenFilter, day: String = liveDay()): List<Quote> {
        val out = ArrayList<Quote>(source.size)
        for (q in source) {
            if (!accepts(q, f.suspended, day)) continue
            if (f.minPct != null && q.pct < f.minPct) continue
            if (f.maxPct != null && q.pct > f.maxPct) continue
            if (f.minTurnover != null && q.turnover < f.minTurnover) continue
            if (f.maxTurnover != null && q.turnover > f.maxTurnover) continue
            // pe<=0 = 亏损，按"不满足下限"处理（不是"没数据"，不许当 0 参与排序）
            if (f.minPe != null && (q.pe <= 0.0 || q.pe < f.minPe)) continue
            if (f.maxPe != null && (q.pe <= 0.0 || q.pe > f.maxPe)) continue
            if (f.minMarketCap != null && q.marketCap < f.minMarketCap) continue
            if (f.maxMarketCap != null && q.marketCap > f.maxMarketCap) continue
            if (f.minAmount != null && q.amount < f.minAmount) continue
            out.add(q)
        }
        // 排序必须跟着**筛选主字段**走，不能一律按成交额：`take(limit)` 发生在这一层，
        // 若先取"成交额最大的 N 只"再让 UI 按 PE 排，"PE 最低的 60 只"就变成了
        // "成交额最大的 60 只里 PE 达标的几只"（2026-11-23 实测低估值蓝筹 23 只全来自高成交股）。
        return when {
            f.minPe != null || f.maxPe != null -> out.sortedWith(compareBy({ it.pe <= 0.0 }, { it.pe }))
            f.maxPct != null && f.maxPct <= 0.0 -> out.sortedBy { it.pct }        // 超跌：越跌越前
            f.minPct != null && f.minPct >= 0.0 -> out.sortedByDescending { it.pct }
            f.maxTurnover != null && f.minTurnover == null -> out.sortedByDescending { it.turnover }
            f.minTurnover != null -> out.sortedByDescending { it.turnover }
            f.maxMarketCap != null && f.minMarketCap == null -> out.sortedBy { it.marketCap }
            f.minMarketCap != null -> out.sortedByDescending { it.marketCap }
            f.minAmount != null -> out.sortedByDescending { it.amount }
            else -> out.sortedByDescending { it.amount }
        }
    }
}
