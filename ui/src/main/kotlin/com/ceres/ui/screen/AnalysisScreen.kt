package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.AppState
import com.ceres.ui.analysis.AnalysisDepth
import com.ceres.ui.analysis.AnalysisEngine
import com.ceres.ui.analysis.AnalysisBriefs
import com.ceres.ui.analysis.AnalysisHistory
import com.ceres.ui.analysis.AnalysisSettings
import com.ceres.ui.analysis.AnalysisOptions
import com.ceres.ui.analysis.AnalysisProgress
import com.ceres.ui.analysis.AnalysisReport
import com.ceres.ui.analysis.AnalysisRequest
import com.ceres.ui.analysis.AnalysisScope
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.OsCard
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.fadeSlideIn
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.OsMetrics
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 「AI 分析团队」主页。三段式：
 *
 *  ① **设置段**（分析什么 / 多深 / 谁出场 / 分析哪几只）；
 *  ② **执行段**（一颗按钮 + 一条进度 + 一行当前 stage），点「开始分析」才创建协程，跑完/取消即停；
 *  ③ **结果段**（[AnalysisReportView]）。
 *
 * 几条产品判断写在这里，免得后面被改回去：
 *  · **没有任何"AI 认为"式的文案**：每一句结论都能对到数字（证据里的 [com.ceres.ui.analysis.Metric]），
 *    分析师卡片底部还有 caveats（数据缺口），拿不到的维度就明写「该数据源未提供」。
 *  · 关掉某个分析师 = 从 [AnalysisOptions] 里去掉它，引擎给该维度 weight=0 —— 是"这次不请它出场"，
 *    不是"它没意见"。所以按钮上显示的是「本次出场 N/5」。
 *  · 运行中不允许改设置（改了也不会生效，会让人以为生效了）：运行中整卡只留「停止」。
 */
@Composable
fun AnalysisScreen(
    state: AppState,
    engine: AnalysisEngine,
    onBack: () -> Unit,
    autoStart: Boolean = false,
    focusSecid: String? = null,
    focusName: String? = null,
    initialScope: AnalysisScope? = null,
    /** 从板块详情页进来时预选的板块（code to name）；与 [focusSecid] 互斥。 */
    focusBoard: Pair<String, String>? = null,

    initialTargets: List<String> = emptyList(),
    /**
     * 同一批标的的"来路"（规则分 / 策略标签 / 名次 / 筛选快照时间，R12-P4）。
     *
     * 为空 = 旧入口（只给了 [initialTargets]），行为与之前一模一样，报告不写量化来源。
     * 非空时顺序即名次：**本页不重排**，原样交给引擎。
     */
    initialHits: List<com.ceres.ui.analysis.QuantHit> = emptyList(),

    initialTotalHits: Int = 0,
    /** 预览用：进页面就摊开板块选择器（离屏样张要能拍到面板态）。生产路径恒为 false。 */
    initialPickerOpen: Boolean = false,
    /** 预览用：进页面就摊开历史列表（离线样张要能拍到它）。生产路径恒为 false。 */
    initialHistoryOpen: Boolean = false,
) {
    val pal = Pal.current
    val cs = MaterialTheme.colorScheme
    val scope0 = rememberCoroutineScope()

    // ── 设置 ────────────────────────────────────────────────────────────────
    // 初始档位来自设置页「AI 分析」组的 8 个键（AnalysisSettings 统一夹取）。
    // 只是**默认值**：进页面后随便改，改回不写偏好 —— 设置页那几项写的是"点开始分析时预选哪一档"。
    // 键里要带设置值（B7 同型）：`remember {}` 无 key 只在首次组合读一次偏好，
    // 设置页把「默认范围/深度/六档材料」改掉之后，**已经打开**的分析页要立刻跟着变；

    // 页内手点 chip 只改本地 state、不写偏好，所以不会互相冲掉。
    var scope by remember(DisplayPrefs.analysisScope) {
        mutableStateOf(initialScope ?: AnalysisSettings.scope())
    }
    var depth by remember(DisplayPrefs.analysisDepth) { mutableStateOf(AnalysisSettings.depth()) }
    var withTechnical by remember(DisplayPrefs.analysisWithTechnical) { mutableStateOf(DisplayPrefs.analysisWithTechnical) }
    var withCapital by remember(DisplayPrefs.analysisWithCapital) { mutableStateOf(DisplayPrefs.analysisWithCapital) }
    var withSentiment by remember(DisplayPrefs.analysisWithSentiment) { mutableStateOf(DisplayPrefs.analysisWithSentiment) }
    var withFundamental by remember(DisplayPrefs.analysisWithFundamental) { mutableStateOf(DisplayPrefs.analysisWithFundamental) }
    var withNews by remember(DisplayPrefs.analysisWithNews) { mutableStateOf(DisplayPrefs.analysisWithNews) }
    var withMarketContext by remember(DisplayPrefs.analysisWithMarketContext) { mutableStateOf(DisplayPrefs.analysisWithMarketContext) }

    var selectedBoard by remember { mutableStateOf<Pair<String, String>?>(focusBoard) }

    // ── 运行态 ──────────────────────────────────────────────────────────────
    var job by remember { mutableStateOf<Job?>(null) }
    var running by remember { mutableStateOf(false) }

    var settingsOpen by remember { mutableStateOf(true) }
    var stage by remember { mutableStateOf<AnalysisProgress.Stage?>(null) }
    var report by remember { mutableStateOf<AnalysisReport?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var runCount by remember { mutableIntStateOf(0) }
    val notes = remember { mutableStateListOf<String>() }
    val targetList = remember { mutableStateListOf<String>() }
    // 历史面板：打开时整页换成简报列表（同页内切换，避免再压一层悬浮层把返回手势搞乱）
    var historyOpen by remember { mutableStateOf(initialHistoryOpen) }
    // ai-2：「按同样范围再跑一次」的回执。历史简报只存标签、不存参数，所以这里必须
    // **说清还原了什么、没还原什么**，而不是点下去静默关抽屉（也不能假装全还原）。
    var reuseNotice by remember { mutableStateOf<String?>(null) }
    // 回执只活 8 秒：它不是结果，不该长期占着顶部那两行。
    LaunchedEffect(reuseNotice) {
        if (reuseNotice != null) { kotlinx.coroutines.delay(8_000L); reuseNotice = null }
    }

    // R4 E-02：以前这两段是**两个独立的 LaunchedEffect**：
    //  ①`state.analysisList` 那一段先跑，把旧的全局分析列表灌进 `targetList`；
    //  ②`initialTargets`（量化「AI 归纳这批」带来的命中）那一段只在 `targetList.isEmpty()` 时才填
    //  → 于是"从量化页点 AI 归纳"分析的是**上一份旧列表**，新材料一只都没进来（且没有任何提示）。
    // 现在合成一个 effect、把两个键一起当 key，并让"带来的命中"在**首次**进入时优先：

    var seededFromCaller by remember { mutableStateOf(false) }
    LaunchedEffect(initialTargets, state.analysisList.size) {
        val cap = AnalysisSettings.maxTargets()
        if (!seededFromCaller && initialTargets.isNotEmpty()) {
            targetList.clear()
            targetList.addAll(initialTargets.take(cap))
            seededFromCaller = true
            reuseNotice = if (initialTargets.size > cap) {
                "已按这次带来的 ${initialTargets.size} 只里前 $cap 只分析；上一份分析列表未被采用"
            } else {
                "已按这次带来的 ${initialTargets.size} 只分析；上一份分析列表未被采用"
            }
            return@LaunchedEffect
        }
        // 分析列表以 AppState 为准；本地留一份是为了删除时立刻消失（不等下一次重组）
        targetList.clear()
        targetList.addAll(state.analysisList)
    }

    // 个股分析必须至少有一只：进页面时若列表空但带了 focusSecid，就把它加进来
    LaunchedEffect(focusSecid) {
        if (!focusSecid.isNullOrBlank() && targetList.isEmpty()) {
            targetList.add(focusSecid)
            state.addToAnalysis(focusSecid)
        }
    }

    // secid → 名称：「分析列表」与「从自选添加」都要显示中文名，不能摆一串 0.000001。
    // 两级来源：① `repo.cachedQuotes()` 本地快照（同步、0 成本，首帧就有名字）；
    //          ② 网络补一次真名（港股/美股/期货可能压根没有中文名 —— 那时**只显示代码，绝不编名字**）。
    val nameQuery = (targetList + state.watchlist.take(12)).distinct()
    val cachedNames = remember(nameQuery) {
        runCatching { state.repo.cachedQuotes(nameQuery) }.getOrNull()
            .orEmpty()
            .filter { it.name.isNotBlank() }
            .associate { it.secid to it.name }
    }
    var names by remember { mutableStateOf<Map<String, String>>(cachedNames) }
    LaunchedEffect(nameQuery.joinToString(",")) {
        if (nameQuery.isEmpty()) return@LaunchedEffect
        val r = state.repo.quotes(nameQuery)
        if (r is com.ceres.data.Result.Ok) {
            val extra = r.value.filter { it.name.isNotBlank() }.associate { it.secid to it.name }
            if (extra.isNotEmpty()) names = names + extra
        }
    }
    val displayName: (String) -> String = { id ->
        names[id] ?: focusName?.takeIf { focusSecid == id } ?: shortCode(id)
    }

    // 板块分析：板块由**选择器**挑（`BoardPickerScreen`），不再写死行业前 6 个。

    var pickerOpen by remember { mutableStateOf(initialPickerOpen) }

    if (pickerOpen) {
        BoardPickerScreen(
            state = state,
            onPick = { picked ->

                selectedBoard = picked
                pickerOpen = false
            },
            onDismiss = { pickerOpen = false },
            initialKind = if (selectedBoard?.first?.startsWith("90.") == true) com.ceres.data.BoardKind.CONCEPT
            else com.ceres.data.BoardKind.INDUSTRY,
            selectedCode = selectedBoard?.first,
        )
        return
    }

    val activeAnalysts = listOf(
        withTechnical, withCapital, withSentiment, withFundamental, withNews,
    ).count { it }

    fun buildRequest(): AnalysisRequest {
        val opts = AnalysisOptions(
            withTechnical = withTechnical,
            withCapital = withCapital,
            withSentiment = withSentiment,
            withFundamental = withFundamental,
            withNews = withNews,
            withMarketContext = withMarketContext,
            depth = depth,
        )
        return when (scope) {
            AnalysisScope.STOCK -> AnalysisRequest(
                scope = scope,
                secids = targetList.take(AnalysisSettings.maxTargets()),
                options = opts,
            )
            AnalysisScope.WATCHLIST -> AnalysisRequest(scope = scope, secids = state.watchlist.toList(), options = opts)
            AnalysisScope.BOARD -> AnalysisRequest(
                scope = scope,

                boardCode = selectedBoard?.first,
                boardName = selectedBoard?.second,
                options = opts,
            )
            // 量化归纳：标的来自「这次筛选的命中」，已在进页面时预置进 targetList（见 initialTargets）；

            // R12-P4：连同「为什么是这几只」一起交出去（规则分/策略标签/名次/筛选快照时间）。
            // 顺序照调用方给的（分数降序 + secid 升序），引擎拿到后只截断、不重排。
            // 老入口（initialHits 为空）原样返回空载荷 —— 行为与之前一字不差。
            AnalysisScope.QUANT -> AnalysisRequest(
                scope = scope,
                secids = if (initialHits.isNotEmpty()) {
                    com.ceres.ui.analysis.QuantHits.dedupOrdered(initialHits).map { it.secid }
                } else {
                    targetList.distinct().take(AnalysisSettings.maxTargets())
                },
                quantHits = if (initialHits.isNotEmpty()) {
                    com.ceres.ui.analysis.QuantHits.dedupOrdered(initialHits)
                } else {
                    emptyList()
                },
                quantTotalHits = initialTotalHits,
                options = opts,
            )
            AnalysisScope.MARKET -> AnalysisRequest(scope = scope, options = opts)
        }
    }

    // 单标的时取一次现价：交易提案的「距现价 %」需要基准，取不到就不显示（绝不编一个）
    // 清空待办后仍按报告标的取价，不能用下一批的价格解读上一份报告。
    val firstTarget = report?.request?.secids?.singleOrNull() ?: targetList.firstOrNull()
    var focusPrice by remember(firstTarget) { mutableStateOf<Double?>(null) }
    LaunchedEffect(firstTarget) {
        val id = firstTarget ?: return@LaunchedEffect
        val r = state.repo.quotes(listOf(id))
        if (r is com.ceres.data.Result.Ok) focusPrice = r.value.firstOrNull()?.price
    }

    // 重跑和失败重试使用上次请求快照，不把已完成标的重新塞进待办。
    var lastRequest by remember { mutableStateOf<AnalysisRequest?>(null) }
    fun runAnalysis(req: AnalysisRequest) {
        if (req.scope == AnalysisScope.STOCK && req.secids.isEmpty()) {
            settingsOpen = true
            reuseNotice = "请先添加要分析的股票"
            return
        }
        lastRequest = req
        notes.clear()
        failure = null
        report = null
        stage = null
        running = true
        job = scope0.launch {
            engine.analyze(req).collect { p ->
                when (p) {
                    is AnalysisProgress.Stage -> stage = p
                    is AnalysisProgress.Note -> if (notes.size < 12) notes.add(p.text)
                    is AnalysisProgress.Done -> {
                        report = p.report
                        // 只消费成功提交的个股批次；超出上限的、运行中新增的及其他范围的待办保留。
                        if (req.scope == AnalysisScope.STOCK) {
                            val completed = req.secids.toSet()
                            targetList.removeAll(completed)
                            state.analysisList.removeAll(completed)
                        }
                        running = false
                        runCount += 1
                        stage = null
                        settingsOpen = false
                    }
                    is AnalysisProgress.Failed -> {
                        failure = p.message
                        settingsOpen = false
                        running = false
                        stage = null
                    }
                }
            }
        }
    }
    val startAnalysis: () -> Unit = { runAnalysis(buildRequest()) }
    val rerun: () -> Unit = {
        val previous = lastRequest
        val current = buildRequest()
        runAnalysis(if (current.scope == AnalysisScope.STOCK && previous?.scope == AnalysisScope.STOCK) {
            current.copy(secids = previous.secids)
        } else current)
    }

    LaunchedEffect(autoStart, focusSecid) {
        if (autoStart && job == null && !running) startAnalysis()
    }

    if (historyOpen) {
        AnalysisHistoryPanel(
            onClose = { historyOpen = false },
            onReuse = { b ->
                // ai-2：这个按钮以前只是 `historyOpen = false`，点下去等于关抽屉（空按钮）。
                // 简报里只存了**标签**（scopeLabel/depthLabel），没存 scope 枚举、boardCode、secids，
                // 所以能还原的只有「深度 + 个股/自选/行情」三种范围；板块与量化还原不了
                // （要靠 boardCode / 量化筛选条件），这时**明说还原不了**，不假装跑了一次一样的。
                val restoredScope = when {
                    b.scopeLabel.startsWith("个股") -> AnalysisScope.STOCK
                    b.scopeLabel.startsWith("自选") -> AnalysisScope.WATCHLIST
                    b.scopeLabel.startsWith("行情") -> AnalysisScope.MARKET
                    else -> null
                }
                depth = when (b.depthLabel) {
                    "快速" -> AnalysisDepth.QUICK
                    "深度" -> AnalysisDepth.DEEP
                    else -> AnalysisDepth.STANDARD
                }
                historyOpen = false
                if (restoredScope == null) {
                    reuseNotice = "这条历史的范围是「${b.scopeLabel}」：它靠板块代码/量化筛选条件，历史里没有存，" +
                        "所以没法原样重跑。已只把深度改成「${depth.label}」，范围保持你当前选的那个。"
                } else {
                    scope = restoredScope
                    reuseNotice = "已按这条历史还原范围「${b.scopeLabel}」与深度「${depth.label}」，正在重跑"
                    startAnalysis()
                }
            },
            onChanged = {},
        )
        return
    }

    Column(
        Modifier
            .widthIn(max = OsMetrics.contentMaxWidth)
            .fillMaxSize()
            .background(cs.background)
            .statusBarsPadding(),
    ) {
        // ── 顶部 ────────────────────────────────────────────────────────────
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = cs.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text("AI 分析团队", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                // 数字必须跟**当前开关**一致（2026-12-17）：写死「5 位分析师」时，把四个维度关掉后

                // ai-4：上面那句注释正是 bug —— 它数的是 **DisplayPrefs（全局默认值）**，
                // 而页内那五个开关（:409-418）只翻本地布尔，从不写 DisplayPrefs；
                // 于是"页内关掉四位、标题仍说 5 位"。这里改成数**页内开关**（activeAnalysts）。
                val onRoles = activeAnalysts
                Text(
                    when {
                        running -> "引擎运行中 · 跑完自动停止"
                        onRoles == 0 -> "未启用任何分析师维度 · 引擎不产出判断"
                        else -> "$onRoles 位分析师 · 多空辩论 · 风控复核"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 「历史」入口：可点开跨启动的简报列表（AnalysisBriefs 落盘，键 analysis.briefs.v1）。

            // 「为什么看不到曾经分析的简报」，所以磁盘那个数必须在面上。
            val kept = AnalysisHistory.size()
            val saved = AnalysisBriefs.all().size
            val historyClickable = saved > 0
            Row(
                Modifier
                    .background(cs.surfaceContainerHigh, OsShapes.chip)
                    .clickable(enabled = historyClickable) { historyOpen = true }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.History,
                    contentDescription = if (historyClickable) "分析历史" else "还没有历史",
                    tint = if (historyClickable) cs.onSurface else cs.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    // A-038：以前这里写「本轮 0 次」，而底卡写「2 轮辩论」——同一个字「轮」在

                    // 「轮」只留给辩论，「次」专指跑分析：一个分析一次，一次里可以有 N 轮辩论。
                    text = historyLabel(runCount, saved, kept),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (historyClickable) cs.onSurface else cs.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }

        // ai-2 的回执条：还原了什么 / 为什么还原不了，都摆在这一行（6 秒后自己消失）。
        reuseNotice?.let { msg ->
            Text(
                msg,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("settings") {
                // 运行中必须展开：停止按钮与阶段进度都长在这张卡里，折叠了就只剩一片空白
                if (!settingsOpen && !running) {
                    SettingsSummaryRow(
                        scope = scope,
                        depth = depth,
                        activeAnalysts = activeAnalysts,
                        enabled = !running,
                        onExpand = { settingsOpen = true },
                        onRun = rerun,
                    )
                } else SettingsCard(
                    scope = scope,
                    onScope = { scope = it },
                    depth = depth,
                    onDepth = { depth = it },
                    withTechnical = withTechnical,
                    withCapital = withCapital,
                    withSentiment = withSentiment,
                    withFundamental = withFundamental,
                    withNews = withNews,
                    withMarketContext = withMarketContext,
                    onToggle = { idx ->
                        when (idx) {
                            0 -> withTechnical = !withTechnical
                            1 -> withCapital = !withCapital
                            2 -> withSentiment = !withSentiment
                            3 -> withFundamental = !withFundamental
                            4 -> withNews = !withNews
                            else -> withMarketContext = !withMarketContext
                        }
                    },
                    targetList = targetList,
                    displayName = displayName,
                    onRemoveTarget = { id ->
                        targetList.remove(id)
                        state.removeFromAnalysis(id)
                    },
                    onAddTarget = { id ->
                        targetList.add(0, id)
                        state.addToAnalysis(id)
                    },
                    candidates = state.watchlist.filter { it !in targetList }.take(8),
                    // 有名字给「名称 代码」，没名字只给代码（港股/美股/期货没有中文名，不许编）
                    chipLabel = { id -> names[id]?.let { "$it ${shortCode(id)}" } ?: shortCode(id) },
                    watchlistCount = state.watchlist.size,
                    selectedBoard = selectedBoard,
                    onOpenBoardPicker = { pickerOpen = true },
                    activeAnalysts = activeAnalysts,
                    enabled = !running,
                    running = running,
                    stage = stage,
                    onStart = startAnalysis,
                    onStop = {
                        engine.cancel()
                        job?.cancel()
                        running = false
                        stage = null
                    },
                )
            }

            item("result") {
                when {
                    failure != null -> FailureCard(
                        failure!!,
                        onRetry = {

                            failure = null
                            rerun()
                        },
                        // 非「快速」档才给换档重跑：本来就是快速档时那是同一个动作，不给假选择
                        onQuickRetry = if (depth != AnalysisDepth.QUICK) {
                            {
                                failure = null
                                depth = AnalysisDepth.QUICK
                                rerun()
                            }
                        } else null,
                        onBack = onBack,
                    )
                    report != null -> AnalysisReportView(
                        report = report!!,
                        // 现价只对单标的有意义（多标的时"距现价"没有唯一基准）
                        currentPrice = if (report!!.request.secids.size == 1) focusPrice else null,
                        onCeres = { secid, _ -> state.openSecurity(secid, displayName(secid), report!!.request.secids.map { it to displayName(it) }) },
                    )
                    else -> EmptyCard(running)
                }
            }
        }
    }


    DisposableEffect(Unit) {
        onDispose {
            engine.cancel()
            job?.cancel()
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 设置卡
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun SettingsCard(
    scope: AnalysisScope,
    onScope: (AnalysisScope) -> Unit,
    depth: AnalysisDepth,
    onDepth: (AnalysisDepth) -> Unit,
    withTechnical: Boolean,
    withCapital: Boolean,
    withSentiment: Boolean,
    withFundamental: Boolean,
    withNews: Boolean,
    withMarketContext: Boolean,
    onToggle: (Int) -> Unit,
    targetList: List<String>,
    displayName: (String) -> String,
    onRemoveTarget: (String) -> Unit,
    onAddTarget: (String) -> Unit,
    candidates: List<String>,
    chipLabel: (String) -> String,
    watchlistCount: Int,
    /** 当前选中的板块；null = 还没挑（此时不许开跑，见下面 start 按钮的 enabled）。 */
    selectedBoard: Pair<String, String>?,
    onOpenBoardPicker: () -> Unit,
    activeAnalysts: Int,
    enabled: Boolean,
    running: Boolean,
    stage: AnalysisProgress.Stage?,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    OsCard(radius = 20.dp) {
        // ① 分析类型
        FieldLabel("分析类型")
        SegmentedRow(
            options = AnalysisScope.entries.toList(),
            selected = scope,
            label = { it.label },
            onSelect = onScope,
            compact = true,   // 四个选项在 392dp 上必须一屏放完，常规药丸会切掉最后一个字
        )
        Spacer(Modifier.height(6.dp))
        Text(
            scope.hint,
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )

        Spacer(Modifier.height(14.dp))

        // ② 深度
        FieldLabel("分析深度")
        SegmentedRow(
            options = AnalysisDepth.entries.toList(),
            selected = depth,
            label = { d -> "${d.label} · ${d.debateRounds} 轮" },
            onSelect = onDepth,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "预计耗时 ${estimateText(depth)} · 每位分析师最多 ${depth.maxEvidence} 条证据",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )

        Spacer(Modifier.height(14.dp))

        // ③ 出场分析师
        Row(verticalAlignment = Alignment.CenterVertically) {
            FieldLabel("出场分析师", Modifier.weight(1f))
            NumText("$activeAnalysts / 5", cs.onSurfaceVariant, 11.sp)
        }
        Spacer(Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OsChip("技术面", withTechnical, onClick = { onToggle(0) })
                OsChip("资金面", withCapital, onClick = { onToggle(1) })
                OsChip("情绪面", withSentiment, onClick = { onToggle(2) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OsChip("基本面", withFundamental, onClick = { onToggle(3) })
                OsChip("消息面", withNews, onClick = { onToggle(4) })
            }
            OsChip("结合当日市场情绪", withMarketContext, onClick = { onToggle(5) })
        }

        Spacer(Modifier.height(14.dp))

        // ④ 分析列表 / 范围
        FieldLabel("分析列表")
        if (scope == AnalysisScope.STOCK) {
            if (targetList.isEmpty()) {
                Text(
                    "列表是空的。从自选里点一只加进来，或在个股页点「分析」。",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            } else {
                targetList.take(6).forEachIndexed { i, id ->
                    TargetRow(
                        name = displayName(id),
                        secid = id,
                        index = i,
                        enabled = enabled,
                        onRemove = { onRemoveTarget(id) },
                    )
                }
            }
            if (candidates.isNotEmpty() && enabled) {
                Spacer(Modifier.height(8.dp))
                Text("从自选添加", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    candidates.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            pair.forEach { id ->
                                OsChip(chipLabel(id), false, onClick = { onAddTarget(id) })
                            }
                        }
                    }
                }
            }
        } else if (scope == AnalysisScope.BOARD) {
            // ── 当前选择行（永远可见，替代原来那 6 个写死的 chip）
            // `focusBoard` 预选的板块不管在不在任何大类里都要显示成已选 —— 从板块详情页点进来
            // 的入口就是靠这一行确认"我要分析的是哪个板块"。
            val picked = selectedBoard?.second?.takeIf { it.isNotBlank() }
            Row(
                Modifier.fillMaxWidth()
                    .clickable { onOpenBoardPicker() }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (picked != null) "当前板块 · $picked" else "未选择板块（点这里挑一个）",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (picked != null) cs.onSurface else pal.accent,
                        fontWeight = if (picked != null) FontWeight.Medium else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (picked != null) selectedBoard?.first ?: "" else "行业 / 概念 / 地区，可搜",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Text("›", style = MaterialTheme.typography.titleMedium, color = cs.onSurfaceVariant)
            }

            // 板块分析同样按 `maxTargets` 取成分股（`DefaultAnalysisEngine.resolveTargets`），

            // 只回 `List<Quote>`，没有 total），所以只报「前 N 只」，不编总数。
            val boardCap = AnalysisSettings.maxTargets()
            Spacer(Modifier.height(4.dp))
            Text(
                // 没选板块时不许写"本次分析该板块…"，那样看起来像已经选好了
                if (picked != null) {
                    "本次分析「$picked」的成分股前 $boardCap 只（上限在 设置 ›「AI 分析团队」›「批量与历史」调）"
                } else {
                    "先挑一个板块，再点「开始分析」；默认只取成分股前 $boardCap 只（上限同上）"
                },
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        } else {
            // m-5/ai-5：这里**不止** WATCHLIST 与 MARKET —— QUANT 也落到 else，
            // 于是量化范围会被写成「本次分析当前自选的全部 N 只」，那是彻头彻尾的假话。
            // 现在按 scope 逐档分开：MARKET / QUANT 各说自己的，WATCHLIST 才是自选文案。
            if (scope == AnalysisScope.MARKET) {
                MarketScopeCopy()
            } else if (scope == AnalysisScope.QUANT) {
                Text(
                    "本次分析按「量化筛选」的结果跑：标的来自量化页当前的筛选项与排序，不是自选列表。" +
                        "想换标的请回量化页调整筛选后再进来。" ,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            } else {
                WatchlistScopeCopy(watchlistCount = watchlistCount, cap = AnalysisSettings.maxTargets())
            }
        }

        Spacer(Modifier.height(16.dp))

        // ⑤ 主按钮 + 进度
        if (running) {
            OsButton(
                text = "停止",
                onClick = onStop,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.Stop,
                style = OsButtonStyle.Tonal,
            )
            Spacer(Modifier.height(10.dp))
            val label = stage?.label ?: "准备中"
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(cs.surfaceContainerHighest, RoundedCornerShape(2.dp)),
            ) {
                val f = stage?.fraction ?: 0f
                if (f > 0f) {
                    Box(
                        Modifier
                            .fillMaxWidth(f.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .background(pal.accent, RoundedCornerShape(2.dp)),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            com.ceres.ui.theme.OsAnimatedContent(
                targetState = label,
                modifier = Modifier.fillMaxWidth(),
            ) { text ->
                Column {
                    Text(text, style = MaterialTheme.typography.labelLarge, color = cs.onSurface, maxLines = 1)
                    stage?.detail?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 2)
                    }
                }
            }
        } else {
            OsButton(
                text = "开始分析",
                onClick = onStart,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Filled.PlayArrow,
                style = OsButtonStyle.Filled,
                enabled = when (scope) {
                    AnalysisScope.STOCK -> targetList.isNotEmpty()
                    AnalysisScope.WATCHLIST -> true
                    AnalysisScope.BOARD -> selectedBoard != null
                    // 量化归纳：列表空时不许点（"什么都没命中"不该跑出一份空报告）
                    AnalysisScope.QUANT -> targetList.isNotEmpty()
                    AnalysisScope.MARKET -> true
                },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "点开始才运行；出结果或取消后引擎即停，不留后台任务。",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}


@Composable
private fun SettingsSummaryRow(
    scope: AnalysisScope,
    depth: AnalysisDepth,
    activeAnalysts: Int,
    enabled: Boolean,
    onExpand: () -> Unit,
    onRun: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 16.dp, padding = 12.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${scope.label} · ${depth.label}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    maxLines = 1,
                )
                Text(
                    "$activeAnalysts 位分析师参与（共 5 位可选） · ${depth.debateRounds} 轮辩论",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            OsChip("改设置", false, onClick = onExpand)
            Spacer(Modifier.width(6.dp))
            OsChip("重跑", false, onClick = { if (enabled) onRun() })
        }
    }
}

@Composable
private fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun TargetRow(name: String, secid: String, index: Int, enabled: Boolean, onRemove: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .fadeSlideIn(index)
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface, maxLines = 1)

            // （2026-12-11 读图审计：同页候选 chip 写「比亚迪 002594」，列表里却是 `0.300750`）。
            Text(
                secid.substringAfter('.'),
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
            )
        }
        if (enabled) {
            Box(
                Modifier
                    .size(32.dp)
                    .clickable(interactionSource = src, indication = null) { onRemove() }
                    .pressScale(src),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Close, contentDescription = "移出分析列表", tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
            }
        }
    }
}


@Composable
private fun WatchlistScopeCopy(watchlistCount: Int, cap: Int) {
    val cs = MaterialTheme.colorScheme
    val text = if (watchlistCount <= cap) {
        "本次分析当前自选的全部 $watchlistCount 只（按自选页顺序）"
    } else {
        // 超限时必须说清三件事：这次分析前几只、自选一共几只、上限在哪改
        "本次分析自选的前 $cap 只（自选共 $watchlistCount 只；上限在 设置 ›「AI 分析团队」›「批量与历史」里改）"
    }
    Text(text, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
}

@Composable
private fun MarketScopeCopy() {
    Text(
        "本次分析大盘：指数、涨跌家数、涨停跌停、成交额与热门板块",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun EmptyCard(running: Boolean) {
    val cs = MaterialTheme.colorScheme
    OsCard(radius = 20.dp) {
        Text(
            if (running) "分析进行中…" else "还没有分析结果",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            if (running) {
                "结果会在最后一步一次性给出。中途点「停止」即取消，不会留下后台任务。"
            } else {
                "上面的设置选好之后点「开始分析」。跑完即停、结果冻结在生成时刻，不会随行情继续变。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
    }
}

@Composable
private fun FailureCard(
    message: String,
    onRetry: () -> Unit,
    /**
     * A-037：失败态只有一个「重试」= 唯一的下一步就是"再赌一次同样的条件"。
     * 给第二条出口：换成「快速」档再跑（更少来源、更短路径），以及返回上一页。
     * 两者都可缺省（预览/探针调用不需要）。
     */
    onQuickRetry: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    OsCard(radius = 20.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("分析没有完成", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .background(pal.limitUp.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow), OsShapes.badge)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text("失败", style = MaterialTheme.typography.labelSmall, color = pal.limitUp)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OsButton("重试", onClick = onRetry, style = OsButtonStyle.Tonal)
            if (onQuickRetry != null) {
                OsButton("用快速档再跑", onClick = onQuickRetry, style = OsButtonStyle.Text)
            }
            if (onBack != null) {
                OsButton("返回", onClick = onBack, style = OsButtonStyle.Text)
            }
        }
    }
}

/** secid → 交易代码：`1.600519`→`600519`、`0.300750`→`300750`、`116.00700`→`00700`。 */
private fun shortCode(secid: String): String {
    val dot = secid.indexOf('.')
    return if (dot >= 0 && dot < secid.length - 1) secid.substring(dot + 1) else secid
}

/** 深度 → 预计耗时。数字来自引擎实测（2 轮 ≈4s），只做量级提示，不承诺精度。 */
private fun estimateText(depth: AnalysisDepth): String = when (depth) {
    AnalysisDepth.QUICK -> "≈2s"
    AnalysisDepth.STANDARD -> "≈4s"
    AnalysisDepth.DEEP -> "≈7s"
}
// ─────────────────────────────────────────────────────────────────────────────
// 历史面板（跨启动）
// ─────────────────────────────────────────────────────────────────────────────


@Composable
private fun AnalysisHistoryPanel(
    onClose: () -> Unit,
    onReuse: (AnalysisBriefs.Brief) -> Unit,
    onChanged: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var items by remember { mutableStateOf(AnalysisBriefs.all()) }
    var openId by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    Column(
        Modifier
            .widthIn(max = OsMetrics.contentMaxWidth)
            .fillMaxSize()
            .background(cs.background)
            .statusBarsPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = cs.onSurface)
            }
            Column(Modifier.weight(1f)) {
                Text("分析历史", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    if (items.isEmpty()) "还没有保存过分析" else "共 ${items.size} 条 · 存在本机，换手机不带",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (items.isNotEmpty()) {
                Text(
                    if (confirmClear) "再点一次清空" else "清空",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (confirmClear) MaterialTheme.colorScheme.error else cs.onSurfaceVariant,
                    modifier = Modifier
                        .clickable {
                            if (confirmClear) {
                                AnalysisBriefs.clear(); items = emptyList(); confirmClear = false; onChanged()
                            } else confirmClear = true
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        if (items.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(24.dp)) {
                Text("跑完一次分析后，结论会存在本机，下次打开还能看到。", style = MaterialTheme.typography.bodyMedium, color = cs.onSurface)
                Spacer(Modifier.height(6.dp))
                Text(
                    "留存条数在 设置 ›「AI 分析团队」›「批量与历史」里改；选「不留」就一条都不存。",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                )
            }
            return
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(items.size, key = { i -> items[i].id }) { i ->
                val b = items[i]
                val expanded = openId == b.id
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(cs.surfaceContainerLow, OsShapes.control)
                        .clickable { openId = if (expanded) null else b.id }
                        .padding(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            b.scopeLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            AnalysisBriefs.fmtTime(b.atMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            b.action + if (b.confidence > 0) " · 信心 ${b.confidence}" else "",
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(b.depthLabel, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        if (b.elapsedMs > 0) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${b.elapsedMs / 1000.0}s",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                            )
                        }
                    }
                    if (b.headline.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            b.headline,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurface,
                            maxLines = if (expanded) 12 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (expanded) {
                        if (b.analystLines.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text("分析师", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            b.analystLines.forEach {
                                Text("· $it", style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                            }
                        }
                        if (b.targetLines.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text("逐标的", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            b.targetLines.forEach {
                                Text("· $it", style = MaterialTheme.typography.bodySmall, color = cs.onSurface)
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OsButton("按同样范围再跑一次", onClick = { onReuse(b) }, style = OsButtonStyle.Tonal)
                            Spacer(Modifier.weight(1f))
                            Text(
                                "删除",
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier
                                    .clickable { AnalysisBriefs.remove(b.id); items = AnalysisBriefs.all(); onChanged() }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}


internal fun historyLabel(runs: Int, saved: Int, inMemory: Int): String = buildString {
    if (saved > 0) {
        append("历史 ").append(saved).append(" 条 · 本次会话跑过 ").append(runs).append(" 次")
        if (inMemory > 0 && inMemory != runs) append("（内存 ").append(inMemory).append(" 次）")
    } else {
        append("本次会话跑过 ").append(runs).append(" 次 · 历史 0 条")
    }
}
