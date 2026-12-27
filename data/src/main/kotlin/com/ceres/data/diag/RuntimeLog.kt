package com.ceres.data.diag

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 轻量运行日志：**零依赖、默认常开、可一键导出**。
 *
 * 为什么需要它（这一轮的需求来源）：我们没有安卓设备可插 adb，"跑一下 APP 抓日志"只能靠数据层自己把话说清楚。
 * 于是这里做三件事：
 * 1. **每个网络请求一条**：谁调的（api/来源）、在哪个线程、花了多少毫秒、返回多少字节、成没成；
 * 2. **失败与降级一条**：不做静默 null——哪个源挂了、换成了哪个源、被超时截断的写清楚；
 * 3. **环形缓冲 + 聚合视图**：手机内存有限，只保留最近 [CAPACITY] 条（约 200KB），
 *    [dump] 先给"按 api 聚合"的表（谁最慢、失败几次、跑在什么线程），再给最近明细。
 *
 * 设计约束（都是踩过的坑）：
 * - **写路径不分配长串**：时间戳只存 long，格式化留到 [dump] 时做；`detail` 由调用方截到 80 字以内，
 *   这里不再做二次拼接（否则每秒几十次请求会把 GC 打起来）。
 * - **[enabled] = false 时零分配**：先判再拼参，调用方要写成 `if (RuntimeLog.enabled) RuntimeLog.event(...)`；
 *   本对象内部的早返回只保证"不写环形缓冲、不动计数器"，参数拼串发生在调用方。
 * - **线程名是核心字段**：perf 要靠它判断"网络是不是跑到主线程上去了"。`main`/`RenderThread` 会被显式标红。
 * - **不吞异常也不炸**：所有记录都在 try/catch 里，日志自身出错绝不能影响业务。
 */
object RuntimeLog {

    /** 记录类别。加新类别时同步更新 [dump] 的分组标题。 */
    enum class Kind {
        /** HTTP 请求（东财/腾讯/新浪/同花顺/开盘红/巨潮/财联社…）。 */
        NET,

        /** 缓存命中或未命中（内存/磁盘）、TTL 判断。 */
        CACHE,

        /** 解析：字段缺失、越界、单位换算异常。 */
        PARSE,

        /** 本地计算/本地库（TDX 本地数据、指标计算）。 */
        LOCAL,

        /** 预取（资讯正文、列表预加载）。 */
        PREFETCH,

        /** 通达信协议请求（TCP，非 HTTP）。 */
        TDX,

        /** 降级/换源/熔断/被截止。 */
        FALLBACK,

        /**
         * 闸门拒发（冷却 / 限速 / 停用 / 并发满）。
         *
         * 单独一类是为了让"缺数据"一眼能分清：**NET 里没有、GATE 里有 = 是自家闸门拦的**，
         * 不是网络不通。1.9.10 那次排查花了很久，就是因为这两类混在 FALLBACK 里。
         */
        GATE,

        /** 换腿/胜出：哪条数据集、哪条腿、耗时、是否对冲上场。**这一条能回答"腿到底有没有被用"**。 */
        LEG,

        /** 前端发来的请求上下文（`PageRequest`）与回落结果。 */
        REQ,

        /** Key 源的配置/校验状态变化。 */
        KEY,


        UI,
    }


    private const val CAPACITY = 50_000

    /** `detail` 上限：超过就截断（在写入时截，不保留长串常驻内存）。 */
    private const val DETAIL_MAX = 512

    /**
     * 总开关（默认开）。关掉后只是不再累积记录，已经记下的仍然可以 [dump]。
     * 设置页/探针可以随时改；这不是"调试模式"，因为它本身的开销就是一次原子自增。
     */
    @Volatile
    var enabled: Boolean = true

    // ---- 计数器：dump()/stats() 用，都是无锁原子操作 ----

    private val total = AtomicInteger(0)
    private val fails = AtomicInteger(0)
    private val slowCount = AtomicInteger(0)
    private val sumMs = AtomicLong(0)
    private val maxMs = AtomicLong(0)
    private val bytesTotal = AtomicLong(0)
    private val dropped = AtomicInteger(0)
    private val cacheHits = AtomicInteger(0)
    private val cacheMisses = AtomicInteger(0)
    private val mainThreadWrites = AtomicInteger(0)

    /** UI 线程上的**网络/本地库**记录（真正的问题；0ms 的缓存命中不算）。 */
    private val mainThreadIo = AtomicInteger(0)

    /** 慢请求阈值：超过就计入 slowCount（不是失败，但要能一眼看到）。 */
    @Volatile
    var slowMs: Long = 800

    /** 一个线程名集合，dump 用来判断"是不是有人把网络放主线程跑了"。 */
    private const val MAX_THREADS = 32

    /**
     * 单条记录。字段刻意用基础类型：`api`/`detail`/`thread` 是已经存在的 String 引用，
     * 不做 subSequence/format，避免写路径上再分配对象。
     */
    class Entry(
        val ts: Long,
        val thread: String,
        val kind: Kind,
        val api: String,
        val detail: String,
        val ms: Long,
        val bytes: Int,
        val ok: Boolean,
    )


    interface Sink { fun line(text: String) }

    @Volatile
    var sink: Sink? = null

    private val ring = arrayOfNulls<Entry>(CAPACITY)
    private val cursor = AtomicInteger(0)
    private val written = AtomicInteger(0)

    /**
     * 记一条。`ms` 是这一跳的实际耗时（毫秒），`bytes` 是响应字节数（拿不到就 0）。
     *
     * 调用约定：**调用方先 `if (RuntimeLog.enabled)` 再拼 `detail`**，
     * 这样关闭时连字符串拼接都不发生（零分配）。
     */
    fun event(
        kind: Kind,
        api: String,
        detail: String,
        ms: Long,
        bytes: Int = 0,
        ok: Boolean = true,
    ) {
        if (!enabled) return
        try {
            val now = System.currentTimeMillis()
            val thread = Thread.currentThread().name
            val d = if (detail.length > DETAIL_MAX) detail.substring(0, DETAIL_MAX) else detail
            val e = Entry(now.coerceAtLeast(0), thread, kind, api, d, ms, bytes, ok)
            val i = cursor.getAndIncrement()
            ring[Math.floorMod(i, CAPACITY)] = e
            written.incrementAndGet()
            total.incrementAndGet()
            sumMs.addAndGet(ms)
            bytesTotal.addAndGet(bytes.toLong())
            if (ms > maxMs.get()) maxMs.set(ms)
            if (ms >= slowMs) slowCount.incrementAndGet()
            // CACHE 的 ok=false 只是"未命中"，不是失败（否则缓存未命中会把失败数字灌水）
            if (!ok && kind != Kind.CACHE) fails.incrementAndGet()
            if (kind == Kind.CACHE) {
                if (ok) cacheHits.incrementAndGet() else cacheMisses.incrementAndGet()
            }
            if (isUiThread(thread)) {
                mainThreadWrites.incrementAndGet()
                if (kind == Kind.NET || kind == Kind.TDX || kind == Kind.PREFETCH) mainThreadIo.incrementAndGet()
            }
            sink?.let { sk ->
                runCatching {
                    val t = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(now))
                    sk.line("$t ${kind.name.padEnd(7)} ${if (ok) "ok " else "ERR"} ${ms}ms $api · $d · ${thread}")
                }
            }
        } catch (t: Throwable) {
            // 日志自身绝不抛：丢掉这一条即可
            runCatching { dropped.incrementAndGet() }
        }
    }

    /**
     * 批量聚合：给"成分股 400 只""榜单 20 页"这类循环用，**一次记录代表 N 次请求**，
     * 避免逐条把环形缓冲打满（真实踩过：一次板块成分就把 2000 条挤掉）。
     */
    fun batch(kind: Kind, api: String, count: Int, totalMs: Long, failCount: Int = 0) {
        if (!enabled || count <= 0) return
        val avg = totalMs / count
        val sb = StringBuilder(64)
        sb.append("batch=").append(count)
        if (failCount > 0) sb.append(" fail=").append(failCount)
        sb.append(" avg=").append(avg).append("ms")
        event(kind, api, sb.toString(), totalMs, 0, failCount < count)
    }

    /** 失败/降级/被截止。`message` 由调用方给（异常请用另一个重载，别自己 toString 栈）。 */
    fun warn(tag: String, message: String) {
        if (!enabled) return
        event(Kind.FALLBACK, tag, message, 0, 0, false)
    }

    /**
     * 带异常的重载：只记**类型 + 消息前 80 字**，不带栈。
     * 理由：栈动辄几 KB，2000 条就能吃掉几 MB，而且真要看栈应该走打点/崩溃上报，不是运行日志。
     */
    fun warn(tag: String, t: Throwable) {
        if (!enabled) return
        val msg = t.message ?: ""
        val sb = StringBuilder(msg.length + 40)
        sb.append(t.javaClass.simpleName).append(": ")
        sb.append(if (msg.length > DETAIL_MAX - 24) msg.substring(0, DETAIL_MAX - 24) else msg)
        event(Kind.FALLBACK, tag, sb.toString(), 0, 0, false)
    }

    /**
     * 交互标记（诊断脚本用）：每个动作执行**前**打一条 `Kind.UI / api=ACTION`，
     * 时间戳就是动作开始时刻。网络事件由既有埋点写入，报告按时间把"动作 → 请求"对齐。
     */
    fun mark(label: String) {
        if (!enabled) return
        event(Kind.UI, "ACTION", label, 0, 0, true)
    }

    /**
     * 导出 JSONL（最近 [lastN] 条）。字段：t=epoch ms、th=线程、k=类别、api、d=明细、ms、b=字节、ok。
     *
     * 为什么是 JSONL 而不是 `dump()` 的表格：报告生成器与我自己读都要按时间对齐动作与请求，
     * 表格是给人看的，程序不解析。
     */
    fun exportJsonl(path: java.io.File, lastN: Int = CAPACITY) {
        try {
            val entries = recent(lastN)
            path.parentFile?.mkdirs()
            val sb = StringBuilder(entries.size * 160)
            for (e in entries) {
                sb.append("{\"t\":").append(e.ts)
                    .append(",\"th\":").append(q(e.thread))
                    .append(",\"k\":").append(q(e.kind.name))
                    .append(",\"api\":").append(q(e.api))
                    .append(",\"d\":").append(q(e.detail))
                    .append(",\"ms\":").append(e.ms)
                    .append(",\"b\":").append(e.bytes)
                    .append(",\"ok\":").append(e.ok)
                    .append("}\n")
            }
            path.writeText(sb.toString())
        } catch (_: Throwable) {
            // 导出失败不影响业务（诊断通道自身不许抛）
        }
    }

    private fun q(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
            else -> sb.append(c)
        }
        sb.append('"')
        return sb.toString()
    }

    /** 清空环形缓冲与计数器（设置页"清空日志"、探针每次开跑前用）。 */
    fun clear() {
        for (i in 0 until CAPACITY) ring[i] = null
        cursor.set(0)
        written.set(0)
        total.set(0)
        fails.set(0)
        slowCount.set(0)
        sumMs.set(0)
        maxMs.set(0)
        bytesTotal.set(0)
        dropped.set(0)
        cacheHits.set(0)
        cacheMisses.set(0)
        mainThreadWrites.set(0)
        mainThreadIo.set(0)
    }

    /** 一行摘要：总量/失败/慢请求/缓存命中率/平均耗时/峰值/主线程次数。 */
    fun stats(): String {
        val n = total.get()
        val avg = if (n == 0) 0L else sumMs.get() / n
        val hit = cacheHits.get()
        val miss = cacheMisses.get()
        val rate = if (hit + miss == 0) 0 else hit * 100 / (hit + miss)
        return "total=$n fail=${fails.get()} slow(>${slowMs}ms)=${slowCount.get()} " +
            "cacheHit=$hit cacheMiss=$miss hitRate=$rate% avg=${avg}ms max=${maxMs.get()}ms " +
            "bytes=${bytesTotal.get()} uiIo=${mainThreadIo.get()} dropped=${dropped.get()}"
    }

    /** 最近 N 条（时间正序），给 [dump] 与探针用。 */
    fun recent(lastN: Int): List<Entry> {
        val w = written.get()
        val cnt = minOf(lastN, minOf(w, CAPACITY))
        if (cnt <= 0) return emptyList()
        val out = ArrayList<Entry>(cnt)
        val start = cursor.get() - cnt
        for (i in start until cursor.get()) {
            val e = ring[Math.floorMod(i, CAPACITY)] ?: continue
            out.add(e)
        }
        return out
    }

    /**
     * 人类可读的两段式表格：
     * **第一节**按 api 聚合（次数/失败/平均/最大/P90/字节/线程），按总耗时从大到小——
     * 这样"哪个接口最慢"永远在第一行；**第二节**最近 N 条明细。
     */
    /** 取最近的若干条（可选按类别），供导出/探针使用。**不裁剪**，调用方自己决定留多少。 */
    fun recent(kind: Kind? = null, limit: Int = 500): List<Entry> {
        val n = written.get().coerceAtMost(CAPACITY)
        val out = ArrayList<Entry>(minOf(n, limit))
        var i = 0
        while (i < n && out.size < limit) {
            val e = ring[Math.floorMod(cursor.get() - 1 - i, CAPACITY)] ?: break
            if (kind == null || e.kind == kind) out += e
            i++
        }
        return out
    }

    /** 每类各记了多少条、其中失败多少（分诊摘要用）。 */
    fun byKind(): Map<Kind, Pair<Int, Int>> {
        val m = java.util.EnumMap<Kind, IntArray>(Kind::class.java)
        val n = written.get().coerceAtMost(CAPACITY)
        for (i in 0 until n) {
            val e = ring[Math.floorMod(cursor.get() - 1 - i, CAPACITY)] ?: continue
            val a = m.getOrPut(e.kind) { IntArray(2) }
            a[0]++; if (!e.ok) a[1]++
        }
        return m.mapValues { it.value[0] to it.value[1] }
    }

    fun dump(lastN: Int = 400): String {
        val sb = StringBuilder(8 * 1024)
        val entries = recent(CAPACITY)
        sb.append("=== 运行日志 summary ===\n")
        sb.append(stats()).append('\n')
        sb.append("ring=").append(entries.size).append('/').append(CAPACITY)
            .append(" 窗口=").append(windowText(entries)).append('\n')
        if (entries.isEmpty()) {
            sb.append("（无记录：enabled=").append(enabled).append("）\n")
            return sb.toString()
        }

        // ---- 按 api 聚合 ----
        class Agg(val api: String, val kind: Kind) {
            var n = 0
            var fail = 0
            var sumMs = 0L
            var maxMs = 0L
            var bytes = 0L
            val ms = ArrayList<Long>(16)
            val threads = LinkedHashSet<String>()
        }

        val byKey = LinkedHashMap<String, Agg>()
        for (e in entries) {
            val key = e.kind.name + "|" + e.api
            val a = byKey.getOrPut(key) { Agg(e.api, e.kind) }
            a.n++
            if (!e.ok) a.fail++
            a.sumMs += e.ms
            if (e.ms > a.maxMs) a.maxMs = e.ms
            a.bytes += e.bytes
            if (a.ms.size < 4096) a.ms.add(e.ms)
            if (a.threads.size < 4) a.threads.add(e.thread)
        }

        sb.append("\n=== 按 api 聚合（按总耗时降序）===\n")
        sb.append(pad("kind", 8)).append(pad("api", 30)).append(padR("n", 4)).append(padR("fail", 5))
            .append(padR("avg", 7)).append(padR("max", 7)).append(padR("p90", 7)).append(padR("KB", 8))
            .append(" 线程\n")
        val sorted = byKey.values.sortedByDescending { it.sumMs }
        for (a in sorted) {
            val avg = if (a.n == 0) 0 else a.sumMs / a.n
            sb.append(pad(a.kind.name, 8))
                .append(pad(a.api.take(28), 30))
                .append(padR(a.n.toString(), 4))
                .append(padR(a.fail.toString(), 5))
                .append(padR(avg.toString(), 7))
                .append(padR(a.maxMs.toString(), 7))
                .append(padR(p90(a.ms).toString(), 7))
                .append(padR(String.format(java.util.Locale.US, "%.1f", a.bytes / 1024.0), 8))
                .append(' ')
                .append(threadText(a.threads))
                .append('\n')
        }

        // ---- 主线程体检 ----
        val uiEntries = entries.filter { isUiThread(it.thread) }
        val uiIo = uiEntries.filter { it.kind == Kind.NET || it.kind == Kind.TDX || it.kind == Kind.PREFETCH }
        sb.append("\n=== 主线程体检 ===\n")
        if (uiEntries.isEmpty()) {
            sb.append("OK：没有一条记录跑在 UI 线程（main/RenderThread）上\n")
        } else if (uiIo.isEmpty()) {
            // 只有 0ms 的缓存命中/本地计算落在 UI 线程：这是正常且必要的（命中不必再切线程），不该报警
            sb.append("OK：网络没跑到 UI 线程；UI 线程上只有 ")
                .append(uiEntries.size).append(" 条 0ms 记录（")
                .append(uiEntries.groupingBy { it.kind.name }.eachCount().entries.joinToString(", ") { it.key + "×" + it.value })
                .append("，属正常）\n")
        } else {
            sb.append("WARN：").append(uiIo.size).append(" 条**网络/本地库**跑在 UI 线程：\n")
            for (e in uiIo.take(10)) {
                sb.append("  ").append(timeText(e.ts)).append(' ').append(e.kind.name)
                    .append(' ').append(e.api).append(" (").append(e.ms).append("ms) ")
                    .append(e.detail).append('\n')
            }
        }

        // ---- 最近 N 条明细 ----
        val tail = recent(lastN)
        sb.append("\n=== 最近 ").append(tail.size).append(" 条明细 ===\n")
        for (e in tail) {
            sb.append(timeText(e.ts)).append(' ')
                .append(pad(e.thread.take(14), 15))
                .append(pad(e.kind.name, 8))
                .append(pad(e.api.take(26), 27))
                .append(padR(e.ms.toString() + "ms", 8))
                .append(padR(if (e.bytes > 0) byteText(e.bytes) else "-", 9))
                .append(if (e.ok) " OK  " else " FAIL")
                .append(' ')
                .append(e.detail)
                .append('\n')
        }
        return sb.toString()
    }

    // ---- 下面都是纯格式化辅助，只在 dump 时调用（不参与写路径） ----

    private fun windowText(entries: List<Entry>): String {
        if (entries.isEmpty()) return "-"
        val span = (entries.last().ts - entries.first().ts).coerceAtLeast(0)
        return timeText(entries.first().ts) + " → " + timeText(entries.last().ts) +
            "（" + span + "ms）"
    }

    private fun timeText(ts: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = ts
        val sb = StringBuilder(12)
        two(sb, c.get(java.util.Calendar.HOUR_OF_DAY)); sb.append(':')
        two(sb, c.get(java.util.Calendar.MINUTE)); sb.append(':')
        two(sb, c.get(java.util.Calendar.SECOND)); sb.append('.')
        val ms = c.get(java.util.Calendar.MILLISECOND)
        sb.append(ms / 100).append((ms / 10) % 10).append(ms % 10)
        return sb.toString()
    }

    private fun two(sb: StringBuilder, v: Int) {
        if (v < 10) sb.append('0')
        sb.append(v)
    }

    private fun pad(s: String, w: Int): String {
        val sb = StringBuilder(w)
        sb.append(s)
        var i = s.length
        while (i < w) {
            sb.append(' ')
            i++
        }
        return sb.toString()
    }

    private fun padR(s: String, w: Int): String {
        val sb = StringBuilder(w)
        var i = s.length
        while (i < w) {
            sb.append(' ')
            i++
        }
        sb.append(s)
        return sb.toString()
    }

    private fun byteText(b: Int): String = when {
        b >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1fMB", b / 1048576.0)
        b >= 1024 -> String.format(java.util.Locale.US, "%.1fKB", b / 1024.0)
        else -> b.toString() + "B"
    }

    private fun p90(values: List<Long>): Long {
        if (values.isEmpty()) return 0
        val s = values.sorted()
        return s[((s.size - 1) * 9 / 10).coerceIn(0, s.size - 1)]
    }

    private fun threadText(threads: Set<String>): String {
        if (threads.isEmpty()) return "-"
        val sb = StringBuilder(32)
        threads.take(2).forEachIndexed { i, t ->
            if (i > 0) sb.append(',')
            if (isUiThread(t)) sb.append("!!").append(t) else sb.append(t)
        }
        if (threads.size > 2) sb.append(",+").append(threads.size - 2)
        return sb.toString()
    }

    /** UI 线程判定：`main`（Android 主线程/探针主线程）与 `RenderThread`。纯字符串比较，无正则。 */
    fun isUiThread(name: String): Boolean =
        name == "main" || name == "RenderThread" || name.startsWith("main(") || name.endsWith("-main")

    /** 给探针/设置页：把所有出现过的线程名列出来（判断是否只在 os-* / DefaultDispatcher 上跑网络）。 */
    fun threadNames(): List<String> {
        val set = LinkedHashSet<String>()
        for (e in recent(CAPACITY)) set.add(e.thread)
        return set.toList()
    }
}
