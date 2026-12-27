package com.ceres.data.fund

import com.ceres.data.Bar
import com.ceres.data.Result


data class FundMatch(
    val code: String,
    val name: String,
    /** 0–100。只在有证据时计算；无证据的基金根本不会出现在结果里。 */
    val score: Int,
    /** 人话依据，一行一条，UI 原样展示。 */
    val basis: List<String>,
    /** 机器可读证据（`holdingsAsOf`/`corrWindow`/`corr`/`overlap`/`theme`…）。 */
    val evidence: Map<String, String>,
)

/** 拟合目标：一个板块（`BK…`/`new_…`）或一只个股（secid）。 */
sealed class FundTarget {
    data class Board(val code: String, val name: String) : FundTarget()
    data class Stock(val secid: String, val name: String = "") : FundTarget()

    val label: String
        get() = when (this) {
            is Board -> name.ifBlank { code }
            is Stock -> name.ifBlank { secid }
        }
}

/** 纯计算（无 IO，探针可以离线断言）。 */
object FundStats {

    /**
     * Pearson 相关系数。两列长度不等时按**尾部**对齐（日期序列都是从旧到新）。
     * 任一列方差为 0（净值没动过 / 目标停牌）时返回 null —— 除零不是"相关性很高"。
     */
    fun pearson(a: List<Double>, b: List<Double>): Double? {
        val n = minOf(a.size, b.size)
        if (n < MIN_SAMPLES) return null
        val xs = a.subList(a.size - n, a.size)
        val ys = b.subList(b.size - n, b.size)
        val mx = xs.average()
        val my = ys.average()
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for (i in 0 until n) {
            val dx = xs[i] - mx
            val dy = ys[i] - my
            sxy += dx * dy
            sxx += dx * dx
            syy += dy * dy
        }
        if (sxx <= 1e-12 || syy <= 1e-12) return null
        return (sxy / kotlin.math.sqrt(sxx * syy)).coerceIn(-1.0, 1.0)
    }

    /** 日收益序列（比例）。价格 ≤0 的点（停牌/脏行）直接跳过，不拿 0 当跌停算进去。 */
    fun returns(values: List<Double>): List<Double> {
        val out = ArrayList<Double>(values.size)
        var prev = Double.NaN
        for (v in values) {
            if (v > 0) {
                if (!prev.isNaN() && prev > 0) out.add(v / prev - 1.0)
                prev = v
            }
        }
        return out
    }

    /** 最短样本：少于 10 个点谈相关性没有意义（也会让 r 随便就能凑到 0.9）。 */
    const val MIN_SAMPLES = 10


    private val STOP_TOKENS = setOf(
        "ETF", "LOF", "QDII", "指数", "联接", "发起", "混合", "股票", "基金", "证券", "增强",
        "精选", "优选", "价值", "成长", "灵活", "配置", "主题", "行业", "板块", "概念", "概念股",
    )

    /**
     * 基金公司名（2 字前缀），不算主题重合。
     *
     * 为什么单列一张表：`招商银行` 与 `招商中证白酒` 都有「招商」，但前者是银行板块、后者是白酒基金，
     * 这不叫"相关"，这叫"同一家公司的两只产品"。基民一眼就能看出这是错的，所以宁可匹配不上。
     */
    private val BRAND_TOKENS = setOf(
        "招商", "华夏", "易方达", "南方", "嘉实", "广发", "富国", "汇添富", "工银", "建信",
        "中银", "国泰", "博时", "银华", "鹏华", "天弘", "华安", "景顺", "前海", "中欧",
        "兴全", "交银", "浦银", "农银", "兴业", "民生", "平安", "永赢", "国投", "上投",
        "融通", "大成", "宝盈", "长城", "长信", "东方", "东吴", "金鹰", "诺安", "申万",
        "万家", "国联", "华宝", "华泰", "泰达", "新华", "信诚", "中信", "光大", "中邮",
        "泓德", "睿远", "财通", "浙商", "圆信", "汇安", "恒越", "朱雀", "西部", "方正",
        "德邦", "安信", "华商", "摩根", "贝莱德", "富达", "施罗德", "国寿", "泰康", "华富",
    )

    /**
     * 名称 → 词集合：按非汉字/字母数字切段，每段再取 **2..4 字** 的连续片（汉字）或整词（字母）。
     * 单字一律不要（「金」能在几十只基金名里出现，那是噪声不是证据）。
     */
    fun nameTokens(name: String): Set<String> {
        val out = LinkedHashSet<String>()
        val cleaned = name.uppercase()
        val segments = cleaned.split(Regex("[^0-9A-Z\\u4e00-\\u9fff]+"))
        for (seg in segments) {
            if (seg.isEmpty()) continue
            if (seg.all { it.code < 128 }) {
                if (seg.length >= 2 && seg !in STOP_TOKENS) out.add(seg)
                continue
            }
            for (len in 2..4) {
                var i = 0
                while (i + len <= seg.length) {
                    val t = seg.substring(i, i + len)
                    if (t !in STOP_TOKENS && t !in BRAND_TOKENS && !isPureStop(t)) out.add(t)
                    i++
                }
            }
        }
        return out
    }

    private fun isPureStop(t: String): Boolean =
        STOP_TOKENS.any { s -> t.contains(s) } && t.length <= s3(t)

    private fun s3(t: String): Int = if (t.length <= 2) t.length else 3

    /** 板块名与基金名的词重合（已去品牌词与结构词）。空集 = 没有名称证据。 */
    fun nameOverlap(targetName: String, fundName: String): Set<String> {
        val a = nameTokens(targetName)
        if (a.isEmpty()) return emptySet()
        val b = nameTokens(fundName)
        return a.intersect(b)
    }
}

/**
 * 拟合器。IO 通过三个函数注入，这样：
 *  - `data` 层不 import `ui`/`HybridRepository`（保持 fund 包的隔离原则）；
 *  - 探针可以用假数据离线验算权重公式。
 */
class FundMatcher(
    private val funds: FundRepository,
    /** 板块成分股：boardCode → [(股票代码(6 位或 secid), 名称)]。 */
    private val constituentsOf: suspend (String) -> List<Pair<String, String>>,
    /** 日 K（secid, 根数）。用来算目标侧的日收益序列。 */
    private val barsOf: suspend (String, Int) -> List<Bar>,
) {

    /**
     * 对 [target] 做拟合。
     *
     * @param pool 候选基金；默认取热门榜（接口一次给 10 只）。调用方可以传更大的池子。
     * @return 按 `score` 降序，最多 [limit] 只。**一只都不沾边的返回空列表**（不凑数）。
     */
    suspend fun match(
        target: FundTarget,
        pool: List<FundBrief>? = null,
        limit: Int = 3,
    ): Result<List<FundMatch>> {
        val candidates = pool ?: when (val h = funds.hot()) {
            is FundResult.Ok -> h.value
            is FundResult.Err -> return Result.Err(h.reason)
        }
        if (candidates.isEmpty()) return Result.Err("候选基金为空（热门榜没返回数据）")

        // 目标侧：成分股集合（用于持仓重合）+ 日收益序列（用于相关性）
        val targetSet: Set<String>
        val targetNames: Map<String, String>
        val targetReturns: List<Double>
        val targetNote: String
        // 降级：成分股没拿到。**不是"这个板块没有相关基金"，是"我们没拿到成分股"** ——
        // 前者该回空列表，后者该出候选 + 明说依据更弱；把两者都写成 Err，UI 就整块不渲染，

        var degraded = false
        when (target) {
            is FundTarget.Stock -> {
                targetSet = setOf(stockKey(target.secid))
                targetNames = mapOf(stockKey(target.secid) to target.label)
                targetReturns = FundStats.returns(barsOf(target.secid, TARGET_BARS).map { it.close })
                targetNote = "个股 ${target.label}"
            }
            is FundTarget.Board -> {
                val cs = constituentsOf(target.code)
                // 只用前 MAX_BOARD_STOCKS 只算相关性：每只一次 K 线请求，整个板块上百只会把首屏拖到十几秒
                val usable = cs.take(MAX_BOARD_STOCKS)
                targetNames = usable.associate { stockKey(it.first) to it.second }
                targetSet = cs.map { stockKey(it.first) }.toSet()
                targetReturns = if (usable.isEmpty()) emptyList() else boardReturns(usable.map { it.first })
                degraded = cs.isEmpty()
                targetNote = if (degraded) {
                    "板块 ${target.label}（没取到成分股）"
                } else {
                    "板块 ${target.label}（${cs.size} 只成分股，相关性取前 ${usable.size} 只等权平均）"
                }
            }
        }

        val out = ArrayList<FundMatch>()
        for (f in candidates) {
            val basis = ArrayList<String>(4)
            val evidence = LinkedHashMap<String, String>()

            // ---- 腿 1：持仓重合（主）
            var hits = 0
            var weightSum = 0.0
            var holdingsKnown = false
            var asOf = "未知"
            if (degraded) {
                // 没有成分股 = 没有比对基准。这时去算"重仓交集为 0"是**假证据**：

                basis.add("没有取到成分股，本次只按净值相关性与名称比对（证据较弱）")
                evidence["holdingsAsOf"] = "无（未取到成分股）"
            } else when (val h = funds.holdings(f.code)) {
                is FundResult.Ok -> {
                    if (h.value.isNotEmpty()) {
                        holdingsKnown = true
                        val matched = h.value.filter { targetSet.contains(stockKey(it.code)) }
                        hits = matched.size
                        weightSum = matched.sumOf { it.weightPct }
                        if (hits > 0) {
                            basis.add(
                                "前十大重仓有 $hits 只命中（合计占净值 ${pct(weightSum)}）：" +
                                    matched.take(4).joinToString("、") { it.name }
                            )
                            evidence["overlap"] = "$hits/${h.value.size}"
                            evidence["holdingsWeightPct"] = pct(weightSum)
                        } else {
                            basis.add("前十大重仓与${targetNote}没有交集")
                            evidence["overlap"] = "0/${h.value.size}"
                        }
                        asOf = funds.holdingsAsOf(f.code) ?: "源未给截止日"
                        evidence["holdingsAsOf"] = asOf
                    }
                }
                is FundResult.Err -> Unit
            }
            if (!holdingsKnown && !degraded) {
                // 规矩 1：明说没有，不用相关性硬凑成分
                basis.add("没有持仓数据（该基金未公开前十大重仓），只能看相关性与名称")
                evidence["holdingsAsOf"] = "无"
            }

            // ---- 腿 2：净值相关性（近 60 个交易日）
            var corr: Double? = null
            if (targetReturns.size >= FundStats.MIN_SAMPLES) {
                when (val nav = funds.navHistory(f.code)) {
                    is FundResult.Ok -> {
                        val navReturns = FundStats.returns(nav.value.map { it.unit })
                        corr = FundStats.pearson(navReturns.takeLast(CORR_WINDOW), targetReturns.takeLast(CORR_WINDOW))
                        if (corr != null) {
                            val r = corr!!
                            val tag = if (r >= SIGNIFICANT_R) "显著" else "不显著"
                            basis.add("近 ${CORR_WINDOW} 个交易日净值与目标的相关系数 r=${fmt2(r)}（$tag）")
                            evidence["corr"] = fmt2(r)
                        }
                    }
                    is FundResult.Err -> Unit
                }
            }
            evidence["corrWindow"] = CORR_WINDOW.toString()

            // ---- 腿 3：名称主题（兜底、弱证据）
            var themeHit = false
            val boardName = (target as? FundTarget.Board)?.name.orEmpty()
            if (boardName.isNotEmpty()) {
                // 词重合而不是 contains：`中证银行ETF` 能对上「银行」，而单字「金」不算证据；
                // 同一基金公司的前缀（招商/华夏…）也不算重合 —— 那是品牌不是主题。
                val themeWords = FundStats.nameOverlap(boardName, f.name)
                if (themeWords.isNotEmpty()) {
                    themeHit = true
                    val w = themeWords.take(3).joinToString("、")
                    basis.add("基金名与「$boardName」重词：$w（仅名称匹配，弱证据）")
                    evidence["theme"] = "重词：$w"
                }
            }

            // ---- 打分（公式写在这里，别处不许再算一遍）
            val holdScore = if (holdingsKnown) minOf(60.0, 6.0 * hits + 1.5 * weightSum) else 0.0
            val corrScore = when {
                corr == null -> 0.0
                corr!! < SIGNIFICANT_R -> 0.0
                else -> minOf(40.0, (corr!! - SIGNIFICANT_R) / (1.0 - SIGNIFICANT_R) * 40.0)
            }
            val themeScore = if (themeHit) 10.0 else 0.0
            var score = holdScore + corrScore + themeScore
            if (degraded) {
                // 降级两档：有净值相关性 → 上限 30；连相关性都没有（没有成分股就没有目标收益序列）→ 上限 15
                val cap = if (corr != null) DEGRADED_CAP else NAME_ONLY_CAP
                score = minOf(score, cap)
                if (corr == null) basis.add("只按名称比对，不构成推荐依据")
                basis.add("（没有取到成分股，分数上限 $cap）")
            } else if (!holdingsKnown) {
                // 没有持仓证据：分数封顶，永远排在有持仓证据的基金之后
                score = minOf(score, NO_HOLDINGS_CAP)
                basis.add("（无持仓证据，分数上限 $NO_HOLDINGS_CAP）")
            }
            // 依据强度：给 UI/日志一个机器可读的档位（holdings > corr > theme > name）
            evidence["matchBasis"] = when {
                degraded -> if (corr != null) "theme" else "name"
                holdingsKnown -> "holdings"
                corr != null -> "corr"
                else -> "name"
            }
            if (score <= 0.0) continue

            out.add(
                FundMatch(
                    code = f.code,
                    name = f.name,
                    score = score.toInt().coerceIn(0, 100),
                    basis = basis,
                    evidence = evidence,
                )
            )
        }
        out.sortWith(compareByDescending<FundMatch> { it.score }.thenBy { it.code })
        return Result.Ok(out.take(limit))
    }

    /** 板块侧日收益序列：各成分股日收益按日期对齐后等权平均。 */
    private suspend fun boardReturns(secids: List<String>): List<Double> {
        val series = ArrayList<List<Double>>(secids.size)
        for (s in secids) {
            val r = FundStats.returns(barsOf(s, TARGET_BARS).map { it.close })
            if (r.size >= FundStats.MIN_SAMPLES) series.add(r.takeLast(CORR_WINDOW))
        }
        if (series.isEmpty()) return emptyList()
        val n = series.minOf { it.size }
        if (n < FundStats.MIN_SAMPLES) return emptyList()
        return (0 until n).map { i ->
            var sum = 0.0
            for (s in series) sum += s[s.size - n + i]
            sum / series.size
        }
    }

    private fun stockKey(code: String): String = code.substringAfter('.').trim()


    // 与界面人话共用这两个 helper，所以固定 Locale.ROOT：逗号小数/阿拉伯-印度数字会让同一个
    // 数字在证据里与在界面上长得不一样（2026-12-27 lint DefaultLocale）。
    private fun pct(v: Double): String = String.format(java.util.Locale.ROOT, "%.2f%%", v)

    private fun fmt2(v: Double): String = String.format(java.util.Locale.ROOT, "%.2f", v)

    companion object {
        /** 相关性窗口：近 60 个交易日（界面必须标注这个数）。 */
        const val CORR_WINDOW = 60

        /** 目标侧取的日 K 根数：60 个交易日收益要 61 根，多取一点防风控缺口。 */
        const val TARGET_BARS = 90


        const val SIGNIFICANT_R = 0.6

        /** 无持仓证据时分数上限：低于任何"命中 ≥1 只"的基金（6×1=6 分也低于 30）。 */
        const val NO_HOLDINGS_CAP = 30.0

        /** 降级（有净值相关性、无成分股）时的分数上限。 */
        const val DEGRADED_CAP = 30.0

        /** 只剩名称证据时的分数上限：这种结果不该和"有关联"的答案并排展示。 */
        const val NAME_ONLY_CAP = 15.0

        /** 板块侧算相关性时最多取多少只成分股（每只一次 K 线请求）。 */
        const val MAX_BOARD_STOCKS = 8
    }
}
