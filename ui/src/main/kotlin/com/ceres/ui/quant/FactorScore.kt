package com.ceres.ui.quant

import com.ceres.data.localdb.DerivedMatrix.Col



/** 六个因子族 + AI 族（AI 族只在拿到"有依据"的分时才参与，权重上限 [AI_WEIGHT_CAP]）。 */
enum class FactorFamily(val id: String, val label: String) {
    MOMENTUM("momentum", "动量"),
    TREND("trend", "趋势质量"),
    VOLUME("volume", "量能"),
    RISK("risk", "波动风险"),
    VALUE("value", "估值质量"),
    FLOW("flow", "资金"),
    AI("ai", "AI 研判"),
}

/** 一只票喂给打分的原始值（全部可空：缺就是不参与，不是 0）。 */
data class ScoreInput(
    val secid: String,
    val ret20: Double? = null,
    val ret60: Double? = null,
    val mom120_20: Double? = null,
    val rel60: Double? = null,
    val ma20Slope: Double? = null,
    /**
     * 距 MA20 的百分比：`(close/MA20 − 1) × 100`（**正 = 在 MA20 上方**）。
     * 来源 `DerivedMatrix.Col.MA20_DIST`（wireKey `distToMa20`），与判定层 `Screening` 同名列同源。
     */
    val distToMa20: Double? = null,
    val upDays50: Double? = null,
    val pos250: Double? = null,
    val volTrend: Double? = null,
    val volumeRatio: Double? = null,
    val amount: Double? = null,
    val turnover5: Double? = null,
    val macdHist: Double? = null,
    val rsi14: Double? = null,
    val kdjK: Double? = null,
    val bollPb: Double? = null,
    val bollBw: Double? = null,
    val atrPct: Double? = null,
    val vol60: Double? = null,
    val mdd60: Double? = null,
    val pe: Double? = null,
    /** 市净率。腾讯腿直接给（`f46`），所以它比 PE 更容易有值 —— 估值族不能只押 PE 一个。 */
    val pb: Double? = null,
    val roe: Double? = null,
    val ocfToProfit: Double? = null,
    /**
     * 股息率（%）。**未知一律 null，不许当 0%**（0 会参与横截面排名，把"没查到"排成"不分红"）。
     * 口径唯一一处：`Screening.dividendYieldOf`（`Quote.dividendPctTtm` 须 known，否则 `dividendPerShare/price`）。
     */
    val dividendYield: Double? = null,
    val mainInflowPct: Double? = null,
    /** AI 分（0..100）。null＝没有可用依据，整族不进分母。 */
    val aiScore: Double? = null,
    /** AI 的依据条目（只用于界面上的"分歧"解释，不参与计算）。 */
    val aiPoints: List<String> = emptyList(),
)

/** 一个因子的定义：族、方向、截断上限、取值。 */
data class FactorSpec(
    val id: String,
    val label: String,
    val family: FactorFamily,
    val higherBetter: Boolean,
    /** 排名前先夹到上限：妖股极端值会把整个横截面压扁（见设计文档"异常截断"）。 */
    val clampMax: Double? = null,
    val extract: (ScoreInput) -> Double?,
)

/** 每只票的打分结果。 */
data class ItemScore(
    val secid: String,
    /** 0..100；一列都算不出时 null（调用方必须当"未知"，绝不许当 0）。 */
    val total: Double?,
    val families: Map<FactorFamily, Double?>,
    val points: List<FactorPoint>,
    /** 参与权重 / 全部权重（0..1）。 */
    val coverage: Double,
    /** 参与因子数 / 因子总数。 */
    val factorCoverage: Double,

    val effectiveWeights: Map<FactorFamily, Double> = emptyMap(),

    val reasons: List<String>,
)

data class FactorPoint(
    val id: String,
    val label: String,
    val family: FactorFamily,
    val raw: Double?,
    /** 横截面分位 0..100（方向校正之前）。 */
    val pct: Double?,
    /** 方向校正后的分（越大越好）0..100。 */
    val points: Double?,

    val clamped: Boolean = false,
)

/** 档位权重。三档只差这 7 个数（且 AI 族在所有档位都不超过 [FactorScore.AI_WEIGHT_CAP]）。 */
data class FactorWeights(
    /** 档位名（"短线/中线/长线"）：进缓存键、进界面标题，所以必须是数据而不是注释。 */
    val label: String,
    val momentum: Double,
    val trend: Double,
    val volume: Double,
    val risk: Double,
    val value: Double,
    val flow: Double,
    val ai: Double,
) {
    fun of(f: FactorFamily): Double = when (f) {
        FactorFamily.MOMENTUM -> momentum
        FactorFamily.TREND -> trend
        FactorFamily.VOLUME -> volume
        FactorFamily.RISK -> risk
        FactorFamily.VALUE -> value
        FactorFamily.FLOW -> flow
        FactorFamily.AI -> ai
    }
}


private const val PULLBACK_DEPTH_FLOOR = -4.0
private const val PULLBACK_DEPTH_CAP = 12.0

/** 破位（ma20Slope < 0）时的 raw：比地板再低一档，确保排名垫底，但**不缩 TREND 的覆盖**。 */
private const val PULLBACK_DEPTH_BROKEN = PULLBACK_DEPTH_FLOOR - 1.0

object QuantScore {

    /** AI 族权重硬上限：没有依据的"AI 觉得好"不能压过可复算的因子。 */
    const val AI_WEIGHT_CAP = 0.15

    /**
     * 判分的覆盖下限（参与权重 / 声明权重）。
     *
     * 2026-12-14 实盘抓到的 P0：派生矩阵没就绪时，全批只剩"成交额"一个有值的因子，
     * 打分器照样产出 0..100 分并按分排序 —— 整张榜退化成"精确的成交额排行榜"
     * （实测 300 只截面：中际旭创 99.8 分、覆盖 26%，前 10 全是成交额最大的光模块股）。
     * 于是加这条下限：`coverage < MIN_COVERAGE` 的票**不给分**（total=null，界面印"不可判"），
     * 宁可不排，也不许用一个维度冒充综合评分。
     */
    const val MIN_COVERAGE = 0.5

    /** 短线：动量 + 量能为主。 */
    val SHORT = FactorWeights(label = "短线", momentum = 0.34, trend = 0.12, volume = 0.26, risk = 0.16, value = 0.04, flow = 0.04, ai = 0.04)

    /** 中线：趋势结构 + 量能 + 波动。 */
    /**
     * 档位 → 权重（2026-12-14 补的接线）：档位页面上"评分"必须用**本档**的权重，
     * 否则短线页显示「中线权重」下的分数——数字是对的、口径是错的，最难查的那一类。
     */
    fun weightsFor(mode: com.ceres.ui.quant.QuantMode): FactorWeights = when (mode) {
        com.ceres.ui.quant.QuantMode.LONG -> LONG
        com.ceres.ui.quant.QuantMode.MID -> MID
        com.ceres.ui.quant.QuantMode.SHORT -> SHORT
        com.ceres.ui.quant.QuantMode.PICK -> PICK
    }

    val MID = FactorWeights(label = "中线", momentum = 0.20, trend = 0.28, volume = 0.14, risk = 0.20, value = 0.10, flow = 0.04, ai = 0.04)

    /** 长线：质量/估值 + 低波，动量降权。 */
    val LONG = FactorWeights(label = "长线", momentum = 0.14, trend = 0.18, volume = 0.06, risk = 0.26, value = 0.30, flow = 0.02, ai = 0.04)

    /**
     * 精选：一条具体策略的附带排序权重（2026-12-24）。
     * 策略硬条件已卡「小市值 + 估值 + 盈利 + 量能突破」，打分只做同条件命中里的强弱排序。
     * 七项合计仍为 1.0（`FactorScoreProbe` 钉住各档权重和）。
     */
    val PICK = FactorWeights(label = "精选", momentum = 0.18, trend = 0.24, volume = 0.16, risk = 0.16, value = 0.20, flow = 0.02, ai = 0.04)

    /** 24 个因子（AI 分不在表里：它不是因子，是独立族）。 */
    val SPECS: List<FactorSpec> = listOf(
        FactorSpec("ret20", "20日动量", FactorFamily.MOMENTUM, true) { it.ret20 },
        FactorSpec("ret60", "60日动量", FactorFamily.MOMENTUM, true) { it.ret60 },
        FactorSpec("mom120_20", "120日动量(跳过近20日)", FactorFamily.MOMENTUM, true) { it.mom120_20 },
        FactorSpec("rel60", "60日相对强度", FactorFamily.MOMENTUM, true) { it.rel60 },

        FactorSpec("ma20Slope", "MA20斜率", FactorFamily.TREND, true) { it.ma20Slope },
        FactorSpec("upDays50", "50日上涨占比", FactorFamily.TREND, true) { it.upDays50 },
        FactorSpec("pos250", "250日区间位置", FactorFamily.TREND, true) { it.pos250 },

        // 深度 = −distToMa20：正 = 回踩到 MA20 下方。截断到 [-4, +12]（⇔ distToMa20 ∈ [-12%, +4%]），
        // 两端各吃掉"追高"和"跌穿"的极端值。**破位（ma20Slope<0）不返回 null**：null 会缩 TREND 的
        // fill（availN/specs），还会把"趋势已破"记成"没数据"；破位给一个比地板更低一档的 raw，
        // 保证它排名垫底，而真正缺 distToMa20 / ma20Slope 才 null。
        FactorSpec("pullbackDepth", "回踩深度(MA20)", FactorFamily.TREND, true) { i ->
            val dist = i.distToMa20
            val slope = i.ma20Slope
            when {
                dist == null || !dist.isFinite() || slope == null || !slope.isFinite() -> null
                slope < 0.0 -> PULLBACK_DEPTH_BROKEN
                else -> (-dist).coerceIn(PULLBACK_DEPTH_FLOOR, PULLBACK_DEPTH_CAP)
            }
        },

        FactorSpec("volTrend", "量能趋势(5/20日均量)", FactorFamily.VOLUME, true) { it.volTrend },
        // 量比 > 5 夹到 5：一次性爆量（消息/拉板）不该把整池的量比分位压成一条线。
        FactorSpec("volumeRatio", "量比", FactorFamily.VOLUME, true, clampMax = 5.0) { it.volumeRatio },
        FactorSpec("amount", "成交额", FactorFamily.VOLUME, true) { it.amount },
        FactorSpec("turnover5", "5日平均换手", FactorFamily.VOLUME, true) { it.turnover5 },
        // ---- v6 追加（2026-12-13，与矩阵新增 8 列同批）----
        // MACD 柱 = DIF-DEA，>0 说明趋势在加速；BOLL %b 靠近上轨 = 强势；KDJ K 高位 = 短线强。
        // RSI 与带宽**反向**：RSI 越高越超买、带宽越大越抖 —— 它们进"风险族"，越大越减分。
        FactorSpec("macdHist", "MACD柱", FactorFamily.MOMENTUM, true) { it.macdHist },
        FactorSpec("bollPb", "BOLL %b", FactorFamily.TREND, true) { it.bollPb },
        FactorSpec("kdjK", "KDJ K", FactorFamily.TREND, true) { it.kdjK },
        FactorSpec("rsi14", "RSI14（高=超买）", FactorFamily.RISK, false) { it.rsi14 },
        FactorSpec("bollBw", "BOLL带宽", FactorFamily.RISK, false) { it.bollBw },

        // 风险族三个因子全部"越小越好"
        FactorSpec("atrPct", "ATR14占比", FactorFamily.RISK, false, clampMax = 15.0) { it.atrPct },
        FactorSpec("vol60", "60日波动率", FactorFamily.RISK, false) { it.vol60 },
        FactorSpec("mdd60", "60日最大回撤", FactorFamily.RISK, false) { it.mdd60 },

        // PE 越低越好；ROE 与现金流质量越高越好。PE ≤ 0（亏损）不参与：负数排名无意义。
        FactorSpec("pe", "市盈率", FactorFamily.VALUE, false) { v -> v.pe?.takeIf { it > 0.0 } },
        // PB 同样"越低越好"，且破净股（PB<0 不可能，PB 为 0 = 源没给）要当缺失。
        FactorSpec("pb", "市净率", FactorFamily.VALUE, false) { v -> v.pb?.takeIf { it > 0.0 } },
        FactorSpec("roe", "ROE", FactorFamily.VALUE, true) { it.roe },
        FactorSpec("ocfToProfit", "现金流/净利", FactorFamily.VALUE, true) { it.ocfToProfit },
        // A 股没有永续资金费，EP013 里"低资金费率"那条腿的替代品就是股息（持有收益）。
        // 0% 是真实值（披露过但不分红）→ 参与排名且垫底；未知才 null。
        FactorSpec("dividendYield", "股息率TTM", FactorFamily.VALUE, true) { i ->
            i.dividendYield?.takeIf { it.isFinite() && it >= 0.0 }
        },

        FactorSpec("mainInflowPct", "主力净流入占比", FactorFamily.FLOW, true) { it.mainInflowPct },
    )

    /**
     * 对一整批候选打横截面分（**一次调用只看这一批**，所以"分位"永远相对同一次扫描）。
     *
     * 返回顺序与输入一致；`total == null` 表示这只票一个因子都算不出来。
     */
    /** B2 探针计数：分位表构建次数 / 实际参与打分的行数（含局部重算）。 */
    @Volatile
    var probeRankBuildsForTest: Int = 0
        private set

    @Volatile
    var probeScoredRowsForTest: Long = 0L
        private set

    fun resetProbeCounters() {
        probeRankBuildsForTest = 0
        probeScoredRowsForTest = 0L
    }

    /** 1) 每个因子先算出全批的分位（并列用平均名次）。 */
    private fun buildRanks(inputs: List<ScoreInput>): Map<String, Map<String, Double>> {
        probeRankBuildsForTest++
        val rank = HashMap<String, Map<String, Double>>()   // factorId → secid → pct
        for (spec in SPECS) {
            val vals = ArrayList<Triple<String, Double, Boolean>>(inputs.size)
            for (i in inputs) {
                val raw = spec.extract(i)
                if (raw == null || !raw.isFinite()) continue
                val clamped = spec.clampMax != null && raw > spec.clampMax
                vals.add(Triple(i.secid, if (clamped) spec.clampMax else raw, clamped))
            }
            if (vals.size < 2) { rank[spec.id] = emptyMap(); continue }
            val sorted = vals.sortedBy { it.second }
            val out = HashMap<String, Double>(sorted.size)
            var idx = 0
            while (idx < sorted.size) {
                var end = idx
                while (end + 1 < sorted.size && sorted[end + 1].second == sorted[idx].second) end++
                // 平均名次（0-based 中心）：同值必然同分
                val midRank = (idx + end) / 2.0
                val pct = ((midRank + 0.5) / sorted.size) * 100.0
                for (k in idx..end) out[sorted[k].first] = pct
                idx = end + 1
            }
            rank[spec.id] = out
        }
        return rank
    }

    /** B2：允许调用方复用同一次的排序表（scoreBatchFor 的 base/AI 两阶段只建一次 rank）。 */
    internal fun ranksFor(inputs: List<ScoreInput>): Map<String, Map<String, Double>> = buildRanks(inputs)

    fun score(inputs: List<ScoreInput>, w: FactorWeights): List<ItemScore> {
        if (inputs.isEmpty()) return emptyList()
        return scoreWithRanks(inputs, w, buildRanks(inputs))
    }

    internal fun scoreWithRanks(
        inputs: List<ScoreInput>,
        w: FactorWeights,
        rank: Map<String, Map<String, Double>>,
    ): List<ItemScore> {
        if (inputs.isEmpty()) return emptyList()
        probeScoredRowsForTest += inputs.size
        val aiW = w.ai.coerceIn(0.0, AI_WEIGHT_CAP)

        // 2) 逐只汇总：族内平均 → 族间加权；分母只算"参与了的"
        return inputs.map { inp ->
            val pts = ArrayList<FactorPoint>(SPECS.size)
            for (spec in SPECS) {
                val raw0 = spec.extract(inp)
                val usable = raw0 != null && raw0.isFinite()
                val clamped = usable && spec.clampMax != null && raw0!! > spec.clampMax!!
                val pct = if (usable) rank[spec.id]?.get(inp.secid) else null
                val points = pct?.let { if (spec.higherBetter) it else 100.0 - it }
                pts.add(FactorPoint(spec.id, spec.label, spec.family, raw0, pct, points, clamped))
            }
            val famWeights = LinkedHashMap<FactorFamily, Double>()
            val famScores = LinkedHashMap<FactorFamily, Double?>()
            for (f in listOf(FactorFamily.MOMENTUM, FactorFamily.TREND, FactorFamily.VOLUME,
                             FactorFamily.RISK, FactorFamily.VALUE, FactorFamily.FLOW)) {
                famWeights[f] = w.of(f)
                val avail = pts.filter { it.family == f && it.points != null }
                famScores[f] = if (avail.isEmpty()) null else avail.sumOf { it.points!! } / avail.size
            }
            famWeights[FactorFamily.AI] = aiW
            famScores[FactorFamily.AI] = inp.aiScore?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)

            // 族内"有多少因子真有值"决定这一族**实际拿多少权重**：
            // 3 个因子里只有 1 个有值时，该族只剩 1/3 的分量（否则单因子独裁一个族，
            // 长线档的"估值 30%"会变成"PE 一个因子说了算"）。
            var wSum = 0.0
            var sSum = 0.0
            val eff = LinkedHashMap<FactorFamily, Double>()
            for ((f, fw) in famWeights) {
                if (fw <= 0.0) continue
                val fs = famScores[f] ?: continue
                val specs = SPECS.count { it.family == f }
                val availN = pts.count { it.family == f && it.points != null }
                val fill = if (f == FactorFamily.AI) 1.0 else if (specs == 0) 0.0 else availN.toDouble() / specs
                val fwEff = fw * fill
                if (fwEff <= 0.0) continue
                eff[f] = fwEff
                wSum += fwEff; sSum += fwEff * fs
            }
            val allW = famWeights.values.filter { it > 0.0 }.sum()
            val coverage = if (allW <= 0.0) 0.0 else (wSum / allW).coerceIn(0.0, 1.0)
            val total = when {
                wSum <= 0.0 -> null
                coverage < MIN_COVERAGE -> null            // 覆盖不足 → 不可判（见 MIN_COVERAGE 注释）
                else -> (sSum / wSum).coerceIn(0.0, 100.0)
            }
            val effShare = if (wSum <= 0.0) emptyMap() else eff.mapValues { it.value / wSum }
            val available = pts.count { it.points != null }
            val factorCoverage = available.toDouble() / SPECS.size

            ItemScore(
                secid = inp.secid,
                total = total,
                families = famScores,
                points = pts,
                coverage = coverage,
                factorCoverage = factorCoverage,
                effectiveWeights = effShare,
                reasons = when {

                    total != null -> reasonsOf(pts, famScores, w)
                    wSum <= 0.0 -> listOf("没有可算因子（${SPECS.size} 项全缺，不可判）")
                    else -> listOf(
        "覆盖 ${com.ceres.data.units.Units.fmtPctBare(coverage * 100, digits = 0)}%" +
            "（低于 ${com.ceres.data.units.Units.fmtPctBare(MIN_COVERAGE * 100, digits = 0)}%，不可判）"
    )
                },
            )
        }
    }

    /** 理由：最强三项 + 最弱两项，每句都能回溯到"原始值 / 分位"（探针 ④ 钉这条）。 */
    private fun reasonsOf(pts: List<FactorPoint>, fam: Map<FactorFamily, Double?>, w: FactorWeights): List<String> {
        val usable = pts.filter { it.points != null }
        if (usable.isEmpty()) return listOf("没有可算因子（${SPECS.size} 项全缺）")
        val strong = usable.sortedByDescending { it.points!! * w.of(it.family) }.take(3)
        val weak = usable.sortedBy { it.points!! * w.of(it.family) }.take(2)
        val out = ArrayList<String>(5)
        for (p in strong) out.add("${p.label} ${fmt(p.raw)}（分位 ${p.pct!!.toInt()}）" + if (p.clamped) " [已截断]" else "")
        for (p in weak) {
            if (p in strong) continue
            out.add("弱：${p.label} ${fmt(p.raw)}（分位 ${p.pct!!.toInt()}）")
        }
        return out
    }

    /** 显示层统一走 `Common.kt` 的格式化器（arch-check 会拦手写 `String.format`）。 */
    private fun fmt(v: Double?): String = when {
        v == null -> "—"
        kotlin.math.abs(v) >= 1e4 -> com.ceres.ui.component.formatAmount(v)
        else -> com.ceres.ui.component.formatPrice(v)
    }

    /** 界面上的"覆盖 N/${SPECS.size} 项"这一行；样本不足时必须在旁边标出来。 */
    fun coverageLine(s: ItemScore): String {
        val n = s.points.count { it.points != null }
        val tag = when {
            s.total == null && n > 0 -> "（覆盖不足，不可判）"
            s.factorCoverage < 0.6 -> "（样本不足，结论不可信）"
            else -> ""
        }
        return "覆盖 $n/${SPECS.size} 项$tag"
    }


    fun weightGovernanceLine(declared: FactorWeights, eff: Map<FactorFamily, Double>): String {
        val missing = FactorFamily.entries.filter { f ->
            declared.of(f) > 0.0 && (eff[f] ?: 0.0) <= 0.0
        }
        if (missing.isEmpty()) return ""
        val effText = eff.entries.sortedByDescending { it.value }.joinToString("、") {
            "${it.key.label} ${com.ceres.data.units.Units.fmtPctBare(it.value * 100, digits = 0)}%"
        }
        // 一列有效权重都没有时不能写「本批实际权重：（A、B 无数据源）」——
        // 括号紧跟冒号，会被读成"这些权重是无数据源"（2026-12-18 出图实测）。
        val missText = "（" + missing.joinToString("、") { it.label } + " 无数据源，未参与打分）"
        return if (effText.isEmpty()) "本批实际权重：无$missText"
        else "本批实际权重：$effText$missText"
    }
}
/** 打分输入批的覆盖/失败交代（不伪造 0，缺就是缺）。 */
data class QuantInputCoverage(
    val requested: Int = 0,
    /** 派生矩阵覆盖到的票数。 */
    val matrixRows: Int = 0,
    val matrixNote: String? = null,
    val quotesFilled: Int = 0,
    val quotesNote: String? = null,
    val fundamentalsCovered: Int = 0,
    val fundamentalsNote: String? = null,
    /** 请求补主力资金的只数；flowCovered 是实际拿到的只数。 */
    val flowRequested: Int = 0,
    val flowCovered: Int = 0,
    val flowNote: String? = null,
    /** 最终带 mainInflowPct 的只数。 */
    val mainInflowCovered: Int = 0,
    val scoreNote: String? = null,
) {
    /** 一句给人看的覆盖缺口说明；全覆盖且无失败时为空串。 */
    fun line(): String = buildList {
        matrixNote?.let { add("打分：$it") }
        if (requested > 0 && matrixRows < requested) add("派生矩阵覆盖 $matrixRows/$requested")
        quotesNote?.let { add("估值补位失败：$it") }
        fundamentalsNote?.let { add("财务快照失败：$it") }
        if (requested > 0 && fundamentalsCovered < requested) add("财务快照覆盖 $fundamentalsCovered/$requested")
        if (flowRequested > 0 && flowCovered < flowRequested) {
            add("主力资金覆盖 $flowCovered/$flowRequested" +
                (flowNote?.let { "（$it）" } ?: "") + "，其余 mainInflowPct 保持缺失")
        }
        scoreNote?.let { add("打分失败：$it") }
    }.joinToString("；")
}

/** 一批打分输入 + 覆盖交代。 */
data class QuantScoreBatch(val inputs: List<ScoreInput>, val coverage: QuantInputCoverage)

/**
 * 把「行情 + 派生矩阵」拼成打分输入（v2 打分的唯一取数入口）。
 *
 * 为什么单独一个文件：打分器必须只吃**已到手的数字**，取数逻辑集中在这里，
 * 以后加因子（MACD/RSI/KDJ…）只有这一个地方要改；界面与探针都调它，
 * 于是"界面那份分"与"探针那份分"不可能分叉（这正是本项目反复抓过的 UI 另算一份）。
 *
 * 缺失一律 null（→ 该因子不参与），**绝不用 0 兜底**：0 会让"没数据"变成"最差"。
 * 派生矩阵拿不到（本地库没就绪/还没算）时，整族时序因子都缺，覆盖率会如实掉下来。
 */
object QuantScoreInputs {

    /** 派生矩阵列 → ScoreInput 字段。加新列时在这里补一行即可。 */
    fun of(
        repo: com.ceres.data.MarketRepository,
        quotes: List<com.ceres.data.Quote>,
    ): List<ScoreInput> = kotlinx.coroutines.runBlocking { ofSuspend(repo, quotes) }

    suspend fun ofSuspend(
        repo: com.ceres.data.MarketRepository,
        quotes: List<com.ceres.data.Quote>,
    ): List<ScoreInput> = collect(repo, quotes).inputs

    /**
     * 与 [ofSuspend] 同一路径，额外返回覆盖交代；**不再静默吞错**：
     * 派生矩阵/估值补位/财务快照/资金任一失败都把原因与 N 写进 [QuantInputCoverage]。
     */
    suspend fun collect(
        repo: com.ceres.data.MarketRepository,
        quotes: List<com.ceres.data.Quote>,
        flowBySecid: Map<String, com.ceres.data.FlowSnapshot> = emptyMap(),
        flowRequested: Int = flowBySecid.size,
        flowNote: String? = null,
    /** B7：`applyRich` 已经读过的派生行（同一页复用，不再二次读矩阵）；null = 自己读一次。 */
    prefetchedDerivedRows: Map<String, com.ceres.data.localdb.DerivedMatrix.Row>? = null,
    prefetchedDerivedError: String? = null,
    /** B1：同页多预设共享的扫描句柄（派生行/财务快照按 secid 复用）。 */
    scanContext: QuantScanContext? = null,
): QuantScoreBatch {
        val ids = quotes.map { it.secid }.toHashSet()
        var matrixNote: String? = null
        val rows: Map<String, com.ceres.data.localdb.DerivedMatrix.Row> = if (prefetchedDerivedRows != null) {
            if (prefetchedDerivedError != null) matrixNote = "派生矩阵读取失败：$prefetchedDerivedError"
            if (prefetchedDerivedError != null) emptyMap() else prefetchedDerivedRows
        } else {
            var fetched: Map<String, com.ceres.data.localdb.DerivedMatrix.Row> = emptyMap()
            if (ids.isNotEmpty()) {
                // B7：按 secid 读行（O(请求码数)），不再用全表 derivedScan 的谓词"顺手抄值"。
                try {
                    val r = if (scanContext != null) scanContext.derivedRows(repo) else repo.derivedRows(ids.toList())
                    when (r) {
                        is com.ceres.data.Result.Ok -> fetched = if (scanContext != null) {
                            r.value.rows.filterKeys { it in ids }
                        } else r.value.rows
                        is com.ceres.data.Result.Err -> matrixNote = "派生矩阵读取失败：${r.message}"
                    }
                } catch (t: Throwable) {
                    matrixNote = "派生矩阵读取失败：读取异常：" + (t.message ?: t::class.simpleName)
                }
            }
            fetched
        }
        // 估值族的两处补位（都在**这一处**做，界面与探针走同一条路径）：
        //
        // ① pe/pb：筛选用的是"成交额榜"（clist），它**不带** pe/pb（实盘 300 只全 0.0）。
        //    只有报价腿（腾讯 `qt.gtimg`，`f39`/`f46`）才有这两个字段。所以当整批覆盖率不足一半时，
        //    补一次 `repo.quotes()`（一条批量请求）；已有值的票不覆盖。
        // ② roe / ocfToProfit：走 `repo.fundamentals()` 的**全市场快照**
        //    （datacenter 按报告期翻页，13+13 请求，实测覆盖 300/300），不再逐票打三张报表
        //    （逐票 2 并发也只能拿到 8/20，会把 datacenter 打进失败冷却）。
        val coveredVal = quotes.count { it.pe > 0.0 || it.pb > 0.0 }
        var quotesNote: String? = null
        val rich: Map<String, com.ceres.data.Quote> =
            if (coveredVal * 2 >= quotes.size) emptyMap() else try {
                when (val r = repo.quotes(quotes.map { it.secid })) {
                    is com.ceres.data.Result.Ok -> r.value.associateBy { it.secid }
                    is com.ceres.data.Result.Err -> {
                        quotesNote = "估值补位失败：${r.message}"
                        emptyMap()
                    }
                }
            } catch (t: Throwable) {
                quotesNote = "估值补位异常：" + (t.message ?: t::class.simpleName)
                emptyMap()
            }
        var fundNote: String? = null
        val fund: Map<String, com.ceres.data.FundamentalBrief> = try {
            val r = scanContext?.fundamentals(repo, quotes.map { it.secid })
                ?: repo.fundamentals(quotes.map { it.secid })
            when (r) {
                is com.ceres.data.Result.Ok -> r.value
                is com.ceres.data.Result.Err -> {
                    fundNote = "财务快照失败：${r.message}"
                    emptyMap()
                }
            }
        } catch (t: Throwable) {
            fundNote = "财务快照异常：" + (t.message ?: t::class.simpleName)
            emptyMap()
        }

        // 股息率：快照的 29 列里没有分红，用东财分红整表的**内存缓存**（与 `QuantData.applyRich` 同一份）。
        // **这里只 peek，绝不联网**：打分是页面刷新链路，拉整表最多 24 页会拖慢打分、失败还不缓存→每次重试。
        // 预热由页面入口负责（`QuantWarmup.kickRefresh` 冷启后台预热一次）。
        // 未预热 → 本批股息率全 null（界面既有"缺依据"话术能解释），不许把"没查到"当 0% 参与排名。
        var divNote: String? = null
        val divPeek: Map<String, Double> = try {
            val m = com.ceres.data.eastmoney.DividendSnapshot.peekCached()
            if (m == null) {
                divNote = "分红快照未预热（股息率本批不计，页面预热后自动有值）"
                emptyMap()
            } else {
                m.mapValues { it.value.cashPerShare }
            }
        } catch (t: Throwable) {
            divNote = "分红快照读取异常：" + (t.message ?: t::class.simpleName)
            emptyMap()
        }
        val out = quotes.map { q ->
            val r = rich[q.secid]
            val qq = if (r == null) q else q.copy(
                pe = if (q.pe > 0.0) q.pe else r.pe,
                pb = if (q.pb > 0.0) q.pb else r.pb,
            )
            val base = build(
                qq, rows[q.secid], flowBySecid[q.secid],
                dividendCashPerShare = divPeek[qq.secid.removePrefix("0.").removePrefix("1.")],
            )
            val b = fund[q.secid]
            if (b == null) base else base.copy(
                roe = b.roe ?: base.roe,
                ocfToProfit = b.ocfToProfit ?: base.ocfToProfit,
            )
        }
        val coverage = QuantInputCoverage(
            requested = quotes.size,
            matrixRows = rows.size,
            matrixNote = matrixNote,
            quotesFilled = out.count { it.pe != null || it.pb != null },
            quotesNote = quotesNote,
            fundamentalsCovered = out.count { it.roe != null || it.ocfToProfit != null },
            fundamentalsNote = listOfNotNull(fundNote, divNote).joinToString("；").ifBlank { null },
            flowRequested = flowRequested,
            flowCovered = flowBySecid.size,
            flowNote = flowNote,
            mainInflowCovered = out.count { it.mainInflowPct != null },
        )
        return QuantScoreBatch(out, coverage)
    }

    fun build(
        q: com.ceres.data.Quote,
        row: com.ceres.data.localdb.DerivedMatrix.Row?,
        flow: com.ceres.data.FlowSnapshot? = null,
        /** 全市场分红快照的"最近年度每股现金"（元）。null = 没拿到/该票没分红记录 → 股息率记 null。 */
        dividendCashPerShare: Double? = null,
    ): ScoreInput {
        fun v(col: Col): Double? = row?.get(col)?.takeIf { it.isFinite() }
        return ScoreInput(
            secid = q.secid,
            ret20 = v(Col.RET20),
            ret60 = v(Col.RET60),
            mom120_20 = v(Col.MOM_120_20),
            rel60 = v(Col.REL_STRENGTH_60),
            ma20Slope = v(Col.MA20_SLOPE),
            distToMa20 = v(Col.MA20_DIST),
            upDays50 = v(Col.UP_DAYS_50),
            pos250 = v(Col.POS_IN_RANGE_250),
            volTrend = v(Col.VOL_TREND),
            volumeRatio = v(Col.VOL_RATIO),
            amount = q.amount.takeIf { it > 0.0 },
            turnover5 = v(Col.TURNOVER5),
            macdHist = v(Col.MACD_HIST),
            rsi14 = v(Col.RSI14),
            kdjK = v(Col.KDJ_K),
            bollPb = v(Col.BOLL_PB),
            bollBw = v(Col.BOLL_BW),
            atrPct = v(Col.ATR_PCT),
            vol60 = v(Col.VOL_60),
            mdd60 = v(Col.MDD_60),
            pe = q.pe.takeIf { it > 0.0 },
            pb = q.pb.takeIf { it > 0.0 },
            // 股息率口径与判定层同一处公式（Screening.dividendYieldOf）；打分路径没有 detail，
            // 走分红快照的 cashPerShare/price。未知一律 null（不许当 0% 参与排名）。
            dividendYield = dividendYieldOf(q, cashPerShare = dividendCashPerShare, keepZero = true),
            // 与判定层共用同一公式（Screening.kt mainInflowPctOf），不许各写一份
            mainInflowPct = mainInflowPctOf(flow, q.amount),
        )
    }
}

/** Result → T?（`com.ceres.data.getOrNull` 是扩展函数，跨模块用全限定名太啰嗦）。 */
private fun <T> com.ceres.data.Result<T>.okOrNull(): T? = when (this) {
    is com.ceres.data.Result.Ok -> value
    else -> null
}
