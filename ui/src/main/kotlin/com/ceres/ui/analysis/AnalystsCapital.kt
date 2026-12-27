package com.ceres.ui.analysis

import com.ceres.data.Capital
import com.ceres.data.VolumeUnit
import com.ceres.ui.component.isShareUnit
import com.ceres.data.LimitState
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import kotlin.math.abs
import kotlin.math.roundToInt


private const val CW_MAIN = 30
private const val CW_STRUCT = 22
private const val CW_VOLUME = 16
private const val CW_ORDER = 12
private const val CW_BOOK = 10
private const val CW_TURNOVER = 10
private const val CW_LIMIT = 14

fun capitalReport(ctx: AnalysisContext): AnalystReport {
    val capital: Capital? = ctx.capital
    // 港美个股的量是股（见 Common.kt 的 isShareUnit）：盘口/成交写「手」会差 100 倍
    val sh = if (isShareUnit(ctx.secid)) VolumeUnit.SHARES else VolumeUnit.HANDS
    if (capital == null) {
        return AnalystReport(
            role = AnalystRole.CAPITAL,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "没有资金流数据，资金面按中性处理",
            weight = 0.0,
            caveats = listOf(
                "没有主力资金流数据（该接口只服务 A 股：港股/美股/期货/部分指数不提供），资金面不参与加权",
                NO_DATA,
            ),
            source = "本地规则引擎 · 资金流",
        )
    }
    val q: Quote? = ctx.quote
    val bars = ctx.bars.chronological()
    val caveats = ArrayList<String>()
    val book = Ledger()

    // 成交额做分母：资金流是「净额」，只有除以当日成交额才知道这个数字算大还是小。
    // quote 缺的时候退回最后一根 K 线的 amount（收盘后才有的口径，写进 caveat）。
    val amount = q?.amount?.takeIf { it > 0 } ?: bars.lastOrNull()?.amount?.takeIf { it > 0 } ?: 0.0
    if (amount <= 0) caveats += "当日成交额缺失，净流入只能看绝对值、无法算占比"

    // ── 1. 主力净流入强度 ──────────────────────────────────────────────────────────────
    run {
        val main = capital.mainNet
        val hasRatio = amount > 0
        val ratio = if (hasRatio) main / amount * 100.0 else 0.0
        // 分档依据：A 股主力净流入占成交额 5% 以上就算「明显」，10% 以上多为涨停/异动日的极端值，
        // 所以 1.5% / 4% / 8% 三个台阶分别对应「略有」「明显」「极端」。
        val s = if (amount > 0) {
            val a = abs(ratio)
            val mag = when {
                a >= 8.0 -> 40
                a >= 4.0 -> 30
                a >= 1.5 -> 18
                a > 0.0 -> 8
                else -> 0
            }
            if (main >= 0) mag else -mag
        } else {
            // 没有分母就只能按绝对额量级给一个保守分（10 亿以上算大）
            when {
                main >= 5e8 -> 20
                main > 0 -> 8
                main <= -5e8 -> -20
                main < 0 -> -8
                else -> 0
            }
        }
        book.add(
            CW_MAIN,
            Evidence(
                role = AnalystRole.CAPITAL,
                // 成交额缺失时 ratio 恒 0，标题却落进 `else -> "主力资金基本持平"`（ai-7）：
                // 零分母被读成"资金确实持平"，而同段打分明明在按绝对额给 ±20 分。
                // 缺分母就只按绝对额说方向，并明写"占比算不了"。
                title = when {
                    !hasRatio -> when {
                        main >= 5e8 -> "主力大幅净流入（成交额缺失，未算占比）"
                        main > 0 -> "主力净流入（成交额缺失，未算占比）"
                        main <= -5e8 -> "主力大幅净流出（成交额缺失，未算占比）"
                        main < 0 -> "主力净流出（成交额缺失，未算占比）"
                        else -> "主力净流入为零（成交额缺失，强弱不可判）"
                    }
                    ratio >= 4.0 -> "主力大幅净流入"
                    ratio >= 1.5 -> "主力净流入"
                    ratio > 0.0 -> "主力小幅净流入"
                    ratio <= -4.0 -> "主力大幅净流出"
                    ratio <= -1.5 -> "主力净流出"
                    ratio < 0.0 -> "主力小幅净流出"
                    else -> "主力资金基本持平"
                },
                detail = "主力净流入 ${yuan(capital.mainNet)}" +
                    (if (hasRatio) "，占当日成交额 ${fmt(abs(ratio))}%" else "，当日成交额缺失（占比算不了）") +
                    "；超大单 ${yuan(capital.superNet)}、大单 ${yuan(capital.largeNet)}、中单 ${yuan(capital.mediumNet)}、" +
                    "小单 ${yuan(capital.smallNet)}。口径：${capital.source}",
                score = s.coerceIn(-100, 100),
                metrics = listOfNotNull(
                    Metric("主力净流入", yuan(capital.mainNet), tone = sign(ratio)),
                    if (hasRatio) Metric("占成交额", "${fmt(abs(ratio))}%", tone = sign(ratio)) else null,
                ),
            ),
        )
    }

    // ── 2. 分档结构：谁在买（超大单 = 机构/大资金，小单 = 散户）────────────────────────
    run {
        val big = capital.superNet + capital.largeNet
        val retail = capital.mediumNet + capital.smallNet
        val dominatedBySuper = abs(capital.superNet) >= abs(capital.largeNet)
        val mainUp = capital.mainNet >= 0
        val opposite = if (mainUp) retail < 0 else retail > 0
        var s = if (mainUp) 14 else -14
        if (opposite) s += if (mainUp) 8 else -8   // 主力买、中小单卖：筹码在集中
        if (dominatedBySuper) s += if (mainUp) 6 else -6   // 超大单主导比大单主导更「硬」
        val who = when {
            mainUp && dominatedBySuper -> "超大单主导流入"
            mainUp -> "大单主导流入"
            dominatedBySuper -> "超大单主导流出"
            else -> "大单主导流出"
        }
        book.add(
            CW_STRUCT,
            Evidence(
                role = AnalystRole.CAPITAL,
                title = if (mainUp) "筹码向大单集中" else "筹码由大单派发",
                detail = "$who：超大单 ${yuan(capital.superNet)}、大单 ${yuan(capital.largeNet)} 合计 ${yuan(big)}；" +
                    "中小单合计 ${yuan(retail)}（${if (opposite) "与主力反向，典型换手" else "与主力同向"}）",
                score = s.coerceIn(-100, 100),
                metrics = listOfNotNull(
                    Metric("超大单", yuan(capital.superNet), tone = sign(capital.superNet)),
                    Metric("中小单合计", yuan(retail), tone = if (opposite) -sign(capital.superNet) else 0),
                ),
            ),
        )
    }

    // ── 3. 量能：今日 vs 前 5 日均量（与涨跌配合）────────────────────────────────────────
    run {
        val vols = bars.map { it.volume }
        val n = bars.size
        val prev5 = (n - 6 until n - 1).mapNotNull { i -> if (i >= 0) vols[i] else null }
        val todayVol = q?.volume?.takeIf { it > 0 } ?: bars.lastOrNull()?.volume ?: 0.0
        if (prev5.size >= 3 && todayVol > 0) {
            val avg5 = prev5.average()
            val ratio = if (avg5 > 0) todayVol / avg5 else 1.0
            val up = (q?.change ?: (bars.lastOrNull()?.let { it.close - it.open } ?: 0.0)) >= 0
            val s = when {
                up && ratio >= 1.5 -> 16
                up && ratio >= 1.1 -> 10
                up && ratio < 0.8 -> -6
                !up && ratio >= 1.5 -> -16
                !up && ratio >= 1.1 -> -10
                !up && ratio < 0.8 -> 8
                else -> 0
            }
            book.add(
                CW_VOLUME,
                Evidence(
                    role = AnalystRole.CAPITAL,
                    title = when {
                        up && ratio >= 1.5 -> "放量配合上涨"
                        up && ratio < 0.8 -> "缩量上涨，增量资金不足"
                        !up && ratio >= 1.5 -> "放量下跌，出货特征"
                        !up && ratio < 0.8 -> "缩量回踩，抛压有限"
                        else -> "量能与 5 日均值相当"
                    },
                    detail = "今日成交 ${hands(todayVol, sh)}，为前 5 日均量（${hands(avg5, sh)}）的 ${fmt(ratio)} 倍，" +
                        "当日${if (up) "上涨" else "下跌"}；换手 ${if ((q?.turnover ?: 0.0) > 0) "${fmt(q!!.turnover)}%" else "—"}",
                    score = s.coerceIn(-100, 100),
                    metrics = listOf(
                        Metric("量能倍数", "${fmt(ratio)}×", tone = if (ratio >= 1.5) 1 else if (ratio < 0.8) -1 else 0),
                        Metric("成交量", hands(todayVol, sh)),
                    ),
                ),
            )
        } else {
            caveats += "前 5 日成交量不全，量能维度已跳过"
        }
    }

    // ── 4. 内外盘（主动买 / 主动卖）─────────────────────────────────────────────────────
    run {
        val partial = q?.partialFields ?: emptySet()
        // 骨架/部分源可能没存这些字段：此时 0 是占位，不是"内外盘确实为 0"，不能当真实资金数据用。
        val flowPartial = q != null && (
            Quote.FIELD_INSIDE_VOLUME in partial || Quote.FIELD_OUTSIDE_VOLUME in partial
            )
        val entrustMissing = q != null && Quote.FIELD_ENTRUST_RATIO in partial
        val inV = q?.insideVolume ?: 0.0
        val outV = q?.outsideVolume ?: 0.0
        if (flowPartial) {
            caveats += "内外盘字段未包含在本帧（骨架未存或源未给），不能按 0 判资金，内外盘维度已跳过"
        } else if (inV + outV > 0) {
            val outRatio = outV / (inV + outV)
            // 外盘占比 0.55 以上算主动买占优；线性映射到 ±24 分再按 12 权重计入
            val s = (((outRatio - 0.5) * 240.0).roundToInt()).coerceIn(-24, 24)
            book.add(
                CW_ORDER,
                Evidence(
                    role = AnalystRole.CAPITAL,
                    title = if (outRatio >= 0.55) "主动买盘占优" else if (outRatio <= 0.45) "主动卖盘占优" else "主动买卖均衡",
                    detail = "外盘（主动买）${hands(outV, sh)}、内盘（主动卖）${hands(inV, sh)}，外盘占比 ${fmt(outRatio * 100)}%；" +
                        "委比 ${if (!entrustMissing && (q?.entrustRatio ?: 0.0) != 0.0) fmt(q!!.entrustRatio) + "%" else "—"}",
                    score = s,
                    metrics = listOf(
                        Metric("外盘占比", "${fmt(outRatio * 100)}%", tone = if (outRatio >= 0.55) 1 else if (outRatio <= 0.45) -1 else 0),
                        Metric("内盘", hands(inV, sh)),
                    ),
                ),
            )
        } else {
            caveats += "该数据源未提供内外盘拆分（HTTP 源只有通达信 7709 快照给），内外盘维度已跳过"
        }
    }

    // ── 5. 盘口委比：五档挂单量加权（越近档位权重越大）──────────────────────────────────
    run {
        val bk: OrderBook? = ctx.detail?.book
        if (bk != null && bk.bids.isNotEmpty() && bk.asks.isNotEmpty()) {
            // 近档更容易成交，权重 5/4/3/2/1；远端挂单可以随时撤，因此不计满额
            fun weighted(levels: List<com.ceres.data.BookLevel>): Double {
                var sum = 0.0
                levels.take(5).forEachIndexed { i, lv -> sum += lv.volume * (5 - i) }
                return sum
            }
            val bidW = weighted(bk.bids)
            val askW = weighted(bk.asks)
            val total = bidW + askW
            // 一侧几乎为空时不作方向依据：实拍茅台收盘快照「买一 2342 手 / 卖一 2 手」，
            // 算术委比 99.66% 看着像涨停排队，其实只是另一侧没挂单了。这种情况只留 1/4 权重。
            val thinSide = bidW > 0 && askW > 0 && minOf(bidW, askW) < maxOf(bidW, askW) * 0.05
            if (thinSide) caveats += "盘口一侧挂单极薄（多为收盘/延时快照），委比只作弱参考"
            if (total > 0) {
                val ratio = (bidW - askW) / total * 100.0
                val raw = (ratio / 100.0 * 20.0).roundToInt().coerceIn(-20, 20)
                val s = if (thinSide) raw / 4 else raw
                book.add(
                    CW_BOOK,
                    Evidence(
                        role = AnalystRole.CAPITAL,
                        title = if (ratio >= 15) "买盘挂单厚" else if (ratio <= -15) "卖盘挂单厚" else "买卖挂单相当",
                        detail = "五档买盘加权 ${hands(bidW, sh)}、卖盘加权 ${hands(askW, sh)}，加权委比 ${fmt(ratio)}%；" +
                            "买一 ${hands(bk.bids.firstOrNull()?.volume, sh)} / 卖一 ${hands(bk.asks.firstOrNull()?.volume, sh)}",
                        score = s,
                        metrics = listOf(
                            Metric("加权委比", "${fmt(ratio)}%", tone = if (ratio > 0) 1 else if (ratio < 0) -1 else 0),
                        ),
                    ),
                )
            }
        } else {
            caveats += "五档盘口为空（指数/停牌或该源不提供），委比维度已跳过"
        }
    }

    // ── 6. 换手率：只说明活跃度，过热反而扣分 ──────────────────────────────────────────
    run {
        val t = q?.turnover ?: 0.0
        // 换手率必须按市值分档看：茅台 0.54% 对应近百亿成交（市值 1.8 万亿），是常态；
        // 同样的 0.54% 放在 50 亿小票上就是没人交易。固定 1% 门槛会把大盘股全判成「流动性差」。
        val cap = q?.marketCap ?: 0.0
        val tier = when {
            cap >= 5_000e8 -> Triple(0.2, 0.6, 3.0)    // ≥5000 亿
            cap >= 1_000e8 -> Triple(0.4, 1.5, 8.0)    // 1000–5000 亿
            cap >= 200e8 -> Triple(1.0, 5.0, 15.0)     // 200–1000 亿
            else -> Triple(2.0, 10.0, 25.0)            // <200 亿（含未知市值时按最活跃档处理）
        }
        if (t > 0) {
            val s = when {
                t >= tier.third -> -6   // 换手过高：短线博弈盘占比过大
                t >= tier.second * 0.7 -> 2
                t >= tier.first -> 6     // 落在该市值档的健康区间
                else -> -6               // 低于本档清淡线
            }
            book.add(
                CW_TURNOVER,
                Evidence(
                    role = AnalystRole.CAPITAL,
                    title = when {
                        t >= tier.third -> "换手过热"
                        t >= tier.second * 0.7 -> "换手活跃"
                        t >= tier.first -> "换手健康"
                        else -> "流动性偏弱"
                    },
                    detail = "当日换手率 ${fmt(t)}%（市值 ${if (cap > 0) yuanAbs(cap) else "未知"} 档，" +
                        "健康区间 ${fmt(tier.first)}%–${fmt(tier.second)}%）；" + when {
                        t >= tier.third -> "高于本档过热线 ${fmt(tier.third)}%，短线博弈盘占比过大"
                        t >= tier.second * 0.7 -> "高于健康区间，短线资金参与度高"
                        t >= tier.first -> "落在本档健康区间，主力有进出的空间"
                        else -> "低于本档清淡线 ${fmt(tier.first)}%，增量资金不足"
                    },
                    score = s,
                    // tone 必须跟同一套分档走：之前用固定 3%/1% 判 tone，会出现「标题写换手健康、角标却是绿」的矛盾
                    metrics = listOf(
                        Metric(
                            "换手率", "${fmt(t)}%",
                            tone = when {
                                t >= tier.third -> -1
                                t >= tier.first -> 1
                                else -> -1
                            },
                        ),
                    ),
                ),
            )
        } else {
            caveats += "换手率缺失（指数或停牌），换手维度已跳过"
        }
    }

    // ── 7. 涨跌停封单：只在封板当天出现，信息量极大 ────────────────────────────────────
    run {
        val ls = q?.limitState ?: LimitState.NONE
        if (ls != LimitState.NONE) {
            val up = ls == LimitState.UP
            val seal = if (up) ctx.detail?.book?.bids?.firstOrNull()?.volume else ctx.detail?.book?.asks?.firstOrNull()?.volume
            book.add(
                CW_LIMIT,
                Evidence(
                    role = AnalystRole.CAPITAL,
                    title = if (up) "涨停封板" else "跌停封板",
                    detail = if (up) {
                        "涨停价 ${fmt(q!!.limitUp)}，盘口买一 ${hands(seal, sh)} 排队；封板期间成交额 ${yuanAbs(amount)}，" +
                            "主力净流入 ${yuan(capital.mainNet)}"
                    } else {
                        "跌停价 ${fmt(q!!.limitDown)}，盘口卖一 ${hands(seal, sh)} 压单；封板期间成交额 ${yuanAbs(amount)}，" +
                            "主力净流入 ${yuan(capital.mainNet)}"
                    },
                    score = if (up) 18 else -18,
                    metrics = listOfNotNull(
                        Metric(if (up) "涨停价" else "跌停价", fmt(if (up) q!!.limitUp else q!!.limitDown), tone = if (up) 1 else -1),
                        seal?.let { Metric("封单", hands(it, sh), tone = if (up) 1 else -1) },
                    ),
                ),
            )
        }
    }

    if (book.isEmpty) {
        return AnalystReport(
            role = AnalystRole.CAPITAL,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "资金面证据不足，按中性处理",
            weight = 0.0,
            caveats = caveats + NO_DATA,
            source = "本地规则引擎 · 资金流",
        )
    }

    val score = book.score
    val stance = stanceOf(score)
    val top = book.strongest()
    return AnalystReport(
        role = AnalystRole.CAPITAL,
        stance = stance,
        score = score,
        headline = "${stance.label} $score 分 · ${top.title}",
        evidences = book.evidences(),
        weight = 0.9,
        caveats = caveats,
        // 口径必须如实写出来：东财「主力净流入」与 TDX「逐笔分档近似」是两个东西，

        source = "本地规则引擎 · 资金流口径：${capital.source}",
    )
}

private fun sign(v: Double): Int = when {
    v > 0.0 -> 1
    v < 0.0 -> -1
    else -> 0
}
