package com.ceres.ui.data

import com.ceres.data.BoardKind
import com.ceres.data.Quote
import com.ceres.data.boards.HeatSnapshotStore
import com.ceres.ui.screen.HeatGroup


object HeatSnapshot {

    fun save(kind: BoardKind, day: String, atMillis: Long, dataMillis: Long?, groups: List<HeatGroup>) {
        HeatSnapshotStore.save(
            kind.name, day, atMillis, dataMillis,
            groups.map { g ->
                HeatSnapshotStore.HeatSnapGroup(
                    code = g.code, name = g.name, pct = g.pct, degraded = g.degraded,
                    stocks = g.stocks.map { q ->
                        HeatSnapshotStore.HeatSnapStock(
                            secid = q.secid, code = q.code, name = q.name,
                            price = q.price, prevClose = q.prevClose,
                            amount = q.amount, marketCap = q.marketCap,
                            quoteAt = q.quoteAt, stale = q.stale,
                        )
                    },
                )
            },
        )
    }

    /** 读回当天的快照（跨日 / 格式不符 → null）。 */
    fun load(kind: BoardKind, day: String): Snapshot? {
        val s = HeatSnapshotStore.load(kind.name, day) ?: return null
        val groups = s.groups.map { g ->
            HeatGroup(
                code = g.code, name = g.name, pct = g.pct,
                stocks = g.stocks.map { q ->
                    Quote(
                        secid = q.secid, code = q.code, name = q.name,
                        price = q.price, prevClose = q.prevClose,
                        // 磁盘快照里的行沿用写入时记下的 `stale`（行情源自己在写字时判的陈旧）：
                        // 能不能把这份快照交出去由 `HeatBook.reuse()` 的时段判据决定（非交易须晚于最近收盘、
                        // 盘中须 60 秒内），并且页面一定会印出「数据 HH:mm」；这里不额外改写 stale
                        // （否则盘中 60 秒内复用的一屏会被错误地按陈旧压暗）。
                        amount = q.amount, marketCap = q.marketCap,
                        quoteAt = q.quoteAt, stale = q.stale,
                    )
                },
                degraded = g.degraded,
            )
        }
        return Snapshot(s.day, s.atMillis, s.dataMillis, groups)
    }

    fun clear() = HeatSnapshotStore.clear()

    data class Snapshot(val day: String, val atMillis: Long, val dataMillis: Long?, val groups: List<HeatGroup>)
}
