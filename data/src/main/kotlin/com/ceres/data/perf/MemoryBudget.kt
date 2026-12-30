package com.ceres.data.perf

import com.ceres.data.CacheKind
import com.ceres.data.RepoCache
import com.ceres.data.local.LocalStore
import java.io.File
import java.util.Locale


object MemoryBudget {

    /**
     * 独立于 [RepoCache] 的计算型缓存预算（B2 的 QuantMemo/派生行面板/其它由 UI 持有的大对象）。
     * 数据层只负责按 RSS 闸门调用 [trimTo]；具体持有者实现这个接口并注册到 [registerCalcBudget]。
     */
    interface CalcBudget {
        fun usedBytes(): Long
        /** 裁到不超过 [bytes]，返回被释放的条目数。 */
        fun trimTo(bytes: Long): Int
        fun clear(): Int
    }

    /** 内存缓存（解码后的对象）预算。 */
    const val CACHE_BUDGET: Long = 128L * 1024 * 1024

    /** 本地库索引 + 解码缓存预算。 */
    const val LOCAL_BUDGET: Long = 64L * 1024 * 1024

    /** 其它（元空间/线程栈/位图/预取缓冲）。 */
    const val OTHER_BUDGET: Long = 256L * 1024 * 1024


    const val RSS_TARGET: Long = 800L * 1024 * 1024

    /** 闸门一（75%）：只做缓存淘汰，不动数据能力。 */
    const val RSS_GATE_EVICT: Long = 600L * 1024 * 1024

    /** 闸门二（90%）：停预取 + 丢本地库解码缓存（下次读再解码，代价几十 ms）。 */
    const val RSS_GATE_PAUSE: Long = 720L * 1024 * 1024

    /** RSS 采样周期：10 秒。绝不每帧采（`/proc/self/statm` 读一次是几十微秒，但没必要）。 */
    const val RSS_SAMPLE_MS: Long = 10_000L

    /**
     * 当前进程 RSS（常驻集）。
     *
     * 为什么读 `/proc/self/statm` 而不是 `Debug.MemoryInfo().totalPss`：
     * statm 第 2 列是 RSS 页数，纯文件读、无需 android 依赖、桌面 JVM 上也能跑（同一路径存在）；
     * `totalPss` 在 Android 上更准但要多一次 GC 级别统计、也更贵（几十 ms），不适合 10s 采样。
     * 读不到时回退到"已用堆"，并标明来源（`rssSource`）。
     */
    @Volatile
    var rssSource: String = "未采样"
        private set

    fun rssBytes(): Long {
        val pageSize = 4096L
        val v = try {
            val f = File("/proc/self/statm")
            if (f.canRead()) {
                val parts = f.readText().trim().split(' ')
                if (parts.size >= 2) {
                    rssSource = "statm"
                    parts[1].toLong() * pageSize
                } else 0L
            } else 0L
        } catch (t: Throwable) {
            0L
        }
        if (v > 0L) return v
        rssSource = "heap"
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    /** 当前进程可用堆上限（Android 上 = memoryClass，桌面 JVM = -Xmx）。 */
    fun heapCap(): Long = Runtime.getRuntime().maxMemory()

    /** 建议的堆内预算：取堆上限的 1/3，并被 [CACHE_BUDGET] 上限截断（见类注释）。 */
    fun suggestedCacheBudget(): Long {
        val third = heapCap() / 3
        return minOf(CACHE_BUDGET, third)
    }

    /** 把预算套到缓存上（幂等）。[keepSecids] 之外的分时/日K 在超预算时优先淘汰。 */
    fun apply(cache: RepoCache) {
        cache.setMemoryBudget(suggestedCacheBudget())
    }

    /** 最近一次采样的 RSS 与闸门命中情况（设置页诊断行、探针都读它）。 */
    @Volatile
    var lastRss: Long = 0L
        private set

    @Volatile
    var gateHits: Int = 0
        private set

    @Volatile
    var lastGate: String = ""

    @Volatile
    private var registeredKeepProvider: (() -> Set<String>)? = null

    @Volatile
    private var registeredCalcBudget: CalcBudget? = null

    /**
     * D-1：自选/当前焦点/预取邻域/量化窗口的保留名单由 UI 注册。provider 为 null 或返回空集时，
     * 超预算回收**不得**只凭 `key.contains(...)` 把全部 TRENDS/BARS 定向淘汰（那会把自选分时也清掉），
     * 只能退到本地解码缓存回收 + `trimTo(90%)` 兜底。
     */
    fun registerKeepProvider(provider: (() -> Set<String>)?) {
        registeredKeepProvider = provider
    }

    fun registerCalcBudget(budget: CalcBudget?) {
        registeredCalcBudget = budget
    }

    /**
     * B13：把 UI 多个持有者的 [CalcBudget] 合成一个实例注册/传入 `gates(calc = ...)`。
     *
     * 设计口径（perf-memory-plan-final §3）：B1 确认材料、B6 QuantMemo/面板派生、A-02 路由保活
     * rememberData、A-03 数字布局缓存、A-06/A-07 图表派生各自实现 [CalcBudget]；UI 侧组装一个
     * [CompositeCalcBudget] 后只注册一个实例，由 RSS 闸门统一按 usedBytes 比例裁剪，避免多个持有者
     * 互相覆盖 `registerCalcBudget` 的单槽。
     */
    class CompositeCalcBudget(private val budgets: List<CalcBudget>) : CalcBudget {
        override fun usedBytes(): Long = budgets.sumOf { it.usedBytes().coerceAtLeast(0L) }

        override fun trimTo(bytes: Long): Int {
            val total = usedBytes()
            if (total <= bytes) return 0
            val targetTotal = bytes.coerceAtLeast(0L)
            var trimmed = 0
            for (b in budgets) {
                val u = b.usedBytes().coerceAtLeast(0L)
                if (u <= 0L) continue
                val target = (targetTotal * u / total).coerceAtMost(u)
                trimmed += b.trimTo(target)
            }
            if (usedBytes() > targetTotal) {
                for (b in budgets) {
                    trimmed += b.trimTo(0L)
                    if (usedBytes() <= targetTotal) break
                }
            }
            return trimmed
        }

        override fun clear(): Int = budgets.sumOf { it.clear() }
    }

    /** 闸门实际使用的保留名单：显式参数优先，其次注册的 provider；两者都没有就是空集。 */
    fun effectiveKeepSecids(keepSecids: Collection<String> = emptyList()): Set<String> =
        if (keepSecids.isNotEmpty()) keepSecids.toSet() else registeredKeepProvider?.invoke().orEmpty()

    /** 显式 provider 优先；未传时回落到 [registerKeepProvider] 注册的全局 provider。 */
    private fun resolveKeepSecids(provider: (() -> Set<String>)?): Set<String> =
        if (provider != null) provider() else registeredKeepProvider?.invoke().orEmpty()


    /** 探针专用：>0 时用它代替真实 RSS，用来演练三道闸门（生产路径永远不设）。 */
    @Volatile
    var rssOverrideForTest: Long = -1L

    /**
     * B13 闸门入口：`gates(cache, keepProvider, calc, onPausePrefetch)`。
     *
     * - [keepProvider] 显式传入时优先；传 null 时用 [registerKeepProvider] 的全局 provider；仍为空集时
     *   `enforce` 不做 TRENDS/BARS 定向淘汰，只走 `trimTo(budget*90/100)` 兜底（D-1）；
     * - [calc] 显式传入时优先，否则用 [registerCalcBudget] 的全局实例；**CALC 裁剪由 RSS 独立驱动**，
     *   即使 `cache.memoryBytes() <= budget`、`enforce` 早退，600/720/800 档仍分别裁 50%/25%/清空；
     * - 末尾 trailing lambda 仍绑定到 [onPausePrefetch]（保持既有 `gates(cache) { ... }` 调用兼容）。
     *
     * A-02 降级说明：页面 `rememberData` 与 `Cache.mem` 是两份独立内存；600–720 时允许页面保活槽
     * （A-02）降级/释放旧数据，不能把 Cache 的回收结果当成页面内 remember 对象已释放。
     */
    fun gates(
        cache: RepoCache,
        keepProvider: (() -> Set<String>)? = null,
        calc: CalcBudget? = null,
        onPausePrefetch: () -> Unit = {},
    ): String {
        val activeCalc = calc ?: registeredCalcBudget
        val rss = if (rssOverrideForTest > 0) rssOverrideForTest else rssBytes()
        lastRss = rss
        if (rss < RSS_GATE_EVICT) return ""
        lastGate = when {
            rss >= RSS_TARGET -> "P0 清内存缓存"
            rss >= RSS_GATE_PAUSE -> "P1 停预取 + 丢解码缓存"
            else -> "P2 淘汰"
        }
        gateHits++
        return when {
            rss >= RSS_TARGET -> {
                // 800MB：清内存缓存（磁盘不动），并记一条 P0 —— 这是"最后一道防线"。
                val (n, f) = cache.trimTo(0L)
                val c = activeCalc
                val cleared = c?.clear() ?: 0
                val msg = "RSS " + fmt(rss) + " ≥ 上限 " + fmt(RSS_TARGET) + " → 清内存缓存 $n 条/" + fmt(f) +
                    (if (c != null) " · Calc 清空 $cleared 项" else "") + "（磁盘未动）"
                runCatching { com.ceres.data.diag.RuntimeLog.warn("memory", "P0 " + msg) }
                msg
            }
            rss >= RSS_GATE_PAUSE -> {
                onPausePrefetch()
                val local: LocalStore? = cache.local
                val d = local?.dropDecodedCache() ?: 0
                val trimMsg = trimCalcTo(25, activeCalc)
                val msg = "RSS " + fmt(rss) + " ≥ " + fmt(RSS_GATE_PAUSE) + " → 停预取 · 丢解码缓存 $d 条" + trimMsg
                runCatching { com.ceres.data.diag.RuntimeLog.warn("memory", "P1 " + msg) }
                msg
            }
            else -> {
                val evictMsg = enforceResolved(cache, resolveKeepSecids(keepProvider))
                val trimMsg = trimCalcTo(50, activeCalc)
                listOf(evictMsg, trimMsg).filter { it.isNotBlank() }.joinToString(" · ")
            }
        }
    }

    private fun trimCalcTo(percent: Int, c: CalcBudget?): String {
        if (c == null) return ""
        val before = c.usedBytes()
        if (before <= 0L) return ""
        val target = before * percent / 100
        val n = c.trimTo(target)
        val after = c.usedBytes()
        if (n == 0 && after >= before) return ""
        return " · Calc 裁至 ${percent}% $n 项（${fmt(before)}→${fmt(after)}）"
    }

    /**
     * 超预算回收：返回一句人读的中文说明（没超就返回空串）。
     * 顺序见类注释，刻意要把"最痛"的留到最后。
     */
    fun enforce(cache: RepoCache, keepSecids: Collection<String> = emptyList()): String {
        return enforceResolved(cache, effectiveKeepSecids(keepSecids))
    }

    private fun enforceResolved(cache: RepoCache, keep: Set<String>): String {
        val used = cache.memoryBytes()
        val budget = cache.memoryBudget()
        if (used <= budget) return ""
        val sb = StringBuilder("超预算回收：已用 ${fmt(used)} / 预算 ${fmt(budget)}")
        // ① 非自选的分时/日K
        if (keep.isNotEmpty()) {
            val (n1, f1) = cache.evictWhere { key, kind ->
                (kind == CacheKind.TRENDS || kind == CacheKind.BARS) &&
                    keep.none { key.contains(it) }
            }
            sb.append(" · 淘汰非自选分时/日K ${n1} 条/${fmt(f1)}")
        } else {
            // 没有保留名单（provider 未注册/自选为空）时，绝不能把全部 TRENDS/BARS 当成"非自选"清掉。
            sb.append(" · 无自选名单，跳过非自选分时/日K定向淘汰")
        }
        if (cache.memoryBytes() <= budget) return sb.toString()
        // ② 本地库解码缓存 → 索引
        val local: LocalStore? = cache.local
        if (local != null) {
            val d = local.dropDecodedCache()
            sb.append(" · 丢解码缓存 $d 条")
            if (cache.memoryBytes() <= budget) return sb.toString()
            val i = local.dropIndex()
            sb.append(" · 丢索引 $i 片")
            if (cache.memoryBytes() <= budget) return sb.toString()
        }
        // ③ 最后才裁内存缓存本体（按访问序从最旧）
        val (n3, f3) = cache.trimTo(budget * 90 / 100)
        sb.append(" · 兜底裁缓存 ${n3} 条/${fmt(f3)}")
        return sb.toString()
    }

    /**
     * 稳态报告（设置页直接贴）。Lead 要的四行固定顺序：
     *  1. 当前进程 heap 上限（Android 上是 memoryClass，桌面 JVM 是 -Xmx）；
     *  2. 已用堆（total-free，含 JIT/池/临时对象，所以会高于"缓存字节"）；
     *  3. 缓存字节 / 预算（解码后的行情/K线对象）；
     *  4. 本地库磁盘占用 / 配额。
     *
     * 为什么四行而不是一行：设置页要能一眼看出"是缓存吃满了，还是别的吃满了"——
     * 合在一起就分不清该清缓存还是该查泄漏。
     */
    fun report(cache: RepoCache): String {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        val c = cache.counters()
        val local = cache.local
        val sb = StringBuilder()
        sb.append("堆上限 ").append(fmt(rt.maxMemory()))
            .append("（缓存预算 ").append(fmt(c.memBudgetBytes)).append("）\n")
        sb.append("已用堆 ").append(fmt(used)).append(" / ").append(fmt(rt.maxMemory()))
            .append(" · 线程 ").append(Thread.activeCount()).append(" · 核 ").append(Pools.cores).append('\n')
        sb.append("缓存字节 ").append(fmt(c.memBytes)).append(" / ").append(fmt(c.memBudgetBytes))
            .append("（").append(c.entries).append(" 条 · 命中率 ")
            .append(String.format(Locale.US, "%.1f%%", c.hitRate)).append("）\n")
        sb.append("本地库磁盘 ").append(fmt(c.diskBytes)).append(" / ").append(fmt(c.quotaBytes))
            .append("（").append(c.diskFiles).append(" 个文件")
        if (local != null) {
            sb.append(" · 索引 ").append(if (local.indexLoadMs < 0) "未载" else "${local.indexLoadMs}ms")
                .append(" · 解码缓存 ").append(local.decodedCacheSize()).append(" 条")
        }
        sb.append("）\n预算 缓存").append(fmt(CACHE_BUDGET)).append(" / 本地库").append(fmt(LOCAL_BUDGET))
            .append(" / 其它").append(fmt(OTHER_BUDGET)).append(" ≤ RSS 目标 ").append(fmt(RSS_TARGET))
        return sb.toString()
    }

    fun fmt(v: Long): String = when {
        v >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", v / 1024.0 / 1024 / 1024)
        v >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", v / 1024.0 / 1024)
        v >= 1024L -> String.format(Locale.US, "%.1f KB", v / 1024.0)
        else -> "$v B"
    }
}
