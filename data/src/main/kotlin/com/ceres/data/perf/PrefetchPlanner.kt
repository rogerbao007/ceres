package com.ceres.data.perf

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong


object PrefetchPlanner {

    enum class Kind(val label: String) {
        TRENDS("分时"),
        BARS("日K"),
        DETAIL("详情"),
        QUOTE("快照"),
        VALUATION("估值"),
        NEWS("资讯"),
        FUND("基金"),
    }


    class Task(
        val kind: Kind,
        val secid: String,
        val priority: Int,
        val deadlineMs: Long,
        val block: suspend () -> Unit,
    ) {
        val key: String get() = kind.name + '|' + secid
        val createdAt: Long = System.currentTimeMillis()

        /**
         * 这条任务属于哪个市场（`MarketMode.tag`），由 secid 的市场号推出来。
         *
         * 为什么从 secid 推而不是让调用方传：secid 的市场号是**硬约束**（`WatchlistStorage.normalize`
         * 只认 `116.`/`105.`/`113.`/`1.`/`0.`），已经编码了市场；调用方再传一个 tag 只会多一个
         * "两处不一致"的机会。空 secid（整页级 `QUOTE|`）留给 [focusMarket]。
         */
        val market: String
            get() = when {
                secid.startsWith("116.") -> "hk"
                secid.startsWith("105.") -> "us"
                secid.startsWith("113.") || secid.startsWith("8.") -> "fut"
                secid.startsWith("0.") || secid.startsWith("1.") -> MARKET_CN
                secid.isEmpty() -> focusMarket
                else -> MARKET_CN
            }
    }

    /** A 股的市场 tag（`MarketMode.CN.tag`）；写成常量免得引 `MarketRouter` 造成循环依赖。 */
    const val MARKET_CN = "cn"


    const val START_DELAY_MS = 2_000L


    const val IDLE_MS = 400L

    /** 同时在飞的预取任务数上限（真正的网络并发还受 `NetGate` 预取档 4 个令牌约束）。 */
    const val WORKERS = 4

    /** 队列上限：超过就丢最低优先级的，避免"手滑滑了 500 只票"把内存顶起来。 */
    const val MAX_QUEUE = 256

    private val lock = Any()
    private val queue = PriorityQueue<Task>(compareByDescending<Task> { it.priority }.thenBy { it.createdAt })
    private val queued = HashSet<String>()
    private val inflight = HashSet<String>()

    private val enqueued = AtomicLong()
    private val deduped = AtomicLong()
    private val skipped = AtomicLong()
    /** 被"T2 不进预取"挡掉的条数（见 [t2BlockedCount]）。 */
    private val t2Blocked = AtomicLong()
    private val expired = AtomicLong()
    private val done = AtomicLong()
    private val failed = AtomicLong()
    private val msSum = AtomicLong()
    private val peakQueue = AtomicInteger()

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var loop: Job? = null

    @Volatile
    private var startedAt = 0L

    /** 暂停（RSS 闸门二触发时由 `MemoryBudget.gates` 调）。预取是"锦上添花"，内存紧张时第一个停。 */
    @Volatile
    var paused: Boolean = false
        private set


    @Volatile
    private var idleSince = 0L

    /**
     * 跳过判定：`cache.peek()` 命中就直接不排（不计命中，见类注释）。**按市场分仓**。
     *
     * 为什么必须分仓（2026-11-27 审计）：单槽位时港美仓库一绑就把 CN 的探针覆盖掉（反之亦然），
     * 而两边的 key 空间完全不同（CN 的 `trends:1.600519:1` vs 港美 `trends:116.00700:1`）；
     * 结果是一边的预取**永不去重**（每个页面都把同样的任务再排一遍），却看不出来。
     *
     * 返回值三态：`true` = 已有、别排；`false` = 确认没有、照排；`null` = **这个 kind 的 key
     * 探针算不出来**（批量 key、分页资讯、基金持仓这类）→ 由 [isRecent] 按时间窗兜底去重。
     */
    private val skipProbes = java.util.concurrent.ConcurrentHashMap<String, (String) -> Boolean?>()

    /** 最近入队过的 key（时间窗兜底去重，给"探针答不上来"的 kind 用）。 */
    private val recentAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 同一个 key 在这个窗口内不会重复排（只对"探针答不上来"的 kind 生效）。 */
    const val RECENT_DEDUPE_MS = 120_000L


    @Volatile
    private var focusMarket: String = MARKET_CN

    fun install(scope: CoroutineScope) {
        if (this.scope != null) return
        this.scope = scope
        startedAt = System.currentTimeMillis()
        idleSince = startedAt
        loop = scope.launch {
            delay(START_DELAY_MS)
            while (true) {
                if (paused) {
                    delay(200)
                    continue
                }
                val now = System.currentTimeMillis()
                val idle = now - idleSince >= IDLE_MS
                val t = poll(idle)
                if (t == null) {
                    delay(50)
                    continue
                }
                if (t.deadlineMs > 0 && now > t.deadlineMs) {
                    expired.incrementAndGet()
                    synchronized(lock) { inflight.remove(t.key) }
                    continue
                }
                runTask(t)
            }
        }
    }


    fun ensureStarted() {
        if (scope != null) return
        install(CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("ceres-prefetch")))
    }

    /** 兼容旧调用（单市场时代）：绑到 CN。 */
    fun bindSkipProbe(probe: (String) -> Boolean) {
        bindSkipProbe(MARKET_CN, probe)
    }

    /**
     * 按市场绑定跳过判定（`market` = `MarketMode.tag`："cn"/"hk"/"us"/"fut"）。
     *
     * 返回 `null` 表示"这个 kind 我算不出来" —— 允许，planner 会用 [RECENT_DEDUPE_MS] 兜底，
     * **不要为了好看对算不出来的 key 硬答 `false`**：那等于放弃去重，每进一次页面就白排一遍。
     */
    fun bindSkipProbe(market: String, probe: (String) -> Boolean?) {
        skipProbes[market.lowercase()] = probe
    }


    fun focus(market: String) {
        val tag = market.lowercase()
        if (focusMarket == tag) return
        focusMarket = tag
        synchronized(lock) {
            val it = queue.iterator()
            var dropped = 0
            while (it.hasNext()) {
                val t = it.next()
                if (t.market.isNotEmpty() && t.market != tag) {
                    it.remove()
                    queued.remove(t.key)
                    dropped++
                }
            }
            if (dropped > 0) expired.addAndGet(dropped.toLong())
        }
    }

    /** 探针答不上来的 kind 的时间窗去重：窗口内排过就不再排。 */
    private fun isRecent(key: String): Boolean {
        val at = recentAt[key] ?: return false
        if (System.currentTimeMillis() - at < RECENT_DEDUPE_MS) return true
        recentAt.remove(key)
        return false
    }

    /** UI 侧（`ScrollFreeze`）在滚动开始/结束时调。预取据此决定"要不要让路"。 */
    fun onScroll(scrolling: Boolean) {
        if (!scrolling) idleSince = System.currentTimeMillis()
    }

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
    }

    /** 入队。同 key（kind+secid）只排一次；已在飞/已在队/缓存里已有 → 直接丢。 */
    fun enqueue(kind: Kind, secid: String, priority: Int = 0, deadlineMs: Long = 0L, block: suspend () -> Unit) {

        // `install()` 从未被调用过 → 任务入队却永远不会被执行（见 `ensureStarted` 的 KDoc）。
        ensureStarted()
        val t = Task(kind, secid, priority, deadlineMs, block)
        // 三态跳过判定（见 skipProbes 的 KDoc）：true 已有；false 确认没有；null 算不出来 → 时间窗兜底。
        val verdict = runCatching { skipProbes[t.market]?.invoke(t.key) }.getOrNull()
        if (verdict == true || (verdict == null && isRecent(t.key))) {
            skipped.incrementAndGet()
            return
        }
        synchronized(lock) {
            if (t.key in queued || t.key in inflight) {
                deduped.incrementAndGet()
                return
            }
            if (queue.size >= MAX_QUEUE) {
                // 丢最低优先级的（队首是最高优先级，所以要找尾部最小者）
                val lowest = queue.maxByOrNull { -it.priority }
                if (lowest != null && lowest.priority < priority) {
                    queue.remove(lowest)
                    queued.remove(lowest.key)
                } else {
                    deduped.incrementAndGet()
                    return
                }
            }
            queue.add(t)
            queued.add(t.key)
            enqueued.incrementAndGet()
            if (queue.size > peakQueue.get()) peakQueue.set(queue.size)
        }
        // 记住"排过"，给探针答不上来的那份算时间窗（表大小封顶，防止长期跑着涨）。
        if (recentAt.size > 512) recentAt.clear()
        recentAt[t.key] = System.currentTimeMillis()
    }

    private fun poll(idle: Boolean): Task? = synchronized(lock) {

        val t = if (idle) queue.poll() else queue.firstOrNull { it.priority >= 50 }?.also { queue.remove(it) }
        if (t == null) return null
        queued.remove(t.key)
        inflight.add(t.key)
        t
    }

    private fun runTask(t: Task) {
        val sc = scope ?: return
        sc.launch {
            val t0 = System.currentTimeMillis()
            try {
                // 整段声明为"预取档"：NetGate 给预取 4 个令牌，抢不到就是 null，不排队。
                val prev = com.ceres.data.gate.SourceScheduler.enterSoftFail()
                try {
                    com.ceres.data.axdata.NetGate.asTier(com.ceres.data.axdata.NetGate.Tier.PREFETCH) {
                        kotlinx.coroutines.runBlocking { t.block() }
                    }
                } finally {
                    com.ceres.data.gate.SourceScheduler.exitSoftFail(prev)
                }
                done.incrementAndGet()
                msSum.addAndGet(System.currentTimeMillis() - t0)
            } catch (e: Throwable) {
                failed.incrementAndGet()
                runCatching {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "prefetch",
                        t.kind.label + ' ' + t.secid + " 失败：" + (e.message ?: e.javaClass.simpleName),
                    )
                }
            } finally {
                synchronized(lock) { inflight.remove(t.key) }
            }
        }
    }

    /** 队列深度（设置页诊断行要显示"N"）。 */
    fun queueDepth(): Int = synchronized(lock) { queue.size }

    fun inflightCount(): Int = synchronized(lock) { inflight.size }

    fun completed(): Long = done.get()

    /** 入队总数（含去重前的候选）。诊断行要有它：只有"跳过/完成/失败"三个 0 时，
     *  分不清是"没喂任务"还是"全被缓存挡了"（2026-11-24 真机诊断就是这个形态）。 */
    fun enqueuedCount(): Long = enqueued.get()

    fun skippedCount(): Long = skipped.get()

    /** 同 key 已在队/在飞而被丢掉的次数（去重生效的证据，与"缓存已有"的 skipped 分开数）。 */
    fun dedupedCount(): Long = deduped.get()

    /** 因切市场 / 超过 deadline 被丢掉的次数（切市场清理的判据）。 */
    fun expiredCount(): Long = expired.get()


    fun t2BlockedCount(): Long = t2Blocked.get()

    fun noteT2Blocked() {
        t2Blocked.incrementAndGet()
    }

    fun failedCount(): Long = failed.get()

    /** 跳过/失败/入队三个数一起取，避免三次读之间被并发改写导致账不平。 */
    fun ledger(): LongArray =
        longArrayOf(enqueued.get(), skipped.get(), done.get(), failed.get(), t2Blocked.get())

    fun failures(): Long = failed.get()

    fun reset() {
        synchronized(lock) {
            queue.clear()
            queued.clear()
            inflight.clear()
        }
        enqueued.set(0)
        deduped.set(0)
        skipped.set(0)
        t2Blocked.set(0)
        expired.set(0)
        done.set(0)
        failed.set(0)
        msSum.set(0)
        peakQueue.set(0)
    }

    /** 一行账：`预取 运行中 · 队列 12（峰值 40）· 在飞 2/4 · 完成 34 失败 1 · 跳过 8（缓存已有）· 去重 5 · 均 210ms`。 */
    fun state(): String {
        val avg = if (done.get() == 0L) 0L else msSum.get() / done.get()
        val head = if (paused) "暂停" else if (scope == null) "未启动" else "运行中"
        return "预取 $head · 入队 ${enqueued.get()} · 跳过 ${skipped.get()} · 队列 ${queueDepth()}（峰值 ${peakQueue.get()}）· 在飞 ${inflightCount()}/$WORKERS" +
            " · 完成 ${done.get()} 失败 ${failed.get()} · 跳过 ${skipped.get()}（缓存已有）· 去重 ${deduped.get()}" +
            " · 过期 ${expired.get()} · T2挡 ${t2Blocked.get()} · 均 ${avg}ms"
    }
}
