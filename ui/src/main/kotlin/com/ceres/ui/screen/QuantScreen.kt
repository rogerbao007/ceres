package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Bar
import com.ceres.data.MarketMode
import com.ceres.data.MarketRepository
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.units.FastDouble
import com.ceres.ui.AppState
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.component.SkeletonBlock
import com.ceres.ui.component.Tag
import com.ceres.ui.component.formatPrice
import com.ceres.ui.component.rememberLiveData
import com.ceres.ui.quant.FactorConfig
import com.ceres.ui.quant.QuantLive
import com.ceres.ui.quant.FactorGroup
import com.ceres.ui.quant.FactorRankMode
import com.ceres.ui.quant.FactorScore
import com.ceres.ui.quant.FilterDraft
import com.ceres.ui.quant.QuantResult
import com.ceres.ui.quant.QuantRuns
import com.ceres.ui.quant.QuantSource
import com.ceres.ui.quant.SortKey
import com.ceres.ui.quant.Strategies
import com.ceres.ui.quant.Strategy
import com.ceres.ui.quant.activeCount
import com.ceres.ui.quant.compositeScore
import com.ceres.ui.quant.factorGroupsFrom
import com.ceres.ui.quant.factorIcAsync
import com.ceres.ui.quant.factorRank
import com.ceres.ui.quant.fmt
import com.ceres.ui.quant.loadQuant
import com.ceres.ui.quant.arrangeScores
import com.ceres.ui.quant.summary
import com.ceres.ui.quant.hasDerivedAxes
import com.ceres.ui.quant.hasRichAxes
import com.ceres.ui.quant.summaryText
import com.ceres.ui.quant.trimNum
import com.ceres.ui.theme.DisplayPrefs
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.LocalOsDarkTheme
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/** 拖滑杆时每帧都查会把屏幕刷成 PPT；停手 300ms 才真查。 */
private const val DEBOUNCE_MS = 300L

/** 页面左右边距。列表/chip 行自己贴边（各自带 contentPadding），所以边距不放在 LazyColumn 上。 */
private val PagePad = 16.dp

/**
 * 降级/告警色。**必须分主题取**：`#F0A03C` 在深色底上 7.16:1 很稳，
 * 但压在浅色底 `#ECEEF1` 上只有 1.84:1（10sp 正文等于看不见）。
 * 浅色换成深琥珀 `#8A5A00` = 5.10:1，同色相、可读、又不至于像警告横幅那么吵。
 */
private val WarnColor: Color
    @Composable get() = if (LocalOsDarkTheme.current) Color(0xFFF0A03C) else Color(0xFF8A5A00)

/**
 * @deprecated DEAD CODE — 无路由、无调用点（UI 审计 UI-B-041，2026-12-26 复核：`Route.Quant` 的渲染
 * 分支只走 `QuantOnePage`/`QuantDualPoolScreen`，全仓对 `QuantScreen(` 零引用）。按 Lead 裁决保留代码、
 * 只做标记，勿新增引用。
 */
@Deprecated(
    message = "dead: 量化已由 QuantOnePage/QuantScreens 接管；保留代码待清理",
    level = DeprecationLevel.WARNING,
)
/**
 * 量化策略 — 条件选股面板（信息密度对齐同花顺/通达信的自选股筛选）。
 *
 * 三段式：策略 chip → 可编辑条件（滑杆 + 数值输入，防抖 300ms）→ 命中列表。
 * 数据优先走 `repo.screen()`；接口未实现/报错时自动降级到榜单 Top100 客户端过滤，
 * 并在顶部把来源写清楚（[QuantSource]），绝不把榜单样本当成全市场筛选结果。
 */
@Composable
fun QuantScreen(
    state: AppState,
    initialStrategyId: String = Strategies.presets.first().id,
    /** 预览用：直接进「因子」分段出图（quant-factor）；真机从「选股」进。 */
    startFactor: Boolean = false,
) {
    val initial = remember(initialStrategyId) { Strategies.byId(initialStrategyId) }
    var strategyId by remember(initialStrategyId) { mutableStateOf(initial.id) }
    var draft by remember(initialStrategyId) { mutableStateOf(FilterDraft.from(initial.filter)) }
    var applied by remember(initialStrategyId) { mutableStateOf(FilterDraft.from(initial.filter)) }
    var sortKey by remember(initialStrategyId) { mutableStateOf(initial.sortBy) }
    var refresh by remember { mutableIntStateOf(0) }
    // 「选股 / 因子」分段：因子表只对一只标的算，和结果列表共用同一批命中做候选池。
    var mode by remember { mutableStateOf(if (startFactor) QuantMode.FACTOR else QuantMode.PICK) }
    var factorSecid by remember { mutableStateOf<String?>(null) }
    var pinned by remember { mutableStateOf<String?>(null) }

    // 防抖：只有停手 300ms 才把草稿提升为生效条件；点预设/执行按钮则直接覆盖 draft+applied。
    LaunchedEffect(draft) {
        if (draft == applied) return@LaunchedEffect
        delay(DEBOUNCE_MS)
        applied = draft
    }

    val queryKey = remember(applied, sortKey, refresh) { Triple(applied, sortKey, refresh) }

    // 以前 initial 恒为空 QuantResult()，所以每次进页/切策略都从"扫描中"重画一遍，
    // 即使数据层缓存命中也要走完整的 applyRich。现在用成品记忆做种子：
    // 命中就**立刻**渲染同一批行，后台那次刷新到了再替换（stale-while-revalidate）。
    val seed = remember(queryKey) {
        val f = applied.toFilter().let { if (refresh > 0) it.copy(nonce = refresh.toLong()) else it }
        com.ceres.ui.quant.QuantMemo.get(f, sortKey) ?: QuantResult()
    }
    // 轮询间隔跟全局「行情刷新」设置走（rememberLiveData），切页回来不用重新等一次。
    val result = rememberLiveData(queryKey, seed) {

        // （不这么做的话，按钮会在缓存命中时"点了没反应"——和分时那次是同一类问题）。
        val f = applied.toFilter().let { if (refresh > 0) it.copy(nonce = refresh.toLong()) else it }
        val startedAt = System.currentTimeMillis()
        val r = loadQuant(state.repo, f, sortKey, Strategies.byId(strategyId).weights)
        // 落盘「跑过什么」：只记条件与命中数，不记命中列表（列表是行情的函数，隔天就是假数据）。
        (r as? Result.Ok)?.value?.let { q ->
            if (!q.loading) {
                QuantRuns.record(
                    QuantRuns.Run(
                        atMs = startedAt,
                        modeLabel = MarketMode.fromKey(DisplayPrefs.marketMode).label,
                        strategyId = strategyId,
                        strategyLabel = Strategies.byId(strategyId).name,
                        filterText = f.summaryText(),
                        // 命中数只取 `q.scan.hits`（数据层/判定层真数出来的命中），不取 `quotes.size`
                        // （那是"显示前 N 只"，limit 封顶 60），也不许拿 `scanned`（扫描面）兜底。
                        // 2026-12-05 抓到这里是 `hits = q.quotes.size.coerceAtLeast(q.scanned)`：
                        // 只要命中少于 60 行，落盘的历史就写成"命中 = 扫描面"（5585 只），
                        // 而且一旦落盘就不再修正 —— 一条永久存在的假数字。
                        hits = q.scan.hits,
                        shown = q.quotes.size,
                        fullScan = q.scannedFull,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    )
                )
            }
        }
        r
    }

    // ── 因子：设置项全部来自 DisplayPrefs（设置页「因子」分组），这里只读不写 ─────────
    val factorWindow = DisplayPrefs.factorWindow
    // 总开关（factorEnabled）：关掉时整块换成「已关闭」说明，而不是把分数藏起来 —— 藏起来的

    val factorOn = DisplayPrefs.factorEnabled
    // IC 门限（factorIcGate，×100 存 → 2 表示 0.02）：|时序 IC| 低于它的因子默认折叠。
    val icGate = DisplayPrefs.factorIcGate / 100.0
    val factorCfg = remember(factorWindow, DisplayPrefs.factorSets, DisplayPrefs.factorWeakPct) {
        FactorConfig(
            window = factorWindow,
            groups = factorGroupsFrom(DisplayPrefs.factorSets),
            weakThreshold = DisplayPrefs.factorWeakPct / 100.0,
        )
    }
    val factorTarget = factorSecid?.let { id -> result.quotes.firstOrNull { it.secid == id } }
        ?: result.quotes.firstOrNull()
    val barsKey = remember(mode, factorTarget?.secid, factorWindow, refresh, factorOn) {
        listOf(mode.name, factorTarget?.secid ?: "-", factorWindow, refresh, factorOn)
    }
    val factorBars = rememberLiveData(barsKey, FactorBars()) {
        val secid = factorTarget?.secid
        if (mode != QuantMode.FACTOR || secid == null || !factorOn) Result.Ok(FactorBars())
        else loadFactorBars(state.repo, secid, factorWindow)
    }
    // factorRank 自己会在 K 线不足 30 根时返回空表（不返回 0 值假数据），这里不再二次判断。
    val allScores = remember(factorBars.bars, factorCfg) { factorRank(factorBars.bars, factorCfg) }
    // 时序 IC：每个因子在最近 20 个截面上「分数 vs 将来 5 日收益」的相关系数（样本内）。
    // 只在 bar 够长时才算，K 线不足返回空表 → 门槛不生效（宁可全显示，也别把因子误折叠）。
    // 挪到 os-compute（perf 的 ComputePipeline）：20 截面 × 14 因子原本在组合线程上算 5–23ms，
    // 切票时那几帧就是掉帧的来源。现在组合线程一个字都不算，结果回来再重排一次表。
    val icMap = rememberLiveData(
        listOf<Any?>("factorIc", factorBars.bars, factorCfg, factorOn),
        emptyMap<String, Double>(),
    ) {
        if (!factorOn) Result.Ok(emptyMap()) else Result.Ok(factorIcAsync(factorBars.bars, factorCfg))
    }
    // 排序口径 / 弱因子开关都由设置页控制，必须进 key：否则改了设置这一页不会重排。
    val shownScores = remember(
        allScores, factorCfg, pinned, DisplayPrefs.factorRank, DisplayPrefs.showWeakFactors, icMap, icGate,
    ) {
        // 「显示弱因子」关掉时，|score| < 阈值的当噪声滤掉（阈值同样来自设置页）。
        val base = if (DisplayPrefs.showWeakFactors) allScores
        else allScores.filter { abs(it.score) >= factorCfg.weakThreshold }
        // IC 门限：|IC| 不到门槛的因子在这只票这段历史上没有预测力，默认折叠；

        // 没有 IC 的（样本太少 / 该因子缺历史）用 1.0 兜底 = 放行，不误伤。
        val gated = if (icMap.isEmpty() || DisplayPrefs.showWeakFactors) base
        else base.filter { abs(icMap[it.id] ?: 1.0) >= icGate }
        arrangeScores(gated, DisplayPrefs.factorRank)
    }
    // 置顶因子单独拎出来画（放在整表最前），这样它不破坏分组头的连续性。
    val pinnedScore = remember(shownScores, pinned) { shownScores.firstOrNull { it.id == pinned } }

    val strategy = Strategies.byId(strategyId)
    val activeFilter = draft.toFilter()
    // 预设的"标准形态"：用来判断面板是否被手改过（「套用预设」会不会覆盖东西）
    val presetDraft = remember(strategy.id) { FilterDraft.from(strategy.filter) }
    val compact = DisplayPrefs.compact
    val sectionGap = if (compact) 10.dp else 14.dp
    val cardPad = DisplayPrefs.cardPadding
    val selectStrategy: (String) -> Unit = { id ->
        val s = Strategies.byId(id)
        strategyId = id
        draft = FilterDraft.from(s.filter)
        applied = draft
        sortKey = s.sortBy
    }

    // 滚动期冻结（同自选/行情）：量化结果表行多、每行带 sparkline，滚动时不重算 Path。
    // 名字必须避开本页既有的 `pinned: String?`（因子置顶 id），否则局部变量撞名直接编不过。
    val pinnedList = com.ceres.ui.perf.rememberPinnedList()
    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        state = pinnedList.state,
        contentPadding = PaddingValues(top = if (compact) 10.dp else 14.dp, bottom = 96.dp),
    ) {
        item {
            PageColumn {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        TitleLine(
                            lastRun = remember(result) { QuantRuns.all().firstOrNull() },
                            mode = mode,
                        )
                        Text(
                            if (mode == QuantMode.FACTOR && !factorOn) "因子打分已关闭 · 去设置里打开"
                            else if (mode == QuantMode.FACTOR) "${allScores.size} 个因子 · 样本内打分 · |IC|<${fmt(icGate, 2)} 折叠（IC=相关系数）"
                            // 闭市时段不许写「实时筛选」（UI 审计 UI-B-115）：筛选读的是最后一笔快照。
                            else "${Strategies.presets.size} 个预设 · " +
                                if (sessionOpenNow()) "实时筛选" else "按最后一笔快照筛选（非交易时段）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    SourceBadge(result)
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        item {
            // chip 行贴边：本身带 16dp contentPadding，才能让首尾 chip 露出「还能滑」的暗示
            StrategyChips(selected = strategyId, onSelect = selectStrategy)
            PageColumn {
                Spacer(Modifier.height(if (compact) 8.dp else 10.dp))
                StrategyCard(
                    strategy = strategy,
                    filterSummary = activeFilter.summary(),
                    // 条件数必须数**预设自己**（2026-12-18 qshot-a B6）：原来数面板草稿，
                    // 「低估值蓝筹」卡写 2 个条件，同一条预设的结果页写 5 条（漏 ROE/股息/现金流）。
                    conditions = strategy.filter.activeCount(),
                    sortLabel = sortKey.label,
                    padding = cardPad,
                    // 面板被手改过 / 预设已原样生效：按钮文案跟着变。

                    dirty = draft != presetDraft,
                    applied = applied == presetDraft && sortKey == strategy.sortBy,
                    // 「套用预设」= 把预设条件写回面板并立即重扫（跳过 300ms 防抖）
                    onApply = {
                        draft = presetDraft
                        applied = draft
                        sortKey = strategy.sortBy
                        refresh++
                    },
                )
                Spacer(Modifier.height(sectionGap))
            }
        }


        if (mode == QuantMode.FACTOR) {
            item {
                PageColumn {
                    if (!factorOn) {
                        // 总开关关掉：明确说"关着、去哪开"，不摆一张空表让人以为算不出来。
                        OsCard(padding = cardPad, radius = 16.dp) {
                            Text(
                                "因子打分已关闭",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.W500,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "设置 › 显示 › 因子 › 启用因子打分，打开后这一页会对当前命中的第一只票算 14 个因子。" +
                                    "关闭状态下不请求 K 线、不跑打分，选股（条件筛选）不受影响。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        FactorPanel(
                            quotes = result.quotes,
                            target = factorTarget,
                            source = result.source,
                            onRetry = { refresh++ },
                            bars = factorBars,
                            scores = shownScores.filter { it.id != pinned },
                            pinnedScore = pinnedScore,
                            total = allScores.size,
                            cfg = factorCfg,
                            pinned = pinned,
                            window = factorWindow,
                            compact = compact,
                            padding = cardPad,
                            icMap = icMap,
                            icGate = icGate,
                            onPick = { factorSecid = it.secid },
                            onPin = { id -> pinned = if (pinned == id) null else id },
                            onOpen = { q ->
                                state.openSecurity(q.secid, q.name, result.quotes.map { it.secid to it.name })
                            },
                            onWatch = { q ->
                                com.ceres.ui.quant.PoolStore.add(
                                    kind = com.ceres.ui.quant.PoolKind.WATCH,
                                    secid = q.secid,
                                    name = q.name,
                                    nowMs = System.currentTimeMillis(),
                                    price = q.price,
                                    reason = "手动加入（${strategy.name}）",
                                    intersect = false,
                                )
                                state.say("已加入观察池（量化 › 池子）")
                            },
                        )
                    }
                    Spacer(Modifier.height(sectionGap))
                }
            }
        }

        item {
            PageColumn {
                SegmentedRow(
                    options = QuantMode.entries.toList(),
                    selected = mode,
                    label = { it.label },
                    onSelect = { mode = it },
                )
                Spacer(Modifier.height(sectionGap))
            }
        }

        if (mode == QuantMode.PICK) {
            item {
                PageColumn {
                    FilterPanel(
                        draft = draft,
                        padding = cardPad,
                        onChange = { draft = it },
                        onReset = {
                            strategyId = Strategies.custom.id
                            draft = FilterDraft()
                            applied = draft
                            refresh++
                        },
                        onRun = {
                            applied = draft
                            refresh++
                        },
                        scanning = result.loading,
                    )
                    Spacer(Modifier.height(sectionGap))
                }
            }

            item {
                PageColumn {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "排序",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                SortChips(selected = sortKey, onSelect = { sortKey = it })
                PageColumn {
                    Spacer(Modifier.height(if (compact) 10.dp else 12.dp))
                    ResultHeader(result)
                    // v2 打分的口径行：分数是**相对本批候选**的横截面分，必须把批大小与覆盖写出来，
                    // 否则同一个 82 分在 6 只和 5000 只的池里含义完全不同（那是"看着是数字其实说谎"）。
                    result.scores.values.firstOrNull()?.let { s ->
                        // AI 口径行（T-082）：只研判前 N 只、有分歧的几只单独报数。
                        // "分歧 ≥20" 是硬门槛，低于它的差异属于噪声，不必每次都吓人。
                        val aiJudged = result.aiVerdicts.values.count { it.score != null }
                        val aiSplit = result.aiVerdicts.values.count { v ->
                            val s0 = result.scores[v.secid]?.total
                            v.score != null && s0 != null && kotlin.math.abs(s0 - v.score!!) >= 20.0
                        }
                        // r8q-05：原写「相对本批 12 只」，12 是 AI **抽样**只数、不是横截面批大小，
                        // 两者被读成同一件事。现在分开：批大小 = `scores.size`（横截面分位就在这批里算），
                        // AI 抽样单独说，并给出它在命中集里的位置（前 K 只）。
                        val hitsTotal = result.scan.hits
                        val aiLine = if (result.aiVerdicts.isEmpty()) "" else
                            " · AI 抽样 $aiJudged 只" +
                            (if (hitsTotal > aiJudged) "（命中 $hitsTotal 只里的前 $aiJudged 只）" else "") +
                            if (aiSplit > 0) "（分歧 ≥20 的 $aiSplit 只）" else ""
                        Text(
                            "评分：${result.weightsLabel}权重 · 横截面（本批 ${result.scores.size} 只）· " +
                                com.ceres.ui.quant.QuantScore.coverageLine(s) + aiLine +

                                // 在口径行里说清：有分算不出来是**因子覆盖 0**，不是"评分为 0"。
                                if (result.scores.values.any { it.total == null })
                                    " · 部分行评分未评（因子全缺，行内显示「—」而不是 0）" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    ColumnHeader()
                }
            }

            if (result.loading) {
                item {
                    PageColumn {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            repeat(4) { SkeletonBlock(null, 34.dp) }

                            // 走十几秒，别的阶段不画——宁可写"正在筛选…"也不给一条永远停在 0% 的假条。
                            var liveTick by remember { mutableIntStateOf(0) }
                            LaunchedEffect(result.loading) {
                                // R10-B r10-07：改前是"每 200ms 无条件 `liveTick++`" = 5 次/秒重组整块，
                                // 而全市场扫描是**分钟级**的（一次加载至少 300 次重组）。`QuantLive` 的
                                // label 只在**相位/百分比跨档**时才变，改成一个 5% 档位门控：整轮 ≤20 次。
                                // 顺带修掉一个旧毛病：`fraction()` 为 null（相位不明）时算 -1，只写一次。
                                var lastStep = Int.MIN_VALUE
                                while (result.loading) {
                                    kotlinx.coroutines.delay(400)
                                    val step = runCatching {
                                        ((QuantLive.fraction() ?: 0f) * 20f).toInt()
                                    }.getOrDefault(-1)
                                    if (step != lastStep) {
                                        lastStep = step
                                        liveTick++
                                    }
                                }
                            }
                            val liveLabel = if (liveTick >= 0) QuantLive.label() else null
                            if (liveLabel != null) {
                                LinearProgressIndicator(
                                    progress = { QuantLive.fraction() ?: 0f },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(
                                    liveLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {

                                // 只画一行字，看起来"什么都没在跑"。扫描全市场是几秒钟的黑盒
                                // （数据层一次翻 70 页），给不出可信百分比，但**必须**给"在动"
                                // 的证据——用不定长进度条，而不是一条停在 0% 的假条。
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                Text(
                                    "正在筛选全市场（这一步在数据层翻页，给不出百分比）…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            itemsIndexed(result.quotes, key = { _, q -> q.secid }, contentType = { _, _ -> "result" }) { _, q ->
                com.ceres.ui.perf.ScrollFreeze.countRow()
                PageColumn {
                    QuantRow(
                        quote = q,
                        score = result.scores[q.secid],
                        watched = state.isWatching(q.secid),
                        onOpen = { state.openSecurity(q.secid, q.name, result.quotes.map { it.secid to it.name }) },
                        onToggleWatch = { state.toggleWatch(q.secid) },
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        thickness = 0.6.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                    )
                }
            }

            if (!result.loading && result.quotes.isEmpty()) {
                item {
                    PageColumn { EmptyState(result) }
                }
            }
        }


        item {
            PageColumn {
                Spacer(Modifier.height(16.dp))
                Text(
                    "条件在客户端再校验一次；「榜单降级」只覆盖榜单样本，不等于全市场扫描。盈亏自担，不构成投资建议。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
        }
    }
}

/** 统一页边距的容器：让 chip 行能贴边，其它内容仍留 16dp。 */
@Composable
private fun PageColumn(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = PagePad)) { content() }
}


@Composable
private fun TitleLine(lastRun: QuantRuns.Run? = null, mode: QuantMode = QuantMode.PICK) {
    Column {
        Text(
            if (mode == QuantMode.FACTOR) "因子实验室" else "条件选股",
            fontSize = 26.sp,
            fontWeight = FontWeight.W500,
            letterSpacing = (-0.5).sp,
        )

        if (lastRun != null) {
            Text(
                "上次：${lastRun.strategyLabel} · 命中 ${lastRun.hits} 只 · " +
                    com.ceres.ui.quant.AnalysisTime.fmt(lastRun.atMs),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StrategyChips(selected: String, onSelect: (String) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PagePad),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(Strategies.chips, key = { it.id }) { s ->
            Chip(text = s.name, active = s.id == selected, onClick = { onSelect(s.id) })
        }
    }
}

@Composable
private fun SortChips(selected: SortKey, onSelect: (SortKey) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PagePad),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(SortKey.entries, key = { it.name }) { k ->
            Chip(text = k.label, active = k == selected, onClick = { onSelect(k) }, compact = true)
        }
    }
}

@Composable
private fun Chip(text: String, active: Boolean, onClick: () -> Unit, compact: Boolean = false) {
    val bg = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        Modifier
            .clip(OsShapes.pill)
            .background(bg)
            .clickable { onClick() }
            .padding(
                horizontal = if (compact) 12.dp else 14.dp,
                vertical = if (compact) 6.dp else 8.dp,
            ),
    ) {
        Text(
            text,
            style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
            color = fg,
            maxLines = 1,
        )
    }
}

/** 顶部数据源徽标：蓝=真接口，橙=榜单降级，红灰=没数据。 */
@Composable
private fun SourceBadge(result: QuantResult) {
    val pal = Pal.current
    val color = when (result.source) {
        QuantSource.SCREEN -> pal.accent
        // G-03：全市场首扫中 ≠ 没数据，用强调色（不是灰）。
        QuantSource.WARMING -> pal.accent
        // 失败态别用 pal.down：绿在这套配色里是"跌/正常"，把这个色当"没数据"会把
        // 「涨跌语义」和「状态语义」混在一根轴上。灰（pal.flat）才读得出"没有内容"。
        QuantSource.NONE -> pal.flat
    }
    val label = when {
        result.source == QuantSource.WARMING -> result.source.label
        result.loading -> "筛选中"
        else -> result.source.label
    }
    Row(
        Modifier
            .clip(OsShapes.pill)
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(OsShapes.pill).background(color))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

/** 占位回调：用来判断调用方是否提供了「应用」动作（避免为它引入可空函数类型）。 */
private val NO_APPLY: () -> Unit = {}

/** 策略说明卡：名称 + 排序口径 + 一句人话描述 + 现算的条件摘要。 */
@Composable
private fun StrategyCard(
    strategy: Strategy,
    filterSummary: String,
    conditions: Int,
    sortLabel: String,
    padding: Dp,
    /** 面板条件是否已偏离预设（偏离时「套用预设」会覆盖手改内容，必须说出来）。 */
    dirty: Boolean = false,
    /** 预设条件是否已原样生效（生效后按钮变成不可点的「已套用」）。 */
    applied: Boolean = false,
    onApply: () -> Unit = {},
) {
    val pal = Pal.current
    val src = remember { MutableInteractionSource() }
    OsCard(
        modifier = Modifier.fillMaxWidth().pressScale(src),
        radius = 16.dp,
        padding = padding,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(strategy.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Tag("$sortLabel 排序", pal.accent)
            Box(Modifier.weight(1f))
            Text(
                if (conditions > 0) "$conditions 个条件" else "不设条件",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onApply !== NO_APPLY) {
                Spacer(Modifier.width(4.dp))
                if (applied && !dirty) {
                    Text(
                        "已套用",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                } else {
                    Text(
                        "套用预设 ›",
                        style = MaterialTheme.typography.labelMedium,
                        color = pal.accent,
                        modifier = Modifier
                            .clip(OsShapes.thumb)
                            .clickable { onApply() }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            strategy.desc,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 16.sp,
        )
        Spacer(Modifier.height(7.dp))
        Text(
            filterSummary,
            style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
            color = pal.accent,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        // 派生条件（5 日涨幅 / 距 60 日高 / MA 距离）不是估算：由真实成交额/成交量与日线算出来。

        if (strategy.filter.hasRichAxes && strategy.filter.hasDerivedAxes) {
            Spacer(Modifier.height(4.dp))
            Text(
                "含派生条件 · 由真实成交额/成交量与日线计算",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (dirty) {
            Spacer(Modifier.height(4.dp))
            Text(
                "面板条件已手改 · 套用预设会覆盖成「${strategy.summary}」",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 条件面板：三条区间滑杆（各自带单位与数值输入）+ 市值/成交额数值输入 + 执行按钮。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterPanel(
    draft: FilterDraft,
    padding: Dp,
    onChange: (FilterDraft) -> Unit,
    onReset: () -> Unit,
    onRun: () -> Unit,
    scanning: Boolean,
) {
    val pal = Pal.current
    OsCard(Modifier.fillMaxWidth(), radius = 16.dp, padding = padding) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("筛选条件", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Text(
                "拖动即生效 · 300ms 防抖",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Box(Modifier.weight(1f))
            TextButton(
                onClick = onReset,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(26.dp),
            ) {
                Text("重置", style = MaterialTheme.typography.labelMedium)
            }
        }

        RangeCond(
            label = "涨跌幅",
            range = draft.pctRange,
            bounds = FilterDraft.PCT_MIN..FilterDraft.PCT_MAX,
            unit = "%",
            decimalPlace = 1,
            signed = true,
            onChange = { onChange(draft.copy(minPct = it.start, maxPct = it.endInclusive)) },
        )
        RangeCond(
            label = "换手率",
            range = draft.turnoverRange,
            bounds = FilterDraft.TURNOVER_MIN..FilterDraft.TURNOVER_MAX,
            unit = "%",
            onChange = { onChange(draft.copy(minTurnover = it.start, maxTurnover = it.endInclusive)) },
        )
        RangeCond(
            label = "市盈率",
            range = draft.peRange,
            bounds = FilterDraft.PE_MIN..FilterDraft.PE_MAX,
            unit = "倍",
            decimalPlace = 0,
            maxHint = "不限",
            onChange = { onChange(draft.copy(minPe = it.start, maxPe = it.endInclusive)) },
        )

        ConditionRow("市值") {
            NumField(draft.minCapYi, decimals = 0, width = 62.dp) { v ->
                if (v != null) onChange(draft.copy(minCapYi = v))
            }
            UnitText("~")
            if (draft.maxCapYi >= FilterDraft.CAP_MAX_YI - 0.5f) {
                GhostField("不限", 62.dp)
            } else {
                NumField(draft.maxCapYi, decimals = 0, width = 62.dp) { v ->
                    if (v != null) onChange(draft.copy(maxCapYi = v))
                }
            }
            UnitText("亿")
        }
        ConditionRow("成交额") {
            NumField(draft.minAmountYi, decimals = 1, width = 62.dp) { v ->
                if (v != null) onChange(draft.copy(minAmountYi = v))
            }
            UnitText("亿 以上")
            Spacer(Modifier.weight(1f))
            Text(
                if (draft.minAmountYi <= 0.01f) "0 = 不限" else "低于此值剔除",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                maxLines = 1,
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (scanning) "筛选中…" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.weight(1f))
            Button(
                onClick = onRun,
                shape = OsShapes.control,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 0.dp),
                modifier = Modifier.height(36.dp),
                colors = ButtonDefaults.buttonColors(containerColor = pal.accent, contentColor = MaterialTheme.colorScheme.surface),
            ) {
                Text("执行筛选", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun ConditionRow(label: String, content: @Composable RowScope.() -> Unit) {
    val top = if (DisplayPrefs.compact) 7.dp else 9.dp
    Row(Modifier.fillMaxWidth().padding(top = top), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(52.dp),
            maxLines = 1,
        )
        content()
    }
}

@Composable
private fun UnitText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 5.dp),
        maxLines = 1,
    )
}

/** 只读占位框（「不限」），和可编辑框同一尺寸，避免行高跳动。 */
@Composable
private fun GhostField(text: String, width: Dp) {
    Box(
        Modifier
            .width(width)
            .clip(RoundedCornerShape(7.dp))
            // 用 onSurface 叠 alpha 而不是 surfaceContainer*：浅色主题下后者与卡片同色，框会消失
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f))
            .padding(vertical = 5.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 一条区间条件，横排以省高度：左边「标签 + 上下限输入 + 单位」，右边 RangeSlider。
 * 竖排版本（标签行 + 整宽滑杆）在 393dp 宽下一屏只塞得进一条结果，太亏。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangeCond(
    label: String,
    range: ClosedFloatingPointRange<Float>,
    bounds: ClosedFloatingPointRange<Float>,
    unit: String,
    decimalPlace: Int = 1,
    signed: Boolean = false,
    maxHint: String? = null,
    onChange: (ClosedFloatingPointRange<Float>) -> Unit,
) {
    val pal = Pal.current
    val atMax = range.endInclusive >= bounds.endInclusive - 0.001f
    val atStart = range.start <= bounds.start + 0.001f
    // 两端都顶到边界 = 这条条件实际不生效。此时整条滑杆若还是 primary 蓝，
    // 看起来像"已选全部并已生效"，语义正好相反 —— 换成中性色、标签补「不限」。
    val unrestricted = atStart && atMax
    Row(
        Modifier.fillMaxWidth().padding(top = if (DisplayPrefs.compact) 5.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(148.dp)) {
            Text(
                if (unrestricted) "$label · 不限" else label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                NumField(range.start, decimals = decimalPlace, width = 45.dp, signed = signed) { v ->
                    if (v != null) onChange(v.coerceIn(bounds.start, range.endInclusive)..range.endInclusive)
                }
                Text(
                    "~",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 3.dp),
                )
                if (atMax && maxHint != null) {
                    GhostField(maxHint, 45.dp)
                } else {
                    NumField(range.endInclusive, decimals = decimalPlace, width = 45.dp, signed = signed) { v ->
                        if (v != null) onChange(range.start..v.coerceIn(range.start, bounds.endInclusive))
                    }
                }
                Text(
                    unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp),
                    maxLines = 1,
                )
            }
        }
        RangeSlider(
            value = range,
            onValueChange = onChange,
            valueRange = bounds,
            modifier = Modifier.weight(1f)
                .height(if (DisplayPrefs.compact) 24.dp else 28.dp)
                // 读屏只会念一个裸数字，不知道这是哪条条件、下界上界各是多少。
                // 只加 stateDescription，不动尺寸/颜色/交互。
                .semantics {
                    stateDescription = "$label " +
                        (if (atStart) "不限" else "${range.start}$unit") +
                        " 到 " +
                        (if (atMax) "不限" else "${range.endInclusive}$unit")
                },
            colors = SliderDefaults.colors(
                thumbColor = if (unrestricted) MaterialTheme.colorScheme.onSurfaceVariant else pal.accent,
                activeTrackColor = if (unrestricted) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f) else pal.accent,
                inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
            ),
        )
    }
}

/**
 * 紧凑数值输入。非聚焦时显示外部值（拖滑杆立刻反映），聚焦后切成自己的缓冲，
 * 避免「输入 3 → 外部格式化成 3.0 → 光标跳回」。空串表示不限。
 */
@Composable
private fun NumField(
    value: Float,
    decimals: Int = 1,
    width: Dp = 54.dp,
    signed: Boolean = false,
    onChange: (Float?) -> Unit,
) {
    val pal = Pal.current
    var editing by remember { mutableStateOf(false) }
    var buf by remember { mutableStateOf("") }
    val shown = if (editing) buf else {
        val t = trimNum(value.toDouble(), decimals)
        if (signed && value > 0) "+$t" else t
    }
    BasicTextField(
        value = shown,
        onValueChange = { raw ->
            buf = raw.filter { it.isDigit() || it == '.' || it == '-' }.take(8)
            onChange(FastDouble.parseFloat(buf))
        },
        singleLine = true,
        textStyle = TextStyle(
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            fontFeatureSettings = "tnum",
        ),
        cursorBrush = SolidColor(pal.accent),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier
            .width(width)
            .onFocusChanged { st ->
                if (st.isFocused && !editing) buf = trimNum(value.toDouble(), decimals)
                editing = st.isFocused
            }
            .clip(RoundedCornerShape(7.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
            .padding(horizontal = 4.dp, vertical = 5.dp),
    )
}

/** 结果区抬头：命中数、样本量、数据来源、降级原因。 */
@Composable
private fun ResultHeader(result: QuantResult) {
    Column(Modifier.fillMaxWidth()) {
        // 命中数取哪一边：筛选接口的 `scanned` 是这次扫出来的**命中总数**（列表随后按
        // `filter.limit` 截断），榜单降级没有这个字段，只能用实际返回条数。

        val hitCount = if (result.source == QuantSource.SCREEN && result.scanned > result.quotes.size) {
            result.scanned
        } else {
            result.quotes.size
        }
        val truncated = hitCount > result.quotes.size
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    // G-03：后台全市场首扫中 —— 不是「筛选中」也不是「未取到数据」，文案与 note 同源。
                    result.source == QuantSource.WARMING -> "全市场首扫中…"
                    result.loading -> "筛选中"
                    // 「命中 0 只」是筛选成功之后的结论；接口失败时说成 0 命中等于冤枉条件。
                    result.source == QuantSource.NONE -> "未取到数据"
                    // 被 `filter.limit` 截断时必须说出来，否则"命中 81 只"配 40 行等于骗人。
                    truncated -> "命中 $hitCount 只 · 显示前 ${result.quotes.size} 只"
                    else -> "命中 $hitCount 只"
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    // G-03：首扫进度与"完成后自动重跑"直接写进抬头（note 来自 QuantWarmup.warmingNote）。
                    result.source == QuantSource.WARMING ->
                        result.note?.takeIf { it.isNotBlank() } ?: "后台首扫进行中，完成后自动重跑"
                    // 数据层说"没截断"才敢写全市场；采样/降级一律说样本，别把部分当全部。
                    // 只看 `scannedFull`：0 命中也是全市场扫出来的结论，
                    // 以前多一个 `scanned > 0` 的前置条件，把"全市场 0 只符合"写成了「取样（非全市场）」。
                    result.source == QuantSource.SCREEN && result.scannedFull ->
                        "全市场扫描 · ${result.source.label}"
                    // 取样档**不报数字**：`scanned` 是命中数，不是取样池大小（池子大小只在数据层
                    // `lastScreenDiag` 的 sample= 里），报出来就是一个新的假数字。具体取样情况由
                    // 数据层 note 那句人话交代（「取样被截断（非全市场）…」）。
                    result.source == QuantSource.SCREEN -> "取样（非全市场）· ${result.source.label}"
                    // 「未取到数据 · 无数据」是同义反复，这里补一句真有信息量的。
                    else -> "全市场快照未响应"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // r8p-01：抬头原来只印 hits/扫描面，缺依据只在**档位卡**上说；
            // 结果页/因子实验室抬头也得说 —— 否则"命中 3 只"与"缺 8 条依据"不同屏，

            result.scan.missingAxes.takeIf { it.isNotEmpty() }?.let { axes ->
                Spacer(Modifier.width(6.dp))
                Text(
                    "缺 ${axes.size} 条依据（${axes.take(3).joinToString("、")}" +
                        if (axes.size > 3) " 等" else "" + "）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.weight(1f))
        }
        val note = result.note
        if (!note.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth()) {
                Text("⚠", fontSize = 10.sp, color = WarnColor)
                Spacer(Modifier.width(4.dp))
                Text(
                    note,
                    style = TextStyle(fontSize = 10.sp, lineHeight = 14.sp),
                    color = WarnColor.copy(alpha = 0.9f),
                )
            }
        }
    }
}

/** 列头：名称/代码、最新、涨跌、换手、PE —— 与行内固定宽度一一对应。 */
@Composable
private fun ColumnHeader() {
    val c = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = if (DisplayPrefs.compact) 4.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("名称 / 代码", style = MaterialTheme.typography.labelSmall, color = c, modifier = Modifier.weight(1f))
        HeadCell("最新", 56.dp, c)
        HeadCell("涨跌", 60.dp, c)
        HeadCell("换手", 44.dp, c)
        HeadCell("PE", 38.dp, c)
        HeadCell("评分", 34.dp, c)
        Spacer(Modifier.width(26.dp))
    }
}

@Composable
private fun HeadCell(text: String, width: Dp, color: Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        textAlign = TextAlign.End,
        maxLines = 1,
        modifier = Modifier.width(width),
    )
}

/** 结果行：名称/代码 + 现价 + 涨跌幅 + 换手 + PE，右对齐 tabular 数字，行尾自选星标。 */
@Composable
private fun QuantRow(
    quote: Quote,
    score: com.ceres.ui.quant.ItemScore?,
    watched: Boolean,
    onOpen: () -> Unit,
    onToggleWatch: () -> Unit,
) {
    val pal = Pal.current
    val tone = when {
        !quote.hasPrice -> pal.flat
        quote.pct > 0.001 -> pal.up
        quote.pct < -0.001 -> pal.down
        else -> pal.flat
    }
    val rowV = if (DisplayPrefs.compact) 5.dp else 7.dp
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onOpen() }
            .padding(start = 8.dp, end = 4.dp, top = rowV, bottom = rowV),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 4.dp)) {
            Text(
                quote.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(1.dp))
            Text(
                quote.code,
                style = TextStyle(fontSize = 10.sp, fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                maxLines = 1,
            )
        }
        Box(Modifier.width(56.dp), contentAlignment = Alignment.CenterEnd) {
            NumText(if (quote.hasPrice) formatPrice(quote.price) else "—", tone, 14.sp, FontWeight.SemiBold)
        }
        Box(Modifier.width(60.dp), contentAlignment = Alignment.CenterEnd) {
            NumText(if (quote.hasPrice) String.format(Locale.US, "%+.2f%%", quote.pct) else "—", tone, 12.5.sp, FontWeight.SemiBold)
        }
        Box(Modifier.width(44.dp), contentAlignment = Alignment.CenterEnd) {
            NumText(
                String.format(Locale.US, "%.2f", quote.turnover),
                MaterialTheme.colorScheme.onSurfaceVariant,
                10.5.sp,
                FontWeight.Medium,
            )
        }
        Box(Modifier.width(38.dp), contentAlignment = Alignment.CenterEnd) {
            NumText(

                // 顺带查出来的同型问题）：
                //   pe > 0   → 数值；
                //   pe < 0   → 真亏损（东财 `f9` 给负值，实测 1.688180 君实生物-U = -134.49）；
                //   pe == 0  → **该源不给这一列**（`Quote.pe` 的 0 是"没有"，见 `Model.kt` 的
                //              同源约定；sina 腿就整列没有），必须印「—」，印「亏损」等于凭空
                //              给股票扣一顶亏损的帽子。
                when {
                    quote.pe > 0.0 -> String.format(Locale.US, "%.1f", quote.pe)
                    quote.pe < 0.0 -> "亏损"
                    else -> "—"
                },
                MaterialTheme.colorScheme.onSurfaceVariant,
                10.5.sp,
                FontWeight.Medium,
            )
        }
        // v2 评分列（0..100）：**相对本批候选**的横截面分，不是"满足度"。
        // 三种状态各印各的：有分 → 整数；一个因子都算不出 → 「—」（绝不许印 0，0 会被读成"最差"）；
        // 覆盖不足（< 12/18）→ 分数旁点一个小圆点，提示"这个分建立在很少几项上"。
        Box(Modifier.width(34.dp), contentAlignment = Alignment.CenterEnd) {
            val total = score?.total
            val weakCoverage = score != null && score.factorCoverage < 0.6
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                NumText(
                    if (total == null) "—" else total.toInt().toString(),
                    when {
                        total == null -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        total >= 70.0 -> pal.accent
                        total >= 40.0 -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                    },
                    11.sp,
                    if (total != null && total >= 70.0) FontWeight.SemiBold else FontWeight.Medium,
                )
                if (weakCoverage) {
                    Spacer(Modifier.width(1.dp))
                    Text("·", style = TextStyle(fontSize = 8.sp), color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
                }
            }
        }
        // 触控区 48×40dp（图标仍是 15dp）：26dp 的方块拇指根本按不准，且离右边缘太近。
        Box(
            Modifier
                .width(48.dp)
                .height(40.dp)
                .clip(OsShapes.pill)
                .clickable { onToggleWatch() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (watched) Icons.Filled.Star else Icons.Filled.StarBorder,
                contentDescription = if (watched) "移出自选" else "加入自选",
                // 未加自选时用弱化的 onSurfaceVariant（不靠 alpha 压暗，深浅主题都不会糊成一团）
                tint = if (watched) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/** 空态/错误态：一句结论 + 一句下一步，不留白屏。 */
@Composable
private fun EmptyState(result: QuantResult) {
    val pal = Pal.current
    val title: String
    val hint: String
    when (result.source) {
        QuantSource.WARMING -> {
            title = "全市场首扫中"
            hint = (result.note?.takeIf { it.isNotBlank() } ?: "后台正在扫全市场，约 1 分钟后就绪") +
                "。完成后自动重跑，不用守着；也可以点「执行筛选」手动再看。"
        }
        QuantSource.NONE -> {
            title = "数据源暂时不可用"
            hint = "全市场快照没取到数据。检查网络后点「执行筛选」重试，或先回行情页看行情是否正常。"
        }
        QuantSource.SCREEN -> {
            title = "没有符合条件的股票"
            hint = "当前条件太紧了：试试放宽涨跌幅区间、抬高 PE 上限，或者把成交额下限调回 0。"
        }
    }
    OsCard(Modifier.fillMaxWidth(), radius = 16.dp, padding = DisplayPrefs.cardPadding) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(22.dp).clip(OsShapes.pill).background(pal.accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Text("∅", fontSize = 12.sp, color = pal.accent)
            }
            Spacer(Modifier.width(8.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            hint,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 16.sp,
        )
    }
}

// ── 因子分段（refs/AlphaMaster 的可解释子集，算法全在 quant/FactorLab.kt）────────

/** 页面分段：选股列表 / 单标的因子打分。 */
private enum class QuantMode(val label: String) { PICK("选股"), FACTOR("因子") }

/** 取到的日线 + 失败原因（失败也要落到界面文案里，不能白屏）。 */
private data class FactorBars(val bars: List<Bar> = emptyList(), val error: String? = null)

/**
 * 取 K 线。窗口给 20/60/120，但固定要多要 120 根：
 * MA30 / 新高60 需要暖机，只拿窗口本身会导致窗口 20 时半数因子算不出来。
 */
private suspend fun loadFactorBars(
    repo: MarketRepository,
    secid: String,
    window: Int,
): Result<FactorBars> {
    val want = max(window, 120)
    return when (val r = repo.bars(secid, klt = 101, limit = want)) {
        is Result.Ok -> Result.Ok(FactorBars(r.value))
        is Result.Err -> Result.Ok(FactorBars(emptyList(), r.message))
    }
}


@Composable
private fun FactorPanel(
    quotes: List<Quote>,
    target: Quote?,
    bars: FactorBars,
    scores: List<FactorScore>,
    pinnedScore: FactorScore?,
    total: Int,
    cfg: FactorConfig,
    pinned: String?,
    window: Int,
    compact: Boolean,
    padding: Dp,
    source: QuantSource = QuantSource.SCREEN,
    onRetry: () -> Unit = {},
    icMap: Map<String, Double> = emptyMap(),
    icGate: Double = 0.0,
    onPick: (Quote) -> Unit,
    onPin: (String) -> Unit,
    onOpen: (Quote) -> Unit,

    onWatch: ((Quote) -> Unit)? = null,
) {
    val sub = MaterialTheme.colorScheme.onSurfaceVariant

    if (target == null) {
        // 两种完全不同的处境，不能共用一句话：

        val dead = source == QuantSource.NONE
        OsCard(padding = padding, radius = 16.dp) {
            Text(
                if (dead) "数据源暂不可达" else "还没有可评分的标的",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.W500,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                if (dead) {
                    "候选池没取到，也就没有标的可以算因子。检查网络后点「重试」（换市场、换策略都要先有数据）。"
                } else {
                    "因子表对「当前命中」里的第一只票打分。先在上面挑一个策略、或点「执行」跑一次筛选，再回来这里。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = sub,
            )
            if (dead) {
                Spacer(Modifier.height(2.dp))
                TextButton(
                    onClick = onRetry,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp),
                ) {
                    Text("重试", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        return
    }

    OsCard(padding = padding, radius = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(target.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.W500)
                    Spacer(Modifier.width(6.dp))
                    Text(target.code, style = MaterialTheme.typography.labelSmall, color = sub)
                }
                Text(
                    "${bars.bars.size} 根日线 · 窗口 $window · ${cfg.groups.size} 组因子",
                    style = MaterialTheme.typography.labelSmall,
                    color = sub,
                )
            }
            val comp = compositeScore(scores)
            if (scores.isNotEmpty()) {
                Column(horizontalAlignment = Alignment.End) {
                    NumText(
                        text = (if (comp >= 0) "+" else "") + fmt(comp, 2),
                        color = scoreColor(comp),
                        size = 15.sp,
                        weight = FontWeight.W500,
                    )
                    Text("综合评分", style = MaterialTheme.typography.labelSmall, color = sub)
                }
            }
            Spacer(Modifier.width(4.dp))
            if (onWatch != null) {
                TextButton(onClick = { onWatch(target) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text("观察", style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = { onOpen(target) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                Text("详情", style = MaterialTheme.typography.labelMedium)
            }
        }

        if (quotes.size > 1) {
            Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(quotes.take(12), key = { it.secid }) { q ->
                    Chip(text = q.name, active = q.secid == target.secid, onClick = { onPick(q) }, compact = true)
                }
            }
        }

        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))

        when {
            bars.error != null -> FactorEmpty("取不到 K 线：${bars.error}", "因子要用日线算，换个标的或稍后重试；选股列表不受影响。")
            bars.bars.isEmpty() -> FactorEmpty("正在取 K 线…", "首次进入会向行情接口要最近 120 根日线。")
            scores.isEmpty() && total > 0 -> FactorEmpty(
                "全部因子都在弱区间（|强度| < ${cfg.weakThreshold}）",
                "设置页「显示弱因子」打开后可以看完整 ${total} 个因子。",
            )
            scores.isEmpty() -> FactorEmpty(
                "K 线不足 ${max(window, 30)} 根，算不了因子",
                "只有 ${bars.bars.size} 根，均线与新高窗口还没暖机，硬算出来的数只会误导。",
            )
            else -> {
                val totalShown = scores.size + (if (pinnedScore != null) 1 else 0)
                FactorHead(pinnedScore != null, totalShown, total)

                if (icMap.isNotEmpty()) {
                    val folded = (total - totalShown).coerceAtLeast(0)
                    Text(
                        if (folded > 0) "|IC| < ${fmt(icGate, 2)} 折叠 $folded 个（开「显示弱因子」可看全）"
                        else "|IC| < ${fmt(icGate, 2)} 全部达标",
                        style = MaterialTheme.typography.labelSmall,
                        color = sub.copy(alpha = 0.8f),
                        modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 2.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // 排序口径（与设置页 DisplayPrefs.factorRank 同一个键）+ 折叠图例，一行解决
                var legendOpen by remember { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("排序", style = MaterialTheme.typography.labelSmall, color = sub)
                    Spacer(Modifier.width(6.dp))
                    RankChip("综合", DisplayPrefs.factorRank == FactorRankMode.SCORE) {
                        DisplayPrefs.factorRank = FactorRankMode.SCORE; DisplayPrefs.save()
                    }
                    RankChip("强度", DisplayPrefs.factorRank == FactorRankMode.STRENGTH) {
                        DisplayPrefs.factorRank = FactorRankMode.STRENGTH; DisplayPrefs.save()
                    }
                    RankChip("数值", DisplayPrefs.factorRank == FactorRankMode.PCT) {
                        DisplayPrefs.factorRank = FactorRankMode.PCT; DisplayPrefs.save()
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (legendOpen) "图例 ▾" else "图例 ▸ 红=偏多 绿=偏空",
                        style = MaterialTheme.typography.labelSmall,
                        color = sub.copy(alpha = 0.8f),
                        modifier = Modifier
                            .clip(OsShapes.badge)
                            .clickable { legendOpen = !legendOpen }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
                if (legendOpen) {
                    Text(
                        "强弱条：红=偏多、绿=偏空，长度=|强度|。数值列不上色，避免和「红涨绿跌」的价格语义打架。\n" +
                            "IC 是这只票最近 20 个截面上「因子分数 vs 将来 5 日收益」的时序相关，" +
                            "|IC| 低于设置里的门限就折叠 —— 那是样本内结论，不是全市场 IC。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 2.dp),
                    )
                }
                // 置顶因子单独一段，避免它把某一组的行拆成两截（组头会重复出现）
                if (pinnedScore != null) {
                    GroupRow("置顶", 1, compact)
                    FactorRow(
                        pinnedScore,
                        active = true,
                        weak = false,
                        compact = compact,
                        onClick = { onPin(pinnedScore.id) },
                        weakIc = abs(icMap[pinnedScore.id] ?: 1.0) < icGate,
                    )
                }
                var lastGroup: FactorGroup? = null
                scores.forEach { s ->
                    if (s.group != lastGroup) {
                        lastGroup = s.group
                        GroupRow(s.group.label, scores.count { it.group == s.group }, compact)
                    }
                    FactorRow(
                        s,
                        active = false,
                        weak = abs(s.score) < cfg.weakThreshold,
                        compact = compact,
                        onClick = { onPin(s.id) },
                        weakIc = abs(icMap[s.id] ?: 1.0) < icGate,
                    )
                }
            }
        }

        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
        Text(
            "因子取自 refs/AlphaMaster 的特征库（公式已抄进 FactorLab.kt 注释），手机端用固定尺度近似代替 200 根稳健归一化。" +
                "打分只针对这一只票的历史 K 线，是样本内结论，不是全市场排名。",
            style = MaterialTheme.typography.labelSmall,
            color = sub.copy(alpha = 0.8f),
        )
    }
}

@Composable
private fun FactorEmpty(title: String, detail: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(4.dp))
        Text(
            detail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FactorHead(hasPinned: Boolean, shown: Int, total: Int) {
    val c = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = if (DisplayPrefs.compact) 4.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (!hasPinned) "因子 $shown/$total · 点名字置顶" else "已置顶一个因子 · 再点取消",
            style = MaterialTheme.typography.labelSmall,
            color = c,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        HeadCell("数值", 50.dp, c)
        HeadCell("单位", 28.dp, c)
        Spacer(Modifier.width(4.dp))
        HeadCell("强弱", 40.dp, c)
    }
}

/** 排序口径小胶囊：和设置页写同一个键（DisplayPrefs.factorRank），两边永远同步。 */
@Composable
private fun RankChip(label: String, active: Boolean, onClick: () -> Unit) {
    val pal = Pal.current
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = if (active) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier
            .padding(end = 4.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (active) pal.accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
            .clickable { onClick() }
            .padding(horizontal = 9.dp, vertical = 4.dp),
    )
}

@Composable
private fun GroupRow(label: String, count: Int, compact: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(top = if (compact) 6.dp else 8.dp, bottom = 2.dp, start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.W500,
            color = Pal.current.accent,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "$count",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        )
    }
}

/**
 * 一行因子：名称（可点，置顶排序） + 数值（带单位，右对齐 tabular） + 强弱条 + 一句话解读。
 * 强弱条按 |score| 填充、按正负取涨跌色：正=偏多、负=偏空，与全站红涨绿跌一致。
 */
@Composable
private fun FactorRow(
    s: FactorScore,
    active: Boolean,
    weak: Boolean,
    compact: Boolean,
    onClick: () -> Unit,

    // 但整行压暗并在说明后加「· IC 低」，让它和有效因子一眼可分。
    weakIc: Boolean = false,
) {
    val pal = Pal.current
    // 数值本身不带涨跌含义（「距新高 -1.6%」是强不是跌），所以文字走中性色，
    // 只有强弱条按 score 上色，避免和「红涨绿跌」的价格语义打架。
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val valueColor = if (weakIc) dim.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurface
    val barColor = if (weak || weakIc) dim.copy(alpha = 0.5f) else scoreColor(s.score)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(OsShapes.chip)
            .then(if (active) Modifier.background(pal.raisedSurface) else Modifier)
            .then(if (weakIc) Modifier.alpha(0.72f) else Modifier)
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = if (compact) 5.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                s.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (active) FontWeight.W500 else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (weakIc) s.note + " · IC 低" else s.note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(4.dp))
        NumText(
            text = fmt(s.value, factorDecimals(s)),
            color = valueColor,
            size = 12.sp,
            modifier = Modifier.width(50.dp),
            columnWidth = 50.dp,
        )
        // 单位独立一列：% / %/根 / σ / 倍 / 转 混在同一列会把数字位挤歪，扫表时对不齐
        Text(
            s.unit,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            maxLines = 1,
            textAlign = TextAlign.Start,
            modifier = Modifier.width(28.dp),
        )
        Spacer(Modifier.width(4.dp))
        StrengthBar(s.score, barColor, Modifier.width(40.dp))
    }
}

/** 数值小数位：九转是计数、量比/σ 一位就够，涨跌幅类一位。 */
private fun factorDecimals(s: FactorScore): Int = when {
    s.unit == "转" -> 0
    abs(s.value) >= 100 -> 0
    else -> 1
}

/** 强弱条：4dp 高、40dp 宽的底槽 + 按 |score| 填充，比纯文字更容易一眼扫出强弱。 */
@Composable
private fun StrengthBar(score: Double, color: Color, modifier: Modifier = Modifier) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(modifier.height(6.dp).clip(RoundedCornerShape(3.dp)).background(track)) {
        val frac = abs(score).coerceIn(0.0, 1.0).toFloat()
        if (frac > 0.02f) {
            Box(
                Modifier
                    .fillMaxWidth(frac)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(color),
            )
        }
    }
}

/** 因子强弱色：正=涨色、负=跌色、0 附近=中性色。 */
@Composable
private fun scoreColor(score: Double): Color {
    val pal = Pal.current
    return when {
        score > 0.02 -> pal.up
        score < -0.02 -> pal.down
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}
