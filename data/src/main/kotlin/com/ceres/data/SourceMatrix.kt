package com.ceres.data


class SourceMatrix {

    /** 矩阵的行：一次"接口调用"能落到哪些源。新增接口时在这里加一行即可。 */
    enum class Api(val label: String) {
        QUOTES("行情"),
        TRENDS("分时"),
        BARS("K线"),
        BOOK("盘口"),
        TRADES("逐笔"),
        INDICES("指数"),
        SEARCH("搜索"),
        HOT("热搜"),
        BOARDS("板块"),
        RANK("榜单"),
        CONSTITUENTS("成分股"),
        NEWS("资讯"),
        BREADTH("涨跌家数"),
        CAPITAL("资金流"),
        FINANCIALS("财报"),
        SCREEN("筛选"),
        DETAIL("个股详情"),
        BONDS("转债"),
    }

    /** 一个格子的健康状态。字段全是"最近一次 + 计数"，够 UI 展示也够排序。 */
    class Cell {
        /** EWMA 健康分，1.0 = 一直成功、0.0 = 一直失败。新源从 1.0 起步（不能一开始就惩罚没见过的源）。 */
        var score: Double = 1.0
        var lastOkAt: Long = 0L
        var lastFailAt: Long = 0L
        var lastMs: Long = 0L
        var okCount: Int = 0
        var failCount: Int = 0
        /** 其中"请求成功但结果为空"的次数——这是以前 UI 变空白的直接原因，必须单独可见。 */
        var emptyCount: Int = 0
        /** 连续失败次数；到 [COOLDOWN_AFTER] 次就对该(接口,源)组合冷却 [COOLDOWN_MS]。 */
        var streakFail: Int = 0
        var cooldownUntil: Long = 0L
        var lastMsg: String = ""

        val ok: Boolean get() = lastOkAt > 0 && lastOkAt >= lastFailAt
    }

    private val lock = Any()
    private val cells = HashMap<Api, MutableMap<String, Cell>>()
    private val lastGood = HashMap<Api, String>()
    private val disabled = HashSet<String>()
    private val stats = HashMap<String, LongArray>(8) // source -> [calls, ok, fail, empty, totalMs]

    /** 连续失败几次进入冷却。2 次足够区分"偶发抖动"和"这条路断了"，又不会一次抖动就绕开好源。 */
    private val COOLDOWN_AFTER = 2

    /** 冷却时长。30 秒后重新试一次：WAF 是按分钟级恢复的，太长会让源"一直黑着"。 */
    private val COOLDOWN_MS = 30_000L

    /** EWMA 权重：新样本占 0.3，5~8 次调用就能纠正一个错的判断。 */
    private val ALPHA = 0.3

    private fun cell(api: Api, source: String): Cell =
        cells.getOrPut(api) { HashMap(8) }.getOrPut(source) { Cell() }

    /**
     * 记一次结果。
     *
     * @param empty 请求成功了但**结果是空的**（列表 0 条 / 详情只有壳）。这种按失败计分，
     *   但仍然单独累加 [Cell.emptyCount]，因为"源活着但给不出这个接口的数据"和
     *   "源连不上"在排障时是完全两件事。
     */
    fun note(api: Api, source: String, ok: Boolean, ms: Long, empty: Boolean = false, msg: String? = null) {
        val okNow = ok && !empty
        synchronized(lock) {
            val c = cell(api, source)
            c.lastMs = ms
            if (okNow) {
                c.score = c.score * (1 - ALPHA) + ALPHA
                c.okCount++
                c.streakFail = 0
                c.cooldownUntil = 0L
                c.lastOkAt = System.currentTimeMillis()
                if (msg != null) c.lastMsg = msg
                lastGood[api] = source
            } else {

                c.score = c.score * (1 - ALPHA) + if (ok) ALPHA * 0.2 else 0.0
                c.failCount++
                if (ok && empty) c.emptyCount++
                c.streakFail++
                c.lastFailAt = System.currentTimeMillis()
                if (msg != null) c.lastMsg = msg
                if (c.streakFail >= COOLDOWN_AFTER) c.cooldownUntil = System.currentTimeMillis() + COOLDOWN_MS
            }
            val s = stats.getOrPut(source) { LongArray(5) }
            s[0]++
            if (okNow) s[1]++ else s[2]++
            if (ok && empty) s[3]++
            s[4] += ms.coerceAtLeast(0)
        }
    }

    /** 该(接口,源)是否正在冷却。冷却只是"排到后面"，不是永不复用。 */
    fun cooling(api: Api, source: String): Boolean = synchronized(lock) {
        (cells[api]?.get(source)?.cooldownUntil ?: 0L) > System.currentTimeMillis()
    }

    fun score(api: Api, source: String): Double = synchronized(lock) { cells[api]?.get(source)?.score ?: 1.0 }

    /**
     * 这条 (接口, 源) 有没有**样本**（任何一次成功/失败都算）。
     *
     * 存在的理由：`DayPolicy` 的跨日体检结果是另一套健康判断（一天只测一次、按日落盘），
     * 当年 `HybridRepository.run()` 拿它的 DOWN 位**无条件**压在矩阵排序之上 ——
     * 于是"矩阵刚看见这条腿成功"也救不回一个昨天的 DOWN（反之亦然）：两个真相源、没有仲裁规则。
     * 现在仲裁规则写在这一处：**矩阵有样本就以矩阵为准**，只有完全没采过样时才参考体检结论。
     */
    fun hasSample(api: Api, source: String): Boolean = synchronized(lock) {
        val c = cells[api]?.get(source) ?: return@synchronized false
        c.okCount + c.failCount > 0
    }

    fun lastGood(api: Api): String? = synchronized(lock) { lastGood[api] }


    fun order(api: Api, sources: List<String>): List<String> = synchronized(lock) {
        val good = lastGood[api]
        val now = System.currentTimeMillis()
        sources.sortedWith(
            compareBy<String> { (cells[api]?.get(it)?.cooldownUntil ?: 0L) > now }
                .thenByDescending { it == good }
                .thenByDescending { (cells[api]?.get(it)?.score ?: 1.0) },
        )
    }

    // ---------------------------------------------------------------- 人工禁用（bench / 设置页）

    /** 临时禁用某个源，用来做"断源演练"（bench 里验证不空白）。 */
    fun disable(source: String) = synchronized(lock) { disabled.add(source) }

    fun enable(source: String) = synchronized(lock) { disabled.remove(source) }

    fun clearDisabled() = synchronized(lock) { disabled.clear() }

    fun isDisabled(source: String): Boolean = synchronized(lock) { source in disabled }

    fun disabledSources(): Set<String> = synchronized(lock) { disabled.toSet() }

    fun reset() = synchronized(lock) {
        cells.clear()
        lastGood.clear()
        stats.clear()
    }

    // ------------------------------------------------------------------------- 汇报

    /** 单源总账：`tdx 调用 42 成功 40 失败 2 空 0 均 78ms`。 */
    fun sourceLine(source: String): String = synchronized(lock) {
        val s = stats[source] ?: return@synchronized "$source 未调用"
        val avg = if (s[0] > 0) s[4] / s[0] else 0L
        "$source 调用 ${s[0]} 成功 ${s[1]} 失败 ${s[2]} 空 ${s[3]} 均 ${avg}ms"
    }

    /** 每个接口当前会用哪条链（按健康分排序），设置页与 docs 用同一份口径。 */
    fun chains(apis: List<Api> = Api.entries, sources: List<String> = emptyList()): String {
        val sb = StringBuilder()
        for (api in apis) {
            val order = if (sources.isEmpty()) listOfNotNull(lastGood(api)) else order(api, sources)
            if (order.isEmpty()) continue
            sb.append(api.label).append("：").append(order.joinToString(" → ")).append('\n')
        }
        return sb.toString()
    }

    /** 矩阵表：行=接口，列=源。空格子表示该接口不走这个源。 */
    /**
     * 取某一格（接口 × 源）的只读快照，没有则 null。
     *
     * 为什么需要：`score()` 对"没接触过"的源也返回 1.0 —— 探针拿它无法区分
     * "这条腿从没跑过"与"跑过一次且成功"，而复合接口的腿归因恰恰要判这个（`mixed` 不能冒充真实源）。
     */
    fun cellLine(api: Api, source: String): String? = synchronized(lock) {
        val c = cells[api]?.get(source) ?: return@synchronized null
        // 诊断证据行：固定 Locale.ROOT，探针与日志要能逐字比对（不吃设备区域的小数点/数字字符）。
        "score=" + String.format(java.util.Locale.ROOT, "%.2f", c.score) + " ok=" + c.okCount + " fail=" + c.failCount +
            " empty=" + c.emptyCount + " ms=" + c.lastMs + " streak=" + c.streakFail +
            (if (c.lastMsg.isBlank()) "" else " msg=" + c.lastMsg)
    }

    /**
     * 这个矩阵里**任何**接口的**任何**源有没有采过样。
     *
     * 给 [SourceMatrixHub] 判「该不该让一具新实例抢走已有战绩」用的。
     */
    internal fun hasAnySample(): Boolean = synchronized(lock) {
        cells.values.any { m -> m.values.any { it.okCount + it.failCount > 0 } }
    }

    fun table(sources: List<String>): String {
        val sb = StringBuilder("接口")
        for (s in sources) sb.append('\t').append(s)
        sb.append('\n')
        for (api in Api.entries) {
            val row = synchronized(lock) { cells[api]?.toMap() ?: emptyMap() }
            if (row.isEmpty()) continue
            sb.append(api.label)
            for (s in sources) {
                val c = row[s]
                sb.append('\t')
                if (c == null) {
                    sb.append('-')
                } else {
                    sb.append(String.format(java.util.Locale.ROOT, "%.2f", c.score))
                    if (c.emptyCount > 0) sb.append("(空").append(c.emptyCount).append(')')
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** 一行摘要，挂到 cacheStats 后面给设置页看。 */
    fun summary(): String = synchronized(lock) {
        val fails = cells.values.sumOf { m -> m.values.sumOf { it.failCount } }
        val empties = cells.values.sumOf { m -> m.values.sumOf { it.emptyCount } }
        buildString {
            append("源健康：").append(cells.size).append(" 接口/").append(stats.size).append(" 源")
            append(" · 失败 ").append(fails).append(" · 其中空结果 ").append(empties)
            if (disabled.isNotEmpty()) append(" · 已禁用 ").append(disabled.joinToString(","))
        }
    }
}


object SourceMatrixHub {

    @Volatile
    private var inst: SourceMatrix? = null

    /** 当前矩阵（没有就造一具并占位）。永远不返回 null。 */
    fun shared(): SourceMatrix = inst ?: synchronized(this) {
        inst ?: SourceMatrix().also { inst = it }
    }

    /** 已占位的实例；没有则 null（诊断口想「看不制造」时用）。 */
    fun peek(): SourceMatrix? = inst

    /**
     * 登记一具**已存在**的矩阵（`Scheduler.bindMatrix` 调它）。
     *
     * 冲突规则：
     * - 在位的那具**采过样**就保住它 —— 把有战绩的换掉等于让所有源的健康分归零，
     *   症状是「重启后第一次请求全用候选表首腿」；
     * - 在位的是白板、新来的有战绩 → 换新的（白板留着也没信息）；
     * - 两具都有战绩且不是同一具 → 以新登记的为准，并明确记一条 warn：
     *   那是「有人在造第二份矩阵」的信号，必须能查得到，不能静默。
     */
    fun adopt(m: SourceMatrix): SourceMatrix = synchronized(this) {
        val cur = inst
        when {
            cur == null -> { inst = m; m }
            cur === m -> m
            !cur.hasAnySample() -> { inst = m; m }
            !m.hasAnySample() -> cur
            else -> {
                runCatching {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "matrix",
                        "登记了第二具 SourceMatrix 且两具都有战绩：保留新登记的这具（先前那具的样本不再参与排序）",
                    )
                }
                inst = m
                m
            }
        }
    }

    /** 测试/探针用：清空占位（下一次 [shared] 重新造）。生产代码不要调。 */
    fun resetForTest() = synchronized(this) { inst = null }
}


object LegOrder {

    fun order(
        api: SourceMatrix.Api,
        candidates: List<String>,
        matrix: SourceMatrix = SourceMatrixHub.shared(),
    ): List<String> {
        if (candidates.isEmpty()) return emptyList()
        val halted = runCatching { com.ceres.data.gate.SourceGate.disabledNow() }.getOrDefault(emptySet())
        val usable = candidates.distinct().filter { !matrix.isDisabled(it) && it !in halted }
        val ordered = matrix.order(api, usable)
        val tiers = ordered.map { com.ceres.data.gate.SourceTiers.of(it) }
        val byScore = if (tiers.all { it == com.ceres.data.gate.LegTier.KEY }) {
            ordered
        } else {
            ordered.filterIndexed { i, _ -> tiers[i] != com.ceres.data.gate.LegTier.KEY } +
                ordered.filterIndexed { i, _ -> tiers[i] == com.ceres.data.gate.LegTier.KEY }
        }

        val prefetch = runCatching {
            com.ceres.data.axdata.NetGate.currentTier() == com.ceres.data.axdata.NetGate.Tier.PREFETCH
        }.getOrDefault(false)
        if (!prefetch) return byScore
        return byScore.filter { id ->
            if (com.ceres.data.gate.SourceTiers.of(id) == com.ceres.data.gate.LegTier.BACKUP) {
                runCatching { com.ceres.data.perf.PrefetchPlanner.noteT2Blocked() }
                false
            } else {
                true
            }
        }
    }

    /** 一次调用里被矩阵判"该腿无能力"（无 Key/无符号）的比例，探针用来核对"排序真的生效了"。 */
    fun describe(api: SourceMatrix.Api, candidates: List<String>): String =
        candidates.joinToString(" → ") { id ->
            id + String.format(java.util.Locale.ROOT, "(%.2f%s)", SourceMatrixHub.shared().score(api, id),
                if (SourceMatrixHub.shared().cooling(api, id)) "·冷" else "")
        } + " ⇒ " + order(api, candidates).joinToString(" → ")
}
