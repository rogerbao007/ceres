package com.ceres.data.perf

import com.ceres.data.Bar
import com.ceres.data.Quote
import com.ceres.data.audit.PriceAudit
import com.ceres.data.clock.MarketClock
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger


object AuditRunner {

    /** 延迟多久跑：首屏 60 帧 ≈ 1s，给 1.5s 保证它绝不与首屏抢 CPU。 */
    const val DELAY_MS = 1_500L

    /** 单日上限：自选 20 只 + 榜单若干，40 足够，再多就是白烧 CPU。 */
    const val MAX_PER_DAY = 40

    /** 本地库末根与行情昨收的容忍度（%）。0.5% 与 `PriceAudit.TOLERANCE_PCT` 同一口径。 */
    const val TOLERANCE_PCT = PriceAudit.TOLERANCE_PCT

    private val done = ConcurrentHashMap<String, Long>()      // "secid@day" → 跑过的时刻
    private val lastLine = ConcurrentHashMap<String, String>() // secid → 最近一行结论
    private val runs = AtomicInteger()
    private val skips = AtomicInteger()
    private val mismatches = AtomicInteger()

    @Volatile
    private var dir: File? = null

    fun bindDir(base: File?) {
        dir = base?.let { File(it, "audit") }
    }

    /** 首屏/轮询调用它：只排队，不同步做任何事。 */
    fun onQuotes(quotes: List<Quote>, localBars: (String) -> List<Bar>, scope: CoroutineScope) {
        if (quotes.isEmpty()) return
        val day = runCatching { MarketClock.sessionTradingDate() }.getOrDefault("")
        val todo = quotes.filter { q -> q.secid.isNotEmpty() && done["${q.secid}@$day"] == null }
            .take(8) // 一次最多排 8 只，避免轮询高峰期堆任务
        if (todo.isEmpty()) {
            skips.incrementAndGet()
            return
        }
        scope.launch {
            delay(DELAY_MS)
            for (q in todo) {
                val key = "${q.secid}@$day"
                if (done.putIfAbsent(key, System.currentTimeMillis()) != null) continue
                if (runs.get() >= MAX_PER_DAY) break
                runCatching { auditOne(q, day, localBars) }
            }
        }
    }

    /** 真正的比对：本地库末根收盘 vs 这次行情的昨收（同一交易日才有意义）。 */
    fun auditOne(q: Quote, day: String, localBars: (String) -> List<Bar>): String {
        runs.incrementAndGet()
        val bars = runCatching { localBars(q.secid) }.getOrDefault(emptyList())
        val last = bars.lastOrNull()
        val line = if (last == null || last.close <= 0.0 || q.prevClose <= 0.0) {
            "SKIP ${q.secid}（本地库无日K 或行情无昨收，无法校核）"
        } else {
            val a = PriceAudit.Sample("localdb", last.close, last.date, "本地库日K末根")
            val b = PriceAudit.Sample("quote", q.prevClose, day, "行情昨收")
            val diff = kotlin.math.abs(a.close - b.close) / maxOf(a.close, b.close) * 100.0
            if (diff > TOLERANCE_PCT) {
                mismatches.incrementAndGet()
                PriceAudit.report(q.secid, listOf(a, b))
                "DIFF ${q.secid} ${last.date} localdb=${fmt(a.close)} vs 昨收=${fmt(b.close)} 差 ${fmt(diff)}%"
            } else {
                "OK   ${q.secid} ${last.date} localdb=${fmt(a.close)} vs 昨收=${fmt(b.close)} 差 ${fmt(diff)}%"
            }
        }
        lastLine[q.secid] = line
        append(line, day)
        return line
    }

    private fun append(line: String, day: String) {
        val d = dir ?: return
        runCatching {
            if (!d.isDirectory) d.mkdirs()
            File(d, "audit-${day.ifEmpty { "unknown" }}.txt").appendText(line + "\n")
        }
    }

    /** 设置页/探针的只读查询。 */
    fun report(): String = buildString {
        append("校核（后台）：已跑 ${runs.get()} 次 · 跳过 ${skips.get()} 次 · 不一致 ${mismatches.get()} 条")
        append("（每票每交易日一次，延迟 ${DELAY_MS}ms 起跑，os-prefetch 池）")
        val lines = lastLine.entries.sortedBy { it.key }.take(20)
        if (lines.isNotEmpty()) {
            append('\n')
            lines.forEach { append(it.value).append('\n') }
        }
    }

    fun reportFor(secid: String): String = lastLine[secid] ?: "（这只票今天还没校核）"

    fun runs(): Int = runs.get()

    fun reset() {
        done.clear()
        lastLine.clear()
        runs.set(0)
        skips.set(0)
        mismatches.set(0)
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
