package com.ceres.ui.screen

import com.ceres.ui.chart.chartPointsOf
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Bar
import com.ceres.data.VolumeUnit
import com.ceres.ui.AppState
import kotlinx.coroutines.delay
import com.ceres.ui.component.marketTag
import androidx.compose.ui.text.style.TextAlign
import com.ceres.data.clock.MarketClock
import com.ceres.ui.chart.DefaultIntradayTicks
import com.ceres.ui.chart.intradayTicksFor
import com.ceres.ui.chart.chartAxisInk
import com.ceres.ui.chart.IntradayChart
import com.ceres.ui.chart.CandleStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import com.ceres.ui.chart.Drawings
import com.ceres.ui.chart.Drawing
import com.ceres.ui.chart.DrawPoint
import com.ceres.ui.chart.DrawKind
import com.ceres.ui.chart.KLineChart
import com.ceres.ui.chart.ChartPoint as ChartPoint
import com.ceres.ui.chart.OverlayMode
import com.ceres.ui.chart.dayStartIndexes
import com.ceres.ui.chart.multiDayTicks
import com.ceres.ui.component.OsChip
import com.ceres.ui.component.OsButton
import com.ceres.ui.component.OsButtonStyle
import com.ceres.ui.component.rememberLiveData
import com.ceres.ui.component.rememberLiveDataState
import com.ceres.ui.indicator.SubIndicator
import com.ceres.ui.indicator.supportResistance
import com.ceres.ui.theme.LocalOsScale
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import com.ceres.ui.component.srConfigFromPrefs

/** 行情源给的分钟/日线可能是「新→旧」，画图前统一成时间递增（与 StockScreen 同一口径）。 */
private fun List<Bar>.chrono(): List<Bar> =
    if (size < 2 || first().date <= last().date) this else asReversed()

/**
 * 图表全屏页（横屏优先，竖屏也给整屏）。
 *
 * 布局按「横屏优先」设计：手机横过来只有 ~390dp 高，所以顶部所有控件挤在一行，
 * 图表的剩余高度全部让给主图（同花顺全屏也是主图吃满，副图保留但压到最小可读高度）。
 * 竖屏时同样铺满，主图更高，读起来接近桌面版 TradingView 的手感。
 *
 * 手势沿用 KLineChart / IntradayChart 自带的那一套（长按十字光标、双指缩放、单指平移），
 * 这里不额外接管 pointerInput —— 两层手势一定会互相抢事件。
 */
@Composable
fun ChartFullScreen(
    state: AppState,
    secid: String,
    name: String,
    initialPeriod: ChartPeriod = ChartPeriod.DAY,
    onBack: () -> Unit,
    previewVisibleBars: Int? = null,
    previewPan: Float = 0f,
    previewCrosshairIndex: Int? = null,
    /** 离屏预览：预置好画线（`draw-h`/`draw-t`/`draw-x` 前缀），真机恒 null。 */
    previewDrawKind: String? = null,
) {
    val pal = Pal.current
    // 港美/期货没有 30/60 分分钟 K（源只给日线）：不把这两个周期摆出来，避免「选 60 分看到日 K」。
    val periodOptions = remember(secid) { ChartPeriod.entries.filter { it.availableFor(secid) } }
    var tab by remember(initialPeriod, secid) {
        mutableStateOf(if (initialPeriod.availableFor(secid)) initialPeriod else ChartPeriod.DAY)
    }

    var overlay by remember(DisplayPrefs.mainOverlay) { mutableStateOf(OverlayMode.of(DisplayPrefs.mainOverlay)) }
    var sub by remember(DisplayPrefs.subIndicator) { mutableStateOf(SubIndicator.of(DisplayPrefs.subIndicator)) }
    var showTd by remember(DisplayPrefs.showTd) { mutableStateOf(DisplayPrefs.showTd) }
    var showSr by remember(DisplayPrefs.srEnabled) { mutableStateOf(DisplayPrefs.srEnabled) }

    // ── 画线：**只在这一页的内存里**（`DrawPoint` 锚的是 K 线序号，换周期/换票就没意义了）。
    // 需求明确「退出全屏不保存」，所以没走 kv、也不进备份。
    var drawings by remember(secid) { mutableStateOf<List<Drawing>>(emptyList()) }
    var selectedId by remember(secid) { mutableStateOf<Long?>(null) }
    var tool by remember { mutableStateOf<DrawKind?>(null) }
    // 趋势线第一点（第二次点击才成线）；文字标注的待输入点
    var pendingPoint by remember { mutableStateOf<DrawPoint?>(null) }
    var noteDraft by remember { mutableStateOf<Pair<DrawPoint, String>?>(null) }

    // 昨收只用于分时涨跌幅；K 线自己按窗口极值定轴，不需要它
    val detailSeed = remember(secid) { state.repo.cachedDetail(secid) }
    val fullMarket = remember(secid) { com.ceres.ui.component.clockMarketOfSecid(secid) }
    val detail = rememberLiveData("detail:$secid", detailSeed, market = fullMarket) { state.repo.detail(secid) }
    val prevClose = detail?.quote?.prevClose ?: 0.0


    com.ceres.ui.theme.SuppressCloudWhileVisible()
    // ⚠️ 整屏不透明底：会让 `OsTheme` 的云雾在本页完全不可见 —— 全屏 K 线的**有意选择**，

    // 全屏页要躲开状态栏与导航条：`MainActivity` 是 edge-to-edge（`enableEdgeToEdge()`），
    // 根容器不自己留 insets 的话，顶栏的返回键与退出按钮会压在时间/电量上（1.9.37 真机反馈）。
    // 用 `safeDrawing` 而不是只 `statusBars`：手势导航条同样会吃掉最底下那条周期/工具行。
    // 离屏预览没有 insets（全为 0），所以样张与改动前逐像素一致。
    Box(
        Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 6.dp)) {
            val landscape = maxWidth > maxHeight
            // 横屏高度紧张（1080px≈392dp），三个 pane 只能都压扁；竖屏相反，主图若吃掉全部
            // 剩余高度，量/副图会挤成一条线（实拍过：MACD 只剩 100px，-25 与 -50 两个刻度叠在一起）。
            // 图表分层高度跟 DPI 走（结构尺寸缩放，字号不动）：OsMetrics.scale 在 xxhdpi = 1.00，
            // 所以 3.0 密度机器上与改动前逐像素一致；mdpi 上下调 8%，避免主图占比被压扁。
            val osScale = LocalOsScale.current
            val volH = (if (landscape) 46.dp else 84.dp) * osScale
            val subH = (if (landscape) 58.dp else 104.dp) * osScale
            val axisH = 13.dp * osScale
            val headerH = if (landscape) 34.dp else 42.dp

            // 竖屏有两行的地方就分两行，横屏只有一行的余量，挤成一行。
            val chipsH = if (landscape) 34.dp else 68.dp
            // 图例三条各 14dp + 日期轴 13dp 是固定开销
            // 竖屏周期单独占一行（顶栏只留名称与退出），横屏挤在顶栏里
            val periodRowH = if (landscape) 0.dp else 34.dp
            val reserved = headerH + periodRowH + chipsH + 42.dp + axisH + volH + subH + 8.dp
            val mainH = (maxHeight - reserved).coerceAtLeast((if (landscape) 110.dp else 220.dp) * osScale)

            // 周期 + 九转/支撑阻力：横屏塞进顶栏，竖屏单独一行（否则 7 个周期被退出按钮顶掉「月K」）
            val periodChips: @Composable (Modifier) -> Unit = { m ->
                Row(
                    m.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    periodOptions.forEach { p ->
                        OsChip(p.label, tab == p, onClick = { tab = p })
                    }
                    if (tab.isKline) {
                        Spacer(Modifier.width(6.dp))
                        OsChip("九转", showTd, onClick = {
                            showTd = !showTd
                            DisplayPrefs.showTd = showTd
                            DisplayPrefs.save()
                        })
                        OsChip("支撑阻力", showSr, onClick = {
                            showSr = !showSr
                            DisplayPrefs.srEnabled = showSr
                            DisplayPrefs.save()
                        })
                    }
                    Spacer(Modifier.width(10.dp))
                }
            }

            Column(Modifier.fillMaxSize()) {
                // ── 顶栏：返回 + 名称（+ 横屏时周期）+ 退出全屏
                Row(
                    Modifier.fillMaxWidth().height(headerH),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.width(34.dp)) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = pal.axis)
                    }
                    // A-025：全屏里原来只有股票名 —— 周期不写、量单位只在量轴刻度里出现，

                    Column(Modifier.weight(1f)) {
                        Text(
                            name,
                            style = MaterialTheme.typography.titleSmall.copy(
                                fontSize = if (landscape) 13.sp else 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            // 量纲用数据层声明的 `bar.volumeUnit`（A 股=手、港美=股），不按市场猜
                            tab.label + " · 量单位 " + (detail?.bars?.lastOrNull()?.volumeUnit?.zh ?: "手"),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = if (landscape) 9.sp else 10.sp),
                            color = pal.axis,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    if (landscape) periodChips(Modifier.weight(1f)) else Spacer(Modifier.weight(1f))
                    IconButton(onClick = onBack, modifier = Modifier.width(34.dp)) {
                        Icon(Icons.Filled.FullscreenExit, contentDescription = "退出全屏", tint = pal.axis)
                    }
                }

                if (!landscape) periodChips(Modifier.fillMaxWidth().height(periodRowH))

                // 主图叠加 / 副图切换：横竖屏都要有。竖屏分两行（一屏放得下），
                // 横屏高度只剩一行余量，两个分组并排各占一半。
                if (tab.isKline) {
                    val overlayLine: @Composable (Modifier) -> Unit = { m ->
                        FullChipLine(
                            prefix = "主图",
                            options = OverlayMode.entries,
                            selected = overlay,
                            label = { it.label },
                            modifier = m,
                            onSelect = {
                                overlay = it
                                DisplayPrefs.mainOverlay = it.name
                                DisplayPrefs.save()
                            },
                        )
                    }
                    val subLine: @Composable (Modifier) -> Unit = { m ->
                        FullChipLine(
                            prefix = "副图",
                            options = SubIndicator.entries,
                            selected = sub,
                            label = { it.label },
                            modifier = m,
                            onSelect = {
                                sub = it
                                DisplayPrefs.subIndicator = it.name
                                DisplayPrefs.save()
                            },
                        )
                    }
                    if (landscape) {
                        Row(Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
                            overlayLine(Modifier.weight(1f))
                            subLine(Modifier.weight(1f))
                        }
                    } else {
                        Column {
                            overlayLine(Modifier)
                            subLine(Modifier.padding(bottom = 4.dp))
                        }
                    }
                }

                // ── 画线工具条（只在 K 线 + 全屏时出现）
                if (tab.isKline) {
                    DrawToolbar(
                        tool = tool,
                        count = drawings.size,
                        selected = selectedId != null,
                        pendingTrend = pendingPoint != null,
                        onTool = { k -> tool = if (tool == k) null else k; pendingPoint = null },
                        onUndo = {
                            // 撤销：先撤"画到一半的趋势线第一点"，再撤最后一条图形
                            if (pendingPoint != null) pendingPoint = null else drawings = Drawings.undo(drawings)
                        },
                        onClear = { drawings = emptyList(); selectedId = null; pendingPoint = null },
                        onDelete = {
                            selectedId?.let { id -> drawings = Drawings.remove(drawings, id) }
                            selectedId = null
                        },
                    )
                }

                // ── 图表本体：铺满剩余高度
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    if (tab.isKline) {
                        KLineFullBlock(
                            state = state,
                            secid = secid,
                            tab = tab,
                            overlay = overlay,
                            sub = sub,
                            showTd = showTd,
                            showSr = showSr,
                            mainH = mainH,
                            volH = volH,
                            subH = subH,
                            previewVisibleBars = previewVisibleBars,
                            previewPan = previewPan,
                            previewCrosshairIndex = previewCrosshairIndex,
                            drawings = drawings,
                            selectedId = selectedId,
                            tool = tool,
                            pendingPoint = pendingPoint,
                            previewDrawKind = previewDrawKind,
                            onDrawPoint = { pt ->
                                when (tool) {
                                    DrawKind.HLINE -> drawings = drawings + Drawing.HLine(Drawings.nextId(drawings), pt.price)
                                    DrawKind.TREND -> {
                                        val first = pendingPoint
                                        if (first == null) pendingPoint = pt
                                        else {
                                            drawings = drawings + Drawing.Trend(Drawings.nextId(drawings), first, pt)
                                            pendingPoint = null
                                        }
                                    }
                                    DrawKind.TEXT -> noteDraft = pt to ""
                                    null -> Unit
                                }
                                selectedId = null
                            },
                            onPick = { hit -> selectedId = hit?.id },
                        )
                    } else {
                        IntradayFullBlock(
                            state = state,
                            secid = secid,
                            days = tab.days,
                            prevClose = prevClose,
                            previewVisiblePoints = previewVisibleBars,
                            previewPan = previewPan,
                            previewCrosshairIndex = previewCrosshairIndex,
                            volumeUnit = detail?.bars?.lastOrNull()?.volumeUnit ?: VolumeUnit.HANDS,
                        )
                    }
                }
            }
        }

        // ── 文字标注输入（页面级，盖在图表上）：确认后落成 `Drawing.Note`
        noteDraft?.let { draft ->
            NoteDialog(
                draft = draft,
                onDraft = { t -> noteDraft = draft.first to t },
                onConfirm = {
                    val text = Drawings.clampNote(draft.second)
                    if (text != null) {
                        drawings = drawings + Drawing.Note(Drawings.nextId(drawings), draft.first, text)
                    }
                    noteDraft = null
                    tool = null
                },
                onDismiss = { noteDraft = null },
            )
        }
    }
}

@Composable
private fun KLineFullBlock(
    state: AppState,
    secid: String,
    tab: ChartPeriod,
    overlay: OverlayMode,
    sub: SubIndicator,
    showTd: Boolean,
    showSr: Boolean,
    mainH: androidx.compose.ui.unit.Dp,
    volH: androidx.compose.ui.unit.Dp,
    subH: androidx.compose.ui.unit.Dp,
    previewVisibleBars: Int?,
    previewPan: Float,
    previewCrosshairIndex: Int?,
    // ── 画线：状态在页面级持有，这里只负责画与接手势
    drawings: List<Drawing>,
    selectedId: Long?,
    tool: DrawKind?,
    pendingPoint: DrawPoint?,
    previewDrawKind: String?,
    onDrawPoint: (DrawPoint) -> Unit,
    onPick: (Drawing?) -> Unit,
) {
    val pal = Pal.current
    val seed = remember(secid, tab.klt) {
        if (tab.klt == 101) state.repo.cachedBars(secid, 101) else emptyList()
    }
    // 全屏一屏至少 240 根：横屏宽、根数少会显得蜡烛稀疏
    // 「重试」把 retry 计数塞进 key：点一下就是一个新 key → 真的重取（不是只把提示关掉）。
    var retry by remember(secid, tab.klt) { mutableStateOf(0) }
    val barsState = rememberLiveDataState("bars:$secid:${tab.klt}:240:r$retry", seed, market = com.ceres.ui.component.clockMarketOfSecid(secid)) {
        state.repo.bars(secid, tab.klt, 240)
    }
    val bars = remember(barsState.value) { barsState.value.chrono() }
    val sr = remember(bars, showSr, DisplayPrefs.srEnabled, DisplayPrefs.srLevels, DisplayPrefs.srBinWidth) {
        if (showSr && bars.size >= 60) supportResistance(bars, srConfigFromPrefs()) else emptyList()
    }
    if (bars.isEmpty()) {
        ChartEmptyBox(
            what = "K 线",
            secid = secid,
            loading = barsState.loading,
            error = barsState.error,
            settled = rememberEmptySettled("bars:$secid:${tab.klt}:full"),
            pal = pal,
            onRetry = { retry += 1 },
        )
        return
    }
    // 预览：把画线按前缀预置好（真机恒 null）。锚点取可见窗口里的真实 K 线，
    // 所以图上位置与"手指点在这里"完全一致，不是画在图外的假线。
    val drawnForPreview = remember(bars, previewDrawKind) {
        if (previewDrawKind == null || bars.isEmpty()) emptyList()
        else {
            // 锚点必须落在**可见窗口**里（默认只显示最后 60 根）：取 `n/2` 会落在窗口外，
            // 价格超出纵轴范围后 `drawDrawings` 的可见性判断直接把线丢掉（实测 line 不出现）。
            val n = bars.size
            val mid = bars[(n - 8).coerceAtLeast(0)]
            val later = bars[(n - 2).coerceAtLeast(0)]
            when (previewDrawKind) {
                "h" -> listOf(Drawing.HLine(1L, Drawings.snapPrice(bars, n / 2, mid.close)))
                "t" -> listOf(Drawing.Trend(1L, DrawPoint((n - 20).coerceAtLeast(0), bars[(n - 20).coerceAtLeast(0)].close), DrawPoint((n - 2).coerceAtLeast(0), later.close)))
                else -> listOf(
                    Drawing.Note(1L, DrawPoint((n - 8).coerceAtLeast(0), mid.high), "压力位 · 放量滞涨"),
                    Drawing.HLine(2L, Drawings.snapPrice(bars, (n - 8).coerceAtLeast(0), mid.close)),
                )
            }
        }
    }
    val drawList = if (drawnForPreview.isNotEmpty()) drawnForPreview else drawings
    val drawSel = if (drawnForPreview.isNotEmpty()) null else selectedId

    KLineChart(
        bars = bars,
        identityKey = "full:$secid:${tab.klt}",
        overlay = overlay,
        sub = sub,
        upColor = pal.up,
        downColor = pal.down,
        gridColor = pal.grid,
        axisColor = chartAxisInk(pal.axis, pal.grid),
        backdrop = MaterialTheme.colorScheme.surfaceContainerLow,
        toneColors = listOf(pal.ma5, pal.ma10, pal.ma20),
        // 单位由数据层声明（`Bar.volumeUnit`）：全屏量柱更高更显眼，标错量纲更容易被看出来。
        volumeUnit = (bars.lastOrNull()?.volumeUnit ?: VolumeUnit.HANDS).zh,
        // C-9：指标包复用判据要带票身份（同市场同周期根数常常相等，光判根数会让指标跟着上一只票）
        secid = secid,
        modifier = Modifier.fillMaxSize(),
        ma60Color = pal.ma60,
        showTd = showTd,
        visibleBars = previewVisibleBars,
        panFraction = previewPan,
        hintBgColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        klt = tab.klt,
        srLevels = sr,
        previewCrosshairIndex = previewCrosshairIndex,
        // 全屏页与日内页共用同一套设置：网格浓度 / 蜡烛样式 / 十字光标开关
        gridAlpha = DisplayPrefs.chartGridAlpha,
        candleStyle = CandleStyle.of(DisplayPrefs.candleStyle),
        crosshairEnabled = DisplayPrefs.crosshair,
        mainPaneHeight = mainH,
        volPaneHeight = volH,
        subPaneHeight = subH,
        drawings = drawList,
        selectedDrawingId = drawSel,
        drawTool = if (previewDrawKind != null) null else tool,
        // 画线激活时十字光标让位（同一个手势槽位只能有一个用途）：
        // 水平线靠长按、趋势线/文字靠轻点，都不需要十字线。
        onDrawPoint = { if (previewDrawKind == null) onDrawPoint(it) },
        onPickDrawing = { if (previewDrawKind == null) onPick(it) },
    )
}

@Composable
private fun IntradayFullBlock(
    // 分时量的量纲由数据层按标的申报（`Bar.volumeUnit`），这里只做格式化的透明传递。
    volumeUnit: VolumeUnit = VolumeUnit.HANDS,
    state: AppState,
    secid: String,
    days: Int,
    prevClose: Double,
    previewVisiblePoints: Int?,
    previewPan: Float,
    previewCrosshairIndex: Int?,
) {
    val pal = Pal.current
    // A-13a：首帧种子只取纯内存层（不读盘）；冷盘首帧为空时由下方取数补齐
    val seed = remember(secid, days) { state.repo.cachedTrendsMemory(secid, days) }
    var retry by remember(secid, days) { mutableStateOf(0) }
    val rawState = rememberLiveDataState("trends:$secid:$days:r$retry", seed, market = com.ceres.ui.component.clockMarketOfSecid(secid)) {
        state.repo.trendsLive(secid, days)
    }
    val raw = rawState.value
    val points = remember(raw) { chartPointsOf(raw) }
    // 与个股页同一套时段表（全屏里更容易看出横轴是否按交易所画对）
    val clockMarket = remember(secid) { com.ceres.ui.component.clockMarketOfSecid(secid) }
    val ticks = remember(raw, days, clockMarket) {
        if (days > 1) {
            multiDayTicks(raw.map { it.time })
        } else {
            intradayTicksFor(
                clockMarket,
                night = com.ceres.ui.chart.isNightSeries(raw.map { it.time }),
            )
        }
    }
    val dayStarts = remember(raw, days) {
        if (days > 1) dayStartIndexes(raw.map { it.time }) else emptyList()
    }
    if (points.isEmpty()) {
        ChartEmptyBox(
            what = "分时",
            secid = secid,
            loading = rawState.loading,
            error = rawState.error,
            settled = rememberEmptySettled("trends:$secid:$days:full"),
            pal = pal,
            onRetry = { retry += 1 },
        )
        return
    }
    IntradayChart(
        points = points,
        identityKey = "full:$secid:$days:${clockMarket.name}",
        prevClose = prevClose,
        upColor = pal.up,
        downColor = pal.down,
        gridColor = pal.grid,
        axisColor = chartAxisInk(pal.axis, pal.grid),

        avgColor = pal.ma5,
        backdrop = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxSize(),
        xTicks = ticks,
        visiblePoints = previewVisiblePoints,
        panFraction = previewPan,
        days = days,
        market = clockMarket,
        volumeUnit = volumeUnit.zh,
        dayStarts = dayStarts,
        previewCrosshairIndex = previewCrosshairIndex,
        priceDigits = priceDigitsOf(secid),
    )
}

/** 全屏页的一行指标 chip：前缀 + 可横滚的药丸（与个股页 ChipRow 同一视觉）。 */
@Composable
private fun <T> FullChipLine(
    prefix: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            prefix,
            fontSize = 9.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(26.dp),
        )
        options.forEach { opt ->
            OsChip(text = label(opt), selected = opt == selected, onClick = { onSelect(opt) })
        }
        Spacer(Modifier.width(10.dp))
    }
}

// ──────────────────────────────────────────────────────────────── 空态（"加载中" ≠ "没有数据"）

/**
 * 首轮等待多久之后再承认"没有数据"：常量收在 `DisplayThresholds.EMPTY_GRACE_MS`。
 *
 * data 层的 `rememberLiveData` 只回结果、不回状态（没有 loading/error 位），
 * 所以这里用"超时仍为空"当判据：5 秒够一轮真实请求（含重试）跑完，
 * 再空基本就是源确实没有这条数据。
 */
private val EMPTY_GRACE_MS = com.ceres.ui.component.DisplayThresholds.EMPTY_GRACE_MS

@Composable
private fun rememberEmptySettled(key: Any?): Boolean {
    var settled by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key) {
        delay(EMPTY_GRACE_MS)
        settled = true
    }
    return settled
}


@Composable
private fun ChartEmptyBox(
    what: String,
    secid: String,
    loading: Boolean,
    error: String?,
    settled: Boolean,
    pal: StockPalette,
    onRetry: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                // 失败优先：有 Err 就说明"空"不是事实，而是没取到（不许再印停牌/退市）
                error != null -> {
                    Text(
                        "${what}取不到：网络或数据源失败",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(10.dp))
                    OsButton("重试", onClick = onRetry, style = OsButtonStyle.Tonal)
                }
                loading || !settled -> Text(
                    "加载中…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> {
                    // 措辞统一走 ProblemCopy：这里属于「请求成功但没内容」= 确实为空（EMPTY），

                    Text(
                        com.ceres.ui.component.emptyTitle(what),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        emptyReason(what, secid),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "可切到「分时」查看当日走势",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Spacer(Modifier.height(10.dp))

                    OsButton("重试", onClick = onRetry, style = OsButtonStyle.Tonal)
                }
            }
        }
    }
}

/** 空态的具体原因：按市场说人话，不写"未知错误"。 */
private fun emptyReason(what: String, secid: String): String = when (marketTag(secid)) {
    "港", "美" -> "该市场的${what}数据源只覆盖部分标的"
    "期" -> "该合约没有${what}数据"
    "指" -> "该指数不提供${what}数据"
    "债" -> "该转债的${what}数据缺失（成交稀疏，源常常不给）"
    else -> "本次未取到${what}数据，可稍后重试"
}


@Composable
private fun DrawToolbar(
    tool: DrawKind?,
    count: Int,
    selected: Boolean,
    pendingTrend: Boolean,
    onTool: (DrawKind) -> Unit,
    onUndo: () -> Unit,
    onClear: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 2.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DrawKind.entries.forEach { k ->
            OsChip(
                text = k.label,
                selected = tool == k,
                onClick = { onTool(k) },
            )
        }
        Spacer(Modifier.width(6.dp))
        // 撤销/清空在不适用时置灰但**保留占位**：按钮位置跳动比"点不动"更让人困惑
        // `OsChip` 没有 enabled 参数（Common.kt 是共享文件，不擅自改签名）：
        // 不可用时把 onClick 变成空操作 + 内容置灰，位置保持不变。
        val canUndo = count > 0 || pendingTrend
        val canClear = count > 0
        Box(Modifier.alpha(if (canUndo) 1f else 0.45f)) {
            OsChip(text = if (pendingTrend) "撤销落点" else "撤销", selected = false, onClick = { if (canUndo) onUndo() })
        }
        Box(Modifier.alpha(if (canClear) 1f else 0.45f)) {
            OsChip(text = "清空", selected = false, onClick = { if (canClear) onClear() })
        }
        if (selected) {
            Spacer(Modifier.width(6.dp))
            OsChip(text = "删除选中", selected = true, onClick = onDelete)
        }
        Spacer(Modifier.width(10.dp))
    }
}

/**
 * 文字标注输入：≤12 字（`Drawings.MAX_TEXT`）。
 *
 * 为什么用对话框而不是就地编辑：图表区全是手势，塞一个 `BasicTextField` 进去
 * 会和平移/缩放抢事件；对话框是唯一不会互相干扰的形态（同花顺也是弹输入框）。
 */
@Composable
private fun NoteDialog(
    draft: Pair<DrawPoint, String>,
    onDraft: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文字标注", style = MaterialTheme.typography.titleSmall) },
        text = {
            Column {
                OutlinedTextField(
                    value = draft.second,
                    onValueChange = { onDraft(Drawings.clampNote(it) ?: "") },
                    singleLine = true,
                    label = { Text("最多 ${Drawings.MAX_TEXT} 字") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "${draft.second.length}/${Drawings.MAX_TEXT}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = Drawings.clampNote(draft.second) != null) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
