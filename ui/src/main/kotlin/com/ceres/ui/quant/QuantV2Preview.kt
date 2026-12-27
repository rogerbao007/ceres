package com.ceres.ui.quant

import com.ceres.data.Quote

/**
 * 出图专用：给 v2「评分列 / 口径行 / AI 分歧行」灌一份**确定性的样张**（2026-12-14）。
 *
 * 为什么需要：离屏预览走 `MockRepository`，它的 `derivedScan` 恒 Err，
 * 于是 `QuantScoreInputs` 拿不到派生量 → 打分整段为空 → 界面上"评分"列与口径行**根本不出现**，
 * 最该核校的布局反而看不见（和 `DualPoolPreview` 当年踩的是同一个坑）。
 *
 * 纪律：
 *  1. 真机上这个开关恒为 false（只有 `Route.Quant` 的预览分支会置 true）；
 *  2. 数值是**样张**，不是测量值 —— 但必须满足"能被判据判读"的形状：
 *     有高分、有中分、有 `—`（覆盖不足）、AI 与规则分有明显分歧的一只；
 *  3. 不写进 `QuantMemo`（预览终态，进了记忆会污染同进程后续的真实取数）。
 */
object QuantV2Preview {

    @Volatile
    var enabled: Boolean = false

    /**
     * 预览限定：打开后量化单页进页自动按当前档跑一次**真实**筛选（`live-quant-auto` 样张用；
     * 生产恒 false）。只用于 README/样张，让结果图能在离屏渲染的预算内出现真实命中。
     */
    @Volatile
    var autoRun: Boolean = false

    fun synthScores(quotes: List<Quote>): Map<String, ItemScore> {
        if (quotes.isEmpty()) return emptyMap()
        return quotes.take(12).mapIndexed { i, q ->
            // 分数从 86 递减，第 4 只故意给 null（覆盖不足，界面要显示"—"而不是 0）
            val total = if (i == 3) null else (86.0 - i * 7.5).coerceAtLeast(20.0)
            val cov = if (i == 3) 0.18 else 0.62 - i * 0.01
            ItemScore(
                secid = q.secid,
                total = total,
                families = mapOf(
                    FactorFamily.MOMENTUM to total?.let { it - 6.0 + i },
                    FactorFamily.TREND to total?.let { it + 3.0 - i },
                    FactorFamily.VOLUME to total?.let { it - 9.0 },
                    FactorFamily.RISK to total?.let { 100.0 - it },
                    FactorFamily.VALUE to null,
                    FactorFamily.FLOW to null,
                    FactorFamily.AI to null,
                ),
                // points 不能为空：`coverageLine` 数是"有多少因子真的给了值"（`points.count { it.points != null }`），
                // 样张空 points 会渲成「覆盖 0/23」而总分成 86 —— 自相矛盾的数字比缺失更糟。
                points = (0 until if (i == 3) 4 else 13).map { k ->
                    FactorPoint(
                        id = "p$k",
                        label = "因子$k",
                        family = FactorFamily.MOMENTUM,
                        raw = 1.0 + k,
                        pct = 50.0 + k,
                        points = 40.0 + k * 3,
                    )
                },
                coverage = cov,
                factorCoverage = if (i == 3) 4.0 / 23.0 else 13.0 / 23.0,
                reasons = listOf("动量族高位（20 日收益分位 ${90 - i * 4}%）", "趋势质量靠前（MA20 上翘 ${(1.2 - i * 0.2).coerceAtLeast(0.1)}%）"),
            )
        }.associateBy { it.secid }
    }

    fun synthAi(quotes: List<Quote>): Map<String, QuantAiScore.Verdict> =
        quotes.take(8).mapIndexed { i, q ->
            // 第 2 只刻意与规则分拉开 ≥20 分：口径行要能数出"分歧 ≥20 的 1 只"
            val score = if (i == 1) 22.0 else 68.0 - i * 3.0
            q.secid to QuantAiScore.Verdict(
                secid = q.secid,
                score = score,
                points = listOf("动量：MACD 柱转正（+0.42）→ 偏多 8 分", "结构：摆动点 HH/HL 未破坏"),
                caveats = if (i == 1) listOf("日线不足 120 根，摆动点只用了 60 根") else emptyList(),
            )
        }.associateBy { it.first }.mapValues { it.value.second }
}
