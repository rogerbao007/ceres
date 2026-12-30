package com.ceres.ui.chart

import com.ceres.data.units.PctBasis
import com.ceres.data.units.pctChange
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.Bar
import com.ceres.ui.component.formatVolume
import com.ceres.ui.indicator.Boll
import com.ceres.ui.indicator.MaPack
import com.ceres.ui.indicator.SRLevel
import com.ceres.ui.indicator.SrKind
import com.ceres.ui.indicator.IndicatorPack
import com.ceres.ui.indicator.SubIndicator
import com.ceres.ui.indicator.SubPane
import com.ceres.ui.indicator.TdPoint
import com.ceres.ui.indicator.VolPack
import com.ceres.ui.indicator.buildFrom
import com.ceres.ui.indicator.fmtValue
import com.ceres.ui.indicator.indicatorPack
import com.ceres.ui.indicator.indicatorPackAsync
import com.ceres.ui.indicator.tdSequential
import com.ceres.ui.theme.LocalOsScale
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 主图叠加方式。字符串与 DisplayPrefs.mainOverlay 一致。 */
enum class OverlayMode(val label: String) {
    MA("MA"), BOLL("BOLL"), NONE("无");

    companion object {
        fun of(name: String?): OverlayMode =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: MA
    }
}

/**
 * 蜡烛画法。设置页「蜡烛样式」三档（SOLID / HOLLOW / LINE）对应这里，
 * 引号里的字符串与 DisplayPrefs.candleStyle 存的枚举名严格一致。
 */
enum class CandleStyle {
    /** 实心：涨跌都填满，A 股最常用的画法。 */
    SOLID,

    /** 空心：涨的只描边（收盘价看得清是空心），跌的仍然填实 —— 同花顺/通达信都是这样区分方向。 */
    HOLLOW,

    /** 收盘折线：不画蜡烛，只画收盘价连线（看趋势更干净，与 TradingView 的 line 一致）。 */
    LINE,
    ;

    companion object {
        fun of(name: String?): CandleStyle =
            entries.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) } ?: SOLID
    }
}


val MainPaneHeight: Dp = 168.dp
val VolPaneHeight: Dp = 54.dp
val SubPaneHeight: Dp = 68.dp
private val DateAxisHeight: Dp = 13.dp
private const val GUTTER_DP = 42f

/** 双指缩放下限：少于 20 根就看不清影线了。 */
private const val MIN_VISIBLE_BARS = 20

/** 双击复位、以及首次进入时的默认可见根数。 */
private const val DEFAULT_VISIBLE_BARS = 60


private const val TD_MIN_VISIBLE_COUNT = 5

/**
 * K 线图：主图（蜡烛 + MA/BOLL 叠加 + 神奇九转）+ 成交量常驻层 + 副图（8 种）+ 共享时间轴。
 *
 * 三段 Canvas 的 plotW 用同一个 gutter 计算，竖网格按同样的分数下笔，所以上下严格对齐；
 * 暖机期序列是 null，折线在那里断开而不是掉到 0；价格/指标数值在 Canvas 上方的图例行里
 * （9.5sp tabular），不压图。
 *
 * 缩放的性能做法：指标序列（MA/BOLL/九转/副图）只在 `remember(bars)` 里算一次；
 * 手势只改 [visible] / [offset] 两个整数，每帧对可见窗口取 subList 视图再画，
 * 所以拖动时不会重建全量 Path（240 根 × 8 条线的旧实现会掉帧）。
 *
 * 预览参数（App.kt 的 previewState 用）：[visibleBars] 初始可见根数、[panFraction] 初始平移
 * （0 = 最右/最新，1 = 最左/最旧）。
 */

private val KLineCrossStyle = TextStyle(fontSize = 9.sp, color = Color.White, fontFeatureSettings = "tnum")

/** 图例文字样式：同上。 */
private val KLineLegendStyle = TextStyle(fontSize = LegendFontSize, lineHeight = 12.sp)

/**
 * 能不能把缓存里的指标包顶一帧（C-9，2026-11-27）。
 *
 * 三条同时成立才许复用：**同一身份**（secid + klt + 首根日期）、同一批 bars、根数一致。
 * 只判根数时，切票后（A 股日线两只票都是 240 根）异步算失败/被取消，上一只票的 MA/BOLL/副图
 * 就会一直留在这只票上——蜡烛是新的、指标是别人的，比空白更坏。
 *
 * 抽成纯函数是为了让探针能钉住它：画布里的 if 没法在 JVM 上断言。
 */
internal fun packReusable(cachedIdentity: String?, identity: String, cachedRows: Int, barCount: Int): Boolean =
    cachedIdentity == identity && cachedRows == barCount

@Composable
fun KLineChart(
    bars: List<Bar>,

    identityKey: String,
    overlay: OverlayMode,
    sub: SubIndicator,
    upColor: Color,
    downColor: Color,
    gridColor: Color,
    axisColor: Color,
    toneColors: List<Color>,
    modifier: Modifier = Modifier,
    ma60Color: Color? = null,

    backdrop: Color? = null,
    showTd: Boolean = false,
    visibleBars: Int? = null,
    panFraction: Float = 0f,
    hasMore: Boolean = false,
    loadingMore: Boolean = false,
    onRequestMore: (() -> Unit)? = null,
    onWindow: ((start: Int, end: Int) -> Unit)? = null,
    hintBgColor: Color? = null,
    /** K 线周期（101 日/102 周/103 月/60/30 分钟），只用来决定横轴标签的格式。 */
    klt: Int = 101,
    /** 成交量量纲：A 股「手」、港美「股」（同一根柱子的读数差 100 倍）。 */
    volumeUnit: String = "手",
    /**
     * 票的身份，只用于**指标包复用判据**（C-9，2026-11-27）。
     *
     * 旧判据只有「根数相等」，而同一市场同一周期的根数通常都正好一样（240/120…），
     * 于是切票时 `indicatorPackAsync` 失败/被取消，上一只票的 MA/BOLL/副图就会一直画在新票上：
     * 蜡烛是新的、指标是别人的，比空白更坏。判据改为 `secid + klt + 首根日期`。
     */
    secid: String = "",
    /** 一根都画不出时的文案（C-2）：页面按 `problems["BARS"]` 造句后传进来，画布不再写死一句。 */
    emptyText: String = "暂无K线数据",
    /** 支撑/阻力位（空表示不叠加）。 */
    srLevels: List<SRLevel> = emptyList(),
    /**
     * 离屏预览用：直接指定十字光标落在可见窗口的第几根（null = 不显示）。
     * 离屏渲染跑不了长按手势，只能靠这个参数把十字线画出来自查。
     */
    previewCrosshairIndex: Int? = null,
    /**
     * 各层高度：全屏页要把主图撑高，日内页用 null 走默认值（同花顺全屏也是主图吃掉剩余高度）。
     * null 时按 `基准 dp × LocalOsScale` 算 —— 结构尺寸跟 DPI 走，字号不动（字号归 fontScale，
     * 两套机制不许打架）。xxhdpi 上 OsMetrics.scale = 1.00，与像素基线完全一致。
     */
    mainPaneHeight: Dp? = null,
    volPaneHeight: Dp? = null,
    subPaneHeight: Dp? = null,
    /** 图例字号放大倍数：全屏时 9.5sp 显得太小，放大到 11sp 左右。 */
    legendScale: Float = 1f,
    /** 网格浓度（设置页 chartGridAlpha：0 = 关闭 / 0.10 = 淡 / 0.20 = 标准）。 */
    gridAlpha: Float = 0.10f,
    /** 蜡烛画法（设置页 candleStyle）。 */
    candleStyle: CandleStyle = CandleStyle.SOLID,
    /** 十字光标总开关（设置页 crosshair）：关掉时长按不再出十字线。 */
    crosshairEnabled: Boolean = true,
    /**
     * 画线（只有全屏页传非空）。锚点存「序号 + 价格」，所以缩放平移不用重算，
     * 绘制与命中判定共用同一套 `xOf/yOf`（见 `Drawings`）。
     */
    drawings: List<Drawing> = emptyList(),
    /** 当前选中的图形 id（选中后全屏页显示删除按钮）。 */
    selectedDrawingId: Long? = null,
    /** 当前激活的画线工具；null = 不在画线（点击用于选中已有图形）。 */
    drawTool: DrawKind? = null,
    /** 落点回调：已换算成「K 线序号 + 价格」，并已按 [Drawings.snapPrice] 吸附。 */
    onDrawPoint: ((DrawPoint) -> Unit)? = null,
    /** 点击/长按命中了已有图形（未命中传 null）。 */
    onPickDrawing: ((Drawing?) -> Unit)? = null,
) {
    // DPI 自适应：屏幕密度只影响「结构尺寸」（主图/量柱/副图/日期轴的 dp），不会碰字号。
    ChartLegendProbe.recompositions.incrementAndGet()
    val osScale = LocalOsScale.current
    val mainH = mainPaneHeight ?: (MainPaneHeight * osScale)
    val volH = volPaneHeight ?: (VolPaneHeight * osScale)
    val subH = subPaneHeight ?: (SubPaneHeight * osScale)
    val axisH = DateAxisHeight * osScale

    // 刻度/图例文字每帧都要 measure 一次；默认缓存只有 8 条，一屏十来种数字就冲掉了。
    // 提到 64 条后，同一批标签（价格刻度、MA 值、量值）在缩放拖动时几乎全命中，不再走排版。
    val tm = rememberTextMeasurer(cacheSize = 64)
    // A-09：绘制期文本布局缓存（见 ChartStyle.kt ChartTextCache）；随 tm 生命周期持有。
    val texts = remember(tm) { ChartTextCache(tm) }
    // 折线 Path 池：拖动时每帧重建 6~12 条折线，复用 Path 让每帧分配归零（见 PathPool 注释）
    val pathPool = remember { PathPool(16) }
    // ── 指标包：MA/BOLL/MACD/KDJ/RSI/DMI/ATR/CCI/WR/OBV/VOL 一次算完，搬到 os-compute
    //
    // 原来这里是 5 个 `remember(bars){ … }`，串行压在组合线程上（250 根实测 173µs，µs 口径见

    // 都要 `sub.build(bars)` 重算一遍。现在改成「一包算全 + 异步接」：
    //   · 首帧 / K 线根数变化：同步算一份兜底 —— 宁可多花这 9ms，也不能让主图 MA/BOLL 掉成空白，
    //     更不能让副图 `pane.lines` 为空（下面 subList(start,end) 直接会崩）；
    //   · 同一只票换数据（根数不变）：先沿用上一份 pack 画着，等 os-compute 算完再无声替换。
    //     这是唯一会短暂显示旧线的情况，属于 Lead 允许的「切票瞬间旧图」，不会闪白。
    // 副图原来用 `sub.build(bars)`，它内部会再算一遍 macd/kdj/rsis/volPack/dmi/wr/cci/obv —— 现在
    // 一律走 `sub.buildFrom(pack)`，同一批指标只算一次（这是本轮的重点，不许"算两遍但看起来对"）。
    val packSlot = remember { arrayOfNulls<IndicatorPack>(1) }
    val packBars = remember { arrayOfNulls<List<Bar>>(1) }
    val packKey = remember { arrayOfNulls<String>(1) }
    val packTick = remember { mutableIntStateOf(0) }
    packTick.intValue // 订阅：算好一次就重组一次（这份 pack 在普通数组里，不是 snapshot state）
    val packForSameBars = if (packBars[0] === bars) packSlot[0] else null
    val packStale = packSlot[0]
    // 复用旧包必须同时满足三条（C-9）：同一身份、同一批 bars、根数一致。
    // 只判根数时，切票后（同市场同周期根数往往正好相等）上一只票的指标会一直留着。
    val packIdentity = remember(secid, klt, bars) {
        "$secid|$klt|${bars.firstOrNull()?.date ?: ""}|${bars.size}"
    }
    val staleUsable = packStale != null &&
        packReusable(packKey[0], packIdentity, packStale.ma.ma5.size, bars.size)
    // 绘图里 `series.subList(start, end)` 的 end 来自新 bars —— 根数不齐会直接越界崩
    val renderPack: IndicatorPack = packForSameBars
        ?: packStale?.takeIf { packReusable(packKey[0], packIdentity, it.ma.ma5.size, bars.size) }
        ?: indicatorPack(bars, parallel = true)
    val packSeeded = packForSameBars != null || !staleUsable
    LaunchedEffect(bars, packIdentity) {
        if (packSeeded) {
            // 这份 renderPack 就是按这批 bars 同步算出来的，记账即可（不能再算一遍）
            packSlot[0] = renderPack
            packBars[0] = bars
            packKey[0] = packIdentity
            packTick.intValue += 1
            return@LaunchedEffect
        }
        // 异步算失败/被取消时必须回退同步（C-9）：否则 packSlot 永远停在**上一只票**，
        // 而 `LaunchedEffect` 已经跑完，重试机会也没有——画面上是"指标线跟着别人的价格走"。
        val fresh = try {
            indicatorPackAsync(bars)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            com.ceres.data.perf.RuntimeLog.i(
                "chart",
                "WARN 指标异步计算失败（${e::class.simpleName}: ${e.message}），回退同步 indicatorPack($packIdentity)",
            )
            indicatorPack(bars, parallel = true)
        }
        packSlot[0] = fresh
        packBars[0] = bars
        packKey[0] = packIdentity
        packTick.intValue += 1
    }
    val pack = renderPack
    val maPack: MaPack = pack.ma
    val bollPack: Boll = pack.boll
    val pane: SubPane = remember(sub, pack) { sub.buildFrom(pack) }
    val vol: VolPack = pack.vol
    // 神奇九转还没并进 IndicatorPack（一个 O(n) 的 4 根回看计数，不是递推缓存），本轮保持同步：
    // 实测 250 根 0.02ms、500 根 0.03ms、2000 根 0.09ms（见 PipelineBench【3c】），压根不值得搬运。
    val tdPoints: List<TdPoint> = remember(bars) { tdSequential(bars) }
    // 浅色主题下线色必须压深（原色在浅底只有 1.6~1.8:1，等于没画）；深色主题原样。
    val gridLightNow = chartGridLight(gridColor)
    // A-07：tones / ma60Ink 原来每次重组都重新 `ifEmpty` + `.map` + 建 list（4 个 Color 混墨），
    // 而它们的输入只有下面这几个键。toneColors 由调用方 remember 后同实例（引用相等即命中）；
    // gridLightNow / axisColor 是色值，变了才重算。空表兜底用 axisColor，所以也必须算进键。
    val tones = remember(toneColors, gridLightNow, axisColor) {
        ChartLegendProbe.tonesBuilds.incrementAndGet()
        toneColors.ifEmpty { listOf(axisColor, axisColor, axisColor) }.map { chartLineInk(it, gridLightNow) }
    }
    val ma60Ink = remember(ma60Color, gridLightNow) {
        ChartLegendProbe.ma60InkBuilds.incrementAndGet()
        ma60Color?.let { chartLineInk(it, gridLightNow) }
    }

    // ── 可见窗口：手势只动这两个整数
    val barCount = bars.size
    // 拖动的未取整余量放在普通数组里：它每帧都变，用 snapshot state 会白触发重组
    val panCarry = remember(identityKey, secid, klt) { floatArrayOf(0f) }
    val minVisible = min(MIN_VISIBLE_BARS, barCount).coerceAtLeast(1)
    // 用 State 对象而不是 by 委托的局部变量：手势里读的必须是「此刻」的值。
    // pointerInput(bars) 只在 bars 换了时才重启，闭包里捕获的普通 Int 会一直停在首次组合的值，
    // 结果就是第一次缩放/拖动之后位置卡住不动。
    // A-05：交互态按身份键记住（不再 remember(bars)）——2s 轮询换一份同身份 bars 不重置窗口
    val visibleState = remember(identityKey, secid, klt) {
        ChartStateKeyProbe.klineStateCreates.incrementAndGet()
        mutableIntStateOf((visibleBars ?: DEFAULT_VISIBLE_BARS).coerceIn(minVisible, barCount.coerceAtLeast(1)))
    }
    val offsetState = remember(identityKey, secid, klt) {
        val maxOff = (barCount - visibleState.intValue).coerceAtLeast(0)
        mutableIntStateOf((maxOff * panFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, maxOff))
    }
    // 回调和布尔量同理：加载态一变，手势里要立刻看到
    val hasMoreNow = rememberUpdatedState(hasMore)
    val loadingNow = rememberUpdatedState(loadingMore)
    val requestMoreNow = rememberUpdatedState(onRequestMore)
    val visible = visibleState.intValue.coerceIn(minVisible, barCount.coerceAtLeast(1))
    val maxOffset = (barCount - visible).coerceAtLeast(0)
    val off = offsetState.intValue.coerceIn(0, maxOffset)
    val end = barCount - off
    val start = (end - visible).coerceAtLeast(0)
    val lastIdx = (end - 1).coerceAtLeast(0)
    val lastBar = bars.getOrNull(lastIdx)

    val volIsSub = sub == SubIndicator.VOL
    // 设置页 ›「大数字单位」= FULL 时副图图例也不许缩万/亿（B6）。在这里读偏好而不是在
    // `fmtValue` 里读：`indicator/Indicators.kt` 是纯函数库（无 Compose 依赖，探针直接跑），
    // 而这里是 Composable 体、偏好一变就会重组，正好是它该生效的位置（B7 的同一套思路）。
    val numberFull = DisplayPrefs.numberUnit == "FULL"

    // 把可见窗口回传给页面：上方 OHLC 行要跟着窗口末根走（同花顺的读数行也是跟着光标窗口）
    if (onWindow != null) {
        LaunchedEffect(start, end) { onWindow(start, end) }
    }

    // A-07：三段图例原来每次重组都新建 3 个 ArrayList、对每个值重跑 numOrDash / fmtValue / formatVolume
    // 并重新拼字符串——而同一根 K 线（同一 pack、同一可见窗口末根 lastIdx、同一 overlay/sub/颜色）下
    // 这些字符串一个字符都不会变。改后各自 remember，键 = 能改变「文案或颜色」的全部输入：
    //   主图：overlay、lastIdx（窗口平移/缩放/翻页/新 bar 才变）、tones（色）、ma60Ink、axisColor、
    //         upColor/downColor（九转用）、maPack/bollPack（同 pack 同实例 → 引用相等零开销；
    //         换 pack 才逐元素比）、showTd、tdPoints（九转序列）。
    // 注意键只放「读到的」：不是包一层 remember(pack) 了事（pack 是 data class，替换后等内容比大 list）。
    // ── 图例 1：主图叠加数值（取可见窗口最后一根）
    val mainLegend = remember(
        overlay, lastIdx, tones, ma60Ink, axisColor, upColor, downColor,
        maPack, bollPack, showTd, tdPoints,
    ) {
        ChartLegendProbe.mainLegendBuilds.incrementAndGet()
        val out = ArrayList<Pair<String, Color>>()
        when (overlay) {
            OverlayMode.MA -> {
                val items = listOf("MA5" to maPack.ma5, "MA10" to maPack.ma10, "MA20" to maPack.ma20, "MA60" to maPack.ma60)
                val colors = listOf(tones[0], tones[1], tones[2], ma60Ink ?: tones[2])
                items.forEachIndexed { i, (name, series) ->
                    out.add("$name ${numOrDash(series.getOrNull(lastIdx))}" to colors[i])
                }
            }
            OverlayMode.BOLL -> {
                out.add("BOLL(20,2)" to axisColor)
                out.add("上 ${numOrDash(bollPack.upper.getOrNull(lastIdx))}" to tones[0])
                out.add("中 ${numOrDash(bollPack.mid.getOrNull(lastIdx))}" to tones[1])
                out.add("下 ${numOrDash(bollPack.lower.getOrNull(lastIdx))}" to tones[0])
            }
            OverlayMode.NONE -> out.add("主图无叠加" to axisColor)
        }
        if (showTd) {
            val hit = tdPoints.lastOrNull { it.index <= lastIdx }
            if (hit != null && hit.count >= 9) out.add(if (hit.up) "九转 上升9" to downColor else "九转 下降9" to upColor)
        }
        out
    }

    // ── 图例 2：副图数值（键：pane、lastIdx、色、lastBar（histByCandle 的涨跌）、numberFull）
    val subLegend = remember(pane, lastIdx, tones, axisColor, upColor, downColor, lastBar, numberFull) {
        ChartLegendProbe.subLegendBuilds.incrementAndGet()
        val out = ArrayList<Pair<String, Color>>()
        if (pane.lines.none { it.name == pane.title }) out.add(pane.title to axisColor)
        pane.lines.forEach { line ->
            val v = line.values.getOrNull(lastIdx)
            val color = when {
                line.histByCandle -> if (lastBar != null && lastBar.close >= lastBar.open) upColor else downColor
                line.hist -> when {
                    v == null -> axisColor
                    v >= 0 -> upColor
                    else -> downColor
                }
                else -> tones[line.tone % tones.size]
            }
            // 取可见窗口末根的值：lastText() 是整个序列的最后一根，缩放平移后会和画面里的线对不上
            out.add("${line.name} ${fmtValue(v, numberFull)}" to color)
        }
        out
    }

    // ── 图例 3：成交量（常驻层，涨跌色 + MA5/MA10）
    // 键：vol（同 pack 同实例）、lastIdx、volumeUnit、lastVolColor（涨跌色）、tones。
    val volUnitEnum = volumeUnitOf(volumeUnit)
    val lastVolColor = when {
        lastBar == null -> axisColor
        lastBar.close >= lastBar.open -> upColor
        else -> downColor
    }
    val volLegend = remember(vol, lastIdx, volUnitEnum, lastVolColor, tones) {
        ChartLegendProbe.volLegendBuilds.incrementAndGet()
        listOf(
            "VOL ${vol.vol.getOrNull(lastIdx)?.let { formatVolume(it, volUnitEnum) }?.ifEmpty { "--" } ?: "--"}" to lastVolColor,
            "MA5 ${vol.ma5.getOrNull(lastIdx)?.let { formatVolume(it, volUnitEnum) } ?: "--"}" to tones[0],
            "MA10 ${vol.ma10.getOrNull(lastIdx)?.let { formatVolume(it, volUnitEnum) } ?: "--"}" to tones[1],
        )
    }

    // 主图当前的纵轴范围（nLo, nHi, plotH），由 drawMainPane 每帧写入：
    // 落点换算必须与绘制用**同一套**映射，否则手指点 1480 会画到 1483 上。
    val mainAxis = remember(identityKey, secid, klt) { floatArrayOf(0f, 1f, 1f) }

    // ── 十字光标：只有这一对 state，手势/预览/绘制都从这里读，避免三条路径各写一遍
    val crossOn = remember(identityKey, secid, klt) { mutableStateOf(false) }
    val crossX = remember(identityKey, secid, klt) { mutableFloatStateOf(0f) }
    val crossY = remember(identityKey, secid, klt) { mutableFloatStateOf(0f) }
    // 抬手后 1.2s 淡出：先关 on 让 alpha 落下去，再清位置
    // 初值 0：一进页面不该有十字光标（审计 P1）。预览想看就用 previewCrosshairIndex 钉住。
    val crossFade = remember(identityKey, secid, klt) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    // ── A-05（ns-b4）：pointerInput 只认身份键 → 闭包必须读「最新」数据形状与窗口状态。
    // 可见窗口对象本身按身份键 remember（实例稳定），可以直接读 `.intValue`；
    // 而 bars / barCount / minVisible 随数据变（翻页追加、刷新缩短、切回来根数不同），用 rememberUpdatedState。
    val barsNow = rememberUpdatedState(bars)
    val barCountNow = rememberUpdatedState(barCount)
    val minVisibleNow = rememberUpdatedState(minVisible)
    // A-07：十字淡出透明度原先在**组合期**读 `crossFade.value` → 抬手后 1.2s 的淡出动画每帧都把
    // 整段 KLineChart 重组一遍（三段图例重算 + 三个 Canvas draw 失效）。现在只在各自的 Canvas
    // 绘制 lambda 里读（DrawScope 读快照状态只失效 draw，不触发重组）：下面三处
    // `crossAlpha = if (previewCrosshairIndex != null) 1f else crossFade.value`。
    val legendPx = with(LocalDensity.current) { 14.dp.toPx() }
    // 手势的 pos.y 是**整个 Column** 的坐标（图例行在画布之上），而价格映射用的是画布高度 plotH。
    // 不扣掉图例高度，长按/点选算出来的价格会整体偏低一个图例行（14dp ≈ 42px@3x）。
    // 十字光标早就扣了（crossY = pos.y - legendPx），画线路径当时漏了 —— 两条路必须共用这一个函数。
    fun paneY(raw: Float): Float = raw - legendPx

    // 十字光标总开关（设置页 crosshair）。关掉时给 chartGestures 传 null，
    // 长按就不再点亮十字线；用 rememberUpdatedState 是因为 pointerInput(bars) 的闭包
    // 只在 bars 变化时重建，直接捕获布尔会一直卡在首次组合的值。
    // 十字光标每跨过一根 K 线给一次 TICK（按 index 判，不按像素判）：
    // 像素判会在同一根柱子里因为手指微动反复震，档位会变成噪音。
    var lastCrossIdx by remember(identityKey, secid, klt) { mutableIntStateOf(Int.MIN_VALUE) }
    var plotWPx by remember(identityKey, secid, klt) { mutableFloatStateOf(0f) }
    // 身份切换：十字线淡出进度、命中缓存、拖动余量复位
    LaunchedEffect(identityKey, secid, klt) {
        crossFade.snapTo(0f)
        crossOn.value = false
        crossX.floatValue = 0f
        crossY.floatValue = 0f
        lastCrossIdx = Int.MIN_VALUE
        panCarry[0] = 0f
    }
    // 数据缩短 / 窗口参数变化：visibleState、offsetState、lastCrossIdx 统一钳回合法区间
    LaunchedEffect(identityKey, secid, klt, barCount, minVisible) {
        val bc = barCountNow.value.coerceAtLeast(1)
        val minVis = minVisibleNow.value.coerceIn(1, bc)
        val vis = visibleState.intValue.coerceIn(minVis, bc)
        if (visibleState.intValue != vis) visibleState.intValue = vis
        val maxOff = (bc - vis).coerceAtLeast(0)
        if (offsetState.intValue !in 0..maxOff) offsetState.intValue = offsetState.intValue.coerceIn(0, maxOff)
        lastCrossIdx = Int.MIN_VALUE
    }
    val crossHandler: ((Offset?) -> Unit)? = if (!crosshairEnabled) null else { pos ->
        if (pos == null) {
            // 抬手：不立刻消失，1.2s 后淡出（同花顺是抬手就留着，这里给个明确的收尾）
            scope.launch {
                crossFade.animateTo(1f, tween(1))
                delay(1200)
                crossFade.animateTo(0f, tween(220))
                if (crossFade.value == 0f) crossOn.value = false
            }
        } else {
            // 从"没有十字"变成"有十字"＝进入一种状态，用 CONFIRM（长按起手的手感）
            if (!crossOn.value) com.ceres.ui.data.Haptics.confirm()
            crossOn.value = true
            crossX.floatValue = pos.x
            crossY.floatValue = pos.y - legendPx
            // 从 state 现读当前窗口（组合期的 visible/start 会被长按协程启动时捕获而过期：
            // 拖动/缩短数据后窗口已变，读过期的 start 会把下标算到 216 这种越界值）
            val bcNow = barCountNow.value.coerceAtLeast(1)
            val vis = visibleState.intValue.coerceIn(minVisibleNow.value.coerceIn(1, bcNow), bcNow).coerceAtLeast(1)
            val maxOffNow = (bcNow - vis).coerceAtLeast(0)
            val offNow = offsetState.intValue.coerceIn(0, maxOffNow)
            val startNow = (bcNow - offNow - vis).coerceAtLeast(0)
            if (plotWPx > 0f) {
                val idx = (pos.x / (plotWPx / vis)).toInt().coerceIn(0, vis - 1) + startNow
                if (idx != lastCrossIdx) {
                    lastCrossIdx = idx
                    ChartStateKeyProbe.lastCrosshairIndex = idx
                    ChartStateKeyProbe.crosshairEvents.incrementAndGet()
                    com.ceres.ui.data.Haptics.tick()
                }
            }
            scope.launch { crossFade.snapTo(1f) }
        }
    }
    val crossHandlerNow = rememberUpdatedState(crossHandler)

    // 画线状态的"最新值"包装：`pointerInput(bars)` 的闭包只在 bars 变化时重建，

    // 「选了工具再点图表毫无反应」（选中态在 UI 上亮着，手势侧还以为没选工具）。
    // 十字光标早年就是因为同一个坑才加了 `rememberUpdatedState`，画线这条路当时漏了。
    val drawToolNow = rememberUpdatedState(drawTool)
    val drawPointNow = rememberUpdatedState(onDrawPoint)
    val pickDrawingNow = rememberUpdatedState(onPickDrawing)
    val drawingsNow = rememberUpdatedState(drawings)

    val gestureModifier = Modifier

        // 但必须在 key 里——chartGestures 的 onCrosshair/onLongPressAt 是否非空是拿它们算的，
        // 放进闭包会让「设置里开关十字光标/选工具」在协程不重启时永远不生效。
        .pointerInput(identityKey, secid, klt, crosshairEnabled, drawTool) {
            ChartStateKeyProbe.klinePointerStarts.incrementAndGet()
            // 画布尺寸与绘图区宽度在回调里现读（identity 不变时旋转/分屏不会重启 pointerInput）
            val canvasScope = this
            val px = density
            val plotWidth = { (canvasScope.size.width - GUTTER_DP * px).coerceAtLeast(1f) }
            // 十字光标要按 index 判"跨过一根"，这里把绘图区宽度留给组合期（State 对象，不会读到旧值）
            plotWPx = plotWidth()
            // 从「此刻」的窗口状态算 start/end（旧写法捕获组合期普通 Int start / barCount，pointerInput 不重启后会停在旧值）
            fun window(): Triple<Int, Int, Int> {
                val bc = barCountNow.value.coerceAtLeast(1)
                val vis = visibleState.intValue.coerceIn(minVisibleNow.value.coerceIn(1, bc), bc)
                val maxOff = (bc - vis).coerceAtLeast(0)
                val offN = offsetState.intValue.coerceIn(0, maxOff)
                val startN = (bc - offN - vis).coerceAtLeast(0)
                return Triple(bc, vis, startN)
            }
            chartGestures(
                onPan = { dx ->
                    val bc = barCountNow.value.coerceAtLeast(1)
                    val vis = visibleState.intValue.coerceIn(minVisibleNow.value.coerceIn(1, bc), bc)
                    val maxOff = (bc - vis).coerceAtLeast(0)
                    val cur = offsetState.intValue.coerceIn(0, maxOff)
                    val plotW = plotWidth()
                    val slot = plotW / vis
                    // 手指向右 = 看更早的数据。累计小数位移，避免慢速拖动被 roundToInt 吃掉
                    panCarry[0] += dx / slot
                    val steps = panCarry[0].toInt()
                    if (steps != 0) {
                        panCarry[0] -= steps
                        val next = (cur + steps).coerceIn(0, maxOff)
                        if (next != cur) offsetState.intValue = next
                        // 已经贴到最左还想往左 → 请求更早的历史
                        if (steps > 0 && cur >= maxOff && hasMoreNow.value && !loadingNow.value) {
                            requestMoreNow.value?.invoke()
                        }
                    }
                },
                onZoom = { factor ->
                    if (factor != 1f && factor.isFinite() && factor > 0f) {
                        val bc = barCountNow.value.coerceAtLeast(1)
                        val vis = visibleState.intValue.coerceIn(1, bc)
                        val next = (vis / factor).roundToInt()
                            .coerceIn(minVisibleNow.value.coerceIn(1, bc), bc)
                        if (next != vis) {
                            // 以右端为锚：放大时保留最新那几根，读图习惯是这样的
                            val oldMax = (bc - vis).coerceAtLeast(0)
                            val ratio = if (oldMax > 0) offsetState.intValue.coerceIn(0, oldMax).toFloat() / oldMax else 0f
                            visibleState.intValue = next
                            val newMax = (bc - next).coerceAtLeast(0)
                            offsetState.intValue = (ratio * newMax).roundToInt().coerceIn(0, newMax)
                        }
                    }
                },
                onDoubleTap = {
                    val bc = barCountNow.value.coerceAtLeast(1)
                    visibleState.intValue = DEFAULT_VISIBLE_BARS.coerceIn(minVisibleNow.value.coerceIn(1, bc), bc)
                    offsetState.intValue = 0
                },
                // 现读最新 crossHandler（组合期新建的 lambda 里带着此刻的 legendPx 等）：
                // 直接传 .value 会在协程启动时把那一版 lambda 捕获死，后续重组更新不到
                onCrosshair = if (crosshairEnabled) { pos -> crossHandlerNow.value?.invoke(pos) } else null,
                // 画线优先于十字光标：水平线/文字靠长按落点，趋势线靠两次轻点。
                // 两者都只在全屏页传非空；小图恒 null，行为与改动前逐像素一致。
                onLongPressAt = if (drawToolNow.value == DrawKind.HLINE && drawPointNow.value != null) { pos ->
                    val (bc, _, startN) = window()
                    val plotW = plotWidth()
                    plotWPx = plotW
                    val idx = Drawings.indexAt(pos.x, plotW, visibleState.intValue, startN, bc)
                    drawPointNow.value!!(DrawPoint(
                        index = idx,
                        price = Drawings.snapPrice(
                            barsNow.value,
                            idx,
                            Drawings.priceAt(paneY(pos.y), mainAxis[0].toDouble(), mainAxis[1].toDouble(), mainAxis[2]),
                        ),
                    ))
                } else null,
                onTapAt = if (drawPointNow.value != null || pickDrawingNow.value != null) { pos ->
                    val (bc, vis, startN) = window()
                    val plotW = plotWidth()
                    plotWPx = plotW
                    val idx = Drawings.indexAt(pos.x, plotW, visibleState.intValue, startN, bc)
                    val price = Drawings.priceAt(paneY(pos.y), mainAxis[0].toDouble(), mainAxis[1].toDouble(), mainAxis[2])
                    // 水平线也接受轻点：长按需要按住 400ms 以上，多数人点一下没反应就以为坏了
                    // （真机反馈"画图功能无法交互"的第一嫌疑）。长按仍然可用，两条路都到同一个落点。
                    when (drawToolNow.value) {
                        DrawKind.HLINE, DrawKind.TREND, DrawKind.TEXT -> drawPointNow.value?.invoke(
                            DrawPoint(idx, Drawings.snapPrice(barsNow.value, idx, price)),
                        )
                        // 没在画线：轻点是"选中/取消选中"，命中判定交给页面（它持有图形列表）
                        else -> {
                            val slot = if (plotW > 0f) plotW / vis else 1f
                            val hit = Drawings.hitTest(
                                drawingsNow.value,
                                pos.x, pos.y,
                                xOf = { i -> (i - startN) * slot + slot / 2f },
                                yOf = { p -> Drawings.yAt(p, mainAxis[0].toDouble(), mainAxis[1].toDouble(), mainAxis[2]) },
                                slop = 18f * density,
                            )
                            pickDrawingNow.value?.invoke(hit)
                        }
                    }
                } else null,
            )
        }

    Column(modifier.fillMaxWidth().then(gestureModifier)) {
        LegendLine(mainLegend, Modifier.fillMaxWidth().height(14.dp * legendScale), scale = legendScale, light = chartGridLight(gridColor))
        Canvas(Modifier.fillMaxWidth().height(mainH)) {
            backdrop?.let { drawRect(it) }
            drawMainPane(
                texts, bars, start, end, overlay, maPack, bollPack, tdPoints, showTd,
                upColor, downColor, gridColor, axisColor, tones, ma60Ink,
                showMoreHint = hasMore && off >= maxOffset, loadingMore = loadingMore,
                hintBgColor = hintBgColor, srLevels = srLevels,
                crossX = if (crossOn.value || previewCrosshairIndex != null) crossX.floatValue else null,
                crossY = if (crossOn.value) crossY.floatValue else null,
                crossAlpha = if (previewCrosshairIndex != null) 1f else crossFade.value,
                crossIdxOverride = previewCrosshairIndex,
                pool = pathPool,
                candleStyle = candleStyle,
                gridAlpha = gridAlpha,
                drawings = drawings,
                selectedDrawingId = selectedDrawingId,
                axisOut = mainAxis,
                emptyText = emptyText,
            )
        }
        LegendLine(volLegend, Modifier.fillMaxWidth().height(14.dp * legendScale), scale = legendScale, light = chartGridLight(gridColor))
        Canvas(Modifier.fillMaxWidth().height(if (volIsSub) subH else volH)) {
            backdrop?.let { drawRect(it) }
            drawVolPane(
                texts, bars, start, end, vol, upColor, downColor, gridColor, axisColor, tones,
                crossX = if (crossOn.value || previewCrosshairIndex != null) crossX.floatValue else null,
                crossAlpha = if (previewCrosshairIndex != null) 1f else crossFade.value,
                crossIdxOverride = previewCrosshairIndex,
                pool = pathPool,
                gridAlpha = gridAlpha,
                volumeUnit = volumeUnit,
            )
        }
        if (volIsSub) {
            // 副图选了 VOL，就把副图这一层让给放大的成交量，避免同一份量柱画两遍
            Canvas(Modifier.fillMaxWidth().height(axisH)) {
                backdrop?.let { drawRect(it) }
                drawDateAxis(texts, bars, start, end, axisColor, klt)
            }
        } else {
            LegendLine(subLegend, Modifier.fillMaxWidth().height(14.dp * legendScale), scale = legendScale, light = chartGridLight(gridColor))
            Canvas(Modifier.fillMaxWidth().height(subH + axisH)) {
                backdrop?.let { drawRect(it) }
                drawSubPane(
                    texts, bars, start, end, pane, upColor, downColor, gridColor, axisColor, tones,
                    subH.toPx(), klt,
                    crossX = if (crossOn.value || previewCrosshairIndex != null) crossX.floatValue else null,
                    crossAlpha = if (previewCrosshairIndex != null) 1f else crossFade.value,
                    crossIdxOverride = previewCrosshairIndex,
                    volumeUnit = volumeUnit,
                    pool = pathPool,
                    gridAlpha = gridAlpha,
                )
            }
        }
    }
}

@Composable
private fun LegendLine(
    items: List<Pair<String, Color>>,
    modifier: Modifier,
    scale: Float = 1f,
    /** 浅色主题下把图例文字混墨压暗（线仍是原色），否则 9.5sp 橙/青小字在浅卡底上读不清。 */
    light: Boolean = false,
) {
    val text = remember(items, light) {
        val inkItems = if (light) items.map { (s, c) -> s to chartTextInk(c, true) } else items
        buildAnnotatedString {
            inkItems.forEachIndexed { i, (s, c) ->
                if (i > 0) append("  ")
                withStyle(
                    SpanStyle(
                        color = c,
                        fontSize = LegendFontSize * scale,
                        fontWeight = FontWeight.Normal,
                        fontFeatureSettings = "tnum",
                        letterSpacing = 0.sp,
                    ),
                ) { append(s) }
            }
        }
    }
    Text(
        text = text,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
        // 显式给 lineHeight：否则继承 bodyMedium 的 20sp 行高，被 14dp 高的槽位从下面切掉半个字
        style = KLineLegendStyle,
        modifier = modifier,
    )
}

private fun numOrDash(v: Double?): String = v?.let { fixed(it, 2) } ?: "--"

private fun DrawScope.plotWidth(): Pair<Float, Float> {
    val gutter = GUTTER_DP * density
    return gutter to (size.width - gutter)
}

// ─────────────────────────────────────────────────────────────────── 主图

private fun DrawScope.drawMainPane(
    texts: ChartTextCache,
    bars: List<Bar>,
    start: Int,
    end: Int,
    overlay: OverlayMode,
    maPack: MaPack,
    bollPack: Boll,
    tdPoints: List<TdPoint>,
    showTd: Boolean,
    upColor: Color,
    downColor: Color,
    gridColor: Color,
    axisColor: Color,
    tones: List<Color>,
    ma60Color: Color?,
    showMoreHint: Boolean = false,
    loadingMore: Boolean = false,
    hintBgColor: Color? = null,
    srLevels: List<SRLevel> = emptyList(),
    crossX: Float? = null,
    crossY: Float? = null,
    crossAlpha: Float = 1f,
    crossIdxOverride: Int? = null,
    pool: PathPool? = null,
    candleStyle: CandleStyle = CandleStyle.SOLID,
    gridAlpha: Float = 0.10f,
    /** 画线（全屏页才有）。 */
    drawings: List<Drawing> = emptyList(),
    selectedDrawingId: Long? = null,
    /** 回写纵轴范围（lo, hi, plotH），供手势把像素换算成价格（出参，普通数组不触发重组）。 */
    axisOut: FloatArray? = null,

    emptyText: String = "暂无K线数据",
) {
    val win = bars.subList(start.coerceIn(0, bars.size), end.coerceIn(0, bars.size))
    if (win.size < 2) {
        drawLabelLeft(texts, emptyText, axisColor, 12f * density, size.height / 2f)
        return
    }
    val (gutter, plotW) = plotWidth()
    val plotH = size.height
    val d = density

    var hi = win.maxOf { it.high }
    var lo = win.minOf { it.low }
    when (overlay) {
        OverlayMode.MA -> {
            listOf(maPack.ma5, maPack.ma10, maPack.ma20, maPack.ma60).forEach { s ->
                s.subList(start, end).forEach { v -> if (v != null) { hi = max(hi, v); lo = min(lo, v) } }
            }
        }
        OverlayMode.BOLL -> {
            listOf(bollPack.upper, bollPack.lower).forEach { s ->
                s.subList(start, end).forEach { v -> if (v != null) { hi = max(hi, v); lo = min(lo, v) } }
            }
        }
        OverlayMode.NONE -> Unit
    }
    val (nLo, nHi, step) = niceRange(lo, hi, 4)
    val span = (nHi - nLo).coerceAtLeast(1e-9)
    // 出参：手势落点要把像素换算成价格，必须用这里这一套 (nLo, nHi, plotH)
    axisOut?.let {
        it[0] = nLo.toFloat()
        it[1] = nHi.toFloat()
        it[2] = plotH
    }
    fun yFor(p: Double) = (plotH * (1.0 - (p - nLo) / span)).toFloat()

    val n = win.size
    val slot = plotW / n
    fun cxAt(i: Int) = slot * i + slot / 2f

    // 深浅两套网格色：浅色主题的 grid 值（#ECEFF3）铺在白卡上等于隐形，必须换中性灰蓝。
    // 十字光标点亮时再整体退场，免得虚线跟网格糊在一起。
    val gridLight = chartGridLight(gridColor)
    val crossOn = crossIdxOverride != null || (crossX != null && crossAlpha > 0.05f)
    // 网格浓度（设置页 chartGridAlpha）：0.10 是设计基准，0 = 全关，0.20 = 加倍。
    // 主网格与次级网格、斑马纹一起缩放，只调主网格会让「密的那层」反过来比主网格显眼。
    val gridScale = (gridAlpha / 0.10f).coerceIn(0f, 3f)
    val gridOn = gridAlpha > 0.02f
    val gridBase = chartGridMajor(gridColor, gridLight)
    val gridMajor = if (!gridOn) {
        Color.Transparent
    } else {

        fadedGrid(gridBase.copy(alpha = gridBase.alpha * gridScale), gridLight, crossOn)
    }

    // 网格底纹（极淡次级网格 + 交替行底纹），垫在蜡烛与线之下。
    // 根数太少时关掉斑马纹：那时每条带子有几十像素宽，会变成大色块。
    if (gridOn) {
        drawGridBackdrop(
            axisColor, 0f, 0f, plotW, plotH,
            zebra = n >= 30, light = gridLight, crossOn = crossOn,
            subAlpha = 0.16f * gridScale, zebraAlpha = 0.045f * gridScale,
        )
    }

    // 横网格 + 右侧价格刻度（与最新价标签冲突的那条让位）
    val last = win.last()
    val lastColor = if (last.close >= last.open) upColor else downColor
    val yLast = yFor(last.close)
    // 支撑阻力价签也要占位：刻度文字撞上它就被盖住（画面上见过 1400 被「1408.61」压掉一半）
    // 十字光标激活时 S/R 价签本来就整列让位不画了，这里也就不能再为它预留刻度位，
    // 否则「1500」这种主刻度会被一条看不见的价签吃掉（实拍见过 1600/1550/1450 之间少两档）。
    val crossActive = crossIdxOverride != null || (crossX != null && crossAlpha > 0.05f)

    val srYs = if (crossActive) emptyList() else srLevels.filter { it.price in nLo..nHi }.map { yFor(it.price) }
    var v = nLo
    while (v <= nHi + step * 0.001) {
        val y = yFor(v)
        drawLine(gridMajor, Offset(0f, y), Offset(plotW, y), strokeWidth = 1f * d)
        val awayFromTag = abs(y - yLast) > 7f * d && srYs.none { abs(y - it) < 8f * d }
        if (awayFromTag) drawLabelRight(texts, formatTick(v, step), axisColor, size.width, y)
        v += step
    }
    // 竖网格：按「每格几根柱子」的步长画，缩放后自动变密/变疏，且永远压在蜡烛上。
    // 用绝对下标取模（start+i），平移时格线跟着数据走，不会在屏幕上滑动。
    drawBarGrid(start, n, slot, plotW, plotH, gridMajor, d)

    // 蜡烛（设置页 candleStyle 三档：实心 / 空心 / 收盘折线）
    val bodyW = max(1.2f * d, slot * 0.66f)
    val wickW = max(1f, min(bodyW * 0.22f, 1.6f * d))
    clipRect(0f, 0f, plotW, plotH) {
        when (candleStyle) {
            CandleStyle.LINE -> {
                // 收盘折线：不画影线也不画实体，颜色按整段方向给（涨段红/跌段绿）
                val up = win.last().close >= win.first().close
                val linePath = polylinePath(
                    win.map { it.close as Double? }, { i -> cxAt(i) }, { p -> yFor(p) }, pool,
                )
                drawPath(
                    linePath,
                    color = if (up) upColor else downColor,
                    style = Stroke(width = 1.4f * d, cap = StrokeCap.Round),
                )
            }

            CandleStyle.SOLID, CandleStyle.HOLLOW -> win.forEachIndexed { i, c ->
                val cx = cxAt(i)
                val rising = c.close >= c.open
                val color = if (rising) upColor else downColor
                drawLine(color, Offset(cx, yFor(c.high)), Offset(cx, yFor(c.low)), strokeWidth = wickW)
                val yOpen = yFor(c.open)
                val yClose = yFor(c.close)
                val top = min(yOpen, yClose)
                val h = max(abs(yClose - yOpen), 1f)
                val hollow = candleStyle == CandleStyle.HOLLOW && rising
                if (hollow) {
                    // 空心：涨的只描边（看得出收盘是「空」的），跌的照旧填实 —— 与同花顺一致
                    drawRect(
                        color = color,
                        topLeft = Offset(cx - bodyW / 2f, top),
                        size = Size(bodyW, h),
                        style = Stroke(width = max(1f, wickW)),
                    )
                } else {
                    drawRect(color, topLeft = Offset(cx - bodyW / 2f, top), size = Size(bodyW, h))
                }
            }
        }
    }

    // 叠加线（只画可见窗口，subList 是视图不是拷贝）
    fun drawSeries(values: List<Double?>, color: Color, width: Float = 1.1f * d) {
        val path = polylinePath(values.subList(start, end), { i -> cxAt(i) }, { p -> yFor(p) }, pool)
        drawPath(path, color = color, style = Stroke(width = width, cap = StrokeCap.Round))
    }
    clipRect(0f, 0f, plotW, plotH) {
        when (overlay) {
            OverlayMode.MA -> {
                drawSeries(maPack.ma5, tones[0])
                drawSeries(maPack.ma10, tones[1])
                drawSeries(maPack.ma20, tones[2])
                drawSeries(maPack.ma60, ma60Color ?: tones[2], 1.0f * d)
            }
            OverlayMode.BOLL -> {
                drawSeries(bollPack.upper, tones[0], 0.9f * d)
                drawSeries(bollPack.mid, tones[1])
                drawSeries(bollPack.lower, tones[0], 0.9f * d)
            }
            OverlayMode.NONE -> Unit
        }
    }

    // 支撑/阻力：支撑用跌色（绿）、阻力用涨色（红），强度分三档线宽与透明度；
    // 价签放在右侧 gutter 里（与最新价胶囊同一列），撞车时让位给最新价。
    if (srLevels.isNotEmpty()) {
        clipRect(0f, 0f, plotW, plotH) {
            srLevels.forEach { lv ->
                if (lv.price !in nLo..nHi) return@forEach
                val y = yFor(lv.price)
                val tier = when {
                    lv.strength >= 0.66f -> 2
                    lv.strength >= 0.33f -> 1
                    else -> 0
                }
                val color = if (lv.kind == SrKind.SUPPORT) downColor else upColor
                drawLine(
                    color = color.copy(alpha = 0.45f + 0.17f * tier),
                    start = Offset(0f, y),
                    end = Offset(plotW, y),
                    strokeWidth = (1f + 0.4f * tier) * d,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * d, 4f * d)),
                )
            }
        }
        srLevels.forEach { lv ->
            if (lv.price !in nLo..nHi) return@forEach
            val y = yFor(lv.price)
            // 与最新价胶囊重叠就不画；十字光标激活时整列让位给光标价格气泡
            if (crossIdxOverride != null || (crossX != null && crossAlpha > 0.05f)) return@forEach
            if (abs(y - yLast) < 14f * d) return@forEach
            val color = if (lv.kind == SrKind.SUPPORT) downColor else upColor
            // A-017：原来价签只有数字，同一列上下几条虚线分不清哪条是支撑、哪条是阻力；
            // 强度（线宽三档）也没有文字身份。加「支/阻」前缀，价签自证身份（数字仍在）。
            val text = srLabel(lv.kind, lv.price)
            val tw = texts.measure(text, KLineCrossStyle)
            val bw = tw.size.width + 6f * d
            val bh = 11f * d
            val ty = (y - bh / 2f).coerceIn(0f, plotH - bh)
            drawRoundRect(
                color = color.copy(alpha = 0.85f),
                topLeft = Offset(size.width - bw - 1f * d, ty),
                size = Size(bw, bh),
                cornerRadius = CornerRadius(2f * d),
            )
            drawText(tw, topLeft = Offset(size.width - bw - 1f * d + 3f * d, ty + (bh - tw.size.height) / 2f))
        }
    }

    // 神奇九转：1..8 半透明 9sp，数到 9 用实色 + 加粗（上升 9 意味着可能见顶，用跌色）
    if (showTd) {
        clipRect(0f, 0f, plotW, plotH) {
            // 逐根数字在窄蜡烛上会互相压成「3 4 5 2 1」这种糊块（同花顺的间隔是显示器像素级的，
            // 手机一屏 60 根时每个槽只有 5dp）。所以这里做一个最小水平间距约束：
            // 最近一次画出的数字距离不足 9dp 就跳过当前这个 —— 牺牲个别计数，换来可读性。
            var lastDrawnX = -1f
            val minGap = 7f * d
            // 60 根时一槽只有 ~5dp，9sp 数字宽 10dp —— 1..8 无论怎么排都会互相压成灰块。
            // 所以按槽宽决定信息量：够宽（≥9dp，约 45 根以内）才画全 1..9，窄了就只画 9。
            // 9 是结论（结构完成），1..8 只是过程，宁可少画也不要糊。
            val drawAll = slot >= 9f * d
            // 同一根只会属于一串九转；万一 up/down 两串在同一根都命中（停牌/缺口补位时会出现），
            // 只画计数大的那一条，避免同一根上下各挂一串数字 —— 实拍里出现过「3 5」上下叠字。
            val dedup = LinkedHashMap<Int, TdPoint>()
            tdPoints.forEach { p ->
                val prev = dedup[p.index]
                if (prev == null || p.count > prev.count) dedup[p.index] = p
            }
            dedup.values.forEach { p ->
                val local = p.index - start
                if (local < 0 || local >= n) return@forEach
                val bar = win[local]
                val cx = cxAt(local)
                // 1~4 转不画（见 TD_MIN_VISIBLE_COUNT）；窄蜡烛时连 5~8 也省掉，只留 9
                if (p.count < TD_MIN_VISIBLE_COUNT) return@forEach
                val hit = p.count >= 9
                if (!drawAll && !hit) return@forEach
                // 9 是结论，宁可和邻居挤一下也要画；其余计数按最小间距让位
                if (!hit && lastDrawnX >= 0f && cx - lastDrawnX < minGap) return@forEach
                val color = if (p.up) downColor else upColor
                // 1..8 要弱于 9，但 0.45 的 alpha 混在浅色卡底上只有 ~2.2:1（tdx 报的可读性问题）：
                // 浅色改成「先混 35% 近黑再用 0.75 alpha」，实测 4.6:1；深色维持 0.45 的层级感。
                val partial = if (hit) 1f else if (gridLight) 0.75f else 0.45f
                // A-09：基础样式是常量，颜色经 tinted 缓存（每帧零新建 TextStyle）
                val style = texts.tinted(
                    if (hit) TdBoldStyle else TdNormalStyle,
                    chartTdInk(color, gridLight).copy(alpha = partial),
                )
                val measured = texts.measure(p.count.toString(), style)
                // 与影线端点至少 12dp（要求 ≥6dp，这里留足余量让数字不贴影线）。
                // 不做奇偶错行：错行会把 1..9 拆成两排，反而读不出「一串」的连续感。
                val gap = 12f * d
                val y = if (p.up) yFor(bar.high) - gap - measured.size.height else yFor(bar.low) + gap
                // 超出可见区就不画：贴边写半个数字比不写还难看。
                // 横向也要挡：全屏页首根蜡烛贴着左边缘时，数字会被裁成半个「9」。
                if (y < 0f || y + measured.size.height > plotH) return@forEach
                val tx = cx - measured.size.width / 2f
                if (tx < 0f || tx + measured.size.width > plotW) return@forEach
                // 9 转是结论：加粗之外再套一圈细环，扫一眼就能在密集的蜡烛里找到它
                // （同花顺的 9 也是「加粗 + 变色」；我们多给一圈，不改数字本身的颜色语义）
                if (hit) {
                    val pad = 1.6f * d
                    drawCircle(
                        color = chartTdInk(color, gridLight).copy(alpha = 0.85f),
                        radius = max(measured.size.width, measured.size.height) * 0.5f + pad,
                        center = Offset(cx, y + measured.size.height / 2f),
                        style = Stroke(width = 1f * d),
                    )
                }
                drawText(measured, topLeft = Offset(tx, y))
                lastDrawnX = cx
            }
        }
    }

    // 左端「还有更早数据」提示：贴着最左边缘、竖向居中，不占 K 线
    if (showMoreHint) {
        val label = if (loadingMore) "加载中…" else "← 上拉加载更多"
        // 垫一层底色：提示语压在蜡烛上会糊成一团灰线，读不出字
        val measured = texts.measure(label, texts.tinted(AxisStyle, axisColor))
        val padX = 4f * d
        val padY = 2f * d
        // 居中放：贴左边缘会压住最早那几根蜡烛
        val hintX = (plotW - measured.size.width) / 2f
        drawRoundRect(
            color = hintBgColor ?: gridColor,
            topLeft = Offset(hintX - padX, plotH * 0.5f - measured.size.height / 2f - padY),
            size = Size(measured.size.width + padX * 2f, measured.size.height + padY * 2f),
            cornerRadius = CornerRadius(4f * d),
        )
        drawLabelLeft(texts, label, axisColor, hintX, plotH * 0.5f)
    }

    // 最新价标签（右轴），画在刻度文字之后，保证不被压住。
    // 十字光标激活时让位：那一格已经换成光标价格气泡，两个都画会叠在一起。
    val crossVisible = crossIdxOverride != null || (crossX != null && crossAlpha > 0.05f)
    if (!crossVisible) {
        val tagW = 40f * d
        val tagH = 12f * d
        val ty = (yLast - tagH / 2f).coerceIn(0f, plotH - tagH)
        drawRoundRect(
            color = lastColor,
            topLeft = Offset(size.width - tagW, ty),
            size = Size(tagW, tagH),
            cornerRadius = CornerRadius(2f * d),
        )
        val tagText = fixed(last.close, 2)
        val tl = texts.measure(tagText, KLineCrossStyle)
        drawText(tl, topLeft = Offset(size.width - tagW / 2f - tl.size.width / 2f, ty + (tagH - tl.size.height) / 2f))
    }

    // 十字光标（真正的最高层），用同一条 state 路径
    // 画线在十字线**之前**：光标要压在线上面（不然读数被线挡住）
    drawDrawings(texts, drawings, selectedDrawingId, start, n, slot, plotW, plotH, nLo, nHi, upColor, axisColor)

    drawCrosshairMain(
        texts, win, n, slot, plotW, plotH, nLo, nHi, crossX, crossY, crossAlpha, crossIdxOverride,
        axisColor, hintBgColor ?: gridColor, upColor, downColor,
    )
}

/**
 * 画线绘制：水平线（含右侧价格标签）/ 趋势线 / 文字标注。
 *
 * 所有图形都用 `xOf(index)` + `yFor(price)` 定位 —— 与命中判定、落点换算同一套映射，
 * 所以缩放、平移、切周期都不会"线在 A 处、手点在 B 处"。
 */
private fun DrawScope.drawDrawings(
    texts: ChartTextCache,
    drawings: List<Drawing>,
    selectedId: Long?,
    start: Int,
    n: Int,
    slot: Float,
    plotW: Float,
    plotH: Float,
    lo: Double,
    hi: Double,
    upColor: Color,
    axisColor: Color,
) {
    if (drawings.isEmpty()) return
    val d = density
    fun xOf(index: Int, center: Boolean = true): Float {
        val rel = (index - start).toFloat()
        return if (center) rel * slot + slot / 2f else rel * slot
    }
    fun yOf(price: Double): Float = Drawings.yAt(price, lo, hi, plotH)
    // 画线颜色：用对比强的琥珀色（与支撑阻力红绿、MA 彩色都分得开），选中时更亮一档
    val ink = axisColor.copy(alpha = 0.95f)
    val accent = upColor
    // 价签/标注用「深色底 + 反色字」：实拍发现按 axisColor 直接画字会得到灰底灰字（对比度不够）。
    val pillBg = axisColor.copy(alpha = 0.92f)
    val pillInk = pillInk(axisColor)

    fun colorOf(id: Long) = if (id == selectedId) accent else ink
    fun widthOf(id: Long) = if (id == selectedId) 2.0f * d else 1.4f * d

    drawings.forEach { dr ->
        val c = colorOf(dr.id)
        val w = widthOf(dr.id)
        when (dr) {
            is Drawing.HLine -> {
                val y = yOf(dr.price)
                if (y.isFinite() && y >= 0f && y <= plotH) {
                    drawLine(c, Offset(0f, y), Offset(plotW, y), strokeWidth = w)
                    // 价格标签贴右轴外侧：轴 gutter 只有 42dp，字宽进不去，所以画在 gutter 里靠右
                    val text = Drawings.labelText(dr.price)
                    val laid = texts.measure(text, texts.tinted(AxisStyle, pillInk))
                    val ty = clampLabelY(y, laid.size.height.toFloat(), 0f, plotH)
                    drawRoundRect(
                        color = pillBg,
                        topLeft = Offset(plotW + 2f * d, ty - 1f * d),
                        size = Size(laid.size.width + 4f * d, laid.size.height + 2f * d),
                        cornerRadius = CornerRadius(2f * d),
                    )
                    drawText(laid, topLeft = Offset(plotW + 4f * d, ty))
                }
            }
            is Drawing.Trend -> {
                val x1 = xOf(dr.a.index)
                val y1 = yOf(dr.a.price)
                val x2 = xOf(dr.b.index)
                val y2 = yOf(dr.b.price)
                drawLine(c, Offset(x1, y1), Offset(x2, y2), strokeWidth = w)
                // 端点圆点：让"这条线连的是哪两根 K 线"一眼可见
                drawCircle(c, radius = 2.6f * d, center = Offset(x1, y1))
                drawCircle(c, radius = 2.6f * d, center = Offset(x2, y2))
            }
            is Drawing.Note -> {
                val x = xOf(dr.at.index)
                val y = yOf(dr.at.price)
                val laid = texts.measure(dr.text, texts.tinted(AxisStyle, pillInk))
                val padX = 3f * d
                val padY = 1.5f * d
                // 标注默认画在点的**右上**；靠到右边界时翻到左侧，避免被 gutter 切掉
                val boxW = laid.size.width + padX * 2
                val left = if (x + 4f * d + boxW > plotW) x - 4f * d - boxW else x + 4f * d
                val top = (y - laid.size.height - 4f * d).coerceIn(0f, plotH - laid.size.height)
                drawCircle(c, radius = 2.2f * d, center = Offset(x, y))
                drawRoundRect(
                    color = axisColor.copy(alpha = 0.85f),
                    topLeft = Offset(left, top),
                    size = Size(boxW, laid.size.height + padY * 2),
                    cornerRadius = CornerRadius(2f * d),
                )
                drawText(laid, topLeft = Offset(left + padX, top + padY))
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────── 成交量

/** 常驻成交量层：量柱按当根 K 线涨跌着色，MA5/MA10 两条量均线。 */
private fun DrawScope.drawVolPane(
    texts: ChartTextCache,
    bars: List<Bar>,
    start: Int,
    end: Int,
    vol: VolPack,
    upColor: Color,
    downColor: Color,
    gridColor: Color,
    axisColor: Color,
    tones: List<Color>,
    crossX: Float? = null,
    crossAlpha: Float = 1f,
    crossIdxOverride: Int? = null,
    pool: PathPool? = null,
    gridAlpha: Float = 0.10f,
    volumeUnit: String = "手",
) {
    val win = bars.subList(start.coerceIn(0, bars.size), end.coerceIn(0, bars.size))
    if (win.size < 2) return
    val (gutter, plotW) = plotWidth()
    val d = density
    val h = size.height
    val n = win.size
    val slot = plotW / n
    fun cxAt(i: Int) = slot * i + slot / 2f

    var maxV = 0.0
    vol.vol.subList(start, end).forEach { if (it != null) maxV = max(maxV, it) }
    listOf(vol.ma5, vol.ma10).forEach { s -> s.subList(start, end).forEach { if (it != null) maxV = max(maxV, it) } }
    if (maxV <= 0.0) return
    // 12% 余量：柱顶不要贴到图例行（同花顺量图顶部也留白）
    val top = maxV * 1.12
    fun yFor(v: Double) = (h * (1.0 - v / top)).toFloat()

    val gridLight = chartGridLight(gridColor)
    val crossOn = crossIdxOverride != null || (crossX != null && crossAlpha > 0.05f)
    // 网格浓度跟设置页 chartGridAlpha 走（0 = 全关）；先缩放再走十字光标退场
    val gridScaleV = (gridAlpha / 0.10f).coerceIn(0f, 3f)
    val gridOnV = gridAlpha > 0.02f
    val gridBaseV = chartGridMajor(gridColor, gridLight)
    val gridMajor = if (!gridOnV) {
        Color.Transparent
    } else {
        fadedGrid(gridBaseV.copy(alpha = gridBaseV.alpha * gridScaleV), gridLight, crossOn)
    }
    if (gridOnV) {
        drawGridBackdrop(
            axisColor, 0f, 0f, plotW, h, hDiv = 2, zebra = n >= 30, light = gridLight, crossOn = crossOn,
            subAlpha = 0.16f * gridScaleV, zebraAlpha = 0.045f * gridScaleV,
        )
    }
    drawLine(gridMajor, Offset(0f, 0f), Offset(plotW, 0f), strokeWidth = 1f * d)
    drawLine(gridMajor, Offset(0f, h - 1f), Offset(plotW, h - 1f), strokeWidth = 1f * d)
    // 量轴给两档（顶部最大值 + 中间值）：只标一个数读者估不出柱高比例，通达信/同花顺都是两档
    drawLabelRight(texts, formatVolume(maxV, volumeUnitOf(volumeUnit)), axisColor, size.width, 6f * d)
    drawLine(gridMajor, Offset(0f, h / 2f), Offset(plotW, h / 2f), strokeWidth = 1f * d)
    drawLabelRight(texts, formatVolume(top / 2.0, volumeUnitOf(volumeUnit)), axisColor, size.width, h / 2f)
    drawBarGrid(start, n, slot, plotW, h, gridMajor, d)
    drawCrosshairLine(n, slot, plotW, h, crossX, crossAlpha, crossIdxOverride, axisColor)

    val barW = max(1f, slot * 0.6f)
    clipRect(0f, 0f, plotW, h) {
        win.forEachIndexed { i, c ->
            val value = vol.vol.getOrNull(start + i) ?: return@forEachIndexed
            val color = if (c.close >= c.open) upColor else downColor
            val y = yFor(value)
            drawRect(color.copy(alpha = 0.9f), topLeft = Offset(cxAt(i) - barW / 2f, y), size = Size(barW, h - y))
        }
        drawPath(
            polylinePath(vol.ma5.subList(start, end), { i -> cxAt(i) }, { p -> yFor(p) }, pool),
            color = tones[0],
            style = Stroke(width = 1f * d, cap = StrokeCap.Round),
        )
        drawPath(
            polylinePath(vol.ma10.subList(start, end), { i -> cxAt(i) }, { p -> yFor(p) }, pool),
            color = tones[1],
            style = Stroke(width = 1f * d, cap = StrokeCap.Round),
        )
    }
}

// ─────────────────────────────────────────────────────────────────── 副图

private fun DrawScope.drawSubPane(
    texts: ChartTextCache,
    bars: List<Bar>,
    start: Int,
    end: Int,
    pane: SubPane,
    upColor: Color,
    downColor: Color,
    gridColor: Color,
    axisColor: Color,
    tones: List<Color>,
    plotH: Float,
    klt: Int,
    crossX: Float? = null,
    crossAlpha: Float = 1f,
    crossIdxOverride: Int? = null,
    pool: PathPool? = null,
    gridAlpha: Float = 0.10f,
    volumeUnit: String = "手",
) {
    val win = bars.subList(start.coerceIn(0, bars.size), end.coerceIn(0, bars.size))
    if (win.size < 2) return
    val (gutter, plotW) = plotWidth()
    val d = density
    val n = win.size
    val slot = plotW / n
    fun cxAt(i: Int) = slot * i + slot / 2f

    val all = pane.lines.flatMap { it.values.subList(start, end) }.filterNotNull()
    // 带零轴的指标（MACD/VOL/OBV）必须把 0 纳入纵向范围：否则「hist 全为正」时会算出一个

    // 把 0 塞进范围只会让刻度往下多一格，不影响"柱高 ∝ 数值"的口径。
    val zeroGuide = pane.guides.firstOrNull { it.value == 0.0 }
    val allWithZero = if (zeroGuide != null && all.isNotEmpty() &&
        shouldIncludeZero(all.min(), all.max())
    ) all + 0.0 else all
    val withBounds = pane.include?.let { (a, b) ->
        // 有界指标把数据先夹进 0~100，否则 J 值 110 会把纵轴顶到 150，刻度变成 0/50/100/150
        all.map { it.coerceIn(a, b) } + listOf(a, b)
    } ?: allWithZero
    // 有界指标（KDJ/RSI/WR/CCI）零点留白会算出 ±100 这种没意义的刻度：不加 pad、多给一格刻度
    val bounded = pane.include != null
    val (rLo, rHi, step) = pane.fixedRange?.let { (a, b) -> niceRange(a, b, 2) }
        ?: valueRange(withBounds, if (bounded) 3 else 2, if (bounded) 0.0 else 0.06)
    val span = (rHi - rLo).coerceAtLeast(1e-9)
    fun yFor(p: Double) = (plotH * (1.0 - (p - rLo) / span)).toFloat()

    // 深浅两套网格色（浅色 grid 值铺在白卡上等于隐形），十字光标点亮时整体退场
    val gridLight = chartGridLight(gridColor)
    val crossOn = crossIdxOverride != null || (crossX != null && crossAlpha > 0.05f)
    val gridScaleS = (gridAlpha / 0.10f).coerceIn(0f, 3f)
    val gridOnS = gridAlpha > 0.02f
    val gridBaseS = chartGridMajor(gridColor, gridLight)
    val gridMajor = if (!gridOnS) {
        Color.Transparent
    } else {
        fadedGrid(gridBaseS.copy(alpha = gridBaseS.alpha * gridScaleS), gridLight, crossOn)
    }
    if (gridOnS) {
        drawGridBackdrop(
            axisColor, 0f, 0f, plotW, plotH, hDiv = 2, zebra = n >= 30, light = gridLight, crossOn = crossOn,
            subAlpha = 0.16f * gridScaleS, zebraAlpha = 0.045f * gridScaleS,
        )
    }
    // 横网格 + 右轴刻度。零档单独强调：它是"基准线"不是普通刻度，

    var v = rLo
    var hasZeroTick = false
    while (v <= rHi + step * 0.001) {
        val y = yFor(v)
        val isZero = abs(v) < 1e-9
        if (isZero) hasZeroTick = true
        drawLine(gridMajor, Offset(0f, y), Offset(plotW, y), strokeWidth = 1f * d)
        drawLabelRight(
            texts, compactTick(v, step, volumeUnit), axisColor, size.width,
            clampLabelY(y, 11f * d, 0f, plotH),
            style = if (isZero) ZeroTickStyle else AxisStyle,
        )
        v += step
    }
    // 竖网格：与主图同一套步长与绝对下标，三段天然对齐
    drawBarGrid(start, n, slot, plotW, plotH, gridMajor, d)
    drawCrosshairLine(n, slot, plotW, plotH, crossX, crossAlpha, crossIdxOverride, axisColor)
    // 参考线（20/80、CCI ±100 这类阈值线）：保持虚线、保持半透明。
    // 0 不在这里画 —— 零轴是基准线，要实线、要压在柱与线之上，见下面的 zeroAxisY。
    pane.guides.forEach { g ->
        if (g.value == 0.0) return@forEach
        if (g.value in rLo..rHi) {
            val y = yFor(g.value)
            drawLine(
                color = axisColor.copy(alpha = if (g.value == 0.0) 0.5f else 0.35f),
                start = Offset(0f, y), end = Offset(plotW, y),
                strokeWidth = 1f * d,
                pathEffect = if (g.dashed) PathEffect.dashPathEffect(floatArrayOf(3f * d, 3f * d)) else null,
            )
        }
    }

    val zeroY = yFor(0.0.coerceIn(rLo, rHi))
    // 0.68 slot + 0.95 alpha：柱子要"一眼看出正负"，太细太淡会被 DIF/DEA 两条线压过去
    val barW = max(1f, slot * 0.68f)
    clipRect(0f, 0f, plotW, plotH) {
        pane.lines.filter { it.hist }.forEach { line ->
            for (i in 0 until n) {
                val value = line.values.getOrNull(start + i) ?: continue
                val y = yFor(value)
                val top = min(y, zeroY)
                val h = max(abs(y - zeroY), 0.8f)
                val color = when {
                    line.histByCandle -> if (win[i].close >= win[i].open) upColor else downColor
                    value >= 0 -> upColor
                    else -> downColor
                }
                // 取整到整像素：半像素的柱顶会被抗锯齿抹成一层灰，正负边界看着发虚
                val topPx = top.roundToInt().toFloat()
                val hPx = h.roundToInt().toFloat().coerceAtLeast(1f)
                drawRect(color.copy(alpha = 0.95f), topLeft = Offset(cxAt(i) - barW / 2f, topPx), size = Size(barW, hPx))
            }
        }
        pane.lines.filter { !it.hist }.forEach { line ->
            val color = tones[line.tone % tones.size]
            val path = polylinePath(line.values.subList(start, end), { i -> cxAt(i) }, { p -> yFor(p) }, pool)
            drawPath(path, color = color, style = Stroke(width = 1f * d, cap = StrokeCap.Round))
        }
    }

    // ── 零轴：最后画，压在柱与线之上。柱子从 zeroY 起笔，先画就被切成一截一截，

    // 且柱身盖住的地方颜色是柱色，读不出"这是一条轴"）。
    val zeroInRange = 0.0 >= rLo - 1e-9 && 0.0 <= rHi + 1e-9
    if (zeroInRange) {
        val y0 = yFor(0.0)
        drawLine(axisColor, Offset(0f, y0), Offset(plotW, y0), strokeWidth = 1.2f * d)
        // 刻度集合里没有 0（纵轴全在 0 一侧，例如 hist 全为正）时补一条 0 刻度与标签：
        // 只多画这一行字，不动 niceRange 算出来的其它刻度。
        if (!hasZeroTick) {
            drawLabelRight(
                texts, "0", axisColor, size.width,
                clampLabelY(y0, 11f * d, 0f, plotH),
                style = ZeroTickStyle,
            )
        }
    }

    drawDateAxis(texts, bars, start, end, axisColor, klt)
}

/**
 * 底部日期轴：5 个采样点，标签**中心**对准该根蜡烛的中心（首末再各自夹在绘图区内）。
 *
 * 三个容易踩的点，这里都处理了：
 * 1. idx 直接用窗口下标，最后一个采样点必须是 end-1，否则「末标签 ≠ 最新一根」（曾经标到倒数第 11 根）；
 * 2. 对齐的是蜡烛中心 cxAt(idx) = slot*idx + slot/2，不是绘图区左边界；
 * 3. 判断跨天/跨年时拿 `bars[s+idx-1]` 比，而不是拿上一个采样点比 —— 采样间隔 25% 根，
 *    中间那根跨年的话补不上年份。
 */
private fun DrawScope.drawDateAxis(texts: ChartTextCache, bars: List<Bar>, start: Int, end: Int, axisColor: Color, klt: Int) {
    val s = start.coerceIn(0, bars.size)
    val e = end.coerceIn(0, bars.size)
    if (e - s < 2) return
    val (gutter, plotW) = plotWidth()
    val n = e - s
    val slot = plotW / n
    val axisY = size.height - DateAxisHeight.toPx() / 2f
    // 「跨天必须带日期」比的是**上一条已画出的标签**，不是上一根蜡烛（r7s-02）。
    // 旧实现拿 `bars[gi-1]` 比：两个采样点都落在 midnight 之后、而换天那一根夹在采样点之间时，
    // 两行都会印成裸 `14:00`（60 分档实测 `12-01 15:00 / 14:00 / 14:00 / 12-15 10:30 / 15:00`，
    // 两个 14:00 是两个不同交易日，读者无法分辨）。改成跟上一个**标签**比，
    // 再加一条兜底：同一行出现第二个同样的 `HH:mm` 时强制补日期。
    var prevDrawn: BarStamp? = null
    var prevLabel = ""
    listOf(0 to 0.0f, (n - 1) * 25 / 100 to 0.25f, (n - 1) / 2 to 0.5f, (n - 1) * 75 / 100 to 0.75f, n - 1 to 1.0f)
        .forEach { (idx, _) ->
            val gi = s + idx
            val raw = bars[gi].date
            val st = parseStamp(raw)
            var label = axisLabel(raw, klt, prevDrawn)
            // 兜底：分钟档里第二个同名时刻（说明两行分属不同交易日，但换天发生在采样点之间）
            if (label == prevLabel && st != null && st.day.length == 10 && st.time.isNotEmpty()) {
                label = "${st.day.substring(5)} ${st.time}"
            }
            if (label.isEmpty()) return@forEach
            val w = labelWidth(texts, label)
            // 中心对准蜡烛中心，再夹进绘图区：首末两个天然贴边，不会被右轴 gutter 切掉
            val cx = slot * idx + slot / 2f
            val left = (cx - w / 2f).coerceIn(0f, (plotW - w).coerceAtLeast(0f))
            drawLabelLeft(texts, label, axisColor, left, axisY)
            prevDrawn = st
            prevLabel = label
        }
}

/** 副图刻度：小数值 2 位，大数值（量/OBV）走万/亿。 */
private fun compactTick(v: Double, step: Double, volumeUnit: String = "手"): String = when {
    abs(v) >= 1e4 -> formatVolume(v, volumeUnitOf(volumeUnit)).ifEmpty { fixed(v, 0) }
    step >= 1.0 -> fixed(v, 0)
    else -> fixed(v, 2)
}

// ─────────────────────────────────────────────────────────────────── 网格与十字光标

/**
 * 竖网格：按 [gridStepBars] 算出的柱距画，位置用绝对下标（start+i）取模，
 * 这样平移时格线跟着数据走（不会在屏幕上滑动），三段 pane 只要 start/n 相同就一定对齐。
 */
private fun DrawScope.drawBarGrid(
    start: Int,
    n: Int,
    slot: Float,
    plotW: Float,
    plotH: Float,
    gridColor: Color,
    d: Float,
) {
    if (n < 2 || slot <= 0f) return
    val step = gridStepBars(n, plotW, d)
    val hair = 1f * d
    // 第一个落在本窗口里的绝对下标
    var abs = ((start + step - 1) / step) * step
    while (true) {
        val i = abs - start
        if (i >= n) break
        if (i >= 0) {
            val x = slot * i + slot / 2f
            drawLine(gridColor, Offset(x, 0f), Offset(x, plotH), strokeWidth = hair)
        }
        abs += step
    }
}

/** 量层/副图只画竖线（横线由各自的刻度画），与主图共用同一个下标换算。 */
private fun DrawScope.drawCrosshairLine(
    n: Int,
    slot: Float,
    plotW: Float,
    plotH: Float,
    crossX: Float?,
    crossAlpha: Float,
    idxOverride: Int?,
    axisColor: Color,
) {
    val idx = idxOverride ?: crossX?.let { (it / slot).toInt() } ?: return
    if (idx !in 0 until n || crossAlpha <= 0.01f) return
    val x = slot * idx + slot / 2f
    drawLine(
        color = axisColor.copy(alpha = 0.55f * crossAlpha),
        start = Offset(x, 0f),
        end = Offset(x, plotH),
        strokeWidth = 1f * density,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f * density, 3f * density)),
    )
}

/**
 * 主图十字光标：竖时间线 + 横价格线 + 右轴价格气泡 + 顶部「时间 / 价 / 涨跌」信息带。
 *
 * 竖线吸附到蜡烛中心（同花顺也是这样），横线跟手指的 Y；抬手后靠 alpha 淡出，
 * 所以这里只认 [crossAlpha]，不判断"是否还在按着"。
 */
private fun DrawScope.drawCrosshairMain(
    texts: ChartTextCache,
    win: List<Bar>,
    n: Int,
    slot: Float,
    plotW: Float,
    plotH: Float,
    nLo: Double,
    nHi: Double,
    crossX: Float?,
    crossY: Float?,
    crossAlpha: Float,
    idxOverride: Int?,
    axisColor: Color,
    bandColor: Color,
    upColor: Color,
    downColor: Color,
) {
    if (crossAlpha <= 0.01f) return
    val idx = (idxOverride ?: crossX?.let { (it / slot).toInt() }) ?: return
    if (idx !in 0 until n) return
    val d = density
    val dash = PathEffect.dashPathEffect(floatArrayOf(3f * d, 3f * d))
    val cx = (slot * idx + slot / 2f).coerceIn(0f, plotW)
    val a = crossAlpha

    // 竖线（贯穿主图）
    drawLine(
        color = axisColor.copy(alpha = 0.6f * a),
        start = Offset(cx, 0f), end = Offset(cx, plotH),
        strokeWidth = 1f * d, pathEffect = dash,
    )
    // 横线：没给 Y（预览模式）就落在该根的收盘价上
    val span = (nHi - nLo).coerceAtLeast(1e-9)
    val bar = win[idx]
    val price = crossY?.let { y -> nLo + (1.0 - (y / plotH)) * span } ?: bar.close
    val cy = (plotH * (1.0 - (price - nLo) / span)).toFloat().coerceIn(0f, plotH)
    drawLine(
        color = axisColor.copy(alpha = 0.6f * a),
        start = Offset(0f, cy), end = Offset(plotW, cy),
        strokeWidth = 1f * d, pathEffect = dash,
    )

    // 交点圆点：同花顺/通达信长按时横竖线交汇处有一个实心点，没有它很难看出「读的是哪一根」
    drawCircle(
        color = axisColor.copy(alpha = 0.95f * a),
        radius = 2.6f * d,
        center = Offset(cx, cy),
    )

    // 右轴价格气泡
    val tagText = fixed(price, 2)
    val tl = texts.measure(tagText, CrossInfoStyle)
    val tagW = max(40f * d, tl.size.width + 6f * d)
    val tagH = 12f * d
    val ty = (cy - tagH / 2f).coerceIn(0f, plotH - tagH)
    // 药丸底色是调用方给的 `hintBgColor`（两个调用方都传 surfaceContainerHigh）。浅色主题下它是
    // #E6E9ED，写死 `Color.White` 的读数压上去只有 ~1.1:1，等于看不见（r3s-02）。
    // 按底色亮度选墨色：浅底用深墨、深底用白 —— 与 IntradayChart 的 `pillInk` 同一套判法。
    val tagInk = if (bandColor.luminance() > 0.5f) Color(0xFF1B1E22) else Color.White
    drawRoundRect(
        color = bandColor,
        topLeft = Offset(size.width - tagW, ty),
        size = Size(tagW, tagH),
        cornerRadius = CornerRadius(2f * d),
    )
    drawText(
        tl,
        topLeft = Offset(size.width - tagW / 2f - tl.size.width / 2f, ty + (tagH - tl.size.height) / 2f),
        color = tagInk,
    )

    // 顶部信息带：时间 + 收盘 + 涨跌幅（同花顺长按时顶部就是这三样）。
    // 口径**必须自证**（v8 清单②）：这里相对的是**上一根 K 线**，而页面顶部那只票相对的是**昨收**。
    // 周/月 K 上两者差一整根，同一屏出现两个百分比就会被当成数据错了（2026-12-12 出图核校抓到过）。
    val prevClose = win.getOrNull(idx - 1)?.close ?: bar.open
    val pct = pctChange(bar.close, prevClose, PctBasis.PREV_BAR)
    // 拿不到参考价就印「—」，不许印 0.00%（那会被读成"平盘"）
    val pctText = pct?.let { pctText(it) } ?: "—"
    val line = "${bar.date}  ${fixed(bar.close, 2)}  $pctText  ${PctBasis.PREV_BAR.label}"
    val info = texts.measure(line, CrossInfoStyle)
    val bw = info.size.width + 10f * d
    val bh = info.size.height + 7f * d
    drawRoundRect(
        color = bandColor.copy(alpha = 0.92f * a),
        size = Size(min(bw, plotW), bh),
        cornerRadius = CornerRadius(2f * d),
    )
    drawText(
        info,
        topLeft = Offset(5f * d, 3.5f * d),
        color = when { pct == null -> Color.White.copy(alpha = 0.72f); pct >= 0 -> upColor; else -> downColor },
    )
}

/** A-017：支撑/阻力价签的身份前缀（「支 3.42」/「阻 3.58」）。纯函数：探针直接断言。 */
internal fun srLabel(kind: SrKind, price: Double): String =

    // 自己写 `String.format("%.2f")` 会在 4 位小数的转债上把有效差价抹平（arch-check 会拦）。
    (if (kind == SrKind.SUPPORT) "支 " else "阻 ") + com.ceres.ui.component.formatPrice(price)

/** A-09：绘制期文本样式常量（原先在 draw 里每帧 new TextStyle）。 */
private val CrossInfoStyle = TextStyle(fontSize = 9.sp, fontFeatureSettings = "tnum")
// 九转计数：只有一处 `8.sp` 字面量（tickok 基线按「文件+字号+序号」记账，写两处会算新增站点）；
// 粗体由 copy 派生（文件级只建一次）。
private val TdNormalStyle = TextStyle(fontSize = 8.sp, fontWeight = FontWeight.Normal, fontFeatureSettings = "tnum")
private val TdBoldStyle = TdNormalStyle.copy(fontWeight = FontWeight.Bold)

/**
 * A-07 探针计数：KLineChart 各 `remember` 的 calculation 真正执行（重建）次数。
 *
 * 为什么放在生产文件里：探针必须打到**生产这一行**（与 `QuantRowProbe` / `ScrollFreeze.stats`
 * 同惯例），不在测试里抄一份副本复述。生产只做一次 `AtomicInteger.incrementAndGet()`，
 * 不读取、不参与任何结果，无锁、无分配。
 * 判据见 `tools/smoke/com/ceres/preview/ChartLegendProbe.kt`：
 * 同输入强制重组（换 overlay 之外的无关状态迫使 KLineChart 重组）→ 各计数 Δ0；
 * 换 overlay / 平移可见窗口 / 换副图 / 暂停九转 → 对应计数 Δ1 且文本与旧路径逐字一致。
 */
object ChartLegendProbe {
    /** 整个 KLineChart 组合函数重新执行的次数（只在函数体第一行 +1；证明「确实重组过」）。 */
    val recompositions = java.util.concurrent.atomic.AtomicInteger()
    val tonesBuilds = java.util.concurrent.atomic.AtomicInteger()
    val ma60InkBuilds = java.util.concurrent.atomic.AtomicInteger()
    val mainLegendBuilds = java.util.concurrent.atomic.AtomicInteger()
    val subLegendBuilds = java.util.concurrent.atomic.AtomicInteger()
    val volLegendBuilds = java.util.concurrent.atomic.AtomicInteger()
    fun reset() {
        recompositions.set(0); tonesBuilds.set(0); ma60InkBuilds.set(0)
        mainLegendBuilds.set(0); subLegendBuilds.set(0); volLegendBuilds.set(0)
    }
    fun snapshot(): Map<String, Int> = linkedMapOf(
        "recompositions" to recompositions.get(),
        "tones" to tonesBuilds.get(), "ma60Ink" to ma60InkBuilds.get(),
        "mainLegend" to mainLegendBuilds.get(), "subLegend" to subLegendBuilds.get(),
        "volLegend" to volLegendBuilds.get(),
    )
}
