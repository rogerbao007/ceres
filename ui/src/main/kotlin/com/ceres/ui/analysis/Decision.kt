package com.ceres.ui.analysis

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt



/** 一致性满分的口径：分析师加权平均分与 plan 方向的理论分差在 90 分内线性衰减。 */
private const val CONF_ALIGN_SPAN = 90.0
/** 每个评级档对应的「理论平均分」：tone × 30（-2..2 档 → -60..60）。 */
private const val CONF_TONE_SCALE = 30.0
/** 数据齐备度的作用区间：再干净的数据也只给 0.6 的底，剩下的 0.4 靠维度覆盖。 */
private const val CONF_COMPLETENESS_BASE = 0.6
private const val CONF_COMPLETENESS_SPAN = 0.4
/** 置信度的硬上下限：低于 5 等于没有结论，高于 95 是自欺。 */
private const val CONF_MIN = 5
private const val CONF_MAX = 95
/** 风控一票否决时的置信上限：结论可以给，但可信度必须打折。 */
private const val CONF_VETO_CAP = 35
/** 交易员动作与研究结论不一致时（例如研究偏多但涨停买不进），置信度再打九折。 */
private const val CONF_EXEC_MISMATCH = 0.9
/**
 * 辩论清晰度对置信度的作用区间：分差为 0（100 : 100 的握手言和）时只给 0.55，
 * 分差达到 EDGE_BUY×2 才给满。没有这一项的话，「两边证据一样多」会算出 90+ 的置信度，
 * 读者会以为系统很确定——而实际上那是最不确定的时候。
 */
private const val CONF_DECISION_BASE = 0.55
private const val CONF_DECISION_SPAN = 0.45
private const val CONF_DECISION_FULL_DIFF = 50.0

fun portfolioDecision(
    ctx: AnalysisContext,
    analysts: List<AnalystReport>,
    plan: ResearchPlan,
    trade: TradeProposal,
    risk: RiskView,
): PortfolioDecision {
    val weighted = analysts.filter { it.weight > 0.0 }
    val wSum = weighted.sumOf { it.weight }
    val avgScore = if (wSum <= 0.0) 0.0 else weighted.sumOf { it.score * it.weight } / wSum

    // ── 最终评级 ────────────────────────────────────────────────────────────
    val demoted = risk.veto && plan.rating.tone > 0
    val finalRating = if (demoted) Rating.HOLD else plan.rating

    // ── 置信度 ──────────────────────────────────────────────────────────────
    val expected = finalRating.tone * CONF_TONE_SCALE
    val align = 1.0 - min(1.0, abs(avgScore - expected) / CONF_ALIGN_SPAN)
    val completeness = ctx.completeness.coerceIn(0.0, 1.0)
    val riskFactor = when (if (demoted) RiskLevel.EXTREME else risk.level) {
        RiskLevel.LOW -> 1.0
        RiskLevel.MEDIUM -> 0.85
        RiskLevel.HIGH -> 0.65
        RiskLevel.EXTREME -> 0.40
        // 未评级（依据全缺）按「高」打折：算不出风险时不能给"风险低"那份置信度。
        RiskLevel.UNKNOWN -> 0.65
    }
    val execFactor = if (
        (plan.rating.tone > 0 && trade.action == TradeAction.SELL) ||
        (plan.rating.tone < 0 && trade.action == TradeAction.BUY)
    ) CONF_EXEC_MISMATCH else 1.0

    val margin = abs(plan.bullScore - plan.bearScore).toDouble()
    val decisiveness = CONF_DECISION_BASE +
        CONF_DECISION_SPAN * min(1.0, margin / CONF_DECISION_FULL_DIFF)

    var confidence = (100.0 * align * (CONF_COMPLETENESS_BASE + CONF_COMPLETENESS_SPAN * completeness) *
        riskFactor * execFactor * decisiveness).roundToInt()
    if (risk.veto) confidence = min(confidence, CONF_VETO_CAP)
    confidence = confidence.coerceIn(CONF_MIN, CONF_MAX)

    // ── 人话总结 ────────────────────────────────────────────────────────────
    val price = ctx.quote?.price?.takeIf { it > 0 }
    // 结论句**必须指名标的**（ai-1，P0）：多标的范围（自选 / 板块 / 量化）里评级、入场价、
    // 止损全部取自综合分最高那只代表股，结论句若不写名字，读者会把"一只票的增持"读成
    // "整个自选都增持"。名字同时进 [PortfolioDecision.targetName]，好让卡头与历史简报也能指名。
    val target = ctx.name.trim().takeIf { it.isNotBlank() }
    val decisionLine = buildString {
        target?.let { append("「$it」") }
        append("多空辩论 ${plan.bullScore} : ${plan.bearScore}，研究员给${plan.rating.label}")
        if (demoted) append("（风控否决后压回观望）")
        append("；")
        when (trade.action) {
            TradeAction.BUY -> {
                append("交易员建议")
                append(trade.entry?.let { "在 ${fmt(it)} 附近" } ?: "分批")
                append("买入")
                append(trade.stopLoss?.let { "，止损 ${fmt(it)}" } ?: "（止损位不可得）")
                trade.positionSizing?.let { append("，$it") }
            }
            TradeAction.SELL -> {
                append("交易员建议分批退出")
                trade.stopLoss?.let { append("，跌破 ${fmt(it)} 加速离场") }
            }
            TradeAction.HOLD -> append("交易员不给进出价位").append(trade.positionSizing?.let { "，$it" } ?: "")
        }
        append("。")
    }
    val contextLine = buildString {
        append("风控评级${risk.level.label}")
        append(if (risk.veto) "，触发否决，本次不执行" else "，未触发否决")
        append("；数据齐备度 ${(completeness * 100).roundToInt()}%（${analysts.size} 路分析师、${analysts.sumOf { it.evidences.size }} 条证据）")
        price?.let { append("，现价 ${fmt(it)}") }
        append("。")
    }

    // ── 风险清单：先列风控要点，再补分析师说的数据缺口（最多 2 条）──────────
    val risks = ArrayList<String>()
    risks += risk.points.take(3)
    val caveats = analysts.flatMap { r -> r.caveats.map { "${r.role.label}：$it" } }
        .distinct()
        .filter { it.isNotBlank() }
        .take(2)
    risks += caveats
    if (risks.isEmpty()) {
        risks += "未发现结构性风险点，但这只代表当前数据里没有，不代表没有风险"
    }

    return PortfolioDecision(
        rating = finalRating,
        confidence = confidence,
        summary = decisionLine + contextLine,
        risks = risks.distinct().take(5),
        horizon = if (plan.rating.tone > 0) "中线（20–60 个交易日）" else "短中线（5–20 个交易日）",
        targetName = target,
    )
}
