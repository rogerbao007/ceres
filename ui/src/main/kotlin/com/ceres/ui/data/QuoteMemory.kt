package com.ceres.ui.data

import com.ceres.data.Quote


class QuoteMemory {
    private val last = HashMap<String, Quote>()

    fun merge(list: List<Quote>): List<Quote> = list.map { q ->
        val prev = last[q.secid]
        val merged = if (prev == null) q else fill(q, prev)
        last[q.secid] = merged
        merged
    }

    fun clear() = last.clear()

    private fun fill(q: Quote, prev: Quote): Quote {
        // 换日（或首次拿到本次交易的昨收）就作废旧值
        if (prev.prevClose > 0 && q.prevClose > 0 && kotlin.math.abs(prev.prevClose - q.prevClose) > 1e-6) return q
        val amount = if (q.amount > 0) q.amount else prev.amount
        val volume = if (q.volume > 0) q.volume else prev.volume
        val turnover = if (q.turnover > 0) q.turnover else prev.turnover
        if (amount == q.amount && volume == q.volume && turnover == q.turnover) return q
        return q.copy(amount = amount, volume = volume, turnover = turnover)
    }
}


object QuoteBook {
    private val memory = QuoteMemory()

    fun merge(list: List<Quote>): List<Quote> = memory.merge(list)

    fun clear() = memory.clear()
}
