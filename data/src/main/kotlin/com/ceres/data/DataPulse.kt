package com.ceres.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit


object DataPulse {

    private val _tick = MutableStateFlow(0L)

    /** UI 侧 `collectAsState()` 它；数值本身没有语义，只用来判"变过没有"。 */
    val tick: StateFlow<Long> = _tick

    private val lastAt = AtomicLong(0L)


    private val pendLock = Any()
    /** 有没有积压（单独的旗标：`pendGlobal` 为 false 且数据集为空也可能是"有积压"）。 */
    private var pendHas = false
    /** 积压里含全局脉冲（对谁都算有关）。一旦为 true，补发时就是全局。 */
    private var pendGlobal = false
    private val pendDatasets = LinkedHashSet<String>()
    private val pendSecids = LinkedHashSet<String>()
    /** 标的集合"不限"：任一次脉冲的 secids 为空集，合并后就必须是空集。 */
    private var pendSecidsOpen = true
    private var pendReason = ""

    /** 补发器：单线程、守护线程，只在有积压时排一次性任务（不轮询、不自旋）。 */
    private val flusher = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "ceres-datapulse-flush").apply { isDaemon = true }
    }

    /** 最小间隔；探针可以调小到 0 来验证"每次都会推"。 */
    @Volatile
    var minGapMs: Long = 400L

    /** 上一次 bump 的时刻与原因（诊断用，进 `cacheStats()` 更好排查）。 */
    @Volatile
    var lastReason: String = ""
        private set

    @Volatile
    var lastBumpAt: Long = 0L
        private set


    @Volatile
    var lastDataset: String? = null
        private set

    @Volatile
    var lastSecids: List<String> = emptyList()
        private set

    /**
     * 本次脉冲涉及的**全部**数据集（`SourceMatrix.Api.name`）。空 = 全局脉冲。
     *
     * 为什么需要复数：一次补取往往同时补齐 `TRENDS` 和 `BARS` 两段（个股页），
     * 只写一个名字会让另一半订阅方永远等不到叫醒；而写成全局又回到"叫醒所有人"。
     * 2026-11-26 之前 `bumpScoped` 只收单个 `dataset`，补取路径只好退化成全局脉冲。
     */
    @Volatile
    var lastDatasets: List<String> = emptyList()
        private set

    fun bumpScoped(dataset: String?, secids: List<String> = emptyList(), reason: String = ""): Boolean =
        publish(if (dataset == null) null else listOf(dataset), secids, reason)

    /** 一次脉冲命中多个数据集（补取路径用）。`datasets` 为空等价于"全部"。 */
    fun bumpScopedMany(datasets: Collection<String>, secids: List<String> = emptyList(), reason: String = ""): Boolean =
        publish(datasets.filter { it.isNotBlank() }.distinct().ifEmpty { null }, secids, reason)

    /** 这次脉冲是否属于我要的数据集。`lastDataset == null`（全局脉冲）对谁都算有关。 */
    fun datasetMatches(dataset: String): Boolean {
        val ds = lastDatasets
        if (ds.isEmpty()) return true
        return ds.any { it == dataset }
    }

    /** 这次脉冲是否与"我要的数据集/标的"有关。`dataset == null` 的脉冲对谁都算有关。 */
    fun relevant(dataset: String, secids: Collection<String> = emptyList()): Boolean {
        val ds = lastDatasets
        if (ds.isEmpty()) return true
        if (ds.none { it == dataset }) return false
        if (lastSecids.isEmpty() || secids.isEmpty()) return true
        return secids.any { it in lastSecids }
    }

    fun bump(reason: String = ""): Boolean = publish(null, emptyList(), reason)

    /**
     * 发布一次脉冲：**作用域必须先写、tick 必须最后自增**。
     *
     * 2026-11-25 探针抓到的真 bug：老写法是 `bump()` 里先 `_tick++`、回到 `bumpScoped` 再赋
     * `lastDataset` —— 订阅方 `tick.first { … }` 在 tick 上恢复时，读到的还是**上一个**作用域
     * （或 `bump()` 清成的 null，而 null 表示"全体失效"，对谁都算有关）。
     * 症状就是"等 BARS 的页面被 QUOTES 的脉冲叫醒"，一次误唤醒 = 一次白重组 + 一次可能出网的取数。
     * 现在把两件事按"先写作用域、后发 tick"的顺序做，订阅方醒来时读到的一定是配对的那一份。
     */
    private fun publish(datasets: List<String>?, secids: List<String>, reason: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = lastAt.get()
        if (now - prev < minGapMs) {
            mergePending(datasets, secids, reason)
            return false
        }
        if (!lastAt.compareAndSet(prev, now)) {
            // 并发里被另一条抢了窗口：同样是"这次没发"，但方向要留下，窗口一到补发。
            mergePending(datasets, secids, reason)
            return false
        }
        lastReason = reason
        lastBumpAt = now
        // 全局脉冲（dataset == null）的作用域就是"全部"：要把上一次的作用域清掉，
        // 否则"清缓存/切市场"这种全体失效会被上一次的 `dataset="QUOTES"` 粘住，别的页面叫不醒。
        lastDatasets = datasets ?: emptyList()
        // 单个名字的老字段继续维护（诊断/日志在用它）；多个数据集时它是**第一个**，
        // 判"这次跟我有关没关"一律走 `lastDatasets`，不要再看这个字段。
        lastDataset = datasets?.firstOrNull()
        lastSecids = if (datasets == null) emptyList() else secids
        _tick.value = _tick.value + 1
        return true
    }

    /**
     * 把"这次没发出去"的方向攒起来，并安排一次补发。
     *
     * 合并规则（漏掉任何一条都会让某个订阅方永远等不到叫醒）：
     *  1. 其中任何一次是全局脉冲（`datasets == null`）→ 整次积压升级为全局（宁可多叫醒，不可漏）；
     *  2. 否则数据集取并集；`secids` **一次为空即整次为空**（空 = 该数据集的所有标的）。
     */
    private fun mergePending(datasets: List<String>?, secids: List<String>, reason: String) {
        synchronized(pendLock) {
            if (!pendHas) {
                pendHas = true
                pendGlobal = false
                pendDatasets.clear()
                pendSecids.clear()
                pendSecidsOpen = true
            }
            if (datasets == null) {
                pendGlobal = true
                pendDatasets.clear()
                pendSecids.clear()
                pendSecidsOpen = true
            } else if (!pendGlobal) {
                pendDatasets.addAll(datasets)
                if (secids.isEmpty()) pendSecidsOpen = false else pendSecids.addAll(secids)
            }
            // 补发时我们自己会在前面加 "merged:"；如果这次补发又被节流（窗口重叠），
            // 那个前缀会被当成新原因再拼一次，账上就出现 "merged:merged:merged:…" 的噪声。
            val raw = reason.removePrefix("merged:")
            pendReason = if (pendReason.isEmpty()) raw else pendReason + "+" + raw
        }
        scheduleFlush()
    }

    /** 窗口剩余时间到了就补发一次（一次性任务）。 */
    private fun scheduleFlush() {
        val gap = minGapMs
        if (gap <= 0L) {
            // 探针把 minGapMs 调成 0 时不存在"窗口"这回事，立刻补发。
            flushPending()
            return
        }
        val due = (lastAt.get() + gap + 1 - System.currentTimeMillis()).coerceAtLeast(1L)
        runCatching { flusher.schedule({ flushPending() }, due, TimeUnit.MILLISECONDS) }
    }

    /** 补发积压（幂等：没有积压就什么都不做）。 */
    private fun flushPending() {
        val ds: List<String>?
        val ids: List<String>
        val reason: String
        synchronized(pendLock) {
            if (!pendHas) return
            ds = if (pendGlobal) null else pendDatasets.toList()
            ids = if (pendSecidsOpen) pendSecids.toList() else emptyList()
            reason = "merged:" + pendReason
            pendHas = false
            pendGlobal = false
            pendDatasets.clear()
            pendSecids.clear()
            pendSecidsOpen = true
            pendReason = ""
        }
        publish(ds, ids, reason)
    }

    /** 探针/预览用：清空计数与节流。 */
    fun resetForTest() {
        lastAt.set(0L)
        lastReason = ""
        lastBumpAt = 0L
        lastDataset = null
        lastDatasets = emptyList()
        lastSecids = emptyList()
        synchronized(pendLock) {
            pendHas = false
            pendGlobal = false
            pendDatasets.clear()
            pendSecids.clear()
            pendSecidsOpen = true
            pendReason = ""
        }
        _tick.value = 0L
    }
}
