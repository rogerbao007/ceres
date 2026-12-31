package com.ceres.ui.chart

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import com.ceres.data.clock.MarketClock
import com.ceres.ui.component.formatVolume
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange

/** 缩放的下限：至少保留 30 个点，再少就只剩几段折线了。 */
private const val MIN_INTRADAY_POINTS = 30

/** 一日的分时时间刻度：位置（0..1）+ 文案。09:30 / 10:30 / 11:30·13:00 / 14:00 / 15:00。 */
val DefaultIntradayTicks: List<Pair<Float, String>> = listOf(
    0.00f to "09:30",
    0.25f to "10:30",
    0.50f to "11:30/13:00",
    0.75f to "14:00",
    1.00f to "15:00",
)

/**
 * A 股时段（分钟数，左闭右开）：09:30–11:30、13:00–15:00 —— 与 `MarketClock.MarketProfile.CN.sessions`
 * 完全一致。写成常量只是为了让 [sessionFractions] 的默认参数不依赖时钟对象（纯函数好测），
 * 调用方一律按 secid 传 `MarketClock.profile(market).sessions`。
 */
internal val CnSessions: List<IntRange> =
    MarketClock.profile(MarketClock.ClockMarket.CN).sessions

/**
 * 各交易所的分时横轴刻度（位置 0..1 + 文案）。
 *
 * A 股直接用 [DefaultIntradayTicks]（保持历史像素不变），其余按各自的时段表算：
 *  - 港股 09:30 / 10:45 / **12:00·13:00** / 14:30 / 16:00 —— 午休是一个点，合写成一条刻度，
 *    跟 A 股「11:30/13:00」同一个画法（拆成两条会在这个 x 上叠字）。
 *  - 美股 09:30 / 11:00 / 12:30 / 14:00 / 16:00 —— 连续交易，中间不断开。
 *  - 期货 09:00 / **10:15·10:30** / 11:30 / 13:30 / 15:00（夜盘不参与，图上不出现）。
 *
 * 位置一律用 [sessionSlot] / [sessionTotal] 算，与价格线用的是同一套映射，
 * 所以刻度永远压在自己那根数据点上。
 */
fun intradayTicksFor(
    market: MarketClock.ClockMarket,
    /**
     * 夜盘序列。期货的夜盘（21:00–02:30）与日盘是两张不同的时段表，
     * 同一份 `profile.sessions` 算出的位置对夜盘点全是错的（会全挤在 0）。
     */
    night: Boolean = false,
): List<Pair<Float, String>> {
    if (market == MarketClock.ClockMarket.CN) return DefaultIntradayTicks
    if (market == MarketClock.ClockMarket.FUT && night) {
        val nightSessions = listOf(FutNightSession)
        val nightTotal = sessionTotal(nightSessions)
        val nightMarks = listOf(
            21 * 60 to "21:00",
            23 * 60 to "23:00",
            25 * 60 to "01:00",
            26 * 60 + 30 to "02:30",
        )
        return nightMarks.map { (m, label) ->
            (sessionSlot(m, nightSessions).toFloat() / nightTotal).coerceIn(0f, 1f) to label
        }
    }
    val sessions = MarketClock.profile(market).sessions
    val total = sessionTotal(sessions)
    if (total <= 0) return DefaultIntradayTicks
    val marks: List<Pair<Int, String>> = when (market) {
        MarketClock.ClockMarket.HK -> listOf(
            9 * 60 + 30 to "09:30",
            10 * 60 + 45 to "10:45",
            12 * 60 to "12:00/13:00",
            14 * 60 + 30 to "14:30",
            16 * 60 to "16:00",
        )
        MarketClock.ClockMarket.US -> listOf(
            9 * 60 + 30 to "09:30",
            11 * 60 to "11:00",
            12 * 60 + 30 to "12:30",
            14 * 60 to "14:00",
            16 * 60 to "16:00",
        )
        MarketClock.ClockMarket.FUT -> listOf(
            9 * 60 to "09:00",
            10 * 60 + 15 to "10:15/10:30",
            11 * 60 + 30 to "11:30",
            13 * 60 + 30 to "13:30",
            15 * 60 to "15:00",
        )
        // A 股在上面已经提前返回了；这里只是让 when 穷尽
        MarketClock.ClockMarket.CN -> emptyList()
    }
    return marks.map { (m, label) ->
        (sessionSlot(m, sessions).toFloat() / total).coerceIn(0f, 1f) to label
    }
}

/**
 * 分时图（支持一日/五日，支持双指缩放与横向拖动）：
 *  - 左轴绝对价格、右轴涨跌幅，两条轴都落在 1dp 网格线上；0.00% 恰好压在昨收虚线上；
 *  - 价格线在昨收上下分别用涨/跌色填充（「涨区/跌区分色底」），均价线灰色；
 *  - 下方成交量副图（涨跌色柱）+ 自己的「万手」量轴；
 *  - 时间轴贴底，首末标签对齐到两侧不裁切。
 *
 * [prevClose] 是基准价：一日 = 昨收，五日 = 首日基准价（调用方给）。
 * [visiblePoints] / [panFraction] 只给离屏预览用（预览点不了屏幕），真机走手势。
 */

private val IntradayTickStyle = TextStyle(fontSize = 9.sp, fontFeatureSettings = "tnum")
/** A-09：空态提示样式（原先每次 draw 建 `AxisStyle.copy(fontSize = 10.sp)`）。 */
private val EmptyNoteStyle = AxisStyle.copy(fontSize = 10.sp)

@Composable
fun IntradayChart(
    points: List<ChartPoint>,

    identityKey: String,
    prevClose: Double,
    upColor: Color,
    downColor: Color,
    gridColor: Color,
    axisColor: Color,
    modifier: Modifier = Modifier,
    xTicks: List<Pair<Float, String>> = DefaultIntradayTicks,
    showVolume: Boolean = true,
    volumeRatio: Float = 0.26f,
    showAxis: Boolean = true,
    avgColor: Color = axisColor,
    axisWidthLeft: Float = 38f,
    axisWidthRight: Float = 42f,
    visiblePoints: Int? = null,
    panFraction: Float = 0f,
    days: Int = 1,
    /** 真实换天点在原始序列里的下标（调用方按 time 回退算出）；空表示没有多日信息。 */
    dayStarts: List<Int> = emptyList(),
    /**
     * 交易所：决定横轴的**交易时段表**（午休是否断开、收盘几点）。
     * A 股 09:30–11:30 + 13:00–15:00（240 槽）、港股 09:30–12:00 + 13:00–16:00（330 槽）、
     * 美股 09:30–16:00 连续（390 槽）、期货 09:00–10:15 / 10:30–11:30 / 13:30–15:00。
     * 时段表统一从 `MarketClock.profile(market).sessions` 取，不在本文件另写一份，
     * 否则日历改了、横轴还是旧的（港美图上曾把 16:00 的收盘画到 15:00 的位置）。
     */
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    /** 离屏预览：把十字光标钉在窗口第几点（离屏跑不了长按手势）。 */
    previewCrosshairIndex: Int? = null,
    /** 画布不透明底：卡片材质半透明时用它把数据区钉成实色。*/
    backdrop: Color? = null,
    /** 量纲：手 / 股（由调用方按市场给，见 `Common.kt` 的 isShareUnit）。 */
    volumeUnit: String = "手",
    /**
     * 价格刻度的小数位（2026-11-26 自查）：`formatPriceTick` 写死 2 位，转债是 4 位口径
     * （144.9660 与 144.966 差一个 tick，2 位下两者都印成 144.97，读数等于骗人）。
     * 调用方按 `Units.kindOf(secid).digits` 给；轴标签最多用 3 位（4 位在 38dp 轴里放不下）。
     */
    priceDigits: Int = 2,
) {
    // 刻度/图例文字每帧都要 measure 一次；默认缓存只有 8 条，一屏十来种数字就冲掉了。
    // 提到 64 条后，同一批标签（价格刻度、MA 值、量值）在缩放拖动时几乎全命中，不再走排版。
    val tm = rememberTextMeasurer(cacheSize = 64)
    // A-09：绘制期文本布局缓存（同 KLineChart）；随 tm 生命周期持有。
    val texts = remember(tm) { ChartTextCache(tm) }
    // 「这条序列没有时刻」的日志去抖（只在组合期建一次，draw 里 compareAndSet 语义）
    val loggedNoTime = remember(points) { java.util.concurrent.atomic.AtomicBoolean(false) }
    // 真实行情里偶发 0 价占位点（集合竞价前的空点）或非有限值；它们一旦参与「极值」计算，
    // 纵轴就会被撑到 ±100%，整条曲线压成一条贴在昨收上的直线（线上见过这个 bug）。
    // 这类点没有任何信息量，直接在入口滤掉，后面所有下标/刻度都以过滤后的序列为准。
    // 行情源给的分时序列里偶尔混着脏 tick：0 价占位点、或者离昨收十几二十个点的离谱值。
    // 它们一旦参与「极值」计算，纵轴就被撑到 ±22%，整条曲线压成贴着昨收的直线，
    // 同时画面上留下一根从曲线扎到地板的竖线（线上真实见过）。
    // 这里先用中位数 + MAD 做稳健离群剔除（真实行情 MAD 很小，不会误杀正常波动）。
    // 收盘之后的点（同花顺 TRENDS 会给到 15:05–15:30 的盘后成交）不参与绘制：
    // 横轴是按交易时段分档的（A 股 240 段），盘后点按时间映射就会越过 15:00 往右画。

    // 期货夜盘（21:00–02:30）与日盘是两张时段表：夜盘的点在日盘时段表里全落在开盘前，

    // 命中夜盘就换成虚拟区间 [FutNightSession]，并把凌晨的点抬到 24:00 之后。
    val nightWant = remember(points, market) {
        market == MarketClock.ClockMarket.FUT && isNightSeries(points.map { it.time })
    }
    // 夜盘与多日**互斥**（C-7，2026-11-27）：夜盘是单日里跨午夜的连续段（21:00→02:30，330 槽），
    // 多日则是「每天从 09:30 重来」的重复时段表；两者叠在一张横轴上没有共同的坐标系，

    // 同时要求时按**单日夜盘**画，并记一条日志——不静默改口径（`effDays` 下面也据此归 1）。
    val nightSeries = effectiveNightMode(nightWant, days)
    if (nightWant && days > 1) {
        com.ceres.data.perf.RuntimeLog.i(
            "chart",
            "夜盘序列不按多日画（days=$days）：夜盘是单日跨午夜段，多日时段表对不上，已按单日处理",
        )
    }
    val sessions = remember(market, nightSeries) {
        if (nightSeries) listOf(FutNightSession) else MarketClock.profile(market).sessions
    }
    val minuteOf: (Int) -> Int = if (nightSeries) ::nightMinute else { m -> m }

    val closed = remember(points, sessions, minuteOf) { trimAfterSession(points, sessions, minuteOf) }
    val pts = remember(closed, prevClose) {
        val points = closed
        val sane = points.filter {
            it.price.isFinite() && it.price > 0.0 &&
                (prevClose <= 0.0 || abs(it.price / prevClose - 1.0) <= 0.35) &&
                it.avg.isFinite() && it.volume.isFinite()
        }
        if (sane.size < 8) sane else {
            val sorted = sane.map { it.price }.sorted()
            val med = sorted[sorted.size / 2]
            val mad = sorted.map { abs(it - med) }.sorted()[sorted.size / 2].coerceAtLeast(med * 0.0005)
            val limit = maxOf(12.0 * mad, med * 0.12)
            sane.filter { abs(it.price - med) <= limit }
        }
    }
    // 换天点由调用方按原始 time 算好传进来（五日接口常常不给日期，但每天都从 09:30 重来一遍，
    // 「时刻回退」就是可靠的换天判据）。早先按 total/days 等分来画日分隔线，
    // 数据只有一天时会在一天里凭空切出 4 条线，属于自造。
    val total = pts.size
    // 被剔除的点数（0 价占位 / 非有限值 / MAD 离群）：画在图角落，不静默（C-3）。
    val droppedCount = remember(closed, pts) { (closed.size - pts.size).coerceAtLeast(0) }
    // **不信任调用方传的 days**：源只回一天（新上市、停牌复牌、接口降级）时按 `days` 摊开，
    // 曲线会被压到左边 1/days，读成「今天只走了五分之一就停盘」——线上见过（五日 240 点画成 1/5）。
    // 判据用交易时段总槽位而不是写死 240：港股 330、美股 390 的"一天"本来就比 A 股长。
    // 退化时同时把 dayStarts 清掉，否则日分隔线还在只剩一天的数据上凭空画线。
    // 判据用「一天有多少槽位」：不足**两天**就不可能真是多日序列（半天的 5 日图、
    // 停牌复牌只回一天、接口降级回 240 点都是这种）。阈值不写死 240 —— 港股 330、美股 390。
    val daySlots = remember(sessions) { sessionTotal(sessions) }
    val effDays = remember(days, total, daySlots) {
        if (days <= 1) 1 else if (total < daySlots * 2) 1 else days
    }
    if (effDays != days) {
        com.ceres.data.perf.RuntimeLog.i(
            "trends",
            "只有 $total 点（不足两天 = ${daySlots * 2}），按单日画，忽略 days=$days",
        )
    }
    val effDayStarts = if (effDays == days) dayStarts else emptyList()
    // 缩放窗口：至少 30 个点（少于这个数价格线就只剩几段折线，看不出形态）
    val minVisible = min(MIN_INTRADAY_POINTS, total).coerceAtLeast(1)
    // State 对象而非 by 委托：pointerInput(points) 只在 points 换时重启，闭包捕获的普通 Int
    // 会停在首次组合的值，缩放/拖动第二次就不动了
    val visibleState = remember(identityKey, market, days) {
        ChartStateKeyProbe.intradayStateCreates.incrementAndGet()
        mutableIntStateOf((visiblePoints ?: total).coerceIn(minVisible, total.coerceAtLeast(1)))
    }
    val startState = remember(identityKey, market, days) {
        val maxStart = (total - visibleState.intValue).coerceAtLeast(0)
        mutableIntStateOf((maxStart * panFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, maxStart))
    }

    // visibleState，数据涨到 42 点后仍按 36 点窗口等分铺满整幅 → 10:06 的分时画满 09:30–15:00）。
    val userZoomedState = remember(identityKey, market, days) { mutableStateOf(visiblePoints != null) }
    val visible = if (userZoomedState.value) {
        visibleState.intValue.coerceIn(minVisible, total.coerceAtLeast(1))
    } else total
    val maxStart = (total - visible).coerceAtLeast(0)
    val start = if (userZoomedState.value) startState.intValue.coerceIn(0, maxStart) else 0
    // 十字光标「每跨过一个点」震动用：绘图区的左边界/宽度与上一次命中下标
    var iLastCrossIdx by remember(identityKey, market, days) { mutableIntStateOf(Int.MIN_VALUE) }
    var iPlotW by remember(identityKey, market, days) { mutableFloatStateOf(0f) }
    var iPlotLeft by remember(identityKey, market, days) { mutableFloatStateOf(0f) }
    // 每个点在「整幅横轴」上的真实位置（0..1）：日内按交易时段槽位、多日再按天均分。
    // 解析不出时刻（少数源只给纯数字）时为 null，退回按点等分，至少不会画错位置。
    // 量纲跟市场走：A 股/ETF/转债/期货是「手」，港美是「股」（判据见 `Common.kt` 的
    // `isShareUnit`，2026-11-23 用「额 ÷ 价」复核：AAPL 8069 万股 ≈ amount/price）。
    // 柱高用的是原始 volume，**不做 ÷100 换算** —— 换算会让同一张图的相对高度全错。
    val volUnit = volumeUnit
    val timeAxis = remember(pts, effDayStarts, effDays, sessions, minuteOf) {
        sessionFractions(pts, effDayStarts, effDays, sessions, minuteOf)
    }
    val pc = remember { floatArrayOf(0f) }
    // 十字光标：状态只有这一对，手势/预览/绘制都从这里读
    val crossOn = remember(identityKey, market, days) { mutableStateOf(false) }
    val crossX = remember(identityKey, market, days) { mutableFloatStateOf(0f) }
    val crossY = remember(identityKey, market, days) { mutableFloatStateOf(0f) }
    // 初值必须是 0：否则一进页面 alpha 就是 1，十字线和「09:30 昨收」tooltip 会凭空出现
    // （审计 P1：左轴气泡还被左边界切掉一半）。只有长按/拖动才 fadeIn 到 1。
    val crossFade = remember(identityKey, market, days) { Animatable(0f) }
    val scope = rememberCoroutineScope()

    // ── A-05（ns-b4）：交互态按身份键记住后，数据变化（2s 刷新、点数变多、点数缩短、换市场/换天数）
    // 不再自动重置状态，必须在这里统一钳制，否则越界的 visible/start 会被画成空图或越界索引。
    // 闭包读的是「最新」数据形状：用 rememberUpdatedState 包住 total / minVisible，pointerInput 只认身份键。
    val totalNow = rememberUpdatedState(total)
    val minVisibleNow = rememberUpdatedState(minVisible)
    // 身份切换（换票/换周期/换天数）：十字线淡出进度与命中缓存复位
    LaunchedEffect(identityKey, market, days) {
        crossFade.snapTo(0f)
        crossOn.value = false
        crossX.floatValue = 0f
        crossY.floatValue = 0f
        iLastCrossIdx = Int.MIN_VALUE
        pc[0] = 0f
    }
    // 数据缩短 / 窗口参数变化：visibleState、startState、userZoomed 统一按纯函数钳回合法区间
    // （未缩放 → 跟随全量；缩放过但 visible>=tot → 复位全量并清 userZoomed；否则钳区间）
    LaunchedEffect(identityKey, market, days, total) {
        val tot = totalNow.value.coerceAtLeast(1)
        val (nv, ns, nz) = intradayWindowOnData(
            tot, visibleState.intValue, startState.intValue, userZoomedState.value, minVisibleNow.value,
        )
        if (visibleState.intValue != nv) visibleState.intValue = nv
        if (startState.intValue != ns) startState.intValue = ns
        if (userZoomedState.value != nz) userZoomedState.value = nz
        iLastCrossIdx = Int.MIN_VALUE
    }

    val gestureModifier = Modifier.pointerInput(identityKey, market, days) {
        ChartStateKeyProbe.intradayPointerStarts.incrementAndGet()
        // 画布尺寸在回调里现读（identity 不变时旋转/分屏不会重启 pointerInput）
        val canvasScope = this
        val px = density
        // 十字光标按 index 判「跨过一个点」（像素判会在同一点上反复震）；
        // 写进 State 对象，组合期的 crossNormalizer 不会读到首次组合的 0
        iPlotLeft = axisWidthLeft * px
        iPlotW = (canvasScope.size.width - (axisWidthLeft + axisWidthRight) * px).coerceAtLeast(1f)
        chartGestures(
            onPan = { dx ->
                val tot = totalNow.value
                val vis = if (userZoomedState.value) {
                    visibleState.intValue.coerceIn(minVisibleNow.value, tot.coerceAtLeast(1)).coerceAtLeast(2)
                } else tot
                val maxSt = (tot - vis).coerceAtLeast(0)
                val cur = if (userZoomedState.value) startState.intValue.coerceIn(0, maxSt) else 0
                val canvasW = canvasScope.size.width.toFloat()
                val plotW = (canvasW - (axisWidthLeft + axisWidthRight) * px).coerceAtLeast(1f)
                val slot = plotW / (vis - 1)
                // 手指向右 = 看更早的点；累计小数位移，慢速拖动也不会被取整吃掉
                pc[0] += dx / slot
                val steps = pc[0].toInt()
                if (steps != 0) {
                    pc[0] -= steps
                    val next = (cur - steps).coerceIn(0, maxSt)
                    if (next != cur) {
                        startState.intValue = next
                        userZoomedState.value = true
                    }
                }
            },
            onZoom = { factor ->
                if (factor != 1f && factor.isFinite() && factor > 0f) {
                    val tot = totalNow.value.coerceAtLeast(1)
                    val vis = if (userZoomedState.value) visibleState.intValue.coerceIn(1, tot) else tot
                    val next = (vis / factor).roundToInt().coerceIn(minVisibleNow.value.coerceIn(1, tot), tot)
                    if (next >= tot) {
                        // 缩回全量：清 userZoomed 并复位（否则下一次数据变多仍按旧窗口画 → bug 复发）
                        visibleState.intValue = tot
                        startState.intValue = 0
                        userZoomedState.value = false
                    } else if (next != vis) {
                        // 左端锚定：分时缩放通常是想看某一段的细节，不跳位置
                        val oldMax = (tot - vis).coerceAtLeast(0)
                        val ratio = if (oldMax > 0) startState.intValue.coerceIn(0, oldMax).toFloat() / oldMax else 0f
                        visibleState.intValue = next
                        val newMax = (tot - next).coerceAtLeast(0)
                        startState.intValue = (ratio * newMax).roundToInt().coerceIn(0, newMax)
                        userZoomedState.value = true
                    }
                }
            },
            onDoubleTap = {
                val tot = totalNow.value.coerceAtLeast(1)
                visibleState.intValue = tot
                startState.intValue = 0
                userZoomedState.value = false
            },
            onCrosshair = { pos ->
                // 每跨过一个分时点给一次 TICK（index 判，不按像素判）。可见窗口从 state 现读：
                // 旧写法捕获组合期普通 Int（visible/start），pointerInput 不重启时会永远停在旧窗口。
                val tot = totalNow.value.coerceAtLeast(1)
                val vis = if (userZoomedState.value) {
                    visibleState.intValue.coerceIn(minVisibleNow.value.coerceIn(1, tot), tot)
                } else tot
                val maxS = (tot - vis).coerceAtLeast(0)
                val st = if (userZoomedState.value) startState.intValue.coerceIn(0, maxS) else 0
                val canvasW = canvasScope.size.width.toFloat()
                val plotLeft = axisWidthLeft * px
                val plotW = (canvasW - (axisWidthLeft + axisWidthRight) * px).coerceAtLeast(1f)
                iPlotLeft = plotLeft
                iPlotW = plotW
                if (pos != null && plotW > 0f && vis >= 2) {
                    val frac = ((pos.x - plotLeft) / plotW).coerceIn(0f, 1f)
                    val idx = (frac * (vis - 1)).roundToInt() + st
                    if (idx != iLastCrossIdx) {
                        iLastCrossIdx = idx
                        ChartStateKeyProbe.lastCrosshairIndex = idx
                        ChartStateKeyProbe.crosshairEvents.incrementAndGet()
                        com.ceres.ui.data.Haptics.tick()
                    }
                }
                if (pos == null) {
                    scope.launch {
                        delay(1200)
                        crossFade.animateTo(0f, tween(220))
                        if (crossFade.value == 0f) crossOn.value = false
                    }
                } else {
                    if (!crossOn.value) com.ceres.ui.data.Haptics.confirm()
                    crossOn.value = true
                    crossX.floatValue = pos.x
                    crossY.floatValue = pos.y
                    scope.launch { crossFade.snapTo(1f) }
                }
            },
        )
    }

    // 拖动/缩放时每帧都要重建「面积」与「均价」两条 Path，用池子复用，避免 120Hz 下每帧
    // 分配原生 Path 对象（GC 抖动会比绘制本身更明显）
    val pathPool = remember { PathPool(4) }
    Canvas(modifier.fillMaxSize().then(gestureModifier)) {
        backdrop?.let { drawRect(it) }
        val w = size.width
        val h = size.height
        // 基准价：一日 = 昨收、多日 = 调用方给的基准。**缺昨收时退回首个有效价**，
        // 不能整块画布直接 return —— 美股某些腿不给 prevClose，原来的结果是一张空白图
        // 只在左边缘留一行 12dp 的「暂无分时数据」，看起来像图坏了（1209 实拍 live-us-stock）。
        val basePrice = if (prevClose > 0.0) prevClose else pts.firstOrNull()?.price ?: 0.0
        if (total < 2 || basePrice <= 0.0 || w <= 0f || h <= 0f) {
            // 画不出来时必须把话**写在画布中间**：原来这行只画了 12dp 贴在左边缘，
            // 实拍 live-us-stock.png 是一整块空白（美股未开盘那条腿没有点），看起来像图坏了。
            val note = "暂无分时数据"
            val layout = texts.measure(note, texts.tinted(EmptyNoteStyle, axisColor))
            drawText(layout, topLeft = Offset((w - layout.size.width) / 2f, (h - layout.size.height) / 2f))
            return@Canvas
        }
        // 真·昨收在不在：只有它在的时候才画「昨收虚线」，兜底基准（首点）不该被当成昨收
        val hasPrev = prevClose > 0.0

        val leftG = if (showAxis) axisWidthLeft * density else 0f
        val rightG = if (showAxis) axisWidthRight * density else 0f
        val timeH = if (showAxis) 13f * density else 0f
        val volGap = if (showVolume) 7f * density else 0f
        val volH = if (showVolume) (h - timeH - volGap) * volumeRatio else 0f
        val mainH = h - timeH - volGap - volH
        val plotLeft = leftG
        val plotRight = w - rightG
        val plotW = plotRight - plotLeft

        // 只画窗口内的点：缩放拖动时不必重建整条线的 Path
        val win = pts.subList(start, (start + visible).coerceIn(0, total))
        val n = win.size
        if (n < 2) return@Canvas
        // ── 多日日分隔：用真实换天点（时刻回退），拿不到就一条都不画，绝不按天数等分臆造
        val dayMarks = dayStarts.filter { it in start until start + n }


        // ── 价格范围：以昨收为中心对称，5 条网格线（±max/2、±max、0）
        // 纵轴半幅 = 窗口内最大偏离，但封顶 22%（A 股单日最大涨跌幅 20%，留一点余量）：
        // 万一还有漏网的脏数据，宁可让它贴着上下沿画，也不让整张图的比例尺被一个点毁掉。
        // 均价是否可用：行情源对缺省点会填 0、负数甚至 -14 这种噪声值。
        // 只要它还 >0 就会被当成「均价 0.5 元」算进极值，纵轴立刻被撑到 ±22%（实测 rawDev 正好 = 昨收），
        // 均价线也变成一根从曲线扎到地板的竖线。合理均价必然落在昨收的 ±50% 内。
        fun avgOk(v: Double) = v.isFinite() && v > basePrice * 0.5 && v < basePrice * 1.5
        val rawDev = win.maxOf { max(abs(it.price - basePrice), if (avgOk(it.avg)) abs(it.avg - basePrice) else 0.0) }
        // ×1.06：极值点原来正好落在上下沿（实拍样张里 131.07 的第一根尖刺贴着画框顶边，
        // 网格线也压着线走）。留 6% 余量，尖刺才不会贴边，读数也不容易被框线切一半。
        val dev = (rawDev * 1.06).coerceIn(basePrice * 0.002, basePrice * 0.22)
        val half = dev / 2.0
        val hi = basePrice + dev
        val lo = basePrice - dev
        val span = (hi - lo).coerceAtLeast(1e-9)
        // 超出行情的点（脏数据/涨停封板外的异常值）钳到纵轴上下沿，不让路径画到图外面去
        fun yFor(p: Double) = (mainH * (1.0 - (p.coerceIn(lo, hi) - lo) / span)).toFloat()

        val stepX = plotW / (n - 1).toFloat()
        // ── x 落点：整日窗口按「真实时间」映射到一天的交易时段（09:30→0、11:30/13:00→0.5、15:00→1），
        // 而不是把已有几个点等分铺满整幅。开盘 09:32 只有 3 个点时就该是左下角一小段，
        // 否则「分时和横坐标对不上」：曲线占满全宽、量柱变成四根巨柱，轴上却写着 15:00（线上报障）。

        val timeMode = timeAxis != null && visible >= total
        // 一个「分钟槽」的宽度：一天 N 分钟 → N+1 个落点（含首末），多日再除以天数。
        // 这里**必须用当前市场的真实槽数**：写死 241 时港股的 331 个点仍按 241 槽算宽度，
        // 量柱会比实际间距宽 37% 互相压住（1209 实拍港股量柱连成一片、A 股却有缝）。
        fun xAt(i: Int) =
            if (timeMode) plotLeft + plotW * timeAxis!![(start + i).coerceIn(0, total - 1)]
            else plotLeft + stepX * i

        val y0 = yFor(basePrice)
        val last = win.last().price
        val mainColor = if (last >= basePrice) upColor else downColor

        // 五日：换天点的「窗口内下标」，用来断开均价线
        // 时间模式下换天线由 dayMarks（真实下标）给，不再从 xTicks 反推下标（那套是等分坐标）
        val dateBreaks = if (timeMode) emptyList() else xTicks.filter { isDateTick(it.second) }
            .map { (it.first * (total - 1)).roundToInt() - start }
        val dayBreaks: Set<Int> = ((if (visible >= total) dateBreaks else emptyList()) +
            dayMarks.map { it - start })
            .filter { it in 1 until n }
            .toSet()

        // ── 时间刻度：整天时用调用方给的刻度；放大后把刻度按窗口位置重映射
        // 多日又没有日期（数据源只给 "09:30"）时，时间是每天重复的，标注「09:30…15:00」会
        // 让 5 天看起来像 1 天，改成标第几天；有日期就优先用日期。
        // 没有日期就老老实实标交易时段（09:30…15:00），在图例里另注「多日」，
        // 不写「1日/2日」这种数据里根本没有的文案。
        val ticks = if (timeMode) {
            // 时间模式：单日用会话刻度（0/0.25/0.5/0.75/1 直接就是时刻位置）；
            // 多日按真实换天点落「MM-dd」：第 k 个换天点是第 k+1 天的开头，位置正好是 (k+1)/days，
            // 首日另在 0 处标一次（否则五天图看不见第一天，实拍确认过）。
            if (effDays <= 1) xTicks else buildList {
                dateLabel(pts.first().time).takeIf { it.isNotEmpty() }?.let { add(0f to it) }
                dayStarts.forEachIndexed { k, idx ->
                    val label = dateLabel(pts.getOrNull(idx)?.time.orEmpty())
                    if (label.isNotEmpty() && k + 1 < effDays) add((k + 1).toFloat() / effDays to label)
                }
            }.ifEmpty { xTicks }
        } else if (visible >= total) {
            // 等分坐标 + 一整套「09:30…15:00」= 轴在说谎：数据没有时刻（点的 time 解析不出来，
            // 比如 mock / 某些腿给空串）时，横轴根本不知道这几百个点覆盖了哪段时间，
            // 印一整天的刻度会让人以为「10:12 的图铺满了 09:30→15:00」（lead 2026-11-26 报的就是这个）。
            if (!hasAnyTime(pts)) emptyList() else
            if (xTicks.size > 6) xTicks.filterIndexed { i, _ -> i % (xTicks.size / 5).coerceAtLeast(1) == 0 }.take(5) else xTicks
        } else if (effDays <= 1) {
            // 单日窗口模式（2026-12-31）：刻度由窗口内真实点位的时刻生成，**不再把整日 xTicks 按序号
            // 贴到窗口上**（36 点窗口曾贴出 09:30…15:00 一整日，看起来像"整日曲线"）。
            val cnt = if (n >= 5) 5 else if (n >= 3) 3 else 2
            (0 until cnt).mapNotNull { k ->
                val f = if (cnt == 1) 0f else k.toFloat() / (cnt - 1)
                val idx = (start + (n - 1) * f).roundToInt().coerceIn(start, start + n - 1)
                val label = windowLabel(points.getOrNull(idx)?.time.orEmpty())
                if (label.isEmpty()) null else f to label
            }.distinctBy { it.second }
        } else {
            val maxIdx = (total - 1).toFloat().coerceAtLeast(1f)
            val mapped = xTicks.mapNotNull { (f, label) ->
                val idx = f * maxIdx
                if (idx < start - 0.5f || idx > start + n - 1 + 0.5f) null
                else (((idx - start) / (n - 1).toFloat())) to label
            }
            if (mapped.size >= 2) mapped else {
                // 缩放后几乎没有哪个整点刻度还落在窗口里，这时不能拿"离得最近的整天刻度"充数：
                // 1200 点缩到 30 点时三个位置会全部命中同一个 09:30，轴上出现三个 09:30（实拍见过）。
                // 正确做法是直接用窗口内真实点位的时刻标注，重复的去掉，标不出的位置宁可不标。
                listOf(0f, 0.5f, 1f)
                    .mapNotNull { f ->
                        val idx = (start + (n - 1) * f).roundToInt().coerceIn(start, start + n - 1)
                        val label = windowLabel(points.getOrNull(idx)?.time.orEmpty())
                        if (label.isEmpty()) null else f to label
                    }
                    .distinctBy { it.second }
            }
        }

        // 深浅两套网格色（浅色 grid 铺在白卡上等于隐形），十字光标点亮时整体退场
        val gridLight = chartGridLight(gridColor)
        val iCrossOn = previewCrosshairIndex != null || crossFade.value > 0.05f
        val iGridMajor = fadedGrid(chartGridMajor(gridColor, gridLight), gridLight, iCrossOn)

        // ── 网格底纹：极淡次级网格 + 交替行底纹，垫在价格线与面积之下
        drawGridBackdrop(axisColor, plotLeft, 0f, plotRight, mainH, light = gridLight, crossOn = iCrossOn)

        // ── 网格：横向 5 条（含昨收），纵向 = 时间刻度去掉首末
        val gridStroke = 1f * density
        for (k in -2..2) {
            val p = basePrice + k * half
            val y = yFor(p)
            drawLine(
                color = if (k == 0) iGridMajor.copy(alpha = 0.9f) else iGridMajor,
                start = Offset(plotLeft, y), end = Offset(plotRight, y),
                strokeWidth = gridStroke,
            )
        }
        val vTicks = ticks.map { it.first }.filter { it > 0.001f && it < 0.999f }
        vTicks.forEach { f ->
            val x = plotLeft + plotW * f
            drawLine(iGridMajor, Offset(x, 0f), Offset(x, mainH), strokeWidth = gridStroke)
        }

        dayMarks.forEach { idx ->
            val local = idx - start
            if (local in 0 until n) {
                val x = xAt(local)
                drawLine(
                    color = axisColor.copy(alpha = 0.22f),
                    // 贯穿到量副图底：只画在主图里时，量柱区的"换天"只能靠颜色突变去猜（五日实拍）。
                    start = Offset(x, 0f), end = Offset(x, mainH + volGap + volH),
                    strokeWidth = 1f * density,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f * density, 3f * density)),
                )
            }
        }

        // ── 昨收虚线（没有真昨收时一条都不画，别把「首笔价」冒充成昨收）
        if (hasPrev) {
            drawLine(
                color = axisColor.copy(alpha = 0.55f),
                start = Offset(plotLeft, y0), end = Offset(plotRight, y0),
                strokeWidth = 1f * density,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f * density, 4f * density)),
            )
        }

        // ── 价格线 + 面积（以昨收为界，上下分别用涨/跌色）
        val pricePts = win.mapIndexed { i, p -> Offset(xAt(i), yFor(p.price)) }
        val areaPath = pathPool.next().apply {
            moveTo(pricePts.first().x, y0)
            pricePts.forEach { lineTo(it.x, it.y) }
            lineTo(pricePts.last().x, y0)
            close()
        }
        clipRect(plotLeft, 0f, plotRight, y0) {
            drawPath(
                areaPath,
                brush = Brush.verticalGradient(
                    listOf(upColor.copy(alpha = 0.30f), upColor.copy(alpha = 0.04f)),
                    startY = 0f, endY = y0,
                ),
            )
        }
        clipRect(plotLeft, y0, plotRight, mainH) {
            drawPath(
                areaPath,
                brush = Brush.verticalGradient(
                    listOf(downColor.copy(alpha = 0.05f), downColor.copy(alpha = 0.30f)),
                    startY = y0, endY = mainH,
                ),
            )
        }
        clipRect(plotLeft, 0f, plotRight, mainH) {
            drawPath(
                buildPolylinePath(pricePts, close = false, baseline = mainH),
                color = mainColor,
                style = Stroke(width = 1.35f * density, cap = StrokeCap.Round),
            )
            // 均价线：五日的均价是「当天累计」，跨天必须断开，否则会出现一条斜穿两天、
            // 根本不存在的连接线（同花顺五日也是每天重新起一条）
            val avgPath = pathPool.next()
            var started = false
            win.forEachIndexed { i, p ->
                // avg 缺失/不可信时断线，而不是画一根扎到底的竖线
                if (!avgOk(p.avg)) {
                    started = false
                    return@forEachIndexed
                }
                val o = Offset(xAt(i), yFor(p.avg))
                if (i == 0 || i !in dayBreaks) {
                    if (started) avgPath.lineTo(o.x, o.y) else { avgPath.moveTo(o.x, o.y); started = true }
                } else {
                    avgPath.moveTo(o.x, o.y)
                    started = true
                }
            }
            drawPath(
                avgPath,
                color = avgColor.copy(alpha = 0.85f),
                style = Stroke(width = 0.9f * density),
            )
        }

        // ── 成交量副图
        if (showVolume && volH > 0f) {
            val volTop = mainH + volGap
            val volBottom = volTop + volH
            val maxVol = (win.maxOfOrNull { it.volume } ?: 0.0).coerceAtLeast(1.0)
            drawGridBackdrop(axisColor, plotLeft, volTop, plotRight, volBottom, hDiv = 2, light = gridLight, crossOn = iCrossOn)
            drawLine(iGridMajor, Offset(plotLeft, volTop), Offset(plotRight, volTop), strokeWidth = gridStroke)
            drawLine(
                iGridMajor,
                Offset(plotLeft, volTop + volH / 2f), Offset(plotRight, volTop + volH / 2f),
                strokeWidth = gridStroke,
            )
            vTicks.forEach { f ->
                val x = plotLeft + plotW * f
                drawLine(iGridMajor, Offset(x, volTop), Offset(x, volBottom), strokeWidth = gridStroke)
            }
            // 时间模式下柱宽按「一分钟槽」算，开盘头几分钟不会变成四根巨柱
            val barW = intradayBarWidthPx(plotW, sessionTotal(sessions), effDays, n, timeMode)
            clipRect(plotLeft, volTop, plotRight, volBottom) {
                win.forEachIndexed { i, p ->
                    val vh = volH * (p.volume / maxVol).toFloat()
                    if (vh <= 0f) return@forEachIndexed
                    val c = when {
                        i == 0 -> mainColor
                        p.price >= win[i - 1].price -> upColor
                        else -> downColor
                    }
                    // 浅色卡底下 0.62 的量柱几乎和白底糊在一起，浅色单独提到 0.92；深色维持原样。
                    drawRect(
                        color = c.copy(alpha = if (gridLight) 0.92f else 0.62f),
                        topLeft = Offset(xAt(i) - barW / 2f, volBottom - vh),
                        size = Size(barW, vh),
                    )
                }
            }
            if (showAxis) {
                drawLabelLeft(
                    texts, formatVolume(maxVol, volumeUnitOf(volUnit)), axisColor,
                    plotRight + 3f * density, clampLabelY(volTop + 5f * density, 11f * density, volTop, volBottom),
                )
            }
        }

        // ── 十字光标：竖时间线 + 横价格线 + 左轴价格气泡 + 顶部时间读数
        run {
            val alpha = if (previewCrosshairIndex != null) 1f else crossFade.value

            // 当成「光标停在第 0 个点」，画出左轴气泡和 09:30 的 tooltip。
            if (alpha > 0.01f && (crossOn.value || previewCrosshairIndex != null)) {
                val idx = previewCrosshairIndex?.coerceIn(0, n - 1)
                    ?: if (timeMode) {
                        // 时间模式下不能拿等分 stepX 反解下标，直接找最近的点
                        (0 until n).minByOrNull { abs(xAt(it) - crossX.floatValue) } ?: 0
                    } else ((crossX.floatValue - plotLeft) / stepX).roundToInt().coerceIn(0, n - 1)
                val cx = xAt(idx)
                val cy = if (previewCrosshairIndex != null) yFor(win[idx].price)
                else crossY.floatValue.coerceIn(0f, mainH)
                val dash = PathEffect.dashPathEffect(floatArrayOf(3f * density, 3f * density))
                // 竖线贯穿价量两区（同花顺长按时也是通到底）
                drawLine(
                    color = axisColor.copy(alpha = 0.6f * alpha),
                    start = Offset(cx, 0f), end = Offset(cx, mainH + volGap + volH),
                    strokeWidth = 1f * density, pathEffect = dash,
                )
                drawLine(
                    color = axisColor.copy(alpha = 0.6f * alpha),
                    start = Offset(plotLeft, cy), end = Offset(plotRight, cy),
                    strokeWidth = 1f * density, pathEffect = dash,
                )
                // 交点圆点（与 K 线一致）
                drawCircle(
                    color = axisColor.copy(alpha = 0.95f * alpha),
                    radius = 2.6f * density,
                    center = Offset(cx, cy),
                )
                val price = lo + (1.0 - cy / mainH) * span
                val text = formatPriceTick(price, priceDigits)
                val tl = texts.measure(text, IntradayTickStyle)
                val bw = tl.size.width + 6f * density
                val bh = 11f * density
                val ty = (cy - bh / 2f).coerceIn(0f, mainH - bh)
                drawRoundRect(
                    color = axisColor.copy(alpha = 0.9f * alpha),
                    topLeft = Offset(plotLeft - bw - 1f * density, ty),
                    size = Size(bw, bh),
                    cornerRadius = CornerRadius(2f * density),
                )
                drawText(
                    tl,
                    topLeft = Offset(plotLeft - bw + 2f * density, ty + (bh - tl.size.height) / 2f),
                    color = pillInk(axisColor),
                )
                // 顶部读数：时间 + 价 + 相对昨收的涨跌幅
                val p = win[idx].price
                val pct = if (basePrice > 0.0) (p - basePrice) / basePrice * 100 else 0.0
                val line = "${win[idx].time}  ${formatPriceTick(p, priceDigits)}  ${
                    pctText(pct)}"
                val info = texts.measure(line, IntradayTickStyle)
                val iw = info.size.width + 10f * density
                val ih = info.size.height + 7f * density
                // 光标顶到上沿时不要横跨左轴：那一行正好和最高档刻度（如 1479.13）同排，
                // 白底会把它糊掉。这种时候整条读数往绘图区里缩 8dp，让刻度露出来。
                val infoX = if (cy < 24f * density) plotLeft + 8f * density else 0f
                drawRoundRect(
                    color = axisColor.copy(alpha = 0.85f * alpha),
                    topLeft = Offset(infoX, 0f),
                    size = Size(min(iw, plotW - (infoX - plotLeft)), ih),
                    cornerRadius = CornerRadius(2f * density),
                )
                drawText(
                    info,
                    topLeft = Offset(infoX + 5f * density, 3.5f * density),
                    color = pillInk(axisColor),
                )
            }
        }

        // ── 被剔除的点数（C-3，2026-11-27）
        // 0 价占位点、MAD 离群点以前是**静默**丢掉的：图上少了一根针，看的人只会以为显示坏了。
        // 这里在图内左上角写清剔了几个（有才写，没有就一个字不占）。
        if (droppedCount > 0) {
            drawLabelLeft(
                texts, "已剔除 $droppedCount 点", axisColor.copy(alpha = 0.75f),
                plotLeft + 4f * density, 11f * density,
            )
        }

        // ── 坐标轴
        if (showAxis) {
            intradayPriceTicks(basePrice, dev, priceDigits).forEach { t ->
                val cy = clampLabelY(yFor(t.price), 11f * density, 0f, mainH)
                drawLabelRight(texts, t.priceText, axisColor, plotLeft - 4f * density, cy)
                drawLabelLeft(texts, t.pctText, axisColor, plotRight + 3f * density, cy)
            }

            // 时间轴：首标签左对齐、末标签右对齐，中间居中
            val axisY = h - timeH / 2f
            // 一个刻度都没有 = 这条序列没有时刻（等分坐标下横轴代表"第几个点"）。

            // （lead 2026-11-26 明确不要这句）。真正的修法是让调用方别丢 time —— 见 BondScreen.
            // 同一帧里只记一次日志，方便排查是哪条腿没给时刻。
            if (ticks.isEmpty() && pts.isNotEmpty() && !loggedNoTime.get()) {
                loggedNoTime.set(true)
                com.ceres.data.perf.RuntimeLog.i(
                    "chart", "分时序列 ${pts.size} 点全无时刻标签，横轴按点等分、不画时间刻度",
                )
            }
            ticks.forEach { (f, label) ->
                val x = plotLeft + plotW * f
                when {
                    f <= 0.001f -> drawLabelLeft(texts, label, axisColor, plotLeft, axisY)
                    f >= 0.999f -> drawLabelRight(texts, label, axisColor, plotRight, axisY)
                    else -> {
                        val lw = labelWidth(texts, label)
                        drawLabelLeft(texts, label, axisColor, x - lw / 2f, axisY)
                    }
                }
            }
        }
    }
}

/**
 * 分时纵轴的一条刻度：**价格与百分比来自同一次计算**，所以左右两轴永远对得齐
 * （曾经左右各算一份，四舍五入后 ±0.00% 与昨收价差半档，看图的人以为轴线画歪了）。
 *
 * [yFrac] = 0 在顶沿、1 在底沿（与 Canvas 的 y 同向），钳到 0..1 之间。
 * 抽成纯函数是为了能在探针里断言（`IntradayAxisProbe` 第 9 节），画布里的 for 循环没法测。
 */
internal data class IntradayPriceTick(
    val price: Double,
    val priceText: String,
    val pctText: String,
    val yFrac: Float,
)

/** 以昨收为中心、上下各 [dev] 的五档刻度（-dev, -dev/2, 0, +dev/2, +dev）。 */
internal fun intradayPriceTicks(basePrice: Double, dev: Double, digits: Int): List<IntradayPriceTick> {
    if (!(basePrice > 0.0) || !(dev > 0.0)) return emptyList()
    val half = dev / 2.0
    val lo = basePrice - dev
    val span = (2.0 * dev).coerceAtLeast(1e-9)
    return (-2..2).map { k ->
        val p = basePrice + k * half

        val pct = pctChange(p, basePrice, PctBasis.PREV_CLOSE)
        IntradayPriceTick(
            price = p,
            priceText = formatPriceTick(p, digits),
            pctText = when {
                pct == null -> "—"                       // 没有昨收就印—，别印 0.00%
                abs(pct) < 0.005 -> "0.00%"
                else -> pctText(pct)
            },
            yFrac = (1.0 - (p - lo) / span).toFloat().coerceIn(0f, 1f),
        )
    }
}

/**
 * 量柱宽度：时间模式下按「一分钟槽」×0.72，等分模式按点距 ×0.72（至少 1px）。
 *
 * 为什么不写在画布里：柱宽和「末柱离右框还有多远」是最容易算错的一处
 * （曾经写死 241 槽，港股 331 点柱宽宽 37%、五根柱连成一片），必须能被探针直接断言。
 */
internal fun intradayBarWidthPx(
    plotW: Float,
    slotCount: Int,
    days: Int,
    pointCount: Int,
    timeMode: Boolean,
): Float {
    val slotW = plotW / ((slotCount + 1).toFloat() * days.coerceAtLeast(1)).coerceAtLeast(1f)
    val stepX = plotW / (pointCount - 1).coerceAtLeast(1).toFloat()
    return max(1f, (if (timeMode) slotW else stepX) * 0.72f)
}

/**
 * 夜盘与多日互斥的唯一判据（C-7，2026-11-27）。
 *
 * 夜盘是单日里跨午夜的连续段（21:00→02:30，330 槽），多日是"每天从 09:30 重来"的重复时段表；
 * 两者叠在一张横轴上没有共同坐标系（凌晨的点会被摊进别的日子）。同时要求时**夜盘让位**：
 * 单日夜盘至少轴是对的，多日夜盘两边都不对。
 */
internal fun effectiveNightMode(nightWant: Boolean, days: Int): Boolean = nightWant && days <= 1

/** 分时缩放窗口内没有正好落在刻度上的时间时，取离该位置最近的那个标签。 */
private fun tickLabelNear(ticks: List<Pair<Float, String>>, f: Float): String {
    if (ticks.isEmpty()) return ""
    val clamped = f.coerceIn(0f, 1f)
    return ticks.minByOrNull { abs(it.first - clamped) }?.second ?: ""
}

/** 缩放窗口内的轴标签：带日期的补上 MM-dd，只有时刻的取 HH:mm；解析不出就返回空串。 */
/**
 * 窗口状态机（纯函数，供 `IntradayWindowGrowProbe` 钉住）：
 * - 未缩放（`userZoomed=false`）→ 跟随全量 `(newTotal, 0, false)`；
 * - 缩放过但 `visible >= newTotal` → 复位全量并清 `userZoomed`（否则数据变多后仍按旧窗口画）；
 * - 否则保持窗口，visible 钳到 `[minVisible, newTotal]`、start 钳到 `[0, newTotal-visible]`。
 */
internal fun intradayWindowOnData(
    newTotal: Int, visible: Int, start: Int, userZoomed: Boolean, minVisible: Int,
): Triple<Int, Int, Boolean> {
    val tot = newTotal.coerceAtLeast(1)
    if (!userZoomed || visible >= tot) return Triple(tot, 0, false)
    val minV = minVisible.coerceIn(1, tot)
    val vis = visible.coerceIn(minV, tot)
    if (vis >= tot) return Triple(tot, 0, false)
    return Triple(vis, start.coerceIn(0, (tot - vis).coerceAtLeast(0)), true)
}

private fun windowLabel(raw: String): String {
    val s = raw.trim()
    if (s.isEmpty()) return ""
    val d = dateLabel(s)
    return if (d.isEmpty()) s.takeLast(5) else "$d ${s.takeLast(5)}"
}

/** 分时价格刻度：一律两位小数（A 股价最小单位 0.01，少一位就是数据失真）。 */
internal fun formatPriceTick(v: Double, digits: Int = 2): String = fixed(v, digits.coerceIn(0, 4))


internal fun hasAnyTime(points: List<ChartPoint>): Boolean =
    points.any { minutesOfDay(it.time) != null }

/** 从 "2026-11-20 09:30" / "11-20 09:30" 里取 "11-20"；没有日期信息返回空串。 */
/** 从 "09:31" / "2026-11-20 09:31" / "11-20 09:31" 里抠出当天分钟数；抠不出返回 null。 */
internal fun minutesOfDay(raw: String): Int? {
    val s = raw.trim()
    val i = s.lastIndexOf(':')
    // 不同腿给的时刻格式不一样：`09:31`、`093100`、`0931`（同花顺 TRENDS 是 HHmm）。
    // **不在这里猜调用方**，而是让这个唯一的解析函数都认，别处一律走它。
    // 单数字小时（`9:31`）也算"有冒号"，不能因为冒号位置靠前就掉到数字分支去
    // （`i < 2` 以前会把它当 `0931` 解析，数字串只剩 "931" → null；探针里专门钉了这一条）。
    if (i < 0) {
        val digits = s.takeLast(6).filter { it.isDigit() }
        if (digits.length == 4 || digits.length == 6) {
            val h = digits.substring(0, 2).toIntOrNull() ?: return null
            val m = digits.substring(2, 4).toIntOrNull() ?: return null
            if (h !in 0..23 || m !in 0..59) return null
            return h * 60 + m
        }
        return null
    }
    // 带秒的写法（"09:31:00"、"2026-11-26T09:31:00"）以前会取到**最后一个**冒号，
    // 于是把秒当成分钟解析成 h=31 → 整条序列一个时刻都解析不出 → 横轴退回等分并且
    // 没有时间刻度（转债样张的第二种可能格式）。这里改成只看「最后一段空格之后」的
    // 时:分:... 并只取前两段；日期里的 "-" 不含冒号，所以先切空格是安全的。
    val tail = s.substringAfterLast(' ')
    val segs = tail.split(':')
    val h = segs.getOrNull(0)?.takeLast(2)?.toIntOrNull() ?: return null
    val m = segs.getOrNull(1)?.take(2)?.toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return h * 60 + m
}

/**
 * 找出「换天」的位置：时刻比上一点更小（15:00 → 09:31）就是新的一天开始。
 * 只有当每个点都能解析出时刻时才判定，否则返回空（数据没时间信息，就不要画日分隔线）。
 */
internal fun dayStartIndexes(times: List<String>): List<Int> {
    if (times.size < 3) return emptyList()
    val mins = times.map { minutesOfDay(it) ?: return emptyList() }
    val out = ArrayList<Int>()
    for (i in 1 until mins.size) if (mins[i] < mins[i - 1]) out.add(i)
    return out
}

internal fun dateLabel(raw: String): String {
    val s = raw.trim()
    if (s.length < 10 || !s.contains('-')) return ""
    // "2026-11-20 ..."：年在前，取月份那一段
    if (s.length >= 10 && s[4] == '-' && s[7] == '-') return s.substring(5, 10)
    return s.take(5)
}

/** 这个刻度文案是不是「月-日」（五日图用它判断哪些刻度是换天线）。 */
internal fun isDateTick(label: String): Boolean {
    val s = label.trim()
    if (s.length != 5 || s[2] != '-') return false
    return s[0].isDigit() && s[1].isDigit() && s[3].isDigit() && s[4].isDigit()
}

/**
 * 五日/多日分时的 x 刻度：只在「日期」换天处下笔。
 * 只认「日期 时间」格式（"11-20 09:30" / "2026-11-20 09:30"）；纯时间标签（"09:31"）说明没有日期信息，
 * 直接退回单日刻度 —— 否则每个点都会被当成换天点，画面上就是几百条网格线糊成一片。
 */
fun multiDayTicks(labels: List<String>): List<Pair<Float, String>> {
    if (labels.size < 2) return DefaultIntradayTicks
    val days = labels.map { raw -> dateLabel(raw) }
    if (days.any { it.isEmpty() }) return DefaultIntradayTicks
    val marks = ArrayList<Pair<Float, String>>()
    var last = ""
    days.forEachIndexed { i, d ->
        if (d != last) {
            marks.add(i / (labels.size - 1).toFloat() to d)
            last = d
        }
    }
    if (marks.size < 2) return DefaultIntradayTicks
    if (marks.size <= 6) return marks
    // 五日以外（或多段返回）就等距抽 5 个，首末保留
    val k = (marks.size - 1) / 4.0
    return (0..4).map { i -> marks[(i * k).toInt().coerceIn(0, marks.lastIndex)] }
}


@JvmName("sessionFractionsOfPoints")
internal fun sessionFractions(
    points: List<ChartPoint>,
    dayStarts: List<Int>,
    days: Int,
    sessions: List<IntRange> = CnSessions,
    minuteOf: (Int) -> Int = { it },
): FloatArray? = sessionFractions(points.map { it.time }, dayStarts, days, sessions, minuteOf)

/**
 * 时刻 → 该时刻在当日交易时段里累计了多少分钟（午休/盘前的时间不计）。
 * 落在两段之间（午休、盘前盘后）时返回上一段的末尾与下一段起点都相同的那个累计值，
 * 所以 12:00 和 13:00 在港股上都是 150 —— 恰好也就是「12:00/13:00」这种合写刻度该在的位置。
 */
internal fun sessionSlot(minute: Int, sessions: List<IntRange>): Int {
    var acc = 0
    for (s in sessions) {
        if (minute in s) return acc + (minute - s.first)
        // 先判「落在本段之前的空档」再累加：顺序反了的话，午休时刻（港股 12:00、期货 10:15）
        // 会被算进**下一段**的累计，刻度被推到收盘位置（实拍：港股的「12:00/13:00」标签贴到了 16:00 旁边）。
        if (minute < s.first) return acc
        acc += s.last - s.first + 1
    }
    return acc
}

/** 一日的有效分钟数（各时段之和），做分母用。 */
internal fun sessionTotal(sessions: List<IntRange>): Int =
    sessions.sumOf { it.last - it.first + 1 }


    // 期货夜盘（跨零点合成一条连续分钟区间）：从 MarketProfile.nightSessions 派生，不再写死 21:00–02:30。
    internal val FutNightSession: IntRange = run {
        val ns = MarketClock.profile(MarketClock.ClockMarket.FUT).nightSessions
        when {
            ns.size >= 2 -> ns.first().first until (24 * 60 + ns.last().last + 1)
            ns.size == 1 -> ns.first()
            else -> 21 * 60 until (24 * 60 + 2 * 60 + 30)
        }
    }

/** 夜盘的虚拟分钟：凌晨 00:00–05:59 抬到 24:00 之后（60 → 1500），其余原样。 */
internal fun nightMinute(minute: Int): Int = if (minute < 6 * 60) minute + 24 * 60 else minute

/** 夜盘一天的槽位数（21:00–02:30 = 330 分钟），做刻度分母用。 */
internal val FutNightSlots: Int = sessionTotal(listOf(FutNightSession))

/**
 * 这条序列是不是夜盘：只看**第一个**能解析的时刻 —— ≥20:00 或 <06:00 即夜盘。
 *
 * 不用日期字段（`ChartPoint.time` 只有 `HH:mm`），也不用"是否跨午夜"（21:00 的第一个点没有前一点可比）。
 */
internal fun isNightSeries(times: List<String>): Boolean {
    for (t in times) {
        val m = minutesOfDay(t) ?: continue
        return m >= 20 * 60 || m < 6 * 60
    }
    return false
}

/** 同上，直接吃时间标签 —— 自选/榜单的曲线来自 `data` 包的 ChartPoint，类型不同。 */
internal fun sessionFractions(
    times: List<String>,
    dayStarts: List<Int>,
    days: Int,
    sessions: List<IntRange> = CnSessions,
    /**
     * 时刻 → 槽位分钟的变换。夜盘要传 [nightMinute]（把凌晨抬到 24:00 之后），
     * 否则 00:30 会被算成"开盘前"挤到 x=0。
     */
    minuteOf: (Int) -> Int = { it },
): FloatArray? {
    val n = times.size
    if (n < 2 || days < 1) return null
    val total = sessionTotal(sessions)
    if (total <= 0) return null
    val mins = IntArray(n)
    for (i in 0 until n) mins[i] = minuteOf(minutesOfDay(times[i]) ?: return null)
    val starts = dayStarts.toHashSet()
    val out = FloatArray(n)
    var day = 0
    for (i in 0 until n) {
        if (i > 0 && i in starts) day++
        val slot = sessionSlot(mins[i], sessions).toFloat()
        out[i] = ((day.coerceAtMost(days - 1) + slot / total) / days).coerceIn(0f, 1f)
    }
    return out
}

/**
 * 截掉**收盘时刻之后**的尾部点。
 *
 * 只在尾部连续越界时才裁（盘后数据一定在末尾）；任一点解析不出时刻就整段不裁，宁可多画也不误删。
 * 至少保留 2 个点，避免把整条曲线裁空。
 */
internal fun trimAfterSession(
    points: List<ChartPoint>,
    sessions: List<IntRange>,
    /** 同 [sessionFractions]：夜盘传 [nightMinute]，否则 02:30 之后的点不会被裁掉。 */
    minuteOf: (Int) -> Int = { it },
): List<ChartPoint> {
    if (points.size < 3 || sessions.isEmpty()) return points
    val closeMin = sessions.last().last
    val mins = points.map { minutesOfDay(it.time)?.let(minuteOf) }
    if (mins.any { it == null }) return points
    var end = points.size
    while (end > 2 && mins[end - 1]!! > closeMin) end--
    return if (end == points.size) points else points.subList(0, end)
}
