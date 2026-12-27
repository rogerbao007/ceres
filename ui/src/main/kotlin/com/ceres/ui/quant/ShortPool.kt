package com.ceres.ui.quant

import com.ceres.data.FlowSnapshot
import com.ceres.data.Quote


data class FlowInputs(
    /** 主力净占比（%）。东财 `f184` 口径。 */
    val mainPct: Double? = null,
    /** 超大单净额（元，正=净流入）。 */
    val superNet: Double? = null,
    /** 主力净额（元）= 超大单 + 大单。 */
    val mainNet: Double? = null,
    /** 5 分钟增量（元）。TDX 增量快照差分。 */
    val flow5m: Double? = null,
    /** 主买比（主买量 / 主卖量）。TDX 逐笔。 */
    val buyRatio: Double? = null,
    /** 超大单净占比（%）。 */
    val superRatio: Double? = null,

    val caliber: String = "",
)

/** 盘中补充项：状态机需要、但不在行情/资金快照里的三样。全部可空，缺了进 `missing`。 */
data class IntradaySnapshot(
    /** 同板块走强只数（板块联动）。 */
    val sectorLinks: Int? = null,
    /** 距当日（或分时）高点的回落幅度（%，正数）。 */
    val pullbackPct: Double? = null,
    /** 突破触发价（元）。非突破口径可空。 */
    val triggerPrice: Double? = null,
)

/**
 * 契约（[com.ceres.data.FlowSnapshot]，字段全非空）→ 本模块的输入模型（[FlowInputs]，字段可空）。
 *
 * 为什么要有这层映射而不是直接用契约类型：契约描述的是"数据层拿到了什么"（真实源给的数），
 * 而状态机需要表达"这些数**可能缺失**"——`evaluate` 的三条红线之一是"缺数据不补 0"，
 * 用可空字段才表达得出来（例如东财腿没有逐笔就没有 `buyRatio`，那就不该有值，而不是给 0）。
 *
 * 两处必须小心的地方：
 * 1. **`buyRatio` 可能是 `Infinity`**：TDX 在"主卖为 0"时返回 `Infinity`（主买/主卖 = x/0）。
 *    `Infinity` 不是"数据缺失"，但它参与加权会算出 `NaN` 并把整票的评分污染成 `null`，
 *    所以这里判一次 `isFinite()`，非有限值当作**没拿到**（进 `missing`，界面显示「—」）。
 * 2. 其余五个字段契约保证非空，直接透传；**契约里没有"缺"这种表达**，所以这里不会凭空造 null。
 */
internal fun FlowSnapshot.toInputs(): FlowInputs = FlowInputs(
    mainPct = mainPct,
    superNet = superNet,
    mainNet = mainNet,
    flow5m = flow5m,
    buyRatio = buyRatio.takeIf { it.isFinite() },
    superRatio = superRatio,
    // 口径跟着数字一起走：判定层要把它写进否决理由（见 FlowInputs.caliber 的说明）
    caliber = source,
)

/** 批量版：给 `repo.flowSnapshot()` 逐只取回后拼成 `evaluate` 要的 map（缺的票直接不放进来）。 */
internal fun Map<String, FlowSnapshot>.toInputs(): Map<String, FlowInputs> =
    mapValues { it.value.toInputs() }

/** 观察池状态。前 6 个是主链，后 3 个是收尾态（规格书 §四）。 */
enum class PoolPhase(val label: String) {
    OBSERVING("观察中"),
    PRE_INTERSECTION("待交集"),
    INTERSECTION_LATCHED("已交集"),
    WAIT_RETEST("等回踩"),
    RETEST_READY("回踩到位"),
    ENTRY_ELIGIBLE("满足门槛"),
    LATE_INTERSECTION("迟到交集"),
    EXPIRED("已过期"),
    INVALID("已否决"),
    ;

    /** 收尾态：不会再往前走（UI 可以把它排到列表末尾或折叠）。 */
    val closing: Boolean get() = this == EXPIRED || this == INVALID || this == LATE_INTERSECTION
}

/**
 * 一只票的判定结果。
 *
 * [reasons] 写「命中了哪几条」，[missing] 写「哪几个字段没拿到」——
 * 结果页必须两个都展示（规格书 §六：缺数据的因子显示「—」并计数，不当 0）。
 */
data class ShortSignal(
    val secid: String,
    val phase: PoolPhase,
    /**
     * 资金评级；**null = 算不出来**（缺逐笔或四项字段不全），不是"最低档"。
     * 以前这里写 `tierOf(score ?: 0)`，把"没数据"折叠成 C 类，界面看起来像"资金最弱"（1.9.34 修）。
     */
    val tier: CapitalTier?,
    /** 命中的回落分档下标（1/2/3）；都没命中或数据缺失为 null。 */
    val lowAbsorbTier: Int?,
    val reasons: List<String>,
    val missing: List<String>,
    /** 便于 UI 直接展示的附加信息（不参与判定）。 */
    val name: String = "",
    val score: Int? = null,
    val dominance: Dominance? = null,

    val caliber: String = "",
)

/**
 * 跑一遍观察池。
 *
 * @param quotes 已经拿到的行情（价格/涨跌幅/停牌位）；停牌或价格 ≤0 的票直接 `INVALID`，
 *   不参与判定（`Quote.suspended` 为 true 时数据层已明确它不是"活着"的价）。
 * @param flows 按 secid 索引的资金快照；缺 key 等同于"六项全空"。
 * @param intraday 按 secid 索引的盘中补充项。
 * @param announce 按 secid 索引的公告风险标签（`avoid` / `unknown` / `watch_risk`）。
 * @param minuteOfDay 当日分钟数（09:30 = 570），由 `MarketClock` 给出；传 [NO_CLOCK] 表示不知道时间，
 *   此时 **不做** 09:30–09:40 的"只观察"判断（并且会记进 `reasons`，让调用方知道这条没判）。
 */
fun evaluate(
    quotes: List<Quote>,
    flows: Map<String, FlowInputs>,
    intraday: Map<String, IntradaySnapshot> = emptyMap(),
    announce: Map<String, String> = emptyMap(),
    minuteOfDay: Int = NO_CLOCK,
): List<ShortSignal> = quotes.map { q -> evaluateOne(q, flows[q.secid], intraday[q.secid], announce[q.secid], minuteOfDay) }

/** [evaluate] 的 `minuteOfDay` 哨兵：时间未知。 */
const val NO_CLOCK: Int = -1

private fun evaluateOne(
    q: Quote,
    flow: FlowInputs?,
    intra: IntradaySnapshot?,
    announceTag: String?,
    minuteOfDay: Int,
): ShortSignal {
    val reasons = mutableListOf<String>()
    val missing = mutableListOf<String>()

    val mainPct = flow?.mainPct
    val superNet = flow?.superNet
    val flow5m = flow?.flow5m
    val buyRatio = flow?.buyRatio
    val superRatio = flow?.superRatio
    val mainNet = flow?.mainNet
    if (flow == null) {
        missing += listOf("mainPct", "superNet", "mainNet", "flow5m", "buyRatio", "superRatio")
    } else {
        if (mainPct == null) missing += "mainPct"
        if (superNet == null) missing += "superNet"
        if (mainNet == null) missing += "mainNet"
        if (flow5m == null) missing += "flow5m"
        if (buyRatio == null) missing += "buyRatio"
        if (superRatio == null) missing += "superRatio"
    }
    // 注意：公告标签**不进 `missing`**（2026-12-02 修）。
    // `missing` 的语义是"缺数据 → 这只票不进结果"（`ShortEnrich` 用 `missing.isEmpty()` 过滤），

    // 而不是让这票从屏幕上消失。把两者混在一起会让"公告接口挂了"变成"全市场一只都不显示"。
    // 所以这里只在**缺**的时候补一句人话进 reasons，判定仍交给下面的 [ShortRules.announceVeto]。
    // 文案必须与判定一致：以前这里写「按否决处理」，而 `announceVeto(null)` 返回 false，
    // 于是同一行理由说"被否决了"、判定却是"通过了"（2026-12-11 审计抓到的正是这句假话）。
    // 规格是"没标签不据此否决"，理由就得这么写。
    if (announceTag == null) reasons += "公告未核验（查询未返回标签）：本档不据此否决，但也不算已核验"
    val pullback = intra?.pullbackPct
    val sectorLinks = intra?.sectorLinks
    if (pullback == null) missing += "pullbackPct"
    if (sectorLinks == null) missing += "sectorLinks"

    val score = ShortRules.capitalScore(mainPct, flow5m, buyRatio, superRatio)
    // score 为 null 时不折叠成 C 类：C 类是"算出来了但很差"，null 是"没算出来"，两种事实不能同形
    val tier = score?.let { ShortRules.tierOf(it) }
    val dominance = flow?.let { ShortRules.dominanceOf(it) }

    fun result(phase: PoolPhase) = ShortSignal(
        secid = q.secid,
        phase = phase,
        tier = tier,
        lowAbsorbTier = ShortRules.pullbackTier(pullback, mainPct)?.let { ShortRules.PULLBACK_TIERS.indexOf(it) + 1 },
        reasons = reasons.toList(),
        missing = missing.toList(),
        name = q.name,
        score = score,
        dominance = dominance,
        caliber = flow?.caliber.orEmpty(),
    )

    // ① 一票否决：停牌/无价 → 公告硬风险 → 超大单为负
    if (q.suspended || q.price <= 0.0) {
        reasons += "停牌或该股无有效价格，不参与判定"
        return result(PoolPhase.INVALID)
    }
    if (ShortRules.announceVeto(announceTag)) {
        // 只有 `"avoid"`/`"unknown"` 两种标签否决（`null` 不走这里：没标签不据此否决），
        // 但说法要分开：null = 根本没拿到标签（调用方没查/接口没回），unknown = 查了但读不懂。
        reasons += if (announceTag == null) {
            "公告未核验（没有拿到风险标签），按未核验处理"
        } else {
            "公告风险标签「$announceTag」触发一票否决"
        }
        return result(PoolPhase.INVALID)
    }
    if (superNet != null && superNet < 0.0) {
        // 必须写出**哪个口径**：个股页资金卡用的是东财委托单口径，与本档用的逐笔成交口径
        // 在 42% 的票上符号相反（2026-12-02 实测，见 FlowInputs.caliber 的注释）。

        val by = flow?.caliber?.takeIf { it.isNotBlank() } ?: "口径未标注"
        reasons += "超大单净流出 ${yuan(superNet)}（$by 口径），触发一票否决"
        return result(PoolPhase.INVALID)
    }

    // ② 缺数据：能说清缺什么，但不许往前走
    val critical = missing.contains("mainPct") || missing.contains("flow5m")
    if (critical) {
        reasons += "缺 ${missing.joinToString("/")}，无法判定门槛（不是 0，是没拿到）"
        return result(PoolPhase.OBSERVING)
    }

    // ③ 追高禁令：已经涨过触发价 2.5% 就是错过，不是"更强"
    val trigger = intra?.triggerPrice
    if (trigger != null && ShortRules.isChasing(q.price, trigger)) {
        reasons += "现价 ${price(q.price)} 已超追高线 ${price(trigger * ShortRules.NO_CHASE_RATIO)}，不再计入观察池"
        return result(PoolPhase.EXPIRED)
    }

    // ④ 判定各条门槛
    // 走到这里 `mainPct` 与 `flow5m` 必然非空（②已早退），所以 score/tier 不为 null；
    // 这行只为让编译器知道类型，不构成"把未知当 C 类"。
    val fundsTier = tier ?: CapitalTier.C
    val mainOk = mainPct != null && mainPct > ShortRules.LOW_ABSORB_MAIN_PCT
    val flowOk = flow5m != null && flow5m >= ShortRules.flow5mMin(fundsTier)
    val tierHit = ShortRules.pullbackTier(pullback, mainPct)
    val tierIndex = tierHit?.let { ShortRules.PULLBACK_TIERS.indexOf(it) + 1 }
    val formalTier = tierHit != null && !tierHit.experimental
    val linkNeed = if (fundsTier == CapitalTier.A) ShortRules.SECTOR_LINK_A else ShortRules.SECTOR_LINK_C
    val linkOk = sectorLinks != null && sectorLinks >= linkNeed

    if (mainOk) reasons += "主力净占比 ${pct(mainPct!!)} > ${pct(ShortRules.LOW_ABSORB_MAIN_PCT)}"
    else reasons += "主力净占比 ${pct(mainPct)} 未过 ${pct(ShortRules.LOW_ABSORB_MAIN_PCT)} 门槛"
    if (flowOk) reasons += "5 分钟增量 ${yuan(flow5m)} ≥ ${yuan(ShortRules.flow5mMin(fundsTier))}（${fundsTier.label}）"
    else reasons += "5 分钟增量 ${yuan(flow5m)} 未到 ${yuan(ShortRules.flow5mMin(fundsTier))}（${fundsTier.label}）"
    if (tierHit != null) {
        reasons += "回落 ${pct(pullback)} ≤ ${pct(tierHit.maxPullbackPct)}% 且主力 > ${pct(tierHit.minMainPct)}%" +
            if (tierHit.experimental) "（实验档，只记实验分）" else "（正式档 ${tierIndex}/3）"
    } else {
        reasons += "回落 ${pct(pullback)} 不在任何低吸档内（上限 ${pct(ShortRules.PULLBACK_TIERS.last().maxPullbackPct)}%）"
    }
    if (justifyLinks(sectorLinks, linkNeed)) reasons += "板块上涨家数 $sectorLinks 只 ≥ $linkNeed（联动近似）"
    else reasons += "板块上涨家数 ${sectorLinks ?: ShortRules.MISSING_MARK} 只 未到 $linkNeed（联动近似）"
    dominance?.let { reasons += "主导标签：${it.label}" + if (it.experimental) "（实验档）" else "" }

    // ⑤ 09:30–09:40：只观察，不给入场（规格书 §四「突破门槛」）
    val observeOnly = minuteOfDay != NO_CLOCK && ShortRules.isObserveOnlyWindow(minuteOfDay)
    if (minuteOfDay == NO_CLOCK) reasons += "未传当日时间，09:30–09:40 的只观察规则本轮未判"

    if (mainOk && flowOk && formalTier) {
        // 交集已经成立：两池都点头
        return if (observeOnly) {
            reasons += "09:30–09:40 只观察，不进入可入场状态"
            result(PoolPhase.LATE_INTERSECTION)
        } else if (!linkOk) {
            // **缺数据 ≠ 没达标**（2026-12-11 修）：`sectorLinks == null` 时算式是 `null >= need`
            // 恒 false，原来那句"还差板块联动"把"根本没拿到这个数"说成了"差一点"。
            reasons += if (sectorLinks == null) {
                "缺板块联动数据（该源这一项没回），不足以判「满足门槛」"
            } else {
                "板块上涨家数 ${sectorLinks} 只未达 ${linkNeed} 只门槛（联动近似）"
            }
            result(PoolPhase.WAIT_RETEST)
        } else if (missing.isNotEmpty()) {
            // 规格书 §六 + lead 硬要求：任一字段缺失都不许给 ENTRY_ELIGIBLE（缺数据可以观察，不能"满足门槛"）
            reasons += "缺 ${missing.joinToString("/")}，不足以判「满足门槛」"
            result(PoolPhase.WAIT_RETEST)
        } else {
            reasons += "正式档全部条件满足（这是「满足门槛」，不是买入建议）"
            result(PoolPhase.ENTRY_ELIGIBLE)
        }
    }

    if (mainOk && flowOk && tierHit != null) {
        // 只在实验档命中：记实验分，不进入场
        reasons += "仅命中实验档，不进入可入场状态"
        return result(PoolPhase.RETEST_READY)
    }

    if (mainOk && flowOk) {
        // 两池都强，但回落还没到档内
        return if (pullback == null) {
            reasons += "缺回落幅度，无法判断是否回踩到位"
            result(PoolPhase.WAIT_RETEST)
        } else {
            reasons += "等回踩到 ${pct(ShortRules.PULLBACK_TIERS.first().maxPullbackPct)}% 以内"
            result(PoolPhase.INTERSECTION_LATCHED)
        }
    }

    if (dominance != null) {
        reasons += "资金层面已出现主导标签，但门槛未全满足"
        return result(PoolPhase.PRE_INTERSECTION)
    }

    return result(PoolPhase.OBSERVING)
}

private fun justifyLinks(sectorLinks: Int?, need: Int): Boolean = sectorLinks != null && sectorLinks >= need

// 三条格式化全部委托数据层 `Units`（唯一实现处）：UI 自己拼「亿/万」与小数位，
// 迟早和 `Units.fmtAmount` 的进位规则（1e11 起用 0 位、1e12 换万亿）分叉出两种数法。
private fun price(v: Double): String = com.ceres.data.units.Units.fmtPrice(v)

private fun pct(v: Double?): String =
    if (v == null || !v.isFinite()) ShortRules.MISSING_MARK
    else com.ceres.data.units.Units.fmtPct(v, withSign = false, digits = 2)

private fun yuan(v: Double?): String {
    if (v == null || !v.isFinite()) return ShortRules.MISSING_MARK
    // 只保留正负号（`Units.fmtAmount` 给的是绝对值口径），量级与小数位由数据层定。
    val sign = if (v < 0) "-" else ""
    val body = com.ceres.data.units.Units.fmtAmount(kotlin.math.abs(v))
    return sign + body + if (body.endsWith("元") || body.endsWith("亿") || body.endsWith("万")) "" else "元"
}
