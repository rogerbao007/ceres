package com.ceres.data.screen

import com.ceres.data.Quote
import com.ceres.data.ScreenFilter


object LocalScreen {

    /** 返回按"筛选主字段"排好序的命中（`take(limit)` 由调用方做）。 */
    fun filter(source: List<Quote>, f: ScreenFilter): List<Quote> {
        val out = ArrayList<Quote>(source.size)
        for (q in source) {
            if (q.price <= 0.0) continue                       // 停牌/无价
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
