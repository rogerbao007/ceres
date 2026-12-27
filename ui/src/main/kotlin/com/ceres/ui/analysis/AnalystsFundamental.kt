package com.ceres.ui.analysis

import com.ceres.data.FinancialRow
import kotlin.math.abs


private const val FW_GROWTH = 26
private const val FW_ROE = 20
private const val FW_VALUATION = 22
private const val FW_MARGIN = 16
private const val FW_CASH = 14
private const val FW_DEBT = 12

// ── 分档阈值（A 股主板经验值，写在一处便于统一改口径）────────────────────────────────
/** 同比 ±5% 以内视为「基本持平」：A 股单季波动常态。 */
private const val GROW_FLAT = 5.0
/** 同比 20% 以上才算「高增长」：低于这条通常只是基数效应。 */
private const val GROW_STRONG = 20.0
/** 净利同比 -20% 以下算明显恶化。 */
private const val GROW_BAD = -20.0
/** 毛利率 40% 以上算高壁垒，15% 以下算薄利（制造业常态区间）。 */
private const val MARGIN_HIGH = 40.0
private const val MARGIN_LOW = 15.0
/** 毛利率同比变动 ±2 个百分点以上才算趋势，避免四舍五入噪声。 */
private const val MARGIN_TREND_PP = 2.0
/** ROE 15% 是「优秀」的传统门槛（长期复利股的基本盘），8% 是「及格」。 */
private const val ROE_GOOD = 15.0
private const val ROE_OK = 8.0
/** 资产负债率 70% 以上偏重（地产/基建除外，但本模块不做行业豁免），40% 以下算轻。 */
private const val DEBT_HEAVY = 70.0
private const val DEBT_LIGHT = 40.0
/** 经营现金流 ÷ 净利 ≥ 1 说明利润收到了现金，< 0.6 说明利润多在应收/存货里。 */
private const val OCF_GOOD = 1.0
private const val OCF_OK = 0.6
/** PE 绝对档：15 倍以下便宜、30 倍以下合理、60 倍以上偏贵、100 倍以上是「故事定价」。 */
private const val PE_CHEAP = 15.0
private const val PE_FAIR = 30.0
private const val PE_PRICEY = 60.0
private const val PE_EXTREME = 100.0
/** PB 低于 1.2 算破净附近，高于 6 倍需要高 ROE 才撑得住。 */
private const val PB_LOW = 1.2
private const val PB_HIGH = 6.0

fun fundamentalReport(ctx: AnalysisContext): AnalystReport {
    val report = ctx.financials
    val q = ctx.quote
    val rows = report?.rows.orEmpty()
    val src = report?.source ?: "未知源"

    // 财报整体缺失：这不是「中性」，是「这一维没有东西可看」——权重归零，并说清楚缺的是什么。
    if (rows.isEmpty()) {
        return AnalystReport(
            role = AnalystRole.FUNDAMENTAL,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "该数据源未提供财报数据，基本面按中性处理",
            weight = 0.0,
            caveats = listOf(
                "该数据源未提供财报数据",
                "估值只做提示、不进总分：${valuationHint(q)}",
            ),
            source = "本地规则引擎 · 财报",
        )
    }

    val caveats = ArrayList<String>()
    val book = Ledger()
    val latest = rows[0]
    val prev = rows.getOrNull(1)

    // ── 上年同期 ────────────────────────────────────────────────────────────
    // 同比必须对「同一个月/季度」，否则 Q3 和半年报比就是错的。拿不到上年同期时退回上一报告期，
    // 并把「这是环比不是同比」写进 caveat——宁可说清口径，也不悄悄换掉含义。
    val lastYear: FinancialRow? = rememberYearAgo(rows, latest)
    val baseForYoY: FinancialRow? = lastYear ?: prev
    val yoyLabel: String = if (lastYear != null) "同比" else "较上期"
    if (lastYear == null && prev != null) {
        caveats += "缺上年同期报告期，成长性改用「${prev.period} → ${latest.period}」的环比口径"
    }

    // ── 1. 成长：营收 + 净利 ────────────────────────────────────────────────
    val revYoY = growth(latest.revenue, baseForYoY?.revenue)
    val npYoY = growth(latest.netProfit, baseForYoY?.netProfit)
    if (revYoY == null && npYoY == null) {
        caveats += "营收与净利均未披露，成长性这一维无法判断"
    } else {
        // 净利定方向、营收做佐证：增收不增利和增利不增收是两种完全不同的故事。
        val npPart = npYoY?.let { g ->
            when {
                g >= 50.0 -> 62
                g >= GROW_STRONG -> 48
                g >= GROW_FLAT -> 26
                g >= 0.0 -> 10
                g >= GROW_BAD -> -22
                g >= -50.0 -> -45
                else -> -68
            }
        } ?: 0
        val revPart = revYoY?.let { g ->
            when {
                g >= GROW_STRONG -> 18
                g >= GROW_FLAT -> 9
                g >= 0.0 -> 2
                g >= -10.0 -> -8
                else -> -20
            }
        } ?: 0
        val s = (npPart + revPart).coerceIn(-100, 100)
        val revKnown = revYoY != null
        // 营收缺失 ≠ 营收已知的弱（ai-6）：以前 `revYoY ?: 0.0` 让"未披露"落进
        // `npYoY >= GROW_STRONG -> "利润高增但营收跟不上"`，等于拿缺失去证"跟不上"。
        // 现在营收未披露时只说清方向、并把"无法判断是否同步"写进标题，不编因果。
        if (!revKnown) caveats += "营收未披露，成长性只按净利判断（不评「营收是否同步」）"
        val title = when {
            npYoY == null -> "净利未披露，只看营收${if ((revYoY ?: 0.0) >= GROW_FLAT) "增长" else "收缩"}"
            !revKnown && npYoY >= GROW_STRONG -> "利润高增（营收未披露，无法判断是否同步）"
            !revKnown && npYoY >= GROW_FLAT -> "利润稳增（营收未披露）"
            !revKnown && npYoY >= 0.0 -> "净利基本持平（营收未披露）"
            !revKnown && npYoY >= GROW_BAD -> "利润下滑（营收未披露）"
            !revKnown -> "利润大幅下滑（营收未披露）"
            npYoY >= GROW_STRONG && (revYoY ?: 0.0) >= GROW_FLAT -> "营收净利双增长"
            npYoY >= GROW_STRONG -> "利润高增但营收跟不上"
            npYoY >= GROW_FLAT -> "业绩稳增"
            npYoY >= 0.0 && (revYoY ?: 0.0) < -GROW_FLAT -> "增收不增利"
            npYoY >= 0.0 -> "业绩基本持平"
            npYoY >= GROW_BAD -> "利润下滑"
            else -> "利润大幅下滑"
        }
        book.add(
            FW_GROWTH,
            Evidence(
                role = AnalystRole.FUNDAMENTAL,
                title = title,
                detail = "${latest.period} 营收 ${yuanAbs(latest.revenue)}" +
                    (revYoY?.let { "（$yoyLabel ${signedPct(it)}）" } ?: "（未披露）") +
                    "，净利 ${yuanAbs(latest.netProfit)}" +
                    (npYoY?.let { "（$yoyLabel ${signedPct(it)}）" } ?: "（未披露）") +
                    "；口径：$src",
                score = s,
                metrics = listOfNotNull(
                    revYoY?.let { Metric("营收$yoyLabel", signedPct(it), tone = tone(it)) },
                    npYoY?.let { Metric("净利$yoyLabel", signedPct(it), tone = tone(it)) },
                ),
            ),
        )
    }

    // ── 2. 毛利率：水平 + 趋势 ──────────────────────────────────────────────
    run {
        val gm = latest.grossMargin
        val gmBase = baseForYoY?.grossMargin
        if (gm == null) {
            caveats += "毛利率未披露，定价权这一维无法判断"
        } else {
            val level = when {
                gm >= MARGIN_HIGH -> 30
                gm >= 25.0 -> 18
                gm >= MARGIN_LOW -> 6
                gm >= 8.0 -> -14
                else -> -30
            }
            val delta = if (gmBase != null) gm - gmBase else null
            val trend = when {
                delta == null -> 0
                delta >= MARGIN_TREND_PP -> 20
                delta > 0.0 -> 8
                delta <= -MARGIN_TREND_PP -> -22
                else -> -8
            }
            book.add(
                FW_MARGIN,
                Evidence(
                    role = AnalystRole.FUNDAMENTAL,
                    title = when {
                        gm >= MARGIN_HIGH && (delta ?: 0.0) >= 0 -> "高毛利且稳中有升"
                        gm >= MARGIN_HIGH -> "高毛利但开始回落"
                        gm < MARGIN_LOW && (delta ?: 0.0) < 0 -> "薄利且继续被压缩"
                        else -> "毛利率 ${fmt(gm)}%"
                    },
                    detail = "毛利率 ${fmt(gm)}%" +
                        (delta?.let { "，$yoyLabel 变动 ${signedPp(it)}（${fmt(gmBase!!)}% → ${fmt(gm)}%）" }
                            ?: "，缺上期值无法看趋势") +
                        "；${if (gm >= MARGIN_HIGH) "属于高壁垒区间" else if (gm < MARGIN_LOW) "属于薄利区间，成本波动敏感" else "处于常态区间"}",
                    score = (level + trend).coerceIn(-100, 100),
                    metrics = listOfNotNull(
                        Metric("毛利率", "${fmt(gm)}%"),
                        delta?.let { Metric("${yoyLabel}变动", signedPp(it), tone = tone(it)) },
                    ),
                ),
            )
        }
    }

    // ── 3. ROE：水平 + 趋势 ─────────────────────────────────────────────────
    run {
        val roe = latest.roe
        val roeBase = baseForYoY?.roe
        if (roe == null) {
            caveats += "ROE 未披露，股东回报这一维无法判断"
        } else {
            val delta = if (roeBase != null) roe - roeBase else null
            val level = when {
                roe >= 25.0 -> 46
                roe >= ROE_GOOD -> 34
                roe >= ROE_OK -> 12
                roe >= 0.0 -> -10
                roe >= -10.0 -> -40
                else -> -60
            }
            val trend = when {
                delta == null -> 0
                delta >= 3.0 -> 18
                delta > 0.0 -> 6
                delta <= -3.0 -> -20
                else -> -6
            }
            book.add(
                FW_ROE,
                Evidence(
                    role = AnalystRole.FUNDAMENTAL,
                    title = when {
                        roe >= ROE_GOOD && (delta ?: 0.0) >= 0 -> "ROE 优秀且未见衰减"
                        roe >= ROE_GOOD -> "ROE 仍高但在下降"
                        roe >= ROE_OK -> "ROE 及格"
                        roe >= 0.0 -> "ROE 偏低"
                        else -> "ROE 为负（亏损）"
                    },
                    detail = "ROE ${fmt(roe)}%" +
                        (delta?.let { "，$yoyLabel 变动 ${signedPp(it)}" } ?: "") +
                        "；${roeLevelNote(roe)}",
                    score = (level + trend).coerceIn(-100, 100),
                    metrics = listOfNotNull(
                        Metric("ROE", "${fmt(roe)}%", tone = tone(roe)),
                        delta?.let { Metric("${yoyLabel}变动", signedPp(it), tone = tone(it)) },
                    ),
                ),
            )
        }
    }

    // ── 4. 资产负债率：只罚不奖 ─────────────────────────────────────────────
    run {
        val debt = latest.debtRatio
        if (debt == null) {
            caveats += "资产负债率未披露，杠杆风险无法核验"
        } else {
            // 负债率高不代表危险（银行/地产天生高杠杆），但没有行业信息时只能按通用档扣分，
            // 且**从不因为「负债率低」加正分**——低负债只是没风险，不是优点。
            val s = when {
                debt >= 85.0 -> -45
                debt >= DEBT_HEAVY -> -25
                debt >= 60.0 -> -8
                debt >= DEBT_LIGHT -> 0
                else -> 6
            }
            book.add(
                FW_DEBT,
                Evidence(
                    role = AnalystRole.FUNDAMENTAL,
                    title = when {
                        debt >= DEBT_HEAVY -> "杠杆偏高"
                        debt >= 60.0 -> "杠杆略高"
                        debt >= DEBT_LIGHT -> "杠杆正常"
                        else -> "杠杆很低"
                    },
                    detail = "资产负债率 ${fmt(debt)}%" +
                        if (debt >= DEBT_HEAVY) "，高于 ${fmt(DEBT_HEAVY)}% 的通用警戒线（银行/地产等行业天生高杠杆，本模块不做行业豁免）" else "（通用口径，未做行业豁免）",
                    score = s,
                    metrics = listOf(Metric("资产负债率", "${fmt(debt)}%", tone = if (debt >= DEBT_HEAVY) -1 else 0)),
                ),
            )
        }
    }

    // ── 5. 经营现金流 ÷ 净利：利润含金量 ────────────────────────────────────
    run {
        val ocf = latest.ocf
        val np = latest.netProfit
        when {
            ocf == null -> caveats += "经营现金流未披露，利润含金量无法校验"
            np == null -> caveats += "净利未披露，现金流占比无法计算（只报绝对值 ${yuan(ocf)}）"
            np <= 0.0 -> {
                // 亏损时比值没有意义：负÷负会算出「+0.8」这种看着健康的数，会误导。
                val s = if (ocf >= 0) 12 else -35
                book.add(
                    FW_CASH,
                    Evidence(
                        role = AnalystRole.FUNDAMENTAL,
                        title = if (ocf >= 0) "亏损但现金流为正" else "亏损且现金流出",
                        detail = "净利 ${yuan(np)}（亏损，比值口径不适用），经营现金流 ${yuan(ocf)}；" +
                            if (ocf >= 0) "靠非经常项或折旧回血，属于「还能撑」不是「变好」" else "现金也在流出，压力实打实",
                        score = s,
                        metrics = listOf(
                            Metric("经营现金流", yuan(ocf), tone = if (ocf >= 0) 1 else -1),
                            Metric("净利", yuan(np), tone = -1),
                        ),
                    ),
                )
                caveats += "净利为负，现金流/净利比值不适用，已改用绝对值判断"
            }
            else -> {
                val ratio = ocf / np
                val s = when {
                    ratio >= 1.5 -> 46
                    ratio >= OCF_GOOD -> 34
                    ratio >= OCF_OK -> 12
                    ratio >= 0.0 -> -16
                    ratio >= -0.5 -> -38
                    else -> -58
                }
                book.add(
                    FW_CASH,
                    Evidence(
                        role = AnalystRole.FUNDAMENTAL,
                        title = when {
                            ratio >= OCF_GOOD -> "利润收到了现金"
                            ratio >= OCF_OK -> "现金流基本匹配利润"
                            ratio >= 0.0 -> "利润多在应收/存货里"
                            else -> "利润为正但现金流为负"
                        },
                        detail = "经营现金流 ${yuan(ocf)} ÷ 净利 ${yuan(np)} = ${fmt(ratio)} 倍" +
                            "；${if (ratio >= OCF_GOOD) "含金量合格" else "含金量不足，注意应收与存货"}",
                        score = s,
                        metrics = listOf(
                            Metric("现金流/净利", "${fmt(ratio)}倍", tone = tone(ratio - 1.0)),
                            Metric("经营现金流", yuan(ocf), tone = tone(ocf)),
                        ),
                    ),
                )
            }
        }
    }

    // ── 6. 估值：绝对档（不是历史分位，文案必须说清楚）──────────────────────
    var valuationScore = 0
    run {
        val pe = q?.pe?.takeIf { it > 0 }
        val pb = q?.pb?.takeIf { it > 0 }
        val capText = q?.marketCap?.takeIf { it > 0 }?.let { "总市值 ${yuanAbs(it)}" }
        when {
            pe == null && pb == null -> {
                caveats += "PE/PB 均不可得（含 tdx 静态 PE 被置 0 的情况），估值这一维跳过"
            }
            else -> {
                // PE 是主判据；PB 只在 PE 缺失或极端时补位（周期股 PE 失真，PB 更可靠）。
                val peScore = pe?.let {
                    when {
                        it <= PE_CHEAP -> 40
                        it <= 25.0 -> 22
                        it <= PE_FAIR -> 4
                        it <= PE_PRICEY -> -18
                        it <= PE_EXTREME -> -34
                        else -> -50
                    }
                } ?: 0
                val pbScore = pb?.let {
                    when {
                        it <= PB_LOW -> 16
                        it <= 2.5 -> 6
                        it <= PB_HIGH -> -6
                        else -> -20
                    }
                } ?: 0
                valuationScore = (peScore + pbScore).coerceIn(-100, 100)
                book.add(
                    FW_VALUATION,
                    Evidence(
                        role = AnalystRole.FUNDAMENTAL,
                        title = when {
                            pe == null -> "PE 不可得，按 PB 判断估值"
                            pe <= PE_CHEAP -> "PE 处于低绝对档"
                            pe <= PE_FAIR -> "PE 处于合理档"
                            pe <= PE_PRICEY -> "PE 偏贵"
                            else -> "PE 处于极端档"
                        },
                        detail = buildString {
                            append("PE(TTM) ")
                            append(pe?.let { "${fmt(it)} 倍" } ?: "不可得（tdx 静态 PE 一律置 0，统一用 TTM）")
                            append("，PB ")
                            append(pb?.let { "${fmt(it)} 倍" } ?: "不可得")
                            capText?.let { append("，$it") }
                            append("；这是**绝对档**判断（15/30/60/100 倍四档），不是历史分位也不是同业分位——")
                            append("本模块拿不到单只股票的历史 PE 序列与行业中位数")
                        },
                        score = valuationScore,
                        metrics = listOfNotNull(
                            pe?.let { Metric("PE(TTM)", "${fmt(it)}倍", tone = tone(PE_FAIR - it)) },
                            pb?.let { Metric("PB", "${fmt(it)}倍", tone = tone(2.5 - it)) },
                        ),
                    ),
                )
            }
        }
    }
    if (q?.pe != null && q.pe <= 0) {
        caveats += "PE 为 0 表示该源未提供（tdx 静态 PE 一律置 0、统一 TTM），不是「零倍市盈率」"
    }

    if (book.isEmpty) {
        // 有财报对象但每一维都拿不到值：照样不能编结论。
        return AnalystReport(
            role = AnalystRole.FUNDAMENTAL,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "财报行存在但关键字段全为空，基本面按中性处理",
            weight = 0.0,
            caveats = caveats.distinct(),
            source = "本地规则引擎 · 财报",
        )
    }

    val score = book.score
    val stance = stanceOf(score)
    val strongest = book.strongest()
    val weakest = book.evidences().minByOrNull { it.score }
    val headline = buildString {
        append(strongest.title)
        if (stance != Stance.NEUTRAL) {
            append("：")
            append(strongest.metrics.firstOrNull()?.let { "${it.label} ${it.value}" } ?: strongest.detail.take(24))
        }
        val w = weakest?.takeIf { it.score < 0 && it !== strongest }
        if (w != null) {
            append("；")
            append(w.title)
            append("（")
            append(w.metrics.firstOrNull()?.let { "${it.label} ${it.value}" } ?: "见明细")
            append("）")
        }
    }

    return AnalystReport(
        role = AnalystRole.FUNDAMENTAL,
        stance = stance,
        score = score,
        headline = headline,
        evidences = book.evidences(),
        // 财报维度最硬（有审计、有单位），但港美股/部分源缺项多，所以权重随证据条数打折。
        weight = if (book.evidences().size >= 5) 1.0 else 0.8,
        caveats = caveats.distinct(),
        source = "本地规则引擎 · 财报（$src，${rows.size} 期）",
    )
}

// ───────────────────────────────────────────────────────────── 内部工具

/** 上年同期：按报告期字符串回退一年；对不上就返回 null（调用方退回环比）。 */
private fun rememberYearAgo(rows: List<FinancialRow>, latest: FinancialRow): FinancialRow? {
    val target = priorYearPeriod(latest.period) ?: return null
    return rows.firstOrNull { it.period == target }
}

/**
 * 上年同期：把报告期里的四位年份 −1，其余原样保留。
 * 支持 "2025-09-30" / "2025-Q4" / "2025Q3" / "2025/09/30" 这些常见格式；
 * 只有年份、或格式里年份不在开头时返回 null（调用方退回环比，并写 caveat 说明口径变了）。
 */
private fun priorYearPeriod(period: String): String? {
    val m = Regex("""^(\d{4})(.+)$""").matchEntire(period.trim()) ?: return null
    val rest = m.groupValues[2]
    if (rest.isBlank()) return null
    return "${m.groupValues[1].toInt() - 1}$rest"
}

/**
 * 同比（%）。基数为 0 或负数时**不给百分比**：从 -1 亿到 +1 亿算出来是 -200%，读者会误判幅度。
 * 返回 null 交给调用方写成「不可比」。
 */
private fun growth(now: Double?, before: Double?): Double? {
    if (now == null || before == null) return null
    if (before <= 0.0) return null
    return (now - before) / before * 100.0
}

private fun roeLevelNote(roe: Double): String = when {
    roe >= 25.0 -> "长期 25% 以上属于顶级盈利质量"
    roe >= ROE_GOOD -> "高于 15% 的优秀线"
    roe >= ROE_OK -> "在 8%~15% 的常态区间"
    roe >= 0.0 -> "低于 8%，回报偏薄"
    else -> "净资产在缩水"
}

private fun valuationHint(q: com.ceres.data.Quote?): String {
    val pe = q?.pe?.takeIf { it > 0 } ?: return "PE 不可得（tdx 静态 PE 一律置 0，统一 TTM）"
    return when {
        pe <= PE_CHEAP -> "PE ${fmt(pe)} 倍，绝对档偏便宜"
        pe <= PE_FAIR -> "PE ${fmt(pe)} 倍，绝对档合理"
        pe <= PE_PRICEY -> "PE ${fmt(pe)} 倍，绝对档偏贵"
        else -> "PE ${fmt(pe)} 倍，绝对档极端"
    }
}

private fun tone(v: Double): Int = when {
    v > 0.0 -> 1
    v < 0.0 -> -1
    else -> 0
}

private fun signedPct(v: Double): String = String.format(java.util.Locale.US, "%+.1f%%", v)

private fun signedPp(v: Double): String = String.format(java.util.Locale.US, "%+.1f 个百分点", v)
