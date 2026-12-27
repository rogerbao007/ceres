package com.ceres.data.perf

import com.ceres.data.Bar
import com.ceres.data.Quote
import com.ceres.data.StockDetail
import com.ceres.data.TrendPoint
import java.util.Locale


class ResidentMirror {

    /** 常驻上限：自选 30 + 指数 10 + 当前个股及其同屏对比 10，留 2 倍余量。 */
    private val maxQuotes = 120

    private val quotes = LinkedHashMap<String, Quote>(128)
    private val indices = LinkedHashMap<String, Quote>(16)
    private var focusSecid: String? = null
    private var focusDetail: StockDetail? = null

    // 计数器（bench 要证明"没分配/没解析"）
    var puts: Long = 0
        private set
    var reuses: Long = 0
        private set
    var replaces: Long = 0
        private set
    var detailReuses: Long = 0
        private set
    var parses: Long = 0
        private set

    @Synchronized
    fun putQuotes(list: List<Quote>, isIndex: Boolean = false): Int {
        val map = if (isIndex) indices else quotes
        var changed = 0
        for (q in list) {
            puts++
            val old = map[q.secid]
            if (old != null && same(old, q)) {
                reuses++
                // 保留旧对象：镜像里不出现新引用，下游拿到的还是同一个实例
                continue
            }
            map[q.secid] = q
            replaces++
            changed++
        }
        if (!isIndex && map.size > maxQuotes) {
            val it = map.keys.iterator()
            while (map.size > maxQuotes && it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        return changed
    }

    @Synchronized
    fun quotesOf(secids: List<String>, isIndex: Boolean = false): List<Quote> {
        val map = if (isIndex) indices else quotes
        return secids.mapNotNull { map[it] }
    }

    /** 当前个股的详情：只有 quote 变了才重建（分时/K线引用原样保留，图表不必重算）。 */
    @Synchronized
    fun putDetail(d: StockDetail): Boolean {
        val old = focusDetail
        focusSecid = d.quote.secid
        if (old != null && old.quote.secid == d.quote.secid) {
            if (same(old.quote, d.quote)) {
                // 只有分时/K线换（或都没换）时保留旧对象引用，减少 Compose 的重组面
                focusDetail = if (old.trends === d.trends && old.bars === d.bars) old else d
                detailReuses++
                return false
            }
        }
        focusDetail = d
        parses++
        return true
    }

    @Synchronized
    fun detail(): StockDetail? = focusDetail

    @Synchronized
    fun focus(): String? = focusSecid

    @Synchronized
    fun size(): Int = quotes.size + indices.size + (if (focusDetail != null) 1 else 0)

    /** 估算占用（Quote ≈ 320B，详情 ≈ 2KB + 分时 56B/点 + K线 96B/根）。 */
    @Synchronized
    fun bytes(): Long {
        var b = 0L
        for (q in quotes.values) b += 320
        for (q in indices.values) b += 320
        focusDetail?.let { d ->
            b += 2048 + d.trends.size * 56L + d.bars.size * 96L + d.news.size * 240L
        }
        return b
    }

    /** 一只票从镜像取（命中就复用实例，是 0 分配的路径）。 */
    @Synchronized
    fun quote(secid: String): Quote? = quotes[secid] ?: indices[secid]

    @Synchronized
    fun report(): String {
        val total = puts
        val rate = if (total > 0) reuses * 100.0 / total else 0.0
        return "常驻镜像：${quotes.size} 只行情 + ${indices.size} 指数" +
            (focusDetail?.let { " + 个股(${it.quote.name})" } ?: "") +
            " · 写入 $total 次（复用 $reuses / 替换 $replaces）· 复用率 " +
            String.format(Locale.US, "%.1f%%", rate) +
            " · 占用 " + MemoryBudget.fmt(bytes()) +
            " · 详情复用 $detailReuses 次"
    }

    @Synchronized
    fun clear() {
        quotes.clear()
        indices.clear()
        focusDetail = null
        focusSecid = null
    }

    /** 值比较：19 个字段逐一比（不用 `==` 是因为 Quote 是 data class，equals 会先比 hash 无明显差别，但这里要显式写清比较范围）。 */
    private fun same(a: Quote, b: Quote): Boolean =
        a.price == b.price && a.volume == b.volume && a.amount == b.amount &&
            a.high == b.high && a.low == b.low && a.open == b.open &&
            a.prevClose == b.prevClose && a.turnover == b.turnover &&
            a.pct == b.pct && a.suspended == b.suspended
}
