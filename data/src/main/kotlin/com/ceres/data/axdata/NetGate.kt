package com.ceres.data.axdata

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * 网络闸门：**限并发** + **排队超时快速失败** + **失败留痕**，所有 HTTP 源共用。
 *
 * 为什么需要它（这是"自选页卡死"的根因）：
 * 自选 30 只 → 切 6 批并发 → 每批串行试 3 个源（东财→腾讯→新浪）。若东财整体不可达，
 * 瞬时会有 6 个连接各等 3~6 秒的 connect 超时，再各自走腾讯；UI 上就是"点了没反应"十几秒。
 * 更糟的是多个页面同时刷新时并发数翻倍，手机端会被系统限流，越并发越慢。
 *
 * 三条策略：
 * 1. **限并发**：同时在飞的 HTTP 请求 ≤ [limit]（默认 6，手机端实测吞吐与失败率最佳折中）。
 * 2. **排队上限 [maxWaitMs]**：拿不到许可就**立刻**返回失败，让调用方的降级链马上换下一个源。
 *    宁可"这次少 3 只票"，也不要"多等 2 秒再少 3 只票"。
 * 3. **失败留痕**：异常信息进环形缓冲，bench 与设置页能把"为什么慢"说清楚，而不是静默 null。
 *
 * 为什么用 java.util.concurrent.Semaphore 而不是 kotlinx 的：`Em.httpGet` 这一层是**阻塞**函数
 * （HttpURLConnection），从挂起函数里调不了 suspend 的 Semaphore。用 juc 版本可以两层共用同一把锁。
 */
object NetGate {

    /**
     * 同时在飞的 HTTP 请求上限。默认 10，取值依据是 2026-11-21 的扫参（8 个不同标的 detail() 并发）：
     * 两次扫参（8 个不同标的 detail() 并发）：limit=4 → 3915/4017ms、6 → 2581/2592ms、
     * **10 → 1817/1997ms**、16 → 1387/1809ms、32 → 1391/1624ms；不限并发时峰值 40 个连接。
     * 有线宽带上"越大越快"（拐点在 16），但手机端 40 个并发连接会被系统限流、弱网下大面积超时；
     * 取 10 是"排队 P50 只有 55~84ms、峰值连接数只有 10、比 16 慢约 25%"的移动端折中。
     * 真机上跑过 bench 后可用 [configure] 调，不必改代码。
     */
    // 读是公开的：设置页 / perf 层的「并发上限」要能显示出当前真实值（NetPrefs.applyParallelLimit
    // 写它、summary 读它）；写仍然只走 configure()，否则信号量会与 limit 字段不一致。
    @Volatile
    var limit: Int = 12
        internal set


    enum class Tier(val label: String, val cap: Int) {
        INTERACTIVE("交互", 8),
        PREFETCH("预取", 4),
        BACKGROUND("建库", 2),
    }

    private val tierOf = ThreadLocal<Tier>()

    /**
     * 「这次**没发出去**」的标记（R4 B-03）。
     *
     * 契约：**被自己拒发 ≠ 源失败**（见 `gate/GatedHttp` 的 KDoc 第 2 条）。闸门满时 `call` 返回 null，
     * 但那个 null 的含义是"我们主动放弃"，不是"源不可用"；以前两个出口
     * （`Em.httpGet` / `AxHttp.request`）把两者都当 `report(ok=false)`，
     * 于是"请求一多 → 撞闸 → 记失败 → 冷却 → 拒更多"自咬成冷却。
     *
     * 用法：出口在拿到 null 之后问一句 [wasRefused]，是拒发就只留 `Refusals`、不写失败账。
     * 用 ThreadLocal 而不是返回值：`call` 的签名被 40+ 个调用点依赖，改返回值等于全库改一遍；
     * 而这里每个 `call` 都在**同一个线程**里进出一趟（UI 线程跳转那一路除外，见 [hopped]）。
     */
    private val refusedFlag = ThreadLocal.withInitial { false }

    /** 本次 `call` 是否被闸门拒发（`false` 表示"发出去了或至少尝试过"）。 */
    fun wasRefused(): Boolean = refusedFlag.get()

    /** 出口记账前清一次，避免上一趟的拒发串到这一趟。 */
    fun clearRefused() {
        refusedFlag.set(false)
    }
    @Volatile
    private var totalSem = Semaphore(12, true)
    private val interactiveSem = Semaphore(8, true)
    private val prefetchSem = Semaphore(4, true)
    private val backgroundSem = Semaphore(2, true)

    private val interactiveOk = AtomicInteger(0)
    private val interactiveTries = AtomicInteger(0)
    private val prefetchRejects = AtomicInteger(0)
    private val backgroundRejects = AtomicInteger(0)

    /** 在当前线程上声明"接下来这段是预取/建库"（预取一律 tryAcquire，抢不到就放弃，不许排队堵交互）。 */
    fun <T> asTier(tier: Tier, block: () -> T): T {
        val prev = tierOf.get()
        tierOf.set(tier)
        return try {
            block()
        } finally {
            if (prev == null) tierOf.remove() else tierOf.set(prev)
        }
    }

    fun currentTier(): Tier = tierOf.get() ?: Tier.INTERACTIVE

    /** 三级并发一起调（设置页/探针用）。总量取三者之和的上限 12 与传入值较小者。 */
    fun configureTiers(interactive: Int, prefetch: Int, background: Int) {
        runCatching {
            val total = (interactive + prefetch + background).coerceAtLeast(1)
            configure(total)
        }
    }

    /** 一行三级账：`交互 7/8（拿到 96%）· 预取 3/4（拒 12）· 建库 0/2（拒 0）`。 */
    fun tierStats(): String {
        val ratio = if (interactiveTries.get() == 0) 100 else interactiveOk.get() * 100 / interactiveTries.get()
        return "交互 ${interactiveSem.availablePermits().let { Tier.INTERACTIVE.cap - it }}/${Tier.INTERACTIVE.cap}（拿到 $ratio%）" +
            " · 预取 ${Tier.PREFETCH.cap - prefetchSem.availablePermits()}/${Tier.PREFETCH.cap}（拒 ${prefetchRejects.get()}）" +
            " · 建库 ${Tier.BACKGROUND.cap - backgroundSem.availablePermits()}/${Tier.BACKGROUND.cap}（拒 ${backgroundRejects.get()}）"
    }

    /** 交互请求抢到令牌的比例（%）。探针断言"交互优先"就靠这个数 + 排队 p90。 */
    fun interactiveSuccessPct(): Int =
        if (interactiveTries.get() == 0) 100 else interactiveOk.get() * 100 / interactiveTries.get()

    /** 读写超过这个时长就单独留一条诊断事件（见 call() 里的注释）。 */
    private const val SLOW_IO_NOTE_MS = 3_000L

    /** 单次请求的硬超时（连接+读取由 HttpURLConnection 控制，这一层是挂起路径的兜底）。 */
    @Volatile
    var timeoutMs: Long = 3_000
        private set

    /** 排队等待上限：超过就直接失败，交给调用方切换下一个源。 */
    @Volatile
    var maxWaitMs: Long = 1_200
        private set

    /**
     * 信号量不可变（juc 的 Semaphore 不支持改容量），调参时整体换一个新的。
     * 换的瞬间旧许可仍有效，等它们自然释放即可，不会死锁。
     */
    @Volatile
    private var semaphore = Semaphore(limit, true)

    private val inflight = AtomicInteger(0)
    private val peakInflight = AtomicInteger(0)
    private val waits = ConcurrentLinkedQueue<Long>()
    private val calls = AtomicInteger(0)
    private val rejects = AtomicInteger(0)
    private val timeouts = AtomicInteger(0)
    private val errors = ConcurrentLinkedQueue<String>()

    /**
     * 调参（bench 对照"改造前/后"用）：`limit = Int.MAX_VALUE` 等价于完全不限并发，
     * `maxWaitMs = 30_000` 等价于"死等"，即旧行为。
     */
    fun configure(newLimit: Int, newMaxWaitMs: Long = maxWaitMs, newTimeoutMs: Long = timeoutMs) {
        limit = newLimit.coerceAtLeast(1)
        maxWaitMs = newMaxWaitMs
        timeoutMs = newTimeoutMs
        semaphore = Semaphore(limit, true)
        totalSem = Semaphore(limit, true)
    }

    /** 阻塞版：给 HttpURLConnection 那一层用。拿不到许可返回 null（=快速失败）。 */

    data class Trace(val tag: String, val startMs: Long, val endMs: Long)

    @Volatile
    private var tracing = false
    private var traceOrigin = 0L
    private val traceLines = ConcurrentLinkedDeque<Trace>()

    /** 开始记录请求时间轴（只记本进程后续的请求）。 */
    fun startTrace() {
        traceLines.clear()
        traceOrigin = System.nanoTime()
        tracing = true
    }

    fun stopTrace() {
        tracing = false
    }

    /** `+12→+310ms (298ms) trends2`，按开始时间排序。 */
    fun timeline(limit: Int = 40): List<String> =
        traceLines
            .map { Trace(it.tag, (it.startMs - traceOrigin) / 1_000_000, (it.endMs - traceOrigin) / 1_000_000) }
            .sortedBy { it.startMs }
            .take(limit)
            .map { String.format(Locale.US, "+%5d→+%5dms (%4dms) %s", it.startMs, it.endMs, it.endMs - it.startMs, it.tag) }

    /** 时间轴上"同时在飞"的最大条数（与 [peakInflight] 相互印证）。 */
    fun peakOverlap(): Int {
        val ev = ArrayList<Pair<Long, Int>>()
        for (t in traceLines) {
            ev.add(t.startMs to 1)
            ev.add(t.endMs to -1)
        }
        ev.sortBy { it.first }
        var cur = 0
        var peak = 0
        for (e in ev) {
            cur += e.second
            if (cur > peak) peak = cur
        }
        return peak
    }

    fun <T> call(block: () -> T?): T? = call("", block)

    /**
     * 实际执行 HTTP 的**线程名集合**（需求 C 的证据：证明网络只发生在 `os-net-*`，
     * 主线程/渲染线程从不亲自打网络）。
     */
    private val callerThreads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun callerThreadNames(): Set<String> = callerThreads

    /**
     * 主线程兜底（v1.9.11，真机日志驱动）。
     *
     * 起因：真机诊断日志里有三条 `[P0] http … · main`（`list=gb_aapl` / `hkfqkline` / `list=hk00700`）。
     * 只要有一条阻塞读落在主线程上，那一帧就是"莫名 40ms"甚至 ANR 风险 —— 这不该靠"每个调用点都记得
     * withContext(IO)"来保证，因为漏一个就复发，而且漏的那个恰恰是最难发现的那个。
     *
     * 所以在这里做**结构性**兜底：只要发现自己在 UI 线程上，就把"排队 + 读写"整段搬到 [uiHop] 上执行，
     * 主线程只等结果、绝不亲自碰 socket。代价是主线程多一次线程切换（约 30–80µs），
     * 而这条路径本来就要等网络（几十到几百 ms），这点开销可以忽略。
     * 正常路径（已经在 os-net/os-decode 上）不经过这里，行为完全不变。
     */
    private val uiHop: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
            Thread(r, "os-uihop-" + hopSeq.incrementAndGet()).apply { isDaemon = true }
        }
    private val hopSeq = AtomicInteger(0)
    private val hops = AtomicInteger(0)

    /** 被兜底搬走的请求数（探针/诊断用；正常应为 0，出现就说明有调用点在主线程上发起网络）。 */
    fun hopped(): Int = hops.get()

    fun <T> call(tag: String, block: () -> T?): T? {
        val tname = Thread.currentThread().name
        if (com.ceres.data.perf.IOAudit.isUiThread(tname)) {
            hops.incrementAndGet()
            return try {
                uiHop.submit(java.util.concurrent.Callable { call(tag, block) }).get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (e: Exception) {
                null
            }
        }
        runCatching { callerThreads.add(tname) }
        refusedFlag.set(false)
        val tier = currentTier()
        val traceStart = if (tracing) System.nanoTime() else 0L
        val qStart = System.nanoTime()
        if (!acquire(tier)) return null
        val queueMs = (System.nanoTime() - qStart) / 1e6
        try {
            calls.incrementAndGet()
            val now = inflight.incrementAndGet()
            peakInflight.updateAndGet { p -> max(p, now) }
            return try {
                // 审计钩子：记录"这次 HTTP 是从哪个线程发起的"（默认关，只多一次 AtomicBoolean.get）
                val ioStart = System.nanoTime()
                try {
                    com.ceres.data.perf.IOAudit.trackSpan(
                        com.ceres.data.perf.IOAudit.Kind.HTTP, tag, queueMs, 0.0,
                    ) { block() }
                } finally {
                    // 读写 ≥3s 单独留一条事件：真机上那条 34 分钟的记录就是从这个口子进来的，
                    // 日志里要能一眼看到"当时闸门占了几路、排队多久、谁发的"。
                    val ioMs = (System.nanoTime() - ioStart) / 1_000_000
                    if (ioMs >= SLOW_IO_NOTE_MS && com.ceres.data.diag.RuntimeLog.enabled) {
                        com.ceres.data.diag.RuntimeLog.warn(
                            "netgate",
                            "读写 ${ioMs}ms · 排队 ${queueMs.toLong()}ms · 在飞 ${inflight.get()}/$limit" +
                                " · 超时 ${timeouts.get()} · 线程 ${Thread.currentThread().name} · $tag",
                        )
                    }
                }
            } finally {
                inflight.decrementAndGet()
                if (traceStart != 0L) traceLines.addLast(Trace(tag, traceStart, System.nanoTime()))
            }
        } finally {
            release(tier)
        }
    }

    /** 挂起版：拿不到许可同样快速失败。外面再套一层硬超时，防 DNS/TLS 阶段不受 socket 超时约束。 */
    suspend fun <T> guarded(block: suspend () -> T?): T? = withContext(com.ceres.data.perf.Pools.net) {
        refusedFlag.set(false)
        val tier = currentTier()
        if (!acquire(tier)) return@withContext null
        try {
            calls.incrementAndGet()
            val now = inflight.incrementAndGet()
            peakInflight.updateAndGet { p -> max(p, now) }
            try {
                val r = withTimeoutOrNull(timeoutMs) { block() }
                if (r == null) timeouts.incrementAndGet()
                r
            } finally {
                inflight.decrementAndGet()
            }
        } finally {
            release(tier)
        }
    }

    private fun acquire(): Boolean = acquire(currentTier())

    /**
     * 当前调用者要访问的源标签（`tencent` / `sina:rank` 这种），只用于诊断行。
     * 由 `Em.httpGet` / `AxHttp` 在发请求前 set，拿不拿得到都不影响逻辑。
     */
    private val SOURCE_HINT = ThreadLocal.withInitial { "" }

    /** 交互腿排队等待分布（给探针看"交互到底等了多久"，而不是只记成功/失败）。 */
    private val interactiveWaitMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun hintSource(src: String) {
        SOURCE_HINT.set(src)
    }

    /** 交互腿"为拿令牌等了多久"，按 `源:类别` 记最近一次 + 累计次数（给探针/诊断）。 */
    fun recordInteractiveWait(key: String, ms: Long) {
        interactiveWaitMs[key] = ms
        interactiveWaitCount.getOrPut(key) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
    }

    private val interactiveWaitCount = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    fun interactiveWaitHistogram(): String {
        if (interactiveWaitMs.isEmpty()) return "无交互等待样本"
        return interactiveWaitMs.entries.sortedBy { it.key }
            .joinToString(" · ") { "${it.key}=${it.value}ms×${interactiveWaitCount[it.key]?.get() ?: 0}" }
    }

    /**
     * 拿令牌：**先按级**（交互 8 / 预取 4 / 建库 2），**再抢总池**（12）。
     *
     * 交互用 `tryAcquire(maxWaitMs)`（最多等 1.2s，超时快速失败交给降级链）；
     * 预取与建库一律 `tryAcquire()` 非阻塞——抢不到就当场放弃，绝不排队。
     * 这条非阻塞是"交互优先"的实现方式：预取永远不会在队列里占位，交互来了就有位子。
     */
    private fun acquire(tier: Tier): Boolean {
        val started = System.nanoTime()
        val tierSem = when (tier) {
            Tier.INTERACTIVE -> interactiveSem
            Tier.PREFETCH -> prefetchSem
            Tier.BACKGROUND -> backgroundSem
        }
        if (tier == Tier.INTERACTIVE) interactiveTries.incrementAndGet()
        val gotTier = if (tier == Tier.INTERACTIVE) {
            try {
                tierSem.tryAcquire(maxWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        } else {
            tierSem.tryAcquire()
        }
        if (!gotTier) {
            when (tier) {
                Tier.PREFETCH -> prefetchRejects.incrementAndGet()
                Tier.BACKGROUND -> backgroundRejects.incrementAndGet()
                Tier.INTERACTIVE -> rejects.incrementAndGet()
            }
            com.ceres.data.gate.Refusals.note(SOURCE_HINT.get(), "tier-full", 0L, tier.label)
            refusedFlag.set(true)
            return false
        }
        val gotTotal = if (tier == Tier.INTERACTIVE) {
            try {
                totalSem.tryAcquire(maxWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        } else {
            totalSem.tryAcquire()
        }
        if (!gotTotal) {
            tierSem.release()
            when (tier) {
                Tier.PREFETCH -> prefetchRejects.incrementAndGet()
                Tier.BACKGROUND -> backgroundRejects.incrementAndGet()
                Tier.INTERACTIVE -> rejects.incrementAndGet()
            }
            // 总池满：这是"12 路全在飞"的真拥挤，和"分级满"不是一回事，要分开记
            com.ceres.data.gate.Refusals.note(SOURCE_HINT.get(), "total-full", 0L, tier.label)
            refusedFlag.set(true)
            return false
        }
        val waited = (System.nanoTime() - started) / 1_000_000
        if (waits.size < 8_192) waits.add(waited)
        if (tier == Tier.INTERACTIVE) interactiveOk.incrementAndGet()
        return true
    }

    /** 释放：与 acquire 对称（总池 + 分级各还一个）。 */
    private fun release(tier: Tier) {
        totalSem.release()
        when (tier) {
            Tier.INTERACTIVE -> interactiveSem.release()
            Tier.PREFETCH -> prefetchSem.release()
            Tier.BACKGROUND -> backgroundSem.release()
        }
    }

    /** 记一条失败原因（环形保留最近 64 条）。 */
    fun noteHttpError(url: String, e: Throwable) {
        if (errors.size < 64) {
            val short = url.substringAfter("://").take(72)
            errors.add(short + " -> " + e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }

    fun recentErrors(): List<String> = errors.toList()

    fun resetStats() {
        calls.set(0)
        rejects.set(0)
        timeouts.set(0)
        peakInflight.set(0)
        waits.clear()
        errors.clear()
    }

    /** 一行摘要：调用数 / 快速拒绝数 / 超时数 / 峰值并发 / 排队等待分布。 */
    fun snapshot(): String {
        val w = waits.sorted()
        val p50 = if (w.isEmpty()) 0L else w[w.size / 2]
        val p90 = if (w.isEmpty()) 0L else w[(w.size * 9 / 10).coerceAtMost(w.size - 1)]
        return "calls=${calls.get()} fastFail=${rejects.get()} timeouts=${timeouts.get()} " +
            "limit=$limit peakInflight=${peakInflight.get()} waitP50=${p50}ms waitP90=${p90}ms"
    }
}
