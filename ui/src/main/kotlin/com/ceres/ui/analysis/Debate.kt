package com.ceres.ui.analysis

import com.ceres.data.LimitState
import com.ceres.ui.indicator.SRLevel
import com.ceres.ui.indicator.SrKind
import com.ceres.ui.indicator.atr
import com.ceres.ui.indicator.supportResistance
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt



// ── 辩论阈值 ────────────────────────────────────────────────────────────────
/** 分差 ≥25 且多方够厚 → 买入；单边 12 分以内视为「势均力敌」。 */
private const val EDGE_BUY = 25
private const val EDGE_OVER = 12
private const val EDGE_UNDER = -12
private const val EDGE_SELL = -25
/**
 * 单边总分下限：双方都攒不到 20 分时，说明证据本身就薄（比如财报缺失、只有一条资金流），
 * 这时候给方向就是在编，HOLD 才是诚实的答案。
 */
private const val MASS_FLOOR = 20
/** 被有效反驳的论据打几折：对方拿同维度更硬的证据反驳 → ×0.5；跨维度 → ×0.8。 */
private const val HIT_HARD = 0.5
private const val HIT_SOFT = 0.8
/** 跨维度反驳要「硬」到什么程度才算有效：自己这条 ≥ 对方 80% 的强度。 */
private const val COUNTER_STRONG = 0.8
/**
 * 分数饱和点：论据强度和到 70 分时记 50 分。
 * 为什么要饱和而不是直接截断到 100：证据多的股票（基本面 6 条 + 资金 5 条 + 技术 7 条）
 * 原始和轻松到 200+，直接 `coerceIn(0,100)` 会让两组样例都卡在 100，分差恒等于 0 或 100，
 * 阈值就成了摆设。x/(x+k) 保序、有界、且不放大单条大数。
 */
private const val SCORE_HALF = 70.0

// ── 交易员阈值 ──────────────────────────────────────────────────────────────
/** 回踩买：支撑离现价 3% 以内才值得等，超过就按市价（等不到的机会不是机会）。 */
private const val ENTRY_NEAR_SUPPORT = 3.0
/** 支撑上方 1% 挂单：贴着支撑买，跌破支撑立刻证伪。 */
private const val ENTRY_ABOVE_SUPPORT = 1.01
/** 止损用「支撑 × (1 − 0.5×ATR%)」与「现价 − 2×ATR」取更近者：两者都是常见结构位。 */
private const val ATR_STOP_MULT = 2.0
private const val SUPPORT_STOP_ATR = 0.5

// ── 风控阈值 ────────────────────────────────────────────────────────────────
/** ATR 占价 6% 以上：日内 2 倍 ATR 就是 12% 的止损距离，多数账户扛不住，直接否决。 */
private const val VETO_ATR_PCT = 6.0
/** 封板且换手 25% 以上：涨停板上换手这么大意味着筹码在剧烈换手，追进去是接最后一棒。 */
private const val VETO_LIMIT_TURNOVER = 25.0
/** 无财报 + PE 100 倍以上：没有任何基本面锚，价格只剩情绪。 */
private const val VETO_NAKED_PE = 100.0
/** 止损距离占价 8% 以上算「贵」：说明结构位太远，仓位要相应缩小。 */
private const val RISK_STOP_WIDE = 8.0
/** ATR 占价 3% 以上算高波动。 */
private const val RISK_ATR_HIGH = 3.0

// ════════════════════════════════════════════════════════════ 1. 研究员辩论

fun runDebate(ctx: AnalysisContext, analysts: List<AnalystReport>, rounds: Int): ResearchPlan {
    val bulls = ArrayList<Arg>()
    val bears = ArrayList<Arg>()
    for (r in analysts) {
        for (e in r.evidences) {
            // 强度 = |分| × 分析师权重：权重低的维度（缺数据的）本来就该少说话。
            val strength = abs(e.score).toDouble() * r.weight
            if (strength <= 0.0) continue
            if (e.score > 0) bulls += Arg(e, strength, r.role) else bears += Arg(e, strength, r.role)
        }
    }
    bulls.sortByDescending { it.strength }
    bears.sortByDescending { it.strength }

    val turns = ArrayList<DebateTurn>()
    val usedBull = HashSet<Int>()
    val usedBear = HashSet<Int>()
    val n = rounds.coerceIn(0, 4)

    var lastBull: Arg? = null
    var lastBear: Arg? = null

    for (round in 1..n) {
        // ── 多头发言 ────────────────────────────────────────────────────────
        val bullIdx = bulls.indices.firstOrNull { it !in usedBull }
        if (bullIdx != null) {
            usedBull += bullIdx
            val a = bulls[bullIdx]
            // 第一轮多头先手没有可反驳对象；之后每轮点名空头上一次的主张。
            val target = lastBear
            val reb = target?.let { rebutText(it, a) }
            if (reb != null && target != null) markHit(target, a)
            turns += DebateTurn(
                round = round,
                speaker = "多头研究员",
                stance = Stance.BULL,
                claim = claimOf(a.evidence, "多头", bullIdx == 0),
                rebuttal = reb,
                strength = a.strength.roundToInt(),
            )
            lastBull = a
        } else {
            turns += DebateTurn(
                round = round,
                speaker = "多头研究员",
                stance = Stance.BULL,
                claim = "多头没有更多可指认的证据：报告里支持上涨的数字已经用尽",
                rebuttal = null,
                strength = 0,
            )
        }

        // ── 空头发言：先接多头的最后一句话，再出自己的主张 ──────────────────────
        val bearIdx = bears.indices.firstOrNull { it !in usedBear }
        if (bearIdx != null) {
            usedBear += bearIdx
            val b = bears[bearIdx]
            val target = lastBull
            val reb = target?.let { rebutText(it, b) }
            if (reb != null && target != null) markHit(target, b)
            turns += DebateTurn(
                round = round,
                speaker = "空头研究员",
                stance = Stance.BEAR,
                claim = claimOf(b.evidence, "空头", bearIdx == 0),
                rebuttal = reb,
                strength = b.strength.roundToInt(),
            )
            lastBear = b
        } else {
            turns += DebateTurn(
                round = round,
                speaker = "空头研究员",
                stance = Stance.BEAR,
                claim = "空头没有更多可指认的证据：报告里提示风险的数字已经用尽",
                rebuttal = null,
                strength = 0,
            )
        }
    }

    // 价格与资金背离这种「反向证据」，即使没被点名也自然体现在双方分数里，不额外加权。
    val bullRaw = bulls.sumOf { it.strength * it.discount }
    val bearRaw = bears.sumOf { it.strength * it.discount }
    val bullScore = saturate(bullRaw)
    val bearScore = saturate(bearRaw)
    val diff = bullScore - bearScore

    val rating = when {
        max(bullScore, bearScore) < MASS_FLOOR -> Rating.HOLD
        diff >= EDGE_BUY -> Rating.BUY
        diff >= EDGE_OVER -> Rating.OVERWEIGHT
        diff <= EDGE_SELL -> Rating.SELL
        diff <= EDGE_UNDER -> Rating.UNDERWEIGHT
        else -> Rating.HOLD
    }

    val rationale = rationaleOf(ctx, rating, bullScore, bearScore, bulls, bears, analysts)
    return ResearchPlan(
        rating = rating,
        bullScore = bullScore,
        bearScore = bearScore,
        rationale = rationale,
        strategicActions = actionsOf(rating, ctx),
        turns = turns,
    )
}

/** 一条论据 + 它的强度与被反驳后的折扣。 */
private class Arg(val evidence: Evidence, val strength: Double, val role: AnalystRole) {
    var discount: Double = 1.0
}

/** claim ≤60 字，且必须带数字（拿不到数字的那条证据不配当主张）。 */
private fun claimOf(e: Evidence, side: String, lead: Boolean): String {
    val m = e.metrics.firstOrNull()
    val head = if (m != null) "「${e.title}」${m.label} ${m.value}" else "「${e.title}」"
    // 用证据自身的方向（e.score）而不是首个指标的 tone：指标 tone 只表示「数值好坏」，
    // 和这条证据是多是空不一定同向（比如「换手过热」的数值很大但证据是减分的）。
    // lead 标记「这一方最硬的一条」，后面几条就不要都自称最硬。
    val tail = when {
        lead && e.score > 0 -> "，这是我方最硬的一条"
        lead && e.score < 0 -> "，这是我方最硬的一条"
        e.score > 0 -> "，多头再补一条"
        else -> "，空头再补一条"
    }
    return (head + tail).take(60)
}


private fun rebutText(target: Arg, mine: Arg): String {
    val tm = target.evidence.metrics.firstOrNull()
    val mm = mine.evidence.metrics.firstOrNull()
    val theirs = "「${target.evidence.title}」" + (tm?.let { "(${it.value})" } ?: "")
    val ours = mm?.let { "${it.label} ${it.value}" } ?: mine.evidence.title
    // 同维度反驳才能说「压住它」；跨维度只能指出「你回避了另一面」——
    // 让换手率去"反驳"毛利率是胡说，宁可承认维度不同。
    val sameDim = target.role == mine.role
    // 上限 50 字：先砍尾句、再砍指标标签，**绝不切半句**（切到「方向相」这种半截话比不说更糟）。
    val full = if (sameDim) "$theirs 只是单边口径；同口径下我方 $ours 更硬"
               else "$theirs 是单边口径，回避了我方 $ours"
    if (full.length <= 50) return full
    val short = if (sameDim) "$theirs；同口径下我方 $ours 更硬" else "$theirs 回避了我方 $ours"
    if (short.length <= 50) return short
    val min = "「${target.evidence.title}」不能只看单边：$ours"
    return if (min.length <= 50) min else "另有 $ours"
}

/**
 * 反驳是否有效 → 被打那条论据打折：
 * - 同维度 + 强度不落下：硬伤（×0.5），同一个指标上被更强的数字压住，这条基本作废；
 * - 跨维度或强度不足：轻伤（×0.8），只能说「还有另一面」，不能否掉对方。
 * 一条论据最多被打一次（discount < 1.0 即已命中），避免被多轮重复消耗。
 */
private fun markHit(target: Arg, by: Arg) {
    if (target.discount < 1.0) return
    val sameDim = target.role == by.role
    val strong = by.strength >= target.strength * COUNTER_STRONG
    target.discount = if (sameDim && strong) HIT_HARD else HIT_SOFT
}

/**
 * 结论归因：必须说清「哪一方的哪条论据决定了结论」。
 * 没有决定性论据（HOLD）时，说明是哪两条互相抵消。
 */
private fun rationaleOf(
    ctx: AnalysisContext,
    rating: Rating,
    bullScore: Int,
    bearScore: Int,
    bulls: List<Arg>,
    bears: List<Arg>,
    analysts: List<AnalystReport>,
): String {
    val topBull = bulls.maxByOrNull { it.strength * it.discount }
    val topBear = bears.maxByOrNull { it.strength * it.discount }
    val fmtArg: (Arg?) -> String = { a ->
        if (a == null) "无" else {
            val m = a.evidence.metrics.firstOrNull()
            "「${a.evidence.title}」" + (m?.let { "(${it.label} ${it.value})" } ?: "") +
                "（${a.role.label}，${(a.strength * a.discount).roundToInt()} 分）"
        }
    }
    val holes = analysts.filter { it.weight <= 0.0 }.map { it.role.label }
    return when {
        max(bullScore, bearScore) < MASS_FLOOR ->
            "多空各自攒到 $bullScore / $bearScore 分，都没到 $MASS_FLOOR 分的最低厚度——" +
                "证据本身不够支撑方向，因此按观望处理，不给「看起来像判断」的结论。" +
                (if (holes.isNotEmpty()) "缺失维度：${holes.joinToString("、")}。" else "")

        rating == Rating.HOLD ->
            "多头最强的一条 ${fmtArg(topBull)} 被空头的 ${fmtArg(topBear)} 顶住，" +
                "两边只差 ${abs(bullScore - bearScore)} 分（多头 $bullScore、空头 $bearScore），落在 ±$EDGE_OVER 的势均区间内。"

        rating.tone > 0 ->
            "决定结论的是多头的 ${fmtArg(topBull)}：空头最强的 ${fmtArg(topBear)} 没能压住它，" +
                "最终多头 $bullScore : 空头 $bearScore，分差 ${bullScore - bearScore} 分，故给出${rating.label}。"

        else ->
            "决定结论的是空头的 ${fmtArg(topBear)}：多头最强的 ${fmtArg(topBull)} 被逐条反驳后只算半份，" +
                "最终空头 $bearScore : 多头 $bullScore，分差 ${bearScore - bullScore} 分，故给出${rating.label}。"
    }
}

private fun actionsOf(rating: Rating, ctx: AnalysisContext): String {
    val price = ctx.quote?.price?.takeIf { it > 0 }
    val p = price?.let { fmt(it) } ?: "现价"
    return when (rating) {
        Rating.BUY -> "分两笔建仓：首笔 3 成仓位，$p 附近先建；若回踩不破最近支撑再加 2 成，跌破止损位无条件退出。"
        Rating.OVERWEIGHT -> "先建 1~2 成试探仓，等放量站上最近阻力再加；不加杠杆，留出补仓余量。"
        Rating.HOLD -> "不新增仓位，也不动存量：等价格或资金面出现明确选择（放量突破 / 破位）再动手。"
        Rating.UNDERWEIGHT -> "逢反弹减 1~2 成，不追跌不补仓；若跌到支撑且缩量，可留底仓观察。"
        Rating.SELL -> "分批退出：先减一半，反抽无量再清；不要指望一次卖在最高点。"
    }
}

// ════════════════════════════════════════════════════════════ 2. 交易员

fun traderFrom(ctx: AnalysisContext, plan: ResearchPlan): TradeProposal {
    val q = ctx.quote
    val price = q?.price?.takeIf { it > 0 }
    val atrValue = atrOf(ctx)
    val atrPct = if (price != null && atrValue != null) atrValue / price * 100.0 else null
    val support = nearestSupport(ctx, price)
    val sizing = sizingFor(provisionalRisk(ctx, plan))

    if (price == null) {
        return TradeProposal(
            action = TradeAction.HOLD,
            reasoning = "没有可用现价，无法给出可执行的价位，按观望处理。",
            positionSizing = sizing,
            atr = atrValue,
        )
    }

    // 方向跟 plan 走，但有两个例外：方向要涨却买在涨停板上（排不进队），就退成观望。
    val dir = when {
        plan.rating.tone > 0 -> TradeAction.BUY
        plan.rating.tone < 0 -> TradeAction.SELL
        else -> TradeAction.HOLD
    }
    if (dir == TradeAction.BUY && q?.limitState == LimitState.UP) {
        return TradeProposal(
            action = TradeAction.HOLD,
            reasoning = "研究结论偏多（${plan.rating.label}），但已经封住涨停：这个价位买不到量，" +
                "按买入执行只会变成追单。等次日开盘看承接，或回踩不破支撑再执行。",
            entry = null,
            stopLoss = null,
            positionSizing = "暂不下单（涨停封板）",
            atr = atrValue,
        )
    }

    if (dir == TradeAction.SELL) {
        val stop = if (support != null && atrValue != null) {
            max(support.price * (1 - SUPPORT_STOP_ATR * atrPct!! / 100.0), price - ATR_STOP_MULT * atrValue)
        } else {
            atrValue?.let { price - ATR_STOP_MULT * it }
        }
        return TradeProposal(
            action = TradeAction.SELL,
            reasoning = "研究结论为${plan.rating.label}（多空 ${plan.bullScore} : ${plan.bearScore}），" +
                "方向已偏空，不给建仓价，只给反弹减仓的参照：现价 ${fmt(price)}" +
                (stop?.let { "，跌破 ${fmt(it)} 说明下跌加速、应加速退出" } ?: "（ATR 或支撑缺失，无法给出价位参考）") + "。",
            entry = null,
            stopLoss = stop?.takeIf { it < price }?.let { round2(it) },
            positionSizing = sizing,
            atr = atrValue,
        )
    }

    if (dir == TradeAction.HOLD) {
        return TradeProposal(
            action = TradeAction.HOLD,
            reasoning = "研究结论为观望（多空 ${plan.bullScore} : ${plan.bearScore}），不给进出价位：" +
                "方向没定之前给价位会诱导交易。现价 ${fmt(price)}" +
                (support?.let { "，下方最近支撑 ${fmt(it.price)}（强度 ${fmt(it.strength.toDouble())}）" } ?: "") + "。",
            entry = null,
            stopLoss = null,
            positionSizing = sizing,
            atr = atrValue,
        )
    }

    // BUY
    val nearSupport = support != null && (price - support.price) / price * 100.0 <= ENTRY_NEAR_SUPPORT
    val entry = when {
        nearSupport && support != null -> round2(support.price * ENTRY_ABOVE_SUPPORT)
        else -> round2(price)
    }
    val entryReason = when {
        nearSupport && support != null ->
            "支撑 ${fmt(support.price)} 就在现价下方 ${fmt((price - support.price) / price * 100.0)}%，挂在支撑上方 1% 买，跌破即证伪"
        support != null ->
            "最近支撑在 ${fmt(support.price)}，距现价 ${fmt((price - support.price) / price * 100.0)}%，等回踩不现实，按现价 ${fmt(price)} 执行"
        else -> "取不到可靠支撑位（K 线不足或结构不清），按现价 ${fmt(price)} 执行"
    }
    val stopCandidates = ArrayList<Pair<Double, String>>()
    if (support != null && atrPct != null) {
        stopCandidates += (support.price * (1 - SUPPORT_STOP_ATR * atrPct / 100.0)) to "支撑×(1−0.5×ATR%)"
    }
    if (atrValue != null) stopCandidates += (price - ATR_STOP_MULT * atrValue) to "现价−2×ATR"
    // 「更近」= 更贴近现价 = 数值更大；两种口径都常见，取先被触发（更近）的那个，止损才不会拖太远。
    val stopPair = stopCandidates.filter { it.first > 0 && it.first < price }.maxByOrNull { it.first }
    val stop = stopPair?.first?.let { round2(it) }
    val stopDist = stop?.let { (price - it) / price * 100.0 }

    return TradeProposal(
        action = TradeAction.BUY,
        reasoning = "研究结论为${plan.rating.label}（多空 ${plan.bullScore} : ${plan.bearScore}），方向偏多；" +
            "$entryReason" +
            (stopPair?.let { "；止损取「${it.second}」= ${fmt(it.first)}，距现价 ${fmt(stopDist!!)}%" }
                ?: "；ATR 与支撑均不可得，止损位留空（不给假价位）") + "。",
        entry = entry,
        stopLoss = stop,
        positionSizing = sizing,
        atr = atrValue,
    )
}

/** 首笔仓位：风险越高给得越少——这条用的是「先定止损距离，再定仓位」的常识。 */
private fun sizingFor(level: RiskLevel): String = when (level) {
    RiskLevel.LOW -> "首笔不超过 3 成，跌破止损无条件减半"
    RiskLevel.MEDIUM -> "首笔不超过 2 成，浮盈 5% 后再谈加仓"
    RiskLevel.HIGH -> "首笔 1 成以内试仓，只用亏得起的钱"
    RiskLevel.EXTREME -> "不建议建仓；若已持有，先减到 1 成以下"
    // 未评级 = 连波动和止损距离都算不出来，那就先别用"风险低"来给自己批仓位。
    RiskLevel.UNKNOWN -> "风险未评级：先按最小仓位，等行情/财报恢复后再评估"
}

/** 交易员阶段还没有风控结论，这里按波动与结构给一个临时风险档，仅供仓位建议用。 */
private fun provisionalRisk(ctx: AnalysisContext, plan: ResearchPlan): RiskLevel {
    val q = ctx.quote
    val price = q?.price?.takeIf { it > 0 } ?: return RiskLevel.HIGH
    val atrValue = atrOf(ctx) ?: return RiskLevel.MEDIUM
    val atrPct = atrValue / price * 100.0
    return when {
        atrPct >= VETO_ATR_PCT -> RiskLevel.EXTREME
        atrPct >= RISK_ATR_HIGH -> RiskLevel.HIGH
        abs(plan.bullScore - plan.bearScore) < EDGE_OVER -> RiskLevel.MEDIUM
        else -> RiskLevel.LOW
    }
}

/** ATR(14)：直接调 `Indicators.atr`，不重写一遍（口径必须和图表页一致）。 */
private fun atrOf(ctx: AnalysisContext): Double? {
    val bars = ctx.bars.chronological()
    if (bars.size < 15) return null
    return atr(bars).lastOrNull { it != null }?.takeIf { it > 0 }
}

/** 现价下方最近的支撑（用同一种支撑阻力算法，图表页看到的位和这里一致）。 */
private fun nearestSupport(ctx: AnalysisContext, price: Double?): SRLevel? {
    if (price == null) return null
    val bars = ctx.bars.chronological()
    if (bars.size < 5) return null
    return supportResistance(bars)
        .filter { it.kind == SrKind.SUPPORT && it.price > 0 && it.price < price }
        .maxByOrNull { it.price }
}

// ════════════════════════════════════════════════════════════ 3. 风控

fun riskReview(ctx: AnalysisContext, plan: ResearchPlan, trade: TradeProposal): RiskView {
    val q = ctx.quote
    val price = q?.price?.takeIf { it > 0 }
    val atrValue = trade.atr ?: atrOf(ctx)
    val atrPct = if (price != null && atrValue != null) atrValue / price * 100.0 else null
    val stopDist = if (price != null && trade.stopLoss != null) (price - trade.stopLoss!!) / price * 100.0 else null
    val points = ArrayList<String>()

    // ── 硬否决：先判，判完再谈要点 ────────────────────────────────────────────
    val vetoes = ArrayList<String>()
    if (q?.limitState == LimitState.UP && q.turnover >= VETO_LIMIT_TURNOVER) {
        vetoes += "封涨停 + 换手 ${fmt(q.turnover)}%（>${fmt(VETO_LIMIT_TURNOVER)}%）：板上换手这么大是筹码对倒，追进去接的是最后一棒"
    }
    if (atrPct != null && atrPct >= VETO_ATR_PCT) {
        vetoes += "ATR 占价 ${fmt(atrPct)}%（>${fmt(VETO_ATR_PCT)}%）：按 2×ATR 止损要留 ${fmt(atrPct * 2)}% 的空间，波动已失控"
    }
    val finEmpty = ctx.financials?.rows.isNullOrEmpty()
    val pe = q?.pe?.takeIf { it > 0 }
    if (finEmpty && pe != null && pe >= VETO_NAKED_PE) {
        vetoes += "财报全缺 + PE ${fmt(pe)} 倍（≥${fmt(VETO_NAKED_PE)}）：没有任何基本面锚，价格只剩情绪定价"
    }
    val day = com.ceres.data.clock.MarketClock.todayKey()
    val status = com.ceres.data.status.SecurityStatusStore.lookup(ctx.secid, day)
    if (status?.blocksTrading == true) {
        vetoes += "${status.label}：当前不可交易，待状态变化后再评估（$day · ${status.source}）"
    } else if (q?.suspended == true || (status?.kind == com.ceres.data.status.SecurityKind.RESUMED &&
            (q == null || !com.ceres.data.status.isResumedQuote(q, day)))) {
        vetoes += "缺少有效成交报价，暂不执行，待行情更新后再评估"
    }
    com.ceres.data.status.SecurityStatusStore.lookupRisk(ctx.secid, day)?.let {
        points += "${it.label}：${it.reason}（${it.source}）"
    }

    // ── 激进视角：机会成本 + 突破加速 ──────────────────────────────────────────
    points += if (plan.rating.tone > 0 && trade.action == TradeAction.BUY) {
        "激进：${plan.rating.label}下最贵的是等——若次日放量突破最近阻力，" +
            (stopDist?.let { "止损距离仅 ${fmt(it)}%，用小止损换大空间，错过这一波机会成本高于 ${fmt(it)}% 的风险" }
                ?: "用小仓位试错比空仓等确认更划算")
    } else {
        "激进：不反对谨慎，但要认清代价——${plan.rating.label}期间若放量突破，" +
            "空仓或轻仓会完整错过第一段行情，事后追高的位置更差"
    }

    // ── 保守视角：估值与流动性 + 止损距离 ──────────────────────────────────────
    points += if (pe != null && pe >= 60.0) {
        "保守：PE ${fmt(pe)} 倍已是高估区间，跌的时候不需要理由；" +
            (stopDist?.let { "止损一旦被跳空打穿，实际亏损会大于纸面 ${fmt(it)}%" }
                ?: "而且当前没有可量化的止损位，跳空即无法控制回撤")
    } else if (atrPct != null && atrPct >= RISK_ATR_HIGH) {
        "保守：ATR 占价 ${fmt(atrPct)}%，日内 ±${fmt(atrPct)}% 是常态，止损太近会被噪声扫掉、太远则单笔亏损超预算"
    } else {
        "保守：当前波动 ${atrPct?.let { "ATR 占价 ${fmt(it)}%" } ?: "ATR 不可得"}，" +
            "不是「安全的低波动」，但也谈不上失控；风险主要在方向判断而非波动本身"
    }
    if (stopDist != null && stopDist > RISK_STOP_WIDE) {
        points += "保守：止损距现价 ${fmt(stopDist)}%（>${fmt(RISK_STOP_WIDE)}%），单笔风险偏大，仓位必须相应缩小"
    }

    // ── 中立视角：仓位与纪律 ──────────────────────────────────────────────────
    points += "中立：仓位按「${trade.positionSizing ?: "不超过 2 成"}」执行，" +
        (trade.stopLoss?.let { "跌破 ${fmt(it)} 无条件退出，不因为「再看一天」而移动止损" } ?: "但当前没有可执行止损位，那就先别建仓")

    if (points.size > 5) while (points.size > 5) points.removeAt(points.size - 1)

    // 依据全缺（行情/ATR/止损距离/PE 都没有）时不许判「低」（ai-8）：缺 ≠ 安全。
    // 老写法 `(atrPct ?: 0.0)` `(pe ?: 0.0)` 让三条判据全部为假，落进 else -> LOW。
    val hasBasis = atrPct != null || stopDist != null || pe != null
    if (!hasBasis) {
        points.add(0, "数据不足：现价/ATR/止损距离/PE 一个都没有，本次不评级（这不等于低风险）")
    }
    val level = when {
        vetoes.isNotEmpty() -> RiskLevel.EXTREME
        !hasBasis -> RiskLevel.UNKNOWN
        (atrPct ?: 0.0) >= RISK_ATR_HIGH || (stopDist ?: 0.0) >= RISK_STOP_WIDE -> RiskLevel.HIGH
        (atrPct ?: 0.0) >= 1.5 || (pe ?: 0.0) >= 60.0 -> RiskLevel.MEDIUM
        else -> RiskLevel.LOW
    }

    // 否决理由放最前面，因为它是「结论级」的信息，要点里读不到就等于没写。
    val all = (vetoes.map { "否决：$it" } + points).distinct().take(5)
    return RiskView(level = level, points = all, veto = vetoes.isNotEmpty())
}

// ───────────────────────────────────────────────────────────── 内部工具

private fun round2(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0

/** 强度 → 0..100 的保序饱和映射（见 SCORE_HALF 的理由）。 */
private fun saturate(raw: Double): Int =
    if (raw <= 0.0) 0 else (100.0 * raw / (raw + SCORE_HALF)).roundToInt().coerceIn(0, 99)
