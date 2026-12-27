package com.ceres.data.perf

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong


object Cadence {

    /** 连续多少次无变化升到 ×2。6 次 × 3 秒 ≈ 18 秒的平静才退让，足够躲开一笔零星成交。 */
    const val STREAK_TO_2X = 6

    /** 连续多少次无变化升到 ×3（上限）。12 次 × 3 秒 ≈ 36 秒。 */
    const val STREAK_TO_3X = 12

    /** 倍率上限（×100 定点）：300 = 3.0 倍。再慢就该退化成"不轮询"了，那是 `PollPolicy` 的事。 */
    const val MAX_MUL_X100 = 300

    /** 统计表最多留多少个键（数据集@市场 至多 7×4=28，留 64 兜住将来加了别的维度）。 */
    private const val MAX_KEYS = 64

    /** 一个 (数据集, 市场) 的累计统计。字段全 volatile：只做加减与读，不需要锁。 */
    class Stat {
        val requests = AtomicLong()
        val changed = AtomicLong()
        val unchanged = AtomicLong()

        /** 连续无变化次数；任何一次变化清零。 */
        @Volatile
        var streak: Int = 0

        /** 当前倍率（×100）。100 = 未退让。 */
        @Volatile
        var mulX100: Int = 100

        /** 最近一次"值真的变了"的时刻。0 = 还没见过变化。 */
        @Volatile
        var lastChangeAtMs: Long = 0L

        /** 最近一次**任何来源**的采样时刻。给 [observe] 去重用（见那里的注释）。 */
        @Volatile
        var lastSampleAtMs: Long = 0L
    }

    private val stats = ConcurrentHashMap<String, Stat>()

    /** [`observe`] 用：每个 `数据集@市场` 上一轮的"值指纹"。只有它知道上一轮真值。 */
    private val lastSig = ConcurrentHashMap<String, Long>()


    private val explicitIds = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * 从**仓库层**采样一次：给一个"值指纹"（便宜、单调、能区分两轮数据），自己记上一轮比。
     *
     * 为什么缓存层那个采样点不够：`HybridRepository.quotesCore()` 走
     * 增量 → 骨架 → 两条腿竞速，**整条批量报价路径都不写 `RepoCache`**（它维护自己的
     * `lastQuoteById` 基线），于是最该被反馈的 `QUOTES` 反而一条采样都收不到。
     * 这里的约定是：
     *  - 第一次调用只**记指纹**、不采样（没有上一轮可比，采了就是假数据）；
     *  - 之后每次比指纹，相同记"无变化"、不同记"有变化"；
     *  - 若这一轮前后 800ms 内缓存层已经采样过同一 `数据集@市场`（`Cache.store` 与仓库层
     *    同时写同一次取数的情况），跳过，避免一次轮询被记成两次。
     *
     * 指纹自己别用时间戳——那每次都"变"，退让永远不生效。
     */
    fun observe(dataset: String, market: String, signature: Long, nowMs: Long = System.currentTimeMillis()) {
        if (dataset == UNKNOWN) return
        val id = idOf(dataset, market)
        explicitIds.add(id)
        val prev = lastSig.put(id, signature)
        val s = stats[id]
        if (s != null && nowMs - s.lastSampleAtMs < DEDUP_MS) return
        if (prev == null) return
        onSample(dataset, market, changed = prev != signature, nowMs = nowMs)
    }

    /** 仓库层与缓存层对同一次取数的重复采样窗口。轮询档最快 1 秒，取 800ms 不会误合并两次轮询。 */
    private const val DEDUP_MS = 800L

    /** 面板一行。`dataset` 是 [DayPolicy.Dataset] 的枚举名，`market` 是 `CN/HK/US/FUT`。 */
    data class Row(
        val dataset: String,
        val market: String,
        val requests: Long,
        val changed: Long,
        val unchanged: Long,
        val multiplierX100: Int,
    ) {
        /** 变化率（0..1）。分母为 0 时给 -1：**"没采样"不是"0% 变化"**。 */
        val changeRatio: Double get() = if (requests <= 0) -1.0 else changed.toDouble() / requests

        /** 是否已自动退让（>×1）。面板按这个画"已自动退让"小标，不要画成错误色。 */
        val backoff: Boolean get() = multiplierX100 > 100
    }

    /** 数据集名与市场名。未知的一律归到 [UNKNOWN] —— 不猜。 */
    const val UNKNOWN = "OTHER"

    /**
     * 从缓存 key 里解出 `(数据集, 市场)`。
     *
     * key 的形状各家不同：`quotes:<secid>`、`bars:<secid>:<klt>`、`hk:quotes:<secid>`、
     * `us:trends:105.AAPL`。所以不能按下标取，只能扫 token：
     * 先找市场 tag（`cn/hk/us/fut`，可能没有），再找第一个能映射到数据集的 token。
     */
    fun splitKey(key: String): Pair<String, String> {
        var market = "CN"
        var dataset = UNKNOWN
        for (tok in key.split(':')) {
            if (tok.isEmpty()) continue
            when (tok.lowercase()) {
                "cn", "sh", "sz", "bj" -> if (market == "CN") market = "CN"
                "hk" -> market = "HK"
                "us" -> market = "US"
                "fut", "futures" -> market = "FUT"
            }
            if (dataset != UNKNOWN) continue
            dataset = datasetOfToken(tok)
        }
        return dataset to market
    }

    /** token → 数据集枚举名。覆盖现在代码里出现过的 key 前缀，未知的给 [UNKNOWN]。 */
    private fun datasetOfToken(tok: String): String = when (tok.lowercase()) {
        "quotes", "quote", "quotesbatch" -> DayPolicy.Dataset.QUOTES.name
        "indices", "index", "index0" -> DayPolicy.Dataset.QUOTES.name
        "trends", "trend", "minute" -> DayPolicy.Dataset.TRENDS.name
        "bars", "bar", "kline" -> DayPolicy.Dataset.BARS.name
        "rank", "ranking", "ranklist" -> DayPolicy.Dataset.RANK.name
        "boards", "board", "constituents" -> DayPolicy.Dataset.BOARDS.name
        "news", "article" -> DayPolicy.Dataset.NEWS.name
        "global" -> DayPolicy.Dataset.GLOBAL.name
        // 2026-11-30：转债与基金进 Dataset 之后，它们的缓存键前缀也要能认出来，
        // 否则节拍统计把它们归到 UNKNOWN，界面上"这一档在退让/加频"就永远没数据。
        "bond", "bonds", "cb" -> DayPolicy.Dataset.BOND.name
        "fund", "funds" -> DayPolicy.Dataset.FUND.name
        else -> UNKNOWN
    }


    fun onSample(key: String, changed: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val (dataset, market) = splitKey(key)
        if (dataset == UNKNOWN) return
        if (idOf(dataset, market) in explicitIds) return
        onSample(dataset, market, changed, nowMs)
    }

    fun onSample(dataset: String, market: String, changed: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val id = idOf(dataset, market)
        val s = stats.computeIfAbsent(id) {
            // 容量护栏：超了就整体清空（统计是便宜的诊断信息，不值得为它做 LRU）
            if (stats.size >= MAX_KEYS) stats.clear()
            Stat()
        }
        s.requests.incrementAndGet()
        s.lastSampleAtMs = nowMs
        if (changed) {
            s.changed.incrementAndGet()
            s.streak = 0
            s.mulX100 = 100
            s.lastChangeAtMs = nowMs
        } else {
            s.unchanged.incrementAndGet()
            val streak = s.streak + 1
            s.streak = streak
            s.mulX100 = when {
                streak >= STREAK_TO_3X -> MAX_MUL_X100
                streak >= STREAK_TO_2X -> 200
                else -> 100
            }
        }
    }


    fun multiplierX100(dataset: String, market: String = "CN"): Int =
        stats[idOf(dataset, market)]?.mulX100 ?: 100

    /**
     * 把 `PollPolicy` 算出的档位按变化率放慢。**只会加长**：
     * - `baseSec <= 0`（不轮询）原样返回；
     * - 倍率 100 原样返回；
     * - 否则 `ceil(base × mul / 100)`，并保证至少 `base + 1` 秒（避免 1s 档算出 1s 的假退让）。
     */
    fun periodFor(dataset: String?, market: String, baseSec: Int): Int {
        if (dataset == null || baseSec <= 0) return baseSec
        val mul = multiplierX100(dataset, market)
        if (mul <= 100) return baseSec
        val scaled = ((baseSec.toLong() * mul + 99) / 100).toInt()
        return scaled.coerceAtLeast(baseSec + 1)
    }

    /** 面板显示用：这条数据集在当前市场、按 [baseHint] 档位算出来的**实际**节拍秒数。 */
    fun datasetPeriodSeconds(dataset: String, market: String, baseHint: Int = 3): Int =
        periodFor(dataset, market, baseHint)

    /** 面板数据（按 数据集 名、再按市场排序，保证刷新后行序不跳）。 */
    fun summary(): List<Row> = stats.entries
        .map { (id, s) ->
            val at = id.indexOf('@')
            val dataset = if (at > 0) id.substring(0, at) else id
            val market = if (at > 0) id.substring(at + 1) else "CN"
            Row(
                dataset = dataset,
                market = market,
                requests = s.requests.get(),
                changed = s.changed.get(),
                unchanged = s.unchanged.get(),
                multiplierX100 = s.mulX100,
            )
        }
        .sortedWith(compareBy({ it.dataset }, { it.market }))


    /**
     * **只给离屏预览用**的种子数据（真机永远不会调）。
     *
     * 原因：节拍统计来自"跑了几轮轮询"，而预览进程只渲染 20 帧、一次轮询都没走完，
     * 于是样张里这一块永远是空的 —— 空盒子证明不了"行会不会挤、倍率标长什么样"。
     * 与命中率那块的处理方式一致，UI 里会明写"预览种子数据"。
     */
    fun seedForPreview() {
        reset()
        fun seed(dataset: String, market: String, requests: Long, changed: Long, mul: Int) {
            val id = idOf(dataset, market)
            val s = stats.computeIfAbsent(id) { Stat() }
            s.requests.set(requests)
            s.changed.set(changed)
            s.unchanged.set(requests - changed)
            s.streak = if (mul > 100) 7 else 0
            s.mulX100 = mul
            s.lastChangeAtMs = System.currentTimeMillis() - 4_000
            s.lastSampleAtMs = System.currentTimeMillis()
        }
        // 报价：一直在动（开盘后）→ 未退让；分时：平静 → ×2；榜单：更平静 → ×3；资讯：慢档
        seed(DayPolicy.Dataset.QUOTES.name, "CN", 1_284, 96, 100)
        seed(DayPolicy.Dataset.TRENDS.name, "CN", 142, 3, 200)
        seed(DayPolicy.Dataset.RANK.name, "CN", 61, 0, 300)
        seed(DayPolicy.Dataset.NEWS.name, "CN", 18, 2, 100)
        seed(DayPolicy.Dataset.GLOBAL.name, "US", 220, 41, 100)
    }

    fun reset() {
        stats.clear()
        lastSig.clear()
        explicitIds.clear()
    }

    /** 一行摘要（诊断日志用）。 */
    fun summaryLine(): String {
        val rows = summary()
        if (rows.isEmpty()) return "节拍采样 0 条"
        val backoff = rows.count { it.backoff }
        val total = rows.sumOf { it.requests }
        val changed = rows.sumOf { it.changed }
        val pct = if (total > 0) changed * 100.0 / total else 0.0
        return "节拍采样 ${rows.size} 组（请求 $total · 变化 $changed · " +
            String.format(java.util.Locale.US, "%.1f%%", pct) + " · 退让 $backoff 组）"
    }

    private fun idOf(dataset: String, market: String): String = "$dataset@${market.ifBlank { "CN" }}"
}
