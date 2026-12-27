package com.ceres.ui.quant

import com.ceres.data.Bar
import com.ceres.data.FlowSnapshot
import com.ceres.data.Missing
import com.ceres.data.NumCond
import com.ceres.data.Quote
import com.ceres.data.localdb.DerivedMatrix
import com.ceres.data.RiskLevel
import com.ceres.data.ScreenFilter
import com.ceres.data.ScreenHit
import com.ceres.data.ScreenGroup
import com.ceres.data.Tri
import com.ceres.data.units.SecurityKind
import com.ceres.data.units.Units
import java.util.Locale
import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange


data class Derived(
    val volumeRatio: Double? = null,
    /** 5 日平均换手率%（矩阵 TURNOVER5 列；缺流通股本时 null）。 */
    val turnover5: Double? = null,
    val pct5d: Double? = null,
    val distTo60dHigh: Double? = null,
    val distToMa5: Double? = null,
    val distToMa10: Double? = null,
    val distToMa20: Double? = null,
    /** MA20 斜率 %：`(今日 MA20 / 昨日 MA20 − 1) × 100`，>0 = MA20 在往上走。唯一来源矩阵 v4 列。 */
    val ma20Slope: Double? = null,
    val vwapDev: Double? = null,
    val mainInflowPct: Double? = null,
    val inflow5m: Double? = null,
    val limitUpDays: Double? = null,
    val openGap: Double? = null,
    val risk: RiskLevel = RiskLevel.UNKNOWN,
    /** 最新报告期 ROE（%）。来源 `FinancialReport.rows.first().roe`，没拿到就 null（**不是 0**）。 */
    val roe: Double? = null,
    /** 股息率（%）：优先 `Quote.dividendPctTtm`，否则 `dividendPerShare / price × 100`（需 `dividendKnown`）。 */
    val dividendYield: Double? = null,
    /** 经营现金流 ÷ 净利润（倍）；净利 ≤0 时不成立 → null，不做负数比值。 */
    val ocfToProfit: Double? = null,
    /** 最新报告期归母净利润（元）。来自 `FundamentalBrief.netProfit`；缺 = null（不是 0）。 */
    val netProfit: Double? = null,

    // ── 历史 K 线时序量（v5 矩阵列，2026-12-04）──
    // 全部来自 `DerivedMatrix.Col` 的对应列，**不在这里重算**（同 §P0-C 的教训：
    // 两处各算一份必然给出不同口径，粗筛就会静默砍票）。
    val ret20: Double? = null,
    val ret60: Double? = null,
    val mom120_20: Double? = null,
    val relStrength60: Double? = null,
    val vol60: Double? = null,
    val mdd60: Double? = null,
    val distHigh250: Double? = null,
    val pos250: Double? = null,
    val atrPct: Double? = null,
    val upDays50: Double? = null,
    val volTrend: Double? = null,
) {
    companion object {
        /** 一条派生量都没有（数据层没给日线/逐笔）时的空壳，判定会如实进 `missing`。 */
        val EMPTY = Derived()

        /**
         * 从行情 + 日线 + 逐笔派生。
         *
         * [bars] 必须是**升序**（最后一根是今天）且已含当日；[bars] 为 null/空时所有需要日线的轴留 null。
         * VWAP 用 `amount / (volume × 100)`（A 股 volume 单位是手）推算，同时校验它与成交额量级一致，
         * 明显不合理（≤0 或偏离现价 20 倍以上）就当作拿不到，避免除错单位后算出漂亮的假数字。
         */
        fun of(
            quote: Quote,
            bars: List<Bar>? = null,
            flow: FlowSnapshot? = null,
            risk: RiskLevel = RiskLevel.UNKNOWN,
        ): Derived {
            val bs = bars.orEmpty()
            val closes = bs.map { it.close }.filter { it > 0.0 }
            val vols = bs.map { it.volume }
            val px = quote.price

            // 2026-11-27 修 P0-C：5 日涨幅 / 距 60 日高 / MA 距离**不再在这里重算**。
            // 以前这里用 `closes.takeLast(60).maxOrNull()`（收盘口径），而派生矩阵用 `high`，
            // 两条口径对同一只票给出不同的"距 60 日高"，实测 35% 的票在粗筛就被静默砍掉。
            // 现在这三个轴（以及 pct5d、ma5/10/20 距离）**唯一事实源是 `DerivedMatrix.Row`**，
            // 由 `Row.toDerived()` 填进来；没拿到 Row 就留 null 进 `missing`，绝不自己算一份。
            val volumeRatio = if (vols.size >= 6 && quote.volume > 0.0) {
                val base = vols.dropLast(1).takeLast(5).average()
                if (base > 0.0) quote.volume / base else null
            } else null

            // 连板数：从最后一根往前数"涨幅 ≥ 9.8% 且收盘=最高"的连续根数
            val limitUpDays = if (closes.size >= 2) {
                var n = 0
                for (i in closes.indices.reversed()) {
                    if (i == 0) break
                    val prev = closes[i - 1]
                    if (prev <= 0.0) break
                    val chg = pctChange(closes[i], prev, PctBasis.PREV_BAR) ?: break
                    val bar = bs[i]
                    if (chg >= LIMIT_UP_PCT - 0.2 && bar.close >= bar.high * 0.999) n++ else break
                }
                n.toDouble()
            } else null

            val vwapDev = run {
                val unit = if (quote.volumeUnit == com.ceres.data.VolumeUnit.HANDS) 100.0 else 1.0
                val vwap = if (quote.volume > 0.0) quote.amount / (quote.volume * unit) else 0.0
                if (vwap > 0.0 && px > 0.0 && px / vwap in 0.05..20.0) {
                    pctChange(px, vwap, PctBasis.REF)   // 口径：相对当日 VWAP
                } else null
            }

            val mainInflowPct = mainInflowPctOf(flow, quote.amount)
            val inflow5m = if (flow != null && flow.flow5m.isFinite()) flow.flow5m else null

            return Derived(
                volumeRatio = volumeRatio,
                // 五个日线派生轴只从 `DerivedMatrix.Row` 来（见上），这里必须留空，
                // 否则"两处各算一遍"的坑会以另一种形式复活。
                pct5d = null,
                distTo60dHigh = null,
                distToMa5 = null,
                distToMa10 = null,
                distToMa20 = null,
                vwapDev = vwapDev,
                mainInflowPct = mainInflowPct,
                inflow5m = inflow5m,
                limitUpDays = limitUpDays,
                openGap = if (quote.prevClose > 0.0 && quote.open > 0.0) {
                    pctChange(quote.open, quote.prevClose, PctBasis.OPEN)   // 口径：今开相对昨收
                } else null,
                risk = risk,
            )
        }

        /**
         * 连板判定阈值。9.8% 而不是 10%：主板涨停 10%、创业板/科创板 20%、ST 5%，
         * 这里只服务"连板数"这一个近似量（`rule_config.py` 的 `limitup` 口径），
         * 严格按品种涨停价判需要 `quote.limitUp`，那条路见 `ShortPool`。
         */
        const val LIMIT_UP_PCT = 9.8
    }
}

/** 判定结果的两半：命中与否 + 打分。 */
object Screening {

    /** A 股涨停幅度（只用于文案，判定用 [Derived.LIMIT_UP_PCT]）。 */
    private const val ST_PREFIX = "ST"

    /**
     * 各轴权重。**合计不是 100**（当前 13 项相加 150）—— 注释原来写「合计 100」是错的。
     * 权重只表示相对重要性，不要求归一：打分处 `score = earned * 100 / avail`
     * 会按"这次实际参与的权重和"归一化，所以总和不影响最终分落在 0–100。
     * 缺数据不进分母（`avail`），所以长线档在财务取不到时分母只有两条轴。
     */
    const val W_LEGACY = 30
    const val W_VOLUME_RATIO = 12
    const val W_PCT5D = 12
    const val W_DIST_HIGH = 10
    const val W_MA = 10
    const val W_VWAP = 8
    const val W_AMPLITUDE = 6
    const val W_FLOW = 12

    /**
     * 长线档的三条财务轴（2026-11-28 接）：低估值 + 高股息 + 盈利质量。
     *
     * 权重比短线轴小：这三条是**季度级**信息，同一只票三个月不变，
     * 给太高权重会让"今天正好出财报"盖过价格与量能。
     */
    const val W_ROE = 10
    const val W_DIVIDEND = 8


    const val W_MOMENTUM = 14
    const val W_RISK = 10
    const val W_QUALITY = 8

    /**
     * 判定一只票。返回 null = 不命中（且不是因为缺数据）。
     *
     * 命中但带 `missing` 的行**仍然算命中**——这是 SKIP 的语义；要"缺就否决"的轴请把
     * `NumCond.missing` 设成 [Missing.REQUIRE]，那样缺数据会直接判 false。
     */
    fun evaluate(filter: ScreenFilter, quote: Quote, d: Derived): ScreenHit? {
        val reasons = ArrayList<String>(8)
        val missing = ArrayList<String>(4)
        var earned = 0
        var avail = 0

        // ---- 0. 交易范围：指数/基金/转债不进股票选股结果（数据层 `Units` 是唯一判据）----
        if (Units.kindOf(quote.secid) != SecurityKind.STOCK) return null
        // 停牌的唯一判据放在**一处**（原来下面 `when (filter.suspended)` 里
        // `Tri.ANY` 与 `Tri.NO` 写的是同一个动作 `if (quote.suspended) return null`，
        // 等于"不限停牌"与"只要非停牌"没有区别 —— 三态退化成两态，是 2026-12-08 实测抓出的死分支）。
        // 现在如实收敛：
        //  · `Tri.YES`（只要停牌）→ 放行，但下面 `price <= 0.0` 仍会剔除无有效价的票；
        //  · `Tri.ANY` / `Tri.NO` → 都排除停牌票。**为什么 ANY 也不能放行**：数据层对停牌股
        //    给的是"昨日收盘 + suspended=true"，`ui/src/main/kotlin/com/ceres/ui/quant/QuantFilter.kt:87`
        //    的 `!suspended && price > 0.0` 也印证停牌票没有可交易的现价；
        //    放进来只会得到一条"价格是旧的、涨跌幅是 0"的假命中。
        // 所以这里**不再假装三态**：写死一个判据，并把 UI 侧的三态选项收成两态。
        if (quote.suspended && filter.suspended != Tri.YES) return null
        if (quote.price <= 0.0) return null

        // ---- 1. 离散轴 ----
        val isSt = quote.name.startsWith(ST_PREFIX) || quote.name.startsWith("*$ST_PREFIX")
        when (filter.st) {
            Tri.ANY -> Unit
            Tri.NO -> if (isSt) return null
            Tri.YES -> if (!isSt) return null
        }
        // 停牌已在 §0 那一处判完（见那条注释）；这里只剩 YES 的正向要求。
        if (filter.suspended == Tri.YES && !quote.suspended) return null
        if (filter.markets.isNotEmpty()) {
            val mk = marketKeyOf(quote.secid)
            if (mk != null && mk !in filter.markets) return null
        }
        if (filter.risk.isNotEmpty() && d.risk !in filter.risk) return null

        // ---- 2. 旧轴（保守：缺值即否决）----
        avail += W_LEGACY
        val (legacyOk, legacyJudged) = legacyPass(filter, quote, reasons, missing)
        if (!legacyOk) return null
        earned += W_LEGACY

        // ---- 3. 新轴（缺值 SKIP：进 missing，不扣分也不否决）----
        val axes = listOf(
            Axis("量比", filter.volumeRatio, d.volumeRatio, W_VOLUME_RATIO, "%.2f"),
            Axis("5日涨幅", filter.pct5d, d.pct5d, W_PCT5D, "%+.2f%%"),
            Axis("距60日高", filter.distTo60dHigh, d.distTo60dHigh, W_DIST_HIGH, "%+.2f%%"),
            Axis("MA5距离", filter.distToMa5, d.distToMa5, W_MA, "%+.2f%%"),
            Axis("MA10距离", filter.distToMa10, d.distToMa10, 0, "%+.2f%%"),
            Axis("MA20距离", filter.distToMa20, d.distToMa20, 0, "%+.2f%%"),
            // 趋势池的"MA20 斜率向上"：与"离 MA20 多远"是两件事，必须分开判
            // （价格可以贴着 MA20，而 MA20 正在往下走 —— 那是下跌趋势里的反弹）。
            Axis("MA20斜率", filter.ma20Slope, d.ma20Slope, W_MA, "%+.2f%%"),
            Axis("VWAP偏离", filter.vwapDev, d.vwapDev, W_VWAP, "%+.2f%%"),
            Axis("振幅", filter.amplitude, quote.amplitude.takeIf { it > 0.0 }, W_AMPLITUDE, "%.2f%%"),
            Axis("主力净占比", filter.mainInflowPct, d.mainInflowPct, W_FLOW, "%+.2f%%"),
            Axis("5分钟流入", filter.inflow5m, d.inflow5m, 0, "%.0f"),
            Axis("连板数", filter.limitUpDays, d.limitUpDays, 0, "%.0f"),
            Axis("现价", filter.price, quote.price.takeIf { it > 0.0 }, 0, "%.2f"),
            Axis("开盘缺口", filter.openGap, d.openGap, 0, "%+.2f%%"),
            Axis("流通市值", filter.floatCap, quote.floatCap.takeIf { it > 0.0 }, 0, "%.0f"),
            // 长线档三条（财务）：缺数据一律 SKIP 进 missing —— 财报没拿到不等于公司不赚钱。
            Axis("ROE", filter.roe, d.roe, W_ROE, "%.2f%%"),
            Axis("股息率", filter.dividendYield, d.dividendYield, W_DIVIDEND, "%.2f%%"),
            Axis("现金流/净利", filter.ocfToProfit, d.ocfToProfit, W_QUALITY, "%.2f"),
            // 量化「精选」档首条策略的盈利条件：最新报告期归母净利润为正（元）。0 权重：硬判不计分。
            Axis("净利润", filter.netProfit, d.netProfit, 0, "%.0f"),
            // ── 历史 K 线时序轴（v5）──
            // 权重说明：动量类给 W_MOMENTUM；波动/回撤是"风险"类，进了条件就说明在意，给同样权重；
            // 区间位置与量能趋势只作辅助，权重 0（不计分，但条件是硬判）。
            Axis("20日收益", filter.ret20, d.ret20, W_MOMENTUM, "%+.2f%%"),
            Axis("60日收益", filter.ret60, d.ret60, W_MOMENTUM, "%+.2f%%"),
            Axis("120日动量", filter.mom120_20, d.mom120_20, W_MOMENTUM, "%+.2f%%"),
            Axis("60日相对强度", filter.relStrength60, d.relStrength60, W_MOMENTUM, "%+.2f%%"),
            Axis("60日波动率", filter.vol60, d.vol60, W_RISK, "%.2f%%"),
            Axis("60日最大回撤", filter.mdd60, d.mdd60, W_RISK, "%.2f%%"),
            Axis("距250日高", filter.distHigh250, d.distHigh250, 0, "%+.2f%%"),
            Axis("250日区间位置", filter.pos250, d.pos250, 0, "%.0f%%"),
            Axis("ATR占价", filter.atrPct, d.atrPct, W_RISK, "%.2f%%"),
            Axis("50日上涨占比", filter.upDays50, d.upDays50, 0, "%.0f%%"),
            Axis("量能趋势", filter.volTrend, d.volTrend, W_VOLUME_RATIO, "%.2f"),
        )
        for (a in axes) {
            val cond = a.cond ?: continue
            if (cond.isEmpty) continue
            // 缺依据的条件**不进分母**：界面明写「缺依据的条件不计入分母」，
            // 而这里若先 `avail += weight` 再记 missing，就等于"没数据也扣分"，
            // 评分会被缺数据拉低（1.9.56 样张：长线 6 只全因财报没核对掉到 53 分）。
            when (cond.matches(a.value)) {
                null -> missing += a.name
                false -> {
                    avail += a.weight  // 判过且没通过：进分母（这是"真的没达标"，与缺数据不同）
                    return null
                }
                true -> {
                    avail += a.weight
                    earned += a.weight
                    reasons += "${a.name} ${fmt(a.fmt, a.value)} ${cond.summary()}"
                }
            }
        }

        // ---- 4. 多组条件（组内 AND；OR 字段保留不实现）----
        val missed = ArrayList<String>(2)
        for (g in filter.groups) {
            val ok = groupPass(g, d, quote)
            if (!ok) {
                // 组条件不通过只记一笔，不参与命中（组是"额外口径"，不是必备门槛）。
                missed += if (g.label.isNotBlank()) "组「${g.label}」" else "附加条件组"
                continue
            }
            if (g.label.isNotBlank()) reasons += "组「${g.label}」通过"
        }

        val score = if (avail <= 0) 0 else (earned * 100.0 / avail).toInt().coerceIn(0, 100)
        // 已判轴数：**用于判断这条评分有没有区分度**。
        // 分母只含"判过并通过"的轴，所以长线档在财务取不到时，分母可能只有 2 条
        // （PE + 市值）——两只票都 100 分，但它们只是"两条都过了"，不是"完美命中"。

        // 口径与 `avail` 不同：`avail` 是权重和（W_LEGACY=30 单独就比 6 条轴还大），

        val judged = legacyJudged +
            axes.count { it.cond?.isEmpty == false && it.value != null } +
            filter.groups.size
        return ScreenHit(
            quote = quote,
            score = score,
            judgedAxes = judged,
            missingAxes = missing.size,
            reasons = reasons,
            missing = missing,
            missed = missed,
        )
    }

    /** 批量判定 + 按（分数降序、涨幅降序）排序。命中为零时返回空表，不补假行。 */

    fun evaluateAll(
        filter: ScreenFilter,
        quotes: List<Quote>,
        order: Comparator<ScreenHit>? = null,
        derived: (Quote) -> Derived = { Derived.EMPTY },
    ): List<ScreenHit> = quotes
        .mapNotNull { evaluate(filter, it, derived(it)) }
        .sortedWith(order ?: compareByDescending<ScreenHit> { it.score }.thenByDescending { it.quote.pct })

    /** 二次确认：主力/5 分钟流入这类"每只都要打一次接口"的轴，只对候选前 N 只做。 */
    fun confirmFlow(filter: ScreenFilter, hits: List<ScreenHit>, limit: Int = confirmLimit(filter.limit)): List<ScreenHit> {
        val need = filter.mainInflowPct?.isEmpty == false || filter.inflow5m?.isEmpty == false
        if (!need) return hits
        return hits.take(limit)
    }

    /** 二次确认的只数上限：3×limit，封顶 120（lead 定，写死在这里方便探针钉）。 */
    fun confirmLimit(limit: Int): Int = (limit * 3).coerceAtMost(120).coerceAtLeast(1)

    // ------------------------------------------------------------------ 内部

    private data class Axis(val name: String, val cond: NumCond?, val value: Double?, val weight: Int, val fmt: String)

    /**
     * 旧轴判定。返回值二元组 =（是否通过, **实际判过的条数**）。
     *
     * 为什么要把条数带出来：`judgedAxes` 原来是 `1 + …`，把整个 legacy 组当成 1 条，
     * 而这一组内部最多判 5 条（涨跌幅 / 换手率 / PE / 市值 / 成交额）。
     * 2026-12-08 出图实测：长线档四只银行股行内写「仅 1 条参与打分」，
     * 可同一行的 reasons 明明印着 `PE 5.4 · 市值 2300亿` —— **界面在自己打自己的脸**。
     * 宁可分母大一点也不能报一个错的数字（`docs` 的「不许假数据」）。
     */
    private fun legacyPass(
        filter: ScreenFilter,
        q: Quote,
        reasons: MutableList<String>,
        missing: MutableList<String>,
    ): Pair<Boolean, Int> {
        var judged = 0
        val m = filter.legacyMissing
        fun fail(): Boolean = m == Missing.REQUIRE
        // 缺值只有两种归宿（2026-12-27 修 P2「旧轴缺值提前放行」）：
        //   REQUIRE（默认）→ 否决整只票（与类注释约定 2 一致）；
        //   SKIP → **这一条不评**：记进 missing（界面才说得出"缺哪项"），然后继续判后面的旧轴。
        // 原来每条缺值都是 `return (!fail()) to judged` —— SKIP 时**提前结束整个函数**，
        // 后面所有旧轴条件一条都不判。函数级反例：SKIP + (涨跌幅 1~9%、市值 ≤50 亿)，
        // 无昨收（pct=null）、市值 200 亿 → 放行且 judged=0（行内印「已判 0 项全过」），
        // 而同一只票只要补上昨收就会被拒（同一条件两种结果，命中集随这批报价有没有昨收抖动）。
        // "缺值=不评、SKIP 不否决单条"本来就是其它三处的既有语义：
        // `coarsePredicate`（`null -> cond.missing == Missing.SKIP`）、`groupPass`、以及 GPU 内核
        // `app/src/main/cpp/ocl_bridge.c` 的 `if (v <= -1e29f) { if (requireMissing) return; }`。
        // CPU 这条对齐之后，三处才同一个口径。
        // 涨跌幅：pct 依赖 prevClose，没有昨收就没法算
        val pct = if (q.hasPrice && q.prevClose > 0.0) q.pct else null
        if (filter.minPct != null || filter.maxPct != null) {
            if (pct == null) {
                if (fail()) return false to judged
                missing += "涨跌幅"
            } else {
                if (filter.minPct != null && pct < filter.minPct) return false to judged
                if (filter.maxPct != null && pct > filter.maxPct) return false to judged
                reasons += "涨跌幅 ${fmt("%+.2f%%", pct)}"
                judged++
            }
        }
        val turnover = q.turnover.takeIf { it > 0.0 }
        if (filter.minTurnover != null || filter.maxTurnover != null) {
            if (turnover == null) {
                if (fail()) return false to judged
                missing += "换手率"
            } else {
                if (filter.minTurnover != null && turnover < filter.minTurnover) return false to judged
                if (filter.maxTurnover != null && turnover > filter.maxTurnover) return false to judged
                reasons += "换手率 ${fmt("%.2f%%", turnover)}"
                judged++
            }
        }
        val pe = q.pe.takeIf { it > 0.0 }
        if (filter.minPe != null || filter.maxPe != null) {
            // 亏损股/源缺列：PE 不可得 → REQUIRE 视为"不成立的 PE 条件"直接否决；
            // SKIP（预设显式声明"缺估值按未参与处理"）则只跳过这一条、别的大小仍照判。
            if (pe == null) {
                if (fail()) return false to judged
                missing += "PE"
            } else {
                if (filter.minPe != null && pe < filter.minPe) return false to judged
                if (filter.maxPe != null && pe > filter.maxPe) return false to judged
                reasons += "PE ${fmt("%.1f", pe)}"
                judged++
            }
        }
        val cap = q.marketCap.takeIf { it > 0.0 }
        if (filter.minMarketCap != null || filter.maxMarketCap != null) {
            if (cap == null) {
                if (fail()) return false to judged
                missing += "市值"
            } else {
                if (filter.minMarketCap != null && cap < filter.minMarketCap) return false to judged
                if (filter.maxMarketCap != null && cap > filter.maxMarketCap) return false to judged
                reasons += "市值 ${Units.fmtAmount(cap)}"
                judged++
            }
        }
        val amount = q.amount.takeIf { it > 0.0 }
        if (filter.minAmount != null) {
            if (amount == null) {
                if (fail()) return false to judged
                missing += "成交额"
            } else {
                if (amount < filter.minAmount) return false to judged
                reasons += "成交额 ${Units.fmtAmount(amount)}"
                judged++
            }
        }
        return true to judged
    }

    private fun groupPass(g: ScreenGroup, d: Derived, q: Quote): Boolean {
        val pairs = listOf(
            g.volumeRatio to d.volumeRatio,
            g.pct5d to d.pct5d,
            g.distTo60dHigh to d.distTo60dHigh,
            g.distToMa5 to d.distToMa5,
            g.distToMa20 to d.distToMa20,
            g.vwapDev to d.vwapDev,
        )
        for ((cond, v) in pairs) {
            if (cond == null || cond.isEmpty) continue
            // `!= true` 把 null（缺数据）与 false（不达标）合并处理 —— 违反本文件第 27 行的规则
            // 「缺数据不参与」：缺 MA5_DIST 的票（新上市不足 5 根、或该票没进派生矩阵）

            // 而真相是**这条条件根本没被评过**。与 `coarsePredicate` 的处理也对不上
            // （那边 `null -> cond.missing == Missing.SKIP` 会放行）。
            // 现在与判定层同口径：SKIP 的缺值不否决（记为"未评"），REQUIRE 的缺值否决。
            when (cond.matches(v)) {
                null -> if (cond.missing == com.ceres.data.Missing.REQUIRE) return false
                false -> return false
                true -> Unit
            }
        }
        return true
    }

    /** `cn`/`hk`/`us`/`fut`，与 `MarketMode.tag` 同口径；拆不出返回 null（当作不限制）。 */
    fun marketKeyOf(secid: String): String? {
        val head = secid.substringBefore('.', missingDelimiterValue = "")
        return when (head) {
            "1", "0" -> "cn"
            "116", "128" -> "hk"
            "105", "106", "107" -> "us"
            else -> null
        }
    }

    private fun fmt(pattern: String, v: Double?): String =
        if (v == null || !v.isFinite()) "—" else String.format(Locale.US, pattern, v)

    private fun NumCond.summary(): String {
        val lo = min?.let { (if (minOpen) ">" else "≥") + trimNum(it) } ?: ""
        val hi = max?.let { (if (maxOpen) "<" else "≤") + trimNum(it) } ?: ""
        return when {
            lo.isNotEmpty() && hi.isNotEmpty() -> "$lo 且 $hi"
            else -> lo + hi
        }
    }
}

/** 条件里是否有富轴（决定要不要在客户端再过滤一遍）与是否含"每只都要打接口"的流轴。 */
val ScreenFilter.hasRichAxes: Boolean get() = listOfNotNull(
    volumeRatio, pct5d, distTo60dHigh, distToMa5, distToMa10, distToMa20, ma20Slope, vwapDev, amplitude,
    mainInflowPct, inflow5m, limitUpDays, price, openGap, floatCap,
    ret20, ret60, mom120_20, relStrength60, vol60, mdd60, distHigh250, pos250, atrPct,
    upDays50, volTrend,
    // 2026-12-16 修 P0：财务三轴原来**不在这个名单里**，于是「低估值蓝筹」这种只带
    // pe/市值 + roe/股息/现金流的预设被判为"没有富轴"，`applyRich` 在
    // `if (!filter.hasRichAxes) return` 处直接返回 —— 财报整段（含整表快照）从未执行，
    // 页面于是对整批票说「缺 ROE/股息率/现金流」。名单漏一轴，等于该轴永远不判。
    roe, dividendYield, ocfToProfit, netProfit,
).any { !it.isEmpty } || groups.isNotEmpty() || st != Tri.ANY || suspended != Tri.ANY ||
    risk.isNotEmpty() || markets.isNotEmpty()

/** 财务轴（ROE / 股息率 / 现金流质量）：每只一次 `financials()`，只能在候选上二次核对。 */
val ScreenFilter.hasFundamentalAxes: Boolean
    get() = roe?.isEmpty == false || dividendYield?.isEmpty == false || ocfToProfit?.isEmpty == false ||
        netProfit?.isEmpty == false

/**
 * 股息率（%）的**唯一一处**口径（判定层 `Derived.dividendYield` 与打分器 `ScoreInput.dividendYield` 共用）。
 *
 * 优先级（三处来源按精度降序，**都用同一处公式**）：
 * 1. `StockDetail.dividendPctTtm`（tushare `daily_basic.dv_ttm`，真 TTM、不用乘现价），**必须 `dividendPctKnown`**；
 * 2. 退到 `StockDetail.dividendPerShare / quote.price × 100`，**必须 `dividendKnown`**；
 * 3. 再退到全市场分红快照的"最近年度每股现金" `cashPerShare / quote.price × 100`
 *    （打分路径用这条 —— `QuantScoreInputs.collect` 拿的是 `DividendSnapshot.loadCached()` 整表，没有 detail）。
 *
 * [keepZero]：`false`（展示/筛选口径）把 0.0 当"没有"（旧行为不变）；`true`（打分口径）把
 * "披露过但不分红"的 0% **当真实值参与排名**（否则它会冒充"没查到"而整族退出分母）。
 */
fun dividendYieldOf(
    quote: Quote,
    detail: com.ceres.data.StockDetail? = null,
    cashPerShare: Double? = null,
    keepZero: Boolean = false,
): Double? {
    if (quote.price <= 0.0) return null
    // 每股现金 → 股息率（%）。**唯一一处**比值算百分比（`pct_basis_check` 允许的存量额度里算这一处）：
    // 股息率是 `现金/价格 × 100`，不是涨幅，所以不能用 `pctChange(..., PctBasis.X)`（那会做成 (a/ref−1)*100）。
    fun yieldOf(cashPerShare: Double): Double = cashPerShare / quote.price * 100.0
    val d = detail
    if (d != null) {
        val ttm = d.dividendPctTtm
        if (d.dividendPctKnown && ttm.isFinite() && if (keepZero) ttm >= 0.0 else ttm > 0.0) return ttm
        val dps = d.dividendPerShare
        if (d.dividendKnown && dps.isFinite() && dps > 0.0) return yieldOf(dps)
    }
    return cashPerShare?.takeIf { it.isFinite() && it > 0.0 }?.let { yieldOf(it) }
}

/**
 * 把财报折进 [Derived]。
 *
 * 三条口径写清楚（缺一条就 null，不补 0）：
 * - ROE 取 **最新报告期**（`rows` 报告期降序，`first()` 就是最新）
 * - 股息率见 [dividendYieldOf]（口径只留那一处）
 * - 现金流质量 = `ocf / netProfit`，只在 **净利 > 0** 时成立（亏损股这个比值没有意义）
 */
fun Derived.withFundamentals(
    quote: Quote,
    report: com.ceres.data.FinancialReport?,
    detail: com.ceres.data.StockDetail? = null,
): Derived {
    val latest = report?.rows?.firstOrNull()
    val roe = latest?.roe?.takeIf { it.isFinite() }
    // 分红字段在 `StockDetail`（不在 `Quote`）：每股分红是"已实施年度"的数，
    // 股息率要用当前价算，所以只能拿到详情后现算；`dividendKnown=false` 时 0.0 只代表"没查到"。
    val div = dividendYieldOf(quote, detail)
    val quality = run {
        val np = latest?.netProfit
        val ocf = latest?.ocf
        if (np != null && ocf != null && np > 0.0 && ocf.isFinite()) ocf / np else null
    }
    val np = latest?.netProfit?.takeIf { it.isFinite() }
    return copy(roe = roe, dividendYield = div, ocfToProfit = quality, netProfit = np)
}

/** 资金轴（主力净占比 / 5 分钟流入）：每只都要单独打一次逐笔，只能做过候选二次确认。 */
val ScreenFilter.hasFlowAxes: Boolean
    get() = mainInflowPct?.isEmpty == false || inflow5m?.isEmpty == false

// ------------------------------------------------------------------ 派生矩阵（data 层 DerivedMatrix）

/**
 * 主力净流入占比（%）的**唯一公式**（判定层与 v2 打分共用，不许各写一份）：
 * `flow.mainNet / 当日成交额 × 100`；成交额 ≤0 或净额非有限 → null（缺不是 0）。
 */
fun mainInflowPctOf(flow: FlowSnapshot?, amount: Double): Double? =
    if (flow != null && amount > 0.0 && flow.mainNet.isFinite()) flow.mainNet / amount * 100.0 else null

// ─────────────────────────────────── 矩阵列 ↔ 判定轴：唯一接线表（v8 清单①）───────────────
//
// 同一份知识以前写在**四处**，任一处漏改都会分叉，且症状都不明显：
//  · 漏 `toDerived`         → 判定层拿到 null，记进 `missing`，"量比 ≥2" 变成"未参与"（T-077 的真因）
//  · 漏 `coarsePredicate`   → 粗筛放行一堆注定不中的票，慢但不报错
//  · 漏 `hasDerivedAxes`    → 根本不去扫矩阵，全走现算（慢，且换手永远缺）
//  · 漏 `evaluate` 的名单   → 条件根本没被判，却仍可能被粗筛放行
// 现在由 `DerivedMatrix.Col` 的元数据（wireKey/scoreOnly/unwiredReason）**唯一决定**：
// `axisWireOf`/`axisCondOf` 只按 `wireKey` 查下面的表，不再各写一份 when。
// 漏接线或写错键由 `QuantWiringSelfCheck.violations()` 报出。

/** 一列在 [Derived] 里的落点：读一次、写回一次。 */
class AxisWire(
    val read: (Derived) -> Double?,
    val write: (Derived, Double?) -> Derived,
)

/**
 * wireKey → [Derived] 落点的**唯一实现表**。
 *
 * 键与 [DerivedMatrix.Col.wireKey] 一一对应（由 `QuantWiringSelfCheck` 校验），
 * `AMPLITUDE20`/`AMPLITUDE`/v6 八列在 Col 元数据里显式标了 `unwiredReason`/`scoreOnly`，
 * 不在此表里。不许用近似字段顶替（"用别的字段凑"比缺数据更坏）。
 */
private val AXIS_WIRES: Map<String, AxisWire> = mapOf(
    "pct5d" to AxisWire({ it.pct5d }, { d, v -> d.copy(pct5d = v) }),
    "distTo60dHigh" to AxisWire({ it.distTo60dHigh }, { d, v -> d.copy(distTo60dHigh = v) }),
    "distToMa5" to AxisWire({ it.distToMa5 }, { d, v -> d.copy(distToMa5 = v) }),
    "distToMa10" to AxisWire({ it.distToMa10 }, { d, v -> d.copy(distToMa10 = v) }),
    "distToMa20" to AxisWire({ it.distToMa20 }, { d, v -> d.copy(distToMa20 = v) }),
    "turnover5" to AxisWire({ it.turnover5 }, { d, v -> d.copy(turnover5 = v) }),
    "volumeRatio" to AxisWire({ it.volumeRatio }, { d, v -> d.copy(volumeRatio = v) }),
    "ma20Slope" to AxisWire({ it.ma20Slope }, { d, v -> d.copy(ma20Slope = v) }),
    "ret20" to AxisWire({ it.ret20 }, { d, v -> d.copy(ret20 = v) }),
    "ret60" to AxisWire({ it.ret60 }, { d, v -> d.copy(ret60 = v) }),
    "mom120_20" to AxisWire({ it.mom120_20 }, { d, v -> d.copy(mom120_20 = v) }),
    "relStrength60" to AxisWire({ it.relStrength60 }, { d, v -> d.copy(relStrength60 = v) }),
    "vol60" to AxisWire({ it.vol60 }, { d, v -> d.copy(vol60 = v) }),
    "mdd60" to AxisWire({ it.mdd60 }, { d, v -> d.copy(mdd60 = v) }),
    "distHigh250" to AxisWire({ it.distHigh250 }, { d, v -> d.copy(distHigh250 = v) }),
    "pos250" to AxisWire({ it.pos250 }, { d, v -> d.copy(pos250 = v) }),
    "atrPct" to AxisWire({ it.atrPct }, { d, v -> d.copy(atrPct = v) }),
    "upDays50" to AxisWire({ it.upDays50 }, { d, v -> d.copy(upDays50 = v) }),
    "volTrend" to AxisWire({ it.volTrend }, { d, v -> d.copy(volTrend = v) }),
)

/** [DerivedMatrix.Col] → [Derived] 落点；`null` = Col 元数据明确声明了 scoreOnly/unwiredReason。 */
fun axisWireOf(col: DerivedMatrix.Col): AxisWire? = col.wireKey?.let { AXIS_WIRES[it] }

/** wireKey → [ScreenFilter] 条件字段（没有对应条件的列故意不入表）。 */
private val AXIS_CONDS: Map<String, (ScreenFilter) -> NumCond?> = mapOf(
    "pct5d" to { f -> f.pct5d },
    "distTo60dHigh" to { f -> f.distTo60dHigh },
    "distToMa5" to { f -> f.distToMa5 },
    "distToMa10" to { f -> f.distToMa10 },
    "distToMa20" to { f -> f.distToMa20 },
    "volumeRatio" to { f -> f.volumeRatio },
    "ma20Slope" to { f -> f.ma20Slope },
    "ret20" to { f -> f.ret20 },
    "ret60" to { f -> f.ret60 },
    "mom120_20" to { f -> f.mom120_20 },
    "relStrength60" to { f -> f.relStrength60 },
    "vol60" to { f -> f.vol60 },
    "mdd60" to { f -> f.mdd60 },
    "distHigh250" to { f -> f.distHigh250 },
    "pos250" to { f -> f.pos250 },
    "atrPct" to { f -> f.atrPct },
    "upDays50" to { f -> f.upDays50 },
    "volTrend" to { f -> f.volTrend },
    // turnover5 有意不在这里：ScreenFilter 没有 turnover5 字段（Model.kt 本轮不可改），
    // 判定层目前只通过 Derived.turnover5 读取矩阵值供打分，不做粗筛条件。
)

/**
 * [DerivedMatrix.Col] → [ScreenFilter] 里对应的条件字段。`null` = 判定层没有同名同义的轴
 * 或 Col 元数据未声明 wireKey / 该列有意不做粗筛条件。
 */
fun axisCondOf(col: DerivedMatrix.Col): ((ScreenFilter) -> NumCond?)? =
    col.wireKey?.let { AXIS_CONDS[it] }

/** 全部"矩阵能给 Derived"的列 → 落点（由 [axisWireOf] 生成，供遍历式判据用）。 */
val DERIVED_AXES: Map<DerivedMatrix.Col, AxisWire> =
    DerivedMatrix.Col.ALL.mapNotNull { c -> axisWireOf(c)?.let { c to it } }.toMap()

/**
 * 这些轴**只有派生矩阵能给**。用来决定"要不要为这个 filter 去扫一次矩阵"——
 * 扫一次 5–117ms，不必为纯旧轴的条件付这笔钱。
 * 判据由 [DERIVED_AXES] × [axisCondOf] 生成：新增一列只要接线就自动进名单。
 */
val ScreenFilter.hasDerivedAxes: Boolean
    get() = DERIVED_AXES.keys.any { c -> axisCondOf(c)?.invoke(this)?.isEmpty == false }

/**
 * 参数用到、但**派生矩阵覆盖不了**的轴（扫矩阵也补不上）。
 *
 * 只剩"当日振幅"：矩阵 `AMPLITUDE` 是收盘口径、`AMPLITUDE20` 是 20 日均值，
 * 用它们顶替"当日振幅"就是拿别的字段凑，因此刻意不进 [axisWireOf]。
 * 界面据此显示「振幅未参与判定」。
 */
val ScreenFilter.derivedAxesUncoveredByMatrix: List<String>
    get() = buildList { if (amplitude?.isEmpty == false) add("振幅") }

/**
 * 把矩阵一行折成 [Derived]。**只映射同名同义的列**（映射表见 [axisWireOf]）。
 *
 * 矩阵给不出这一列（没这票 / 日线不足）就**保留调用方现算的那一份**：
 * 无条件赋值会把 base 里的非空值抹成 null —— 修一个缺，制造另一个缺。
 */
fun DerivedMatrix.Row.toDerived(base: Derived = Derived.EMPTY): Derived =
    DERIVED_AXES.entries.fold(base) { acc, (col, wire) ->
        val v = this[col] ?: return@fold acc
        wire.write(acc, v)
    }

/**
 * 粗筛谓词：只放行"有可能满足所有派生条件"的行，正式判定仍由 [Screening.evaluate] 做。
 *
 * 缺失列（`null`）的处理必须和判定层一致：`REQUIRE` 直接排除，`SKIP` 放行（后面会记进 `missing`）——
 * 在粗筛阶段就把 SKIP 的票砍掉，等于把"没说参与"变成"偷偷排除"。
 * 配对表由 [DERIVED_AXES] × [axisCondOf] 生成，不再手抄一份。
 */
fun coarsePredicate(filter: ScreenFilter): (String, DerivedMatrix.Row) -> Boolean {
    val axes = DERIVED_AXES.keys.mapNotNull { c -> axisCondOf(c)?.invoke(filter)?.let { c to it } }
    return { _, row ->
        axes.all { (col, cond) ->
            if (cond.isEmpty) return@all true
            when (val ok = cond.matches(row[col])) {
                null -> cond.missing == Missing.SKIP   // 缺数据：SKIP 放行、REQUIRE 排除
                else -> ok
            }
        }
    }
}

// ------------------------------------------------------------------ 纯 Kotlin 自检（无 tests 源集）

/**
 * 量化接线自检（纯函数，可被探针/脚本调用，不依赖网络/磁盘）：
 *  - `Col` 元数据自洽（wireKey/scoreOnly/unwiredReason 三选一、无重复）；
 *  - `AXIS_WIRES`/`AXIS_CONDS` 与 `Col.wireKey` 一一对应，写回读往返一致；
 *  - TURNOVER5 已接 wireKey；
 *  - 主力净占比公式与缺失策略；
 *  - SPECS 每个因子在满值 ScoreInput 上都能取到值（无"永远无源"因子），coverageLine 按动态 SPECS.size。
 */
object QuantWiringSelfCheck {
    fun violations(): List<String> {
        val out = ArrayList<String>()
        out += DerivedMatrix.metadataViolations()
        val wireKeys = DerivedMatrix.Col.ALL.mapNotNull { it.wireKey }.toSet()
        for (k in wireKeys - AXIS_WIRES.keys) out.add("Col wireKey=$k 在 AXIS_WIRES 缺少落点")
        for (k in AXIS_WIRES.keys - wireKeys) out.add("AXIS_WIRES 键 $k 没有对应 Col.wireKey")
        for (k in AXIS_CONDS.keys - wireKeys) out.add("AXIS_CONDS 键 $k 没有对应 Col.wireKey")
        for (col in DerivedMatrix.Col.ALL) {
            val wire = axisWireOf(col)
            if (col.wired && wire == null) out.add("列 ${col.id} 声明 wired 但 axisWireOf=null")
            if (!col.wired && wire != null) out.add("列 ${col.id} 未声明 wired 但 axisWireOf!=null")
            if (wire != null) {
                val d = wire.write(Derived.EMPTY, 1.25)
                if (wire.read(d) != 1.25) out.add("列 ${col.id} wire 写回读不一致")
            }
        }
        if (!DerivedMatrix.Col.TURNOVER5.wired) out.add("TURNOVER5 未接 wireKey（应映射 Derived.turnover5）")
        if (axisWireOf(DerivedMatrix.Col.TURNOVER5) == null) out.add("axisWireOf(TURNOVER5) 为 null")
        val f = FlowSnapshot(
            secid = "1.000001", mainPct = 0.0, superNet = 0.0, mainNet = 250.0,
            flow5m = 0.0, buyRatio = 0.0, superRatio = 0.0,
        )
        if (mainInflowPctOf(f, 10000.0) != 2.5) out.add("mainInflowPctOf 公式不符：期望 2.5")
        if (mainInflowPctOf(null, 10000.0) != null || mainInflowPctOf(f, 0.0) != null) {
            out.add("mainInflowPctOf 缺失策略不符（缺/额为0 应为 null）")
        }
        val full = ScoreInput(
            secid = "1.000001", ret20 = 1.0, ret60 = 1.0, mom120_20 = 1.0, rel60 = 1.0,
            ma20Slope = 1.0, distToMa20 = -3.0, upDays50 = 50.0, pos250 = 50.0,
            volTrend = 1.0, volumeRatio = 1.0,
            amount = 1e8, turnover5 = 1.0, macdHist = 1.0, rsi14 = 50.0, kdjK = 50.0,
            bollPb = 50.0, bollBw = 5.0, atrPct = 2.0, vol60 = 20.0, mdd60 = 10.0,
            pe = 10.0, pb = 1.0, roe = 10.0, ocfToProfit = 1.0, dividendYield = 2.0,
            mainInflowPct = 2.5,
            aiScore = 60.0, aiPoints = listOf("x"),
        )
        val ids = HashSet<String>()
        for (s in QuantScore.SPECS) {
            if (!ids.add(s.id)) out.add("因子 id 重复：${s.id}")
            if (s.id.isBlank() || s.label.isBlank()) out.add("因子定义缺 id/label")
            if (s.extract(full) == null) out.add("因子 ${s.id} 在满值输入上仍取不到值（无来源）")
        }
        if (QuantScore.SPECS.none { it.id == "mainInflowPct" }) out.add("SPECS 缺 mainInflowPct")
        if (QuantScore.SPECS.none { it.id == "turnover5" }) out.add("SPECS 缺 turnover5")
        // EP013 借来的两个因子：不许被后续重构静默删掉（它们各自有探针钉口径，这里只钉"还在"）。
        if (QuantScore.SPECS.none { it.id == "pullbackDepth" }) out.add("SPECS 缺 pullbackDepth")
        if (QuantScore.SPECS.none { it.id == "dividendYield" }) out.add("SPECS 缺 dividendYield")
        val empty = ItemScore(
            secid = "x", total = null, families = emptyMap(), points = emptyList(),
            coverage = 0.0, factorCoverage = 0.0, reasons = emptyList(),
        )
        val line = QuantScore.coverageLine(empty)
        if (!line.contains("/${QuantScore.SPECS.size}")) {
            out.add("coverageLine 未按动态 SPECS.size=${QuantScore.SPECS.size} 输出：$line")
        }
        return out
    }

    /** 自检不过直接抛（探针/开发期调用）。 */
    fun requireOk() {
        val v = violations()
        require(v.isEmpty()) { "量化接线自检失败：\n" + v.joinToString("\n") }
    }
}
