package com.ceres.ui.analysis

import com.ceres.data.Bar
import com.ceres.data.Capital
import com.ceres.data.FinancialReport
import com.ceres.data.MarketRepository
import com.ceres.data.NewsItem
import com.ceres.data.Quote
import com.ceres.data.RankKind
import com.ceres.data.StockDetail
import com.ceres.data.getOrNull
import com.ceres.data.perf.Pools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt


class DefaultAnalysisEngine(
    private val repo: MarketRepository,
    private val scope: CoroutineScope,
) : AnalysisEngine {

    /** 当前这次分析的根 Job。`cancel()` 与「重复 analyze」都从这里下手。 */
    @Volatile
    private var work: Job? = null

    /** 自增序号，只为给报告一个稳定 id（不依赖时间戳撞车）。 */
    private val runs = AtomicLong()

    /** 分析师并发上限：12 只自选 × 5 位分析师一次全上会把手机烫穿，也拿不到更多信息。 */
    private val analystParallelism = 5

    /** 多标的时的批大小：3 只一批 —— 实测 4 只以上并发对总耗时没有帮助（网络排队）。 */
    private val batchSize = 3

    override fun cancel() {
        work?.cancel(CancellationException("用户取消"))
        work = null
    }

    override fun analyze(request: AnalysisRequest): Flow<AnalysisProgress> = flow {
        // 重复调用：先掐掉上一次，避免两个流同时改 UI 进度条。
        cancel()
        val startedAt = System.currentTimeMillis()
        val run = Job(scope.coroutineContext[Job] ?: Job())
        work = run
        // 进度从子协程流出来：Channel 而不是直接 emit（emit 只能在流自身的上下文里调用）。
        val out = Channel<AnalysisProgress>(Channel.UNLIMITED)
        val runner = scope.launch(Dispatchers.Default + run) {
            try {
                runPipeline(request, startedAt, out)
            } catch (c: CancellationException) {
                // 被 cancel()：仍然给 UI 一个明确的终态，然后把异常继续抛给结构化并发。
                withContext(NonCancellable) { out.send(AnalysisProgress.Failed("已取消")) }
                throw c
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    out.send(AnalysisProgress.Failed(t.message?.takeIf { it.isNotBlank() } ?: "分析失败：${t.javaClass.simpleName}"))
                }
            } finally {
                out.close()
            }
        }
        try {
            for (p in out) emit(p)
        } finally {
            // 无论是正常结束、异常还是收集方取消，这里都把子 job 收干净。
            run.cancel()
            runner.cancel()
            out.close()
            if (work === run) work = null
        }
    }

    // ------------------------------------------------------------------ 管线

    private suspend fun runPipeline(
        request: AnalysisRequest,
        startedAt: Long,
        out: Channel<AnalysisProgress>,
    ) {
        // 备数阶段有并发写入（每路失败都要记一句），所以用同步包装。
        val notes: MutableList<String> = java.util.Collections.synchronizedList(ArrayList<String>())
        val options = request.options
        val progress = Progress(out)

        progress.stage(0.02f, "准备分析", "确认范围与选项")

        // ---- 1. 备数 ------------------------------------------------------
        val env = buildEnvironment(options, notes)
        progress.stage(0.10f, "备数", environmentLine(env))

        val targets = resolveTargets(request, notes)
        if (targets.isEmpty()) {
            progress.failed("没有可分析的标的（${request.scope.label}）")
            return
        }
        progress.note("待分析 ${targets.size} 只：${targets.take(6).joinToString("、") { it.second }}${if (targets.size > 6) " 等" else ""}")

        val contexts = ArrayList<Pair<String, AnalysisContext>>()
        val batches = targets.chunked(batchSize)
        batches.forEachIndexed { index, batch ->
            if (!currentCoroutineContext().isActive) return
            val from = (0.12f + 0.30f * index / batches.size.coerceAtLeast(1))
            val to = (0.12f + 0.30f * (index + 1) / batches.size.coerceAtLeast(1))
            progress.stage(from, "取数据", "第 ${index + 1}/${batches.size} 批：${batch.joinToString("、") { it.second }}")
            val got = coroutineScope {
                batch.map { (secid, name) ->
                    // 量化档：按 secid 找本只的筛选背景，原样带进 context（拿不到就是 null，不编）。
                    val hit = request.quantHits.firstOrNull { it.secid == secid }
                    async(Dispatchers.IO) { prepareContext(secid, name, env, options, notes, hit) }
                }.awaitAll()
            }
            contexts += got
            progress.stage(to, "取数据", "已备齐 ${contexts.size}/${targets.size} 只")
        }
        // 取数结束的时刻：报告里要和"筛选快照时间"分开写的那一个（R12-P4）。
        val fetchedAtMs = System.currentTimeMillis()

        // ---- 2. 分析师并行 ------------------------------------------------
        val results = ArrayList<TargetResult>(contexts.size)
        contexts.forEachIndexed { index, (name, ctx) ->
            if (!currentCoroutineContext().isActive) return
            val base = 0.42f + 0.46f * index / contexts.size.coerceAtLeast(1)
            progress.stage(base, "分析师团队", whoLine(name, contexts.size, index, "出场"))
            val analysts = runAnalysts(ctx, index, contexts.size, progress, notes)
            if (analysts.isEmpty()) {
                notes += "$name：没有任何分析师能出场（选项全关或无数据），已跳过"
                return@forEachIndexed
            }
            val rounds = options.depth.debateRounds
            progress.stage(base + 0.02f, "多空辩论", "$name · 第 1/$rounds 轮：多头列证据，空头找漏洞")
            val plan = runDebate(ctx, analysts, rounds)
            plan.turns.groupBy { it.round }.forEach { (round, turns) ->
                if (round > 1) {
                    progress.note("$name · 第 $round 轮辩论：${turns.firstOrNull()?.speaker ?: "空头"}反驳「${turns.firstOrNull()?.rebuttal?.take(24) ?: "核心假设"}」")
                }
            }
            val trade = traderFrom(ctx, plan)
            val risk = riskReview(ctx, plan, trade)
            if (risk.veto) progress.note("$name · 风控否决：${risk.points.firstOrNull() ?: "风险过高"}")
            val decision = portfolioDecision(ctx, analysts, plan, trade, risk)
            results += TargetResult(name, ctx.secid, analysts, plan, trade, risk, decision)
            val step = 0.44f / contexts.size.coerceAtLeast(1)
            progress.stage(base + step, "组合经理", "$name → ${decision.rating.label}（置信度 ${decision.confidence}）")
        }

        if (results.isEmpty()) {

            // 发 `Failed` 会让界面弹「失败 + 重试」，而重试结果必然一样 —— 那是骗人。
            // 这里给一份诚实的 HOLD 报告：置信度 0、没有证据、话说明白「这不是中性」。
            val elapsedEmpty = System.currentTimeMillis() - startedAt
            notes += "已跳过全部分析师（选项关闭）"
            // 量化档即便这份报告是"空结论"，来源与两个时间照样要写（否则它看起来像一份正常报告）。
            val provEmpty = if (request.quantHits.isEmpty()) null else
                com.ceres.ui.analysis.QuantHits.provenance(
                    hits = request.quantHits,
                    totalHits = request.quantTotalHits,
                    analyzed = 0,
                    cap = AnalysisSettings.maxTargets(),
                    fetchedAt = startedAt,
                )
            if (provEmpty != null) {
                notes += provEmpty.sourceLabel + "：评分与策略标签由筛选器的本地规则引擎算出，**不是**模型置信度"
                notes += "筛选快照 " + com.ceres.ui.quant.AnalysisTime.fmt(provEmpty.snapshotAt) +
                    "；本次分析取数 " + com.ceres.ui.quant.AnalysisTime.fmt(provEmpty.fetchedAt)
            }
            val emptyTrade = TradeProposal(
                action = TradeAction.HOLD,
                reasoning = "未产生可执行价位：没有分析师出场，就没有入场/止损的依据",
                entry = null,
                stopLoss = null,
                positionSizing = "不建仓",
                atr = null,
            )
            // 没有分析师出场 = 一个依据都没有：风险不能写成「低」（ai-8 的第二条路径）。
            val emptyRisk = RiskView(
                level = RiskLevel.UNKNOWN,
                points = listOf("没有分析师出场，风险无法评级（这不等于低风险）"),
                veto = false,
            )
            val emptyDecision = PortfolioDecision(
                rating = Rating.HOLD,
                confidence = 0,
                summary = "本次没有勾选任何分析师维度，没有可供研判的证据；请在设置里至少打开一位分析师。这个结论不是『中性』。",
                risks = emptyList(),
            )
            val emptyReport = AnalysisReport(
                id = "A${startedAt}-${runs.incrementAndGet()}",
                createdAtMs = startedAt,
                request = request,
                environment = env,
                analysts = emptyList(),
                plan = ResearchPlan(
                    rating = Rating.HOLD,
                    bullScore = 0,
                    bearScore = 0,
                    rationale = "没有分析师出场，多空双方都没有证据",
                    strategicActions = "想得到判断，请先在设置里至少打开一位分析师",
                    turns = emptyList(),
                ),
                trade = emptyTrade,
                risk = emptyRisk,
                decision = emptyDecision,
                elapsedMs = elapsedEmpty,
                notes = notes,
                perTarget = emptyList(),
                quantProvenance = provEmpty,
            )
            AnalysisHistory.record(emptyReport)
            progress.stage(1.0f, "完成", "没有分析师出场（选项全关）")
            out.send(AnalysisProgress.Done(emptyReport))
            return
        }

        // ---- 3. 汇总 ------------------------------------------------------
        progress.stage(0.92f, "汇总", "按评级排序 ${results.size} 只标的")
        val ranked = results.sortedByDescending { it.decision.rating.tone * 100 + it.decision.confidence }
        val rep = ranked.maxByOrNull { it.avgScore } ?: ranked.first()
        if (ranked.size > 1) {
            notes += "代表标的 = ${rep.name}（${rep.secid}，综合分 ${rep.avgScore.roundToInt()}，评级 ${rep.decision.rating.label}）"
            // 卡头/结论句指名之外再说一遍边界：多标的报告只有代表标的有价位（ai-1）。
            notes += "报告顶部的评级 / 入场价 / 止损只来自代表标的 ${rep.name}；其余 ${ranked.size - 1} 只只给评级（见逐标的结论），不伪造整体结论"
            notes += "排序：" + ranked.joinToString(" > ") { "${it.name}${it.decision.rating.label}" }
        }
        val elapsed = System.currentTimeMillis() - startedAt
        // R12-P4：量化档的"来源 + 双时间"。报告自己要说清，而不是只靠按钮文案
        // （历史回看时按钮已经不在了，只剩这份冻结的报告）。
        val prov = if (request.quantHits.isEmpty()) null else
            com.ceres.ui.analysis.QuantHits.provenance(
                hits = request.quantHits,
                totalHits = request.quantTotalHits,
                analyzed = contexts.size,
                cap = AnalysisSettings.maxTargets(),
                fetchedAt = fetchedAtMs,
            )
        if (prov != null) {
            notes += prov.sourceLabel + "：评分与策略标签由筛选器的本地规则引擎算出，**不是**模型置信度；两套分不可比。"
            notes += "筛选快照 " + com.ceres.ui.quant.AnalysisTime.fmt(prov.snapshotAt) +
                "；本次分析取数 " + com.ceres.ui.quant.AnalysisTime.fmt(prov.fetchedAt) +
                "（两个时间可以不同：旧盘筛出来的票、被新数据评价）"
            if (prov.unscoredCount > 0) {
                notes += "分析名单里 ${prov.unscoredCount} 只未评分：规则算不出分数，报告里标「未评分」，不当 0 分处理"
            }
            if (prov.totalHits > prov.analyzedCount) {
                notes += "池内命中 ${prov.totalHits} 只，本轮只分析了前 ${prov.analyzedCount} 只（批量上限 ${prov.cap}）"
            }
        }
        val report = AnalysisReport(
            id = "A${startedAt}-${runs.incrementAndGet()}",
            createdAtMs = startedAt,
            request = request,
            environment = env,
            analysts = rep.analysts,
            plan = rep.plan,
            trade = rep.trade,
            risk = rep.risk,
            decision = rep.decision,
            elapsedMs = elapsed,
            notes = notes,
            perTarget = ranked.map { r ->
                TargetResult(
                    secid = r.secid,
                    name = r.name,
                    decision = r.decision,
                    // 逐只的筛选背景：按 secid 取回本只的 hit（没有就是 null，报告里不写）
                    quantHit = contexts.firstOrNull { it.second.secid == r.secid }?.second?.quantHit,
                )
            },
            // 「这批票怎么来的」+ 两个时间：只有量化档带载荷时才非空，普通分析仍是 null。
            quantProvenance = prov,
        )
        // ---- 4. 大模型润色（可选，设置页 analysisUseLlm + 端点）-----------------
        val polished = polishIfEnabled(report, progress, notes)
        // 设置页「保留历史」：容量 0 = 不留，改档下一次写入即生效（见 AnalysisHistory）。
        AnalysisHistory.record(polished)
        // 末帧就写 1.0：有的壳子只拿 `Stage.fraction` 画进度条，若停在 0.95 会永远"差一点"。
        progress.stage(1.0f, "完成", "用时 ${elapsed}ms")
        out.send(AnalysisProgress.Done(polished))
    }

    /**
     * 设置页「大模型润色」（开关/来源/端点三格 或 内置免费模型）真正落地的地方。
     *
     * 三条边界（不这么做就等于假开关）：
     *  1. 开关关着、或选自定义端点但端点空着 → **不发请求**，报告原样返回（设置页副标题也这么写的）；
     *  2. 只润色**组合经理结论句**，其它字段（评级、价位、证据）一个字都不许动；
     *  3. 润色失败/超时/引入了原文没有的数字 → 原句保留，原因写进 notes，
     *     所以「开了润色但网络不通」的结果仍然是一份完整报告，不会变空。
     */
    private suspend fun polishIfEnabled(
        report: AnalysisReport,
        progress: Progress,
        notes: MutableList<String>,
    ): AnalysisReport {
        val decision = report.decision ?: return report

        // 「为什么这次没润色」，而不是静默走本地措辞（那种静默就是假开关的感觉）。
        if (!com.ceres.ui.theme.DisplayPrefs.analysisUseLlm) return report
        val route = AnalysisSettings.llmRoute() ?: run {
            notes += "大模型润色已跳过：设置里没填端点（analysisLlmEndpoint 为空）"
            return report
        }
        progress.stage(0.96f, "润色", if (route is LlmRoute.Free) "交给内置免费模型改写措辞（不改数字）" else "交给大模型改写措辞（不改数字）")
        val r: LlmPolisher.Result = when (route) {
            is LlmRoute.Custom -> LlmPolisher.polish(decision.summary, "组合经理结论", route.config)
            LlmRoute.Free -> LlmPolisher.polishFree(decision.summary, "组合经理结论")
        }
        if (!r.ok) {
            notes += "大模型润色回退：${r.error ?: "未成功"}"
            return report
        }
        val modelName = when (route) {
            is LlmRoute.Custom -> route.config.model.ifBlank { "端点默认" }
            LlmRoute.Free -> r.model.ifBlank { "内置免费模型" }
        }
        notes += "大模型润色：结论句已改写（模型 $modelName，数字校验通过）"
        return report.copy(decision = decision.copy(summary = r.text))
    }

    // ------------------------------------------------------------------ 备数

    private suspend fun buildEnvironment(options: AnalysisOptions, notes: MutableList<String>): MarketEnvironment {
        if (!options.withMarketContext) {
            notes += "未结合当日市场环境（选项里关掉了）：本结论只看个股自身数据"
            return MarketEnvironment(note = "未启用市场环境")
        }
        // 当前仓库挂在哪个市场：港美期货**没有**涨跌家数与榜单（`breadth()`/`rank()` 恒 Err），
        // 这两项失败是能力差异不是网络故障（2026-11-28 港美期货专项 T1）。
        // 判据问仓库自己（`SwitchableRepository.mode()` / `GlobalRepository.mode`），
        // 不在 UI 侧另写一份市场推断。
        val noMarketWideData = when (repo) {
            is com.ceres.data.SwitchableRepository -> repo.mode() != com.ceres.data.MarketMode.CN
            is com.ceres.data.global.GlobalRepository -> repo.mode != com.ceres.data.MarketMode.CN
            else -> false
        }
        // 三路并行（leg 内部已经在根 job 下并发起协程），各自 2s 截止。
        val breadthSlot = leg(2_000) { repo.breadth() }
        val indexSlot = leg(2_000) { repo.quotes(INDEX_SECIDS) }
        val hotSlot = leg(2_000) { repo.rank(RankKind.AMOUNT, 5) }
        val breadth = breadthSlot?.getOrNull()
        val indices = indexSlot?.getOrNull().orEmpty()
        val hot = hotSlot?.getOrNull().orEmpty()
        // 港美期货：涨跌家数与榜单**这两个市场没有**（`breadth()`/`rank()` 恒 Err），
        // 不是"取不到"（2026-11-28 T1：能力差异不许说成网络故障）。
        if (breadth == null) {
            notes += if (noMarketWideData) {
                "该市场没有涨跌家数（不是取数失败），情绪面按中性处理"
            } else {
                "涨跌分布取不到（breadth），情绪面按中性处理"
            }
        }
        if (indices.isEmpty()) notes += "指数行情取不到，市场环境缺一项"
        if (hot.isEmpty()) {
            notes += if (noMarketWideData) {
                "该市场没有板块资金榜（不是取数失败），热点板块留空"
            } else {
                "板块资金榜取不到，热点板块留空"
            }
        }
        return MarketEnvironment(
            label = when {
                breadth == null -> "未知"
                breadth.up > breadth.down * 1.5 -> "普涨"
                breadth.down > breadth.up * 1.5 -> "普跌"
                breadth.limitUp > breadth.limitDown * 2 -> "情绪偏热（涨停多于跌停）"
                breadth.limitDown > breadth.limitUp * 2 -> "情绪偏冷（跌停多于涨停）"
                else -> "震荡"
            },
            breadthUp = breadth?.up ?: 0,
            breadthDown = breadth?.down ?: 0,
            limitUp = breadth?.limitUp ?: 0,
            limitDown = breadth?.limitDown ?: 0,
            amountYuan = breadth?.totalAmount ?: 0.0,
            indices = indices.map { (it.name.ifBlank { it.code }) to it.pct },
            hotBoards = hot.map { it.name to it.pct },
            note = "",
        )
    }

    /** 解析「要分析谁」：个股 1 只 / 自选前 12 / 板块成分 12 / 大盘用指数 + 涨跌分布。 */
    private suspend fun resolveTargets(request: AnalysisRequest, notes: MutableList<String>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        when (request.scope) {
            AnalysisScope.STOCK -> {
                // R4 E-01：以前只取 `firstOrNull()`，界面上允许一次选 6 只（`analysisMaxTargets`），
                // 结果后 5 只**静默消失**（报告里一个字都不提）。现在按上限全收，
                // 超出的部分写进 notes —— "少分析了"必须是可见的事实。
                val cap = AnalysisSettings.maxTargets()
                val ids = request.secids.distinct()
                if (ids.isEmpty()) notes += "个股分析没给 secid"
                else {
                    out += ids.take(cap).map { it to it }
                    if (ids.size > cap) notes += "个股给了 ${ids.size} 只，按一次上限 $cap 只分析（其余未分析）"
                }
            }
            AnalysisScope.WATCHLIST -> {
                // 上限来自设置页「一次最多」（analysisMaxTargets），不是写死的 12。
                val cap = AnalysisSettings.maxTargets()
                val ids = request.secids.distinct().take(cap)
                if (request.secids.size > ids.size) notes += "自选共 ${request.secids.size} 只，按前 $cap 只分析（再多等待时间会翻倍）"
                out += ids.map { it to it }
            }
            AnalysisScope.BOARD -> {
                val code = request.boardCode
                if (code == null) {
                    notes += "板块分析没给 boardCode"
                } else {
                    val list = repo.constituents(code, AnalysisSettings.maxTargets()).getOrNull().orEmpty()
                    if (list.isEmpty()) notes += "板块 $code 成分股取不到" else out += list.map { it.secid to it.name }
                }
            }
            AnalysisScope.QUANT -> {
                // 被分析对象是「这次筛选的命中」，由调用方（量化单页）传进来；
                // 取不到就明说，不许拿自选或全市场来顶替（那就是"算的不是你点的那批"）。
                if (request.quantHits.isNotEmpty()) {
                    // 新载荷（R12-P4）：**顺序即名次**，只去重+截断，绝不重排。

                    val cap = AnalysisSettings.maxTargets()
                    val took = com.ceres.ui.analysis.QuantHits.dedupOrdered(
                        request.quantHits,
                        cap,
                    )
                    val total = request.quantTotalHits.takeIf { it > 0 } ?: request.quantHits.size
                    val unscored = took.count { it.score == null }
                    notes += "量化批量：池内命中 $total 只，本轮按评分名次分析前 ${took.size} 只" +
                        (if (total > took.size) "（批量上限 $cap 只）" else "")
                    if (unscored > 0) {
                        notes += "这 ${took.size} 只里有 $unscored 只未评分（规则算不出，不是 0 分），报告里标「未评分」"
                    }
                    if (took.any { it.wide }) notes += "本档含宽条件行：没有命中任何策略标签的票只是「过了评分阈值」，不代表符合某个策略"
                    out += took.map { it.secid to (it.name ?: it.secid) }
                } else {
                    // 旧入口（只给 secids）：行为与之前一字不差，报告不写任何量化来源。
                    val cap = AnalysisSettings.maxTargets()
                    val ids = request.secids.distinct()
                    val took = ids.take(cap)
                    if (ids.isEmpty()) notes += "量化归纳没给标的（筛选没有命中，或调用方没传）"
                    if (ids.size > took.size) notes += "命中 ${ids.size} 只，按前 $cap 只分析（再多等待时间会翻倍）"
                    out += took.map { it to it }
                }
            }
            AnalysisScope.MARKET -> {
                // 大盘分析的标的必须跟着**当前市场**走：早先固定 A 股三大指数，

                val mode = com.ceres.data.MarketMode.fromKey(com.ceres.ui.theme.DisplayPrefs.marketMode)
                val idx = mode.indices.map { it.secid }
                out += (if (idx.isNotEmpty()) idx else INDEX_SECIDS).map { it to it }
                notes += "指数口径：${mode.label}（${idx.size} 条）"
                // 涨跌家数是 A 股口径的统计：非 A 股市场不拿它冒充"本市场的大盘广度"。
                if (mode == com.ceres.data.MarketMode.CN) {
                    val b = repo.breadth().getOrNull()
                    if (b != null) notes += "大盘涨跌分布：涨 ${b.up} / 平 ${b.flat} / 跌 ${b.down}（涨停 ${b.limitUp}、跌停 ${b.limitDown}）"
                }
            }
        }
        return out
    }

    /**
     * 取一路数据，带**硬截止**与**可放弃**语义。
     *
     * 为什么不用 `async { } + awaitAll`：`HttpURLConnection` 的阻塞读不响应协程取消，
     * 结构化并发下父作用域必须等子协程真正跑完，于是「点了取消」要等对方超时才收尾
     * （实测 12s 级的读超时会让 UI 卡住近 1s 以上）。这里把每一路都挂到**根 job** 下的
     * 独立子 job，然后用 10ms 粒度的轮询等待：要么拿到结果，要么到点返回 null，
     * 要么发现上游已取消就立刻抛出去（那一路自己会被 cancel，阻塞中的 socket 由
     * NetPrefs 的超时兜底，不再拖住 UI）。
     */
    private suspend fun <T> leg(timeoutMs: Long, block: suspend () -> T): T? {
        val rootJob = scope.coroutineContext[Job] ?: Job()
        val slot = Job(rootJob)
        val deferred = scope.async(Pools.net + slot) { block() }
        val t0 = System.nanoTime()
        try {
            while (true) {
                if (deferred.isCompleted) {
                    return runCatching { deferred.await() }.getOrNull()
                }
                if ((System.nanoTime() - t0) / 1_000_000 >= timeoutMs) return null
                if (!currentCoroutineContext().isActive) throw CancellationException("已取消")
                kotlinx.coroutines.delay(10)
            }
        } finally {
            // 无论成功、超时还是取消，都要把这条通道的 job 收掉：`Job(parent)` 自己是不会
            // 自动完成的，留着就是"活跃子 job"（探针里表现为 cancel 后归零失败）。
            slot.cancel()
        }
    }

    /**
     * 一只标的的全部数据。所有请求并发，单路失败只记 note —— 契约里分析师不许自己联网，
     * 所以「拿不到」必须在这里就变成 note + 空字段，让分析师按中性处理。
     */
    private suspend fun prepareContext(
        secid: String,
        name: String,
        env: MarketEnvironment,
        options: AnalysisOptions,
        notes: MutableList<String>,
        /** 量化批量档带的筛选背景（分数/策略/名次/快照时间）；普通分析为 null。 */
        hit: com.ceres.ui.analysis.QuantHit? = null,
    ): Pair<String, AnalysisContext> {
        // 单路硬截止：个股 QUICK 冷启动预算 3s，最慢那一路决定整体 —— 所以行情给 2.5s，其余 2s。
        // 用 quotesWithValuation 而不是 quotes：分析师要算 PE 分档（`AnalystsFundamental.kt:61` 的
        // 15/30/60/100 倍档），而 `quotes()` 的热路径不补估值（tdx 的静态 PE 被置 0）。

        val quote = leg(2_500) {
            (repo.quotesWithValuation(listOf(secid)) as? com.ceres.data.Result.Ok)
                ?.value?.firstOrNull()
        }
        val bars = leg(2_000) { repo.bars(secid, 101, 120).getOrNull().orEmpty() } ?: emptyList()
        val capital = if (options.withCapital) leg(2_000) { repo.capital(secid).getOrNull() } else null
        val fund = if (options.withFundamental) leg(2_000) { repo.financials(secid).getOrNull() } else null
        val news = if (options.withNews) leg(2_000) { repo.news(secid, 8).getOrNull().orEmpty() } ?: emptyList() else emptyList()
        // 资金面要盘口就只取五档，不要 `detail()` —— 后者会把行情/分时/K线/资讯再取一遍，
        // 纯属重复请求（实测让热态多花 1.3s）。
        val book = if (options.withCapital) leg(1_500) { repo.book(secid).getOrNull() } else null

        // 港美期货的「资金流」是**该市场没有这项**（`capital()` 恒 Err，一次网络都不打），
        // 不是「取不到或超时」——2026-11-28 港美期货专项 T1：旧文案把能力差异
        // 报成了网络故障，报告读者会以为"重跑一次就有了"。
        val noCapitalMarket = com.ceres.ui.component.marketTag(secid).let { it == "港" || it == "美" || it == "期" }
        if (quote == null) notes += "$secid：行情取不到或超时（2.5s），结论会明显偏中性"
        if (bars.size < 20) notes += "$secid：日线只有 ${bars.size} 根（<20），技术面证据不足"
        if (options.withCapital && capital == null) {
            notes += if (noCapitalMarket) {
                "$secid：该市场没有资金流分档（不是取数失败，这一维按中性处理）"
            } else {
                "$secid：资金流取不到或超时（capital）"
            }
        }
        if (options.withFundamental && fund == null) notes += "$secid：财报取不到或超时（financials）"
        if (options.withNews && news.isEmpty()) notes += "$secid：资讯取不到或超时（news）"

        val realName = quote?.name?.takeIf { it.isNotBlank() } ?: name
        // T-024：量化档才出「样本口径」（其余档的 `hit` 是 null，不占这一行）。
        // 用**已经取到的这份日线**回放，不额外打网络请求；回放截止到筛选快照那一天，
        // 快照之后的行情一根都不进样本（`QuantSampleStat.note` 内部走 `StatCheck.asOf`）。
        if (hit != null) {
            QuantSampleStat.note(bars, hit.snapshotAt, realName)?.let { notes += it }
        }
        return realName to AnalysisContext(
            secid = secid,
            name = realName,
            quote = quote,
            detail = book?.let { b ->
                StockDetail(quote = quote ?: Quote(secid = secid, code = secid.substringAfter('.'), name = realName, price = 0.0, prevClose = 0.0), book = b)
            },
            bars = bars,
            capital = capital,
            financials = fund,
            news = news,
            environment = env,
            options = options,
            quantHit = hit,
        )
    }

    // ---------------------------------------------------------------- 分析师

    /**
     * 五路分析师并行（`Dispatchers.Default`，纯 CPU）。每路 2s 兜底：规则引擎正常只要几毫秒，
     * 超时说明数据里有异常大数组，宁可让这一维按中性处理也别把整个分析拖死。
     *
     * 关掉的维度**不调用**（选项就是选项），但会在 notes 写「已跳过 X」。
     */
    private suspend fun runAnalysts(
        ctx: AnalysisContext,
        index: Int,
        total: Int,
        progress: Progress,
        notes: MutableList<String>,
    ): List<AnalystReport> {
        val o = ctx.options
        // 哪个维度出场由选项决定；关掉的维度不调用（也不占并发），但要在 notes 里说明。
        val fns = LinkedHashMap<AnalystRole, AnalystFn>()
        if (o.withTechnical) fns[AnalystRole.TECHNICAL] = ::technicalReport
        if (o.withCapital) fns[AnalystRole.CAPITAL] = ::capitalReport
        if (o.withSentiment) fns[AnalystRole.SENTIMENT] = ::sentimentReport
        if (o.withFundamental) fns[AnalystRole.FUNDAMENTAL] = ::fundamentalReport
        if (o.withNews) fns[AnalystRole.NEWS] = ::newsReport

        val skipped = AnalystRole.entries.filter { it !in fns.keys }.map { it.label }
        if (skipped.isNotEmpty()) notes += "${ctx.name}：已跳过 ${skipped.joinToString("、")}（选项关闭）"

        val reports = coroutineScope {
            fns.entries.toList().chunked(analystParallelism).flatMap { chunk ->
                chunk.map { (role, fn) ->
                    val label = role.label
                    async(Dispatchers.Default) {
                        val t0 = System.nanoTime()
                        val r = runCatching { withTimeout(2_000) { fn(ctx) } }
                        val ms = (System.nanoTime() - t0) / 1_000_000
                        val rep = r.getOrNull()
                        if (rep == null) {
                            notes += "${ctx.name}：$label 分析师失败或超时（${ms}ms），本维度按中性处理"
                            null
                        } else {
                            progress.note(
                                "${if (total > 1) "第 ${index + 1}/$total 只 ${ctx.name} · " else ""}$label 分析师出场：" +
                                    "${rep.evidences.size} 条证据，打分 ${rep.score}（${rep.stance.label}，${ms}ms）"
                            )
                            rep
                        }
                    }
                }.awaitAll()
            }
        }.filterNotNull()

        // 缺数据就少说话：拿不到数据的维度把权重打到 0.35，而不是和齐备的维度平起平坐。
        return reports.map { r ->
            val missing = when (r.role) {
                AnalystRole.TECHNICAL -> ctx.bars.size < 20
                AnalystRole.CAPITAL -> ctx.capital == null
                AnalystRole.SENTIMENT -> ctx.environment.total <= 0
                AnalystRole.FUNDAMENTAL -> ctx.financials?.rows?.isEmpty() != false
                AnalystRole.NEWS -> ctx.news.isEmpty()
            }
            if (missing) r.copy(weight = r.weight * 0.35) else r
        }.sortedByDescending { it.weight }
    }

    // ---------------------------------------------------------------- 汇总

    private data class TargetResult(
        val name: String,
        val secid: String,
        val analysts: List<AnalystReport>,
        val plan: ResearchPlan,
        val trade: TradeProposal,
        val risk: RiskView,
        val decision: PortfolioDecision,
    ) {
        val avgScore: Double
            get() {
                val w = analysts.sumOf { it.weight }
                return if (w <= 0) 0.0 else analysts.sumOf { it.score * it.weight } / w
            }
    }

    /** 进度上报器：保证 fraction 单调递增（UI 进度条不许回退）。 */
    private class Progress(private val out: Channel<AnalysisProgress>) {
        private var last = 0f

        suspend fun stage(fraction: Float, label: String, detail: String = "") {
            last = maxOf(last, fraction)
            out.send(AnalysisProgress.Stage(label, last, detail))
        }

        suspend fun note(text: String) = out.send(AnalysisProgress.Note(text))

        suspend fun failed(message: String) = out.send(AnalysisProgress.Failed(message))
    }

    private fun whoLine(name: String, total: Int, index: Int, what: String): String =
        if (total > 1) "第 ${index + 1}/$total 只 ${name} · 分析师团队$what" else "分析师团队$what"

    private fun environmentLine(env: MarketEnvironment): String = if (env.total <= 0) {
        env.note.ifBlank { "市场环境缺数据" }
    } else {
        "市场 ${env.label}：涨 ${env.breadthUp} / 跌 ${env.breadthDown}，成交 ${(env.amountYuan / 1e8).roundToInt()} 亿"
    }

    companion object {
        /** 大盘环境固定看这三条：上证 / 深成 / 创业板。 */
        val INDEX_SECIDS = listOf("1.000001", "0.399001", "0.399006")

        /** 供探针/设置页显示用：本引擎不持有任何定时器或常驻资源。 */
        const val DESCRIPTION = "分析师并行 → 多空辩论 → 决策链；结果出来即释放全部子任务"
    }
}
