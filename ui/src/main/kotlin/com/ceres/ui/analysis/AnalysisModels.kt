package com.ceres.ui.analysis

import androidx.compose.runtime.Immutable




enum class AnalysisScope(val label: String, val hint: String) {
    STOCK("个股分析", "单只股票的完整多空辩论"),
    WATCHLIST("自选股分析", "按自选页顺序逐只分析，同一套规则打分"),
    BOARD("板块分析", "板块内成分股与轮动"),
    MARKET("行情分析", "大盘、情绪与资金面全景"),


    QUANT("量化归纳", "对这批筛选命中逐只分析，同一套规则打分"),
}

/** 分析深度：直接决定辩论轮数与证据条数，也就决定了耗时。 */
enum class AnalysisDepth(val label: String, val debateRounds: Int, val maxEvidence: Int) {
    QUICK("快速", 1, 4),
    STANDARD("标准", 2, 6),
    DEEP("深度", 3, 9),
}

enum class AnalystRole(val label: String) {
    TECHNICAL("技术面"),
    CAPITAL("资金面"),
    SENTIMENT("情绪面"),
    FUNDAMENTAL("基本面"),
    NEWS("消息面"),
}

enum class Stance(val label: String) {
    BULL("偏多"),
    BEAR("偏空"),
    NEUTRAL("中性"),
}


enum class Rating(val label: String, val tone: Int) {
    BUY("买入", 2),
    OVERWEIGHT("增持", 1),
    HOLD("观望", 0),
    UNDERWEIGHT("减持", -1),
    SELL("卖出", -2),
}

enum class TradeAction(val label: String) {
    BUY("买入"),
    HOLD("观望"),
    SELL("卖出"),
}

enum class RiskLevel(val label: String) {
    LOW("低"),
    MEDIUM("中"),
    HIGH("高"),
    EXTREME("极高"),
    /**
     * 评级依据全缺（行情 / ATR / 止损距离 / PE 一个都没有）。
     *
     * 为什么必须有这一档而不是落进 [LOW]：`riskReview` 的老写法用 `?: 0.0` 兜底，
     * 行情全缺时三条判据都为假 → 判「低」。缺数据被读成"安全"是最危险的一类谎言（ai-8）。
     * 与 `com.ceres.data.RiskLevel.UNKNOWN` 同名同义，两个枚举各管各的域。
     */
    UNKNOWN("未评级"),
}

/** 一条可核验的指标（标签 / 已格式化好的值 / tone=-1 偏空 0 中性 1 偏多）。 */
data class Metric(val label: String, val value: String, val tone: Int = 0)

/** 一条证据：分析师「看到什么 → 推出什么」，[score] 是它对多空方向的贡献（-100..100）。 */
data class Evidence(
    val role: AnalystRole,
    val title: String,
    val detail: String,
    val score: Int,
    val metrics: List<Metric> = emptyList(),
)

/**
 * 一位分析师的产出。
 *
 * @param score 该维度的多空打分（-100 极度看空 .. +100 极度看多），由各项证据加权得出
 * @param weight 该维度在总评里的权重（技术 1.0 / 资金 0.9 / 情绪 0.8 / 基本面 0.6 / 消息 0.5 之类），
 *   由引擎按「数据是否齐备」再打折 —— 拿不到数据就不该有话语权
 * @param caveats 明确写出来的数据缺口（「该数据源未提供财报」），不许静默忽略
 */
data class AnalystReport(
    val role: AnalystRole,
    val stance: Stance,
    val score: Int,
    val headline: String,
    val evidences: List<Evidence> = emptyList(),
    val weight: Double = 1.0,
    val caveats: List<String> = emptyList(),
    val source: String = "本地规则引擎",
)

/** 辩论中的一句话。[rebuttal] 是对对方最强论点的具体回应（必须点到数字，不许空话）。 */
data class DebateTurn(
    val round: Int,
    val speaker: String,
    val stance: Stance,
    val claim: String,
    val rebuttal: String? = null,
    val strength: Int = 0,
)

/** 研究经理的投资计划。 */
data class ResearchPlan(
    val rating: Rating,
    val bullScore: Int,
    val bearScore: Int,
    val rationale: String,
    val strategicActions: String,
    val turns: List<DebateTurn> = emptyList(),
)

/** 交易员的执行提案。[entry]/[stopLoss] 是绝对价（不是百分比），拿不到就留 null。 */
data class TradeProposal(
    val action: TradeAction,
    val reasoning: String,
    val entry: Double? = null,
    val stopLoss: Double? = null,
    val positionSizing: String? = null,
    val atr: Double? = null,
)

/** 风控结论。[veto] = true 时组合经理必须把评级压到 HOLD 或更保守。 */
data class RiskView(
    val level: RiskLevel,
    val points: List<String> = emptyList(),
    val veto: Boolean = false,
)

/** 组合经理的最终决定。 */
data class PortfolioDecision(
    val rating: Rating,
    val confidence: Int,
    val summary: String,
    val risks: List<String> = emptyList(),
    val horizon: String = "短中线（5–20 个交易日）",
    /**
     * 这份结论**针对哪一只标的**（多标的报告里就是"代表标的"）。
     *
     * 为什么要单独一个字段而不是只写在 [summary] 里：多标的范围（自选 / 板块 / 量化归纳）
     * 的评级、入场价、止损都来自 `rep`（综合分最高的那一只），可卡头只印范围名，
     * 读者会以为"整个自选都增持"。名字进字段后，卡头与逐标的列表都能指名，
     * 而 `summary` 被大模型润色改写时这个字段也不会丢（润色只动措辞）。
     * null = 范围级结论、没有单一标的（例如"全部分析师被关掉"的诚实空报告）。
     */
    val targetName: String? = null,
)

/**
 * 当日市场环境 —— 「结合当日市场情绪增加选项」那条需求就落在这里：
 * 同一只股票在普涨日与跌停潮里，同一个技术形态的意义完全不同。
 */
data class MarketEnvironment(
    val label: String = "未知",
    val breadthUp: Int = 0,
    val breadthDown: Int = 0,
    val limitUp: Int = 0,
    val limitDown: Int = 0,
    val amountYuan: Double = 0.0,
    val indices: List<Pair<String, Double>> = emptyList(),
    val hotBoards: List<Pair<String, Double>> = emptyList(),
    val note: String = "",
) {
    val total: Int get() = breadthUp + breadthDown
    val upRatio: Double get() = if (total <= 0) 0.0 else breadthUp.toDouble() / total
}

/**
 * 量化筛选命中的一只（R12-P4，2026-12-19）。
 *
 * 这个类型存在的唯一理由：**让分析报告能说清"这只为什么在这儿"**。
 * 旧版批量入口只传 `secid` 列表，于是报告里 12 只票和自选 12 只长得一模一样——
 * 读者看不出它是「阈值 75 以上、名次第 3、命中『多头排列』」，也看不出这些分**不是模型给的**。
 *
 * 三条纪律（都写进探针）：
 *  1. [score] 为 null 就是**未评分**（规则算不出来），界面/报告写「未评分」，绝不写 0；
 *  2. [strategyLabels] 可以为空（缺轴不算命中），空就写「无策略标签」，不编；
 *  3. [snapshotAt] 是**筛选快照**的时间，与本次分析取数时间是两个时间，必须分别显示。
 */
@Immutable
data class QuantHit(
    val secid: String,
    val name: String? = null,
    /** 本地规则分 0..100（`QuantScore`/`Screening.evaluate` 的满足度）；null = 未评分。 */
    val score: Double? = null,
    /** 命中的策略标签（`ModePolicy.presetsOf(mode)` 里满足的方案名），可空、可多个。 */
    val strategyLabels: List<String> = emptyList(),
    /** 1 起的名次：调用方按「分数降序 + secid 升序」排好后给，引擎只认它，不重排。 */
    val rank: Int = 0,
    /** 筛选快照落盘时间（ms epoch）；0 = 未知（旧入口或调用方没给），未知就不显示时间。 */
    val snapshotAt: Long = 0L,
    /** 本档是否为"宽条件"（阈值放宽/只筛硬条件），报告里要一并说出来。 */
    val wide: Boolean = false,
)

/**
 * 「这批标的的来源与两个时间」——报告头/尾必须能自证的那几句（R12-P4）。
 *
 * 为什么单独成型而不是塞进字符串：报告会被存进历史（`AnalysisHistory`），
 * 回看时按钮文案已经不在了，只剩报告本身；到时候"快照 12-18 15:00 / 取数 12-19 09:40"
 * 必须还能从结构里还原，而不是寄希望于当时那句 notes 没被截断。
 */
@Immutable
data class QuantProvenance(

    val totalHits: Int,
    /** 本次实际分析只数（受批量上限约束）。 */
    val analyzedCount: Int,
    /** 批量上限本身（默认 12），用来解释为什么少了。 */
    val cap: Int,
    /** 筛选快照时间（ms epoch）；<=0 表示调用方没给（旧入口），此时不显示。 */
    val snapshotAt: Long = 0L,
    /** 本次分析的取数时刻（ms epoch），引擎跑完即写。 */
    val fetchedAt: Long = 0L,
    /** 本档是否宽条件。 */
    val wide: Boolean = false,
    /** 未评分的只数（score == null），报告里单列，避免"前 12 只都是高分"的错觉。 */
    val unscoredCount: Int = 0,
) {
    /** 来源标注：**本地规则分，不是模型置信度**。固定句式，界面只许加前缀不许改写。 */
    val sourceLabel: String
        get() = "来源：本地规则分（非模型）"
}

/** 分析选项：勾掉哪一项，对应分析师就不出场（引擎里表现为「该维度 weight=0」）。 */
data class AnalysisOptions(
    val withTechnical: Boolean = true,
    val withCapital: Boolean = true,
    val withSentiment: Boolean = true,
    val withFundamental: Boolean = true,
    val withNews: Boolean = false,
    val withMarketContext: Boolean = true,
    val depth: AnalysisDepth = AnalysisDepth.STANDARD,
    val useLlm: Boolean = false,
)

/** 一次分析请求。板块分析只填 [boardCode]/[boardName]，其余按范围取用。 */
data class AnalysisRequest(
    val scope: AnalysisScope,
    val secids: List<String> = emptyList(),
    val boardCode: String? = null,
    val boardName: String? = null,
    /**
     * 量化批量命中（`QUANT` 档用；R12-P4）。
     *
     * 与 [secids] 的分工：`secids` 是"分析谁"，本字段是"为什么是它"——规则分、策略标签、
     * 名次、筛选快照时间。**顺序即名次**：调用方（量化单页）已按「分数降序 + secid 升序」
     * 排好，引擎不得按任何 UI 排序重排或重截。
     *
     * 为空即"旧入口"：此时退回 [secids] 的老行为，报告里不写任何量化来源标注。
     */
    val quantHits: List<QuantHit> = emptyList(),
    /** 池内命中总数（**不是**本页可见行数）；0 = 调用方没给，报告里就不写"共 N 只"。 */
    val quantTotalHits: Int = 0,
    val options: AnalysisOptions = AnalysisOptions(),
)


data class AnalysisReport(
    val id: String,
    val createdAtMs: Long,
    val request: AnalysisRequest,
    val environment: MarketEnvironment = MarketEnvironment(),
    val analysts: List<AnalystReport> = emptyList(),
    val plan: ResearchPlan? = null,
    val trade: TradeProposal? = null,
    val risk: RiskView? = null,
    val decision: PortfolioDecision? = null,
    val elapsedMs: Long = 0,
    val notes: List<String> = emptyList(),
    /** 每个被分析标的的最终评级（自选股 / 板块分析时逐只列出）。 */
    val perTarget: List<TargetResult> = emptyList(),
    /**
     * 「这批票是怎么来的」：本档是否为量化批量、来源是本地规则分、筛选快照时间与本次取数时间。
     * 只有 `QUANT` 档且调用方带了 [AnalysisRequest.quantHits] 时才非空；
     * 为空 = 普通分析，报告不写任何来源/双时间（单只入口行为保持不变）。
     */
    val quantProvenance: QuantProvenance? = null,
)

/**
 * 一只标的的结论。
 *
 * `secid` 与 `name` 必须**分开存**：早先这里是 `Pair<String, PortfolioDecision>`，第一个槽里放的是
 * `name`，而点击行把它当 secid 推路由（`onCeres(secid, secid)`）——点"贵州茅台"就把中文名当
 * secid 传下去，个股页既没有报价也没有 K 线（r3s-15）。两者同名只是偶然（指数、部分期货）。
 */
@Immutable
data class TargetResult(
    val secid: String,
    val name: String,
    val decision: PortfolioDecision,
    /** 该只在筛选里的原始位置（分数/标签/名次）；非量化档为 null。 */
    val quantHit: QuantHit? = null,
)

/** 运行进度：UI 只认这一种事件流，跑完即 [Done]，此后引擎必须释放一切资源。 */
sealed interface AnalysisProgress {
    /** [fraction] 0..1，用于进度条；[detail] 是当前一句话。 */
    data class Stage(val label: String, val fraction: Float, val detail: String = "") : AnalysisProgress
    /** 过程日志（哪个分析师出场、拿到几条证据、辩论到第几轮）。 */
    data class Note(val text: String) : AnalysisProgress
    data class Done(val report: AnalysisReport) : AnalysisProgress
    data class Failed(val message: String) : AnalysisProgress
}


data class AnalysisContext(
    val secid: String,
    val name: String,
    val quote: com.ceres.data.Quote? = null,
    val detail: com.ceres.data.StockDetail? = null,
    val bars: List<com.ceres.data.Bar> = emptyList(),
    val capital: com.ceres.data.Capital? = null,
    val financials: com.ceres.data.FinancialReport? = null,
    val news: List<com.ceres.data.NewsItem> = emptyList(),
    val environment: MarketEnvironment = MarketEnvironment(),
    val options: AnalysisOptions = AnalysisOptions(),
    /** 量化批量档带进来的筛选背景（分数/策略/名次）；非量化档为 null。 */
    val quantHit: QuantHit? = null,
) {
    /** 数据齐备程度（0..1）：引擎据此给每位分析师的权重打折，缺数据的维度说话就该小声。 */
    val completeness: Double
        get() {
            var have = 0
            var total = 0
            if (options.withTechnical) { total++; if (bars.size >= 20) have++ }
            if (options.withCapital) { total++; if (capital != null) have++ }
            if (options.withSentiment) { total++; if (environment.total > 0) have++ }
            if (options.withFundamental) { total++; if (financials?.rows?.isNotEmpty() == true) have++ }
            if (options.withNews) { total++; if (news.isNotEmpty()) have++ }
            return if (total == 0) 0.0 else have.toDouble() / total
        }
}
