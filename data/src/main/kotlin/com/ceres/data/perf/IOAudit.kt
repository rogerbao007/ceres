package com.ceres.data.perf

import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong


object IOAudit {

    enum class Kind(val label: String) {
        HTTP("http"),
        DISK("disk"),
    }

    /**
     * 一条记录。
     *
     * **为什么要拆三段**：真机日志里出现过一条 `os-net-5` 上 2,060,938ms（34 分钟）的 http 记录，
     * 而超时明明是 5 秒 —— 物理上跑不出这种数，唯一解释是"这条 span 里混进了非网络时间"
     * （等并发许可、等慢响应、重试退避）。所以从 v1.9.11 起把一次请求拆成：
     *  - [queueMs] 排队：等 `SourceScheduler`/`ConcurrencyGate`/`NetGate` 的许可
     *  - [ioMs]    真正的读写（只有这一段 ≥ 阈值才算"慢 IO"）
     *  - [retryMs] 重试与退避（`getFromHosts` 第 2 次及以后）
     * [ms] 仍是总时长（= 三段之和），兼容旧日志的读法。
     */
    data class Hit(
        val kind: Kind,
        val label: String,
        val thread: String,
        val ms: Double,
        val main: Boolean,
        val queueMs: Double = 0.0,
        val ioMs: Double = 0.0,
        val retryMs: Double = 0.0,
        /** 发起方的 class.method（跳过 axdata/eastmoney 自己的帧）。裸 URL 看不出"是谁发的"。 */
        val caller: String = "",
        /** 协程名（只有挂起路径拿得到；阻塞路径在普通线程上没有协程上下文，这里为空）。 */
        val coroutine: String = "",
    )

    private const val MAX_HITS = 4_000

    private val on = AtomicBoolean(false)
    private val hits = ConcurrentLinkedDeque<Hit>()
    private val dropped = AtomicLong(0)

    val enabled: Boolean get() = on.get()

    fun enable() {
        hits.clear()
        dropped.set(0)
        on.set(true)
    }

    fun disable() = on.set(false)

    fun reset() {
        hits.clear()
        dropped.set(0)
    }

    fun snapshot(): List<Hit> = hits.toList()

    fun droppedCount(): Long = dropped.get()

    /**
     * 「这个名字像不像 UI 线程」。离屏渲染（Compose 的 ImageComposeScene）跑在 `main` 上，
     * Android 真机也是 `main`；Swing/桌面 AWT 分支写成 `AWT-EventQueue-*`。
     */
    fun isUiThread(name: String): Boolean {
        val n = name.lowercase()
        return n == "main" || n.startsWith("main-") || n.contains("awt-eventqueue") || n == "awt"
    }

    /** 计时包一层。关闭时只是 `block()`，没有额外分配。 */
    fun <T> track(kind: Kind, label: String, block: () -> T): T =
        trackSpan(kind, label, 0.0, 0.0, "", block)

    /**
     * 带分段计时。`queueMs`/`retryMs` 由调用方先量好传进来（它们发生在 [block] 之外）。
     * 关闭时依旧只有一次 `AtomicBoolean.get()`。
     */
    fun <T> trackSpan(
        kind: Kind,
        label: String,
        queueMs: Double,
        retryMs: Double,
        coroutine: String = "",
        block: () -> T,
    ): T {
        if (!on.get()) return block()
        val t0 = System.nanoTime()
        try {
            return block()
        } finally {
            val io = (System.nanoTime() - t0) / 1e6
            recordFull(kind, label, queueMs, io, retryMs, coroutine)
        }
    }

    /**
     * 调用方从栈上取：跳过 `axdata`/`eastmoney.EastmoneyEndpoints` 自己的帧，
     * 取第一个业务帧（例如 `HybridRepository.quotes`、`SinaUsHkBatch.quotes`）。
     * 只在审计开启时抓栈（约 10µs），生产路径不受影响。
     */
    private fun callerOf(): String {
        val st = Thread.currentThread().stackTrace
        for (f in st) {
            val c = f.className
            if (c.startsWith("com.ceres.data.axdata.NetGate")) continue
            if (c.startsWith("com.ceres.data.axdata.")) continue
            if (c.startsWith("com.ceres.data.eastmoney.EastmoneyEndpoints")) continue
            if (c.startsWith("com.ceres.data.eastmoney.Em")) continue
            // 跳过 lambda/suspend 合成的帧（`Em.httpGet$lambda$17` 这种名字对定位没帮助）
            if (f.methodName.contains("\u0024lambda\u0024") || f.methodName.startsWith("invoke")) continue
            if (c.startsWith("com.ceres.data.perf.IOAudit")) continue
            if (c.startsWith("com.ceres.data.perf.Pools")) continue
            if (c.startsWith("com.ceres.data.gate.")) continue
            if (c.startsWith("com.ceres.data.Cache")) continue
            if (c.startsWith("kotlinx.coroutines.")) continue
            if (c.startsWith("java.") || c.startsWith("kotlin.") || c.startsWith("kotlinx.")) continue
            return (c.substringAfterLast('.') + "." + f.methodName).take(60)
        }
        return ""
    }

    fun record(kind: Kind, label: String, ms: Double) = recordFull(kind, label, 0.0, ms, 0.0, "")

    fun recordFull(kind: Kind, label: String, queueMs: Double, ioMs: Double, retryMs: Double, coroutine: String) {
        if (!on.get()) return
        if (hits.size >= MAX_HITS) {
            dropped.incrementAndGet()
            return
        }
        val thread = runCatching { Thread.currentThread().name }.getOrDefault("?")
        hits.addLast(
            Hit(
                kind = kind,
                label = label.take(120),
                thread = thread,
                ms = queueMs + ioMs + retryMs,
                main = isUiThread(thread),
                queueMs = queueMs,
                ioMs = ioMs,
                retryMs = retryMs,
                caller = callerOf(),
                coroutine = coroutine.take(40),
            )
        )
    }

    /**
     * 违规清单（按严重度）：UI 线程上的 IO 一律算违规，[slowMs] 以上即使不在 UI 线程也算"慢 IO"。
     */
    fun violations(slowMs: Double = 250.0): List<Hit> =
        snapshot()
            .filter { it.main || it.ioMs >= slowMs }
            .sortedByDescending { (if (it.main) 1_000.0 else 0.0) + it.ioMs }

    /**
     * 排队慢、但自己读写很快的那些（真机上"34 分钟"那类记录会落在这里或 [ioStuck]）。
     * 判据：队列/重试时间 ≥ [slowMs]，IO 本身没超。
     */
    fun queueViolations(slowMs: Double = 250.0): List<Hit> =
        snapshot().filter { (it.queueMs + it.retryMs) >= slowMs && it.ioMs < slowMs }
            .sortedByDescending { it.queueMs + it.retryMs }

    /** 读写本身卡住（socket 假死、设备休眠、服务端挤牙膏）：ioMs ≥ [slowMs]，最可疑的一栏。 */
    fun ioStuck(slowMs: Double = 5_000.0): List<Hit> =
        snapshot().filter { it.ioMs >= slowMs }.sortedByDescending { it.ioMs }

    /** 一行摘要，给 `cacheStats()` / 探针表尾用。 */
    fun summary(): String {
        val all = snapshot()
        if (all.isEmpty()) return "IO 审计未开启（或没有记录）"
        val ui = all.count { it.main }
        val http = all.filter { it.kind == Kind.HTTP }
        val disk = all.filter { it.kind == Kind.DISK }
        val threads = all.map { it.thread }.distinct().sorted()
        fun avg(x: List<Hit>) = if (x.isEmpty()) 0.0 else x.sumOf { it.ms } / x.size
        val stuck = all.count { it.ioMs >= 5_000 }
        val queued = all.count { it.queueMs + it.retryMs >= 250 }
        return "IO 共 ${all.size} 次（http ${http.size} · disk ${disk.size}）· " +
            "UI 线程 ${ui} 次 · 平均 http ${"%.1f".format(avg(http))}ms / disk ${"%.2f".format(avg(disk))}ms · " +
            "读写≥5s ${stuck} 条 · 排队≥250ms ${queued} 条 · " +
            "线程 ${threads.size} 个：${threads.take(8).joinToString(",")}" +
            if (dropped.get() > 0) " · 丢弃 ${dropped.get()} 条" else ""
    }
}
