package com.ceres.ui.screen

import androidx.compose.foundation.background
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.roundToInt
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ceres.data.ScreenHit
import com.ceres.data.units.FastDouble
import com.ceres.ui.component.rememberData
import com.ceres.ui.component.rememberDataState
import com.ceres.data.Result
import com.ceres.ui.quant.BoardScope
import com.ceres.ui.quant.scopeNote
import com.ceres.ui.quant.withinScope
import androidx.compose.ui.unit.sp
import com.ceres.data.Quote
import com.ceres.data.Missing
import com.ceres.data.ScreenFilter
import com.ceres.data.NumCond
import com.ceres.data.clock.MarketClock
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.formatAmount
import com.ceres.ui.component.formatPct
import com.ceres.ui.component.formatPctBare
import com.ceres.ui.component.formatPrice
import com.ceres.ui.quant.FilterDraft
import com.ceres.ui.quant.QuantMode
import com.ceres.ui.quant.QuantResult
import com.ceres.ui.quant.QuantCardState
import com.ceres.ui.quant.QuantSource
import com.ceres.ui.quant.SortKey
import com.ceres.ui.quant.Strategy
import com.ceres.ui.quant.Strategies
import com.ceres.ui.quant.humanReason
import com.ceres.ui.quant.ScanSummary
import com.ceres.ui.quant.summary
import com.ceres.ui.quant.isTradableStock
import com.ceres.ui.quant.loadQuantSafe
import com.ceres.ui.quant.DualPool
import com.ceres.ui.quant.DualPoolOutcome
import com.ceres.ui.quant.DualRow
import com.ceres.ui.quant.loadDualPool
import com.ceres.ui.quant.QuantSnapshots
import com.ceres.ui.quant.matches
import com.ceres.ui.quant.sortByKey
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription



// ---------------------------------------------------------------------------
// 快照：一次查询带上「结果 + 数据从哪来 + 样本多大」，四级页面都从它读
// ---------------------------------------------------------------------------


private data class QuantSnapshot(
    val result: QuantResult = QuantResult(),
    val error: String? = null,
    val at: String = "",
)

@Composable
private fun rememberSnapshot(
    state: AppState,
    filter: ScreenFilter,
    sort: SortKey,
    keySalt: String = "",
    weights: com.ceres.ui.quant.FactorWeights = com.ceres.ui.quant.QuantScore.MID,
    /** 非 null = 只在这么多 secid 里筛（R1-A q-1「我的自选」）；null = 原来的全市场路径。 */
    universe: List<String>? = null,
    /**
     * 重试计数（R10）：失败之后要让"同一个条件"再取一次，而 `key` 是条件指纹、动不了，
     * 于是把重试次数拼进 key —— `rememberDataWithRetry` 没有暴露 retry 入口，这是最小侵入的出路。
     */
    retryKey: Int = 0,
): QuantSnapshot {
    // 用条件的稳定指纹当 key：滑杆一动就重查，条件没变则不重查（面板里拖滑杆很频繁）。
    // 候选集也要进 key：否则先在自选 A 上打开、再改成自选 B（条件没变）会读到上一批的成品。
    val key = "quant:${filter.summary()}:${sort.name}:${weights.label}:$keySalt" +
        (universe?.let { ":u${it.size}:${it.firstOrNull()}:${it.hashCode()}" } ?: "") +
        if (retryKey > 0) ":r$retryKey" else ""
    val (result, err) = rememberDataWithRetry(
        key = key,
        initial = QuantResult(),
        refreshSeconds = DisplayPrefs.boardRefreshSeconds,
        // 挂 `SCREEN` 而不是 `RANK`（2026-12-05 修）。此前这里写 `Dataset.RANK`，于是
        // 量化页的轮询档位按"榜单 15s"算 —— 而它一次要做的是**扫全市场 5585 只**（855ms，
        // 含财务 32 批 ≈1.5s）。两者共用一档只能二选一：要么扫码被 15s 逼着反复重扫，
        // 要么榜单被全市场拖慢。`SCREEN` 的计划 `intervalSec = 0`（按需扫描，不轮询），
        // 新鲜度交给 `fullScanSnapshot`（盘中 20s / 非盘中 10min / 跨日作废）与 `screenMemo`。
        dataset = com.ceres.data.perf.DayPolicy.Dataset.SCREEN,
        market = MarketClock.ClockMarket.CN,
    ) {
        // 预览专用开关（与 `PREVIEW_FORCE_LOADING` 同类）：用 1ms 上限逼出真实的失败态产物
        // （`loadQuantSafe` 的 withTimeoutOrNull 路径），用来出"取数失败"的样张与验收 UI。
        // 只认环境变量，正式包里没有它，行为不变。
        val forcedFail = System.getenv("PREVIEW_QUANT_FAIL") == "1"
        loadQuantSafe(
            state.repo, filter, sort, weights,
            timeoutMs = if (forcedFail) 0L else 25_000L,
            universe = universe,
        )
    }

    // 以前这里会在「筛选路径没拿到任何行」时拿页面级榜单样本垫底（`pageFetch.bundle.rank` →
    // `judgeRankSample`，注释里那三条"三张卡片数字一样/没评分/点进去完全不符"的 bug 就是它带来的）。
    // 现在筛选只有一条路：全市场落盘快照 + 本地判据；失败就是失败态，不拿样本冒充结论。
    // 反向通道只在"确实只扫了样本"（fullScan=false 且 scanned>0）时上报——现在 A 股全市场
    // 恒 fullScan=true，这一条只在自选池/能力缺失等边缘形态出现。
    LaunchedEffect(result.scan.scanned, result.scan.fullScan, result.quotes.size) {
        if (!result.loading && !result.scan.fullScan && result.scan.scanned > 0) {
            com.ceres.ui.data.GapReport.counts(
                com.ceres.data.Caller.QUANT,
                com.ceres.data.MarketMode.fromKey(state.market),
                part = "rank",
                want = result.scan.scanned * 2,
                have = result.scan.scanned,
                why = "量化扫描只覆盖 ${result.scan.scanned} 只（非全市场）",
            )
        }
    }
    val at = remember(result, err) { MarketClock.now().hhmm }
    return QuantSnapshot(result = result, error = err, at = at)
}

// ---------------------------------------------------------------------------
// 一级：量化首页
// ---------------------------------------------------------------------------

/**
 * G-03：全市场后台首扫 `Scanning → Ready` 的边沿（返回自增令牌；非边沿为旧值 / 0）。
 * 只认边沿一次，`needRerun()` 为真才自增 —— 已有有效 Ready 结果时不在后台扫完后无脑重扫。
 * 防循环：同一个 `Ready.at` 只触发一次；失败不触发（失败走既有重试）。
 */
@Composable
private fun rememberWarmReadyEdge(needRerun: () -> Boolean): Int {
    val warm by com.ceres.data.screen.QuantWarmup.state.collectAsState()
    var token by remember { mutableIntStateOf(0) }
    var lastScanning by remember { mutableStateOf(false) }
    var lastAt by remember { mutableStateOf(-1L) }
    LaunchedEffect(warm) {
        when (val w = warm) {
            is com.ceres.data.screen.QuantWarmupState.Scanning -> lastScanning = true
            is com.ceres.data.screen.QuantWarmupState.Ready -> {
                val was = lastScanning
                lastScanning = false
                if (was && w.at != lastAt && needRerun()) {
                    lastAt = w.at
                    token++
                }
            }
            else -> lastScanning = false
        }
    }
    return token
}

@Composable
fun QuantHubScreen(state: AppState) {
    val pal = Pal.current
    // R10：失败态的出路。真机（弱机冷启、LocalDb 后台建库 113s）上首次取数会超 25s，
    // 而 `SCREEN` 的刷新计划 `intervalSec = 0` —— 不点重试就**永远**停在失败态。

    var retryKey by remember { mutableIntStateOf(0) }
    var warmRetry by remember { mutableIntStateOf(0) }
    val hubKey = retryKey + warmRetry
    // 首页只做一次「短线宽条件」查询：三张卡片共享同一份扫描面口径，切档时不用再等一次全市场扫描。
    val snap = rememberSnapshot(
        state = state,
        filter = ModePolicy.broadFilterOf(QuantMode.SHORT),
        sort = SortKey.PCT_DESC,
        keySalt = "hub",
        weights = com.ceres.ui.quant.QuantScore.SHORT,
        retryKey = hubKey,
    )
    // 三档各按自己的条件查一次（2026-12-04）：
    // 以前只有「短线宽条件」一份 + 长线单开一份，中线卡直接借用短线的数字，

    // 现在三档各有成套条件，**但底层全市场扫描是共享的**（`TdxRepository.fullMarketRows()`
    // 的 FullScanSnapshot 跨档复用，`ModeShareProbe` 实测 1999ms → 386ms → 62ms），
    // 所以多两次查询只多两次纯内存过滤，不是多两次 5 秒扫描。
    val midSnap = rememberSnapshot(
        state = state,
        filter = ModePolicy.broadFilterOf(QuantMode.MID),
        sort = SortKey.PCT_DESC,
        keySalt = "hub-mid",
        weights = com.ceres.ui.quant.QuantScore.MID,
        retryKey = hubKey,
    )
    // 排序必须与档位页一致（2026-12-15）：hub 原来用 `PE_ASC`、档位页用 `PCT_DESC`，
    // 同一条 filter 在两条排序下命中数会不同（实测 264 vs 245）——因为 `applyRich` 的
    // 分批取行情顺序受排序影响，尾批可能没取全。卡片与详情必须同一口径，"点进去数变了"才会消失。
    val longSnap = rememberSnapshot(
        state = state,
        filter = ModePolicy.broadFilterOf(QuantMode.LONG),
        sort = SortKey.PCT_DESC,
        keySalt = "hub-long",
        weights = com.ceres.ui.quant.QuantScore.LONG,
        retryKey = hubKey,
    )
    // 精选（2026-12-24 新增第四档）：主线预设 小市值成长趋势 —— 卡片数字 = 该策略条件命中数。
    val pickSnap = rememberSnapshot(
        state = state,
        filter = ModePolicy.broadFilterOf(QuantMode.PICK),
        sort = SortKey.PCT_DESC,
        keySalt = "hub-pick",
        weights = com.ceres.ui.quant.QuantScore.PICK,
        retryKey = hubKey,
    )

    // 失败后自动再试一次（有界，最多 1 次）：弱机上 25s 超时多半是「后台建库抢 CPU」的瞬时状态，

    val hubFailed = listOf(snap, midSnap, longSnap, pickSnap).any {
        !it.result.loading && it.result.source == QuantSource.NONE && !it.result.note.isNullOrBlank()
    }
    LaunchedEffect(hubFailed, hubKey) {
        if (hubFailed && hubKey == 0) {
            kotlinx.coroutines.delay(4_000L)
            retryKey = 1
        }
    }
    // G-03：首扫完成边沿自动重跑一次（仅当卡片还在首扫/无数据/0 命中）。
    val warmEdge = rememberWarmReadyEdge {
        listOf(snap, midSnap, longSnap, pickSnap).any { s ->
            !s.result.loading && (s.result.source == QuantSource.WARMING ||
                s.result.source == QuantSource.NONE ||
                (s.result.source == QuantSource.SCREEN && s.result.scan.hits <= 0))
        }
    }
    LaunchedEffect(warmEdge) { if (warmEdge > 0) warmRetry++ }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 96.dp),
    ) {
        item {
            Text("量化", fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
            Text(
                "按持有期分三档，外加精选策略档（当前：小市值成长趋势）。规则不承诺收益，也不构成买卖建议。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
        }
        items(QuantMode.entries.toList()) { mode ->
            // 调试开关（只在 `-Dpreview.debugQuant=1` 时打印）：把每张卡的 scan 口径打出来。
            // 为什么需要它：出图与探针各跑一套环境（预览进程里"仓库/库根/矩阵就绪"都可能不同），
            // 卡片数字对不上时必须能看见"是哪一层的数"，而不是靠猜。
            if (System.getProperty("preview.debugQuant") != null) {
                val l = when (mode) {
                    QuantMode.LONG -> longSnap
                    QuantMode.MID -> midSnap
                    QuantMode.SHORT -> snap
                    QuantMode.PICK -> pickSnap
                }
                println(
                    "QDEBUG ${mode.name} loading=${l.result.loading} scanned=${l.result.scan.scanned} " +
                        "hits=${l.result.scan.hits} shown=${l.result.scan.shown} full=${l.result.scan.fullScan} " +
                        "derived=${l.result.scan.derived} refined=${l.result.scan.refined} " +
                        "missing=${l.result.scan.missingAxes} note=${l.result.note} confirm=${l.result.confirmNote}"
                )
            }
            val cardSnap = when (mode) {
                QuantMode.LONG -> longSnap
                QuantMode.MID -> midSnap
                QuantMode.SHORT -> snap
                QuantMode.PICK -> pickSnap
            }
            ModeCard(
                mode = mode,
                snap = cardSnap,
                // 三档都读自己的 ScanSummary；`null` 不再用来表示"这一档没有条件"
                // —— 那正是旧版中线卡写「暂用短线口径」的来源。
                hitCount = if (cardSnap.result.loading) null else cardSnap.result.scan.hits,
                // 宽条件的命中总数（`scan.hits`）只描述"本档粗筛"，而卡片右下角那行
                // 说的是"点进某个预设后的命中"。两个数放在同一张卡上必须能区分：

                narrow = remember(mode, cardSnap.result.scan.hits) {
                    com.ceres.ui.quant.QuantSnapshots.listForMode(mode)
                },
                onClick = { state.push(Route.Quant(mode = mode, hub = false)) },
                onRetry = { retryKey++ },
            )
            Spacer(Modifier.height(10.dp))
        }
        item("pools") {
            Spacer(Modifier.height(6.dp))

            val watchN = com.ceres.ui.quant.PoolStore.load(com.ceres.ui.quant.PoolKind.WATCH).size
            val nextN = com.ceres.ui.quant.PoolStore.load(com.ceres.ui.quant.PoolKind.NEXT).size
            OsCard(
                Modifier.fillMaxWidth(),
                onClick = { state.push(Route.Pools("watch")) },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("池子", fontSize = 17.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "观察池 $watchN 只 · 明日池 $nextN 只 · 进页面按最新行情重排",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("›", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item("dual") {
            Spacer(Modifier.height(6.dp))

            // 这是上游的主信号，入口必须在首页，而不是藏在某个预设后面。
            OsCard(
                Modifier.fillMaxWidth(),
                onClick = { state.push(Route.Quant(mode = QuantMode.SHORT, strategy = "dual-pool", hub = false)) },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("双池交集", fontSize = 17.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "超短池 ∩ 趋势确认池：两条条件同时成立的票，另有「准交集」（趋势侧差 1 项）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("›", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item("factor") {
            Spacer(Modifier.height(6.dp))
            // 因子实验室入口（2026-12-05 补）：`ui/quant/FactorLab.kt` 866 行、14 个因子、
            // IC 门限折叠、`factorRankBatch` 并行打分——**在真机上此前一行都到不了**。
            // 唯一入口是 `App.kt:1773` 的预览别名 `"quant-factor"/"factor"/"factors" -> Route.Quant(startFactor = true)`，
            // 那是离屏出图的键表，生产 tab 栏只会 push `Route.Quant()`（`startFactor` 默认 false）。

            // 最贵的一条：不是做得糙，是根本没接上。
            //
            // 三种处置里选了"接出来"：①删掉 866 行（但因子表本身能用、探针已有基线）；
            // ②并进档位页（会把"选股"和"因子"两个不同任务混在一屏）；③独立入口（本次）。
            // 因子打分是"对一只票看 14 个因子"的分析工具，与"按条件筛一批票"是两件事，
            // 所以给它自己的入口，而不是塞进三档。
            OsCard(
                Modifier.fillMaxWidth(),
                onClick = {
                    state.push(Route.Quant(mode = QuantMode.SHORT, strategy = null, hub = false, startFactor = true))
                },
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("因子实验室", fontSize = 17.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "对当前候选逐只算 14 个因子（动量/波动/量能/资金），带样本内 IC 门限",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("›", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            // 「上次跑过什么」：`QuantRuns` 一直在落盘（`QuantScreen.kt` 的 `rememberLiveData`
            // 每次跑完都写），但**消费点只有一个**——老 `QuantScreen` 的 `TitleLine`，
            // 而那个页面在生产环境不可达（见 `App.kt:1773` 只有预览别名能进）。

            // 这里补一个入口；有记录时才出现，空的时候不占版面。
            val lastRuns = remember { com.ceres.ui.quant.QuantRuns.all() }
            if (lastRuns.isNotEmpty()) {
                SectionHeader("最近跑过", trailing = {
                    Text(
                        "留最近 ${com.ceres.ui.quant.QuantRuns.MAX} 条",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                })
                lastRuns.take(3).forEach { run ->
                    OsCard(Modifier.fillMaxWidth()) {
                        Text(
                            "${run.modeLabel} · ${run.strategyLabel} · 命中 ${run.hits} 只",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            run.filterText.ifBlank { "不限条件" } + " · " +
                                com.ceres.ui.quant.AnalysisTime.fmt(run.atMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }



        // 数据层 `MyStrategies`/`QuantSaved` 保留（扫描成品缓存仍在用，见 QuantOnePage:182/249），

        // （保留下方「未来若补全保存」的锚点：入口要回来的话，判据是"保存按钮真的能用"，
        //   而不是再写一句"下一轮补"。）
    }
}

/** 首页三档里的一张卡：档名 + 讲什么 + 今日命中 / 扫描面 / 查询时刻。 */
@Composable
private fun ModeCard(
    mode: QuantMode,
    snap: QuantSnapshot,
    hitCount: Int?,
    /** 该档已跑过的预设命中（`QuantSnapshots`），首页只显示前 3 条；空 = 一个都没跑过。 */
    narrow: List<Pair<String, com.ceres.ui.quant.QuantSnapshots.Hits>> = emptyList(),
    onClick: () -> Unit,
    /** 失败态的出路（R10）：重新触发这一档的取数。null = 不给按钮（不该发生在 Hub 上）。 */
    onRetry: (() -> Unit)? = null,
) {
    val pal = Pal.current
    // R10：卡片的所有文案由纯函数决定（`quantCardVisual` 四态互斥），这里只负责画。
    // 旧实现把判定内联在 UI 里，于是"失败"和"真 0 命中"画出同一个「0 只」——真机实测就是它。
    val v = com.ceres.ui.quant.quantCardVisual(snap.result, snap.at)
    OsCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(mode.label, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text(
                mode.hold,
                style = MaterialTheme.typography.labelSmall,
                color = pal.accent,
            )
            Spacer(Modifier.weight(1f))
            Text("›", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "${mode.factors} · 看${mode.chartLabel}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        // 这一行只说三件事：命中多少、这份命中是全市场扫出来的还是取样扫出来的、显示了几只。
        //
        // 口径坑（2026-11-27 08:29 样张）：以前写成「价格类条件命中 60 只 · 全市场 536 只」——
        // 60 是 `take(limit)` 之后的显示数，536 才是命中总数，两句话都用"命中"读起来自相矛盾，
        // 而「全市场 536 只」又像是"全市场只有 536 只股票"。现在拆开：总数在前、口径在中、显示在后。
        // 扫描面（扫了多少只、有没有被截断）由数据层 `ScreenResult.note` 在详情页交代，卡片不替它报。
        // 1.9.55：命中数 / 显示数 / 扫描面都读 `ScanSummary` **一处**（以前三处不同源，

        val scan = snap.result.scan
        // 「价格类条件」这四个字 2026-12-05 起是错的，必须去掉：
        // 三档的宽条件早已不是价格类——长线挂 ROE/股息/现金流÷净利/120 日动量/波动/回撤，
        // 中线挂 MA20 斜率/相对强度/量能趋势/ATR，短线挂振幅/主力净流入/20 日收益。

        // 而实际它是**本档全部可判条件**（含财务与派生）的命中数。



        // 点名的名字直接来自 `ScreenHit.missing`（轴名），换手率类补一句原因——
        // 它是唯一"源里根本没有"的轴：本地日线与批量报价都不带流通股本。
        // 「扫了多少只」与「这份结论完不完整」是两件事，不能都用"全市场"一个词盖掉。
        //
        // 2026-12-04 修（`QModeCardProbe` 实测）：长线档沿「总市值降序」翻到 100 亿边界就停，
        // 只扫了 1600 只，但**该条件下的结果确定完整**（越过边界之外的票一定不满足）。
        // 以前一律写「已扫 1600 只（全市场）」——1600 只怎么可能是全市场（A 股 5585 只），

        //   ① 扫全市场         → 「已扫 N 只（全市场）」
        //   ② 没扫全但结果完整 → 「扫 N 只 · 该条件结果完整」
        //   ③ 其余             → 「已扫 N 只（取样，非全市场）」
        // CBG-2 页面数字 dump：扫描面三个数（扫过/命中/显示）与覆盖披露文案。
        // C11 的判据是 `shown <= hits <= scanned` —— 三个数必须来自**同一处** `ScanSummary`，
        // 在别处重算很容易"分子分母不同维"（r3q-10 的老毛病）。
        if (com.ceres.ui.data.PageDump.enabled) {
            com.ceres.ui.data.PageDump.page(
                page = "quant-" + mode.name.lowercase(),
                scanned = scan.scanned,
                hits = scan.hits,
                shown = scan.shown,
            )
            com.ceres.ui.data.PageDump.disclosure(v.condWord + " · " + v.scanText)
        }

        // "哪一档今天有货"，而原来的形状是一整行等字号的小字
        // 「本档条件（缺 8 条依据）命中 13 只 · 已扫 16 只（取样，非全市场）· 15:46」——
        // 三个信息挤在同一行、同一个字号，13 这个真正的答案反而被埋在中间。
        // 现在：数字左对齐大字号 + 口径小字在右，缺依据/扫描面/时刻分到第三行。
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                v.hitText,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (v.hitDim) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else pal.accent,
            )
            // 失败/加载中印的是「—」，后面再跟个「只」会读成「— 只」；非数字时不带单位。
            if (v.hitText != "—") {
                Spacer(Modifier.width(5.dp))
                Text(
                    "只",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            // **必须单行且可截断**（2026-12-18 qshot-a 实测）：缺依据条数是变量，右文字一换行，
            // `Alignment.Bottom` 就把左边的大数字/「只」压到第二行基线上，读成「3」+「只MA20…」。
            // 口径优先保「这句是什么条件 + 哪一刻」，缺的依据条数放在第三行说。
            Text(
                v.statusText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.weight(1f).padding(bottom = 4.dp),
            )
        }
        Spacer(Modifier.height(1.dp))
        Text(
            v.scanText,
            style = MaterialTheme.typography.labelSmall,
            // 1.9.55：`pal.axis` 只属于图表轴/网格；正文弱化一律 onSurfaceVariant（浅色卡内 7.52:1）。
            // 原来这里 hitCount == null 时用 axis，实测浅色卡内 3.22:1，等于把"扫描面"那一行藏起来。
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )


        // G-03：只有真失败（FAILED：source==NONE 带 note）才印「取数失败：」并给重试；
        // INCOMPLETE（财务未备齐）是「数据不完整」不是「请求失败」，只给说明、不给重试（重试也取不到）。
        v.failureText?.let { why ->
            val trueFail = v.state == QuantCardState.FAILED
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (trueFail) "取数失败：$why" else why,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (trueFail) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (trueFail && onRetry != null) {
                    TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text("重试", style = MaterialTheme.typography.labelSmall, color = pal.accent)
                    }
                }
            }
        }
        // 第三行：**已经跑过的预设**各自的命中（`QuantSnapshots` 回填，与点进去完全同一链路）。
        // 与第二行是两个不同的问题——第二行说的是"本档粗筛覆盖了多少只、命中了多少只"，


        if (narrow.isNotEmpty()) {
            Spacer(Modifier.height(3.dp))
            Text(
                narrow.take(3).joinToString(" · ") { (id, h) ->
                    val name = Strategies.byId(id).name.takeIf { it.isNotBlank() } ?: id
                    "$name ${h.hits}"
                } + if (narrow.size > 3) " · 另 ${narrow.size - 3} 个" else "",
                style = MaterialTheme.typography.labelSmall,
                color = pal.accent.copy(alpha = 0.8f),
            )
        }
    }
}

/** 展开卡里的一个小分组标题 + 若干明细行（三类明细共用一种排版，免得各写一套）。 */
@Composable
private fun DetailGroup(title: String, color: androidx.compose.ui.graphics.Color, content: @Composable () -> Unit) {
    Column {
        Text(title, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = color)
        Spacer(Modifier.height(2.dp))
        content()
    }
}


// 数据层的 `MyStrategies` 仍保留（历史记录/成品缓存兼容），但界面不再有保存或套用入口。
// 这条下线是可断言的：全库 `grep "保存为我的策略"` 只剩注释，探针 `UiDecisionsProbe` 钉住。

// ---------------------------------------------------------------------------
// 二级：档位页（预设策略 + 自定义筛选）
// ---------------------------------------------------------------------------

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun QuantModeScreen(state: AppState, mode: QuantMode) {
    val pal = Pal.current
    // R10：失败后重试（与 Hub 同一套路：key 拼 retryKey；`rememberDataWithRetry` 没暴露 retry）。
    var pageRetry by remember { mutableIntStateOf(0) }
    var warmRetry by remember { mutableIntStateOf(0) }
    val snap = rememberSnapshot(
        state = state,
        filter = ModePolicy.broadFilterOf(mode),
        sort = SortKey.PCT_DESC,
        keySalt = "mode:${mode.name}",
        retryKey = pageRetry + warmRetry,
        weights = com.ceres.ui.quant.QuantScore.weightsFor(mode),
    )
    // 调试开关（`-Ppreview.debugQuant`）：档位页与首页卡片各打一次 scan，
    // 用来钉死"卡片 326 / 详情 245"这种同刻不一致到底是数据漂移还是读了另一份快照。
    if (System.getProperty("preview.debugQuant") != null) {
        val r = snap.result
        println(
            "QDEBUG-DETAIL ${mode.name} loading=${r.loading} scanned=${r.scan.scanned} " +
                "hits=${r.scan.hits} shown=${r.scan.shown} full=${r.scan.fullScan} refined=${r.scan.refined} " +
                "source=${r.source} note=${r.note}"
        )
    }
    // R10：档位页同样要能说"这轮没取到"，不是画成 0 命中。
    // 档位页只列**本档主线**的预设；其余装进下面的折叠块（见 `ModePolicy.coreOf` 注释）。
    val presets = ModePolicy.coreOf(mode)
    val others = ModePolicy.othersOf(mode)
    var showOthers by remember(mode) { mutableStateOf(false) }
    val sorted = sortByKey(snap.result.quotes, SortKey.PCT_DESC)

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
    ) {
        stickyHeader("result-head") {
            SubPageHeader(
                title = "${mode.label} · ${mode.hold}",
                subtitle = "${mode.factors} · 看${mode.chartLabel}",
                onBack = { state.back() },
            )
            // 进度条放在**标题之后**并随标题一起粘在顶部（2026-12-16 night-a3 的 P1）：
            // 原来它在标题之上、还是普通 item，一滚就跟着走，翻到下面看不出还在跑。
            QuantProgressStrip(
                loading = System.getenv("PREVIEW_FORCE_LOADING") == "1" || snap.result.loading,
                scanned = snap.result.scan.scanned,
                hits = snap.result.scan.hits,
            )
            // R10：取数失败先报失败（与 Hub 卡片同一判据），再谈"缺哪几条轴"。
            QuantFailNotice(snap.result, pal) { pageRetry++ }
            val warmEdge = rememberWarmReadyEdge { snap.result.source == QuantSource.WARMING ||
                snap.result.source == QuantSource.NONE ||
                (snap.result.source == QuantSource.SCREEN && !snap.result.loading && snap.result.scan.hits <= 0) }
            LaunchedEffect(warmEdge) { if (warmEdge > 0) warmRetry++ }
            // r3q-02：这个门原来是 `!mode.factorsReady`（= SHORT || LONG 才 false），于是上面那条
            // LONG 分支**永远不会显示** —— 长线页对"缺 1 条依据"零解释，而中线页整段交代，

            // 长线是"已接但覆盖不到"（缺依据≠不满足），中线才是"字段没接/矩阵未就绪"。
            if (mode == QuantMode.LONG || mode == QuantMode.MID) {
                val lacking = when (mode) {
                    // 覆盖范围已在 lead 句里说过一次，这里只说"真没接的那一项"，别自重复。
                    QuantMode.LONG -> "毛利率与营收增速"
                    QuantMode.MID -> "板块共振（只有「上涨家数」近似）；派生轴（量比/距60日高/MA20 距离与斜率）在本地矩阵未就绪时按「未参与」"
                    QuantMode.SHORT, QuantMode.PICK -> ""
                }
                // 2026-12-15 改口径：这段原来写"只来自当前可用的**价格类**条件"，
                // 而三档现在都用派生/历史轴（中线 MA20/量比、长线 120 日动量、短线 20 日收益），

                val lead = if (mode == QuantMode.LONG) {
                    // 长线三条财务轴**已接**，剩下的是覆盖范围而不是"没接"：写成"还缺这些字段"

                    "「${mode.label}」的财务条件（ROE / 股息率 / 现金流÷净利）走全市场快照 + 分红表，" +
                        "覆盖不到的票记「缺依据」，既不算满足也不算不满足。还没接的是：$lacking。"
                } else {
                    "「${mode.label}」还缺这些字段：$lacking。"
                }
                Notice(
                    lead +
                        "下面的命中数按「本档当前可用的轴」判定：缺失的轴按「未参与」处理并在每行标注，" +
                        "不是判其不合格；因此它代表「本快照内满足可用条件」，不等于该档的完整结论。",
                    pal,
                )
            }
            if (mode == QuantMode.SHORT) {
                Notice(
                    SHORT_SESSION_NOTE + "。非交易时段只能按昨收快照筛，盘中增量、分笔承接这几项一律置灰不参与。",
                    pal,
                )
                // 短线档的盘中量已接（`factorsReady == true`）。**公告一票否决也已经接了**：
                // `ShortEnrich.kt:107` 每只都 `repo.announceRisk(secid)`，`ShortPool.kt:221` 走
                // `ShortRules.announceVeto`（`null` 不否决 = 规格，`avoid`/`unknown` 否决）。
                // 原来这里写「数据层有 cninfo 实现，界面尚未接」是假话（2026-12-18 R1-A q-6）。
                // 真正**口径不同**的只剩板块共振：引擎用「该股所属板块的上涨家数 ≥ 2」当门
                // （`ShortEnrich.sectorLinksOf`），比上游「同板块 ≥2 只涨幅 ≥2.2% 且成交额 ≥3 亿」弱。
                Notice(
                    "本档有一条口径是近似：板块共振要求「同板块 ≥2 只强势股」，而现有数据只有" +
                        "「该股所属板块的上涨家数 ≥ 2 只」——板块整体飘红不代表里面真有两只是强势股。" +
                        "公告风险已参与判定：拿不到风险标签的票按「未核验」处理，不进结果。",
                    pal,
                )
            }
            Spacer(Modifier.height(6.dp))
            SectionHeader("预设策略")
        }
        items(presets) { p ->
            PresetRow(p, state, mode, snap, pal)
        }
        // 其他档位的打法：显式折叠，每个都带自己的持有期。
        // 不折叠的下场已实测（2026-12-06）：长线页里排着「强势超短」「涨停回踩」，

        if (others.isNotEmpty()) {
            item("others-h") {
                Spacer(Modifier.height(2.dp))
                OsCard(Modifier.fillMaxWidth(), onClick = { showOthers = !showOthers }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "其他打法（${others.size}）",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            // 折叠时显示持有期范围；展开后每行自带持有期，这行就收成"已展开"。
                            if (showOthers) "已展开" else holdHintOf(others),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (showOthers) "⌃" else "⌄",
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "不属于「${mode.hold}」的打法，点开仍在${mode.label}档判定条件与结果",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (showOthers) {
                items(others) { p -> PresetRow(p, state, mode, snap, pal, holdNote = holdOf(p)) }
            }
        }
        item {
            Spacer(Modifier.height(4.dp))
            OsButton(
                text = "自定义筛选",
                onClick = { state.push(Route.Quant(mode = mode, panel = true, hub = false)) },
                modifier = Modifier.fillMaxWidth(),
                style = OsButtonStyle.Tonal,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "扫描面：${scanFaceOf(snap.result)} · ${atTextOf(snap)}" +
                    (snap.result.note?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // “矩阵落后几天”会不会影响派生轴判定（2026-12-18 复盘）。
            snap.result.derivedReady?.let { r ->
                Text(
                    r.line(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 三级：筛选面板
// ---------------------------------------------------------------------------

/**
 * 面板条件 → 结果页的传参方式。
 *
 * 路由只带字符串，而面板上的区间是 `FilterDraft`（滑杆的 Float 区间）；把它塞进 URL 不现实，
 * 所以面板点「查看结果」时把草稿放在这里，结果页用 `strategy == DRAFT_KEY` 取回。
 * 只在同一次进程里有效——切出去再回来会退回该档默认条件（宁可重来，也不静默用旧条件出结果）。
 */
object QuantDraftCache {
    // 2026-12-18 qshot-b B5：单槽草稿跨档串味——短线调好的条件被长线原样带进来
    // （再「保存为我的策略」就以 mode=LONG 落盘）。按档分桶，键也带档。
    private val drafts = LinkedHashMap<QuantMode, FilterDraft>()
    private val sorts = LinkedHashMap<QuantMode, SortKey>()
    const val DRAFT_KEY_PREFIX = "draft:"

    fun draft(mode: QuantMode): FilterDraft? = drafts[mode]
    fun sort(mode: QuantMode): SortKey = sorts[mode] ?: SortKey.PCT_DESC
    fun put(mode: QuantMode, draft: FilterDraft, sort: SortKey) {
        drafts[mode] = draft
        sorts[mode] = sort
    }
    fun isDraft(key: String?): Boolean = key?.startsWith(DRAFT_KEY_PREFIX) == true
    fun key(mode: QuantMode): String = DRAFT_KEY_PREFIX + mode.name
}

@Composable
fun QuantPanelScreen(state: AppState, mode: QuantMode) {
    val pal = Pal.current
    var draft by remember(mode) { mutableStateOf(QuantDraftCache.draft(mode) ?: FilterDraft()) }
    var sort by remember(mode) { mutableStateOf(QuantDraftCache.sort(mode)) }
    // R10：失败后重试（面板与 Hub 同一套路）。
    var pageRetry by remember(mode) { mutableIntStateOf(0) }
    var warmRetry by remember(mode) { mutableIntStateOf(0) }

    // 预估命中用「本次宽条件快照」当样本：面板每拖一格都去跑一次全市场是不现实的，

    val snap = rememberSnapshot(
        state = state,
        filter = ModePolicy.broadFilterOf(mode),
        sort = sort,
        keySalt = "panel:${mode.name}",
        retryKey = pageRetry + warmRetry,
        weights = com.ceres.ui.quant.QuantScore.weightsFor(mode),
    )
    val sample = sortByKey(snap.result.quotes, sort)
    val draftFilter = draft.toFilter(limit = 60)
    val estimated = sample.count { it.matches(draftFilter) }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 110.dp),
    ) {
        item {
            SubPageHeader(
                title = "${mode.label} · 自定义筛选",
                // r5-01：三处口径统一 —— 试算**在本档候选里跑、含本档条件**，结果页**不含本档轴**。
                subtitle = "调完条件看试算（在本档候选里跑），再保存成我的策略",
                onBack = { state.back() },
            )
        }
        // R10：取数失败时先说失败，别让"0 只候选"被读成"这档没货"。
        item { QuantFailNotice(snap.result, pal) { pageRetry++ } }
        item {
            val warmEdge = rememberWarmReadyEdge { snap.result.source == QuantSource.WARMING ||
                snap.result.source == QuantSource.NONE ||
                (snap.result.source == QuantSource.SCREEN && !snap.result.loading && snap.result.scan.hits <= 0) }
            LaunchedEffect(warmEdge) { if (warmEdge > 0) warmRetry++ }
        }
        item {
            RangeRow("涨跌幅（%）", draft.pctRange, FilterDraft.PCT_MIN..FilterDraft.PCT_MAX) {
                draft = draft.copy(minPct = it.start, maxPct = it.endInclusive)
            }
            RangeRow("换手率（%）", draft.turnoverRange, FilterDraft.TURNOVER_MIN..FilterDraft.TURNOVER_MAX) {
                draft = draft.copy(minTurnover = it.start, maxTurnover = it.endInclusive)
            }
            RangeRow("市盈率（PE，0–100 为不限）", draft.peRange, FilterDraft.PE_MIN..FilterDraft.PE_MAX) {
                draft = draft.copy(minPe = it.start, maxPe = it.endInclusive)
            }
            RangeRow(
                "市值（亿）",
                draft.minCapYi..draft.maxCapYi,
                FilterDraft.CAP_MIN_YI..FilterDraft.CAP_MAX_YI,
            ) {
                draft = draft.copy(minCapYi = it.start, maxCapYi = it.endInclusive)
            }
            // 成交额（亿元）：`FilterDraft.minAmountYi` 一直有这个字段、`toFilter` 也一直往
            // `ScreenFilter.minAmount` 传，**但界面从来没给过滑杆**——于是自定义筛选里
            // 「成交额>5 亿」这类最常用的流动性门槛在面板上根本设不出来，

            RangeRow(
                "成交额（亿）",
                draft.minAmountYi..FilterDraft.AMOUNT_MAX_YI,
                FilterDraft.AMOUNT_MIN_YI..FilterDraft.AMOUNT_MAX_YI,
            ) {
                draft = draft.copy(minAmountYi = it.start)
            }
        }
        if (mode == QuantMode.SHORT) {
            item {
                // 短线专属的盘中项：现在算不了，就必须画出来并写清"为什么算不了"，

                // 八行灰格子压成一行（2026-12-06 出图实测：8 个「不可用」横条吃掉半屏，

                // 缺什么仍然要说全，只是改成**可展开**：默认一行给总数 + 前 3 个，
                // 点开才铺开全部 8 行。
                SectionHeader("盘中项")
                var showSession by remember(mode) { mutableStateOf(false) }
                OsCard(Modifier.fillMaxWidth(), onClick = { showSession = !showSession }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${SESSION_KEYS.size} 条盘中条件本快照判不了",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (showSession) "收起" else SESSION_KEYS.take(3).joinToString(" · ") + " 等",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (showSession) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            if (showSession) "⌃" else "⌄",
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (showSession) {
                        Spacer(Modifier.height(6.dp))
                        SESSION_KEYS.forEach { k -> DisabledRow(k, pal) }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "这些要盘中逐笔/资金流数据，本轮快照里没有；它们**不参与**判定，" +
                                "不会悄悄按 0 计进分母。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        item {
            // r3q-01：这个数字以前叫「预估命中」，而它与点「查看结果」得到的**不是同一套条件**：
            // 试算 = 本档宽条件快照 ∩ 面板草稿（所以长线档印 9/9 只），查看结果 = 只带面板这 5 条

            // 本轮选择**显式披露 + 改名**（而不是偷偷统一）：真要"条件同源"，得先给面板补上本档轴

            // r5-01：标题原写「按面板条件试算（不含本档轴）」——而实现（`:841-843`）恰恰是
            // 「本档宽条件快照 ∩ 面板草稿」，**含**本档轴；不含的是结果页。标题必须说"含"。
            SectionHeader("本档候选里按面板条件试算（查看结果不含本档轴）")
            OsCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        if (snap.result.loading) "…" else "$estimated 只",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = pal.accent,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "/ ${sample.size} 只候选",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 5.dp),
                    )
                }
                Spacer(Modifier.height(4.dp))
                // 口径必须写全（2026-12-06）：原来写"基于本次查询命中的 N 只候选"，
                // 那句里的 "命中" 会让人以为 N 是**全市场命中数**，而 N 其实是本档宽条件的
                // 快照行数（`snap.result.quotes`，可能只有 16 只）。一个"约 1 只"印在
                // 16 只样本上，等于当众宣布"全市场只有 1 只能选中"。
                Text(
                    // 不在括号里再套「（取样，非全市场）」（2026-12-18 qshot-b B7 括号套括号）。
                    "在 ${sample.size} 只本档候选里试算 —— ${scanFaceOf(snap.result)} —— " +
                        "只是预演，不是全市场结论。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    // r5-01/r5-04：同一件事只说一次、且方向写对。原来「这 5 条」三处硬编码，
                    // 等面板补上本档轴控件（r3q-11）后必成错话 → 改成常量；
                    // 「不限＝不参与重跑」也是反的：不限本就不构成条件，写成"不参与重跑"会被读成
                    // "这些轴到结果页全放行"。真相是"这条没加条件"。
                    "两边条件不同源：试算 = 本档条件 + 面板上已设的那几条（面板共 $PANEL_AXIS_COUNT 条滑杆）；" +
                        "点「查看结果」只带面板上已设的条目，本档轴（${modeAxesNote(mode)}）不参与重跑。" +
                        "滑杆拖到「不限」等于这条没加条件。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 面板仍可"查看结果"——那条路径不依赖任何持久化，条件经 QuantDraftCache 按档直接带过去。
            Spacer(Modifier.height(12.dp))
            OsButton(
                text = "查看结果",
                onClick = {
                    QuantDraftCache.put(mode, draft, sort)
                    state.push(
                        Route.Quant(mode = mode, strategy = QuantDraftCache.key(mode), hub = false),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 区间滑杆一行：标题 + 当前区间 + 滑杆。 */
@Composable
private fun RangeRow(
    label: String,
    range: ClosedFloatingPointRange<Float>,
    bounds: ClosedFloatingPointRange<Float>,
    onChange: (ClosedFloatingPointRange<Float>) -> Unit,
) {
    val pal = Pal.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            // 两端都在边界 = 这条条件**根本没生效**，必须直接说「不限」。

            // 以为已经设了条件（出图实测，4 条滑杆全是这个形状）。
            val noLower = range.start <= bounds.start + 0.001f
            val noUpper = range.endInclusive >= bounds.endInclusive - 0.001f
            Text(
                when {
                    noLower && noUpper -> "不限"
                    noLower -> "≤ ${fmtRange(range.endInclusive)}"
                    noUpper -> "≥ ${fmtRange(range.start)}"
                    else -> "${fmtRange(range.start)} – ${fmtRange(range.endInclusive)}"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (noLower && noUpper) MaterialTheme.colorScheme.onSurfaceVariant else pal.accent,
            )
        }
        RangeSlider(
            value = range.start..range.endInclusive,
            onValueChange = { onChange(it) },
            valueRange = bounds,
            // 与 QuantScreen 的 RangeCond 同一口径：补一句人话给读屏。
            modifier = Modifier.semantics {
                stateDescription = "$label " +
                    (if (range.start <= bounds.start) "不限" else fmtRange(range.start)) +
                    " – " +
                    (if (range.endInclusive >= bounds.endInclusive) "不限" else fmtRange(range.endInclusive))
            },
            colors = androidx.compose.material3.SliderDefaults.colors(
                activeTrackColor = pal.accent.copy(alpha = 0.35f),
                inactiveTrackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f),
                thumbColor = pal.accent,
            ),
        )
    }
}

private fun fmtRange(v: Float): String =
    if (v == v.toInt().toFloat()) v.toInt().toString() else String.format(java.util.Locale.US, "%.1f", v)

/** 短线盘中项：置灰一行 + 说明。 */
@Composable
private fun DisabledRow(label_: String, pal: com.ceres.ui.theme.StockPalette) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(14.dp).clip(RoundedCornerShape(3.dp))
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f)),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            label_,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        )
        Spacer(Modifier.weight(1f))
        Text("不可用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---------------------------------------------------------------------------
// 四级：结果页
// ---------------------------------------------------------------------------

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
fun QuantResultScreen(state: AppState, mode: QuantMode, strategyId: String?) {
    val pal = Pal.current
    val saved = strategyId?.removePrefix("saved:")?.let { name ->
        MyStrategies.list().firstOrNull { it.name == name }
    }
    val preset = strategyId?.takeIf { !it.startsWith("saved:") && !QuantDraftCache.isDraft(it) }
        ?.let { id -> ModePolicy.presetsOf(mode).firstOrNull { it.id == id } }
    val draft = if (QuantDraftCache.isDraft(strategyId)) QuantDraftCache.draft(mode) else null
    // "broad" = 本档宽条件（不挂任何预设）：离屏预览要一张"有行可看"的结果页，
    // 而预设在小样本上经常命中 0（那是真实的 0，不许为了截图放松条件）；真机上它是从档位页
    // 「扫描面」那行文字点进来的入口，口径一样。
    val broadOnly = strategyId == "broad"
    val filter = when {
        saved != null -> saved.draft.toFilter(limit = 60)
        preset != null -> preset.filter
        draft != null -> draft.toFilter(limit = 60)
        else -> ModePolicy.broadFilterOf(mode)
    }
    val sort = saved?.sort ?: preset?.sortBy ?: if (draft != null) QuantDraftCache.sort(mode) else SortKey.PCT_DESC
    var sortBy by remember(strategyId, mode) { mutableStateOf(sort) }
    // 「我的自选」这一档**只扫自选池**（R1-A q-1）：`Strategy.kt` 的 desc 承诺"不扫全市场，只把自选池
    // 按同一套条件过一遍"，而 `ScreenFilter` 里没有候选集合字段（数据层 Model.kt 不该被 UI 塞字段），
    // 于是这一档原来直传空条件 → `screenEx` 扫全市场，`limit=200` 还按涨幅取前 200。
    // 现在显式给候选集，走 `repo.quotes(watchlist)` + 同一条富条件判定（`loadQuantUniverse`）。
    val watchUniverse = if (preset?.id == "watchlist") state.watchlist.toList() else null
    // "补这一批"的反馈（就绪度行下方的按钮）；用局部状态而不是全局缓存：它只解释这一次点击。
    val kickScope = rememberCoroutineScope()
    var derivedMsg by remember(strategyId, mode) { mutableStateOf<String?>(null) }
    // R10：失败后重试（结果页与 Hub 同一套路）。
    var pageRetry by remember(strategyId, mode) { mutableIntStateOf(0) }
    var warmRetry by remember(strategyId, mode) { mutableIntStateOf(0) }

    // 打分权重必须是**本档**的（2026-12-17 live 出图抓到）：这里原来落到 rememberSnapshot 的
    // 默认 `QuantScore.MID`，于是长线结果页印「评分：中线权重」、短线结果页也印「中线权重」——
    // 条件是本档的、权重是别档的，分数与排序都错档（`quant-result-long` 实测）。
    val snap = rememberSnapshot(
        state = state,
        filter = filter,
        sort = sortBy,
        keySalt = "res:${mode.name}:$strategyId",
        retryKey = pageRetry + warmRetry,
        weights = com.ceres.ui.quant.QuantScore.weightsFor(mode),
        universe = watchUniverse,
    )

    // ── 板块维度（1.9.49）：只在某个板块内筛。纯集合运算在 ui/quant/BoardScope.kt，
    // 这里只负责"取板块列表 / 取成分股 / 把交代写进抬头"。

    // 原来只取 `boards(INDUSTRY, 12)`，于是一屏只有 12 个行业、概念/地区根本没有入口，
    // 想"只看半导体"得因为它恰好在前 12 名里。上限按各源单次能力给：
    // 行业 ~90、概念 400+、地区 31，取 500 一把梭（东财 clist 单页上限实测 100，
    // 数据层内部会翻页/合并，这里传的是"想要多少"）。
    var boardKind by remember(strategyId, mode) {
        mutableStateOf(com.ceres.data.BoardKind.INDUSTRY)
    }

    val marketKey = state.market
    val boards = rememberData("quant:boards:$marketKey:${boardKind.name}", emptyList<com.ceres.data.Board>()) {
        state.repo.boards(boardKind, 500)
    }
    var boardCode by remember(strategyId, mode) { mutableStateOf("") }
    // 成分股上限取 500（原来是 60）：半导体/银行这类板块成分股上百，

    val BOARD_CONS_LIMIT = 500
    val boardCons = rememberDataState("quant:board-cons:$marketKey:$boardCode", emptyList<Quote>()) {
        if (boardCode.isEmpty()) Result.Ok(emptyList<Quote>())
        else state.repo.constituents(boardCode, BOARD_CONS_LIMIT)
    }
    val boardScope = BoardScope(
        code = boardCode,
        name = boards.firstOrNull { it.code == boardCode }?.name.orEmpty(),
        secids = boardCons.value.map { it.secid }.toSet(),
        // 加载中不许过滤（否则会因"成分股还没到"把结果全灭，页面闪一下"没有符合条件的票"）
        loaded = boardCode.isEmpty() || !boardCons.loading,
        error = boardCons.error,
    )
    val beforeScope = snap.result.quotes.filter { it.isTradableStock(filter.suspended) }
    val rows = beforeScope.withinScope(boardScope)
    // 短线档的「命中理由」不由页面拼，而是问引擎（ShortPool）：它才知道哪几条达标、哪几条缺数据。
    // **盘中项是真去取的**（`enrichShort`：flowSnapshot 取六项资金、Quote.high 算回落、
    // boardsOf 的 upCount 算板块联动）。以前这里传 `emptyMap()`，于是每一行都必然缺 8 项 ——


    val enrichKey = remember(rows, mode) { "${rows.size}:${rows.firstOrNull()?.secid}:${rows.lastOrNull()?.secid}" }
    val emptyEnrich = com.ceres.ui.quant.ShortEnrichment(emptyMap(), 0, 0, 0, null)
    val enrich = rememberData(enrichKey, emptyEnrich) {
        if (mode != QuantMode.SHORT) com.ceres.data.Result.Ok(emptyEnrich)
        else com.ceres.data.Result.Ok(com.ceres.ui.quant.enrichShort(state.repo, rows))
    }
    val signals = enrich.signals
    // `signals` 空有两种语义（R1-A q-7）：①这一轮根本没有候选（rows 本来就空）②候选都进了补齐
    // 但**全因缺数据被剔掉**（`dropped == considered > 0`）。旧代码只判 `isNotEmpty`，第二种
    // 直接回退成 `rows` → 全批被剔除却显示成"全都命中"，抬头还印 `scanHits`，与同屏
    // 「N 只因缺数据未列入结果」互相拆台。这里把两种分开：全缺时列表留空，走下面
    // 「本轮无可用候选」空态（"判不了"不是"没有符合条件的票"）。
    val shortAllDropped = mode == QuantMode.SHORT && signals.isEmpty() && enrich.dropped > 0
    val keptRows = when {
        mode != QuantMode.SHORT -> rows
        shortAllDropped -> emptyList()
        signals.isNotEmpty() -> rows.filter { it.secid in signals }
        else -> rows
    }
    val title = saved?.name ?: preset?.name ?: if (broadOnly) "本档宽条件" else "自定义条件"
    // 富条件命中（score/reasons/missing）由判定层产出，页面只负责显示；旧口径时这里为空，行内退回字段摘要。
    val hitsBySecid = remember(snap.result) { snap.result.hits.associateBy { it.quote.secid } }


    // 这一批**共同**缺哪几条依据（≥80% 的命中行都缺同一项）：抬头要写出来，

    val batchMissing = remember(hitsBySecid, keptRows) {
        if (keptRows.isEmpty()) emptyList()
        else hitsBySecid.values
            .map { it.missing.toSet() }
            .let { sets ->
                if (sets.isEmpty()) emptySet()
                else sets.reduce { a, b -> a intersect b }
            }
            .toList()
    }
    val scanHits = snap.result.scan.hits
    // 短线档：补齐只覆盖前 `enrich.considered` 只，其中 `keptRows.size` 只过了"缺数据"这一关。
    // `beyondCap > 0` 时这个数只是"已判部分"的命中数，抬头必须一起写出来（不许省略）。
    val shortHits = keptRows.size
    val shortJudged = enrich.considered
    val shortBeyond = enrich.beyondCap
    // 只要补齐真的跑过（`considered > 0`），抬头就该用**这一层**的命中数（含"全缺=0"）：
    // 旧写法在"全批缺数据"时会退回 `scanHits`，那是扫描面的命中数，正好把 0 吹成 N。
    val hitTotal = if (mode == QuantMode.SHORT && enrich.considered > 0) shortHits else scanHits
    // 样本态不许写「命中 0 只」当结论（2026-12-18 diag 实测）：榜单降级只覆盖 20 只样本，

    val sampleOnly = !snap.result.scan.fullScan && snap.result.scan.scanned > 0
    val hitText = if (shortAllDropped) {
        // 全批剔除：这是"判不了"，不是"没有符合条件的票"（R1-A q-7）。
        "本轮无可用候选（已判 $shortJudged 只，盘口/板块数据全缺，未参与判定）"
    } else if (snap.result.financeBlocked && hitTotal <= 0) {
        // G-03：财务未备齐且条件用了财务/估值轴 → 不伪造「命中 0 只」。
        "财务未备齐（行情已扫 ${snap.result.scan.scanned} 只，命中未判定）"
    } else if (sampleOnly) {
        "样本内命中 $hitTotal 只（只判了 ${snap.result.scan.scanned} 只，不是全市场）"
    } else if (mode == QuantMode.SHORT && shortBeyond > 0) {
        // 关键：分母写在数字里，不让读者把"24 只里命中 12 只"读成"全市场命中 12 只"。
        "命中 $shortHits 只（仅已判 $shortJudged 只，另有 $shortBeyond 只未补齐盘口）"
    } else {
        "命中 $hitTotal 只"
    }
    val shownCount = keptRows.size

    // 只有**这一条链路**（`loadQuant` → 旧轴筛 → `applyRich` → 短线 `enrichShort`）跑完的
    // `hitTotal` 才是卡片该印的数。它的三个分量在别处都拿不到：富条件判据在 `Screening`、
    // 财务/资金二次确认在 `applyRich`、短线"缺数据不进结果"在 `enrichShort`。
    // 所以卡片不再自己数，改成读这里回填的值；没跑过就写"点开看扫描结果"。
    // 只对**预设**回填：自定义草稿/本档宽条件没有稳定的 id，卡片上也没有它们的入口。
    // 短线档**被截断时一律不记录**：`shortBeyond > 0` 说明还有票根本没判过，此时任何一个
    // 数字都只是"已判部分"的结论，拿它回填卡片就是把半截答案印成完整答案。
    // 宁可让卡片继续写「点开看扫描结果」，也不给一个注定被误读的数。
    // 榜单降级（`source == RANK`）**一律不回填卡片**（2026-12-14）：样本只有 20 只，
    // 任何命中数都只是"样本里的结论"，回填到卡片就成了"这一档的结论"——

    val canRecord = (mode != QuantMode.SHORT || shortBeyond == 0) &&
        snap.result.source != com.ceres.ui.quant.QuantSource.NONE &&
        // G-03：财务未备齐且 0 命中时不可回填卡片（会把「未判定」固化成「0」）。
        !(snap.result.financeBlocked && hitTotal <= 0)
    LaunchedEffect(hitTotal, snap.result.loading, preset?.id, saved?.name, canRecord) {
        if (snap.result.loading || !canRecord) return@LaunchedEffect
        val id = preset?.id ?: saved?.name?.let { "saved:$it" } ?: return@LaunchedEffect
        QuantSnapshots.record(
            mode = mode,
            strategyId = id,
            hits = hitTotal,
            scanned = snap.result.scan.scanned,
            fullScan = snap.result.scan.fullScan,
            today = MarketClock.todayKey(),
        )
    }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
    ) {
        stickyHeader("result-head") {
            SubPageHeader(
                title = "${mode.label} · $title",
                subtitle = filter.summary(),
                onBack = { state.back() },
            )
            // 进度条在标题之后（night-a3 P1）：原来它在标题之上且是普通 item，滚一下就跟走。
            QuantProgressStrip(
                loading = System.getenv("PREVIEW_FORCE_LOADING") == "1" || snap.result.loading,
                scanned = snap.result.scan.scanned,
                hits = snap.result.scan.hits,
            )
            // r3q-02：这里原来也挂在 `!mode.factorsReady` 上 —— 于是**只有中线页**会印这段
            // 财务条件说明，而中线档根本不设财务条件（`broadFilterOf(MID)` 只有趋势四轴）；
            // 真正设了 ROE/股息/现金流的长线页反而一句不说。判据改成"这条 filter 里有没有财务条件"。
            val hasFinancialConds =
                filter.roe != null || filter.dividendYield != null || filter.ocfToProfit != null
            if (hasFinancialConds) {
                Notice(
                    // 2026-12-16 改：ROE / 现金流走**全市场快照**（一次翻页），股息率走**全市场分红表**
                    // （最近两个年度），两者都不再受"只核对 12 只"的限制；只剩"逐只财报详情"这一档
                    // 还有预算（12 只 × 3 秒），它只用来补个别票的细项。文案必须跟着口径改，

                    "「${mode.label}」的财务条件（ROE / 股息率 / 现金流）走全市场快照 + 分红表，" +
                        "覆盖不到的票记「缺依据」，既不算满足也不算不满足。",
                    pal,
                )
            }
            if (mode == QuantMode.SHORT) {
                // 交代现在来自实测：补齐了多少只、筛掉多少只、为什么（缺盘口 / 缺板块）。
                // `note == null` 有两种含义：①全都补齐了 ②这一轮没有候选进补齐。
                // 空批次时印"都已取到"是假话（2026-12-18 qshot-a 实测：0 命中页六项一个都没发）。
                Notice(
                    com.ceres.ui.quant.ShortRules.NOT_ADVICE +
                        (enrich.note?.let { "；$it" }
                            ?: if (enrich.considered > 0) "；本轮盘口六项与板块联动都已取到"
                            // r8q-04：原来写「本轮没有候选进入盘口补齐（0 只）」，
                            // 与同屏「命中 44 只」并排 → 读成"44 只都没进结果"。
                            // 真相是"44 只的命中**没有一只**被判过盘口"。带分母、带原因。
                            else if (hitTotal > 0) "；命中的 $hitTotal 只本轮一只都没进入盘口补齐（补齐批次为 0），" +
                                "所以这 $hitTotal 只**未判盘口/板块**，命中数不含这两项"
                            else "；本轮没有候选进入盘口补齐（0 只），不涉及盘口/板块取数"),
                    pal,
                )
            }
            // T-069：档位只决定预设出现在哪一页，**条件与排序都不随档位变**。
            // 不说明的话，"长线档里点开强势超短"与"短线档里点开强势超短"结果一模一样，
            // 会被读成"三档没区别"（这正是 2026-12-11 审计记的那条）。
            preset?.let { p ->
                ModePolicy.presetTierNote(mode, p)?.let { Notice(it, pal) }
            }
            // R10：取数失败就先说失败，再谈命中（否则抬头会印「命中 0 只」而来源写着"无数据"）。
            QuantFailNotice(snap.result, pal) { pageRetry++ }
            val warmEdge = rememberWarmReadyEdge { snap.result.source == QuantSource.WARMING ||
                snap.result.source == QuantSource.NONE ||
                (snap.result.source == QuantSource.SCREEN && !snap.result.loading && snap.result.scan.hits <= 0) }
            LaunchedEffect(warmEdge) { if (warmEdge > 0) warmRetry++ }
            ResultHeader(
                loading = snap.result.loading,
                hitText = hitText,
                shownText = if (hitTotal > shownCount && shownCount > 0) "显示前 $shownCount 只" else "",
                thinBasisKeys = batchMissing,
                scanText = if (snap.result.scan.scanned <= 0) "扫描面 —" else snap.result.scan.scanOnlyText(),
                atText = atTextOf(snap),
                sourceText = sourceLine(snap.result, snap.error),
                // G-03：首扫中把「全市场首扫中：<phase> <done>/<total> <unit>」写进抬头。
                warmingText = snap.result.note?.takeIf {
                    snap.result.source == QuantSource.WARMING && it.isNotBlank()
                }?.let { if (it.startsWith("全市场首扫中")) it else "全市场首扫中：$it" },
                // 主力/5 分钟这类"每只都要打一次接口"的条件只在前 K 只上确认过，
                // 不写清就会让读者以为所有命中都验过资金条件。
                confirmText = snap.result.confirmNote,
                derived = snap.result.scan.derived,
                derivedLine = snap.result.derivedReady?.takeIf { !it.ready }?.line(),
                onKickDerived = if (snap.result.derivedReady?.ready == false) {
                    {
                        kickScope.launch {
                            derivedMsg = when (val r = state.repo.derivedRebuild()) {
                                is com.ceres.data.Result.Ok -> r.value
                                is com.ceres.data.Result.Err -> r.message
                            }
                        }
                    }
                } else null,
            )
            derivedMsg?.let { Notice(it, pal) }
            // 「AI 归纳这批」（T-022）：对**当前显示的这一批命中**做分析。
            // 只在有行时出现 —— 空列表进去只会跑出一份「什么都没命中」的报告。

            // 与分析页标的表不一致就等于"算的不是你看到的"。
            if (keptRows.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                com.ceres.ui.component.OsButton(
                    // 命中 18 只、AI 只取 12 只时必须把这层截断说出来（2026-12-14）：
                    // 旧文案只印「AI 归纳这批（12 只）」，读者会以为"命中就是 12 只"。
                    text = run {
                        val cap = com.ceres.ui.analysis.AnalysisSettings.maxTargets()
                        if (keptRows.size > cap) "AI 归纳这批（命中 ${keptRows.size} 只里的前 $cap 只）"
                        else "AI 归纳这批（${keptRows.size} 只）"
                    },
                    onClick = {
                        state.push(
                            com.ceres.ui.Route.Analysis(
                                scope = com.ceres.ui.analysis.AnalysisScope.QUANT,
                                quantSecids = keptRows.map { it.secid },
                            ),
                        )
                    },
                    style = com.ceres.ui.component.OsButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // 板块维度：先选"行业/概念/地区"，再在该类里选具体板块。
            // 一行放不下几十个板块，所以用横向滚动；两类都按涨幅排序（数据层已排序），

            // 板块与排序**并成一行**，且板块默认收起（2026-12-06）：
            // 原来是「类别一行 + 板块名一行（500 个名字横向滚动）+ 排序一行」共三行 chip，

            // 现在：平时只有「板块：全部」+ 排序 chip；点开才铺类别与板块名。
            val boardExpanded = remember(strategyId, mode) { mutableStateOf(boardCode.isNotEmpty()) }
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OsChip(
                    text = if (boardCode.isEmpty()) "板块：全部" else "板块：" + boardScope.name.ifBlank { "已选" },
                    selected = boardCode.isNotEmpty(),
                    onClick = { boardExpanded.value = !boardExpanded.value },
                )
                if (boardExpanded.value) {
                    listOf(
                        com.ceres.data.BoardKind.INDUSTRY to "行业",
                        com.ceres.data.BoardKind.CONCEPT to "概念",
                        com.ceres.data.BoardKind.REGION to "地区",
                    ).forEach { (k, label) ->
                        OsChip(text = label, selected = boardKind == k, onClick = {
                            if (boardKind != k) {
                                boardKind = k
                                boardCode = ""   // 换类必须清掉已选板块，否则会拿上一类的代码去取成分股
                            }
                        })
                    }
                    OsChip(text = "全部板块", selected = boardCode.isEmpty(), onClick = { boardCode = "" })
                    boards.forEach { b ->
                        OsChip(text = b.name, selected = boardCode == b.code, onClick = {
                            boardCode = if (boardCode == b.code) "" else b.code
                        })
                    }
                }
                Spacer(Modifier.width(8.dp))
                // 排序也并到这一行（原来是独立一行 9 个 chip；"按什么排"是次要操作）。
                SortKey.entries.forEach { k ->
                    OsChip(text = k.label, selected = sortBy == k, onClick = { sortBy = k })
                }
            }
            if (boards.isEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    // 「可能不提供」是含糊话：港美期货是**确定**没有行业板块（`boards()` 恒 Err），
                    // A 股才是"这一轮没取到"。两种说法分开，别让 A 股的偶发失败也读成能力缺失。
                    if (state.market == com.ceres.ui.Markets.CN) {
                        "板块列表这次没取到，这一轮未按板块过滤（可以稍后再看，筛选本身不受影响）。"
                    } else {
                        "该市场没有行业板块（港股/美股/期货的免费通道都不提供板块成分），所以这里没有板块可选。"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 板块过滤的交代：三种结局三句话（未选/取不到/交集为空），都在 BoardScope.scopeNote 里定死
            scopeNote(boardScope, rows.size, beforeScope.size)?.let { note ->
                Spacer(Modifier.height(4.dp))
                Text(note, style = MaterialTheme.typography.labelSmall, color = pal.flat)
            }
            Spacer(Modifier.height(8.dp))
            if (keptRows.isEmpty() && !snap.result.loading) {
                // 「没有符合条件的标的」是**跑过了、扫到了、没命中**才成立的说法。
                // 港美/期货根本没有筛选与榜单这两条腿（`QuantResult.capabilityMissing`）——
                // 印上面那句等于宣称"扫完了 0 命中"，是假陈述（2026-11-28 T1）。
                if (snap.result.capabilityMissing) {
                    com.ceres.ui.component.CapabilityNote(
                        title = "该市场不支持条件筛选",
                        detail = "筛选接口与榜单降级都只有 A 股有数据源；港美与期货这一页没有可扫的标的池，" +
                            "所以这里不列股票、也不显示「0 命中」。看这两个市场请回自选/行情页。",
                        compact = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                } else {
                    Text(
                        if (snap.result.financeBlocked) {
                            // G-03：财务未备齐且条件用了财务/估值轴 → 不是「没有符合条件的标的」。
                            "行情已扫过（${snap.result.scan.scanned} 只），但财务/估值轴没备齐，" +
                                "当前条件里的财务/估值项没参与判定 —— 这里不写「0 命中」：" +
                                "不能确定是没有符合条件的标的，还是财务数据这一轮没取到。"
                        } else if (shortAllDropped) {
                            // 全批被「缺数据」剔除 ≠ 0 命中：说清是判不了，并点名缺的是哪两条腿。
                            // r5-03：这句里的"（逐笔资金 1 只、板块归属 1 只）"与顶部通知（`enrich.note`）
                            // 是同一句话，同屏出现两次；而且外层已有「（…）」，再套一层就是括号套括号。
                            // 明细只在顶条说一次，这里只留结论。
                            "这一轮有 ${enrich.considered} 只候选，但盘口六项 / 板块归属没取到，" +
                                "按「缺数据不列入结果」全部剔除 —— 不是它们不满足条件，是判不了。"
                        } else if (snap.result.scan.fullScan && snap.result.scan.scanned > 0) {
                            // 全市场扫过、0 命中：不许再说"可能只覆盖了样本"（2026-12-18 实跑：
                            // 抬头写「已扫 5587 只（全市场）」、正文却写"样本"，自相矛盾）。
                            if (batchMissing.isNotEmpty() || snap.result.note?.contains("缺") == true) {
                                "全市场都扫过（${snap.result.scan.scanned} 只），但没有一只满足全部条件；" +
                                    "其中「缺 N 项」的票是没拿到数据、未参与判断——不是它们不满足，是判不了。"
                            } else {
                                "全市场都扫过（${snap.result.scan.scanned} 只），没有一只同时满足这些条件。"
                            }
                        } else {
                            "没有符合条件的标的。可能原因：条件太严、快照只覆盖了样本（见上方扫描面），或数据源这一轮没给数据。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                    )

                    // 出路按「代价从低到高」排三档，而且每档都说清它要花多久：
                    //   ① 放宽成「本档宽条件」（同一份快照，纯内存过滤，秒出）
                    //   ② 换同档另一个预设（也走快照，但换判据族，可能正好有你想要的那类票）
                    //   ③ 自己调条件（会重新扫一次，最慢，但最自由）
                    // 不写"稍后重试"这种空话：重试同一组过严的条件不会有新结果。
                    Text(
                        "换个口径再看（都不用重扫全市场）：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OsChip(
                            text = "本档宽条件",
                            selected = false,
                            onClick = {
                                state.push(Route.Quant(mode = mode, strategy = "broad", hub = false))
                            },
                        )
                        // 同档其余预设：只列 4 个，多了这行就变成第二条预设列表。
                        ModePolicy.presetsOf(mode)
                            .filter { it.id != preset?.id }
                            .take(4)
                            .forEach { p ->
                                OsChip(
                                    text = p.name,
                                    selected = false,
                                    onClick = {
                                        state.push(Route.Quant(mode = mode, strategy = p.id, hub = false))
                                    },
                                )
                            }
                        OsChip(
                            text = "改条件…",
                            selected = false,
                            onClick = {
                                state.push(Route.Quant(mode = mode, panel = true, hub = false))
                            },
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        // v2 评分口径（2026-12-14）：分数是**相对这一批**的横截面分，不写清批大小与覆盖，
        // 同一个 87 分在 6 只和 5000 只里含义完全不同（那是"看着是数字其实说谎"）。
        // 只拿**真有分**的那只做样例；一只都没分时整段不印（2026-12-18 qshot-a：
        // 6 只全「评分 —」却印「本批实际权重…」，把一行的权重说成整批的）。
        snap.result.scores.values.firstOrNull { it.total != null }?.let { sc ->
            val aiJudged = snap.result.aiVerdicts.values.count { it.score != null }
            val aiSplit = snap.result.aiVerdicts.values.count { v ->
                val s0 = snap.result.scores[v.secid]?.total
                v.score != null && s0 != null && kotlin.math.abs(s0 - v.score!!) >= 20.0
            }
            val aiText = if (snap.result.aiVerdicts.isEmpty()) "" else
                " · AI 研判 $aiJudged 只" + if (aiSplit > 0) "（与规则分歧 ≥20 的 $aiSplit 只）" else ""
            // 权重自证（2026-12-14 实盘审计）：声明权重里有、但本批没人有值的族必须点名。
            // 不点名的话，长线档看起来"估值占三成"，实际是动量+趋势+量能+波动四族在排。
            val wDeclared = com.ceres.ui.quant.QuantScore.weightsFor(mode)
            val wLine = com.ceres.ui.quant.QuantScore.weightGovernanceLine(wDeclared, sc.effectiveWeights)
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Text(
                        "评分：${snap.result.weightsLabel}权重 · 相对本批 ${snap.result.scores.size} 只 · " +
                            com.ceres.ui.quant.QuantScore.coverageLine(sc) + aiText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    // 权重行只在这批**真的按因子权重算过**时才有意义：旧轴打分（已判 3 项·评分 86）
                    // 的 effectiveWeights 为空，再印「本批实际权重：无（…无数据源）」就与上面那行分数
                    // 自相矛盾（2026-12-18 出图实测）。
                    if (wLine.isNotEmpty() && sc.effectiveWeights.isNotEmpty()) {
                        Text(
                            wLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                }
            }
        }

        items(keptRows) { q ->
            ResultRow(
                q = q, mode = mode, filter = filter, signal = signals[q.secid],
                // 富条件命中（score/reasons/missing）由判定层产出，页面只负责显示；
                // 旧口径（没有富轴）时这里是 null，行内退回字段摘要。
                hit = hitsBySecid[q.secid],
                // v2 评分（相对本批的横截面分）：页面只读结果，不另算一份（同 QuantV2WiringProbe 的判据）。
                v2 = snap.result.scores[q.secid],
                // 推进入口必须走 openSecurity：它是唯一会记下"同组列表"的入口（左右滑动切票 + 图表预热都靠它）。
                // 这里直接 push 过一次，表现就是"量化点进去和自选点进去不像同一个页面"（不能滑、图表先空一屏）。
                onClick = { state.openSecurity(q.secid, q.name, keptRows.map { it.secid to it.name }) },
            )
        }
    }
}

// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------

/**
 * 双池交集屏：**超短池 ∩ 趋势确认池**，外加「准交集」（趋势侧恰好差 1 项）。
 *
 * 三块必须都在（少一块就会被读成"筛过了"）：
 * 1. 抬头：候选几只、交集几只、准交集几只，以及**共振未参与判定**这句话；
 * 2. 交集列表：每行带超短池/趋势池的逐条结论，可展开看差哪一项；
 * 3. 准交集列表：**单列**，且写明"准交集不是可买"。
 */
@Composable
fun QuantDualPoolScreen(state: AppState) {
    val pal = Pal.current
    val empty = com.ceres.ui.quant.DualPoolOutcome.EMPTY_OUTCOME
    // 出图时把定格样张当首帧初值：`rememberData` 的首帧永远是 `initial`，
    // 而离屏渲染只跑 20 帧，协程那一轮不一定来得及回来（实测：不这么写渲出来的是空壳）。
    val seed: DualPoolOutcome = com.ceres.ui.quant.DualPoolPreview.sample ?: empty
    // 用 `rememberDataWithError`（不是 `rememberData`）：后者返回 `T`，我们给它 `Result<T>`
    // 时会被套成 `Result<Result<Outcome>>`；实测首帧渲的是那层外壳（`cls=Ok` 但取到的
    // 内容是 `DualPoolOutcome` 的 toString），界面上于是显示"0 只"。
    // 前者返回 `Pair<T, String?>`，语义正是这里要的「数据 + 错误说明」。
    val (outcome, err) = com.ceres.ui.component.rememberDataWithError(
        key = "quant:dual:${state.market}",
        initial = seed,
        dataset = com.ceres.data.perf.DayPolicy.Dataset.SCREEN,
    ) { com.ceres.ui.quant.loadDualPool(state.repo) }

    var openKey by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
    ) {
        item {
            SubPageHeader(
                title = "短线 · 双池交集",

                subtitle = "超短池 ∩ 趋势确认池（两套预设同时命中的票）",
                onBack = { state.back() },
            )
            Notice(DualPool.NOT_ADVICE, pal)
            // 抬头：三个数各自说清，别合并（合并过一次，"命中"和"候选"被读成同一件事）。
            OsCard(Modifier.fillMaxWidth()) {
                Text(
                    "交集 ${outcome.intersection.size} 只 · 准交集 ${outcome.preDiffOne.size} 只",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = pal.accent,
                )
                Spacer(Modifier.height(4.dp))
                // r8p-02：文案由 `DualPoolOutcome.ultraLine()` 唯一实现（全过/缺依据/判不过三分支）。
                // 不许在这里回到 `通过 ${'$'}N 只` 的写法：矩阵缺失时它是"没判过"却读成"判不过"。
                Text(
                    outcome.ultraLine(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (outcome.preUnknown.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "另有 ${outcome.preUnknown.size} 只超短池通过了，但趋势侧有「缺依据」，判不了差几项（单列，不并进准交集）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                outcome.note?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(2.dp))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(6.dp))
                // 共振口径必须写出来：不写就会被默认成"已经判过了"。
                com.ceres.ui.component.CapabilityNote(
                    title = "共振未参与判定",
                    detail = outcome.resonanceNote,
                    compact = true,
                    kind = com.ceres.ui.component.CapabilityKind.PARTIAL,
                )
                if (err != null) {
                    Spacer(Modifier.height(6.dp))
                    // 两个错都在这里（2026-12-08 出图实测抓到）：
                    //  · 颜色用 `pal.down` —— 那是**跌**的绿（#34D399），等于把失败渲染成"正常下跌"；
                    //    错误与涨跌是两个正交语义，必须用中性/告警色，不能借用行情色（`StockColors.kt:104`）。
                    //  · 直接上抛 `err` 原文 —— 双池这条腿拿到的是 `screen() not supported` 这种排查术语，

                    Text(
                        com.ceres.ui.quant.humanReason(err),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            SectionHeader("双池交集", trailing = { Text("${outcome.intersection.size} 只", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) })
            if (outcome.intersection.isEmpty()) {
                Text(
                    // 两个说法不能同时成立（2026-12-18 qshot-b B8）：取数失败时再说"可能条件严"

                    if (err != null) "这一轮没取到数（原因见上方），不是条件严、也不是没有可看的票。"
                    else "这一轮没有两池同时成立的票。可能是条件真的严，也可能趋势侧缺依据（见上方交代），" +
                        "不是「没有可看的票」。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }
        items(outcome.intersection) { row ->
            DualRowCard(row, expanded = openKey == row.quote.secid, onToggle = {
                openKey = if (openKey == row.quote.secid) null else row.quote.secid
            }, onClick = { state.openSecurity(row.quote.secid, row.quote.name, outcome.intersection.map { it.quote.secid to it.quote.name }) }, pal)
        }
        item {
            Spacer(Modifier.height(12.dp))
            SectionHeader("准交集", trailing = { Text("${outcome.preDiffOne.size} 只", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) })
            Text(
                "趋势侧恰好差 1 项（上游叫「准交集」）：它「不是」交集、也不是可买，只是「再走一步就到位」的观察名单。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 6.dp),
            )
        }
        items(outcome.preDiffOne) { row ->
            DualRowCard(row, expanded = openKey == row.quote.secid, onToggle = {
                openKey = if (openKey == row.quote.secid) null else row.quote.secid
            // R4 A-02：这里原来传的是**另一个列表**（preUnknown）当 siblings。

            // 侧栏列出一堆「判不了」的票，看起来像分类乱了。同一组就是同一组。
            }, onClick = { state.openSecurity(row.quote.secid, row.quote.name, outcome.preDiffOne.filter { it.quote.secid != row.quote.secid }.map { it.quote.secid to it.quote.name }) }, pal)
        }
        if (outcome.preUnknown.isNotEmpty()) {
            item {
                Spacer(Modifier.height(12.dp))
                SectionHeader("判不了的（趋势侧缺依据）")
            }
            items(outcome.preUnknown) { row ->
                DualRowCard(row, expanded = openKey == row.quote.secid, onToggle = {
                    openKey = if (openKey == row.quote.secid) null else row.quote.secid
                }, onClick = { state.openSecurity(row.quote.secid, row.quote.name, outcome.preUnknown.filter { it.quote.secid != row.quote.secid }.map { it.quote.secid to it.quote.name }) }, pal)
            }
        }
    }
}

/** 一行：代码/名称/现价/涨幅 + 交集形态徽章；展开后逐条列两池的结论（缺依据单独标）。 */
@Composable
private fun DualRowCard(
    row: DualRow,
    expanded: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit,
    pal: com.ceres.ui.theme.StockPalette,
) {
    val q = row.quote
    val up = q.hasPrice && q.pct >= 0.0
    OsCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(q.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(6.dp))
            Text(q.code, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(
                if (q.hasPrice) com.ceres.data.units.Units.fmtPrice(q.price) else "—",
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                color = if (!q.hasPrice) pal.flat else if (up) pal.up else pal.down,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (q.hasPrice) formatPct(q.pct) else "—",
                style = MaterialTheme.typography.labelSmall,
                color = if (!q.hasPrice) pal.flat else if (up) pal.up else pal.down,
            )
        }
        Spacer(Modifier.height(4.dp))
        // 徽章只印两三个字（`shortLabel`）：第一版把整句「准交集（趋势侧差 1 项）」当徽章，
        // 占满一行后把「差「…」」挤成两行（出图核校 shots/tmp-dual7.png 里看得很清楚）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                row.kind.shortLabel,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (row.kind == DualPool.IntersectKind.INTERSECTION) pal.accent else pal.flat,
            )
            Spacer(Modifier.weight(1f))
            Text(
                if (expanded) "收起 ▲" else "逐条 ▾",
                style = MaterialTheme.typography.labelSmall,
                color = pal.accent,
                modifier = Modifier.clickable(onClick = onToggle).padding(start = 6.dp),
            )
        }
        // 第二行只说一件事，且**不缺不混**：
        //  · 交集 → 两池各过几条；

        //  · 判不了 → 缺的是哪几项（缺依据不许写成「差」，那是两件事）。
        //  · 未交集 → 差几项、都是哪几项。
        when (row.kind) {
            DualPool.IntersectKind.INTERSECTION -> StatLine(
                "超短池 ${row.ultra.passed}/${row.ultra.evaluated} · 趋势池 ${row.trend.passed}/${row.trend.evaluated} 全过",
            )
            DualPool.IntersectKind.PRE_DIFF_ONE -> row.missingQuality?.let {
                StatLine("趋势侧差 1 项：「${it.name}」${it.value}")
            }
            DualPool.IntersectKind.PRE_UNKNOWN -> {
                val gaps = row.quality.filter { it.state == DualPool.TriState.MISS }.map { it.name }
                StatLine("趋势侧缺依据，判不了差几项：${gaps.joinToString("、").ifBlank { "见逐条" }}")
            }
            DualPool.IntersectKind.OUT -> {
                val fails = row.quality.filter { it.state == DualPool.TriState.FAIL }.map { it.name }
                StatLine("趋势侧还差 ${fails.size} 项：${fails.joinToString("、").ifBlank { "见逐条" }}")
            }
        }
        if (expanded) {
            Spacer(Modifier.height(6.dp))
            DualCheckGroup("超短池", row.ultra, pal)
            Spacer(Modifier.height(4.dp))
            DualCheckGroup("趋势确认池", row.trend, pal)
            Spacer(Modifier.height(4.dp))

            Text(
                "派生量：5日 ${row.derived.pct5d?.let { String.format(java.util.Locale.US, "%+.2f%%", it) } ?: DualPool.MISSING_MARK}" +
                    " · 距60日高 ${row.derived.distTo60dHigh?.let { String.format(java.util.Locale.US, "%+.2f%%", it) } ?: DualPool.MISSING_MARK}" +
                    " · MA20斜率 ${row.derived.ma20Slope?.let { String.format(java.util.Locale.US, "%+.2f%%", it) } ?: DualPool.MISSING_MARK}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** 行内的一句事实（11sp 次要色）。抽出来只为一件事：换行时不会把整行挤爆。 */
@Composable
private fun StatLine(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
    )
}

/** 一组逐条结论：`OK` 用主色、`FAIL` 用正文色、`MISS` 单独标「缺依据」（三态不许合并）。 */
@Composable
private fun DualCheckGroup(title: String, check: DualPool.PoolCheck, pal: com.ceres.ui.theme.StockPalette) {
    Text(
        "$title（过 ${check.passed}/${check.evaluated}）",
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
    check.checks.forEach { item ->
        val (mark, color) = when (item.state) {
            DualPool.TriState.OK -> "✓" to pal.up
            DualPool.TriState.FAIL -> "✗" to pal.down
            DualPool.TriState.MISS -> "—" to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
            Text(mark, style = MaterialTheme.typography.labelSmall, color = color, modifier = Modifier.width(14.dp))
            Text(item.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(item.value, style = MaterialTheme.typography.labelSmall, color = color)
        }
    }
    if (check.missing.isNotEmpty()) {
        Text(
            "缺 ${check.missing.size} 项依据（不是不达标）：${check.missing.joinToString("、")}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}


@Composable
internal fun QuantProgressStrip(loading: Boolean, scanned: Int, hits: Int) {
    if (!loading) return
    // QuantLive 是进程级 volatile（数据层写、界面读），必须靠 tick 触发重组才读得到新值。
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(loading) {
        while (loading) {
            kotlinx.coroutines.delay(200)
            tick++
        }
    }
    // 两级进度：先看逐只打接口的两段（QuantLive：核对财报/确认主力），没有再看数据层的真实翻页
    // （ScanProgress：全市场快照 n/70 页）。都没有才退回不定长条——绝不写"给不出百分比"了事

    val livePhase = com.ceres.ui.quant.QuantLive.phase
    val frac = if (livePhase != null) com.ceres.ui.quant.QuantLive.fraction()
    else com.ceres.data.perf.ScanProgress.fraction()
    val label = if (livePhase != null) com.ceres.ui.quant.QuantLive.label()
    else com.ceres.data.perf.ScanProgress.label()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        if (frac != null) {
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            label?.let { "$it · 已扫 $scanned 只" + if (hits > 0) "、命中 $hits 只" else "" }

                // 这个 0 只说明"还没走到可计数的那一步"，写出来反而像"一只都没扫到"。
                ?: ("正在取数：还没到可计数的一步（连数据源 / 读缓存 / 等通达信）" +
                    if (scanned > 0) " · 已扫 $scanned 只" else "" +
                    if (hits > 0) "、命中 $hits 只" else ""),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** 抬头：命中/显示/扫描面/查询时刻/来源，一行一个事实（规格 §六 要求前两个数都出现）。 */
@Composable
private fun ResultHeader(
    loading: Boolean,
    hitText: String,
    shownText: String,
    scanText: String,
    atText: String,
    sourceText: String,
    confirmText: String? = null,
    /** G-03：全市场后台首扫中（QuantSource.WARMING）的进度文案；null = 不是首扫态。 */
    warmingText: String? = null,
    /** 本轮是否启用了派生条件（由日线库算出的量）；只在确实启用时才标，别常驻。 */
    derived: Boolean = false,
    /** 这一批命中行**共同缺**的依据（≥80% 都缺）；≥3 条时评分与排序失去区分度，必须说。 */
    thinBasisKeys: List<String> = emptyList(),
    /**
     * 派生矩阵未就绪时的一行说明（`DerivedMatrix.Ready.line()`）。就绪时不传。
     *
     * 为什么必须写在抬头：矩阵没就绪时绝大多数因子是 null，分数会由"成交额"一个因子决定，
     * 而界面看上去只是"分数低一点"。2026-12-14 实盘就是这种现象（整榜 = 精确的成交额排行榜）。
     */
    derivedLine: String? = null,
    /** "补这一批"：手动触发矩阵重建。null = 该仓库没有本地库，不给按钮（别给个点了必然失败的入口）。 */
    onKickDerived: (() -> Unit)? = null,
) {
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                // hits == shown 时不重复一遍「显示前 N 只」：两处都说"命中 6 只"会让人以为有两次口径。
                // G-03：首扫中印「全市场首扫中：<phase> <done>/<total> <unit>」，不是「查询中…」。
                if (warmingText != null) warmingText
                else if (loading) "查询中…" else hitText,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = pal.accent,
            )
            if (!loading && shownText.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    shownText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            "$scanText · $atText",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        // 来源与评分口径并成一行（2026-12-06 出图实测）：抬头原来堆了四段小字
        // （来源 / 评分口径 / 确认范围 / 派生条件说明），一屏 2400px 里有 300px 是免责话，
        // 而真正的答案"命中 1 只"只占 16sp 一行。免责不是删掉，是**并到该并的地方**：
        // 评分口径只有一句话，和来源同属"这一屏的数是怎么来的"，合成一行正好。
        Text(
            // r5-02：原句写「命中＝硬筛：已判条件全部满足」，与同屏通知「ROE 0 只 / 现金流 0 只…
            // 其余候选的财务条件未参与判定」互相拆台 —— 6 只"命中"里没有一只验过 ROE≥12%，
            // 却被叫作通过的硬门槛。缺 ≠ 满足：能判的都满足 ≠ 全部条件都满足。
            sourceText.trimEnd('。', ' ') + " · 命中＝能判的条件都满足才出现在这里；没拿到数据的条目（行内「缺 N 项」）" +
                "没有参与判定 —— 缺依据不等于通过",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 评分与排序失去区分度这件事必须写在抬头（2026-12-06）：


        if (thinBasisKeys.size >= 3) {
            Spacer(Modifier.height(4.dp))
            com.ceres.ui.component.CapabilityNote(
                title = "评分依据不足：${thinBasisKeys.size} 条条件整批缺数据",
                // detail 是**纯文本**：这里写 markdown 的 **…** 会被原样印成星号（出图实测）。
                detail = missingText(thinBasisKeys) +
                    " 这批命中的票全都没拿到这几项，所以评分与排序实际只由剩下的少数条件决定，" +
                    "分数高低不代表优劣。补齐依据后重跑才有比较意义。",
                compact = true,
                kind = com.ceres.ui.component.CapabilityKind.PARTIAL,
            )
        }
        if (!confirmText.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(confirmText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!derivedLine.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    derivedLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                if (onKickDerived != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "补这一批",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                        modifier = Modifier
                            .clickable { onKickDerived() }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
        if (derived) {
            Spacer(Modifier.height(2.dp))
            // 派生条件不是"估算"：VWAP、5 日涨幅、距 60 日高、MA 距离都由真实成交额/成交量与日线确定性算出。
            // 降为一行（2026-12-06）：这句只是口径声明，用整张提示卡吃 150px 不划算，
            // 而派生轴本来就列在页头 subtitle 里，一句话补足"是算的不是估的"即可。
            Text(
                "派生量（5日涨幅/距60日高/MA距离/VWAP）由真实成交额与日线计算，不是估算",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            )
        }
    }
}

/**
 * 一条命中：哪几条达标。
 *
 * 为什么按「条件片段」拼而不是给个分数：规格 §六 要求"每只的命中理由（哪几条达标）"，
 * 分数是黑箱，片段是可核对的事实。缺数据的因子在这里直接消失（并计入抬头那句
 * 「N 只因缺数据未参与排序」），绝不当成 0 分。
 */
@Composable
private fun ResultRow(
    q: Quote,
    mode: QuantMode,
    filter: ScreenFilter,
    signal: com.ceres.ui.quant.ShortSignal?,
    onClick: () -> Unit,
    hit: ScreenHit? = null,
    /**
     * v2 横截面评分（2026-12-14）。与 [hit] 的 `score`（满足度，进这里必然=100，见下方长注释）
     * 是两件事：这个回答"在这一批候选里它排第几"，可以低于 100，也可以缺失（覆盖不足）。
     * null = 这批没算分（旧口径 / 数据不足），行内就不出现"评分"，不印"—"假装算过。
     */
    v2: com.ceres.ui.quant.ItemScore? = null,
) {
    val pal = Pal.current
    val up = q.hasPrice && q.pct >= 0
    var open by remember(q.secid) { mutableStateOf(false) }
    // 池子：这里必须真能点进去。之前这段只是一行说明文字（没有 clickable、没有 PoolStore.add），

    var inPool by remember(q.secid) {
        mutableStateOf(com.ceres.ui.quant.PoolStore.load(com.ceres.ui.quant.PoolKind.WATCH).any { it.secid == q.secid })
    }
    OsCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(q.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(6.dp))
            Text(q.code, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(
                if (q.hasPrice) String.format(java.util.Locale.US, "%.2f", q.price) else "—",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (!q.hasPrice) pal.flat else if (up) pal.up else pal.down,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (q.hasPrice) String.format(java.util.Locale.US, "%+.2f%%", q.pct) else "—",
                style = MaterialTheme.typography.labelSmall,
                color = if (!q.hasPrice) pal.flat else if (up) pal.up else pal.down,
            )
        }
        Spacer(Modifier.height(4.dp))
        // 有引擎信号就贴引擎给的 reason（每条都带数字）；没有（长/中线或引擎没产出）才退回字段摘要。
        val miss = signal?.missing.orEmpty()
        val why = if (miss.isNotEmpty()) {
            "缺 ${missingText(miss)}，无法判定门槛（不是 0，是没拿到）"
        } else {
            signal?.reasons?.take(2)?.joinToString(" · ")?.takeIf { it.isNotBlank() }
        }
        if (hit != null) {
            // 富条件命中：评分是排序用的（越大越靠前），理由是可核对的事实片段。
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 主键要在扫视里先跳出来：评分 12sp/SemiBold，理由与缺项留 11sp。
                //
                // 但**分母小的时候 100 分没有意义**（2026-12-06 出图实测：长线档四只银行股
                // 全是「评分 100」，因为财务三条都缺依据，实际只有 PE + 市值两条在打分）。

                // 所以已判轴 ≤ 3 时必须把分母一起印出来，让"100"永远带着它是几分之几。
                // 评分必须能看出"它是靠几条条件算出来的"（2026-12-06 出图实测）：
                // 长线档六只票全是「评分 100」，因为 ROE/股息/现金流三条全部缺依据，
                // 实际只有 PE + 市值在打分 —— 两条全过就是 100。

                // 并标「依据不足」：这不是告警，是告诉读者这个数**排不出先后**。
                // 已判轴 ≤3 时**必须同时印分母**：`Screening.kt:316` 早就写明这条要求
                // （「UI 读到 judged <= 2 时必须明写"仅 N 条参与打分"」），但 `judgedAxes`
                // 一直没人消费 —— 于是 100 分照样被读成"满分"（2026-12-08 出图实测：
                // 长线档四只银行股全「评分 100」，实际只有 PE + 市值两条在打分）。

                // 缺 3 条但判了 5 条时 100 分是有区分度的，不该一并打成"依据不足"。
                val thinBasis = hit.missing.size >= 3 || (hit.judgedAxes in 1..3 && hit.missing.isNotEmpty())
                // **「100 分」不能印**（2026-12-11 量化审计）：`Screening.evaluate` 里
                // `false -> return null`，任何进到这里的票必然每条已判条件都满足，所以
                // `score = earned*100/avail` **数学上恒等于 100** —— 它不是"满足度"，
                // 更不是强弱排名。印 100 等于每行写一句必然成立的废话，还会让人把
                // "判了 2 条" 与 "判了 8 条" 的票当成同一档。
                // 真正有区分度、且能自证的是两个**计数**：判了几条、缺了几条。
                // v2 评分在最左、加一块底色：它是**跨票可比**的那个数（已判/缺项只对这只票成立）。
                // 覆盖不足时印"—"，因为 0 分会把"没算"读成"最差"。
                if (v2 != null) {
                    Text(
                        if (v2.total == null) "评分 —" else "评分 %d".format(v2.total!!.roundToInt()),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (v2.total == null) MaterialTheme.colorScheme.onSurfaceVariant else pal.accent,
                    )
                    // 依据项数只在**真的算出了分**时才有意义：总分为 null（覆盖不足）时
                    // 再印「依据 0 项」是自相矛盾的噪音（0 项依据还能有分？）。
                    Text(
                        if (v2.total == null || v2.factorCoverage >= 0.5) "" else " 依据%d项".format((v2.factorCoverage * 23).roundToInt()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    if (hit.missing.isEmpty()) "已判 ${hit.judgedAxes} 项全过"
                    else "已判 ${hit.judgedAxes} 项 · 缺 ${hit.missing.size} 项",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (thinBasis) MaterialTheme.colorScheme.onSurfaceVariant else pal.accent,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    hit.reasons.take(2).joinToString(" · ").ifBlank { "满足条件" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // 单行省略（2026-12-14 出图实测）：两行会把右侧「为什么 ▾」挤到下一行，
                    // 每行的高度随理由长度变化，扫视时对不齐。完整理由在展开卡里。
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hit.reasons.size > 1 || hit.missing.isNotEmpty()) {
                    Text(
                        if (open) "收起 ▲" else "为什么 ▾",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                        modifier = Modifier.clickable { open = !open }.padding(start = 6.dp),
                    )
                }
            }
            if (hit.missing.isNotEmpty()) {
                // 缺依据不等于"不满足"：用 `PARTIAL`（部分可用）语义，不是红色告警、也不是"缺数据"。
                // 行内与展开卡共用 `missingNote()` 一个实现 —— 两份各写一遍的下场是

                val (inlineTitle, inlineDetail) = missingCopy(hit.missing, compact = true)
                com.ceres.ui.component.CapabilityNote(
                    title = inlineTitle,
                    detail = inlineDetail,
                    compact = true,
                    kind = com.ceres.ui.component.CapabilityKind.PARTIAL,
                )
            }
            if (open) {

                //   命中项 = 真的达标的条件；未命中项 = 判过但没通过；缺数据项 = 没拿到，不算不满足。
                // 三者加起来才是"这条策略一共看了多少条条件"，所以每段都带数量。
                Spacer(Modifier.height(6.dp))
                DetailGroup("命中项（${hit.reasons.size}）", pal.accent) {
                    if (hit.reasons.isEmpty()) {
                        Text("这轮的策略没有启用可逐条核对的条件", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else hit.reasons.forEach { r ->
                        Text("· $r", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (hit.missed.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    DetailGroup("未命中项（${hit.missed.size}）", MaterialTheme.colorScheme.onSurfaceVariant) {
                        hit.missed.forEach { m ->
                            Text("· $m 未通过（不参与评分分子）", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (hit.missing.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    val (fullTitle, fullDetail) = missingCopy(hit.missing, compact = false)
                    com.ceres.ui.component.CapabilityNote(
                        title = fullTitle,
                        detail = fullDetail,
                        compact = false,
                        kind = com.ceres.ui.component.CapabilityKind.PARTIAL,
                    )
                }
            }
        } else {
            Text(
                why ?: reasonsOf(q, mode, filter),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (mode == QuantMode.SHORT) {
            Spacer(Modifier.height(3.dp))
            val phase = signal?.phase?.label ?: "观察中"
            val missing = signal?.missing?.size ?: 0

            // 但结果里从不出现"）。两样都不猜：tier 为 null 是"没算出来"，不是 C 类。
            // 口径必须跟着档位一起印：个股页资金卡是东财委托单口径，这里一票否决用的是

            val caliberText = signal?.caliber?.takeIf { it.isNotBlank() }
            val tierText = (signal?.tier?.label?.let { "资金 $it" } ?: "资金未评") +
                (caliberText?.let { "（$it" + "口径）" } ?: "")
            val domText = signal?.dominance?.label?.takeIf { signal.dominance != null }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    buildString {
                        append(phase)
                        append(" · ").append(tierText)
                        if (domText != null) append(" · ").append(domText)
                        if (missing > 0) append(" · $missing 项缺数据（不是 0，是没拿到）")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = pal.accent.copy(alpha = 0.85f),
                    modifier = Modifier.weight(1f),
                )
                if (inPool) {
                    Text(
                        "已在观察池",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        "加入观察池",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = pal.accent,
                        modifier = Modifier
                            .clickable {
                                val added = com.ceres.ui.quant.PoolStore.add(
                                    kind = com.ceres.ui.quant.PoolKind.WATCH,
                                    secid = q.secid,
                                    name = q.name,
                                    nowMs = System.currentTimeMillis(),
                                    price = q.price,
                                    reason = (hit?.reasons?.take(2)?.joinToString(" · ")
                                        ?: signal?.reasons?.take(2)?.joinToString(" · ")).orEmpty(),
                                )
                                inPool = true
                                // 不是买入建议这件事写进池子条目的 reason 里（池子页会显示出来）。
                                if (added) Unit
                            }
                            .padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                    )
                }
            }
        }
    }
}

/** 命中的理由片段：只写「我们确实算出来的东西」，字段缺失就不写。 */
private fun reasonsOf(q: Quote, mode: QuantMode, filter: ScreenFilter): String {
    val parts = mutableListOf<String>()
    if (q.pe > 0) parts += "PE " + formatPrice(q.pe)
    if (q.marketCap > 0) parts += "市值 ${formatAmount(q.marketCap)}"
    if (q.turnover > 0) parts += "换手 " + formatPctBare(q.turnover)
    if (q.amount > 0) parts += "成交 ${formatAmount(q.amount)}"
    if (q.netInflow != 0.0) parts += "净流入 ${formatAmount(q.netInflow)}"
    if (q.amplitude > 0) parts += "振幅 " + formatPctBare(q.amplitude)
    val extra = when (mode) {
        QuantMode.SHORT -> if (q.netInflow == 0.0) listOf("主力净占比 —（该源不给该列）") else emptyList()
        QuantMode.MID -> listOf("相对强度 / 板块共振 —（因子接入中）")
        QuantMode.LONG -> listOf("ROE / 股息率 —（因子接入中）")
        QuantMode.PICK -> listOf("策略：${filter.summary()}")
    }
    parts += extra
    if (parts.isEmpty()) return "命中条件：${filter.summary()}"
    return parts.joinToString(" · ")
}

// ---------------------------------------------------------------------------
// 共用小件
// ---------------------------------------------------------------------------

@Composable
internal fun SubPageHeader(title: String, subtitle: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = Pal.current.axis)
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(10.dp))
}

/**
 * 页面级的失败提示 + 出路（R10）。
 *
 * 与卡片共用同一套判据（`source == NONE` 且有 note 就是"没取到数"）。真机弱机冷启时
 * `loadQuantSafe` 25s 超时后，档位页/结果页/面板页以前的做法是继续按空数据渲染
 * （「命中 0 只」「0 只候选」），读者分不清"市场真的没有"和"这轮压根没取到"。
 */
@Composable
internal fun QuantFailNotice(result: com.ceres.ui.quant.QuantResult, pal: com.ceres.ui.theme.StockPalette, onRetry: () -> Unit) {
    val note = result.note?.takeIf {
        !result.loading && result.source == QuantSource.NONE && it.isNotBlank()
    } ?: return
    // 底色交给既有骨架 `Notice`（arch-check ④：页面里不许出现裸 `.background(`）；

    Column(Modifier.fillMaxWidth()) {
        Notice("取数失败：$note", pal)
        TextButton(
            onClick = onRetry,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            modifier = Modifier.align(Alignment.End).padding(bottom = 8.dp),
        ) {
            Text("重试", style = MaterialTheme.typography.labelSmall, color = pal.accent)
        }
    }
}
/**
 * 页面级的失败提示 + 出路（R10）。
 *
 * 与卡片共用同一套判据（`source == NONE` 且有 note 就是"没取到数"）。真机弱机冷启时
 * `loadQuantSafe` 25s 超时后，档位页/结果页/面板页以前的做法是继续按空数据渲染
 * （「命中 0 只」「0 只候选」），读者分不清"市场真的没有"和"这轮压根没取到"。
 */
@Composable
internal fun Notice(text: String, pal: com.ceres.ui.theme.StockPalette) {
    Box(
        Modifier.fillMaxWidth().padding(bottom = 8.dp)
            .clip(OsShapes.chip)
            .background(pal.accent.copy(alpha = 0.10f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 扫描面口径：只有数据层明确说没截断才敢写「全市场」。 */

private fun missingCopy(missing: List<String>, compact: Boolean): Pair<String, String> {
    val names = missing.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (names.isEmpty()) return "" to ""
    val head = "缺 ${names.joinToString("、")}，未参与判定"
    if (compact) return "" to head
    val body = names.joinToString("；") {
        "$it —— 这一轮没拿到这个字段（不是 0，也不是不满足），所以它没有参与打分与门槛判定"
    }
    return "缺哪几项、为什么缺" to body
}

/**
 * 从数据层交代里取**场次**（r8q-03）：`FullQuantSnapshot.line()` 的形态是
 * 「全市场 5587 只 · 10:08 内存快照（场次 2026-12-18）」。取不到就返回 null（不猜、不编）。
 */
internal val SESSION_RE = Regex("场次\\s*(\\d{4}-\\d{2}-\\d{2})")
internal fun sessionOf(note: String?): String? =
    note?.let { SESSION_RE.find(it)?.groupValues?.getOrNull(1) }?.let { "场次 $it" }

/** 查询时刻：加载中 / 失败 / 有时刻，三种状态不许混成一句「查询于 —」。 */
private fun atTextOf(snap: QuantSnapshot): String = when {
    snap.result.loading -> "查询中…"
    snap.at.isBlank() -> "上次查询失败"
    else -> "查询于 ${snap.at}"
}

internal fun scanFaceOf(r: QuantResult): String =
    // 1.9.55：三个数（已扫 / 命中 / 显示前 K）来自 `ScanSummary` 一处，别处不再各算一遍。
    if (r.scan.scanned <= 0) "扫描面 —" else r.scan.faceText()


/**
 * 面板滑杆的条数（涨跌幅 / 换手 / PE / 市值 / 成交额）。
 *
 * r5-04：原来「面板这 5 条」在标题、副标题、正文三处硬编码，等 r3q-11 给面板补上本档轴
 * 控件后，这三句会立刻变成错话。提成常量后至少只有一处要改。
 */
private const val PANEL_AXIS_COUNT = 5

internal fun modeAxesNote(mode: QuantMode): String = when (mode) {
    QuantMode.LONG -> "ROE / 股息率 / 现金流÷净利 / 120 日动量 / 市值 100 亿以下不碰"
    QuantMode.MID -> "MA20 斜率 / 距 60 日高 / 距 MA20 / 量比"
    QuantMode.SHORT -> "振幅 / 主力净流入 / 20 日收益 / 距 250 日高 / 50 日上涨日占比，" +
        "以及本档默认的涨跌幅 1–9%、换手 3–30%、成交额 3 亿"
    QuantMode.PICK -> "流通市值<100亿 / PE 5~50 / 最新报告期净利润>0 / 成交额>2000万 / 站上MA20 / 量比>1.5"
}

internal fun sourceLine(r: QuantResult, err: String?): String {
    val src = when (r.source) {
        QuantSource.SCREEN -> "来源：全市场快照"
        QuantSource.WARMING -> "来源：全市场首扫中"
        QuantSource.NONE -> "来源：无数据"
    }
    val note = r.note?.takeIf { it.isNotBlank() } ?: err?.let { humanReason(it) }
    return if (note == null) src else "$src · $note"
}

// ---------------------------------------------------------------------------
// 档位策略映射 + 我的策略存储
// ---------------------------------------------------------------------------


@Composable
private fun PresetRow(
    p: Strategy,
    state: AppState,
    mode: QuantMode,
    snap: QuantSnapshot,
    pal: StockPalette,
    /** 折叠块里的行要自带持有期（本档主线不用——整页都是同一个持有期，重复 11 遍是噪音）。 */
    holdNote: String? = null,
) {
    // 这一行**只印数据层给的事实**，不在客户端拿宽表样本重新数一遍。
    //

    // 那个 3 是**本档宽表快照**的行数（预览世界/弱网时只有 3 只），不是全市场；
    // 拿它当分母去数命中，等于当众宣布"13 个预设全都没货"，而实际每个预设都能扫全。
    // 真数字只存在于点进去之后的那次筛选（`ScreenResult.scannedFull` + `note`），
    // 所以卡片上要么写"点开看扫描结果"，要么等这次快照真的够大再数。

    // 原来的 `sorted.count { it.matches(p.filter) }` 是**另一套判据**——
    // `Quote.matches` 只看涨幅/换手/PE/市值/成交额六条旧轴，而结果页走
    // `Screening.evaluate`（富条件 + 派生矩阵 + 财务/资金二次确认）。
    // 再加上分母是「本档宽条件快照」且被 limit=60 截断，而宽条件与预设常常不相交
    // （短线档宽条件是涨 1~9%，「超跌反弹」要跌 3~9.5%，交集为空 → 卡片必然写 0）。
    // 所以这里不再数，只读 `loadQuant` 回填的真实命中数；没跑过就明说"点开看"。
    val known = QuantSnapshots.hitsOf(mode, p.id)
    OsCard(Modifier.fillMaxWidth(), onClick = {
        state.push(Route.Quant(mode = mode, strategy = p.id, hub = false))
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(p.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (holdNote != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    holdNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    snap.result.loading -> "…"
                    known != null -> "命中 ${known.hits} 只" +
                        if (known.fullScan) "（全市场）" else "（取样）"
                    else -> "点开看扫描结果"
                },
                style = MaterialTheme.typography.labelSmall,
                color = pal.accent,
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            p.summary,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * "其他打法"的持有期提示。
 *
 * 2026-12-06 出图实测：把 distinct 后的三个持有期全列出来（「1–3 个月 / 1–5 个交易日 / 跟随当前档」）
 * 会和「其他打法（11）」挤在同一行并折成三行、末尾留一个孤零零的「·」。
 * 折叠块标题只需要回答一个问题："这一堆是不是都属于本档"——答"不是，持有期从 X 到 Y"即可，
 * 具体每一只的持有期在展开后的行里逐条印（[PresetRow] 不印，靠这里的范围句就够分辨）。
 */
private fun holdHintOf(list: List<Strategy>): String {
    val holds = list.map { holdOf(it) }.distinct()
    return when {
        holds.size <= 1 -> "持有期 ${holds.firstOrNull() ?: "未标注"}"
        else -> "持有期 ${holds.first()} ~ ${holds.last()}"
    }
}

/**
 * 预设的持有期文案（只用于界面提示）。
 *
 * 为什么不从 `Strategy` 读：它没有持有期字段，持有期挂在 `QuantMode` 上。
 * 这里按 id 归类而不是按"给了哪几个条件"猜——猜出来的持有期会把
 * 「放量突破」（1–3 个月）错算成短线，而它确实是中线打法。
 * 新增预设时**必须**在这里加一行，否则会落到 `else` 的"数日"，
 * 那只是兜底，不是结论。
 */
private fun holdOf(p: Strategy): String = when (p.id) {
    "value-blue", "small-cap" -> "3–12 个月"
    "breakout", "strict-trend", "trend-observation" -> "1–3 个月"
    "strict-ultra", "limitup-pullback", "low-ultra", "low-trend", "low-open-wash", "rebound", "turnover" -> "1–5 个交易日"
    // 「我的自选」没有持有期：它是把自选池按同一套条件过一遍，档位由你正在看的这档决定。
    // 早前它落到 `else` 印成"数日"，等于给一个跨档工具编了个持有期。
    "watchlist" -> "跟随当前档"
    else -> "未标注"
}

object ModePolicy {

    fun broadFilterOf(mode: QuantMode): ScreenFilter = when (mode) {
        // 精选：直接取「小市值成长趋势」预设的条件（宽条件即该策略本身；卡片/详情同一口径）。
        QuantMode.PICK -> Strategies.byId("small-growth-trend").filter.copy(limit = 60)
        // 长线：先按"便宜 + 会赚钱 + 真分红 + 现金真"卡基本面，再看位置（别在山顶接刀）。
        // 只看 3–12 个月能兑现的东西，所以**完全不看当日涨跌幅**——那对长线是噪音。
        // 长线：只留**两条硬闸**（流动性 + 趋势在），其余全部交给评分/确认。
        // 2026-12-15 消融实测（`QuantUiPathProbe`，同一批行情逐条拿掉一个轴）：
        //   基线 0；-PE→28、-市值→7、-距60日高→5、-120日动量→5、-ROE/-股息/-现金流→5。
        // 也就是说 PE 这一条单独就把 28 只吃到 0：批量报价里 `pe=0` 既可能是真亏损、
        // 也可能是**没取到**，把 0 当成"排除"等于用"不知道"当否决。所以估值/位置/财务
        // 一律不进硬条件：它们是 `FactorScore` 的价值/质量因子，靠排序表达强弱，
        // 财报缺失走 SKIP（进 missing，不判死）。
        QuantMode.LONG -> ScreenFilter(
            minMarketCap = 100e8,                    // 100 亿以下不碰流动性（这一条是硬约束）
            // 市值号段缺失时**按未参与处理**，不判死（默认 REQUIRE 会让结果随"这批报价有没有市值"
            // 抖动：同一条 filter 两次查询命中数不同，卡片 326 / 详情 245 就是这么来的）。
            legacyMissing = Missing.SKIP,
            // 120 日动量跳过近 20 日 > 0：半年线在往上走，且没有被最近一个月的反弹骗到
            mom120_20 = NumCond(min = 0.0, minOpen = true),
            limit = 60,
        )
        // 中线：只认趋势结构，不看估值（1–3 个月里估值不决定走势）。
        // 2026-12-15 实测（`QuantMidGapProbe`，种子库 5221 行）：十条硬条件串成 AND 时
        // 「九条同时成立」的行数是 **0**，最多只有 8 条（69 行）；且 `turnover5` 整列恒空
        // （本地库没有流通股本）。也就是说中线档在数学上不可能有命中 —— 卡片写 0 不是
        // "今天没好票"，是条件叠太多。改法：**保留趋势结构的 4 条硬闸**（MA20 在翘、贴着
        // MA20、趋势没破、有量），把"强度/节奏/波动"三条放宽成软约束，换手不设（恒空，
        // 设了只是把一条永远"缺依据"的轴挂在界面上）。
        QuantMode.MID -> ScreenFilter(
            // MA20 正在上翘（`ma20 > prevMa20`，等价于斜率 > 0）
            ma20Slope = NumCond(min = 0.0, minOpen = true),

            // -12% 多了点」）：用矩阵离线量（`MidThreshDiag`，5219 行、其余三闸通过 493）：
            // ≥-12 → 245 只、≥-15 → 295、≥-18 → 337、≥-20 → 360、≥-25 → 400。
            // 取 -18：既收进"回调后仍在趋势里"的票，又不把"已经跌了八成趋势"的放进来。
            distTo60dHigh = NumCond.atLeast(-18.0),
            distToMa20 = NumCond.atMost(8.0),        // 贴 MA20，不追高
            volumeRatio = NumCond.atLeast(1.0),      // 有量（缩量趋势不可信）
            // 同上：中线的旧轴只剩余当日涨跌（已移除），留着是为将来加回时口径一致；
            // 缺字段按未参与处理，免得"量比/市值这批没取到"把命中数打成 0 或来回跳。
            legacyMissing = Missing.SKIP,
            // 当日涨跌**不进条件**（2026-12-15 实测根因）：`legacyPass` 里 pct 依赖
            // `q.prevClose`，而批量报价（0x053E/0x054B）对不少票给不出昨收 → pct=null →
            // 若 legacy 轴按 REQUIRE 处理，整批行都被"没有涨跌幅"挡掉。实测正是它把
            // 粗筛留下的 245 只吃到 0 只。中线本来就不该看当日涨跌（1–3 个月里那是噪音）。
            // ── 强度/节奏/波动**只进评分、不进条件**（2026-12-15 修）──
            // 教训：把"放宽阈值"写在条件里，本质上还是 AND 的一道闸。实测即使放宽到
            // relStrength60≥-10 / ret60≥-5 / volTrend≥0.8 / atrPct≤8，粗筛只剩 181 只，
            // 最终判定仍然 0 ——因为这几个轴只要**有值**就必须满足。
            // 它们本来就是打分因子（`FactorScore` 的 23 项里都有），所以正确的分工是：
            // 硬闸只留"趋势结构在不在"，强弱由评分排序表达，界面按评分从前到后展示。
            limit = 60,
        )
        // 短线：看当日真金白银，不看财报（1–5 个交易日里财报无关）。
        QuantMode.SHORT -> ScreenFilter(
            minTurnover = 3.0, maxTurnover = 30.0,     // 有换手但不到一致性高潮
            minPct = 1.0, maxPct = 9.0,                // 涨而未封板
            minAmount = 3e8,                           // 成交额 3 亿以上，否则承接不住
            amplitude = NumCond.atMost(12.0),        // 振幅过大是妖股
            mainInflowPct = NumCond.atLeast(3.0),    // 主力真在买（缺数据 SKIP，不判否决）
            // ── 历史 K 线轴（v5）：短线的"位置 + 近端强度 + 上涨日占比" ──
            // 20 日收益 ≥ 0：近一个月不在下跌通道里（逆势抢反弹是最亏的玩法）
            ret20 = NumCond.atLeast(0.0),
            // 距 250 日高 ≥ -25%：不是深跌股里的反抽
            distHigh250 = NumCond.atLeast(-25.0),
            // 50 日上涨日占比 ≥ 45%：上涨日占多数（持续性，不是单日暴动）
            upDays50 = NumCond.atLeast(45.0),
            limit = 60,
        )
    }


    /**
     * 每一档用哪些预设（**全 13 个**，档位页不再直接用它渲染，见 [coreOf]）。
     *
     * 长线/中线还没接专属因子，所以这两档只挂**价格类**条件能表达的几个预设（并靠页面横幅说明），
     * 等因子接入后再扩；短线档挂盘中相关的三个（回踩、涨停回踩、高换手）。
     */
    fun presetsOf(mode: QuantMode): List<Strategy> {
        val core = when (mode) {
            QuantMode.LONG -> setOf("value-blue", "small-cap", "strict-ultra")
            QuantMode.MID -> setOf("breakout", "turnover", "rebound", "strict-trend", "trend-observation")
            QuantMode.SHORT -> setOf("limitup-pullback", "rebound", "low-ultra", "low-trend", "low-open-wash")
            QuantMode.PICK -> setOf("small-growth-trend")
        }
        // 常用档位在前，其余按 Strategy 声明顺序跟在后面（保持全部预设都在；QuantOnePage 只用 coreOf）
        return Strategies.presets.sortedBy { if (it.id in core) 0 else 1 }
    }


    fun coreOf(mode: QuantMode): List<Strategy> {
        val core = when (mode) {
            // `strict-ultra` 的真实名字是「强势超短」（`Strategy.kt:127`），持有期几天，

            QuantMode.LONG -> setOf("value-blue", "small-cap")
            QuantMode.MID -> setOf("strict-trend", "trend-observation", "breakout")
            QuantMode.SHORT -> setOf("strict-ultra", "limitup-pullback", "low-ultra", "low-trend", "low-open-wash")
            QuantMode.PICK -> setOf("small-growth-trend")
        }
        return Strategies.presets.filter { it.id in core }
    }


    fun othersOf(mode: QuantMode): List<Strategy> {
        val core = coreOf(mode).map { it.id }.toSet()
        return Strategies.presets.filter { it.id !in core }
    }


    fun presetTierNote(mode: QuantMode, preset: Strategy): String? {
        val own = ownerOf(preset.id)
        if (own == mode) return null
        if (own == null) {
            // 「超跌反弹 / 高换手活跃」这类是跨档通用打法：13 个预设里只有 10 个能归到某档主线。
            return "「${preset.name}」是跨档通用打法（不属任何一档主线）—— " +
                "条件与排序都来自这个预设本身，换档不会改变结果集。"
        }
        return "「${preset.name}」属于「${own.label}」档的打法；当前是「${mode.label}」档 —— " +
            "条件与排序都来自这个预设本身，换档不会改变结果集，换的是每档列出的主线。"
    }

    /** 某个预设归属哪一档（按 [coreOf] 反查）；不属于任何一档返回 null。 */
    fun ownerOf(id: String): QuantMode? = TIER_ORDER.firstOrNull { m ->
        coreOf(m).any { it.id == id }
    }

    private val TIER_ORDER = listOf(QuantMode.LONG, QuantMode.MID, QuantMode.SHORT, QuantMode.PICK)
}


private val SHORT_SESSION_NOTE: String get() = com.ceres.ui.quant.ShortRules.SESSION_NOTE


private val MISSING_LABELS = linkedMapOf(
    "mainPct" to "主力净占比",
    "superNet" to "超大单净额",
    "mainNet" to "主力净额",
    "flow5m" to "5 分钟增量",
    "buyRatio" to "主买比",
    "superRatio" to "超大单占比",
    "pullbackPct" to "回落幅度",
    "sectorLinks" to "板块上涨家数（联动近似）",
)

/** 缺项中文串：最多列 4 个再补「等 N 项」，否则一行塞满是噪音。 */
private fun missingText(keys: List<String>): String {
    val named = keys.map { MISSING_LABELS[it] ?: it }
    val head = named.take(4).joinToString(" / ")
    return if (named.size > 4) "$head 等 ${named.size} 项" else head
}

/** 短线档面板上的盘中项（键与引擎 `missing` 同一套，不再是页面自己编的四条）。 */
private val SESSION_KEYS: List<String> = MISSING_LABELS.values.toList()

/**
 * 我的策略（面板条件的本地存档）。
 *
 * 存到 `DisplayPrefs.store` 的纯文本里而不是引第三方序列化：内容就是一行一条
 * `名称|档位|排序|九个区间值`，人肉可读、坏了也好修，升级不会因为库版本炸掉。
 */
object MyStrategies {
    data class Item(
        val name: String,
        val mode: QuantMode,
        val draft: FilterDraft,
        val sort: SortKey,
    )

    private const val KEY = "quant.my.v1"

    fun list(): List<Item> {
        val raw = DisplayPrefs.store?.getString(KEY, "")?.takeIf { it.isNotBlank() } ?: return emptyList()
        return raw.lineSequence().mapNotNull { decode(it) }.toList()
    }

    fun save(item: Item) {
        val all = list().filterNot { it.name == item.name } + item
        val text = all.joinToString("\n") { encode(it) }
        DisplayPrefs.store?.putString(KEY, text)
    }

    private fun encode(i: Item): String {
        val d = i.draft
        val nums = listOf(
            d.minPct, d.maxPct, d.minTurnover, d.maxTurnover, d.minPe, d.maxPe,
            d.minCapYi, d.maxCapYi, d.minAmountYi,
        ).joinToString(",")
        return listOf(i.name, i.mode.name, i.sort.name, nums).joinToString("|")
    }

    private fun decode(line: String): Item? {
        val f = line.split('|')
        if (f.size != 4) return null
        val nums = f[3].split(',').mapNotNull { FastDouble.parseFloat(it) }
        if (nums.size != 9) return null
        val mode = QuantMode.of(f[1]) ?: return null
        val sort = SortKey.entries.firstOrNull { it.name == f[2] } ?: SortKey.PCT_DESC
        return Item(
            name = f[0],
            mode = mode,
            draft = FilterDraft(
                minPct = nums[0], maxPct = nums[1],
                minTurnover = nums[2], maxTurnover = nums[3],
                minPe = nums[4], maxPe = nums[5],
                minCapYi = nums[6], maxCapYi = nums[7],
                minAmountYi = nums[8],
            ),
            sort = sort,
        )
    }
}
