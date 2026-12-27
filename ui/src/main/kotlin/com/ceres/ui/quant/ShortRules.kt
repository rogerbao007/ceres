package com.ceres.ui.quant


object ShortRules {

    // ─────────────────────────────────────────── 资金评级（§四「资金评级」）

    /**
     * A 类资金评分下限。原值：`rule_config.py` 的资金评分分档 A ≥70 / B 40–69 / C 0–39。
     *
     * 注意：规格书只给了分档，**没给评分公式**。本文件用 [capitalScore] 做可解释的本地近似
     * （见该函数的权重表），并把"这是近似、不是上游原值"写在返回值旁边——
     * 上游的分数是它自己一套多因子加权，我们拿不到，绝不能假装拿得到。
     */
    const val SCORE_A = 70

    /** B 类资金评分下限（40–69 为 B，0–39 为 C）。 */
    const val SCORE_B = 40

    /** 资金评分上限（评分是百分制，夹在 0..100）。 */
    const val SCORE_MAX = 100

    // ─────────────────────────────────────────── 低吸门槛（screening.low_absorb）

    /** 主力净占比下限（%）。原值 `low_absorb.main_net_pct_cfg.min = 5.0`，判定是**严格大于**。 */
    const val LOW_ABSORB_MAIN_PCT = 5.0

    /** A 类资金的 5 分钟增量下限（元）。原值 `low_absorb.flow_5m_min.a = 500_0000`（500 万）。 */
    const val LOW_ABSORB_FLOW5M_A = 5_000_000.0

    /** B 类资金的 5 分钟增量下限（元）。原值 `low_absorb.flow_5m_min.b = 100_0000`（100 万）。 */
    const val LOW_ABSORB_FLOW5M_B = 1_000_000.0

    /** A 类要求的板块联动只数下限。原值 `low_absorb.sector_link.min_a = 2`。 */
    const val SECTOR_LINK_A = 2

    /** C 类补充要求的板块联动只数下限。原值 `low_absorb.sector_link.min_c = 3`。 */
    const val SECTOR_LINK_C = 3

    /**
     * 回落分档（%）：`low_absorb.pullback_tiers`。
     *
     * 每档 = (回落幅度上限, 该档要求的主力净占比下限)。第 1 档是**正式档**，
     * 第 2/3 档在上游标注 experimental —— **只记实验分，不能单独作为入场依据**，
     * 所以 [evaluate] 里实验档最多只到 `RETEST_READY`，不产出 `ENTRY_ELIGIBLE`。
     */
    val PULLBACK_TIERS: List<PullbackTier> = listOf(
        PullbackTier(maxPullbackPct = 1.0, minMainPct = 5.0, experimental = false),
        PullbackTier(maxPullbackPct = 2.0, minMainPct = 10.0, experimental = true),
        PullbackTier(maxPullbackPct = 3.0, minMainPct = 15.0, experimental = true),
    )

    // ─────────────────────────────────────────── 突破门槛（screening.breakout）

    /** 只观察时段的上界（含）：09:30–09:40 只记录观察，不判入场。原值 `breakout.observe_until = "09:40"`。 */
    const val BREAKOUT_OBSERVE_FROM_MIN = 9 * 60 + 30
    const val BREAKOUT_OBSERVE_TO_MIN = 9 * 60 + 40

    /** 突破口径的 5 分钟增量下限（元）。原值 `breakout.flow_5m_min = 500_0000`。 */
    const val BREAKOUT_FLOW5M_MIN = 5_000_000.0

    /** 需要几份独立快照确认。原值 `breakout.confirm_snapshots = 2`。 */
    const val BREAKOUT_CONFIRM_SNAPSHOTS = 2

    /**
     * 追高禁令系数：当日涨幅 ≤ [NO_CHASE_RATIO] × 触发价才允许入场。
     * 原值 `breakout.no_chase = 1.025`（即现价相对触发价已涨超 2.5% 就算追高）。
     */
    const val NO_CHASE_RATIO = 1.025

    /** 浮点比较容差（只用于"超过/不低于"这类边界判定，不做四舍五入）。 */
    const val EPS = 1e-9

    // ─────────────────────────────────────────── 主导标签（dominance）

    /** `absolute`：超大单净额下限（元）与原值 500 万一致。 */
    const val ABSOLUTE_SUPER_MIN = 5_000_000.0

    /** `absolute`：超大单净占比下限（%）。原值 `dominance.absolute.super_ratio_min = 50`。 */
    const val ABSOLUTE_SUPER_RATIO_MIN = 50.0

    /** `coalition`（实验）：超大单净额下限（元）。原值 2000 万。 */
    const val COALITION_SUPER_MIN = 20_000_000.0

    /** `coalition`：超大单净占比区间（%）。原值 20–50（含端点）。 */
    const val COALITION_SUPER_RATIO_MIN = 20.0
    const val COALITION_SUPER_RATIO_MAX = 50.0

    /** `coalition`：主力净额下限（元）。原值 5000 万。 */
    const val COALITION_MAIN_MIN = 50_000_000.0

    /** `coalition`：5 分钟增量下限（元）。原值 1000 万。 */
    const val COALITION_FLOW5M_MIN = 10_000_000.0

    /** `coalition`：主买比下限。原值 1.5（主买量 / 主卖量）。 */
    const val COALITION_BUY_RATIO_MIN = 1.5

    // ─────────────────────────────────────────── 一票否决（§四「一票否决」）

    /** 超大单净额为负 → 直接否决（不看其它分数）。 */
    const val VETO_SUPER_NEGATIVE = true

    /** 公告风险标签里出现这两个 → 否决；`watch_risk` 只降级不否决。 */
    const val ANNOUNCE_VETO = "avoid"
    const val ANNOUNCE_UNKNOWN = "unknown"

    /** 公告风险标签里的"观察词"档位名（质押/担保/业绩快报…）。 */
    const val ANNOUNCE_WATCH = "watch_risk"

    // ─────────────────────────────────────────── 给页面用的口径常量（不是阈值）

    /** §五：短线档在非交易时段必须置灰并写这句。**页面请引用这个常量**，别各写一份。 */
    const val SESSION_NOTE = "需要盘中数据（09:30–11:30 / 13:00–15:00）"

    /** 短线档只能盘中算（§一「算不了必须显式」）。 */
    const val SESSION_ONLY = true

    /** §六 红线：短线档任何「可买 / 建议买入」字样禁止出现。 */
    const val NOT_ADVICE = "只输出「观察池 / 满足门槛」，不构成买卖建议"

    /** 缺数据时的统一文案（§六：显示「—」并计数，不当作 0）。 */
    const val MISSING_MARK = "—"

    // ─────────────────────────────────────────── 纯函数

    /** 资金评分 → 档位。A ≥70 / B 40–69 / C 0–39。 */
    fun tierOf(score: Int): CapitalTier = when {
        score >= SCORE_A -> CapitalTier.A
        score >= SCORE_B -> CapitalTier.B
        else -> CapitalTier.C
    }

    /**
     * **本地近似**的资金评分（0..100），不是上游原值。
     *
     * 上游那套评分我们拿不到（它对因子做加权，权重没公开），所以这里给一个"每项都能指回
     * 一个具体数字"的映射，缺项直接不计入分母（不补 0）：
     *
     * | 项 | 权重 | 满分条件 |
     * |---|---|---|
     * | 主力净占比 | 40 | ≥ 15%（线性：5% → 0 分，15% → 40 分） |
     * | 5 分钟增量 | 30 | ≥ 3000 万（线性：0 → 0 分，3000 万 → 30 分） |
     * | 主买比 | 20 | ≥ 2.0（线性：1.0 → 0 分，2.0 → 20 分） |
     * | 超大单占比 | 10 | ≥ 60%（线性：20% → 0 分，60% → 10 分） |
     *
     * 返回 null 表示"一项都算不了"——调用方必须当缺数据处理，不许当成 0 分。
     */
    fun capitalScore(
        mainPct: Double?,
        flow5m: Double?,
        buyRatio: Double?,
        superRatio: Double?,
    ): Int? = CapitalScale.score(mainPct, flow5m, buyRatio, superRatio)

    /**
     * 资金刻度的**唯一实现**（1.9.34 合并）：短线档的 0–100 分层分（[capitalScore]）与
     * 池子的 0–40 资金项（[PoolRank][com.ceres.ui.quant.PoolRank]）都从这里出。
     *
     * 为什么要有两份形状：短线档需要"够不够 A 类"的百分制，池子需要一个 40 分预算项。
     * 但**断点只有一份**——以前池子另写了一套"10/5/3/1% → 20/16/12/8"的台阶，
     * 同一只票在两个页面拿到的资金评价不一样，改一边忘一边。
     */
    object CapitalScale {


        const val MAIN_ZERO = 5.0
        const val MAIN_FULL = 15.0

        /** 5 分钟增量：0 → 0 分，3000 万 → 满分。 */
        const val FLOW5M_FULL = 30_000_000.0

        /** 主买比：1.0 起算、2.0 满分。 */
        const val BUY_ZERO = 1.0
        const val BUY_FULL = 2.0

        /** 超大单占比：20% 起算、60% 满分。 */
        const val SUPER_ZERO = 20.0
        const val SUPER_FULL = 60.0

        /** 四项权重，和恰好 100 —— 缺项不补 0，所以缺一项就最高拿不到 100。 */
        const val W_MAIN = 40.0
        const val W_FLOW5M = 30.0
        const val W_BUY = 20.0
        const val W_SUPER = 10.0

        /** 池子里资金项的预算（[poolFund] 把它折算到 0..40）。 */
        const val POOL_BUDGET = 40

        private fun unit(v: Double?, zero: Double, full: Double): Double? =
            v?.takeIf { it.isFinite() }?.let { ((it - zero) / (full - zero)).coerceIn(0.0, 1.0) }

        fun mainUnit(v: Double?): Double? = unit(v, MAIN_ZERO, MAIN_FULL)
        fun flowUnit(v: Double?): Double? = unit(v, 0.0, FLOW5M_FULL)
        fun buyUnit(v: Double?): Double? = unit(v, BUY_ZERO, BUY_FULL)
        fun superUnit(v: Double?): Double? = unit(v, SUPER_ZERO, SUPER_FULL)

        /** 0..100；一项都算不了返回 null（调用方必须当"未知"，不许当 0）。 */
        fun score(
            mainPct: Double?,
            flow5m: Double?,
            buyRatio: Double?,
            superRatio: Double?,
        ): Int? {
            var weightSum = 0.0
            var scoreSum = 0.0
            mainUnit(mainPct)?.let { weightSum += W_MAIN; scoreSum += W_MAIN * it }
            flowUnit(flow5m)?.let { weightSum += W_FLOW5M; scoreSum += W_FLOW5M * it }
            buyUnit(buyRatio)?.let { weightSum += W_BUY; scoreSum += W_BUY * it }
            superUnit(superRatio)?.let { weightSum += W_SUPER; scoreSum += W_SUPER * it }
            if (weightSum <= 0.0) return null
            return scoreSum.coerceIn(0.0, SCORE_MAX.toDouble()).toInt()
        }

        /**
         * 池子的资金项 0..40 = [score] 按 40 分折算。
         * 拿不到逐笔时返回 0 分**并**由调用方把"缺数据"写进理由（`PoolScore.parts` 会少一项），
         * 不会伪装成"资金最弱"。
         */
        fun poolFund(
            mainPct: Double?,
            flow5m: Double?,
            buyRatio: Double?,
            superRatio: Double? = null,
        ): Int {
            val s = score(mainPct, flow5m, buyRatio, superRatio) ?: return 0
            return kotlin.math.round(s * POOL_BUDGET / SCORE_MAX.toDouble()).toInt().coerceIn(0, POOL_BUDGET)
        }
    }

    /** 突破/低吸共用的 5 分钟增量门槛：按资金档位取值（C 类没有专属门槛，按 B 类走）。 */
    fun flow5mMin(tier: CapitalTier): Double = when (tier) {
        CapitalTier.A -> LOW_ABSORB_FLOW5M_A
        CapitalTier.B, CapitalTier.C -> LOW_ABSORB_FLOW5M_B
    }

    /** 命中哪一档回落（返回下标 0..2）；都不命中返回 null。判定用"≤ 上限"，与原框架 `<` 一致（含边界）。 */
    fun pullbackTier(pullbackPct: Double?, mainPct: Double?): PullbackTier? {
        if (pullbackPct == null || mainPct == null) return null
        if (!pullbackPct.isFinite() || !mainPct.isFinite()) return null
        return PULLBACK_TIERS.firstOrNull { pullbackPct <= it.maxPullbackPct && mainPct > it.minMainPct }
    }

    /** 主导标签。两者都命中时 `absolute` 优先（它更严格，且不是实验档）。 */
    fun dominanceOf(f: FlowInputs): Dominance? {
        val superNet = f.superNet ?: return null
        val ratio = f.superRatio ?: return null
        if (superNet <= 0.0) return null
        if (superNet >= ABSOLUTE_SUPER_MIN && ratio >= ABSOLUTE_SUPER_RATIO_MIN) return Dominance.ABSOLUTE
        val main = f.mainNet ?: return null
        val flow5m = f.flow5m ?: return null
        val buyRatio = f.buyRatio ?: return null
        if (superNet >= COALITION_SUPER_MIN &&
            ratio in COALITION_SUPER_RATIO_MIN..COALITION_SUPER_RATIO_MAX &&
            main >= COALITION_MAIN_MIN &&
            flow5m >= COALITION_FLOW5M_MIN &&
            buyRatio >= COALITION_BUY_RATIO_MIN
        ) {
            return Dominance.COALITION
        }
        return null
    }

    /** 09:30–09:40 只观察（§四「突破门槛」）。分钟数为当日分钟（来自 MarketClock，UI 自己不算时间）。 */
    fun isObserveOnlyWindow(minuteOfDay: Int): Boolean =
        minuteOfDay in BREAKOUT_OBSERVE_FROM_MIN until BREAKOUT_OBSERVE_TO_MIN

    /** 追高禁令：现价相对触发价的倍数是否已超限。 */
    fun isChasing(price: Double, triggerPrice: Double): Boolean =


        triggerPrice > 0.0 && price > triggerPrice * NO_CHASE_RATIO + EPS

    /** 公告风险 → 是否一票否决。`watch_risk` 只降级，不否决。 */
    fun announceVeto(tag: String?): Boolean =
        // **`null` 不否决**（规格，`ShortPoolProbe` 的「无标签不否决 | 没有公告数据」钉住这一条）：
        // 公告接口拿不到标签是常态（它是补洞阶段才查的一步），把常态判成否决会让整个池子空掉。
        // 2026-12-11 曾改 null 也否决，18 条探针立刻红 —— 探针就是规格，别按"看起来更严格"改判定。
        // 真正的缺陷是**文案**（`ShortPool.kt` 写着"按否决处理"却没否决），已在那侧改。
        tag == ANNOUNCE_VETO || tag == ANNOUNCE_UNKNOWN

    /**
     * 阈值表内部一致性校验。**所有"两条规则之间的隐含关系"都在这里断言**，
     * 改数字改错了会立刻炸，而不是等判定结果看着诡异才发现。
     *
     * @throws IllegalStateException 任一条不成立
     */
    fun validate() {
        // 1) 档位单调：A 的门槛不能低于 B，否则 A 类反而更容易满足
        require(LOW_ABSORB_FLOW5M_A >= LOW_ABSORB_FLOW5M_B) {
            "5 分钟增量门槛必须 A ≥ B：A=$LOW_ABSORB_FLOW5M_A B=$LOW_ABSORB_FLOW5M_B"
        }
        // 2) 评分档位单调且有交叉余量
        require(SCORE_A > SCORE_B && SCORE_B > 0) { "资金评分档必须 A > B > 0：A=$SCORE_A B=$SCORE_B" }
        require(SCORE_MAX > SCORE_A) { "评分上限必须高于 A 档：MAX=$SCORE_MAX A=$SCORE_A" }
        // 3) 回落分档：上限递增、要求的主力净占比也递增（否则高档位反而更松）
        PULLBACK_TIERS.zipWithNext().forEachIndexed { i, (lo, hi) ->
            require(hi.maxPullbackPct > lo.maxPullbackPct) {
                "回落分档 ${i + 1}→${i + 2} 的上限必须递增：${lo.maxPullbackPct} → ${hi.maxPullbackPct}"
            }
            require(hi.minMainPct > lo.minMainPct) {
                "回落分档 ${i + 1}→${i + 2} 的主力净占比要求必须递增：${lo.minMainPct} → ${hi.minMainPct}"
            }
        }
        require(PULLBACK_TIERS.first().minMainPct == LOW_ABSORB_MAIN_PCT) {
            "第一档回落要求的主力净占比必须等于低吸门槛：${PULLBACK_TIERS.first().minMainPct} vs $LOW_ABSORB_MAIN_PCT"
        }
        require(PULLBACK_TIERS.count { !it.experimental } == 1) {
            "正式档（非实验）必须恰好一档，否则 ENTRY_ELIGIBLE 就没有唯一口径"
        }
        // 4) 突破门槛不能比低吸宽松：突破是"更强的信号"，它的量能要求不该更低
        require(BREAKOUT_FLOW5M_MIN >= LOW_ABSORB_FLOW5M_B) {
            "突破的 5 分钟增量门槛不应低于 B 类低吸：$BREAKOUT_FLOW5M_MIN vs $LOW_ABSORB_FLOW5M_B"
        }
        require(BREAKOUT_CONFIRM_SNAPSHOTS >= 2) { "独立快照确认至少 2 份：$BREAKOUT_CONFIRM_SNAPSHOTS" }
        // 5) 观察窗口必须是一个正区间
        require(BREAKOUT_OBSERVE_TO_MIN > BREAKOUT_OBSERVE_FROM_MIN) {
            "只观察窗口的上界必须大于下界：${BREAKOUT_OBSERVE_FROM_MIN}..${BREAKOUT_OBSERVE_TO_MIN}"
        }
        // 6) 追高禁令必须真的在禁止点什么
        require(NO_CHASE_RATIO > 1.0) { "追高禁令系数必须 > 1：$NO_CHASE_RATIO" }
        // 7) coalition 是更严的组合档：区间有效、且各项都不低于 absolute 的同名字段
        require(COALITION_SUPER_RATIO_MIN < COALITION_SUPER_RATIO_MAX) {
            "coalition 占比区间无效：$COALITION_SUPER_RATIO_MIN..$COALITION_SUPER_RATIO_MAX"
        }
        require(COALITION_SUPER_MIN > ABSOLUTE_SUPER_MIN) {
            "coalition 的超大单门槛应高于 absolute：$COALITION_SUPER_MIN vs $ABSOLUTE_SUPER_MIN"
        }
        require(COALITION_FLOW5M_MIN >= LOW_ABSORB_FLOW5M_A) {
            "coalition 的 5 分钟增量门槛不应低于 A 类低吸：$COALITION_FLOW5M_MIN vs $LOW_ABSORB_FLOW5M_A"
        }
        require(COALITION_BUY_RATIO_MIN > 1.0) { "主买比门槛必须 > 1：$COALITION_BUY_RATIO_MIN" }
        // 8) 板块联动：A 类要求的只数不能多于 C 类补充档
        require(SECTOR_LINK_C >= SECTOR_LINK_A) { "C 类补充的板块联动只数应 ≥ A 类：$SECTOR_LINK_C vs $SECTOR_LINK_A" }
        // 9) 否决档位名不能和观察档位名撞（否则 watch_risk 会被当成 avoid）
        require(ANNOUNCE_VETO != ANNOUNCE_WATCH && ANNOUNCE_UNKNOWN != ANNOUNCE_WATCH) {
            "否决档位名与观察档位名不能相同"
        }
    }
}

/** 回落分档：`pullbackPct ≤ maxPullbackPct` 且主力净占比 `> minMainPct` 时命中。 */
data class PullbackTier(
    val maxPullbackPct: Double,
    val minMainPct: Double,
    /** 上游标注 experimental：只记实验分，不单独构成入场依据。 */
    val experimental: Boolean,
)

/** 资金分级（§四「资金评级」）。 */
enum class CapitalTier(val label: String) {
    A("A 类"),
    B("B 类"),
    C("C 类"),
}

/** 主导标签（§四「主导标签」）。[COALITION] 是实验档。 */
enum class Dominance(val label: String, val experimental: Boolean) {
    ABSOLUTE("超大单主导", false),
    COALITION("合力（实验）", true),
}
