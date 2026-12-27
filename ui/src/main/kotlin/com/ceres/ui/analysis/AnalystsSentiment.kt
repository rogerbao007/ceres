package com.ceres.ui.analysis

import com.ceres.data.Quote
import kotlin.math.abs
import kotlin.math.roundToInt


fun sentimentReport(ctx: AnalysisContext): AnalystReport {
    val env = ctx.environment
    val quote = ctx.quote

    // 数据缺口：涨跌家数拿不到就等于没有情绪面，按中性处理并把权重压下去，

    if (env.total <= 0) {
        return AnalystReport(
            role = AnalystRole.SENTIMENT,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "涨跌家数缺失，情绪面按中性处理",
            evidences = emptyList(),
            weight = 0.2,
            caveats = listOf(NO_DATA),
        )
    }

    val up = env.breadthUp
    val down = env.breadthDown
    val ratio = env.upRatio
    val todayPct = indexMedianPct(env)
    val detailParts = ArrayList<Evidence>(6)
    val caveats = ArrayList<String>(2)
    var score = 0.0

    // —— 1. 涨跌家数比（±45）——
    val breadthScore = (ratio - 0.5) * 2 * 45
    score += breadthScore
    detailParts.add(
        Evidence(
            role = AnalystRole.SENTIMENT,
            title = "涨跌家数比 ${String.format(java.util.Locale.US, "%.2f", ratio)}",
            detail = "上涨 $up 家、下跌 $down 家，涨跌比 ${String.format(java.util.Locale.US, "%.2f", ratio)}；" +
                if (ratio >= 0.5) "多方占优，普涨格局下个股容错率高。" else "空方占优，普跌格局下逆势上涨的个股更稀缺。",
            score = breadthScore.roundToInt().coerceIn(-45, 45),
            metrics = listOf(
                Metric("上涨家数", "$up", if (ratio >= 0.5) 1 else -1),
                Metric("下跌家数", "$down", if (ratio >= 0.5) -1 else 1),
                Metric("涨跌比", String.format(java.util.Locale.US, "%.2f", ratio), toneOf(ratio - 0.5)),
            ),
        )
    )

    // —— 2. 涨停/跌停梯队（±18）——
    val limitSum = env.limitUp + env.limitDown
    if (limitSum > 0) {
        val limitScore = (env.limitUp - env.limitDown).toDouble() / limitSum * 18
        score += limitScore
        detailParts.add(
            Evidence(
                role = AnalystRole.SENTIMENT,
                title = "涨停 ${env.limitUp} 家 / 跌停 ${env.limitDown} 家",
                detail = "涨停 ${env.limitUp} 家、跌停 ${env.limitDown} 家，" +
                    if (env.limitUp >= env.limitDown) "接力情绪尚可，短线资金愿意承担隔夜风险。"
                    else "跌停多于涨停，短线资金在夺门而出，连板高度会被压制。",
                score = limitScore.roundToInt().coerceIn(-18, 18),
                metrics = listOf(
                    Metric("涨停", "${env.limitUp}", if (env.limitUp > 0) 1 else 0),
                    Metric("跌停", "${env.limitDown}", if (env.limitDown > 0) -1 else 0),
                ),
            )
        )
    }

    // —— 3. 量能方向（±8）——
    val (tierText, tier) = amountTier(env.amountYuan)
    if (tier != 0) {
        // 放量要看方向：放量上涨加分，放量下跌扣分；缩量（tier=-1）反之，
        // 因为"下跌还缩量"说明抛压并不急，属于弱平衡。
        val bullish = ratio >= 0.5
        val amountScore = if (bullish) tier * 4.0 else -tier * 4.0
        score += amountScore
        detailParts.add(
            Evidence(
                role = AnalystRole.SENTIMENT,
                title = "两市成交 ${amountText(env.amountYuan)}",
                detail = "两市成交 ${amountText(env.amountYuan)}（$tierText），" +
                    when {
                        bullish && tier > 0 -> "放量上涨说明有增量资金进场，情绪在修复。"
                        !bullish && tier > 0 -> "下跌日反而放量，恐慌盘与止损盘同时涌出，是情绪恶化的确认。"
                        bullish && tier < 0 -> "缩量上涨，追高意愿不足，反弹持续性存疑。"
                        else -> "缩量下跌，抛压不算急，属于弱平衡而非崩塌。"
                    },
                score = amountScore.roundToInt().coerceIn(-8, 8),
                metrics = listOf(Metric("成交额", amountText(env.amountYuan), if (bullish) tier else -tier)),
            )
        )
    }

    // —— 4. 指数同向性（±15）——
    if (env.indices.isNotEmpty()) {
        val idxScore = (todayPct * 5).coerceIn(-15.0, 15.0)
        score += idxScore
        val idxText = env.indices.joinToString("、") { "${it.first} ${pctText(it.second)}" }
        detailParts.add(
            Evidence(
                role = AnalystRole.SENTIMENT,
                title = "指数中位数 ${pctText(todayPct)}",
                detail = "$idxText；三大指数中位数 ${pctText(todayPct)}，" +
                    if (todayPct < -1.0) "属于系统性下跌，个股下跌多半不是自身问题。"
                    else if (todayPct > 1.0) "属于系统性上涨，个股上涨要扣掉 beta 再评估。"
                    else "指数窄幅波动，个股表现更能反映个性。",
                score = idxScore.roundToInt().coerceIn(-15, 15),
                metrics = env.indices.take(3).map { Metric(it.first, pctText(it.second), toneOf(it.second)) },
            )
        )
    }

    // —— 5. 个股相对强弱（±12）——
    if (quote != null && env.indices.isNotEmpty()) {
        val rel = quote.pct - todayPct
        val relScore = (rel * 6).coerceIn(-12.0, 12.0)
        score += relScore
        detailParts.add(
            Evidence(
                role = AnalystRole.SENTIMENT,
                title = "相对强弱 ${pctText(rel)}",
                detail = "${ctx.name} ${pctText(quote.pct)}，跑${if (rel >= 0) "赢" else "输"}指数中位数 " +
                    "${String.format(java.util.Locale.US, "%.2f", abs(rel))} 个百分点，" +
                    if (rel > 1.0) "逆势强度是短线资金关注的信号。" else if (rel < -1.0) "明显弱于大盘，属于被抛弃的一类。" else "与大盘同步，缺乏独立逻辑。",
                score = relScore.roundToInt().coerceIn(-12, 12),
                metrics = listOf(
                    Metric("个股", pctText(quote.pct), toneOf(quote.pct)),
                    Metric("指数中位", pctText(todayPct), toneOf(todayPct)),
                ),
            )
        )
    } else if (quote == null) {
        caveats.add("缺少个股行情，相对强弱一项未计入")
    }

    // —— 冰点 / 过热 的独立备注（不合并进上面那个数字）——
    if (down >= 5000) {
        detailParts.add(
            Evidence(
                role = AnalystRole.SENTIMENT,
                title = "超跌反弹条件",
                detail = "全市场下跌 $down 家属极端超跌区，情绪分已打到冰点；" +
                    "历史上这是短期反弹的常见起点，但需要次日涨停家数回升到 ${(env.limitUp * 2).coerceAtLeast(40)} 家以上才算确认。",
                score = 10,
                metrics = listOf(Metric("下跌家数", "$down", -1), Metric("反弹确认线", "涨停 ≥ ${(env.limitUp * 2).coerceAtLeast(40)}", 1)),
            )
        )
        caveats.add("超跌反弹是「条件」不是「结论」：情绪面同时给了负分与反弹前置条件，两者请看全")
    } else if (env.limitUp >= 80 && ratio >= 0.65) {
        detailParts.add(
            Evidence(
                role = AnalystRole.SENTIMENT,
                title = "情绪过热",
                detail = "涨停 ${env.limitUp} 家、涨跌比 ${String.format(java.util.Locale.US, "%.2f", ratio)}，属于情绪过热区；" +
                    "此时利好兑现往往就是高点，追高的赔率变差。",
                score = -8,
                metrics = listOf(Metric("涨停", "${env.limitUp}", 1), Metric("过热阈值", "涨停 ≥ 80", -1)),
            )
        )
    }

    val finalScore = score.roundToInt().coerceIn(-100, 100)
    val stance = when {
        finalScore >= 15 -> Stance.BULL
        finalScore <= -15 -> Stance.BEAR
        else -> Stance.NEUTRAL
    }

    // 权重：涨跌家数残缺（样本 < 1000 家）时这位分析师说话要小声。
    val weight = when {
        env.total < 1000 -> 0.4
        quote == null -> 0.7
        else -> 0.8
    }
    if (env.total < 1000) caveats.add("涨跌家数样本仅 ${env.total} 家，情绪分可靠性下降")

    val headline = "今日${env.label}，情绪分 $finalScore（${stance.label}）"

    return AnalystReport(
        role = AnalystRole.SENTIMENT,
        stance = stance,
        score = finalScore,
        headline = headline,
        evidences = detailParts,
        weight = weight,
        caveats = caveats,
        source = "本地规则引擎 · 涨跌家数/涨跌停/量能/指数/相对强弱",
    )
}

/** 三大指数的涨幅中位数（偶数个取中间两个的平均）。 */
internal fun indexMedianPct(env: MarketEnvironment): Double {
    if (env.indices.isEmpty()) return 0.0
    val v = env.indices.map { it.second }.sorted()
    val n = v.size
    return if (n % 2 == 1) v[n / 2] else (v[n / 2 - 1] + v[n / 2]) / 2.0
}

internal fun pctText(v: Double): String = "${if (v >= 0) "+" else ""}${String.format(java.util.Locale.US, "%.2f", v)}%"

internal fun toneOf(v: Double): Int = when {
    v > 0.0 -> 1
    v < 0.0 -> -1
    else -> 0
}
