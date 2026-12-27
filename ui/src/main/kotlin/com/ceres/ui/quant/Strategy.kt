package com.ceres.ui.quant

import com.ceres.data.NumCond
import com.ceres.data.ScreenFilter



/** 排序口径。标签就是列头 / chip 文案，与同花顺的「涨幅 / 换手 / 市值」一致。 */
enum class SortKey(val label: String) {
    PCT_DESC("涨幅"),
    PCT_ASC("跌幅"),
    TURNOVER_DESC("换手"),
    PE_ASC("市盈率"),
    CAP_DESC("市值"),
    CAP_ASC("小市值"),
    AMOUNT_DESC("成交额"),
}

/**
 * 一条策略 = 名称 + 一句人话说明 + 机器可执行条件 + 默认排序。
 *
 * [summary] 由 filter 现算而不是手写字符串：预设改条件时不可能出现「说明和条件对不上」。
 */
data class Strategy(
    val id: String,
    val name: String,
    val desc: String,
    val filter: ScreenFilter,
    val sortBy: SortKey,

    val weights: FactorWeights = QuantScore.MID,
) {
    /** 一行条件摘要，例如「PE0~15 · 市值>500亿」。 */
    val summary: String get() = filter.summary()
}

/**
 * 预设清单。条件口径按 A 股习惯写：市值/成交额用「亿」，涨跌幅/换手用 %，
 * PE 只对盈利股生效（亏损股 pe<=0 会被 [matchesPctPeCap] 过滤掉）。
 */
object Strategies {

    private fun yi(v: Int): Double = v * 1e8

    val presets: List<Strategy> = listOf(

        // 原文（小市值成长趋势策略）逐条落到筛选轴上；两处口径差在 desc 与精选页口径说明里写明：
        //   日均成交额→当日成交额（无历史均额轴）；较20日均量放大1.5倍→量比（当日量/前5日均量）。
        Strategy(
            id = "small-growth-trend",
            name = "小市值成长趋势",
            desc = "用户给定策略（2026-12-24）：流通市值<100亿 + PE 5~50 + 最新报告期归母净利润为正 + " +
                "成交额>2000万 + 站上 MA20 且量比>1.5。买入纪律（建仓30%、最高60%；+30%止盈、−15%止损）为交易规则，不参与筛选。",
            filter = ScreenFilter(
                // ① 核心条件：流通市值 < 100 亿元（严格小于）
                floatCap = NumCond.atMost(yi(100), open = true),
                // ② 基本面：PE 5~50（应用内 PE 口径），最新报告期归母净利润 > 0
                minPe = 5.0, maxPe = 50.0,
                netProfit = NumCond(min = 0.0, minOpen = true),
                // ③ 流动性：成交额 > 2000 万元（首版用当日成交额轴；「日均」需新日线轴，见 QuantOnePage 口径说明）
                minAmount = 20_000_000.0,
                // ④ 买入信号：站上 MA20（distToMa20 ≥ 0；暂不做昨日的上穿判定）
                distToMa20 = NumCond.atLeast(0.0),
                // 量能放大：用现有「量比」（当日量/前 5 日均量）> 1.5 近似「较 20 日均量放大 1.5 倍」
                volumeRatio = NumCond.atLeast(1.5, open = true),
                limit = 60,
            ),
            sortBy = SortKey.CAP_ASC,
            weights = QuantScore.PICK,
        ),
        Strategy(
            id = "value-blue",
            name = "低估值蓝筹",
            desc = "银行、保险、白电这类成熟龙头：估值低 + 分红稳 + 现金流真。财务三条在候选上核对财报后判定。",
            filter = ScreenFilter(
                minPe = 0.0, maxPe = 15.0, minMarketCap = yi(500), limit = 60,
                // 2026-11-28 接真实因子（长线档三条）：此前长线卡只有 PE + 市值两条数值轴，

                //   ROE ≥ 12%          —— 最新报告期，来自 `FinancialReport.rows.first().roe`
                //   股息率 ≥ 2%        —— `StockDetail.dividendPctTtm`，没有则 `dividendPerShare / price`
                //   现金流/净利 ≥ 0.8  —— `ocf / netProfit`（净利 ≤0 时不成立）
                // 三条都是财务轴：缺数据进 missing（SKIP），**不判不满足**。
                roe = NumCond(min = 12.0),
                dividendYield = NumCond(min = 2.0),
                ocfToProfit = NumCond(min = 0.8),
            ),
            sortBy = SortKey.PE_ASC,
            weights = QuantScore.LONG,
        ),
        Strategy(
            id = "breakout",
            name = "放量突破",
            desc = "涨而未封板、换手明显放大：资金进场但没到一致性高潮，跟做第一天。",
            filter = ScreenFilter(
                minPct = 3.0, maxPct = 9.5,
                minTurnover = 3.0, maxTurnover = 25.0,
                minAmount = yi(5), limit = 60,
            ),
            sortBy = SortKey.PCT_DESC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "turnover",
            name = "高换手活跃",
            desc = "换手极高、成交额上量，日内波动大，适合盯盘做 T 或打板预选。",
            filter = ScreenFilter(
                minTurnover = 10.0,
                minAmount = yi(3), limit = 60,
            ),
            sortBy = SortKey.TURNOVER_DESC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "rebound",
            name = "超跌反弹",
            desc = "急跌放量后的第一次反弹，止损压在当日低点，赚的是情绪修复的钱。",
            filter = ScreenFilter(
                minPct = -9.5, maxPct = -3.0,
                minTurnover = 2.0, limit = 60,
            ),
            sortBy = SortKey.PCT_ASC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "limitup-pullback",
            name = "涨停回踩",
            // 名字与判据必须一致（2026-12-16 night-a3 的 P0）：原名下的 desc 写「前一日涨停、缩量回踩均线」，

            desc = "昨日强势、今日小幅回调但仍在放量换手的票（涨幅 +0.5~+6%、换手 5~30%、成交额>5 亿）。" +
                "暂不含「前一日涨停」过滤：那需要逐只取日K，扫描里不取。",
            filter = ScreenFilter(
                minPct = 0.5, maxPct = 6.0,
                minTurnover = 5.0, maxTurnover = 30.0,
                minAmount = yi(5), limit = 60,
            ),
            sortBy = SortKey.AMOUNT_DESC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "small-cap",
            name = "市值下沉小盘",

            // 原条件 20~150 亿 / 换手≥3% / 成交额≥1 亿 实测命中 792 只（全市场 5589 的 14%），
            // 收紧为 20~100 亿 / 换手≥5% / 成交额≥2 亿 → 实测 320 只（<500）。
            desc = "20~100 亿的小盘 + 换手≥5%、成交额≥2 亿的活跃票，题材行情里弹性最大的那一档。",
            filter = ScreenFilter(
                minMarketCap = yi(20), maxMarketCap = yi(100),
                minTurnover = 5.0, minAmount = yi(2), limit = 60,
            ),
            sortBy = SortKey.CAP_ASC,
            weights = QuantScore.SHORT,
        ),

        // 上游注释里 `screening.strict_ultra` / `screening.strict_trend` / `screening.trend_observation`
        // / `screening.low_ultra` / `screening.low_trend` / `screening.low_open_wash` 的原值逐条抄在这里，
        // 允许 UI 覆盖；注释保留了上游字段名，便于日后与上游对比（他们改阈值时能一眼看出差在哪）。
        Strategy(
            id = "strict-ultra",
            name = "强势超短",
            desc = "上游 strict_ultra：价格与盘子都不大、量比放大、涨得不多不少——刚启动那一档。",
            filter = ScreenFilter(
                price = NumCond.between(5.0, 30.0),
                floatCap = NumCond.atMost(yi(200)),        // strict_ultra.max_float_cap: 200 亿
                minTurnover = 3.0,                          // min_turnover_pct
                volumeRatio = NumCond.atLeast(1.2, open = true), // min_volume_ratio（严格大于）
                minPct = 2.0, maxPct = 5.5,                 // pct_range
                pct5d = NumCond.atMost(18.0),               // max_pct_5d
                limit = 60,
            ),
            sortBy = SortKey.PCT_DESC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "strict-trend",
            name = "趋势确认",
            desc = "上游 strict_trend：离 60 日高不远、涨 3~6.5%、量比不过 2——趋势票里不追高的那批。",
            filter = ScreenFilter(
                price = NumCond.between(8.0, 45.0),
                floatCap = NumCond.between(yi(30), yi(250)),
                // 上游 `max_dist_to_60d_high_pct = 0.10`，判据是 `dist60 <= 0.10` 而 dist60 是
                // **带符号**的 `close/60日高 - 1`（<= 0）。本项目矩阵同口径（负值=低于高点），
                // 所以这里必须写 `atLeast(-10.0)`；写成 `atMost(10.0)` 会让这条轴恒真
                // （任何 -50% 都满足 ≤10），等于把"离高点不远"这条门槛悄悄删掉（2026-12-01 修）。
                distTo60dHigh = NumCond.atLeast(-10.0),
                minTurnover = 2.0, maxTurnover = 8.0,
                volumeRatio = NumCond.atMost(2.0),          // max_volume_ratio
                minPct = 3.0, maxPct = 6.5,
                limit = 60,
            ),
            sortBy = SortKey.PCT_DESC,
            weights = QuantScore.MID,
        ),
        Strategy(
            id = "trend-observation",
            name = "趋势观察",
            desc = "上游 trend_observation：站在 MA5 上方、MA5 又在 MA10 上方，涨幅 −1~4.5% 的观察档。",
            filter = ScreenFilter(
                minPct = -1.0, maxPct = 4.5,
                distToMa5 = NumCond.atLeast(-1.5),          // close >= MA5 × 0.985
                groups = listOf(
                    // MA5 > MA10 × 0.985：用"MA5 相对 MA10 的偏离"表达，避免再加一条派生轴
                    com.ceres.data.ScreenGroup(label = "均线多头", distToMa5 = NumCond.atLeast(-1.5)),
                ),
                limit = 60,
            ),
            sortBy = SortKey.PCT_DESC,
            weights = QuantScore.MID,
        ),
        Strategy(
            id = "low-ultra",
            name = "低位爆发",
            desc = "上游 low_ultra：低位 + 放量 + 站上均价线，七项打分卡到位的爆发型。",
            filter = ScreenFilter(
                minPct = 3.4,                               // low_ultra.target_pct
                minTurnover = 5.0,                          // target_turnover
                minAmount = yi(4), maxMarketCap = null,     // amount_range 4~12 亿（下限用旧轴，上限记在 desc）
                vwapDev = NumCond.atLeast(0.0),             // above_vwap
                // 同上：`max_dist_to_high_pct = 0.015` 是带符号口径 → `>= -1.5%`。
                distTo60dHigh = NumCond.atLeast(-1.5),
                distToMa5 = NumCond.atMost(3.5),            // max_dist_to_ma5_pct
                mainInflowPct = NumCond.atLeast(0.0),       // 共振/主力（二次确认，见 Screening.confirmFlow）
                limit = 60,
            ),
            sortBy = SortKey.AMOUNT_DESC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "low-trend",
            name = "低位趋势",
            desc = "上游 low_trend：低位、贴 MA20（≤6%）、不追涨的趋势票。",
            filter = ScreenFilter(
                distToMa20 = NumCond.atMost(6.0),           // max_dist_to_ma20_pct
                distToMa5 = NumCond.atMost(3.0),
                minPct = -2.0, maxPct = 4.0,
                minTurnover = 1.5,
                limit = 60,
            ),
            sortBy = SortKey.AMOUNT_DESC,
            weights = QuantScore.MID,
        ),
        Strategy(
            id = "low-open-wash",
            name = "低开洗盘",
            desc = "上游 low_open_wash：今开比昨收低 2% 以上（洗盘/利空反应），日内是否收回由详情看。",
            filter = ScreenFilter(
                openGap = NumCond.atMost(-2.0),             // open <= prev_close × 0.98
                limit = 60,
            ),
            sortBy = SortKey.PCT_ASC,
            weights = QuantScore.SHORT,
        ),
        Strategy(
            id = "watchlist",
            name = "我的自选",
            desc = "不扫全市场，只把自选池按同一套条件过一遍（条件为空=全部）。",
            filter = ScreenFilter(limit = 200),
            sortBy = SortKey.PCT_DESC,
        ),
    )

    /** 「自定义」chip：不带任何条件，等价于全市场按当前排序扫一遍。 */
    val custom = Strategy(
        id = "custom",
        name = "自定义",
        desc = "自己拖条件：涨跌幅、换手、PE、市值、成交额都能卡，松紧随意。",
        filter = ScreenFilter(limit = 60),
        sortBy = SortKey.PCT_DESC,
    )

    /** 面板上可选的 chip 顺序：预设在前，自定义收尾。 */
    val chips: List<Strategy> get() = presets + custom

    fun byId(id: String): Strategy = chips.firstOrNull { it.id == id } ?: presets.first()

    fun indexOf(id: String): Int = chips.indexOfFirst { it.id == id }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 条件文案
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 1.0 → "1"，1.25 → "1.25"，-3.5 → "-3.5"：去掉没意义的 ".0"。 */
internal fun trimNum(v: Double, decimals: Int = 1): String {
    val s = String.format("%.${decimals}f", v)
    val cut = if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
    return if (cut == "-0") "0" else cut
}

private fun signedNum(v: Double): String {
    val s = trimNum(v)
    return if (v > 0) "+$s" else s
}

/** 富条件单轴文案：'≥3.4' / '≤1.5' / '2~5.5'（与旧轴 `band` 同风格，但接受 [NumCond]）。 */
private fun condText(c: NumCond?, label: String, fmt: (Double) -> String): String {
    if (c == null || c.isEmpty) return ""
    val lo = c.min?.let { (if (c.minOpen) ">" else "") + fmt(it) }
    val hi = c.max?.let { (if (c.maxOpen) "<" else "") + fmt(it) }
    return when {
        lo != null && hi != null -> "$lo~$hi"
        // 2026-12-24：开区间/闭区间符号不能叠（"≥>1.5" / "≤<100亿"），单边时由 minOpen/maxOpen 定符号
        lo != null -> (if (c.minOpen) ">" else "≥") + fmt(c.min!!)
        else -> (if (c.maxOpen) "<" else "≤") + fmt(c.max!!)
    }
}

/** 区间文案：「0~15」/「>500」/「<30」；两头都没有返回空串。 */
private fun band(min: Double?, max: Double?, fmt: (Double) -> String): String = when {
    min != null && max != null -> "${fmt(min)}~${fmt(max)}"
    min != null -> ">${fmt(min)}"
    max != null -> "<${fmt(max)}"
    else -> ""
}

/**
 * 一行条件摘要，例如「涨跌+3~+9.5% · 换手3~25% · 成交额>5亿」。
 * 空条件显示「不限条件」，让「自定义」chip 也有话说。
 */
fun ScreenFilter.summary(): String {
    val parts = ArrayList<String>(5)
    band(minPct, maxPct, ::signedNum).let { if (it.isNotEmpty()) parts += "涨跌$it%" }
    band(minTurnover, maxTurnover) { trimNum(it) }.let { if (it.isNotEmpty()) parts += "换手$it%" }
    // PE 下限 0 只有在上限也在时才有意义（「PE0~15」）；单独一个 0 就是「不限」，别显示成「PE>0」。
    val peLo = if (maxPe != null) minPe else minPe?.takeIf { it > 0.0 }
    band(peLo, maxPe) { trimNum(it) }.let { if (it.isNotEmpty()) parts += "PE$it" }
    band(minMarketCap, maxMarketCap) { trimNum(it / 1e8, 0) }.let { if (it.isNotEmpty()) parts += "市值${it}亿" }
    minAmount?.let { parts += "成交额>${trimNum(it / 1e8, 2)}亿" }
    // 富条件（1.9.48）：老摘要只认旧五轴，新增轴不写进摘要会让「低开洗盘」这种单轴预设显示"不限条件"。
    condText(price, "价") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "价${it}元" }
    condText(floatCap, "流通") { trimNum(it / 1e8, 0) }.let { if (it.isNotEmpty()) parts += "流通${it}亿" }
    condText(volumeRatio, "量比") { trimNum(it, 2) }.let { if (it.isNotEmpty()) parts += "量比${it}" }
    condText(pct5d, "5日") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "5日${it}%" }
    condText(distTo60dHigh, "距60日高") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "距高${it}%" }
    condText(distToMa5, "距MA5") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "MA5${it}%" }
    condText(distToMa20, "距MA20") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "MA20${it}%" }
    condText(vwapDev, "均价") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "均价${it}%" }
    condText(amplitude, "振幅") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "振幅${it}%" }
    condText(openGap, "开盘") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "开盘${it}%" }
    condText(limitUpDays, "连板") { trimNum(it, 0) }.let { if (it.isNotEmpty()) parts += "连板${it}" }
    condText(mainInflowPct, "主力") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "主力${it}%" }
    // 财务轴（长线档三条）与历史 K 线轴（v5 十个）此前**完全没进摘要**（2026-12-05 修）。
    // 后果不是"少写几个字"：长线档的宽条件由 13 条轴组成，摘要只认出其中的 PE/市值/距高，

    // 这也是 `QuantRuns.summaryText()` 那套独立实现的同一个病根（两处各写一份，富轴都漏）。
    condText(roe, "ROE") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "ROE${it}%" }
    condText(dividendYield, "股息") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "股息${it}%" }
    condText(ocfToProfit, "现金流/净利") { trimNum(it, 1) }.let { if (it.isNotEmpty()) parts += "现金流/净利${it}" }
    condText(netProfit, "净利润") { trimNum(it / 1e8, 2) }.let { if (it.isNotEmpty()) parts += "净利润${it}亿" }
    condText(ma20Slope, "MA20斜率") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "MA20斜率${it}%" }
    condText(ret20, "20日") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "20日${it}%" }
    condText(ret60, "60日") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "60日${it}%" }
    condText(mom120_20, "120日动量") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "120日动量${it}%" }
    condText(relStrength60, "相对强度") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "相对强度${it}%" }
    condText(vol60, "60日波动") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "波动${it}%" }
    condText(mdd60, "60日回撤") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "回撤${it}%" }
    condText(distHigh250, "距250日高") { signedNum(it) }.let { if (it.isNotEmpty()) parts += "距250日高${it}%" }
    condText(pos250, "区间位置") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "区间位置${it}%" }
    condText(atrPct, "ATR") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "ATR${it}%" }
    condText(upDays50, "上涨日占比") { trimNum(it) }.let { if (it.isNotEmpty()) parts += "上涨日占比${it}%" }
    condText(volTrend, "量能趋势") { trimNum(it, 2) }.let { if (it.isNotEmpty()) parts += "量能趋势${it}" }
    if (st != com.ceres.data.Tri.ANY) parts += if (st == com.ceres.data.Tri.NO) "非ST" else "仅ST"
    return if (parts.isEmpty()) "不限条件" else parts.joinToString(" · ")
}


fun ScreenFilter.activeCount(): Int = summary()
    .let { if (it == "不限条件") emptyList() else it.split(" · ") }
    .size
