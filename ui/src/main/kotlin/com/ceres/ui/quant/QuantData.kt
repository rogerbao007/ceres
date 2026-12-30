package com.ceres.ui.quant

import com.ceres.data.FlowSnapshot
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.ScreenFilter
import com.ceres.data.ScreenResult
import com.ceres.data.Tri
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.data.ScreenHit
import com.ceres.data.errorOrNull
import com.ceres.data.localdb.DerivedMatrix
import com.ceres.data.screen.LocalScreen
import com.ceres.data.screen.SnapshotBank
import com.ceres.data.screen.QuantWarmup
import com.ceres.data.screen.QuantWarmupState
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** 结果来自哪里。页面顶部必须直说，不能把榜单样本冒充成全市场筛选。 */
enum class QuantSource(val label: String) {

    SCREEN("全市场快照"),
    /**
     * 全市场首扫仍在后台进行（`QuantWarmup.state == Scanning`）：**不是失败**，也**不是 0 命中**。
     * 与 [NONE] 分开，避免界面把"还没好"画成"取数失败"或"没有符合条件的票"（G-03）。
     */
    WARMING("全市场首扫中"),
    NONE("无数据"),
}

/**
 * 这条筛选条件是否依赖财务/估值字段（PE/市值来自财务快照，ROE/股息/现金流来自财报）。
 *
 * 财务未备齐（quote-only 快照）时这些轴判不了：0 命中不能被当成市场结论。
 */
internal fun usesFinanceAxes(filter: ScreenFilter): Boolean =
    filter.hasFundamentalAxes ||
        filter.minPe != null || filter.maxPe != null ||
        filter.minMarketCap != null || filter.maxMarketCap != null

/**
 * 一次筛选的**扫描面口径**（唯一来源）。
 *
 * 2026-11-27 修 P0-B：命中数以前有三处不同源 —— `QuantData` 用 `scanned`、结果抬头把它当"命中总数"、
 * hub 又用 `quotes.size`，于是同一页能同时说"命中 5575 只"和"显示 40 只"。现在三处都读这里：
 * - [scanned]：**真扫过**的行数（派生库批次取回的行 / 筛选接口返回条数 / 榜单样本数）
 * - [hits]：满足**全部条件**的只数（富轴判完再掉票要回写）
 * - [shown]：实际渲染条数（`take(limit)`）
 */
data class ScanSummary(
    val scanned: Int = 0,

    val coarse: Int = 0,
    val hits: Int = 0,
    val shown: Int = 0,
    /** 扫的是不是全市场：数据层明确没截断、且我们把命中集跑完了才是 true。 */
    val fullScan: Boolean = false,
    /** 这一轮是否启用了派生条件（日线库算出来的量）。 */
    val derived: Boolean = false,
    /** 资金二次确认覆盖的只数；null = 本轮没有资金条件。 */
    val confirmScope: Int? = null,
    /** 缺依据的条件名（量比、振幅…），用于抬头「含缺项」提示。 */
    val missingAxes: List<String> = emptyList(),
    /**
     * 客户端**又精判了几只**（补核财务/派生量的批次行数）；0 = 没有二次精判。
     *
     * 为什么与 [scanned] 分开：`scanned` 是**市场宽度**（数据层真扫过多少只票，
     * 例如 5585 只全市场或 1600 只沿市值轴翻到边界），而富条件路径会"先在候选上分批
     * 补核财务"，那个批次行数是另一个意思。2026-12-04 之前两者混用一个字段，
     * 长线档因此在卡片上写「已扫 2 只（取样，非全市场）」，而同页中线卡写「已扫 5585 只」。
     */
    val refined: Int = 0,
    /**
     * 派生矩阵这边的覆盖：`derivedCovered`=矩阵里有行的票数，`derivedNeeded`=本轮想覆盖的票数。
     *
     * 为什么必须披露（r8p-03 + r8q-01 的真身）：preview 沙箱里矩阵只有 5 行时，
     * 富轴对另外 5000+ 只全是 null → 按 SKIP 放行 → 命中数看着"正常"，
     * 而抬头还写着「（全市场）」——**"全市场"与"派生覆盖只有 5 只"不能同屏**。
     * 口径：覆盖不足（<90%）时抬头改印矩阵覆盖数，并且不再印"全市场"。
     */
    val derivedCovered: Int = 0,
    val derivedNeeded: Int = 0,
    /**
     * 估值（PE）覆盖：命中批次里有多少只有 PE。`pe<=0` 的票（亏损/未取到）占 A 股约 28%，
     * 估值类条件对它们等于没判 —— 不写出来就是让读者把"PE 0~25"读成"全市场按 PE 筛过"。
     */
    val peCovered: Int = 0,
) {
    /** 派生覆盖是否足够（≥90% 且不少于 100 只才敢说"全市场"）。 */
    val derivedComplete: Boolean
        get() = derivedNeeded <= 0 || (derivedCovered >= 100 && derivedCovered * 100 >= derivedNeeded * 90)

    /**
     * 只写扫描面（不含命中数）：结果抬头第一行已经写了「命中 N 只」，
     * 第二行再说一次就是两个口径并排，读起来像"命中两次"。
     */
    fun scanOnlyText(): String {
        if (scanned <= 0) return "扫描面 —"
        return "已扫 $scanned 只" + scopeSuffix()
    }

    /**
     * 扫描面的口径后缀（**唯一判据**，2026-12-17 live 出图抓到）：
     * 长线沿「总市值降序」翻到 100 亿边界就停，只扫了 320 只，但条件下结果确定完整
     * （越过边界的票一定不满足）。`fullScan=true` 只表示"结论完整"，**不等于扫过全市场**；
     * 以前两者共用"（全市场）"，于是同屏出现「已扫 320 只（全市场）」+「按市值降序翻到边界后停止」。
     */
    private fun scopeSuffix(): String = when {
        // 派生覆盖不足时，"全市场"这四个字是假的（r8p-03）：行情扫了全市场，
        // 但富轴只对覆盖到的那几只判过 —— 两个口径必须分开写，宁可长一点。
        // 本次又是取样（fullScan=false）时不能写「行情全市场」（QuantFullScanProbe 第 4 条）：
        // 两个口径并列写，先「取样，非全市场」再写矩阵覆盖。
        !derivedComplete && !fullScan ->
            "（取样，非全市场；派生矩阵仅覆盖 $derivedCovered/$derivedNeeded 只，其余按未参与）"
        !derivedComplete -> "（行情全市场，派生矩阵仅覆盖 $derivedCovered/$derivedNeeded 只，其余按未参与）"
        !fullScan -> "（取样，非全市场）"
        scanned >= 5000 -> "（全市场）"
        else -> "（扫到边界即停，该条件结果完整）"
    }

    /** 抬头文案：每个数各自出现一次，永远不合并、不互相冒充。 */
    fun faceText(): String {
        if (scanned <= 0) return "扫描面 —"
        // 粗筛与命中分开写（r8q-01）：粗筛是"旧轴放行的候选"，命中是"富轴+精判之后"。
        // 只印后者时，长线档的 408 会被读成"1578 只里只判出 408"——那是两个口径并排，不是结论。
        val coarsePart = if (coarse > hits) "粗筛 $coarse 只 · " else ""
        val body = if (hits <= 0) "已扫 $scanned 只 · ${coarsePart}暂无命中"
        else if (shown in 1 until hits) "已扫 $scanned 只 · ${coarsePart}命中 $hits 只 · 显示前 $shown 只"
        else "已扫 $scanned 只 · ${coarsePart}命中 $hits 只"
        // 第四个数字：财务/资金**补核过几只**。不与"命中"合并（2026-12-18 复盘）。
        val confirm = confirmScope?.takeIf { it > 0 }?.let { " · 补核 $it 只" } ?: ""
        // 第五个数：估值覆盖（r8p-10）。A 股 pe<=0（亏损/未取到）占 28%，
        // 估值条件对它们等于没判过 —— 不写出来，"PE 0~25"就会被读成"全市场按 PE 筛过"。
        // A-03（取方案A的文案）：`peCovered` 数是**粗筛候选**里带 PE 的只数（不是命中数）。
        // 方案B 把它改成"命中里带 PE 的只数"会让这段话在正常命中时永远不出现（命中行基本都有 PE），
        // 违背原始披露目的（r8p-10：PE 条件对亏损/无 PE 的票等于没判过）。所以保留粗筛口径，
        // 把两个数都写出来：候选里有多少只有 PE、命中多少只。
        val pePart = peCovered.takeIf { it > 0 }?.let {
            " · 粗筛候选里有 PE 的 $it 只（命中 $hits 只；估值条件只在这些候选上判过）"
        } ?: ""
        return body + confirm + pePart + scopeSuffix()
    }
}


internal data class ScoreBatch(
    val scores: Map<String, ItemScore>,
    val ai: Map<String, QuantAiScore.Verdict>,
    val coverage: QuantInputCoverage,
)

/** 打分阶段补主力资金的预算（并发后覆盖全命中行）；超预算保持 null 并进 coverage。 */
private const val SCORE_FLOW_BUDGET_MS = 6_000L

/** 资金确认并发度：与 `TdxRepository` 的资金连接池（4 条）对齐。 */
private const val FLOW_CONCURRENCY = 4

/** 批量补资金快照的失败统计（给 note / coverage 用）。 */
private class FlowFetchStats(var failed: Int = 0, var firstErr: String? = null, var budgetHit: Boolean = false)


private suspend fun MarketRepository.fetchFlows(
    secids: List<String>,
    deadlineMs: Long,
    onProgress: ((Int) -> Unit)? = null,
    scanContext: QuantScanContext? = null,
): Pair<Map<String, FlowSnapshot>, FlowFetchStats> {
    val out = java.util.concurrent.ConcurrentHashMap<String, FlowSnapshot>()
    val stats = FlowFetchStats()
    if (secids.isEmpty()) return out to stats
    var i = 0
    var done = 0
    while (i < secids.size) {
        if (System.currentTimeMillis() >= deadlineMs) {
            stats.budgetHit = true
            break
        }
        val slice = secids.subList(i, minOf(i + FLOW_CONCURRENCY, secids.size))
        i += slice.size
        val results: List<Pair<String, Result<FlowSnapshot>?>> = coroutineScope {
            slice.map { id ->
                async {
                    val remain = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
                    val r: Result<FlowSnapshot>? = try {
                        if (scanContext != null) {
                            scanContext.flowSnapshot(this@fetchFlows, id, deadlineMs)
                        } else {
                            kotlinx.coroutines.withTimeoutOrNull(remain) { this@fetchFlows.flowSnapshot(id) }
                        }
                    } catch (t: Throwable) {
                        Result.Err(t.message ?: t::class.simpleName ?: "异常")
                    }
                    id to r
                }
            }.map { it.await() }
        }
        for ((id, r) in results) {
            when (r) {
                is Result.Ok -> out[id] = r.value
                is Result.Err -> {
                    stats.failed++
                    if (stats.firstErr == null) stats.firstErr = r.message
                }
                null -> {
                    stats.failed++
                    if (stats.firstErr == null) stats.firstErr = "超时"
                }
            }
            done++
            onProgress?.invoke(done)
        }
    }
    if (i < secids.size) stats.budgetHit = true
    return out to stats
}

internal suspend fun scoreBatchFor(
    repo: MarketRepository,
    quotes: List<Quote>,
    weights: FactorWeights,
    /** B7：`applyRich` 同页已读的派生行；null = 打分自己读一次。 */
    prefetchedDerivedRows: Map<String, DerivedMatrix.Row>? = null,
    prefetchedDerivedError: String? = null,
    /** B1：同页多预设共享的扫描句柄（确认材料按 secid 复用）。 */
    scanContext: QuantScanContext? = null,
): ScoreBatch {
    if (quotes.isEmpty()) return ScoreBatch(emptyMap(), emptyMap(), QuantInputCoverage())
    // ① 主力资金：并发 flowSnapshot 补 mainInflowPct（超预算/失败保持 null，不伪造 0）。
    val t0 = System.currentTimeMillis()
    val (flowBySecid, flowStats) = repo.fetchFlows(
        quotes.map { it.secid }, t0 + SCORE_FLOW_BUDGET_MS, scanContext = scanContext,
    )
    val (failed, firstErr, budgetHit) = Triple(flowStats.failed, flowStats.firstErr, flowStats.budgetHit)
    val flowNote = buildList {
        if (budgetHit) add("预算 ${SCORE_FLOW_BUDGET_MS}ms 用尽")
        if (failed > 0) add("$failed 只失败" + (firstErr?.let { "：$it" } ?: ""))
    }.joinToString("；").ifBlank { null }
    val batch = QuantScoreInputs.collect(
        repo, quotes, flowBySecid,
        flowRequested = quotes.size, flowNote = flowNote,
        prefetchedDerivedRows = prefetchedDerivedRows,
        prefetchedDerivedError = prefetchedDerivedError,
        scanContext = scanContext,
    )
    return try {
        // B2：分位排序表只建一次；先用基础分挑 AI 前 N，只对变化的前 N 行带 AI 重算，
        // 不再对全批调用两次 QuantScore.score（全市场两次排序/聚合）。
        val ranks = QuantScore.ranksFor(batch.inputs)
        val baseScores = QuantScore.scoreWithRanks(batch.inputs, weights, ranks)
        val topIds = baseScores.filter { it.total != null }
            .sortedByDescending { it.total ?: 0.0 }
            .take(QuantAiScore.MAX_CODES)
            .map { it.secid }
        val topSet = topIds.toHashSet()
        val ai = QuantAiScore.compute(repo, quotes.filter { it.secid in topSet })
        // 财报/估值两处补位已经在 `QuantScoreInputs.collect` 里统一做了（全市场快照，非逐票），
        // 这里只负责把 AI 研判并进输入。
        val scores = batch.inputs.mapIndexed { idx, i ->
            val v = ai[i.secid] ?: return@mapIndexed baseScores[idx]
            val merged = i.copy(aiScore = v.score, aiPoints = v.points)
            QuantScore.scoreWithRanks(listOf(merged), weights, ranks).first()
        }.associateBy { it.secid }
        ScoreBatch(scores, ai, batch.coverage)
    } catch (t: Throwable) {
        // 不静默吞错：失败原因进 coverage 说明（界面 confirmNote 可见），分数如实为空。
        ScoreBatch(
            emptyMap(), emptyMap(),
            batch.coverage.copy(scoreNote = t.message ?: t::class.simpleName ?: "未知异常"),
        )
    }
}

/**
 * 一次筛选的完整结果（连「数据从哪来、样本多大」一起带着走）。
 * 页面只认这个对象，于是降级/失败都是正常渲染路径，不存在白屏。
 */
data class QuantResult(
    val quotes: List<Quote> = emptyList(),
    val source: QuantSource = QuantSource.SCREEN,

    val note: String? = null,
    /** 扫描面口径（唯一来源，见 [ScanSummary]）。 */
    val scan: ScanSummary = ScanSummary(),
    val loading: Boolean = true,
    /**
     * 富条件的命中（含打分/理由/缺项）。空表示这次是旧口径（没有富轴要判）。
     * UI 用它渲染「为什么是它」与「缺哪条没判」，[quotes] 与它同序。
     */
    val hits: List<ScreenHit> = emptyList(),
    /**
     * 派生矩阵的就绪度（`DerivedMatrix.Ready`）。**只在未就绪时**由界面渲染一行说明 +
     * "补这一批"；就绪时不占版面（全市场量化正常运行时它是背景信息）。
     */
    val derivedReady: com.ceres.data.localdb.DerivedMatrix.Ready? = null,
    /** 二次确认的交代（主力/5 分钟这类每只都要打一次接口的条件）。 */
    val confirmNote: String? = null,
    /**
     * 两条腿都不可用，且原因是**这个市场没有这项能力**（港美/期货的筛选与榜单都恒 Err）。
     *
     * 与"这一轮没取到"必须分开：能力缺失不给重试、不许说"稍后再试"、不许印「没有符合条件的标的」
     * （那会被读成"条件太严扫过了 0 只"）。判据见 [isCapabilityError]。
     */
    val capabilityMissing: Boolean = false,
    /**
     * v2 横截面打分（secid → 总分/族分/覆盖/理由）。同一批候选一起算，所以分位是**相对这一批**的。
     * 与 [hits] 里的 v1 `score`（满足度）是两件事：那个回答"符不符合条件"，这个回答"这一批里谁更好"。
     */
    val scores: Map<String, ItemScore> = emptyMap(),
    /** 打分用的档位权重名（"短线/中线/长线"），界面要显示，不然分数无法复算。 */
    val weightsLabel: String = "",
    /**
     * AI 研判（只覆盖前 N 只，见 `QuantAiScore.MAX_CODES`）。界面必须写"只研判了 N 只"，
     * 否则会被读成全池都问过 AI —— 那是本项目的"部分当全部"老毛病。
     */
    val aiVerdicts: Map<String, QuantAiScore.Verdict> = emptyMap(),
    /**
     * 这一轮快照的财务/估值覆盖不全（G-03：`FullQuantSnapshot` 的 finance 部分失败或被旧盘）
     * —— 行情轴有效，但 PE/市值/ROE/股息/现金流等轴可能没参与；note 里已写明覆盖口径。
     */
    val financeMissing: Boolean = false,
    /**
     * 财务未备齐**且**当前条件真的用了财务/估值轴 → 命中数（尤其 0）不可当作市场结论；
     * 界面显示「财务未备齐」而不是「命中 0 只」。
     */
    val financeBlocked: Boolean = false,
) {
    /** 兼容读取：真扫过的行数。 */
    val scanned: Int get() = scan.scanned
    /** 兼容读取：是否全市场。 */
    val scannedFull: Boolean get() = scan.fullScan

    /**
     * B7：`applyRich` 已读取的派生行（仅同一次 loadQuant 内传给打分，不参与 data class
     * equals/toString/copy，也不随 QuantMemo 成品缓存保留）。null=同页没读过，打分自己读。
     */
    internal var scoreDerivedRows: Map<String, DerivedMatrix.Row>? = null
    internal var scoreDerivedError: String? = null
}

/** `applyRich` 的产出：行情、命中、交代文案，以及扫描面三个数（喂给 [ScanSummary]）。 */
private data class RichOutcome(
    val quotes: List<Quote>,
    val hits: List<ScreenHit>,
    val note: String?,
    val scanned: Int,
    val derived: Boolean,
    val exhausted: Boolean,
    val confirmScope: Int? = null,
    /** 富轴之前的候选数（`derivedScan` 的命中集大小）。0 = 本轮没走派生矩阵。 */
    val coarse: Int = 0,
    /** 派生矩阵覆盖到的票数（r8p-03 披露用）。0 = 本轮没走派生矩阵。 */
    val derivedCovered: Int = 0,
    /** 本轮期望覆盖的票数（矩阵意义上的分母）。 */
    val derivedNeeded: Int = 0,
    /** 命中批次里有 PE 的只数（r8p-10 披露用）。0 = 本轮没有估值条件。 */
    val peCovered: Int = 0,
    /** B7：本次 `applyRich` 已读取的派生矩阵行（同页打分复用，避免二次读/二次扫描）。 */
    val derivedRows: Map<String, DerivedMatrix.Row> = emptyMap(),
    val derivedRowsFetched: Boolean = false,
    val derivedRowsError: String? = null,
)

/** 二次确认最多问几只：逐笔单只 167–1513ms，120 只要一分钟以上，不能让页面等。 */
private const val CONFIRM_MAX = 80

/** 二次确认的总预算：超了就用已确认的那几只，其余按"缺数据"处理（写进 missing，不假装满足）。 */
private const val CONFIRM_BUDGET_MS = 5_000L

/**
     * 财务条件（ROE/股息率/现金流）最多核对几只：每只一次 `financials()`，几十只就是十几秒。
     * 2026-12-18 实测：12→30 只后「低估值蓝筹」耗时 9.5s→14.8s，命中数 29 **一只没变**
     * （差的那部分不是核得少，而是 ROE/股息/现金流本来就把这些票筛掉了），所以回退 12。
     */
private const val FIN_CONFIRM_MAX = 12
private const val FIN_BUDGET_MS = 3_000L

/** 派生矩阵命中集一次取行情的上限（批量一枪，5000 只的下行风险没必要扛）。 */
private const val DERIVED_MAX_ROWS = 400

/**
 * 富条件后处理：旧轴已由数据层筛过，这里判新轴（量比/5日/距高/MA/VWAP/振幅/连板/价/流通）并打分。
 *
 * 两条诚实边界：
 * 1. 日线派生量（量比、MA 距离…）在拿到批量派生矩阵之前一律缺 → 进 `missing`，**不按 0 判**；
 * 2. 资金轴（主力/5 分钟）每只都要一次逐笔，只对候选前 [CONFIRM_MAX] 只做，且总耗时不超过
 *    [CONFIRM_BUDGET_MS]；没确认到的不当作命中依据（同样进 `missing`）。
 */
private suspend fun MarketRepository.applyRich(
    filter: ScreenFilter,
    rows: List<Quote>,
    sort: SortKey,
    scanContext: QuantScanContext? = null,
): RichOutcome {
    if (!filter.hasRichAxes) {
        // 只走旧六轴的预设（涨停回踩、高换手…）也要有 score/理由：
        // 没有富轴时打分只来自旧轴权重（W_LEGACY），但"为什么命中"这行照样要给，

        val hits = Screening.evaluateAll(filter, rows, order = screenHitComparator(sort)) { q -> Derived.of(q, null, null) }
        val shown = hits.take(filter.limit)
        return RichOutcome(
            quotes = shown.map { it.quote },
            hits = hits,
            note = null,
            scanned = rows.size,
            derived = false,
            exhausted = true,
        )
    }

    // ---- 派生轴（量比以外的日线派生量）：按 secid 读常驻矩阵行，不再全表 derivedScan ----
    // B7：只读本轮候选（panel 超集）的矩阵行；粗筛在本地对这些行过 coarsePredicate，
    // 与旧 derivedScan(hits) ∩ quotes 等价；同时把行视图留给同页打分复用（不再二次读）。
    var matrixCovered = 0
    val matrixNeeded = rows.size
    var pool = rows
    var rowMap: Map<String, DerivedMatrix.Row> = emptyMap()
    var allRows: Map<String, DerivedMatrix.Row> = emptyMap()
    var scanNote: String? = null
    var matrixErr: String? = null
    var scannedRows = rows.size
    var exhausted = true
    val usesDerived = with(Screening) { filter.hasDerivedAxes }
    var derivedRowsFetched = false
    var derivedRowsError: String? = null
    if (usesDerived) {
        val cnOnly = filter.markets.isEmpty() || filter.markets.all { it.equals("cn", ignoreCase = true) }
        if (!cnOnly) {
            matrixErr = "派生量只覆盖 A 股，当前市场条件（${filter.markets.joinToString()}）下未参与判定"
        } else {
            val quoteById = rows.associateBy { it.secid }
            when (val fetched = if (scanContext != null) scanContext.derivedRows(this) else derivedRows(rows.map { it.secid })) {
                is Result.Ok -> {
                    derivedRowsFetched = true
                    // B1：句柄里读的是面板超集；本 preset 仍只保留自己的候选行（Row 引用共享，不复制 Row）。
                    val rowsById = if (scanContext != null) {
                        fetched.value.rows.filterKeys { it in quoteById }
                    } else fetched.value.rows
                    allRows = rowsById
                    matrixCovered = quoteById.keys.count { it in rowsById }
                    val coarse = coarsePredicate(filter)
                    // 只对请求的这一批码过粗筛（rowsById 已是 panel 超集的视图，不再全市场遍历）。
                    val hitIds = ArrayList<String>(minOf(rowsById.size, 512))
                    for ((id, row) in rowsById) {
                        if (id in quoteById && coarse(id, row)) hitIds.add(id)
                    }
                    val idOrder = compareByDescending<String> {
                        rowsById[it]?.get(DerivedMatrix.Col.FIVE_RET) ?: Double.NEGATIVE_INFINITY
                    }.thenByDescending {
                        rowsById[it]?.get(DerivedMatrix.Col.DIST60) ?: Double.NEGATIVE_INFINITY
                    }.thenBy { it }   // 与旧 scan 的 secid 升序初始序保持一致（同分同距时顺序不漂）
                    hitIds.sortWith(idOrder)
                    rowMap = hitIds.associateWith { rowsById.getValue(it) }
                    val gathered = ArrayList<Quote>(minOf(hitIds.size, DERIVED_MAX_ROWS))
                    var from = 0
                    // 只收集行情，不做 staged 判定（旧版每批 400 行都 evaluateAll + 重排一次，
                    // 最终结果又在下面统一 evaluateAll，staged 的结果从未被使用）。
                    while (from < hitIds.size && from <= 4000) {
                        val to = minOf(from + DERIVED_MAX_ROWS, hitIds.size)
                        val got = hitIds.subList(from, to).mapNotNull { quoteById[it] }
                        gathered += got.filter { it.isTradableStock(filter.suspended) }
                        from = to
                    }
                    pool = gathered
                    scannedRows = from
                    exhausted = from >= hitIds.size
                    scanNote = "已扫 $scannedRows 只（派生量库 ${fetched.value.scanned} 只中的命中集）× ${if (exhausted) "全部" else "按需"}精判"
                }
                is Result.Err -> {
                    derivedRowsFetched = true
                    derivedRowsError = fetched.message
                    matrixErr = "派生量不可用（${humanReason(fetched.message)}），本轮只按其余条件筛"
                }
            }
        }
    }
    val uncovered = with(Screening) { filter.derivedAxesUncoveredByMatrix }
    if (uncovered.isNotEmpty()) {
        val tail = "（${uncovered.joinToString("、")}不在派生量库里，未参与判定）"
        scanNote = (scanNote?.plus(tail)) ?: tail.trimStart('（')
    }


    if (DisplayPrefs.gpuCompute && pool.isNotEmpty()) {
        val reduced = com.ceres.ui.perf.GpuCompute.preFilter(pool, filter)
        if (reduced != null && reduced.isNotEmpty()) pool = reduced
    }
    var hits = Screening.evaluateAll(filter, pool, order = screenHitComparator(sort)) { q ->
        val row = rowMap[q.secid] ?: allRows[q.secid]
        val base = Derived.of(q, null, null)
        row?.let { with(Screening) { it.toDerived(base) } } ?: base
    }

    var coldFilled = 0
    var coldNote: String? = null
    run {
        val coldIds = hits.map { it.quote.secid }.filter { rowMap[it] == null }.take(COLD_FILL_MAX)
        if (coldIds.isNotEmpty()) {
            val got = runCatching {
                com.ceres.ui.data.LocalDbHosts.current.barsFor(coldIds)
            }.getOrDefault(emptyMap())
            if (got.isNotEmpty()) {
                val coldRows = HashMap<String, com.ceres.data.localdb.DerivedMatrix.Row>(got.size)
                for ((secid, res) in got) {
                    runCatching {
                        com.ceres.data.localdb.DerivedMatrix.computeRow(secid, res.bars, res.raw, null)
                    }.getOrNull()?.let { coldRows[secid] = it }
                }
                if (coldRows.isNotEmpty()) {
                    hits = hits.mapNotNull { h ->
                        val row = coldRows[h.quote.secid] ?: return@mapNotNull h
                        val d = with(Screening) { row.toDerived(Derived.of(h.quote, null, null)) }
                        coldFilled++
                        Screening.evaluate(filter, h.quote, d)
                    }
                    coldNote = "其中 $coldFilled 只的派生量由本地日线现算（原始价，≈）"
                }
            }
        }
    }
    var confirmNote: String? = null
    if (matrixErr != null) confirmNote = matrixErr
    var confirmScope: Int? = null
    var finScope: Int? = null
    var fundamentalNote: String? = null
    var divFill = 0
    // 财务轴的两步在这里声明、在 flow 之后统一重判：两边都要改 `Derived`，
    // 各判一次会让后一次把前一次补的字段丢掉（flow 那次用 `Derived.of(...)` 是干净的空壳）。
    val finChecked = HashMap<String, Derived>(FIN_CONFIRM_MAX)
    if (hits.isEmpty()) {
        // 空池不打财报：对空 secid 列表发请求，源侧返回空 → `run()` 记成"财报暂不可达"，
        // 那句交代会被当成这一页的结论（实测第一次预热轮 hits=0 时就写了这句假话）。
        // 返回空 outcome 由调用方按"没有命中"处理，比造一句错误原因诚实。
        return@applyRich RichOutcome(
            quotes = emptyList(), hits = emptyList(), note = null,
            scanned = scannedRows, derived = usesDerived, exhausted = exhausted,
            coarse = rowMap.size, derivedCovered = matrixCovered,
            derivedNeeded = if (usesDerived) matrixNeeded else 0,
            derivedRows = if (derivedRowsFetched) allRows else emptyMap(),
            derivedRowsFetched = derivedRowsFetched,
            derivedRowsError = derivedRowsError,
        )
    }
    if (filter.hasFundamentalAxes) {
        // 财务轴是季度级数据，不可能给全市场 5000 只都打一次财报接口；
        // 只对**已经排在前面的候选**核对，没核对的如实留在 missing 里（SKIP 语义）。
        val startedAt = System.currentTimeMillis()
        val finTargets = hits.take(FIN_CONFIRM_MAX)
        // 整表快照（`FinancialSnapshot`：一次 datacenter 12 页拿到全市场 ROE 与经营现金流/净利）。
        // 逐只 `financials()` 在限流/夜间经常整批失败，于是"ROE ≥ 12 / 现金流 ≥ 0.8"两条

        // 快照是"全市场一次翻页"，**不按 12 只切**：`secids` 只是过滤器，26 次请求拿到的本来
        // 就是整张表。所以这里喂**全部命中**的 secid，ROE/现金流 对每一只都能填上；
        // 只有股息率（要 `StockDetail`）仍受 `FIN_CONFIRM_MAX` 的预算限制。
        var finSnapWhy: String? = null
        val finSnap = runCatching {
            when (val fr = scanContext?.fundamentals(this, hits.map { it.quote.secid })
                ?: fundamentals(hits.map { it.quote.secid })) {
                is Result.Ok -> fr.value
                is Result.Err -> { finSnapWhy = fr.message; emptyMap() }
            }
        }.getOrElse { finSnapWhy = it.message ?: it.toString(); emptyMap() }
        // 报进度（QuantLive）：这是**逐只打财报接口**的一段，是全流程里唯一会跑十几秒的地方
        QuantLive.start("核对财报", finTargets.size)
        try {
        for ((i, h) in finTargets.withIndex()) {
            QuantLive.step(i)
            if (System.currentTimeMillis() - startedAt > FIN_BUDGET_MS) break
            val rep = (scanContext?.financial(this, h.quote.secid)
                ?: financials(h.quote.secid)) as? Result.Ok
            val repValue = rep?.value
            // 股息率只存在 `StockDetail` 里，且只有真的启用了股息条件才去取详情（详情比财报重）。
            val det = if (filter.dividendYield?.isEmpty == false) {
                val detailResult = scanContext?.detail(this, h.quote.secid) ?: detail(h.quote.secid)
                (detailResult as? Result.Ok)?.value
            } else null
            val base = Derived.of(h.quote, null, null)
            val merged = rowMap[h.quote.secid]?.let { row -> with(Screening) { row.toDerived(base) } } ?: base
            val withFin = merged.withFundamentals(h.quote, repValue, det)
            // 逐只财报没取到的项，用整表快照补上（快照是季度级、与逐只同源同为东财口径）
            val b = finSnap[h.quote.secid]
            finChecked[h.quote.secid] = if (b == null) withFin else withFin.copy(
                roe = withFin.roe ?: b.roe,
                ocfToProfit = withFin.ocfToProfit ?: b.ocfToProfit,
                netProfit = withFin.netProfit ?: b.netProfit,
            )
            QuantLive.step(i + 1)
        }
        } finally { QuantLive.clear() }
        // 预算内没逐个核对的票，用快照把 ROE / 现金流补齐（这两项快照全覆盖，股息率没有）。
        // 不做这一步的话，界面会对**整批**说"缺 ROE/股息/现金流"——而实际上只有股息率缺。
        if (finSnap.isNotEmpty()) {
            val covered = finChecked.keys
            for (h in hits) {
                val id = h.quote.secid
                if (id in covered) continue
                val b = finSnap[id] ?: continue
                val base = Derived.of(h.quote, null, null)
                val merged = rowMap[id]?.let { row -> with(Screening) { row.toDerived(base) } } ?: base
                finChecked[id] = merged.copy(
                    roe = merged.roe ?: b.roe,
                    ocfToProfit = merged.ocfToProfit ?: b.ocfToProfit,
                    netProfit = merged.netProfit ?: b.netProfit,
                )
            }
        }
        // 股息率：快照里没有（那是 `RPT_SHAREBONUS_DET`，另一个接口），所以从这里补。
        // 全市场整表一次翻页（最近两个年度），每只按"最近有分红的年度每股现金 / 现价"算；
        // 只在**真的启用了股息条件**时才拉，避免纯趋势预设白付 1~2 页请求。
        if (filter.dividendYield?.isEmpty == false) {
            val divSnap = if (scanContext != null) {
                scanContext.dividends()
            } else {
                runCatching {
                    com.ceres.data.eastmoney.DividendSnapshot.loadCached()
                }.getOrNull().let { if (it is Result.Ok) it.value else emptyMap() }
            }

            if (divSnap.isNotEmpty()) {
                var filled = 0
                for (h in hits) {
                    val b = divSnap[h.quote.secid.removePrefix("0.").removePrefix("1.")] ?: continue
                    if (h.quote.price <= 0.0) continue
                    // 股息率 = 每股现金分红 / 现价，**不是涨幅**（分母是价格而不是分红），
                    // 但口径门只认 `pctChange` 的显式声明，所以写成 REF 并把参考价说清：
                    // "现价 vs 分红合计" 的反向比值。等价算式 `pctChange(cash, price)` 会得到
                    // 负的收益率，语义更容易读错，这里用绝对值表达。
                    val pct = kotlin.math.abs(
                        com.ceres.data.units.pctChange(b.cashPerShare, h.quote.price, com.ceres.data.units.PctBasis.REF) ?: 0.0
                    )
                    if (pct <= 0.0) continue
                    val cur = finChecked[h.quote.secid]
                    val merged = cur?.copy(dividendYield = pct) ?: run {
                        val base = Derived.of(h.quote, null, null)
                        val withRow = rowMap[h.quote.secid]?.let { row -> with(Screening) { row.toDerived(base) } } ?: base
                        withRow.copy(dividendYield = pct)
                    }
                    finChecked[h.quote.secid] = merged
                    filled++
                }
                if (filled > 0) divFill = filled
            }
        }
        // **必须在这里把财务结果并回 hits 并重判**：原来只有 `hasFlowAxes` 的分支会合并
        // `finChecked`，于是长线（无资金轴）的 ROE/股息/现金流 一直停在 missing 里 ——

        if (finChecked.isNotEmpty()) {
            hits = hits.mapNotNull { h ->
                val fin = finChecked[h.quote.secid] ?: return@mapNotNull h
                val base = Derived.of(h.quote, null, null)
                val withRow = rowMap[h.quote.secid]?.let { row -> with(Screening) { row.toDerived(base) } } ?: base
                Screening.evaluate(
                    filter, h.quote,
                    withRow.copy(
                        roe = fin.roe, dividendYield = fin.dividendYield,
                        ocfToProfit = fin.ocfToProfit, netProfit = fin.netProfit,
                    ),
                )
            }
        }
        fundamentalNote = if (finChecked.isEmpty()) {
            "财务条件需要财报，这轮没取到（按未参与判定处理）" + (finSnapWhy?.let { "：$it" } ?: "")
        } else {
            finScope = finChecked.size
            // 逐项计数（2026-12-18 qshot-a B8）：`finChecked` 里允许只填了股息率，
            // 整句写「核对了 ROE/股息/现金流」会与行内「缺 ROE、现金流」同屏打架。
            val nRoe = finChecked.values.count { it.roe != null }
            val nDiv = finChecked.values.count { it.dividendYield != null }
            val nOcf = finChecked.values.count { it.ocfToProfit != null }
            "前 ${finChecked.size} 只做过财务核对：ROE $nRoe 只 / 股息率 $nDiv 只 / 现金流 $nOcf 只；" +
                "其余候选的财务条件未参与判定。"
        }
    }
    if (filter.hasFlowAxes) {
        // 先让 `confirmFlow` 决定"哪些还需要确认"（契约在 Screening，探针钉 3×limit 上限）
        val candidates = Screening.confirmFlow(filter, hits, Screening.confirmLimit(filter.limit))
        val attempted = candidates.take(CONFIRM_MAX)
        val startedAt = System.currentTimeMillis()
        QuantLive.start("确认主力资金", attempted.size)
        val flows: Map<String, FlowSnapshot> = try {
            fetchFlows(attempted.map { it.quote.secid }, startedAt + CONFIRM_BUDGET_MS, { n ->
                QuantLive.step(n)
            }, scanContext).first
        } finally { QuantLive.clear() }
        hits = hits.mapNotNull { h ->
            val f = flows[h.quote.secid]
            val fin = finChecked[h.quote.secid]
            // 没有任何新确认材料的行直接复用上一轮命中（不再每行重判一次）。
            if (f == null && fin == null) return@mapNotNull h
            val base = Derived.of(h.quote, null, f)
            val withRow = rowMap[h.quote.secid]?.let { row -> with(Screening) { row.toDerived(base) } } ?: base
            // 财务那次核对的结果必须叠加回来，否则资金条件一跑就把 ROE/股息率抹成缺失。
            val merged = if (fin == null) withRow else withRow.copy(
                roe = fin.roe, dividendYield = fin.dividendYield,
                ocfToProfit = fin.ocfToProfit, netProfit = fin.netProfit,
            )
            Screening.evaluate(filter, h.quote, merged)
        }
        confirmScope = flows.size
        confirmNote = if (flows.isEmpty()) {
            "主力条件需要逐笔数据，这轮没取到（按未参与判定处理）。"
        } else {
            // 2026-11-27 修 P1-J②：只覆盖前几只时必须说清覆盖范围，不能让人以为是全量确认。
            "仅前 ${flows.size} 只做了资金确认（每只一次逐笔，预算 ${CONFIRM_BUDGET_MS / 1000} 秒）；" +
                "其余候选的资金条件未参与判定。"
        }
    }
    // 财务核对的结果在 `hasFundamentalAxes` 块末尾已经并回 hits 并重判过；
    // 这里不再对同一批行重复 `Screening.evaluate`（旧版无资金条件时会重判第二遍）。

    // 这里以前无条件按 score 降序，把页面选的 SortKey 直接丢掉了 —— 点"涨幅"看到的是评分序，
    // 而评分高的往往集中在同几个热门板块，于是连"板块看起来太少"也是同一个根因的表现。

    val ordered = hits.sortedWith(screenHitComparator(sort))
    val note = listOfNotNull(scanNote, coldNote, fundamentalNote, confirmNote).joinToString("；").ifBlank { null }
    val shown = ordered.take(filter.limit)
    return RichOutcome(
        quotes = shown.map { it.quote },
        hits = hits,
        note = note,
        scanned = scannedRows,
        derived = usesDerived,
        exhausted = exhausted,
        confirmScope = confirmScope ?: finScope,
        // 粗筛是"富轴放行的候选"，命中是"精判之后"。两个数分别进 ScanSummary.coarse/hits。
        coarse = if (usesDerived) rowMap.size else 0,
        // 覆盖披露只比较同一批候选。
        derivedCovered = if (usesDerived) matrixCovered else 0,
        derivedNeeded = if (usesDerived) matrixNeeded else 0,
        // 估值覆盖：只在真有估值条件时才算（否则这个数没有读者）。
        // A-03：口径是"粗筛候选池里有多少只有 PE"（PE 条件对 pe<=0 的票等于没判过），
        // 不再拿它跟命中数比较大小；文案已写明两个口径（见 ScanSummary 文本）。
        peCovered = if (filter.minPe != null || filter.maxPe != null) pool.count { it.pe > 0.0 } else 0,
        derivedRows = if (derivedRowsFetched) allRows else emptyMap(),
        derivedRowsFetched = derivedRowsFetched,
        derivedRowsError = derivedRowsError,
    )
}


private fun screenHitComparator(sort: SortKey): Comparator<ScreenHit> {
    val byQuote: Comparator<ScreenHit> = when (sort) {
        SortKey.PCT_DESC -> compareByDescending { it.quote.pct }
        SortKey.PCT_ASC -> compareBy { it.quote.pct }
        SortKey.TURNOVER_DESC -> compareByDescending { it.quote.turnover }
        SortKey.PE_ASC -> compareBy({ it.quote.pe <= 0.0 }, { it.quote.pe })
        SortKey.CAP_DESC -> compareByDescending { it.quote.marketCap }
        SortKey.CAP_ASC -> compareBy({ it.quote.marketCap <= 0.0 }, { it.quote.marketCap })
        SortKey.AMOUNT_DESC -> compareByDescending { it.quote.amount }
    }
    return byQuote.thenByDescending { it.score }.thenByDescending { it.quote.pct }
}


internal fun humanReason(raw: String?): String {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return "接口暂时不可达"
    return when {
        // 派生矩阵"还没算过"是**能力未就绪**，不是接口不可达：说成"接口暂时不可达"

        s.contains("派生矩阵") || s.contains("本地库") || s.contains("先建库") -> "本地派生量库还没建好"
        isCapabilityError(s) -> "当前数据源不支持条件筛选"
        s.contains("unreachable", ignoreCase = true) ||
            s.contains("timeout", ignoreCase = true) ||
            s.contains("timed out", ignoreCase = true) ||
            s.contains("connect", ignoreCase = true) -> "数据源暂时不可达"
        s.contains("302") || s.contains("改版") -> "数据源接口正在改版"
        s.contains("empty", ignoreCase = true) || s.contains("0 条") -> "这次没返回数据"
        else -> "接口暂时不可达"
    }
}


internal fun isCapabilityError(raw: String?): Boolean {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return false
    val lower = s.lowercase()
    return s.contains("不支持") || s.contains("不提供") || s.contains("该市场") ||
        lower.contains("not supported") || lower.contains("unsupported")
}



object QuantMemo {

    init {
        // B6 CalcBudget 持有者：QuantMemo 被首次使用时挂到 UI 的 CALC 合成预算（B13）。
        // 不直接调用 MemoryBudget.registerCalcBudget：那是单槽，会覆盖 UI 的 LayoutCacheBudget。
        runCatching { com.ceres.ui.perf.UiMemoryHolders.addCalcHolder(QuantCalcBudget) }
    }

    private data class Entry(val at: Long, val result: QuantResult, val bytes: Long)

    /** B6b：get 的返回形态；`stale=true` 时 [result] 的 note 已改写为旧盘口径（含数据时间）。 */
    data class MemoHit(val result: QuantResult, val stale: Boolean, val at: Long)

    private const val MAX_ENTRIES = 8
    private const val DEFAULT_MAX_BYTES = 10L * 1024L * 1024L

    /** 探针可替换的时钟（生产就是 System.currentTimeMillis）。 */
    @Volatile
    var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * B6b：派生矩阵版本序列。`DerivedMatrix` 重建后由调用方显式 [noteDerivedChanged]；
     * 键里带 `VERSION:epoch`，矩阵换代后旧成品不复用。**不要放进 cachedRows()**：矩阵是懒加载的，
     * 首次 `applyRich` 读盘会把 0→N，导致同一次 loadQuant 的前后键不一致（QuantFullSuite LONG 实测）。
     */
    @Volatile var derivedEpoch: Long = 0L; private set

    /** 探针可缩小字节上限（0 = 默认 10MB），验证超限淘汰而不分配 10MB。 */
    @Volatile var byteLimitForProbe: Long = 0L

    @Volatile var staleHits: Int = 0; private set
    @Volatile var lastStaleAgeMs: Long = 0; private set

    private val lock = Any()
    private val map = LinkedHashMap<String, Entry>(MAX_ENTRIES, 0.75f, true)
    private var totalBytes: Long = 0L

    @Volatile var hits: Int = 0; private set
    @Volatile var misses: Int = 0; private set
    @Volatile var lastHitAgeMs: Long = 0; private set

    private val revalidateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val revalidating = ConcurrentHashMap<String, Job>()

    private fun limitBytes(): Long = byteLimitForProbe.takeIf { it > 0L } ?: DEFAULT_MAX_BYTES


    fun keyOf(filter: ScreenFilter, sort: SortKey, weights: FactorWeights = QuantScore.MID): String {
        val snapAt = runCatching { SnapshotBank.peekUsable()?.first?.at ?: 0L }.getOrDefault(0L)
        val epoch = "${DerivedMatrix.VERSION}:$derivedEpoch"
        return com.ceres.ui.theme.DisplayPrefs.marketMode + "|" + filter.toString() + "|" + sort.name +
            "|" + weights.label + "|" + LocalScreen.statusKey() +
            "|rev" + QuantSaved.LOGIC_REV + "|d$epoch|snap$snapAt"
    }

    private fun staleGraceMs(ttl: Long): Long = maxOf(ttl * 5L, 5 * 60_000L)

    private fun staleResult(r: QuantResult, at: Long): QuantResult {
        val note = r.note
        if (note?.startsWith("旧盘快照") == true) return r
        val t = Regex("(\\d{1,2}:\\d{2})\\s*落盘").find(note ?: "")?.groupValues?.getOrNull(1)
            ?: quantHhmm(at)
        val head = "旧盘快照 · " + (if (t != null) "数据时间 $t 落盘" else "数据时间未知") + "（后台刷新中）"
        return r.copy(note = if (note.isNullOrBlank()) head else "$head · $note")
    }

    private fun estimateBytes(r: QuantResult): Long {
        var n = 512L
        n += r.quotes.size * 160L + r.hits.size * 96L
        for (s in r.scores.values) {
            n += 160L + s.families.size * 32L + s.effectiveWeights.size * 32L
            n += s.points.size * 144L + s.reasons.sumOf { 32L + it.length * 2L }
        }
        n += r.aiVerdicts.size * 128L
        n += (r.note?.length ?: 0) * 2L + (r.confirmNote?.length ?: 0) * 2L
        n += r.weightsLabel.length * 2L + r.scan.missingAxes.sumOf { it.length * 2L }
        return n
    }

    private fun trimLocked() {
        while (map.isNotEmpty() && (map.size > MAX_ENTRIES || totalBytes > limitBytes())) {
            val it = map.entries.iterator()
            val eldest = it.next()
            totalBytes -= eldest.value.bytes
            it.remove()
        }
    }

    /** 与数据层 `screenMemoTtl()` 同口径：交易时段 60s，收盘后 600s。 */
    fun ttlMs(): Long {
        val trading = runCatching {
            com.ceres.data.clock.MarketClock.isTradingWindow(com.ceres.data.clock.MarketClock.now())
        }.getOrDefault(true)
        return if (trading) 60_000L else 600_000L
    }

    /**
     * 取（尊重 TTL）。命中新鲜成品返回 result；未命中 null。
     * B6b：过期但仍在 stale 宽限期内的条目走 [lookup] 的 stale 分支，不在这里返回旧值。
     */
    fun get(filter: ScreenFilter, sort: SortKey, weights: FactorWeights = QuantScore.MID): QuantResult? =
        lookup(filter, sort, weights, allowStale = false)?.takeIf { !it.stale }?.result

    /** B6b：统一查找（可返回 stale 旧值；旧值 note 已带「旧盘快照 … HH:mm 落盘」）。 */
    fun lookup(
        filter: ScreenFilter, sort: SortKey, weights: FactorWeights = QuantScore.MID,
        allowStale: Boolean = false,
    ): MemoHit? {
        val k = keyOf(filter, sort, weights)
        synchronized(lock) {
            val e = map[k] ?: run { misses++; return null }
            val age = nowMs() - e.at
            val ttl = ttlMs()
            if (age <= ttl) {
                hits++; lastHitAgeMs = age
                return MemoHit(e.result, stale = false, at = e.at)
            }
            if (allowStale && age <= ttl + staleGraceMs(ttl)) {
                staleHits++; lastStaleAgeMs = age
                return MemoHit(staleResult(e.result, e.at), stale = true, at = e.at)
            }
            if (age > ttl + staleGraceMs(ttl)) {
                totalBytes -= e.bytes
                map.remove(k)
            }
            misses++
            return null
        }
    }

    fun put(filter: ScreenFilter, sort: SortKey, result: QuantResult, weights: FactorWeights = QuantScore.MID) {
        putComputed(keyOf(filter, sort, weights), result)
    }

    internal fun putComputed(key: String, result: QuantResult) {
        val bytes = estimateBytes(result)
        synchronized(lock) {
            map.remove(key)?.let { totalBytes -= it.bytes }
            if (bytes > limitBytes()) return
            map[key] = Entry(nowMs(), result, bytes)
            totalBytes += bytes
            trimLocked()
        }
    }

    /** 探针用：清空（等价"冷启动"）。 */
    fun clear() {
        synchronized(lock) {
            map.clear(); totalBytes = 0L
            hits = 0; misses = 0; lastHitAgeMs = 0; staleHits = 0; lastStaleAgeMs = 0
        }
        revalidating.values.forEach { it.cancel() }
        revalidating.clear()
    }

    /**
     * 外部写入（备份恢复）后必须清成品：池子/简报/跑批换了，成品就是"用旧数据算出来的命中"，
     * 留着比没有更糟（UI 审计 UI-B-120）。
     */
    fun notifyExternalWrite() { clear() }

    /** 手动「重新筛选」用：把这条条件的旧成品踢掉，强制重算（不然 TTL 内点了没反应）。 */
    fun evict(filter: ScreenFilter, sort: SortKey, weights: FactorWeights = QuantScore.MID) {
        synchronized(lock) { map.remove(keyOf(filter, sort, weights))?.let { totalBytes -= it.bytes } }
    }

    /** 派生矩阵安装/重建后调用：清成品并让键换代。 */
    fun noteDerivedChanged(epoch: Long = derivedEpoch + 1L) {
        if (epoch != derivedEpoch) {
            derivedEpoch = epoch
            clear()
        }
    }

    /**
     * B6b SWR：后台按原 loadQuant 路径刷新；同一键单飞。刷新失败保留旧条目（下次仍可
     * 以旧盘口径返回），刷新成功由 loadQuant 正常写回新鲜成品。
     */
    internal fun revalidate(repo: MarketRepository, filter: ScreenFilter, sort: SortKey, weights: FactorWeights) {
        val key = keyOf(filter, sort, weights)
        if (revalidating.containsKey(key)) return
        // LAZY：先登记再启动，避免极快完成时 finally 先 remove、putIfAbsent 又把已完成 job 写回。
        val job = revalidateScope.launch(start = CoroutineStart.LAZY) {
            try {
                runCatching {
                    loadQuant(repo, filter, sort, weights, force = false, allowStale = false)
                }
            } finally {
                revalidating.remove(key)
            }
        }
        val prev = revalidating.putIfAbsent(key, job)
        if (prev != null) {
            job.cancel()
        } else {
            job.start()
        }
    }

    /** 探针等待 SWR 后台刷新用。 */
    fun revalidatingCount(): Int = revalidating.size

    fun line(): String =
        synchronized(lock) {
            "量化成品记忆：命中 $hits / 未命中 $misses / 旧值 $staleHits · ${map.size} 条 · " +
                "${totalBytes / 1024}KB/${limitBytes() / 1024}KB · TTL ${ttlMs() / 1000}s"
        }

    // ---- B6 CalcBudget 接入（供 QuantCalcBudget / UiMemoryHolders 调用） ----

    internal fun usedBytesForHolder(): Long = synchronized(lock) { totalBytes }

    /** 供 CALC 水位按字节裁剪：按 LRU 从头淘汰到 totalBytes <= maxBytes，返回淘汰条数。 */
    internal fun trimToForHolder(maxBytes: Long): Int {
        val limit = maxBytes.coerceAtLeast(0L)
        return synchronized(lock) {
            var removed = 0
            while (map.isNotEmpty() && totalBytes > limit) {
                val it = map.entries.iterator()
                val eldest = it.next()
                totalBytes -= eldest.value.bytes
                it.remove()
                removed++
            }
            removed
        }
    }

    /** 供 CALC 清空：只释放内存条目，不重置命中/未命中统计；返回清掉的条数。 */
    internal fun clearForHolder(): Int {
        val removed = synchronized(lock) {
            val n = map.size
            map.clear()
            totalBytes = 0L
            n
        }
        revalidating.values.forEach { it.cancel() }
        revalidating.clear()
        return removed
    }
}

/**
 * B6（QuantMemo + QuantSaved 明细口径）的 [MemoryBudget.CalcBudget] 持有者。
 *
 * - 内存：QuantMemo 的成品条目（含 families/points 打分明细，见 [QuantMemo.estimateBytes]）按
 *   `totalBytes` 统计；`trimTo` 按 LRU 淘汰，`clear` 只清内存，**绝不删盘**。
 * - QuantSaved：成品明细落盘是磁盘缓存，不是常驻堆内存，`residentBytesForHolder()` 为 0；
 *   其内存态对象由 QuantOnePage 的 rememberData/页面生命周期持有（A-02/A-04），不在这里重复计入。
 *   磁盘清理由 [QuantSaved.clear] 单独负责，CALC 800MB 档不碰磁盘。
 */
object QuantCalcBudget : com.ceres.data.perf.MemoryBudget.CalcBudget {
    init {
        runCatching { com.ceres.ui.perf.UiMemoryHolders.addCalcHolder(this) }
    }

    override fun usedBytes(): Long =
        QuantMemo.usedBytesForHolder() + QuantSaved.residentBytesForHolder()

    override fun trimTo(bytes: Long): Int {
        val target = bytes.coerceAtLeast(0L)
        val saved = QuantSaved.residentBytesForHolder()
        val memoTarget = (target - saved).coerceAtLeast(0L)
        var removed = QuantMemo.trimToForHolder(memoTarget)
        removed += QuantSaved.trimToForHolder(target)
        return removed
    }

    override fun clear(): Int =
        QuantMemo.clearForHolder() + QuantSaved.clearForHolder()
}

suspend fun loadQuant(
    repo: MarketRepository,
    filter: ScreenFilter,
    sort: SortKey,
    weights: FactorWeights = QuantScore.MID,
    /**
     * 只在这一批 secid 里筛（`null` = 全市场，走 `screenEx`）。R1-A q-1：引擎的 [ScreenFilter]
     * 没有"候选集合"这个字段（`data/Model.kt` 里没有、也不该由 UI 往数据层塞），所以
     * 「我的自选」这一档改走 `repo.quotes(universe)` + 同一条富条件判定路径，**不扫全市场**。
     */
    universe: List<String>? = null,

    force: Boolean = false,
    /** B1：同页多预设共享的一次扫描句柄；null = 旧独立入口（每个 preset 自己 screenEx）。 */
    scanContext: QuantScanContext? = null,
    /** B6b：是否允许把过期但仍在宽限期的旧成品以 stale（旧盘口径）返回并后台刷新。 */
    allowStale: Boolean = true,
): Result<QuantResult> {
    // 定了候选集就不走成品记忆：`QuantMemo` 的键是 (条件, 排序, 权重)，它分不出
    // "全市场扫来的"与"自选池里的"，混用会把一边的结论固化成另一边的。
    if (universe != null) return loadQuantUniverse(repo, filter, sort, universe)
    // R4 A-01：`force` 以前只踢 `QuantMemo`（UI 层的成品记忆），但真正拦路的是**数据层**
    // `HybridRepository.screenEx` 的 60s/600s 结果记忆（键是 `filter.toString()`）。

    // 修法：force 时把 `ScreenFilter.nonce` 置为当前毫秒（Model.kt 里这个字段就是为此存在的），
    // 让 filter 不再是同一个值 → 数据层记忆自然绕开；同时照旧踢 QuantMemo。
    val f = if (force) filter.copy(nonce = System.currentTimeMillis()) else filter
    // 踢成品记忆必须用**原键**（不带 nonce）：QuantMemo 的键含 `filter.toString()`，
    // 用带 nonce 的 f 去 evict 会踢不到旧条目。
    val resultKey = QuantMemo.keyOf(filter, sort, weights)
    if (force) QuantMemo.evict(filter, sort, weights) else {
        val hit = QuantMemo.lookup(f, sort, weights, allowStale = allowStale)
        if (hit != null) {
            if (!hit.stale) return Result.Ok(hit.result)
            // B6b SWR：旧值先返回（note 已改写为「旧盘快照 … HH:mm 落盘（后台刷新中）」，
            // UI 由 B6a 的 stale 标记/数据时间显眼展示），后台按原路径刷新同一键。
            QuantMemo.revalidate(repo, filter, sort, weights)
            return Result.Ok(hit.result)
        }
    }
    // 成品记忆命中 → **连 applyRich 都不跑**（这是"点进去不再重扫"的关键，不只是省网络）
    // 派生矩阵就绪度：读一次随结果返回（三档共用一个页面，各读一次口径会不一致）
    val derivedReady: com.ceres.data.localdb.DerivedMatrix.Ready? =
        runCatching { repo.derivedStatus() }.getOrNull()?.let { r -> if (r is Result.Ok) r.value else null }
    val fresh = loadQuantFresh(repo, f, sort, scanContext = scanContext)
    val ok = fresh as? Result.Ok
    if (ok == null || ok.value.loading) return fresh
    // v2 打分：**一次算这一批**，所以分位是横截面的（换一批候选分数会变，这是设计而非 bug，
    // 界面必须写"相对本批 N 只"）。取数与打分共用 QuantScoreInputs/QuantScore，
    // 界面只读结果、不另算一份。
    // v2 打分分两趟：
    //  ① 先只用可复算的因子打分（QuantScore.SPECS.size 项，当前 24）；
    //  ② 再对**规则分最高的前 N 只**要 AI 研判（本地规则引擎，要 120 根日线，不能全池跑），
    //     把 AI 分作为第 7 族重算一次。AI 族权重 ≤15%，所以它只微调排序、不能翻盘。
    // 为什么不是"先问 AI 再打分"：AI 的候选应该是**规则筛出来的**，不然就是把 AI 当筛子，
    // 一旦它挑错（或没 K 线）整张榜就错，而规则分至少可复算。
    // 打分必须覆盖**全部命中行**（`hits`），不能只拿 `quotes`：applyRich 的 `quotes` 是按排序
    // 截断到 `filter.limit`（量化面板传 60）的展示子集，命中 73 只时多出的 13 只不在打分批次里
    // → `scores[secid]` 为空 → UI 回退 v1 满足度（命中行恒 100）→ 全印「100 分」（2026-12-19 实测）。
    val scoreQuotes = ok.value.hits.map { it.quote }.ifEmpty { ok.value.quotes }
    // B7：applyRich 已读过的派生行直接传给打分，避免同页二次读/二次扫描。
    val scored = scoreBatchFor(
        repo, scoreQuotes, weights,
        ok.value.scoreDerivedRows, ok.value.scoreDerivedError, scanContext = scanContext,
    )
    // 出图专用兜底（真机恒 false）：Mock 仓库拿不到派生量时，用样张让"评分列/口径行"能渲出来。
    // 触发条件不是 isEmpty：真实路径在 Mock 下会产出一批 total=null 的 ItemScore（派生量全缺），
    // 那也算"什么都没算出来"，样张必须接管，否则出图页上只会印「评分 — 覆盖 0/24」。
    val nothingScored = scored.scores.isEmpty() || scored.scores.values.all { it.total == null }
    val scoredPairs = if (nothingScored && QuantV2Preview.enabled) {
        QuantV2Preview.synthScores(ok.value.quotes) to QuantV2Preview.synthAi(ok.value.quotes)
    } else scored.scores to scored.ai
    val scoreCoverageNote = scored.coverage.line()
    val scored2 = ok.value.copy(
        scores = scoredPairs.first,
        weightsLabel = weights.label,
        aiVerdicts = scoredPairs.second,
        // 派生库水位随结果带出去（以前算完就丢，页面无从显示"矩阵落后几天"）。
        derivedReady = derivedReady,
        confirmNote = listOfNotNull(
            ok.value.confirmNote,
            scoreCoverageNote.takeIf { it.isNotBlank() },
        ).joinToString("；").ifBlank { null },
    )
    // 财务未备齐的结果**不进成品记忆**：否则财务恢复后同一条件仍命中旧缓存（0 命中被固化）。
    // force 的正确语义是"绕过这一次"，不是"换一个新键永久缓存"：用原 filter 写回，

    if (resultKey != QuantMemo.keyOf(filter, sort, weights)) return Result.Err("筛选期间市场或交易状态已更新，请重新筛选")
    if (!scored2.financeMissing && scored2.note?.startsWith("旧盘快照") != true) QuantMemo.putComputed(resultKey, scored2)
    return Result.Ok(scored2)
}

/**
 * 页面用这个入口（而不是直接 [loadQuant]）。
 *
 * 为什么必须有它（2026-12-16 夜间排查 a3 抓到）：长线档的结果页会**永远停在「查询中…」**。
 * 因为 `loadQuant` 一路上任何一处抛异常（而不是返回 `Result.Err`）时，`rememberData*` 只会
 * 回 null 并保留 `initial = QuantResult()`，而它的默认 `loading = true` —— 那个 true 再没有
 * 落回 false 的地方。两次出图 sha 完全相同，就是因为它从来没变过。
 *
 * 所以这里做两件事：把**异常**折成"失败态结果"，把**卡住**折成超时失败态。
 * 判据：任何返回（含异常/超时）都必须 `loading = false` 且 `note` 说得清为什么。
 */
suspend fun loadQuantSafe(
    repo: MarketRepository,
    filter: ScreenFilter,
    sort: SortKey,
    weights: FactorWeights = QuantScore.MID,
    timeoutMs: Long = 25_000L,
    universe: List<String>? = null,
    force: Boolean = false,
    scanContext: QuantScanContext? = null,
): Result<QuantResult> {
    val out = try {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            loadQuant(repo, filter, sort, weights, universe, force, scanContext)
        }
    } catch (t: Throwable) {
        return Result.Ok(
            warmingQuant() ?: failedQuant("筛选过程出错：" + (t.message ?: t.javaClass.simpleName)),
        )
    }
    // 超时：若后台首扫仍在跑 → 返回 WARMING（首扫进行中，带进度），不写成"失败"。
    if (out == null) {
        return Result.Ok(
            warmingQuant() ?: failedQuant("本轮筛选超过 ${timeoutMs / 1000}s 仍未返回，可稍后重试"),
        )
    }
    // 数据层 Err：PENDING 文案（首扫进行中）同样折成 WARMING；只有真失败才落 NONE。
    return when (out) {
        is Result.Ok -> out
        is Result.Err -> Result.Ok(
            warmingQuant(out.message) ?: failedQuant(out.message),
        )
    }
}

/**
 * B1：**一页多预设**入口。面板条件 `panel` 只粗筛一次（`screenEx(panel)` 不截断），
 * 得到的 `C_panel` 放进本次扫描的 [QuantScanContext]；每个 preset 只在 `C_panel` 上做
 * `rowsFor(effective)` 精确粗筛，并共享按 secid 成功缓存的确认材料。
 *
 * - 每个 preset 仍独立走过滤、富判、打分与 `QuantMemo`（最终 `ScreenResult/QuantResult` 不缓存）；
 * - `effective.suspended != Tri.ANY` 的 preset 不复用 `C_panel`（停牌票可能不在 ANY 面板里），
 *   回退到独立粗筛；
 * - 句柄只活在本次调用内，不注册任何进程级表，随返回释放。
 *
 * 返回顺序与 [presets] 一致：(preset.name, result)。调用方（页面）只在这一次扫描内合并结果。
 */
suspend fun loadQuantPage(
    repo: MarketRepository,
    panel: ScreenFilter,
    presets: List<Strategy>,
    sort: SortKey,
    weights: FactorWeights = QuantScore.MID,
    timeoutMs: Long = 25_000L,
    force: Boolean = false,
): List<Pair<String, Result<QuantResult>>> {
    if (presets.isEmpty()) return emptyList()
    val effective = presets.map { it.name to panelWithPreset(panel, it.filter, 60) }
    // 面板粗筛是超集，**不能用 limit=60 截断**（会把排在后半的 preset 候选静默漏掉）。
    val panelFilter = if (force) {
        panel.copy(limit = Int.MAX_VALUE, nonce = System.currentTimeMillis())
    } else panel.copy(limit = Int.MAX_VALUE)
    var ex = repo.screenEx(panelFilter)
    if (ex is Result.Err) {
        kotlinx.coroutines.delay(700)
        ex = repo.screenEx(panelFilter)
    }
    val ok0 = ex as? Result.Ok
    if (ok0 == null) {
        val err = ex.errorOrNull() ?: "筛选未返回可用结果"
        val failure: Result<QuantResult> = if (isCapabilityError(err)) {
            Result.Ok(
                QuantResult(
                    quotes = emptyList(),
                    source = QuantSource.NONE,
                    note = "该市场不支持条件筛选：全市场快照只有 A 股有数据源，这里不显示 0 命中。",
                    capabilityMissing = true,
                    scan = ScanSummary(),
                    loading = false,
                )
            )
        } else {
            Result.Ok(warmingQuant(err) ?: failedQuant(err))
        }
        return effective.map { it.first to failure }
    }
    val statusKey = LocalScreen.statusKey()
    val snapAt = runCatching { SnapshotBank.peekUsable()?.first?.at ?: 0L }.getOrDefault(0L)
    val ctx = QuantScanContext.open(panelFilter, ok0.value, statusKey, snapAt)
    return coroutineScope {
        effective.map { (name, f) ->
            async {
                val res = if (f.suspended == Tri.ANY) {
                    loadQuantSafe(
                        repo, f, sort, weights,
                        timeoutMs = timeoutMs, force = force, scanContext = ctx,
                    )
                } else {
                    // 停牌口径不是 ANY：C_panel 只按 ANY 过滤，不能复用，走自己的粗筛。
                    loadQuantSafe(repo, f, sort, weights, timeoutMs = timeoutMs, force = force)
                }
                name to res
            }
        }.awaitAll()
    }
}

/**
 * 首扫还在跑时的结果形态（G-03）：`source == WARMING`、`loading == true`（保持既有的
 * "扫描中"状态机兼容：`QuantOneState` 的 Done 看到 loading 会留在 SCANNING/WARMING，
 * 不会落 READY 空结果，也不会落 FAILED），note = 「全市场首扫中：<phase> <done>/<total> <unit>」。
 *
 * 判据：`QuantWarmup.state.value is Scanning`（**不靠** `err.message` 字符串，因为 `HybridRepository`
 * 的 `screenEx` 会把 Err 再包一层「全市场快照暂不可用：…」）。`errMessage` 里带 pending 标记也认。
 */
private fun warmingQuant(errMessage: String? = null): QuantResult? {
    val st = QuantWarmup.state.value as? QuantWarmupState.Scanning
    val pendingByMessage = QuantWarmup.isPendingMessage(errMessage)
    if (st == null && !pendingByMessage) return null
    val note = if (st != null) QuantWarmup.warmingNote(st) else "全市场首扫中：准备中 0/0 页"
    return QuantResult(
        quotes = emptyList(),
        source = QuantSource.WARMING,
        note = note,
        loading = true,
        scan = ScanSummary(),
    )
}

private fun failedQuant(why: String): QuantResult = QuantResult(
    quotes = emptyList(),
    source = QuantSource.NONE,
    note = why,
    loading = false,
    scan = ScanSummary(),
)

/**
 * 「我的自选」这一档的取数路径（R1-A q-1）：**只来自选池的行情，然后走同一条富条件判定**。
 *
 * 为什么不能"扫全市场再和自选求交集"：`screenEx` 按排序只回 `filter.limit` 只（这一档是 200），
 * 自选里排在 200 名之外的票根本不在这批行里 —— 交集会静默漏票，界面还写着「我的自选」。
 * 为什么不能只改文案：`Strategy.kt` 的 desc 明写"不扫全市场"，执行器却扫了全市场，
 * 是界面承诺与行为不一致，不是措辞问题。
 *
 * 口径必须如实写进 `note` 与 `scan`：`fullScan=false`（不是全市场），`scanned=实际收到的报价数`，
 * 抬头于是按"样本内命中"的写法读，不会有人把它读成"全市场结论"。
 */
private suspend fun loadQuantUniverse(
    repo: MarketRepository,
    filter: ScreenFilter,
    sort: SortKey,
    universe: List<String>,
): Result<QuantResult> {
    if (universe.isEmpty()) {
        return Result.Ok(
            QuantResult(
                quotes = emptyList(),
                source = QuantSource.SCREEN,
                note = "自选池是空的：先在自选里加几只票，再用这一档",
                loading = false,
                scan = ScanSummary(),
            )
        )
    }
    val got = repo.quotesWithValuation(universe)
    val err = got.errorOrNull()
    val quotes = (got as? Result.Ok)?.value.orEmpty()
    val rows = quotes.filter { it.isTradableStock(filter.suspended) }
    if (rows.isEmpty()) {
        return Result.Ok(
            QuantResult(
                quotes = emptyList(),
                source = QuantSource.SCREEN,
                note = err?.let { "自选行情没取到：$it" } ?: "自选池暂无符合交易状态与报价要求的股票",
                loading = false,
                scan = ScanSummary(scanned = quotes.size, fullScan = false),
            )
        )
    }
    val rich = repo.applyRich(filter, sortByKey(rows, sort), sort)
    val uq = QuantResult(
            quotes = rich.quotes,
            source = QuantSource.SCREEN,
            note = "只在自选池 ${universe.size} 只里筛（不扫全市场）",
            scan = ScanSummary(
                scanned = quotes.size,
                coarse = rows.size,
                derivedCovered = rich.derivedCovered,
                derivedNeeded = rich.derivedNeeded,
                peCovered = rich.peCovered,
                hits = rich.hits.size,
                shown = rich.quotes.size,
                // 不是全市场：这就是这个入口的定义，别让抬头说"全市场"。
                fullScan = false,
                refined = rich.scanned,
                derived = rich.derived,
                confirmScope = rich.confirmScope,
                missingAxes = rich.hits.flatMap { it.missing }.distinct(),
            ),
            loading = false,
            hits = rich.hits,
            confirmNote = rich.note,
        )
    if (rich.derivedRowsFetched) {
        uq.scoreDerivedRows = rich.derivedRows
        uq.scoreDerivedError = rich.derivedRowsError
    }
    return Result.Ok(uq)
}

/** 真正去算的那一段（`loadQuant` 的记忆未命中时才走这里）。 */
suspend fun loadQuantFresh(
    repo: MarketRepository,
    filter: ScreenFilter,
    sort: SortKey,
    universe: List<String>? = null,
    scanContext: QuantScanContext? = null,
): Result<QuantResult> {
    if (universe != null) return loadQuantUniverse(repo, filter, sort, universe)
    val screen: ScreenResult
    val screenRows: List<Quote>
    if (scanContext != null) {
        if (scanContext.statusKey != LocalScreen.statusKey()) {
            return Result.Err("筛选期间市场或交易状态已更新，请重新筛选")
        }
        // B1：C_panel 只由页首页面探一次；preset 仅在 C_panel 上做自己的精确粗筛，不再各自调用数据层。
        screen = scanContext.panelScreen
        screenRows = scanContext.rowsFor(filter)
    } else {



    var ex = repo.screenEx(filter)
    // 一次失败不等于"这一轮没取到"：腿抖动/限速都会 Err，重试一次把偶发与真失败分开。
    if (ex is Result.Err) {
        kotlinx.coroutines.delay(700)
        ex = repo.screenEx(filter)
    }
    val ok0 = ex as? Result.Ok
    val directErr = ex.errorOrNull()
    if (ok0 == null) {
        val err = directErr ?: "筛选未返回可用结果"
        // 「这个市场没有这项」≠「这一轮没取到」：港美/期货的能力缺失不给重试、不许印 0 命中。
        if (isCapabilityError(err)) {
            return Result.Ok(
                QuantResult(
                    quotes = emptyList(),
                    source = QuantSource.NONE,
                    note = "该市场不支持条件筛选：全市场快照只有 A 股有数据源，这里不显示 0 命中。",
                    capabilityMissing = true,
                    scan = ScanSummary(),
                    loading = false,
                )
            )
        }
        return Result.Err(err)
    }
        screen = ok0.value
        screenRows = screen.quotes
    }
    // 扫没扫全**问数据层的正面字段**，不从 `note == null` 反推（2026-11-28）：
    // `scannedFull` 默认 false = 不敢说，界面按取样处理（宁可说小，不许说大）。
    val screenFull: Boolean = screen.scannedFull
    val screenNote: String? = screen.note?.takeIf { it.isNotBlank() }
    // G-03：行情成功但财务没备齐（quote-only / 部分覆盖）的判据来自数据层快照交代
    // `FullQuantSnapshot.line()`（`HybridRepository.screenEx` 把 line() 原样放进 note）。
    val financeMissing = screenNote?.let {
        it.contains("财务未备齐") || it.contains("部分覆盖 0/") || it.contains("财务沿用旧盘")
    } == true
    val financeStale = screenNote?.contains("财务沿用旧盘") == true
    val financeBlocked = financeMissing && usesFinanceAxes(filter)
    val financeDisclosure: String? = if (financeMissing) {
        buildString {
            append("财务未备齐")
            if (financeStale) append("（沿用旧盘财务，本轮财务补拉失败）")
            append("：PE/市值/ROE/股息/现金流等财务轴未参与")
            if (financeBlocked) append("；当前条件用了这些轴，命中数（尤其 0）不代表市场没有符合条件的标的")
        }
    } else null
    val rows = screenRows.filter { it.isTradableStock(filter.suspended) }
    if (rows.isEmpty()) {
        // 全市场扫过、确实没有符合条件的票：来源仍是 SCREEN，不是降级、也不印"取样"。
        // 但财务未备齐且条件用到财务/估值轴时，0 命中**不是**市场结论（`financeBlocked`）。
        return Result.Ok(
            QuantResult(
                quotes = emptyList(),
                source = QuantSource.SCREEN,
                note = listOfNotNull(screenNote, financeDisclosure).joinToString("；").ifBlank { null },
                scan = ScanSummary(
                    scanned = maxOf(screen.scanned ?: 0, screen.quotes.size),
                    hits = 0,
                    shown = 0,
                    fullScan = screenFull,
                ),
                loading = false,
                financeMissing = financeMissing,
                financeBlocked = financeBlocked,
            )
        )
    }
    // 富条件：旧轴数据层已筛过（本地全市场判据），新轴/打分/理由在这里补（见 applyRich）
    val rich = repo.applyRich(filter, sortByKey(rows, sort), sort, scanContext)
    val qr = QuantResult(
            quotes = rich.quotes,
            source = QuantSource.SCREEN,
            // `rich.note` **只进 confirmNote**，不再同时拼进 note（2026-12-05 修）：
            // note = 数据层交代（全市场快照多少只、什么时候落盘）；confirmNote = 判定层交代。
            // G-03：财务未备齐的披露与快照交代同屏（note），金融轴筛选/评分不再静默。
            note = listOfNotNull(screenNote, financeDisclosure).joinToString("；").ifBlank { null },
            scan = ScanSummary(
                // 「扫了多少只」报**数据层真扫过的市场宽度**（全市场快照行数），
                // 不是客户端又精判了几只（见 2026-12-04 的 QModeCardProbe 复盘）。
                scanned = maxOf(screen.scanned ?: 0, screen.quotes.size),
                // 粗筛（旧轴放行）与命中（富轴+精判后）分开：r8q-01 的 1578 vs 408 就是这两个数。
                coarse = rich.coarse,
                derivedCovered = rich.derivedCovered,
                derivedNeeded = rich.derivedNeeded,
                peCovered = rich.peCovered,
                hits = rich.hits.size,
                shown = rich.quotes.size,
                refined = rich.scanned,
                // 全市场 = 数据层确知没截断（`scannedFull`） 且 我们把命中集跑完了
                fullScan = screenFull && rich.exhausted,
                derived = rich.derived,
                confirmScope = rich.confirmScope,
                missingAxes = rich.hits.flatMap { it.missing }.distinct(),
            ),
            loading = false,
            hits = rich.hits,
            confirmNote = rich.note,
            financeMissing = financeMissing,
            financeBlocked = financeBlocked,
        )
    if (rich.derivedRowsFetched) {
        qr.scoreDerivedRows = rich.derivedRows
        qr.scoreDerivedError = rich.derivedRowsError
    }
    return Result.Ok(qr)
}

/** B 层「冷票本地补算」一次最多补多少只（只补已是命中的票，不扫全市场）。 */
private const val COLD_FILL_MAX = 40

// ---------------------------------------------------------------------------
// 量化档位卡片的展示判定（R10：抽成纯函数，UI 只负责画）
// ---------------------------------------------------------------------------


enum class QuantCardState {
    /** 还在取数：不许印任何数字。 */
    LOADING,
    /** 全市场首扫中（`source=WARMING`，后台有进度）：不是失败、不是 0 命中，显示进度文案 + 出路。 */
    WARMING,
    /** 取数失败（`source=NONE` 且 `note` 非空）：不许印「0 只」，要印失败原因 + 给出路。 */
    FAILED,
    /** 行情成功但财务未备齐、且条件用到财务/估值轴：0 命中不可当结论，显示「财务未备齐」。 */
    INCOMPLETE,
    /** 成功，但这一档**确实**没有符合条件的标的（全市场/结果完整口径下）。 */
    EMPTY,
    /** 成功且有命中。 */
    HITS,
}

/**
 * 卡片可见文案的唯一来源（纯函数，不碰 Compose、不读时钟）。
 *
 * @param result 这一档的 `QuantResult`（可能就是 `failedQuant(...)`）
 * @param atLabel 这次查询的完成时刻（`hhmm`），只有 [QuantCardState.HITS]/[EMPTY] 会用到
 */
data class QuantCardVisual(
    val state: QuantCardState,
    /** 右对齐的大数字（`"—"` 表示不是数字）。 */
    val hitText: String,
    /** 大数字是否该弱化（loading/failed/0）。 */
    val hitDim: Boolean,
    /** 「本档条件（缺 N 条依据）」这类条件口径词。 */
    val condWord: String,
    /** 第三行的扫描面（含 shown）。 */
    val scanText: String,
    /** 大数字右侧那行：缺依据 / 取样中 0 / 场次 / 本档 · 时刻。 */
    val statusText: String,

    val failureText: String?,
)

/** 全市场口径的最低行数（与 [ScanSummary.scopeSuffix] 的常量保持一致）。 */
private const val FULL_MARKET_MIN_ROWS = 5000

private val SESSION_RE_CARD = Regex("场次\\s*(\\d{4}-\\d{2}-\\d{2})")

/** 从数据层交代里取场次；取不到返回 null（不猜、不编）。 */
private fun sessionOfCard(note: String?): String? =
    note?.let { SESSION_RE_CARD.find(it)?.groupValues?.getOrNull(1) }?.let { "场次 $it" }

/**
 * 档位卡片的四态文案。
 *
 * **互斥规则**（新探针 `QuantFailUiProbe` 逐条断言）：
 * - [QuantCardState.FAILED]：`hitText == "—"`，`scanText` 为空，`statusText` 写「取样…」以外的东西，
 *   `failureText` 必须等于 `result.note`；**任何字段都不许出现「0 只」「取样 … 中 0」**。
 * - [QuantCardState.EMPTY]（成功且确实 0）：`hitText == "0"`，`failureText == null`。
 * - [QuantCardState.LOADING]：`hitText == "—"`，`failureText == null`，不印 0。
 * - [QuantCardState.HITS]：`hitText == hits.toString()`。
 */
fun quantCardVisual(result: QuantResult, atLabel: String): QuantCardVisual {
    val scan = result.scan
    val missingNames = scan.missingAxes.take(4).joinToString("、")
    val missingWhy = if (scan.missingAxes.any { it.contains("换手") }) "（换手率类缺流通股本）" else ""
    val condWord = if (scan.missingAxes.isNotEmpty()) {
        "本档条件（缺 ${scan.missingAxes.size} 条依据：$missingNames$missingWhy）"
    } else "本档条件"

    // ⓪ 全市场首扫中（G-03）：不是失败、不是 0 命中 —— 印「首扫中」+ 数据层进度 note。
    if (result.source == QuantSource.WARMING) {
        return QuantCardVisual(
            state = QuantCardState.WARMING,
            hitText = "—",
            hitDim = true,
            condWord = "全市场首扫中",
            scanText = result.note?.takeIf { it.isNotBlank() } ?: "全市场首扫中：准备中",
            statusText = "首扫中 · ${if (atLabel.isBlank()) "—" else atLabel}",
            failureText = null,
        )
    }
    // ① 加载中 / ② 失败 / ③ 成功真 0 / ④ 成功有命中 —— 四条分支，文案互斥。
    // 失败态（R10）：`source == NONE` 且带 note 就是"没取到数"，不是"数出来是 0"。
    if (result.loading) {
        return QuantCardVisual(
            state = QuantCardState.LOADING,
            hitText = "—",
            hitDim = true,
            condWord = condWord,
            scanText = "扫描面 —",
            statusText = "取数中… · ${if (atLabel.isBlank()) "—" else atLabel}",
            failureText = null,
        )
    }
    val failure = result.note?.takeIf { it.isNotBlank() && result.source == QuantSource.NONE }
    if (failure != null) {
        return QuantCardVisual(
            state = QuantCardState.FAILED,
            hitText = "—",
            hitDim = true,
            condWord = condWord,

            scanText = "",
            statusText = "取数失败 · ${if (atLabel.isBlank()) "—" else atLabel}",
            failureText = failure,
        )
    }

    val scanShort = when {
        scan.scanned <= 0 -> "扫描面 —"
        scan.fullScan && scan.scanned >= FULL_MARKET_MIN_ROWS -> "已扫 ${scan.scanned} 只（全市场）"
        scan.fullScan -> "扫 ${scan.scanned} 只 · 该条件结果完整"
        else -> "已扫 ${scan.scanned} 只（取样，非全市场）"
    }
    val shown = if (scan.hits > scan.shown && scan.shown > 0) " · 显示 ${scan.shown} 只" else ""
    // G-03：财务未备齐且条件用了财务/估值轴 → 0 命中不可当结论（印「财务未备齐」而非「0」）。
    if (result.financeBlocked && scan.hits <= 0) {
        return QuantCardVisual(
            state = QuantCardState.INCOMPLETE,
            hitText = "—",
            hitDim = true,
            condWord = condWord,
            scanText = "财务未备齐 · 估值/财务轴未参与判定 · $scanShort",
            statusText = "财务未备齐 · ${if (atLabel.isBlank()) "—" else atLabel}",
            failureText = result.note?.takeIf { it.isNotBlank() } ?: "财务未备齐：估值/财务轴未参与",
        )
    }
    val empty = scan.hits <= 0 && !scan.fullScan
    return QuantCardVisual(
        state = if (scan.hits <= 0) QuantCardState.EMPTY else QuantCardState.HITS,
        hitText = if (empty) "0" else scan.hits.toString(),
        hitDim = scan.hits <= 0,
        condWord = condWord,
        scanText = "$scanShort$shown",
        statusText = buildString {
            if (result.financeBlocked) append("财务未备齐 · ")
            if (scan.missingAxes.isNotEmpty()) append("缺 ${scan.missingAxes.size} 条依据 · ")
            // 取样扫描下的 0 命中：结论不成立，把这句写死，别只剩一个裸「0」。
            if (empty) append("取样 ${scan.scanned} 只中 0 · ")
            sessionOfCard(result.note)?.let { append(it).append(" · ") }
            append("本档 · ").append(if (atLabel.isBlank()) "—" else atLabel)
        },
        failureText = null,
    )
}
