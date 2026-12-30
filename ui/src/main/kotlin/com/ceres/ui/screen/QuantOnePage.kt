package com.ceres.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.screen.QuantWarmup
import com.ceres.data.screen.QuantWarmupState
import com.ceres.ui.AppState
import com.ceres.ui.theme.Pal
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.theme.OsMetrics
import com.ceres.ui.data.PageDump
import com.ceres.ui.quant.OneEvent
import com.ceres.ui.quant.OnePhase
import com.ceres.ui.quant.OneRow
import com.ceres.ui.quant.OneState
import com.ceres.ui.quant.QuantMode
import com.ceres.ui.quant.QuantScore
import com.ceres.ui.quant.Strategies
import com.ceres.ui.quant.FilterDraft
import com.ceres.ui.quant.aiBatch
import com.ceres.ui.quant.screeningFilter
import com.ceres.ui.quant.loadQuantPage
import com.ceres.ui.quant.progressText
import com.ceres.ui.quant.reduce
import com.ceres.ui.quant.thresholdLine
import com.ceres.ui.quant.WATCHLIST_PRESET_ID
import com.ceres.ui.quant.QuantMemo
import com.ceres.ui.quant.QuantResult
import com.ceres.ui.quant.QuantSaved
import com.ceres.ui.quant.QuantRowProbe
import com.ceres.ui.quant.countHits
import com.ceres.ui.quant.dataTimeLine
import com.ceres.ui.quant.rowsForThreshold
import com.ceres.data.screen.LocalScreen
import com.ceres.data.status.SecurityStatusStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.ceres.ui.quant.allRows
import com.ceres.ui.quant.sigOf
import com.ceres.ui.quant.emptyOf
import com.ceres.ui.quant.emptyTitle
import com.ceres.ui.quant.emptyBody
import com.ceres.ui.quant.summary
import com.ceres.ui.quant.QuantSource
import com.ceres.ui.quant.mergePresetResults
import com.ceres.ui.quant.retagWatch
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.quant.SortKey
import com.ceres.ui.quant.aiBatchItems
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch



private class ModeCacheEntry(
    val key: String,
    val at: Long,
    val sessionKey: String,
    val result: QuantResult,
    val tags: Map<String, List<String>>,
    val snapshotAt: Long?,
)

/**
 * 带写入计数的 [MutableState]（A-04 探针 `QuantOneCountProbe` 计 `one` / `scanProgress` 写入次数；
 * 行为与 `mutableStateOf` 完全相同：读写都落在内部的 Snapshot State 上）。
 *
 * 为什么不把计数手写在每个 `one = …` 赋值点：赋值点 20+ 处、以后还会加，漏一处探针就失真；
 * 包一层 State 在唯一入口（`setValue`）计数，不会漏。只多一次 AtomicInteger 自增（与
 * `ScrollFreeze.countRow` 同惯例）。
 */
class ProbeMutableState<T>(
    initial: T,
    private val counter: java.util.concurrent.atomic.AtomicInteger,
) : MutableState<T> {
    private val delegate = mutableStateOf(initial)
    override var value: T
        get() = delegate.value
        set(v) {
            counter.incrementAndGet()
            delegate.value = v
        }

    override fun component1(): T = value
    override fun component2(): (T) -> Unit = { value = it }
}

/** 派生轴未就绪时等待后台矩阵算完的上限；算完就立刻自动刷新，超时就不再轮询（不假装还会刷）。 */
private const val DERIVED_AUTO_REFRESH_WAIT_MS = 300_000L

/** 评分阈值"停手多久算拖完"：拖动期间只改内存，停手这么久才写一次盘（避免每帧一次全表落盘）。 */
private const val THRESHOLD_SAVE_DEBOUNCE_MS = 300L

@Composable
fun QuantOnePage(
    state: AppState,
    mode0: QuantMode = QuantMode.SHORT,
    strategy: String? = null,
    /** 旧深链（`quant-panel-*`）带进来的：进页就把阈值/筛选区展开。 */
    panelHint: Boolean = false,
) {
    val pal = Pal.current
    val scope = rememberCoroutineScope()
    // 页可见门（TabKeepAlive 提供）：A-04 的 warm 收集器门控 + 既有状态修订 / 派生轮询门控共用。
    val pageGate = com.ceres.ui.component.LocalPageGate.current
    // A-04：`one` 用带写入计数的 State（探针计写入次数；行为与 mutableStateOf 相同）。
    var one by remember(mode0, strategy) {
        ProbeMutableState(
            OneState(
                mode = mode0,
                strategy = strategy,
                threshold = DisplayPrefs.quantScoreThreshold,
            ),
            QuantRowProbe.oneWrites,
        )
    }
    // 评分阈值落盘（接线审查 P2-3，口径见 `DisplayPrefs.stageQuantScoreThreshold`）：
    //  · **拖动**（`onValueChange`，见下面滑杆）：立即 `stageQuantScoreThreshold(v)` —— 只改内存、不写盘。
    //    这是"拖到一半切档也不丢值"的关键：换档时 `remember(mode0, strategy)` 会用
    //    `DisplayPrefs.quantScoreThreshold` 重建 `one`，值已经在单例里了 → 重建拿到的就是刚拖的那一档。
    //  · **停手 300ms**（本 effect）或**离开页面**（onDispose）：只有**脏**（staged ≠ 最后一次落盘值）
    //    才 `save()`。一次 save 写 100+ 键，绝不能每帧做，也不该无改动时重复写。
    // 判据一律用组合期读出来的持有器（门 `tools/pref_sync_check.py` 不允许 effect 体里直读单例）：
    //  · `savedNow` = 最后一次真正落盘的值（本页 commit 后同步，换档不重置）；
    //  · `latestThreshold` = 最新一次组合里的 UI 值 —— `remember(mode0, strategy)` 换档会换掉
    //    `one` 的 State，而 `DisposableEffect(Unit)` 的 onDispose 是首次组合那一支闭包，
    //    直接读 `one` 会在换档后读到**旧档**的阈值（lead 复核点名）。
    val savedNow = remember { mutableStateOf(DisplayPrefs.quantScoreThreshold) }
    val latestThreshold = remember { mutableStateOf(one.threshold) }
    if (latestThreshold.value != one.threshold) latestThreshold.value = one.threshold
    // pref-sync-ok: 本 effect 的目的**就是**"脏了才落盘"（防抖只能在 effect 里做）；UI 派生值不靠它读单例
    LaunchedEffect(one.threshold) {
        if (one.threshold == savedNow.value) return@LaunchedEffect
        delay(THRESHOLD_SAVE_DEBOUNCE_MS)
        DisplayPrefs.commitQuantScoreThreshold()
        savedNow.value = one.threshold
    }
    // pref-sync-ok: 同上 —— 离开页面时补一次落盘（同样是"脏才写"），判据读组合期持有器
    DisposableEffect(Unit) {
        onDispose {
            val t = latestThreshold.value
            if (t != savedNow.value) {
                DisplayPrefs.stageQuantScoreThreshold(t)
                DisplayPrefs.commitQuantScoreThreshold()
                savedNow.value = t
            }
        }
    }

    var expanded by remember(mode0, panelHint) { mutableStateOf(panelHint) }
    var showAll by remember(mode0) { mutableStateOf(false) }

    // 契约消费（R12 数据层 `QuantWarmup.state`）：只读，不写。
    // 数据层还没实现时它是 `Idle`，仪表盘就显示"未开始"——**不假装在跑**。
    // A-04：实时进度单独放一个 State（只有仪表盘进度那一行在组合期读它）；`warm` 只在「进入/离开
    // Scanning」的边沿写（`warm` 在组合期被 `LaunchedEffect(warm)` 读，tick 级写会让整页重组 →
    // 全量行/排序/命中数全重算）。
    var warm by remember { mutableStateOf<QuantWarmupState>(QuantWarmupState.Idle) }
    val scanProgress = remember {
        ProbeMutableState<QuantWarmupState.Scanning?>(null, QuantRowProbe.progressWrites)
    }
    val applyWarm: (QuantWarmupState) -> Unit = { w ->
        scanProgress.value = w as? QuantWarmupState.Scanning
        if (w !is QuantWarmupState.Scanning || warm !is QuantWarmupState.Scanning) warm = w
    }
    // A-04 隐藏门控：隐藏页不追数据层的 250ms 进度镜像；无 LocalPageGate（预览/非 tab 场景）照常收。
    // 不引入 `awaitActive()`（A/B 冻结接口）：直接等 `pageGate.active` 这个 snapshot state 变 true。
    LaunchedEffect(Unit) {
        runCatching {
            if (pageGate == null || pageGate.active) {
                QuantWarmup.state.collectLatest { w -> applyWarm(w) }
            } else {
                snapshotFlow { pageGate.active }.first { it }
                QuantWarmup.state.collectLatest { w -> applyWarm(w) }
            }
        }
    }


    // 换档后再扫允许另起一轮（旧轮结果由 scanSeq 丢弃，不再写进当前档的界面 —— 防跨档串数）。
    var scanInFlight by remember { mutableStateOf(false) }
    var scanInFlightMode by remember { mutableStateOf<QuantMode?>(null) }
    var scanSeq by remember { mutableIntStateOf(0) }
    // R4 C-08：最后一次**真正扫过**的条件指纹。与 `sigOf(one)` 不等 = 条件改了但没重扫，
    // 界面必须提示（否则空列表会被误读成"市场没有"）。
    var scanSigAt by remember(mode0) { mutableStateOf("") }
    val modeCache = remember { mutableStateMapOf<String, ModeCacheEntry>() }
    var resultStatus by remember { mutableStateOf("") }

    LaunchedEffect(mode0, strategy) {
        SecurityStatusStore.revision.collectLatest {
            // B 方案：隐藏的量化页不做「状态修订 → 清成品」重置（否则回来变成「未开始」）
            if (pageGate?.active == false) return@collectLatest
            if (one.phase == OnePhase.READY && resultStatus != LocalScreen.statusKey()) {
                one = OneState(mode = one.mode, strategy = one.strategy, threshold = one.threshold,
                    draft = one.draft, presetSel = one.presetSel, snapshotAt = one.snapshotAt)
            }
        }
    }



    fun runScan(force: Boolean = false) {
        if (scanInFlight && scanInFlightMode == one.mode) return
        val mySeq = ++scanSeq
        scanInFlight = true
        scanInFlightMode = one.mode

        val scanMode = one.mode
        val statusAtStart = LocalScreen.statusKey()
        val savedKey = QuantSaved.keyOf(scanMode, one.presetSel, one.draft)
        val slot = QuantSaved.slotOf(scanMode)
        one = reduce(one, OneEvent.StartScan)
        scanSigAt = sigOf(one)

        // （不勾预设 chip = `coreOf(mode)` 全部一起跑；勾选了就只跑勾选的那几个），
        // 面板滑杆作为额外约束叠加在每个预设上。一只票被多个预设命中 → 多个策略标签。
        val panel = screeningFilter(one)
        // 2026-12-24：每档只跑**本档主线**（coreOf），不再把 presetsOf 的全量预设当候选。
        val presets = ModePolicy.coreOf(one.mode)
        val watchName = Strategies.byId(WATCHLIST_PRESET_ID).name
        val selected = presets.filter { it.name in one.presetSel }
        val chosen = selected.ifEmpty { presets }
        val weights = QuantScore.weightsFor(one.mode)
        val watch = state.watchlist.toSet()
        val timeout = if (previewForceFail()) 0L else 25_000L
        scope.launch {
            try {

                // + 各 preset 只在本轮 C_panel 上精筛 + 确认材料按 secid 在本次扫描内共享；
                // 返回顺序与 chosen 一致（(preset.name, result) 列表）。
                val parts = loadQuantPage(
                    state.repo,
                    panel,
                    chosen,
                    SortKey.PCT_DESC,
                    weights,
                    timeoutMs = timeout,
                    force = force,
                )
                if (statusAtStart != LocalScreen.statusKey()) {
                    if (mySeq == scanSeq && one.mode == scanMode) {
                        one = reduce(one, OneEvent.Fail("筛选期间交易状态已更新，请重新筛选"))
                    }
                    return@launch
                }
                val oks = parts.mapNotNull { (n, r) ->
                    val v = (r as? com.ceres.data.Result.Ok)?.value ?: return@mapNotNull null
                    if (v.loading || v.source == QuantSource.NONE || v.source == QuantSource.WARMING) return@mapNotNull null
                    n to v
                }
                if (oks.isEmpty()) {
                    if (mySeq == scanSeq && one.mode == scanMode) {
                        val warming = parts.firstNotNullOfOrNull { (_, r) ->
                            (r as? com.ceres.data.Result.Ok)?.value?.takeIf { it.source == QuantSource.WARMING }
                        }
                        if (warming != null) {
                            one = reduce(one, OneEvent.Done(warming))
                        } else {
                            val why = parts.firstNotNullOfOrNull { (_, r) ->
                                when (r) {
                                    is com.ceres.data.Result.Err -> r.message
                                    is com.ceres.data.Result.Ok -> r.value.note?.takeIf { !r.value.loading }
                                }
                            } ?: "未返回结果"
                            // 不要再加前缀：`one.failure` 自己可能已经带「取数失败：」（R4 C-12 双前缀）。
                            one = reduce(one, OneEvent.Fail(why.removePrefix("取数失败：").removePrefix("取数失败：")))
                        }
                    }
                    return@launch
                }
                val (merged, tags) = mergePresetResults(oks, watch = watch, watchName = watchName)
                val nowAt = System.currentTimeMillis()
                val snapAt = if (one.mode == scanMode) one.snapshotAt else null
                val sessionKey = runCatching { com.ceres.data.screen.SnapshotBank.sessionKeyFor(nowAt) }.getOrDefault("")
                // B6a：SWR 返回旧值时 stale=true（数据层「旧盘快照 …（后台刷新中）」= 旧盘立返、后台还在刷）。
                // 契约：stale 必须在 UI 显眼处报数据时间（`dataTimeLine`）；做不到展示就不做 SWR。
                val staleResult = oks.any { it.second.note?.startsWith("旧盘快照") == true } ||
                    merged.note?.startsWith("旧盘快照") == true

                if (mySeq == scanSeq && one.mode == scanMode) {
                    resultStatus = statusAtStart
                    one = reduce(one, OneEvent.Done(merged, stale = staleResult))
                    one = reduce(one, OneEvent.Tags(tags))
                }
                if (staleResult) return@launch
                modeCache[savedKey] = ModeCacheEntry(savedKey, nowAt, sessionKey, merged, tags, snapAt)
                val rowsForSaved = allRows(
                    OneState(mode = scanMode, threshold = one.threshold, hits = merged.hits, scores = merged.scores),
                    tags,
                )
                withContext(Dispatchers.IO) {
                    runCatching { QuantSaved.write(savedKey, merged, rowsForSaved, tags, snapAt, at = nowAt, slot = slot) }
                }
            } finally {
                if (mySeq == scanSeq) {
                    scanInFlight = false
                    scanInFlightMode = null
                }
            }
        }
    }


    suspend fun restoreCached(): Boolean {
        val key = QuantSaved.keyOf(one.mode, one.presetSel, one.draft)
        val mem = modeCache[key]
        // 0 命中也是合法成品（真结论），也必须能恢复。
        if (mem != null) {
            resultStatus = LocalScreen.statusKey()
            one = reduce(one, OneEvent.Done(mem.result))
            one = reduce(one, OneEvent.Tags(mem.tags))
            // B6a：数据时间 = 快照时刻；不知道就用成品落盘时刻（`at`）兜底，UI 显眼处要能报出时间。
            one = reduce(one, OneEvent.Snapshot(mem.snapshotAt ?: mem.at))
            return true
        }
        val slot = QuantSaved.slotOf(one.mode)
        val saved = withContext(Dispatchers.IO) { runCatching { QuantSaved.read(key, slot) }.getOrNull() }
        if (one.phase != OnePhase.IDLE || key != QuantSaved.keyOf(one.mode, one.presetSel, one.draft)) return false
        if (saved != null && (saved.scan.scanned > 0 || saved.rows.isNotEmpty())) {
            resultStatus = LocalScreen.statusKey()
            val r = saved.toResult()
            modeCache[key] = ModeCacheEntry(key, saved.at, saved.sessionKey, r, saved.tags, saved.snapshotAt)
            one = reduce(one, OneEvent.Done(r))
            one = reduce(one, OneEvent.Tags(saved.tags))
            one = reduce(one, OneEvent.Snapshot(saved.snapshotAt ?: saved.at))
            return true
        }
        return false
    }

    /**
     * 每档各自的条件（勾选预设 + 滑杆草稿）。
     *
     * UI 审计 UI-B-039：切档时 `SetMode` 会清掉 presetSel/draft（这是对的，见 `QuantOneState` 里
     * 那条"每档跑同一组条件"的事故），但清掉之后 `restoreCached()` 用**空条件**的键去命中，
     * 于是"调过条件再切回本档"永远读不回上次成品、显示「还没扫过」。
     * 正确做法：走的那档把条件存下来，切回来恢复**它自己的**条件（不是继承上一档）。
     *
     * 必须声明在 composable 作用域里（`remember` 不能在普通函数里调）。
     */
    val condByMode = remember { androidx.compose.runtime.mutableStateMapOf<QuantMode, Pair<Set<String>, FilterDraft>>() }

    fun switchMode(target: QuantMode, draft: FilterDraft? = null) {
        if (one.mode == target) {
            if (draft != null) one = reduce(one, OneEvent.SetDraft(draft))
            return
        }
        condByMode[one.mode] = one.presetSel to one.draft
        one = reduce(one, OneEvent.SetMode(target))
        val want = if (draft != null) emptySet<String>() to draft else condByMode[target]
        if (want != null) {
            one = reduce(one, OneEvent.SetDraft(want.second))
            one = reduce(one, OneEvent.SetPresets(want.first))
        }
        showAll = false
        if (one.phase != OnePhase.IDLE) return
        scope.launch { restoreCached() }
    }

    // 自动重跑：只在 QuantWarmup Scanning→Ready 的**边沿**触发一次（按 Ready.at 防循环），


    var lastWarmScanning by remember { mutableStateOf(false) }
    var lastAutoRerunAt by remember { mutableStateOf(-1L) }
    // 仪表盘阶段与状态机的 phase 对齐：数据层在扫 → SCANNING；数据层说彻底失败 → FAILED。
    // 注意 `Failed` 只有"从没拿到过可用快照"才发布（旧盘在时数据层守着 Ready），所以这里落 FAILED 是安全的。
    LaunchedEffect(warm) {
        when (val w = warm) {
            is QuantWarmupState.Scanning -> {
                lastWarmScanning = true

                // 已恢复的成品（READY，含 0 命中）与还没筛过的 IDLE 都不动 ——

                // A-04：`warm` 只在进入 Scanning 的边沿变一次 → 这里只在「进入」时写这一次 one；
                // 扫描期间的每 250ms 进度改写 `scanProgress`，不再写 `one`。
                if (one.phase == OnePhase.SCANNING || one.phase == OnePhase.WARMING) {
                    one = reduce(one, OneEvent.Progress(w.phase, w.done, w.total, w.unit))
                }
            }
            is QuantWarmupState.Ready -> {
                one = reduce(one, OneEvent.Snapshot(w.at))
                val wasScanning = lastWarmScanning
                lastWarmScanning = false
                val noRealResult = one.hits.isEmpty() && one.scan.scanned <= 0 && one.scan.hits <= 0
                val needRerun = wasScanning && lastAutoRerunAt != w.at && !scanInFlight &&
                    (one.phase == OnePhase.WARMING || one.phase == OnePhase.SCANNING && noRealResult)
                if (needRerun) {
                    lastAutoRerunAt = w.at
                    runScan()
                }
            }
            is QuantWarmupState.Failed -> {
                lastWarmScanning = false
                if (one.phase != OnePhase.READY) one = reduce(one, OneEvent.Fail(w.message))
            }
            else -> Unit
        }
    }


    // 据我观察应该是缺三四个数据」）：首次扫描时矩阵还没重建完，结果缺 20日收益/距250日高/
    // 50日上涨占比 这些派生轴 → 覆盖率掉下去 → 分数显示「—」。
    //


    // （`derivedAutoRefreshNeeded`）才轮询 derivedStatus；就绪后自动清成品缓存并强制重跑一次。
    // 结果变成 derivedOk==true 后 effect 不再进入，不存在循环；等满 5 分钟仍不就绪则停止轮询，不假装会刷。
    var derivedAutoWaiting by remember { mutableStateOf(false) }
    LaunchedEffect(one.phase, one.derivedOk) {
        derivedAutoWaiting = false
        if (!com.ceres.ui.quant.derivedAutoRefreshNeeded(one.phase, one.derivedOk)) return@LaunchedEffect
        derivedAutoWaiting = true
        var waited = 0
        while (waited < DERIVED_AUTO_REFRESH_WAIT_MS) {
            kotlinx.coroutines.delay(2000L)
            waited += 2000
            if (pageGate?.active == false) continue
            val st = runCatching { state.repo.derivedStatus() }.getOrNull()
            if ((st as? com.ceres.data.Result.Ok)?.value?.ready == true) {
                derivedAutoWaiting = false
                QuantMemo.clear()
                runScan(force = true)
                break
            }
        }
        derivedAutoWaiting = false
    }



    // 先看内存/该档盘上的成品（过期也显示，数据时间在 note 里）；没有成品就留在 IDLE

    LaunchedEffect(mode0, strategy) {
        kotlinx.coroutines.delay(250L)
        if (one.phase != OnePhase.IDLE) return@LaunchedEffect
        restoreCached()
        if (com.ceres.ui.quant.QuantV2Preview.autoRun && one.phase == OnePhase.IDLE) runScan()
    }

    // 自选池变化（四页里加/删自选）后重打标签：「我的自选」的归属以当前 Watchlist 为准（纯本地、不重扫）。
    val watchNow: Set<String> = state.watchlist.toSet()
    LaunchedEffect(watchNow, one.phase) {
        if (one.phase != OnePhase.READY) return@LaunchedEffect
        val ids = one.hits.map { it.quote.secid }
        val wn = Strategies.byId(WATCHLIST_PRESET_ID).name
        one = reduce(one, OneEvent.Tags(retagWatch(one.tags, ids, watchNow, wn)))
    }

    val sigNow = sigOf(one)
    val conditionsDirty = scanSigAt.isNotEmpty() && sigNow != scanSigAt && one.phase == OnePhase.READY

    val collapsedLine = run {
        val base = screeningFilter(one).summary()
        val sel = if (one.presetSel.isEmpty()) "本档全部预设" else one.presetSel.sorted().joinToString("、")
        "条件：" + base + " · 预设：" + sel
    }
    // A-04：阈值无关全量行（排序只跟「评分/命中/标签/勾选预设」变，**不含 threshold**）→ 阈值拖动
    // 只从 baseRows 派生命中数/显示行（不重排）。键取这四个字段：数据类 copy 未改它们的引用 →
    // equals 命中 remember（阈值拖动时它们引用不变）。
    val baseRows = remember(one.scores, one.hits, one.tags, one.presetSel) {
        com.ceres.ui.quant.baseRows(one)
    }
    val hitCount = remember(baseRows, one.threshold) { countHits(baseRows, one.threshold) }
    val rows = remember(baseRows, one.threshold) { rowsForThreshold(baseRows, one.threshold) }
    val shownRows = remember(rows, showAll) { if (showAll) rows else rows.take(60) }

    // B13：把派生行体积上报给 UI 侧的 MemoryBudget CalcBudget（A-04 持有者：只统计不裁），

    val shownSecids = remember(shownRows) { shownRows.map { it.secid } }
    SideEffect {
        com.ceres.ui.perf.UiMemoryHolders.QuantOneDerivedBudget.report(baseRows.size, rows.size, shownRows.size)
        com.ceres.ui.perf.UiMemoryHolders.QuantOneWindow.setIds(shownSecids)
    }
    DisposableEffect(Unit) {
        onDispose {
            com.ceres.ui.perf.UiMemoryHolders.QuantOneDerivedBudget.report(0, 0, 0)
            com.ceres.ui.perf.UiMemoryHolders.QuantOneWindow.clear()
        }
    }

    // C11/C07 依赖：页面数字 dump（scanned/hits/shown 必须同源）。
    if (PageDump.enabled) {
        PageDump.page(
            page = "quant-one-" + one.mode.name.lowercase(),
            scanned = one.scan.scanned,
            hits = one.scan.hits,
            shown = shownRows.size,
        )
        PageDump.disclosure(progressText(scanProgress.value, one) + " · " + thresholdLine(one, hitCount))
    }

    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 96.dp),
    ) {
        // ① 仪表盘
        item("dash") {
            Text("量化", fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            Text(
                // 抬头说"分三档"而同排 chips 有 6 个（长/中/短 + 精选/池子/双池交集），读者会以为多出来的是 bug
                // （UI 审计 UI-B-065）：把"三档"与"三种视角"分开说。
                "按持有期分长 / 中 / 短三档，另有「精选」「池子」「双池交集」三种视角。" +
                    "规则不承诺收益，也不构成买卖建议。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            OsCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("全市场快照", fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            progressText(scanProgress.value, one),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (one.phase == OnePhase.FAILED) MaterialTheme.colorScheme.onSurfaceVariant
                            else pal.accent,
                        )
                    }
                    TextButton(
                        // R4 C-09：以前这里是 `runScan()`（force=false），手动刷新会被
                        // `QuantMemo` 的 TTL 成品记忆直接回放旧结果（非交易时段 TTL 10 分钟），

                        onClick = { runScan(force = true) },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(
                            when (one.phase) {
                                OnePhase.SCANNING -> "刷新中"
                                OnePhase.WARMING -> "首扫中"
                                else -> "刷新"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = pal.accent,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                SnapshotBadge(one, pal)
                // B6a：数据时间 / 旧数据提示行（显眼处）。stale（SWR 旧值）→ 先报旧、再说时间与刷新；
                // 正常 READY 且拿得到数据时间 → `数据时间 HH:mm`；IDLE/拿不到 → 不占版面。
                val dataLine = dataTimeLine(one)
                if (dataLine != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        dataLine,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (one.stale) androidx.compose.ui.text.font.FontWeight.Medium else null,
                        color = if (one.stale) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (derivedAutoWaiting) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "派生轴未就绪，算完后会自动刷新…",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                    )
                }
            }
        }

        // ② 三档
        item("mode") {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuantMode.entries.forEach { m ->
                    OsChip(text = m.label, selected = one.mode == m) {

                        // 切档先恢复该档的成品（内存/该档盘上槽），没有或过期才自动扫一轮。
                        switchMode(m)
                    }
                }

                // 两个入口挪到档位 chip 同一行（横滑；它们不是档位，所以不参与 selected 态）。
                OsChip(text = "池子", selected = false) {
                    state.push(com.ceres.ui.Route.Pools("watch"))
                }
                OsChip(text = "双池交集", selected = false) {
                    state.push(
                        com.ceres.ui.Route.Quant(
                            mode = QuantMode.SHORT,
                            strategy = com.ceres.ui.DUAL_POOL_KEY,
                            hub = false,
                        )
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "${one.mode.factors} · 看${one.mode.chartLabel} · ${one.mode.hold}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ③ 阈值 + 筛选
        item("filter") {
            Spacer(Modifier.height(10.dp))
            OsCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("筛选条件", fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (expanded) "收起" else "展开调阈值",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!expanded) {

                    Spacer(Modifier.height(4.dp))
                    Text(
                        collapsedLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "评分阈值 ${one.threshold} · ${thresholdLine(one, hitCount)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                    )
                }
                if (expanded) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "评分阈值 ${one.threshold} · ${thresholdLine(one, hitCount)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = pal.accent,
                    )
                    OsSlider(
                        value = one.threshold.toFloat(),
                        valueRange = 0f..100f,
                        steps = 19,
                        stateDesc = "评分阈值 ${one.threshold} 分",
                        onValueChange = {
                            // 5 分一档；触发的是**本地重排**，不动数据（不重扫）。
                            val v = ((it / 5f).roundToInt() * 5).coerceIn(0, 100)
                            one = reduce(one, OneEvent.SetThreshold(v))
                            // 拖动**立即 stage 到内存**（不写盘）：换档重建 `one` 时会读它，
                            // 所以"拖到一半切档"不丢值；落盘仍只在上面的防抖/离页两个出口做 ——
                            // 这个回调每帧一次，这里 save() 会变成每帧写全表（P2-3）。
                            DisplayPrefs.stageQuantScoreThreshold(v)
                        },
                    )
                    Text(
                        "按评分降序显示，同分按代码排序；未评分的行排在最后并标「—」（算不出≠不及格）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // ---- 面板 5 条条件（本档候选里再加约束；端点=不限）----
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "条件（叠加在预设策略上；端点=不限）",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val d = one.draft
                    fun setDraft(next: FilterDraft) = run {
                        one = reduce(one, OneEvent.SetDraft(next))
                    }
                    ConditionRow("涨跌幅", "%", d.minPct, d.maxPct, FilterDraft.PCT_MIN, FilterDraft.PCT_MAX) {
                        setDraft(d.copy(minPct = it.first, maxPct = it.second))
                    }
                    ConditionRow("换手率", "%", d.minTurnover, d.maxTurnover, FilterDraft.TURNOVER_MIN, FilterDraft.TURNOVER_MAX) {
                        setDraft(d.copy(minTurnover = it.first, maxTurnover = it.second))
                    }
                    ConditionRow("市盈率", "", d.minPe, d.maxPe, FilterDraft.PE_MIN, FilterDraft.PE_MAX) {
                        setDraft(d.copy(minPe = it.first, maxPe = it.second))
                    }
                    ConditionRow("市值", "亿", d.minCapYi, d.maxCapYi, FilterDraft.CAP_MIN_YI, FilterDraft.CAP_MAX_YI) {
                        setDraft(d.copy(minCapYi = it.first, maxCapYi = it.second))
                    }
                    // 成交额只有下限（`FilterDraft` 没有 maxAmountYi，条件层也只判 ≥）：
                    // 给它一个双拇指滑杆会装出"上限"这个不存在的约束，所以单拇指。
                    MinRow("成交额", "亿", d.minAmountYi, FilterDraft.AMOUNT_MIN_YI, FilterDraft.AMOUNT_MAX_YI) {
                        setDraft(d.copy(minAmountYi = it))
                    }

                    // ---- 本档预设策略（多选=额外约束：只留命中任一勾选策略的行）----

                    // 别的档位的打法不出现在这一档里；切档时 presetSel 也由 reducer 清空。
                    val presets = ModePolicy.coreOf(one.mode)
                    if (presets.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "本档预设策略（${one.mode.label}；不勾 = 本档的几种预设全跑；勾选后只跑所选的；缺轴的策略不算命中）",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            presets.forEach { ps ->
                                OsChip(
                                    text = ps.name,
                                    selected = ps.name in one.presetSel,
                                    onClick = { one = reduce(one, OneEvent.TogglePreset(ps.name)) },
                                )
                            }
                        }
                    }


                    // 门控是 `QuantUi.saveStrategyVisible`（默认 false，见 `ui/quant/QuantUi.kt` 的注释）：

                    // 一个点不动的入口 + 一句永远兑现不了的承诺（空态文案原来写着"下一轮补「保存」按钮"）。
                    // 数据面（`MyStrategies` / `QuantSaved`）一行不动：成品缓存里存过的策略仍可读，
                    // 以后把这个常量改回 true 就能整体恢复。
                    if (com.ceres.ui.quant.QuantUi.saveStrategyVisible) {
                        val mine = MyStrategies.list()
                        Spacer(Modifier.height(6.dp))
                        if (mine.isEmpty()) {
                            Text(
                                "「我的策略」还空着：在上面调好条件后可以存下来。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                "我的策略（点一下套用它的档位与条件）",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                mine.forEach { m ->
                                    OsChip(text = m.name, selected = false, onClick = {
                                        switchMode(m.mode, m.draft)
                                    })
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))

            // 只要筛选完了这个按钮就可以点亮（没筛选完它就是灰的）。AI 归纳的数量保持和设置里的选项一致」
            // 数量跟设置「一次最多」（analysisMaxTargets 1..30）走，不再写死 12。
            val aiN = DisplayPrefs.analysisMaxTargets.coerceIn(1, 30)
            val aiReady = one.phase == OnePhase.READY && one.hits.isNotEmpty()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OsButton(
                    text = when (one.phase) {
                        OnePhase.SCANNING -> "扫描中…"
                        OnePhase.WARMING -> "全市场首扫中…"
                        OnePhase.READY -> "重新筛选（${one.hits.size} 只）"
                        else -> "筛选"
                    },
                    onClick = { runScan(force = true) },
                    style = OsButtonStyle.Filled,
                    modifier = Modifier.weight(1f),
                    enabled = one.phase != OnePhase.SCANNING,
                )
                OsButton(
                    // 没扫完/0 命中时是灰的（不可点），文案随设置与命中数变化；扫完才有真实只数可写
                    // 没扫过时不许写「前 N 只」——那时根本没有这 N 只（UI 审计 UI-B-066）。

                    text = if (aiReady) "AI 归纳（前 ${minOf(aiN, one.hits.size)} 只）"
                    else "AI 归纳（先筛选）",
                    onClick = {
                        val secids = aiBatch(one, aiN)   // 唯一排序列（分 desc + secid asc）
                        // 结构化载荷（R12-P4）：名次/评分/标签/快照时刻一次给全；上限与按钮同一个 aiN
                        val hits = com.ceres.ui.analysis.QuantHits.of(
                            rows = one.visible,
                            secids = secids,
                            snapshotAt = one.snapshotAt ?: 0L,
                            wide = false,
                            cap = aiN,
                        )
                        state.push(
                            com.ceres.ui.Route.Analysis(
                                scope = com.ceres.ui.analysis.AnalysisScope.QUANT,
                                quantSecids = secids,
                                quantHits = hits,
                                // 池内命中原数（阈值前）：报告只在 total > 分析数时才写
                                // 「池内命中 N 只，本轮只分析前 N 只」，等值时不写（不废话）。
                                quantTotalHits = one.hits.size,
                            )
                        )
                    },
                    style = OsButtonStyle.Tonal,
                    modifier = Modifier.weight(1f),
                    enabled = aiReady,
                )
            }

            if (!aiReady) {
                Spacer(Modifier.height(6.dp))
                Text(
                    when (one.phase) {
                        OnePhase.SCANNING, OnePhase.WARMING -> "扫描进行中，扫完自动点亮"
                        OnePhase.FAILED -> "这一轮取数失败，重试成功后才能归纳"
                        OnePhase.READY -> "本轮 0 只命中（阈值或条件太紧），没有可归纳的行"
                        else -> "先点「筛选」跑一轮，扫出命中行后才能归纳"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 失败态（与"0 命中"文案互斥）
        if (one.phase == OnePhase.FAILED) {
            item("failed") {
                Spacer(Modifier.height(10.dp))
                Notice(
                    one.failure?.let { if (it.contains("取数失败")) it else "取数失败：$it" }
                        ?: "取数失败：未取到全市场快照",
                    pal,
                )
                TextButton(onClick = { runScan(force = true) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("重试", style = MaterialTheme.typography.labelSmall, color = pal.accent)
                }
            }
        }

        // 口径交代（长线财务覆盖 / 中线派生轴 / 短线缺口，逐档一条，别合并）
        item("axes") {
            if (one.mode == QuantMode.LONG || one.mode == QuantMode.MID || one.mode == QuantMode.PICK) {
                Spacer(Modifier.height(8.dp))
                Notice(
                    when (one.mode) {
                        QuantMode.LONG ->
                            "「长线」的财务条件（ROE / 股息率 / 现金流÷净利）走全市场快照 + 分红表，" +
                                "覆盖不到的票记「缺依据」，既不算满足也不算不满足。还没接的是：毛利率与营收增速。"
                        QuantMode.PICK ->
                            "「精选 · 小市值成长趋势」按给定策略硬筛：流通市值<100亿、PE 5~50、" +
                                "最新报告期归母净利润>0、成交额>2000万、站上 MA20、量比>1.5。" +
                                "两处口径差：「日均成交额」暂用当日成交额；「较 20 日均量放大 1.5 倍」暂用量比" +
                                "（当日量/前 5 日均量）。建仓 30%~60%、+30% 止盈、−15% 止损是交易纪律，不参与筛选。"
                        else ->
                            "「中线」还缺这些字段：板块共振（只有「上涨家数」近似）；派生轴（量比/距60日高/MA20 距离与斜率）" +
                                "在本地矩阵未就绪时按「未参与」处理并在每行标注。"
                    },
                    pal,
                )
            }
        }

        // ④ 结果
        item("head") {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (one.phase) {
                        OnePhase.READY -> if (one.financeBlocked && one.hits.isEmpty()) {
                            "财务未备齐（行情已扫，命中未判定）"
                        } else "≥${one.threshold} 分 $hitCount 只（命中 ${one.hits.size} 只）"
                        OnePhase.SCANNING -> "扫描中…"
                        OnePhase.WARMING -> "全市场首扫中…"
                        OnePhase.FAILED -> "取数失败"
                        OnePhase.IDLE -> "还没扫过"
                    },
                    fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                )
                Spacer(Modifier.weight(1f))
                if (rows.size > 60) {
                    TextButton(onClick = { showAll = !showAll }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(
                            if (showAll) "只看前 60" else "显示全部 ${rows.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = pal.accent,
                        )
                    }
                }
            }
            // 抬头口径：扫描面（只写数据层说过的词，别自己造"全市场"）
            if (one.phase != OnePhase.IDLE && one.phase != OnePhase.FAILED && one.phase != OnePhase.WARMING) {
                Text(
                    scanFaceOf2(one),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // C-08：条件改过但没重扫 —— 列表内容作废，先说清楚，再让空态归因正确。
        if (conditionsDirty) {
            item("dirty") {
                Spacer(Modifier.height(8.dp))
                OsCard(Modifier.fillMaxWidth(), onClick = { runScan(force = true) }) {
                    Text("条件已改，当前列表是上一轮条件的结果", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "点这里按新条件重新筛选（勾选的预设策略要跑过一次才会产出标签）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // IDLE 空态（UI 审计 UI-B-114）：以前整屏只有一行「还没扫过」+ 约 40% 纯空白，

        if (one.phase == OnePhase.IDLE) {
            item("idle") {
                Spacer(Modifier.height(10.dp))
                OsCard(Modifier.fillMaxWidth()) {
                    Text("这一档还没扫过", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        idleBodyText(one.mode.label, one.note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 空态（`emptyOf` 区分四种原因：财务未备/真 0 命中/预设门滤光/低于阈值）
        if (one.phase == OnePhase.READY && rows.isEmpty()) {
            val why = emptyOf(one, rowsEmpty = true, dirty = conditionsDirty)
            item("empty") {
                Spacer(Modifier.height(10.dp))
                OsCard(Modifier.fillMaxWidth()) {
                    Text(emptyTitle(why, one), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        emptyBody(why, one),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 行
        items(shownRows, key = { it.secid }) { r ->
            RowCard(
                r = r,
                pal = pal,
                onOpen = { state.openSecurity(r.secid, r.name) },
                onAi = {
                    state.push(
                        com.ceres.ui.Route.Analysis(
                            scope = com.ceres.ui.analysis.AnalysisScope.STOCK,
                            secid = r.secid,
                            name = r.name,
                        )
                    )
                },
            )
        }

        // 调试开关（`-Dpreview.debugQuant=1`）：把 AI 批次的结构化 payload 打出来，
        // 出图/排查时能直接看到 rank/score/tags/snapshotAt，不必再靠猜。
        if (System.getProperty("preview.debugQuant") != null && one.phase == OnePhase.READY) {
            aiBatchItems(one, DisplayPrefs.analysisMaxTargets.coerceIn(1, 30)).forEach { it ->
                println("quant-one ai rank=${it.rank} ${it.secid} score=${it.score} tags=${it.tags} at=${it.snapshotAt}")
            }
        }

    }
}

/** 扫描面口径（单页版）：与旧屏同一套判据，只写数据层说过的话。 */
private fun scanFaceOf2(s: OneState): String {
    val sc = s.scan
    val face = when {
        sc.scanned <= 0 -> "扫描面 —"
        sc.fullScan && sc.scanned >= 5000 -> "已扫 ${sc.scanned} 只（全市场）"
        sc.fullScan -> "扫 ${sc.scanned} 只 · 该条件结果完整"
        else -> "已扫 ${sc.scanned} 只（取样，非全市场）"
    }
    val session = s.note?.let { Regex("场次\\s*(\\d{4}-\\d{2}-\\d{2})").find(it)?.groupValues?.getOrNull(1) }
    val tail = buildString {
        if (sc.hits <= 0 && !sc.fullScan) append(" · 取样 ${sc.scanned} 只中 0")
        if (session != null) append(" · 场次 $session")
        if (sc.missingAxes.isNotEmpty()) append(" · 检出缺依据 ${sc.missingAxes.size} 条")
    }
    return face + tail
}

/** 快照新鲜度徽标（数据层 `QuantWarmupState.Ready` 的口径；拿不到就说不知道）。 */
@Composable
private fun SnapshotBadge(s: OneState, pal: com.ceres.ui.theme.StockPalette) {
    val text = when {
        s.phase == OnePhase.FAILED -> "数据：无（上一轮失败）"
        s.phase == OnePhase.IDLE -> "数据：还没取过"
        s.phase == OnePhase.WARMING -> "数据：全市场首扫中（后台继续，完成后自动重跑）"
        s.note != null -> "数据：${s.note}"
        else -> "数据：全市场快照"
    }
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 一行结果：名称/代码 · 价格涨跌 · 评分 · 策略标签 · 缺项 + 行内 AI。 */
@Composable
private fun RowCard(r: OneRow, pal: com.ceres.ui.theme.StockPalette, onOpen: () -> Unit, onAi: () -> Unit) {
    // ui-size-ok: 卡片行间 8dp 与同卡内其它 8dp 同档
    Spacer(Modifier.height(8.dp))
    OsCard(Modifier.fillMaxWidth(), onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(r.name, fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        r.code,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // ui-size-ok: 标签行与涨跌幅之间的光学间距（2dp 与卡内其它 2dp 同档）
                Spacer(Modifier.height(2.dp))
                Text(
                    formatPricePct(r),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (!r.hasPrice) pal.flat else if (r.pct >= 0) pal.up else pal.down,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    r.score?.let { "$it 分" } ?: "—",
                    fontSize = 18.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = if (r.score == null) MaterialTheme.colorScheme.onSurfaceVariant else pal.accent,
                )
                TextButton(onClick = onAi, contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text("AI", style = MaterialTheme.typography.labelSmall, color = pal.accent)
                }
            }
        }
        // ui-size-ok: 标签行与下方说明之间的行距（4dp 与行内其它 4dp 同档）
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val tags = r.tags
            tags.take(3).forEach { t ->
                Text(
                    "#$t",
                    style = MaterialTheme.typography.labelSmall,
                    color = pal.accent,
                )
            }
            if (tags.size > 3) {
                Text("另 ${tags.size - 3}", style = MaterialTheme.typography.labelSmall, color = pal.accent)
            }
            if (r.missing.isNotEmpty()) {
                Text(
                    // 「缺 2 项（A、B…）」把"正好 2 项"和"还有更多"混在一句里（UI 审计 UI-B-045）：
                    // 全列就不带省略号，超长了才写"…（共 N 项）"。
                    missingNote(r.missing),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun formatPricePct(r: OneRow): String =
    // 显示层统一走 `formatPrice` / `formatPct`（arch-check ④ 禁页面里手写格式化，
    // 否则同一个价格在自选/列表/详情会印出三种小数位）。
    // 无价（集合竞价前/停牌/源缺列）→「— · —」，不把 0.00 / 0.00% 当行情印出来。
    if (!r.hasPrice) "— · —"
    else com.ceres.ui.component.formatPrice(r.price) + " · " + com.ceres.ui.component.formatPct(r.pct)

/** 预览专用：以 0ms 逼出超时（与 R10 的 `PREVIEW_QUANT_FAIL` 同一手法，出失败态样张用）。 */
internal fun previewForceFail(): Boolean = System.getenv("PREVIEW_QUANT_FAIL") == "1"


/** 圆点交给 M3 的 thumb 插槽定位，绘制与触控同源。 */
@Composable
private fun QuantThumb() {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(24.dp)) { drawCircle(color, radius = 9.dp.toPx()) }
}

internal fun quantFraction(value: Float, lo: Float, hi: Float): Float =
    if (hi > lo) ((value - lo) / (hi - lo)).coerceIn(0f, 1f) else 0f

@Composable
private fun OsTrackCanvas(startFrac: Float, endFrac: Float) {
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val activeColor = MaterialTheme.colorScheme.primary
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    // ui-size-ok: 轨道槽高 = 拇指直径 24dp（见 QuantThumb.size(24.dp)）；触控高度由 M3 Slider 外层保证
    Canvas(Modifier.fillMaxWidth().height(24.dp)) {
        val y = size.height / 2f
        val h = 4.dp.toPx()
        val r = CornerRadius(h / 2f, h / 2f)
        drawRoundRect(trackColor, topLeft = Offset(0f, y - h / 2f), size = Size(size.width, h), cornerRadius = r)
        val a = startFrac.coerceIn(0f, 1f)
        val b = endFrac.coerceIn(a, 1f)
        drawRoundRect(
            activeColor,
            topLeft = Offset((if (rtl) 1f - b else a) * size.width, y - h / 2f),
            size = Size((b - a) * size.width, h),
            cornerRadius = r,
        )
    }
}

/**
 * OsTheme 风格的滑杆：M3 默认在暗色下是"左实右虚 + 圆点"两段条，看着像两个控件。
 * 这里自己画连续轨（底槽 + 已选段）与圆点拇指，颜色统一走主题（`primary` / `surfaceVariant`）。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun OsSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    stateDesc: String? = null,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        steps = steps,
        track = { st ->
            OsTrackCanvas(0f, quantFraction(st.value, valueRange.start, valueRange.endInclusive))
        },
        thumb = { QuantThumb() },
        modifier = if (stateDesc != null) {
            Modifier.fillMaxWidth().semantics { stateDescription = stateDesc }
        } else Modifier.fillMaxWidth(),
    )
}

/** 一条条件（区间）：左侧名、右侧「不限 / a~b」，下面是主题色 RangeSlider。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ConditionRow(
    label: String,
    unit: String,
    min: Float,
    max: Float,
    lo: Float,
    hi: Float,
    onChange: (Pair<Float, Float>) -> Unit,
) {
    val lowOpen = min <= lo + 0.001f
    val highOpen = max >= hi - 0.001f
    val unlimited = lowOpen && highOpen
    val rangeLabel = when {
        unlimited -> "不限"
        lowOpen -> "≤${fmtNum(max)}$unit"
        highOpen -> "≥${fmtNum(min)}$unit"
        else -> "${fmtNum(min)} ~ ${fmtNum(max)}$unit"
    }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            Text(
                rangeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = if (unlimited) MaterialTheme.colorScheme.onSurfaceVariant else Pal.current.accent,
            )
        }
        RangeSlider(
            value = min..max,
            onValueChange = { r -> onChange(r.start to r.endInclusive) },
            valueRange = lo..hi,
            track = { st ->
                // activeRangeStart/End 是业务值，不是比例。
                OsTrackCanvas(quantFraction(st.activeRangeStart, lo, hi), quantFraction(st.activeRangeEnd, lo, hi))
            },
            startThumb = { QuantThumb() },
            endThumb = { QuantThumb() },
            modifier = Modifier.fillMaxWidth().semantics {
                stateDescription = "$label $rangeLabel"
            },
        )
    }
}

/**
 * 条件边界的显示：整数原样（`11`），带小数走全站唯一的价格格式化（`formatPrice`）。
 *
 * 不在这里手写 `String.format`：arch-check ④ 会判红，而且同一个数值在别的页面早已由
 * `Units`/`formatPrice` 决定位数（自己再写一套就是"同一价格两种小数位"的老毛病）。
 */
private fun fmtNum(v: Float): String =
    if (v == v.toInt().toFloat()) v.toInt().toString()
    else com.ceres.ui.component.formatPrice(v.toDouble())

/** 只有**下限**的条件（成交额）：单拇指滑杆，端点=不限。 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun MinRow(
    label: String,
    unit: String,
    value: Float,
    lo: Float,
    hi: Float,
    onChange: (Float) -> Unit,
) {
    val unlimited = value <= lo + 0.001f
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            Text(
                if (unlimited) "不限" else "≥${fmtNum(value)}$unit",
                style = MaterialTheme.typography.labelSmall,
                color = if (unlimited) MaterialTheme.colorScheme.onSurfaceVariant else Pal.current.accent,
            )
        }
        OsSlider(
            value = value, valueRange = lo..hi, steps = 0, onValueChange = onChange,
            stateDesc = "$label " + (if (unlimited) "不限" else "≥${fmtNum(value)}$unit"),
        )
    }
}

/**
 * 缺项文案（纯函数，探针可断言）：数量与"列了哪些"必须自洽。
 *
 * 旧写法恒为 `缺 N 项（前两项…）`：N == 2 时"2 项"与省略号互斥——既然只有 2 项，就没有"更多"。
 * 规则：≤3 项全列且不带"…"；>3 项列 3 项 + `…（共 N 项）`。
 */
fun missingNote(missing: List<String>): String {
    if (missing.isEmpty()) return ""
    return if (missing.size <= 3) "缺 ${missing.size} 项（${missing.joinToString("、")}）"
    else "缺 ${missing.size} 项（${missing.take(3).joinToString("、")}…）"
}


fun idleBodyText(modeLabel: String, note: String?): String = listOfNotNull(
    "范围：$modeLabel 档，按全市场快照逐行判（取到多少算多少；缺财务的票不进财务轴）",
    "耗时：首扫约 5–20 秒（视网络与快照大小）；扫过之后切回本档会直接恢复上次结果",
    note?.takeIf { it.isNotBlank() }?.let { "数据层交代：$it" },
    "上次结果：这一档本轮还没跑过，所以下面是空的（不是「0 只命中」）",
).joinToString("\n")
