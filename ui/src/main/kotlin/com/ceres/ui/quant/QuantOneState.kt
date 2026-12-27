package com.ceres.ui.quant

import com.ceres.data.Quote
import com.ceres.data.ScreenFilter
import com.ceres.data.ScreenHit
import com.ceres.ui.screen.ModePolicy

/**
 * R12 量化单页的状态机（纯函数，不碰 Compose、不读时钟、不发网络）。
 *
 * 为什么要单独一个文件：旧量化是四级结构（Hub 三卡 → 档位页 → 面板 → 结果页），
 * 每一级各算一遍自己的数字，于是出现 r3q-01 那种「面板预估 9 只 / 结果页另一套条件」
 * 和 r8q-01 那种「粗筛 1578 / 命中 3 / 页面上只有一个数」。单页后判定只发生在**一处**：
 *
 * ```
 * Idle --StartScan--> Scanning --Done--> Ready
 *                        └────Fail────> Failed --StartScan--> Scanning
 * ```
 *
 * 所有可见文案（命中数、阈值过滤、策略标签、AI 批次）都从这里派生，探针
 * `QuantOneStateProbe` 直接断言它 —— 不必起 Compose。
 */
enum class OnePhase {
    /** 还没扫（进页面初始态，或刚切档/刚改条件）。 */
    IDLE,

    /** 正在扫全市场（仪表盘进度条阶段）。 */
    SCANNING,

    /**
     * 全市场**后台首扫仍在进行**（G-03：`QuantResult.source == WARMING`）：
     * 不是失败、也不是 0 命中。仪表盘显示「全市场首扫中：<phase> <done>/<total> <unit>」，
     * 等 `QuantWarmup.state` 的 Scanning→Ready 边沿到达后自动重跑一次筛选。
     */
    WARMING,

    /** 扫完了，有结果（可能 0 命中 —— 这是真结论）。 */
    READY,

    /** 取数失败（超时/腿全挂）：不许画成 0 命中，要显示原因并给重试。 */
    FAILED,
}

/** 一行结果的可见形态（阈值过滤 + 评分排序之后的成品）。 */
data class OneRow(
    val secid: String,
    val code: String,
    val name: String,
    val price: Double,
    val pct: Double,
    /** 0..100；null = 这一行算不出评分（**不许当 0**，列表里按"未评分"单列）。 */
    val score: Int?,
    /** 所属策略标签（多标签；空 = 本轮没有命中任何预设策略）。 */
    val tags: List<String>,
    /** 本行缺依据（轴名）；非空时行内要标出来，缺 ≠ 不满足。 */
    val missing: List<String>,
) {
    /** 至少要有一条可判轴才算"判过"（否则 score 的分母是 0，评分没有意义）。 */
    val judged: Boolean get() = missing.size < 3

    /** 有最新价（集合竞价前/停牌为 false → 价格与涨跌显示「—」中性灰）。 */
    val hasPrice: Boolean get() = price > 0.0
}

/**
 * 单页状态。
 *
 * 注意 `rows`（`hits`）是**判定层的产物**，页面不许自己再算一遍命中——那是 r8q-01 的坑。
 */
data class OneState(
    val phase: OnePhase = OnePhase.IDLE,
    val mode: QuantMode = QuantMode.SHORT,
    /** 评分阈值（0..100，步进 5）。默认取 `DisplayPrefs.quantScoreThreshold`，这里只是兜底。 */
    val threshold: Int = 60,
    /** 旧深链带进来的策略 id（只影响抬头文案与高亮，不改判定）。 */
    val strategy: String? = null,
    /** 进度（`QuantWarmupState.Scanning` 的映射）；只在 [OnePhase.SCANNING] 有意义。 */
    val progressDone: Int = 0,
    val progressTotal: Int = 0,
    val progressPhase: String = "",
    val progressUnit: String = "",
    /** 命中行（含 quote/score/missing）。0 命中是合法结论，不许与失败混。 */
    val hits: List<ScreenHit> = emptyList(),
    /** v2 横截面打分（secid → ItemScore）；阈值与展示只用它（v1 满足度对命中行恒 100，无区分度）。 */
    val scores: Map<String, ItemScore> = emptyMap(),
    val scan: ScanSummary = ScanSummary(),
    /** 数据层交代（全市场多少只 / 何时落盘 / 场次）。 */
    val note: String? = null,
    /** 快照财务未备齐（quote-only/部分覆盖）：行情轴有效，但估值/财务轴可能没参与（G-03）。 */
    val financeMissing: Boolean = false,
    /** 财务未备齐且条件用了财务/估值轴 → 0 命中不可当市场结论（显示「财务未备齐」）。 */
    val financeBlocked: Boolean = false,
    /** 失败原因（[OnePhase.FAILED] 时非空）。 */
    val failure: String? = null,
    /** 策略标签：secid → 命中的预设名（多标签）。 */
    val tags: Map<String, List<String>> = emptyMap(),
    /** 面板 5 条条件（涨跌幅/换手/PE/市值/成交额）；端点=「不限」。 */
    val draft: FilterDraft = FilterDraft(),
    /** 勾选的预设策略名（非空时结果只保留命中**任一**勾选策略的行）。 */
    val presetSel: Set<String> = emptySet(),
    /** 本轮快照时刻（epoch ms），供 AI payload 的 `snapshotAt`；null = 不知道。 */
    val snapshotAt: Long? = null,
    /** 派生矩阵是否就绪（`QuantResult.derivedReady?.ready`）；null = 这一轮没问到。 */
    val derivedOk: Boolean? = null,
) {
    val scanning: Boolean get() = phase == OnePhase.SCANNING
    /** 阈值过滤后的行（评分 ≥ 阈值；未评分的行单列在后面，不参与阈值淘汰）。 */
    val visible: List<OneRow>
        get() = visibleRows(this)
}

/** 单页事件（所有状态变化都经由 [reduce]，UI 只负责发事件）。 */
sealed interface OneEvent {
    data object StartScan : OneEvent
    data class Progress(val phase: String, val done: Int, val total: Int, val unit: String) : OneEvent
    data class Done(val result: QuantResult) : OneEvent
    data class Fail(val message: String) : OneEvent
    data class SetMode(val mode: QuantMode) : OneEvent
    data class SetThreshold(val threshold: Int) : OneEvent
    data class Tags(val tags: Map<String, List<String>>) : OneEvent
    data class SetDraft(val draft: FilterDraft) : OneEvent
    /** 一次性设勾选预设（切回某档时恢复该档自己的勾选，UI 审计 UI-B-039）。 */
    data class SetPresets(val names: Set<String>) : OneEvent
    data class TogglePreset(val name: String) : OneEvent
    data class Snapshot(val at: Long) : OneEvent
}

private fun clampThreshold(t: Int): Int = t.coerceIn(0, 100)

/** 派生轴算完后是否该自动重跑：只限本轮已扫完且结果**明确**报告派生轴未就绪（不抢进页/切档）。 */
fun derivedAutoRefreshNeeded(phase: OnePhase, derivedOk: Boolean?): Boolean =
    phase == OnePhase.READY && derivedOk == false

/** 纯 reducer。同一条事件在任何前置状态下都只产生一个确定的新状态。 */
fun reduce(s: OneState, e: OneEvent): OneState = when (e) {
    OneEvent.StartScan -> s.copy(
        phase = OnePhase.SCANNING,
        failure = null,
        financeMissing = false,
        financeBlocked = false,
        progressDone = 0,
        progressTotal = 0,
        progressPhase = "启动",
        progressUnit = "只",
        hits = emptyList(),
        scan = ScanSummary(),
        derivedOk = null,
    )

    is OneEvent.Progress -> if (s.phase != OnePhase.SCANNING && s.phase != OnePhase.WARMING) s else s.copy(
        progressDone = e.done.coerceAtLeast(0),
        progressTotal = e.total.coerceAtLeast(0),
        progressPhase = e.phase,
        progressUnit = e.unit,
    )

    is OneEvent.Done -> {
        val r = e.result
        val failedWhy = r.note?.takeIf { !r.loading && r.source == QuantSource.NONE && it.isNotBlank() }
        when {
            // 全市场首扫中（G-03）：独立 WARMING 态，不落 FAILED 也不落 READY 空；进度由 Progress 事件更新。
            r.source == QuantSource.WARMING -> s.copy(
                phase = OnePhase.WARMING,
                failure = null,
                hits = emptyList(),
                scan = r.scan,
                note = r.note,
            )
            r.loading -> s.copy(phase = OnePhase.SCANNING)
            failedWhy != null -> s.copy(
                phase = OnePhase.FAILED,
                failure = failedWhy,
                hits = emptyList(),
                scan = r.scan,
                note = null,
                financeMissing = false,
                financeBlocked = false,
            )
            else -> s.copy(
                phase = OnePhase.READY,
                failure = null,
                hits = r.hits,
                scores = r.scores,
                scan = r.scan,
                note = r.note,
                progressDone = r.scan.scanned,
                progressTotal = r.scan.scanned,
                financeMissing = r.financeMissing,
                financeBlocked = r.financeBlocked,
                derivedOk = r.derivedReady?.let { it.ready },
            )
        }
    }

    is OneEvent.Fail -> s.copy(
        phase = OnePhase.FAILED,
        failure = e.message,
        hits = emptyList(),
        financeMissing = false,
        financeBlocked = false,
    )

    // reducer 这一层切档只改状态并清掉上一档结果（否则"按中线扫的 4 只"会被长线档拿来
    // 显示，正是旧的跨档串数问题）。页面在切档后自行恢复该档缓存成品（内存/该档落盘槽），


    is OneEvent.SetDraft -> s.copy(draft = e.draft)
    is OneEvent.SetPresets -> s.copy(presetSel = e.names)
    is OneEvent.TogglePreset -> s.copy(
        presetSel = if (e.name in s.presetSel) s.presetSel - e.name else s.presetSel + e.name,
    )
    is OneEvent.Snapshot -> s.copy(snapshotAt = e.at)
    is OneEvent.SetMode -> if (e.mode == s.mode) s else s.copy(
        phase = OnePhase.IDLE,
        mode = e.mode,
        hits = emptyList(),
        scores = emptyMap(),
        scan = ScanSummary(),
        note = null,
        failure = null,
        financeMissing = false,
        financeBlocked = false,
        tags = emptyMap(),
        derivedOk = null,

        // 切档必须清掉上一档的勾选预设与手调滑杆，否则每档跑的是同一组条件 / 同一批结果。
        // （接「我的策略」时 switchMode 会在 SetMode 之后紧接着 SetDraft(draft)，不受影响）
        presetSel = emptySet(),
        draft = FilterDraft(),
        strategy = null,
    )

    is OneEvent.SetThreshold -> s.copy(threshold = clampThreshold(e.threshold))

    is OneEvent.Tags -> s.copy(tags = e.tags)
}

/**
 * 一行的评分：v2 横截面分；没有 = null（未知，不是 0）。
 *
 * **不再回退 v1 满足度**：v1 的 `ScreenHit.score = earned/avail`，而命中行所有判过的条件都通过
 * → 恒等于 100。没有任何区分度，一旦 v2 缺条目/未跑就会把整张榜印成「100 分」（2026-12-19 实测：
 * 只给前 60 只打分、命中 73 只，余下 13 只全显示 100）。缺条目如实显示「—」。
 */
fun scoreOf(s: OneState, hit: ScreenHit): Int? {
    val item = s.scores[hit.quote.secid] ?: return null
    return item.total?.roundToIntForUi()
}

private fun Double.roundToIntForUi(): Int = kotlin.math.round(this).toInt().coerceIn(0, 100)

/**
 * 阈值过滤 + 排序（**唯一**列表口径）。
 *
 * 规则：评分 ≥ 阈值 → 进列表；未评分（null）→ 也进（但排在末尾、显示「—」），
 * 因为"算不出评分"是"判不了"，不是"不及格"。排序：score 降序，同分按 secid 升序（稳定、可复现）。
 */
/** 全部命中行（不按阈值过滤）；显示行与落盘都用它，保证"盘上那份"能重新拉阈值。 */
fun allRows(s: OneState, tags: Map<String, List<String>> = s.tags): List<OneRow> = s.hits.map { h ->
    OneRow(
        secid = h.quote.secid,
        code = h.quote.code,
        name = h.quote.name,
        price = h.quote.price,
        pct = h.quote.pct,
        score = scoreOf(s, h),
        tags = tags[h.quote.secid].orEmpty(),
        missing = h.missing,
    )
}

fun visibleRows(s: OneState, tags: Map<String, List<String>> = s.tags): List<OneRow> {
    val rows = allRows(s, tags)
    // 勾选了预设策略 = **额外约束**：只留命中任一勾选策略的行（`tagsFor` 已把缺轴的行判成"不命中"，
    // 所以这里不会把"判不了"混成"命中"）。没勾 = 不约束。
    val gate: (OneRow) -> Boolean =
        if (s.presetSel.isEmpty()) { _ -> true } else { r -> r.tags.any { it in s.presetSel } }
    val scored = rows.filter { it.score != null && it.score!! >= s.threshold && gate(it) }
    val unscored = rows.filter { it.score == null && gate(it) }
    return scored.sortedWith(compareByDescending<OneRow> { it.score }.thenBy { it.secid }) + unscored
}


fun screeningFilter(s: OneState, limit: Int = 60): ScreenFilter = s.draft.toFilter(limit)

/** 面板条件 ∩ 预设条件（区间取交集：下限取大、上限取小；任一侧为 null 直接用另一侧）。 */
fun panelWithPreset(panel: ScreenFilter, preset: ScreenFilter, limit: Int = 60): ScreenFilter {
    fun lo(a: Double?, b: Double?): Double? = when { a == null -> b; b == null -> a; else -> maxOf(a, b) }
    fun hi(a: Double?, b: Double?): Double? = when { a == null -> b; b == null -> a; else -> minOf(a, b) }
    return preset.copy(
        minPct = lo(preset.minPct, panel.minPct),
        maxPct = hi(preset.maxPct, panel.maxPct),
        minTurnover = lo(preset.minTurnover, panel.minTurnover),
        maxTurnover = hi(preset.maxTurnover, panel.maxTurnover),
        minPe = lo(preset.minPe, panel.minPe),
        maxPe = hi(preset.maxPe, panel.maxPe),
        minMarketCap = lo(preset.minMarketCap, panel.minMarketCap),
        maxMarketCap = hi(preset.maxMarketCap, panel.maxMarketCap),
        minAmount = lo(preset.minAmount, panel.minAmount),
        limit = limit,
    )
}

/**
 * 合并多个预设策略各自的筛选结果（同一只票被多个预设命中 → 多个策略标签）。
 *
 * 为什么按预设各跑一次再合并：`ScreenFilter` 不支持 OR（`groups` 只做 AND），
 * 而「本档的几种预设策略」天然是并集；每只预设都走完整的 `loadQuantSafe`（含派生量/财务/资金
 * 二次确认与 v2 打分），合并时只做并集，不重新判定。
 */
fun mergePresetResults(
    parts: List<Pair<String, QuantResult>>,
    watch: Set<String> = emptySet(),
    watchName: String? = null,
): Pair<QuantResult, Map<String, List<String>>> {
    val hits = LinkedHashMap<String, ScreenHit>()
    val quotes = LinkedHashMap<String, Quote>()
    val scores = LinkedHashMap<String, ItemScore>()
    val ai = LinkedHashMap<String, QuantAiScore.Verdict>()
    val tags = LinkedHashMap<String, MutableList<String>>()
    for ((name, r) in parts) {
        for (h in r.hits) {
            val id = h.quote.secid
            hits.putIfAbsent(id, h)
            val list = tags.getOrPut(id) { ArrayList() }
            if (name !in list) list += name
        }
        for (q in r.quotes) quotes.putIfAbsent(q.secid, q)
        for ((k, v) in r.scores) scores.putIfAbsent(k, v)
        for ((k, v) in r.aiVerdicts) ai.putIfAbsent(k, v)
    }
    if (watchName != null) {
        for (id in hits.keys) {
            if (id in watch) {
                val list = tags.getOrPut(id) { ArrayList() }
                if (watchName !in list) list += watchName
            }
        }
    }
    val base = parts.first().second
    val scans = parts.map { it.second.scan }
    val mergedScan = base.scan.copy(
        scanned = scans.maxOf { it.scanned },
        coarse = scans.maxOf { it.coarse },
        hits = hits.size,
        shown = quotes.size,
        fullScan = scans.all { it.fullScan },
        derived = scans.any { it.derived },
        missingAxes = scans.flatMap { it.missingAxes }.distinct(),
        refined = scans.sumOf { it.refined },
        derivedCovered = scans.maxOf { it.derivedCovered },
        derivedNeeded = scans.maxOf { it.derivedNeeded },
        peCovered = scans.maxOf { it.peCovered },
    )
    val merged = base.copy(
        quotes = quotes.values.toList(),
        hits = hits.values.toList(),
        scores = scores,
        aiVerdicts = ai,
        scan = mergedScan,
        note = parts.firstNotNullOfOrNull { it.second.note?.takeIf { s -> s.isNotBlank() } },
        confirmNote = parts.mapNotNull { it.second.confirmNote }.distinct().joinToString("；").ifBlank { null },
        financeMissing = parts.any { it.second.financeMissing },
        financeBlocked = parts.any { it.second.financeBlocked },
        derivedReady = parts.firstNotNullOfOrNull { it.second.derivedReady },
        source = QuantSource.SCREEN,
        loading = false,
    )
    return merged to tags
}

/** AI 批次的一项（Phase 4 引擎侧直接吃）：排名/评分/标签/快照时刻都在里面，别再二次拼。 */
data class AiBatchItem(
    val secid: String,
    val score: Int?,
    val tags: List<String>,
    /** 1-based，按 score desc + secid asc 的名次。 */
    val rank: Int,
    val snapshotAt: Long?,
)

/**
 * 「AI 归纳这批」的结构化 payload：`secid / score / tags / rank / snapshotAt`。
 *
 * 排序口径与 [aiBatch] 完全一致（score desc + secid asc，不吃 UI 排序、不吃可见批），
 * 只是把引擎侧要用的字段一次给全，免得 r3b 再拼一遍（拼两遍必有第二套口径）。
 */
fun aiBatchItems(s: OneState, n: Int = 12): List<AiBatchItem> =
    aiBatch(s, n).mapIndexed { i, secid ->
        val row = visibleRows(s).firstOrNull { it.secid == secid }
        AiBatchItem(
            secid = secid,
            score = row?.score,
            tags = s.tags[secid].orEmpty(),
            rank = i + 1,
            snapshotAt = s.snapshotAt,
        )
    }


fun aiBatch(s: OneState, n: Int = 12): List<String> =
    s.hits.map { it.quote.secid to scoreOf(s, it) }
        .sortedWith(compareByDescending<Pair<String, Int?>> { it.second ?: -1 }.thenBy { it.first })
        .take(n)
        .map { it.first }

/**
 * 策略标签：同一批行对**本档全部预设**本地跑一遍，命中的预设名即标签。
 *
 * @param evaluate `Screening.evaluate` 的注入点（探针可换桩，生产用真判定）
 * @param presets 本档预设（`ModePolicy.presetsOf(mode)`）
 * @param derivedOf 取派生量（生产由数据层给；探针给合成值）
 *
 * 纪律（r8q/r3q 两次事故的结论）：**缺轴不算命中**。预设条件里有拿不到的轴时，
 * `ScreenHit.missing` 非空 → 不产生该标签（行内会单独标「缺 N 项」），
 * 否则"缺依据"会被读成"它满足这个策略"。
 */
fun tagsFor(
    quote: Quote,
    presets: List<Strategy>,
    derivedOf: (Quote) -> Derived = { Derived() },
    evaluate: (ScreenFilter, Quote, Derived) -> ScreenHit? = { f, q, d -> Screening.evaluate(f, q, d) },
): List<String> {
    val d = derivedOf(quote)
    return presets.mapNotNull { p ->
        val hit = evaluate(p.filter, quote, d) ?: return@mapNotNull null
        if (hit.missing.isNotEmpty()) null else p.name
    }
}

/** 「我的自选」预设 id：它是**候选集**不是条件，不能走 `tagsFor`（空过滤会让全部行命中它）。 */
const val WATCHLIST_PRESET_ID = "watchlist"

/** 整批标签（页面在拿到 rows 之后调一次；纯 CPU，5587×14 可忽略）。 */
fun tagsForRows(
    rows: List<Quote>,
    presets: List<Strategy>,
    derivedOf: (Quote) -> Derived = { Derived() },
    /**
     * 当前自选池 secid（`AppState.watchlist`）。「我的自选」只给真在池里的行打标；
     * 不入池的行不产生这个标签（此前空过滤让所有行都带 #我的自选，点击后"并不是我的自选"）。
     */
    watch: Set<String> = emptySet(),
): Map<String, List<String>> {
    val watchPreset = presets.firstOrNull { it.id == WATCHLIST_PRESET_ID }
    val rulePresets = presets.filter { it.id != WATCHLIST_PRESET_ID }
    return rows.associate { q ->
        val base = tagsFor(q, rulePresets, derivedOf)
        val tag = when {
            watchPreset == null || q.secid !in watch -> base
            else -> base + watchPreset.name
        }
        q.secid to tag
    }
}

/** 自选池变化后只改「我的自选」这一个标签（不重扫）。 */
fun retagWatch(
    tags: Map<String, List<String>>,
    ids: Collection<String>,
    watch: Set<String>,
    watchName: String?,
): Map<String, List<String>> {
    if (watchName == null || ids.isEmpty()) return tags
    val out = LinkedHashMap<String, List<String>>(ids.size)
    for (id in ids) {
        val cur = tags[id].orEmpty()
        val has = id in watch
        out[id] = when {
            has && watchName !in cur -> cur + watchName
            !has && watchName in cur -> cur.filter { it != watchName }
            else -> cur
        }
    }
    return out
}

/** 仪表盘一行文案（阶段 + 进度），与失败/加载互斥。 */
fun progressText(s: OneState): String = when (s.phase) {
    OnePhase.IDLE -> "未开始：按「筛选」扫一遍全市场"
    OnePhase.SCANNING -> if (s.progressTotal > 0) {
        "${s.progressPhase} ${s.progressDone}/${s.progressTotal} ${s.progressUnit}"
    } else "${s.progressPhase}…"
    OnePhase.WARMING -> {
        val ph = s.progressPhase.ifBlank { "准备中" }
        if (s.progressTotal > 0) {
            "全市场首扫中：$ph ${s.progressDone}/${s.progressTotal} ${s.progressUnit}"
        } else "全市场首扫中：$ph"
    }
    OnePhase.READY -> if (s.financeBlocked && s.hits.isEmpty()) {
        "已完成：已扫 ${s.scan.scanned} 只 · 财务未备齐（命中未判定）"
    } else "已完成：已扫 ${s.scan.scanned} 只 · 命中 ${s.hits.size} 只"
    OnePhase.FAILED -> "取数失败"
}

/**
 * 阈值旁那句「≥阈值命中 N 只」。
 *
 * 只允许在 [OnePhase.READY] 印数字：扫描中/未开始/失败三种状态下面板本来就没有数据，
 * 印「命中 0 只」就是 R10 那类"把没取到画成 0"（探针 `QuantOneStateProbe` 会判红）。
 */
fun thresholdLine(s: OneState): String = when (s.phase) {
    OnePhase.READY -> if (s.financeBlocked && s.hits.isEmpty()) {
        "≥${s.threshold} 分：财务未备齐，暂不统计命中"
    } else "≥${s.threshold} 分命中 ${visibleRows(s).count { it.score != null && it.score!! >= s.threshold }} 只"
    OnePhase.SCANNING -> "≥${s.threshold} 分：扫描中"
    OnePhase.WARMING -> "≥${s.threshold} 分：全市场首扫中"
    OnePhase.IDLE -> "≥${s.threshold} 分：还没扫"
    OnePhase.FAILED -> "≥${s.threshold} 分：取数失败"
}

// ---------------------------------------------------------------------------------------------
// R4 C-08：**"条件已改但还没重扫"与"空结果的原因"必须能分开说**

/**
 * 条件指纹：`档位 + 勾选的预设 + 面板 5 条滑杆`。改了这个东西才算"条件变了"；
 * 改阈值/排序/显示条数都不算（那些是本地重排，不需要重扫）。
 *
 * 为什么要有它：以前 `SetDraft`/`TogglePreset` 只改状态、**不重扫也不提示**，
 * 于是"勾一个非核心预设 → 列表恒空"被空态写成「都低于阈值」（归因错）。
 */
fun sigOf(s: OneState): String {
    val d = s.draft
    val presets = s.presetSel.sorted().joinToString(",")
    return buildString {
        append(s.mode.name).append('|').append(presets).append('|')
        append(d.minPct).append(',').append(d.maxPct).append('|')
        append(d.minTurnover).append(',').append(d.maxTurnover).append('|')
        append(d.minPe).append(',').append(d.maxPe).append('|')
        append(d.minCapYi).append(',').append(d.maxCapYi).append('|')
        append(d.minAmountYi)
    }
}

/** 空结果的原因（**不把一切空都怪到阈值头上**）。 */
enum class OneEmpty {
    /** 非空：不该出现在空态里。 */
    NONE,
    /** 财务轴没备齐：命中未判定，不能当"市场没有"。 */
    FINANCE_BLOCKED,
    /** 条件改过还没重扫：此刻的空**不是结论**。 */
    DIRTY,
    /** 一条都没命中条件（真结论）。 */
    NO_HITS,
    /** 命中了，但勾选的预设策略把它们全滤掉了（勾选=额外约束；缺轴的策略不算命中）。 */
    PRESET_GATE,
    /** 命中了但都低于阈值。 */
    BELOW_THRESHOLD,
}

/** 判定空态原因（纯函数，探针直接断言）。 */
fun emptyOf(s: OneState, rowsEmpty: Boolean, dirty: Boolean = false): OneEmpty = when {
    !rowsEmpty -> OneEmpty.NONE
    dirty -> OneEmpty.DIRTY
    s.financeBlocked && s.hits.isEmpty() -> OneEmpty.FINANCE_BLOCKED
    s.hits.isEmpty() -> OneEmpty.NO_HITS
    s.presetSel.isNotEmpty() -> OneEmpty.PRESET_GATE
    else -> OneEmpty.BELOW_THRESHOLD
}

/**
 * 空态的第一行（标题）。数字按原样拼进来 —— 用片假名占位再 `replace` 的写法会把
 * "命中 0 只"和"命中 73 只"混成同一句，那正是这条 bug 的原始形态。
 */
fun emptyTitle(e: OneEmpty, s: OneState): String = when (e) {
    OneEmpty.NONE -> ""
    OneEmpty.FINANCE_BLOCKED -> "财务未备齐，0 命中不代表市场没有符合条件的标的"
    OneEmpty.DIRTY -> "条件已改，列表还是上一轮条件的结果"
    OneEmpty.NO_HITS -> "这一轮没有符合条件的标的"
    OneEmpty.PRESET_GATE -> "命中 " + s.hits.size + " 只，但没有一只同时命中勾选的预设策略"
    OneEmpty.BELOW_THRESHOLD -> "没有评分 ≥ " + s.threshold + " 的标的"
}

/** 空态的第二行（"为什么 + 下一步"）。 */
fun emptyBody(e: OneEmpty, s: OneState): String = when (e) {
    OneEmpty.NONE -> ""
    OneEmpty.FINANCE_BLOCKED ->
        "行情已扫过，但 PE/市值/ROE/股息/现金流等财务轴这一轮没取到（未参与判定）。" +
            "等财务补齐后重试；这不是「市场没有符合条件的票」。"
    OneEmpty.DIRTY ->
        "滑杆或预设改过了，需要重新筛选一次才会有新结果（点顶部的「刷新」）。当前这张表不代表新条件。"
    OneEmpty.NO_HITS ->
        "判定按本档全部可判条件跑过，缺依据的轴按「未参与」——这是结论，不是取数失败。"
    OneEmpty.PRESET_GATE ->
        "勾选预设 = 额外约束：只保留命中勾选策略的行，且缺轴的策略不算命中。" +
            "把勾选去掉（或只留本档核心预设）再刷新，就能看到命中那 " + s.hits.size + " 只。"
    OneEmpty.BELOW_THRESHOLD ->
        "命中 " + s.hits.size + " 只，但都低于阈值。把阈值滑杆拉低可以看到它们。"
}
