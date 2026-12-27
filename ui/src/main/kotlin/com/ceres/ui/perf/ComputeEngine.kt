package com.ceres.ui.perf

import com.ceres.data.Quote
import com.ceres.data.ScreenFilter
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.RecursiveAction


class ComputeEngine(
    /** 并行度默认 = 可用核数（手机上就是大小核总数；实测 8 核设备上 4 线程后收益就很小了）。 */
    val threads: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
) : AutoCloseable {

    private val pool = ForkJoinPool(threads)

    /**
     * 列存快照。所有数组等长，下标 i 表示第 i 行。
     * 单位与 [Quote] 一致：金额元、占比 %、量手。
     */
    class Columns(
        val size: Int,
        val pct: DoubleArray,
        val turnover: DoubleArray,
        val pe: DoubleArray,
        val cap: DoubleArray,
        val amount: DoubleArray,
        val price: DoubleArray,
        val high: DoubleArray,
        val low: DoubleArray,
        val volume: DoubleArray,
        val amplitude: DoubleArray,
    ) {
        companion object {
            /** 从行情列表拍平成列存（这一步是单线程的，成本 O(n)，相对过滤本身可以忽略）。 */
            fun of(quotes: List<Quote>): Columns {
                val n = quotes.size
                val c = Columns(
                    n,
                    DoubleArray(n), DoubleArray(n), DoubleArray(n), DoubleArray(n), DoubleArray(n),
                    DoubleArray(n), DoubleArray(n), DoubleArray(n), DoubleArray(n), DoubleArray(n)
                )
                for (i in 0 until n) {
                    val q = quotes[i]
                    c.pct[i] = q.pct
                    c.turnover[i] = q.turnover
                    c.pe[i] = q.pe
                    c.cap[i] = q.marketCap
                    c.amount[i] = q.amount
                    c.price[i] = q.price
                    c.high[i] = q.high
                    c.low[i] = q.low
                    c.volume[i] = q.volume
                    c.amplitude[i] = q.amplitude
                }
                return c
            }
        }
    }


    fun screen(c: Columns, f: ScreenFilter): IntArray =
        if (c.size < PARALLEL_MIN_ROWS) screenSerial(c, f) else screenParallel(c, f)

    /** 强制并行（大样本时用）。 */
    fun screenParallel(c: Columns, f: ScreenFilter): IntArray {
        if (c.size == 0) return IntArray(0)
        val hit = BooleanArray(c.size)
        val chunk = ((c.size + threads * 4 - 1) / (threads * 4)).coerceAtLeast(256)
        pool.invoke(ScreenTask(c, f, hit, 0, c.size, chunk))
        return collect(hit)
    }

    /** 单线程版本，只用于给加速比做基线（真实现里不要用）。 */
    fun screenSerial(c: Columns, f: ScreenFilter): IntArray {
        val hit = BooleanArray(c.size)
        filterBlock(c, f, hit, 0, c.size)
        return collect(hit)
    }

    /** 指标批量计算：并行算多个序列的简单均线（每条序列一个任务，线程池自己分工）。 */
    fun smaBatch(series: List<DoubleArray>, period: Int): List<DoubleArray> {
        if (period <= 0) return series.map { it.copyOf() }
        val futures = series.map { src -> pool.submit(java.util.concurrent.Callable { sma(src, period) }) }
        return futures.map { it.get() }
    }

    /**
     * "筛选 + 指标"合并：每行先算一条 60 点序列的 SMA（真实场景里是 MA20/MA60），再套 20 个条件。
     * 这才是真正值得并行的工作量——纯比较 5000 行只有 1ms，并行开销反而更大（见 bench 11 的两组数字）。
     */
    fun screenWithIndicator(c: Columns, closes: Array<DoubleArray>, period: Int, f: ScreenFilter): IntArray =
        if (c.size < PARALLEL_MIN_ROWS) screenWithIndicatorSerial(c, closes, period, f)
        else screenWithIndicatorParallel(c, closes, period, f)

    fun screenWithIndicatorParallel(
        c: Columns, closes: Array<DoubleArray>, period: Int, f: ScreenFilter,
    ): IntArray {
        if (c.size == 0) return IntArray(0)
        val hit = BooleanArray(c.size)
        val chunk = ((c.size + threads * 4 - 1) / (threads * 4)).coerceAtLeast(64)
        pool.invoke(indicatorTask(c, closes, period, f, hit, 0, c.size, chunk))
        return collect(hit)
    }

    fun screenWithIndicatorSerial(c: Columns, closes: Array<DoubleArray>, period: Int, f: ScreenFilter): IntArray {
        val hit = BooleanArray(c.size)
        indicatorBlock(c, closes, period, f, hit, 0, c.size)
        return collect(hit)
    }

    fun <T> run(block: () -> T): T = pool.invoke(java.util.concurrent.ForkJoinTask.adapt(block))

    override fun close() = pool.shutdown()

    // ---------------------------------------------------------------- internals

    private fun indicatorTask(
        c: Columns,
        closes: Array<DoubleArray>,
        period: Int,
        f: ScreenFilter,
        hit: BooleanArray,
        from: Int,
        to: Int,
        chunk: Int,
    ): RecursiveAction = object : RecursiveAction() {
        override fun compute() {
            if (to - from <= chunk) {
                indicatorBlock(c, closes, period, f, hit, from, to)
                return
            }
            val mid = (from + to) ushr 1
            invokeAll(
                indicatorTask(c, closes, period, f, hit, from, mid, chunk),
                indicatorTask(c, closes, period, f, hit, mid, to, chunk)
            )
        }
    }

    private class ScreenTask(
        val c: Columns,
        val f: ScreenFilter,
        val hit: BooleanArray,
        val from: Int,
        val to: Int,
        val chunk: Int,
    ) : RecursiveAction() {
        override fun compute() {
            if (to - from <= chunk) {
                filterBlock(c, f, hit, from, to)
                return
            }
            val mid = (from + to) ushr 1
            invokeAll(ScreenTask(c, f, hit, from, mid, chunk), ScreenTask(c, f, hit, mid, to, chunk))
        }
    }

    companion object {

        /**
         * 并行门槛：行数低于此值走串行（实测 5 千行并行反而慢 2–3 倍，5 万行才打平）。
         * 取值 2 万 = 打平点的一半，留出安全余量。
         */
        const val PARALLEL_MIN_ROWS = 20_000

        /**
         * 单块过滤：10 列 × 2 个条件 = 20 个数值比较，全程基本类型、无装箱、无锁。
         * 判定顺序按"选择性高、更容易提前短路"排列（涨跌幅 → 换手 → 成交额 → …）。
         */
        fun filterBlock(c: Columns, f: ScreenFilter, hit: BooleanArray, from: Int, to: Int) {
            for (i in from until to) if (filterOne(c, f, i)) hit[i] = true
        }

        /** 单行 20 个条件。抽出来是为了让"纯筛选"和"筛选+指标"走同一套判定，避免两处逻辑漂移。 */
        fun filterOne(c: Columns, f: ScreenFilter, i: Int): Boolean {
            val loPct = f.minPct ?: Double.NEGATIVE_INFINITY
            val hiPct = f.maxPct ?: Double.POSITIVE_INFINITY
            val pct = c.pct[i]
            if (pct < loPct || pct > hiPct) return false
            val turn = c.turnover[i]
            if (turn < (f.minTurnover ?: Double.NEGATIVE_INFINITY)) return false
            if (turn > (f.maxTurnover ?: Double.POSITIVE_INFINITY)) return false
            val pe = c.pe[i]
            if (pe < (f.minPe ?: Double.NEGATIVE_INFINITY)) return false
            if (pe > (f.maxPe ?: Double.POSITIVE_INFINITY)) return false
            val cap = c.cap[i]
            if (cap < (f.minMarketCap ?: Double.NEGATIVE_INFINITY)) return false
            if (cap > (f.maxMarketCap ?: Double.POSITIVE_INFINITY)) return false
            if (c.amount[i] < (f.minAmount ?: Double.NEGATIVE_INFINITY)) return false
            val price = c.price[i]
            if (!(price > 0.0)) return false
            val high = c.high[i]
            val low = c.low[i]
            if (high < low) return false
            if (low <= 0.0) return false
            if (c.volume[i] <= 0.0) return false
            if (c.amplitude[i] < 0.0) return false
            if (high < price) return false
            if (price < low) return false
            if (turn < 0.0) return false

            if (pe < 0.0 && f.minPe == null) return false
            return true
        }

        fun indicatorBlock(
            c: Columns, closes: Array<DoubleArray>, period: Int, f: ScreenFilter,
            hit: BooleanArray, from: Int, to: Int,
        ) {
            for (i in from until to) {
                if (!filterOne(c, f, i)) continue
                val s = closes[i]
                if (s.size < period) continue
                var sum = 0.0
                for (k in s.size - period until s.size) sum += s[k]
                if (s[s.size - 1] > sum / period) hit[i] = true
            }
        }

        fun collect(hit: BooleanArray): IntArray {
            var n = 0
            for (i in hit.indices) if (hit[i]) n++
            val out = IntArray(n)
            var k = 0
            for (i in hit.indices) if (hit[i]) out[k++] = i
            return out
        }

        private fun sma(src: DoubleArray, period: Int): DoubleArray {
            val out = DoubleArray(src.size)
            var sum = 0.0
            for (i in src.indices) {
                sum += src[i]
                if (i >= period) sum -= src[i - period]
                out[i] = if (i >= period - 1) sum / period else Double.NaN
            }
            return out
        }
    }
}
