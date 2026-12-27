package com.ceres.data.perf

import com.ceres.data.Quote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap


object QuoteCrosscheck {


    const val TOLERANCE_PCT = 1.0

    /** 两次对拍之间的最小间隔：一整页轮询 1–3 秒一次，但対拍没必要这么勤。 */
    const val INTERVAL_MS = 60_000L

    /** 一次最多对拍几只（腾讯是逐只 HTTP，8 只 ≈ 8 个请求）。 */
    private const val MAX_SECIDS = 8

    /** 同一只票对不上时，多久之内不再重复告警。 */
    private const val WARN_GAP_MS = 300_000L

    /** 对拍前的延迟：让首帧先画完，别和首屏抢带宽。 */
    private const val DELAY_MS = 1_500L

    @Volatile private var lastAt = 0L
    @Volatile private var checks = 0
    @Volatile private var mismatches = 0
    @Volatile private var lastLine: String = "未跑"

    private val warnedAt = ConcurrentHashMap<String, Long>()

    fun checkCount(): Int = checks
    fun mismatchCount(): Int = mismatches
    fun lastLine(): String = lastLine

    fun reset() {
        lastAt = 0L
        checks = 0
        mismatches = 0
        lastLine = "未跑"
        warnedAt.clear()
    }

    /**
     * 纯比对（探针直接调它，不碰网络）。返回不一致的条数。
     *
     * 口径：两只都为 0（停牌/无快照）跳过；用相对偏差 `|a-b| / max(a,b)`，
     * 因为低价股 1% 是 0.01 元、高价股是几块钱，绝对差没有可比性。
     */
    fun compare(a: List<Quote>, b: List<Quote>, label: String = "tdx vs tencent"): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val other = b.associateBy { it.secid }
        var bad = 0
        val lines = ArrayList<String>(4)
        for (q in a) {
            val o = other[q.secid] ?: continue
            if (q.price <= 0.0 || o.price <= 0.0) continue
            checks++
            val base = maxOf(q.price, o.price)
            val pct = kotlin.math.abs(q.price - o.price) / base * 100.0
            if (pct > TOLERANCE_PCT) {
                bad++
                mismatches++
                val now = System.currentTimeMillis()
                val prev = warnedAt[q.secid] ?: 0L
                val msg = "对拍不一致 $label ${q.secid} ${q.name}：" +
                    "${fmt(q.price)} vs ${fmt(o.price)} 差 ${fmt(pct)}%（阈值 ${TOLERANCE_PCT}%）"
                lastLine = msg
                if (now - prev > WARN_GAP_MS) {
                    warnedAt[q.secid] = now
                    com.ceres.data.diag.RuntimeLog.warn("crosscheck", msg)
                }
                if (lines.size < 4) lines.add(msg)
            }
        }
        if (bad == 0 && a.isNotEmpty()) {
            lastLine = "对拍一致（在飞 ${a.size} 只，阈值 ${TOLERANCE_PCT}%）"
        }
        return bad
    }

    /**
     * 机会式对拍：TDX 这轮赢了、且距上次对拍超过 [INTERVAL_MS] 时，后台拉一次腾讯快照比对。
     *
     * `fetch` 由调用方给（通常就是那条 HTTP 行情腿），本对象不认识任何端点 ——
     * 这样闸门/分级/失败冷却全部沿用调用方那条腿的既有轨迹，不额外造一条裸发。
     */
    fun maybeVerify(
        tdxQuotes: List<Quote>,
        scope: CoroutineScope,
        fetch: suspend (List<String>) -> List<Quote>,
    ) {
        if (tdxQuotes.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastAt < INTERVAL_MS) return
        lastAt = now
        val ids = tdxQuotes.filter { it.price > 0.0 && !it.suspended }.take(MAX_SECIDS).map { it.secid }
        if (ids.isEmpty()) return
        scope.launch(Pools.prefetch) {
            delay(DELAY_MS)
            val other = runCatching { fetch(ids) }.getOrDefault(emptyList())
            if (other.isNotEmpty()) compare(tdxQuotes.filter { it.secid in ids }, other)
        }
    }

    private fun fmt(v: Double): String {
        val s = String.format(java.util.Locale.ROOT, "%.3f", v)
        return if (s.endsWith("0")) s.dropLast(1) else s
    }
}
