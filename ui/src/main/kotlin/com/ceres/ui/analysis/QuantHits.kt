package com.ceres.ui.analysis

import com.ceres.ui.quant.OneRow


object QuantHits {


    const val BATCH_CAP = 12

    /**
     * 把「已排好序的 secid 列表」装配成载荷。
     *
     * @param rows 当前可见行（提供 name / score / tags），查不到的 secid 也保留（名字留空、分数 null）
     * @param secids 调用方排好的顺序（生产 = `aiBatch(one, 12)`）；**顺序原样保留**
     * @param snapshotAt 筛选快照落盘时间（ms epoch）；0 = 不知道，报告里就不写时间，不编
     * @param wide 本档是否为宽条件（阈值放宽/只筛硬条件）
     */
    fun of(
        rows: List<OneRow>,
        secids: List<String>,
        snapshotAt: Long = 0L,
        wide: Boolean = false,
        cap: Int = AnalysisSettings.maxTargets(),
    ): List<QuantHit> {
        if (secids.isEmpty()) return emptyList()
        val byId = rows.associateBy { it.secid }
        return dedupOrdered(
            secids.mapIndexed { i, id ->
                val r = byId[id]
                QuantHit(
                    secid = id,
                    name = r?.name?.takeIf { it.isNotBlank() },
                    score = r?.score?.toDouble(),
                    strategyLabels = r?.tags.orEmpty(),
                    rank = i + 1,
                    snapshotAt = snapshotAt,
                    // 该行一个预设都不命中 → 只是"过了阈值"，不编造策略名
                    wide = wide || r == null || r.tags.isEmpty(),
                )
            },
            cap,
        )
    }

    /**
     * 去重 + 截断 + 名次重排（**保序，不按分数重排**）。
     *
     * 去重是为了"同一只票被点两次也别分析两遍、别把前 12 名额浪费掉"；
     * 重排名次是为了载荷自洽（第 k 只就是 rank=k），而不是让排名跟 UI 的排序走。
     */
    fun dedupOrdered(hits: List<QuantHit>, cap: Int = AnalysisSettings.maxTargets()): List<QuantHit> {
        val seen = LinkedHashMap<String, QuantHit>()
        for (h in hits) {
            if (seen.containsKey(h.secid)) continue
            seen[h.secid] = h
            if (seen.size >= cap) break
        }
        return seen.values.mapIndexed { i, h -> h.copy(rank = i + 1) }
    }


    fun provenance(
        hits: List<QuantHit>,
        totalHits: Int,
        analyzed: Int,
        cap: Int = AnalysisSettings.maxTargets(),
        fetchedAt: Long,
        wide: Boolean = false,
    ): QuantProvenance = QuantProvenance(
        totalHits = totalHits.coerceAtLeast(analyzed),
        analyzedCount = analyzed,
        cap = cap,
        snapshotAt = hits.firstOrNull { it.snapshotAt > 0 }?.snapshotAt ?: 0L,
        fetchedAt = fetchedAt,
        wide = wide || hits.any { it.wide },
        unscoredCount = hits.take(analyzed).count { it.score == null },
    )

    /** 一只票的"筛选背景"一句话（给分析师当证据、给报告当逐只行）。未评分不许写 0。 */
    fun line(h: QuantHit): String {
        val score = h.score?.let { "规则分 ${fmtScore(it)}/100" } ?: "未评分（规则算不出，不是 0 分）"
        val labels = if (h.strategyLabels.isEmpty()) "无策略标签"
            else h.strategyLabels.joinToString("、")
        val rank = if (h.rank > 0) "名次 ${h.rank}" else "名次未知"
        return "量化筛选：$score · $rank · 策略=$labels"
    }

    /**
     * 分数展示：一位小数，走全站唯一格式化出口（`Units.fmtRatio`）。
     *
     * 不在 UI 手写 `String.format`：arch-check 会判"新增手写数字格式化"（这条门 2026-12-19 实测拦下过这里）。
     */
    fun fmtScore(v: Double): String = com.ceres.data.units.Units.fmtRatio(v, digits = 1)
}
