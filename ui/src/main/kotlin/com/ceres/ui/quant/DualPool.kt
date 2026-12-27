package com.ceres.ui.quant

import com.ceres.data.Quote


object DualPool {

    // ─────────────────────────────────────────── 超短池（screening.strict_ultra）

    /** 现价下限（含）。原值 `strict_ultra.price_min_inclusive = 5.0`。 */
    const val ULTRA_PRICE_MIN = 5.0

    /** 现价上限（含）。原值 `strict_ultra.price_max_inclusive = 30.0`。 */
    const val ULTRA_PRICE_MAX = 30.0

    /** 流通市值上限（不含，元）。原值 `strict_ultra.float_mv_max_exclusive = 200 亿`。 */
    const val ULTRA_FLOAT_CAP_MAX = 200e8

    /** 换手下限（严格大于，%）。原值 `strict_ultra.turnover_min_exclusive = 3.0`。 */
    const val ULTRA_TURNOVER_MIN = 3.0

    /** 量比下限（严格大于）。原值 `strict_ultra.volume_ratio_min_exclusive = 1.2`。 */
    const val ULTRA_VOLUME_RATIO_MIN = 1.2

    /** 成交额下限（严格大于，元）。原值 `strict_ultra.amount_min_exclusive = 3 亿`。 */
    const val ULTRA_AMOUNT_MIN = 3e8

    /** 当日涨幅区间（含端点，%）。原值 `strict_ultra.change_min_inclusive/max = 2.0/5.5`。 */
    const val ULTRA_CHANGE_MIN = 2.0
    const val ULTRA_CHANGE_MAX = 5.5

    /** 5 日涨幅上限（含，%）。原值 `strict_ultra.five_ret_max_inclusive = 0.18`（18%）。 */
    const val ULTRA_FIVE_RET_MAX = 18.0

    /** 距当日最高价的比例上限（含）。原值 `strict_ultra.cur_to_high_max_inclusive = 0.03`。 */
    const val ULTRA_CUR_TO_HIGH_MAX = 0.03

    // ─────────────────────────────────────────── 趋势确认池（screening.strict_trend）

    const val TREND_PRICE_MIN = 8.0
    const val TREND_PRICE_MAX = 45.0
    const val TREND_FLOAT_CAP_MIN = 30e8
    const val TREND_FLOAT_CAP_MAX = 250e8

    /**
     * 距 60 日高上限（含，%），**带符号口径**：实际判据是 `distTo60dHigh >= -TREND_DIST60_MAX`。
     * 原值 `strict_trend.dist60_max_inclusive = 0.10`，上游 `dist60 = max(highs[-60:]) / latest - 1`
     * 也是负值表示"低于高点"，两边同号。
     */
    const val TREND_DIST60_MAX = 10.0
    const val TREND_TURNOVER_MIN = 2.0
    const val TREND_TURNOVER_MAX = 8.0

    /** 量能相对 5 日均量上限（含）。原值 `strict_trend.vol_vs_avg5_max_inclusive = 2.0`。 */
    const val TREND_VOL_VS_AVG5_MAX = 2.0
    const val TREND_CHANGE_MIN = 3.0
    const val TREND_CHANGE_MAX = 6.5

    /** 5 日涨幅上限（含，%）。原值 `strict_trend.five_ret_max_inclusive = 0.20`。 */
    const val TREND_FIVE_RET_MAX = 20.0

    // ─────────────────────────────────────────── 共振（screening.resonance）

    /** 同板块"强势股"的涨幅下限（含，%）。原值 `resonance.strong_change_min_inclusive = 2.2`。 */
    const val RESONANCE_STRONG_CHANGE = 2.2

    /** 同板块强势股的成交额下限（含，元）。原值 `resonance.strong_amount_min_inclusive = 3 亿`。 */
    const val RESONANCE_STRONG_AMOUNT = 3e8

    /** 板块内强势股只数下限。原值 `resonance.strong_candidates_min = 2`。 */
    const val RESONANCE_STRONG_MIN = 2

    /** 板块上涨家数占比下限（含）。原值 `resonance.advancing_ratio_min_inclusive = 0.30`。 */
    const val RESONANCE_ADV_RATIO_MIN = 0.30

    /** §六 红线：任何「可买 / 建议买入」字样禁止出现。 */
    const val NOT_ADVICE = "双池交集只表示两条条件同时成立，不构成买卖建议"

    /** 缺数据时的统一文案。 */
    const val MISSING_MARK = "—"

    // ─────────────────────────────────────────── 判定

    /**
     * 一条口径的判定结果。
     *
     * [missing] 非空表示"这一项没有依据"：**不等于不达标**。页面按「— · 缺 X 项」展示并计数，
     * 绝不许把它算成"不满足"（那会让缺数据的票看起来像"条件不够"）。
     */
    data class PoolCheck(
        /** 全部条件都成立且无缺失。 */
        val hit: Boolean,
        /** 明确不成立的条目（人话，带数字）。 */
        val failures: List<String>,
        /** 缺依据的条目名（`ma5`/`turnover`…）；非空时 [hit] 恒 false。 */
        val missing: List<String>,
        /** 逐条判定过的清单（已成立 + 未成立 + 缺依据），用于"差一项"与理由展示。 */
        val checks: List<Item> = emptyList(),
    ) {
        val evaluated: Int get() = checks.size
        val passed: Int get() = checks.count { it.state == TriState.OK }
        val failed: Int get() = checks.count { it.state == TriState.FAIL }
        val missingCount: Int get() = checks.count { it.state == TriState.MISS }

        /** 差几项（只数"明确不成立"，缺依据不算差项）。 */
        val failedCount: Int get() = failed
    }

    /** 单条判定的三态。`MISS` 与 `FAIL` 必须分开：缺数据不是"不达标"。 */
    enum class TriState { OK, FAIL, MISS }

    data class Item(
        /** 条目名（人话，界面直接用）。 */
        val name: String,
        val state: TriState,
        /** 实际值的一句话（`"4.75%"` / `"—"`），带单位。 */
        val value: String,
    )

    /**
     * 超短池（`strict_ultra`）：价格与盘子都不大、量比放大、涨得不多不少。
     *
     * @param d 派生量（来自 [Derived]，日线轴只从 `DerivedMatrix` 来）。
     */
    fun strictUltra(q: Quote, d: Derived): PoolCheck {
        val items = ArrayList<Item>(10)
        fun add(name: String, ok: (Double) -> Boolean, v: Double?, fmt: (Double) -> String = ::pctText) {
            items += when {
                v == null || !v.isFinite() -> Item(name, TriState.MISS, MISSING_MARK)
                ok(v) -> Item(name, TriState.OK, fmt(v))
                else -> Item(name, TriState.FAIL, fmt(v))
            }
        }
        add("现价 5~30 元", { it in ULTRA_PRICE_MIN..ULTRA_PRICE_MAX }, q.price.takeIf { it > 0.0 }, ::priceText)
        add("流通市值 <200 亿", { it < ULTRA_FLOAT_CAP_MAX }, q.floatCap.takeIf { it > 0.0 }, ::yiText)
        add("换手 >3%", { it > ULTRA_TURNOVER_MIN }, q.turnover.takeIf { it > 0.0 })
        add("量比 >1.2", { it > ULTRA_VOLUME_RATIO_MIN }, d.volumeRatio, ::ratioText)
        add("成交额 >3 亿", { it > ULTRA_AMOUNT_MIN }, q.amount.takeIf { it > 0.0 }, ::yiText)
        add("涨幅 2~5.5%", { it in ULTRA_CHANGE_MIN..ULTRA_CHANGE_MAX }, pctOf(q))
        add("5 日涨幅 ≤18%", { it <= ULTRA_FIVE_RET_MAX }, d.pct5d)
        add("距当日高 ≤3%", { it <= ULTRA_CUR_TO_HIGH_MAX }, curToHigh(q), { com.ceres.data.units.Units.fmtPct(it * 100.0, withSign = false) })
        return finish(items)
    }

    /**
     * 趋势确认池（`strict_trend`）：均线多头 + MA20 上翘 + 离 60 日高不远 + 不追高。
     *
     * 均线三项用 `distToMa5/10/20 > 0` 表达（= 现价在均线之上），与上游
     * `price > ma5 and price > ma10 and price > ma20` 等价——`Derived` 里的距离就是
     * `(price / ma − 1) × 100`，符号与不等式一一对应。
     */
    fun strictTrend(q: Quote, d: Derived): PoolCheck {
        val items = ArrayList<Item>(12)
        fun add(name: String, ok: (Double) -> Boolean, v: Double?, fmt: (Double) -> String = ::pctText) {
            items += when {
                v == null || !v.isFinite() -> Item(name, TriState.MISS, MISSING_MARK)
                ok(v) -> Item(name, TriState.OK, fmt(v))
                else -> Item(name, TriState.FAIL, fmt(v))
            }
        }
        add("现价 8~45 元", { it in TREND_PRICE_MIN..TREND_PRICE_MAX }, q.price.takeIf { it > 0.0 }, ::priceText)
        add(
            "流通市值 30~250 亿",
            { it in TREND_FLOAT_CAP_MIN..TREND_FLOAT_CAP_MAX },
            q.floatCap.takeIf { it > 0.0 },
            ::yiText,
        )
        add("站上 MA5", { it > 0.0 }, d.distToMa5)
        add("站上 MA10", { it > 0.0 }, d.distToMa10)
        add("站上 MA20", { it > 0.0 }, d.distToMa20)
        // 上游 `ma20 > prev_ma20`：这条以前在界面上根本算不出来（只有"离 MA20 多远"），
        // 现在由矩阵 v4 列 `MA20_SLOPE` 提供；矩阵没这份数据时进 missing。
        add("MA20 上翘", { it > 0.0 }, d.ma20Slope)
        // `distTo60dHigh` 是**带符号**口径（负值 = 低于 60 日高），所以"离高点 ≤10%"是 `>= -10`。
        // 写成 `<= 10` 会让这条恒真（-50% 也满足 ≤10）——探针 `DualPoolProbe` 的
        // 「-10.01 不命中」用例就是为了钉死这一行（我第一版真的写成了 `<=`）。
        add("距 60 日高 ≤10%", { it >= -TREND_DIST60_MAX }, d.distTo60dHigh)
        add("换手 2~8%", { it in TREND_TURNOVER_MIN..TREND_TURNOVER_MAX }, q.turnover.takeIf { it > 0.0 })
        add("量能 ≤2×5 日均", { it <= TREND_VOL_VS_AVG5_MAX }, d.volumeRatio, ::ratioText)
        add("涨幅 3~6.5%", { it in TREND_CHANGE_MIN..TREND_CHANGE_MAX }, pctOf(q))
        add("5 日涨幅 ≤20%", { it <= TREND_FIVE_RET_MAX }, d.pct5d)
        add("成交额 >3 亿", { it > ULTRA_AMOUNT_MIN }, q.amount.takeIf { it > 0.0 }, ::yiText)
        return finish(items)
    }


    fun trendQualityItems(q: Quote, d: Derived): List<Item> {
        val items = ArrayList<Item>(10)
        fun add(name: String, ok: (Double) -> Boolean, v: Double?, fmt: (Double) -> String = ::pctText) {
            items += when {
                v == null || !v.isFinite() -> Item(name, TriState.MISS, MISSING_MARK)
                ok(v) -> Item(name, TriState.OK, fmt(v))
                else -> Item(name, TriState.FAIL, fmt(v))
            }
        }
        add("价格相对MA5", { it > 0.0 }, d.distToMa5)
        add("价格相对MA10", { it > 0.0 }, d.distToMa10)
        add("价格相对MA20", { it > 0.0 }, d.distToMa20)
        add("MA20斜率", { it > 0.0 }, d.ma20Slope)
        add("当日涨幅", { it in TREND_CHANGE_MIN..TREND_CHANGE_MAX }, pctOf(q))
        add("5日涨幅", { it <= TREND_FIVE_RET_MAX }, d.pct5d)
        add("距60日高点", { it >= -TREND_DIST60_MAX }, d.distTo60dHigh)
        add("换手率", { it in TREND_TURNOVER_MIN..TREND_TURNOVER_MAX }, q.turnover.takeIf { it > 0.0 })
        add("成交额", { it > ULTRA_AMOUNT_MIN }, q.amount.takeIf { it > 0.0 }, ::yiText)
        add("量能相对5日", { it <= TREND_VOL_VS_AVG5_MAX }, d.volumeRatio, ::ratioText)
        return items
    }

    private fun finish(items: List<Item>): PoolCheck {
        val failures = items.filter { it.state == TriState.FAIL }.map { "${it.name} ${it.value}" }
        val missing = items.filter { it.state == TriState.MISS }.map { it.name }
        return PoolCheck(
            hit = failures.isEmpty() && missing.isEmpty(),
            failures = failures,
            missing = missing,
            checks = items,
        )
    }

    /**
     * 多池交汇判定（**单快照**，不做跨轮状态推进）。
     *
     * `Pre` 的定义照上游 `compute_pre_intersection()`：进了超短池，趋势质量 10 条里
     * **恰好差 1 项**，且没有任何缺依据（缺依据时无法断言"只差一项"）。
     */
    fun intersect(ultra: PoolCheck, trend: PoolCheck, quality: List<Item>): IntersectKind {
        if (ultra.hit && trend.hit) return IntersectKind.INTERSECTION
        if (!ultra.hit) return IntersectKind.OUT
        val fails = quality.count { it.state == TriState.FAIL }
        val miss = quality.count { it.state == TriState.MISS }
        // 缺依据时"差一项"无法断言：宁可退回 OUT 并如实计入 missing，也不许猜。
        if (miss > 0) return IntersectKind.PRE_UNKNOWN
        return if (fails == 1) IntersectKind.PRE_DIFF_ONE else IntersectKind.OUT
    }

    /** 交集形态。`PRE_UNKNOWN` 是为"缺依据导致无法断言差几项"单开的，不许与 `OUT` 合并。 */
    /**
     * 交集形态。两个文案分开是刻意的：
     *  - [label] 用在**说明性位置**（段落、提示），可以带定语；
     *  - [shortLabel] 用在**行内徽章**，必须是两三个字——第一版行内直接印 `label`，
     *    「准交集（趋势侧差 1 项）」占满一行，把后面的「差「…」」挤成两行（出图核校发现的）。
     */
    enum class IntersectKind(val label: String, val shortLabel: String) {
        INTERSECTION("双池交集（两池条件同时成立）", "双池交集"),
        PRE_DIFF_ONE("准交集（趋势侧差 1 项）", "准交集"),
        PRE_UNKNOWN("趋势侧缺少依据，判不了差几项", "判不了"),
        OUT("未进交集", "未交集"),
    }

    // ─────────────────────────────────────────── 格式化（委托数据层 Units）

    private fun pctOf(q: Quote): Double? = if (q.hasPrice && q.prevClose > 0.0) q.pct else null

    private fun curToHigh(q: Quote): Double? =
        if (q.high > 0.0 && q.price > 0.0 && q.high >= q.price) q.high / q.price - 1.0 else null

    /**
     * **倍数口径**（量比、量能×5日均）：不能复用 `pctText`（2026-12-18 qshot-b 实测：
     * 「量能 ≤2×5 日均 +2.40%」把 2.4 倍印成 2.4%，阈值写 2× 而值写 %，读者无法核对）。
     */
    private fun ratioText(v: Double): String = com.ceres.data.units.Units.fmtRatio(v)

    private fun pctText(v: Double): String = com.ceres.data.units.Units.fmtPct(v)

    private fun priceText(v: Double): String = com.ceres.data.units.Units.fmtPrice(v)

    private fun yiText(v: Double): String = com.ceres.data.units.Units.fmtAmount(v)
}
