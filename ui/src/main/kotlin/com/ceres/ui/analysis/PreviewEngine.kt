package com.ceres.ui.analysis

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * 离屏预览用的假引擎。
 *
 * 为什么要它：分析页是**异步多阶段**界面（设置 → 进度 → 报告三段），离屏渲染只能定格一帧，
 * 所以必须能直接把「跑到一半」和「已经有报告」这两帧造出来。这份样例数据只活在预览模块里，
 * 真机走 [DefaultAnalysisEngine] 的真实取数与规则推演，**不会被这类假数据污染**。
 *
 * @param stopAfterStage 非 null 时只跑到该阶段就停住（截"运行中"画面）；null = 直接出完整报告
 * @param failAfterStage 非 null 时在跑到该阶段后发 [AnalysisProgress.Failed]（截失败态与「重试」按钮）
 */
class PreviewAnalysisEngine(
    private val stopAfterStage: Int? = null,
    private val failAfterStage: Int? = null,
) : AnalysisEngine {

    @Volatile private var cancelled = false

    override fun analyze(request: AnalysisRequest): Flow<AnalysisProgress> = flow {
        cancelled = false
        emit(AnalysisProgress.Stage("读取行情与当日情绪", 0.12f, "上证 3533.79 −1.23% · 跌 5235 家"))
        if (halt(0)) return@flow
        emit(AnalysisProgress.Note("技术面分析师出场：12 条证据"))
        if (failAfterStage != null && failAfterStage <= 1) {
            emit(AnalysisProgress.Failed("行情源暂不可达（已尝试 通达信 / 东方财富 / 腾讯 / 新浪）"))
            return@flow
        }
        emit(AnalysisProgress.Stage("分析师团队并行打分", 0.38f, "技术面 / 资金面 / 情绪面 / 基本面"))
        if (halt(1)) return@flow
        emit(AnalysisProgress.Stage("多空研究员辩论", 0.62f, "第 2 轮：空头反驳主力资金"))
        if (halt(2)) return@flow
        emit(AnalysisProgress.Stage("风控复核", 0.84f, "波动率偏高，未触发否决"))
        if (halt(3)) return@flow
        emit(AnalysisProgress.Stage("组合经理定稿", 0.95f, "增持 · 置信度 62"))
        emit(AnalysisProgress.Done(sampleReport(request)))
    }

    override fun cancel() {
        cancelled = true
    }

    private companion object {
        const val SAMPLE_SECID = "1.600519"
    }

    /** 只播前 [n] 段就收尾 —— 故意不发 Done，这一帧就是"跑到一半"的画面。 */
    private fun halt(index: Int): Boolean = stopAfterStage != null && index >= stopAfterStage

    private fun sampleReport(request: AnalysisRequest): AnalysisReport {
        // 样例报告的数字全部是茅台的真实快照（1485.75 / MA20 1465.07 / 主力 +9.71 亿…），
        // 所以标的必须跟着样例走：请求里没有茅台时才退到第一只，避免出现「宁德时代的 secid + 茅台的数字」。
        val secid = request.secids.firstOrNull { it == SAMPLE_SECID }
            ?: request.secids.firstOrNull()
            ?: SAMPLE_SECID
        val name = if (secid == SAMPLE_SECID) "贵州茅台" else "宁德时代"
        val env = MarketEnvironment(
            label = "情绪偏空（跌 5235 家 / 涨停 28）",
            breadthUp = 313,
            breadthDown = 5235,
            limitUp = 28,
            limitDown = 58,
            amountYuan = 1.4222e12,
            indices = listOf("上证指数" to -1.23, "深证成指" to -3.09, "创业板指" to -3.54),
            hotBoards = listOf("固态电池" to 2.14, "白酒" to 0.86, "算力租赁" to -1.12),
            note = "两市成交 1.42 万亿（指数成交额合计口径）",
        )
        val analysts = listOf(
            AnalystReport(
                role = AnalystRole.TECHNICAL,
                stance = Stance.BULL,
                score = 34,
                headline = "站上 MA20 且九转位于第 7 根，趋势尚未破坏",
                evidences = listOf(
                    Evidence(
                        role = AnalystRole.TECHNICAL,
                        title = "均线多头排列",
                        detail = "MA5 1471.63 > MA10 1471.61 > MA20 1465.07，价格位于 MA20 上方 1.41%",
                        score = 18,
                        metrics = listOf(
                            Metric("MA20 乖离", "+1.41%", 1),
                            Metric("MA60", "1421.86", 0),
                        ),
                    ),
                    Evidence(
                        role = AnalystRole.TECHNICAL,
                        title = "MACD 高位黏合",
                        detail = "DIF 12.82 / DEA 13.82，红柱收缩，动能减弱但未死叉",
                        score = -6,
                        metrics = listOf(Metric("HIST", "-1.99", -1)),
                    ),
                ),
                weight = 1.0,
            ),
            AnalystReport(
                role = AnalystRole.CAPITAL,
                stance = Stance.BULL,
                score = 41,
                headline = "主力净流入 9.71 亿，但 94% 来自超大单单笔",
                evidences = listOf(
                    Evidence(
                        role = AnalystRole.CAPITAL,
                        title = "主力资金净流入",
                        detail = "主力 +9.71 亿（占成交额 9.9%），超大单 +9.12 亿、大单 +5826 万",
                        score = 26,
                        metrics = listOf(
                            Metric("超大单", "+9.12亿", 1),
                            Metric("大单", "+5826万", 1),
                            Metric("小单", "0", 0),
                        ),
                    ),
                ),
                weight = 0.9,
                caveats = listOf("跟随资金（中小单）几乎为 0，流入集中度高"),
            ),
            AnalystReport(
                role = AnalystRole.SENTIMENT,
                stance = Stance.BEAR,
                score = -28,
                headline = "全市场下跌 5235 家，情绪冰点，个股逆势需额外成交支撑",
                weight = 0.8,
            ),
            AnalystReport(
                role = AnalystRole.FUNDAMENTAL,
                stance = Stance.BULL,
                score = 22,
                headline = "PE(TTM) 22.61 低于同业中位 22.75，ROE 24.47%",
                weight = 0.6,
            ),
        )
        val plan = ResearchPlan(
            rating = Rating.OVERWEIGHT,
            bullScore = 74,
            bearScore = 41,
            rationale = "多头在均线结构与主力流入上占优，空头对『中小单跟随为零』的反驳成立但不足以推翻结论。",
            strategicActions = "分批为主：首笔不超过 2 成，回踩 MA20（1465 附近）加一次；跌破 1440.81 支撑离场。",
            turns = listOf(
                DebateTurn(1, "多头研究员", Stance.BULL, "主力净流入 9.71 亿且站上 MA20，回踩不破即多头结构。", null, 70),
                DebateTurn(1, "空头研究员", Stance.BEAR, "全市场 5235 家下跌，个股逆势上涨缺乏板块共振。", "对方所说的流入 94% 来自单笔超大单，跟随资金为零。", 62),
                DebateTurn(2, "多头研究员", Stance.BULL, "ROE 24.47%、PE 22.61 处同业中位下方，估值提供下限。", "若跟随资金不接力，估值也挡不住情绪杀。", 55),
                DebateTurn(3, "空头研究员", Stance.BEAR, "情绪冰点期逆势上涨的历史样本回撤中位数 8.2%，胜率不到四成。", "这是把波动当趋势的典型误读。", 48),
            // 深度档决定辩论几轮（与 [AnalysisDepth.debateRounds] 一致），预览帧也要跟着变，
            // 否则设置里选「快速」、图里仍摆着第 2/3 轮，看起来像深度没生效。
            ).filter { it.round <= request.options.depth.debateRounds },
        )
        val trade = TradeProposal(
            action = TradeAction.BUY,
            reasoning = "评级增持，采用分批建仓；以 MA20 与最近支撑作为风控锚点。",
            entry = 1485.75,
            stopLoss = 1433.0,
            positionSizing = "首笔不超过 2 成",
            atr = 24.6,
        )
        val risk = RiskView(
            level = RiskLevel.MEDIUM,
            points = listOf(
                "情绪冰点期个股逆势上涨，回撤风险高于常态",
                "超大单单笔占比过高，次日可能反手",
                "止损距离 3.5%，与 ATR 24.6 相当，属正常波动范围",
            ),
            veto = false,
        )
        val decision = PortfolioDecision(
            rating = Rating.OVERWEIGHT,
            confidence = 62,
            summary = "结构未破、估值不贵，但情绪面拖累，给增持而不是买入。",
            risks = risk.points.take(2),
        )
        return AnalysisReport(
            id = "preview",
            createdAtMs = 1795295400000L,
            request = request,
            // 关掉「结合当日市场情绪」时不摆这张卡（空环境会被 EnvironmentCard 的空值守卫直接跳过）。
            environment = if (request.options.withMarketContext) env else MarketEnvironment(),
            // 只保留请求里勾上的分析师 —— 预览帧也要诚实反映「这次谁出场」，
            // 否则关掉四位分析师后图里仍摆着五张卡，看起来像开关没生效。
            analysts = analysts.filter { it.role.enabledIn(request.options) },
            plan = plan,
            trade = trade,
            risk = risk,
            decision = decision,
            elapsedMs = 2_860L,
            notes = listOf("代表标的：$name（$secid）", "预览样例数据，真机由规则引擎实时推算"),
            // 逐标的结论卡：样例必须**至少两行**，否则 `AnalysisReportView` 的「逐标的结论」段
            // 任何样张都拍不到（r3s-15 改完两轮都无法出图验收，r5s-07）。
            // 第二只用一只名字与 secid 都不同的标的，这样"点击行传的是真 secid 而不是名字"
            // 才有样张可证（名字与代码不同的两只标的最能暴露那个 bug）。
            perTarget = listOf(
                TargetResult(secid = secid, name = name, decision = decision),
                TargetResult(
                    secid = "0.000001",
                    name = "平安银行",
                    decision = PortfolioDecision(
                        rating = Rating.HOLD,
                        confidence = 44,
                        summary = "样例：估值分位居中、资金面平稳，等业绩确认。",
                    ),
                ),
            ),
        )
    }
}

/** 该分析师在本次选项里是否出场（与 DefaultAnalysisEngine.runAnalysts 的判据一一对应）。 */
internal fun AnalystRole.enabledIn(options: AnalysisOptions): Boolean = when (this) {
    AnalystRole.TECHNICAL -> options.withTechnical
    AnalystRole.CAPITAL -> options.withCapital
    AnalystRole.SENTIMENT -> options.withSentiment
    AnalystRole.FUNDAMENTAL -> options.withFundamental
    AnalystRole.NEWS -> options.withNews
}
