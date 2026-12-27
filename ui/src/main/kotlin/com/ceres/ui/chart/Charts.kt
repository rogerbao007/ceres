package com.ceres.ui.chart

import com.ceres.data.Bar

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import com.ceres.ui.component.MarketSession
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Chart primitives for the stock app. Deliberately dependency-free (only stable Compose
 * foundation/ui graphics + text APIs) so the exact same code compiles for Android and for the
 * offscreen desktop preview renderer.
 *
 * Conventions:
 *  - prices are Double, in yuan; volumes in 手 (lots of 100 shares)
 *  - all colours are passed in by the caller (theme owns semantics)
 *  - no animation state is held here; callers feed data
 */

data class Candle(
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val label: String = "",
)

private val AxisTextStyle = TextStyle(
    fontSize = 9.sp,
    fontFamily = FontFamily.Default,
    // tabular-ish: mono spacing keeps labels from jittering between frames
    letterSpacing = 0.sp,
)

/** Nice axis bounds: returns (min, max, step). */
internal fun niceRange(minValue: Double, maxValue: Double, targetTicks: Int = 4): Triple<Double, Double, Double> {
    if (!minValue.isFinite() || !maxValue.isFinite()) return Triple(0.0, 1.0, 0.25)
    var lo = minValue
    var hi = maxValue
    if (abs(hi - lo) < 1e-9) {
        val pad = if (abs(hi) < 1e-9) 1.0 else abs(hi) * 0.05
        lo -= pad; hi += pad
    }
    val span = hi - lo
    // 步长阶梯只有一份：`ChartStyle.niceStep`（1/2/2.5/5×10^n）。
    // 这里原来是同一套逻辑的第二份实现，今天数值一致纯属侥幸 —— 改一处另一处会静默分叉。
    val step = niceStep(span / targetTicks)
    val niceLo = floor(lo / step) * step
    val niceHi = ceil(hi / step) * step
    return Triple(niceLo, niceHi, step)
}

private fun DrawScope.drawLabel(tm: TextMeasurer, text: String, color: Color, x: Float, y: Float) {
    val layout = tm.measure(AnnotatedString(text), AxisTextStyle.copy(color = color))
    drawText(layout, topLeft = Offset(x, y))
}

/** Straight polyline through the points. 241 intraday samples don't need cubic smoothing, and the
 *  curve would otherwise overshoot 最高/最低, making the chart disagree with the header numbers. */
internal fun buildPolylinePath(points: List<Offset>, close: Boolean, baseline: Float): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points[0].x, points[0].y)
    for (i in 1 until points.size) path.lineTo(points[i].x, points[i].y)
    if (close && points.isNotEmpty()) {
        path.lineTo(points.last().x, baseline)
        path.lineTo(points.first().x, baseline)
        path.close()
    }
    return path
}

/** Smooth (monotone-ish) cubic path through the points — used by sparklines. */
internal fun buildSmoothPath(points: List<Offset>, close: Boolean, baseline: Float): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points[0].x, points[0].y)
    if (points.size == 1) {
        path.lineTo(points[0].x, points[0].y)
    } else {
        for (i in 0 until points.size - 1) {
            val p0 = points[i]
            val p1 = points[i + 1]
            val midX = (p0.x + p1.x) / 2f
            path.cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
        }
    }
    if (close) {
        path.lineTo(points.last().x, baseline)
        path.lineTo(points.first().x, baseline)
        path.close()
    }
    return path
}

/**
 * 与 [buildSmoothPath] **同一条曲线**，但点来自两个 `FloatArray`。
 *
 * 为什么要有它（R10R-04）：sparkline 每帧都在画，而 `List<Offset>` 的装箱/分配是每帧成本。
 * 缓存期把点直接算进 `FloatArray`，绘制期只 `drawPath` 现成路径，零分配。
 * 曲线公式与 [buildSmoothPath] 逐行一致（midX 控制点 + cubicTo），所以视觉不变。
 */
internal fun buildSmoothPathArray(
    xs: FloatArray,
    ys: FloatArray,
    n: Int,
    close: Boolean,
    baseline: Float,
): Path {
    val path = Path()
    if (n <= 0) return path
    path.moveTo(xs[0], ys[0])
    if (n == 1) {
        path.lineTo(xs[0], ys[0])
    } else {
        for (i in 0 until n - 1) {
            val midX = (xs[i] + xs[i + 1]) / 2f
            path.cubicTo(midX, ys[i], midX, ys[i + 1], xs[i + 1], ys[i + 1])
        }
    }
    if (close) {
        path.lineTo(xs[n - 1], baseline)
        path.lineTo(xs[0], baseline)
        path.close()
    }
    return path
}

/**
 * Watchlist row sparkline: filled area + line, no axes.
 * [values] oldest → newest.
 *
 * 抽稀（1.9.6）：一行的 sparkline 只有 58×28dp（≈160×77px @2.75），而分时数据是 240 点 ——
 * 平均每个像素塞 1.5 个点，多出来的点除了让每帧的 Path 更长之外没有任何视觉收益。
 * 所以在**绘制时**按目标宽度抽稀（见 [sparkSample]），数据本身不动：
 * 数据源（`state.repo.trends()` 的缓存、`SparkProbe` 的断言、别的页面用同一份 List）
 * 都还拿到完整的 240 点，不会因为画得小就改变语义。
 */
@Composable
fun Sparkline(
    values: List<Double>,
    lineColor: Color,
    fillColor: Color,
    modifier: Modifier = Modifier,
    strokeWidth: Float = 1.4f,
    baselineAsFirst: Boolean = false,

    positions: List<Float>? = null,

    emptyNote: String = "暂无走势",
) {
    // 1.9.7：滚动中走"冻结"绘制路径 —— 抽稀、直线段、不画渐变。
    // 点数是 12→16 调过的：12 点时折角明显（26→12 的锯齿在 159px 宽上肉眼可见），

    //
    // 1.10.x（R10R-04，2026-12-22 实测）：**几何全部挪到 `drawWithCache` 的构建期**。
    // 原来每次 draw 都 `sparkSample(...).map{}` 建两个 `List<Offset>`、再在冻结分支 new 一个 `Path`：
    // 一屏 10–20 行 sparkline × 60fps ⇒ 每秒 1–5 千个 List、上万 Offset、上千 Path。
    // 现在缓存键 = (values, positions, size, strokeWidth, lineColor/fillColor)：尺寸/数据变了才重建，
    // 滚动、重绘、冻结切换都只 `drawPath` 已建好的路径 —— 绘制期零分配。
    // 冻结与否仍在 **draw 阶段**读 `ScrollFreeze.frozen`（读快照只失效绘制，不触发重组）。
    //
    // 无障碍/自动化都要能区分「没数据」与「数据陈旧」——两者画出来都是同一条虚线，

    val described = if (values.size < 2) emptyNote else "走势"
    // 占位虚线的 PathEffect 原来是**每帧**新建（draw 里 `PathEffect.dashPathEffect(floatArrayOf(3f,3f))`）：

    val placeholderDash = remember { PathEffect.dashPathEffect(floatArrayOf(3f, 3f)) }
    // 渐变画笔同理：`Brush.verticalGradient(colors)` 的起止是 0..∞（与尺寸无关），可以按颜色 remember；
    // 原来在 draw 里每帧新建，一行一个 Sparkline、一屏 15–20 行就是 15–20 次 Brush+Shader 分配。
    val areaBrush = remember(fillColor) { Brush.verticalGradient(listOf(fillColor, Color.Transparent)) }
    val plot = modifier
        .semantics { contentDescription = described }
        .drawWithCache {
            // ---- 构建期（尺寸/数据变化时才跑一次）----
            val w = size.width
            val h = size.height
            // 还没有真实分时数据：画一条极淡的基准线占位，而不是留白或伪造一条曲线
            if (values.size < 2) {
                return@drawWithCache onDrawBehind {
                    val y = size.height / 2f
                    drawLine(
                        color = lineColor.copy(alpha = 0.16f),
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1f,
                        pathEffect = placeholderDash,
                    )
                }
            }
            // 几何全部交给 [buildSparkPaths]（内部按 16 点包络建冻结路径、按抽稀点建曲线/面积）。
            val paths = buildSparkPaths(values, positions, w, h, strokeWidth)
            val frozenStroke = Stroke(width = strokeWidth * 0.85f, cap = StrokeCap.Round)
            val normalStroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
            // ---- 绘制期：只挑路径 + drawPath ----
            onDrawBehind {
                val built = paths ?: return@onDrawBehind
                if (com.ceres.ui.perf.ScrollFreeze.frozen) {
                    val t0 = System.nanoTime()
                    drawPath(built.frozen, color = lineColor, style = frozenStroke)
                    com.ceres.ui.perf.ScrollFreeze.countFrozen(System.nanoTime() - t0)
                } else {
                    com.ceres.ui.perf.ScrollFreeze.countFull()
                    drawPath(built.area, brush = areaBrush)
                    drawPath(built.line, color = lineColor, style = normalStroke)
                }
            }
        }
    androidx.compose.foundation.layout.Spacer(plot)
}

/**
 * 一条 sparkline 的三条路径（构建期算好，绘制期只 `drawPath`）。
 *
 * [frozen] 是**冻结路径**（滚动中用）：16 点包络 + 直线段，口径与 1.9.7 的
 * `sparkSample(values, 16, positions)` 逐点一致 —— 不是"从全量点里隔几个抽一个"。
 * 这两者的区别在 n 较小时才会露出来：159px 宽时全量抽稀是 26 点，
 * `n / 16` 取整 = 1，隔 1 点抽 1 点等于**没抽**（26 个直线段），既比旧版贵，
 * 也丢掉了"按桶留 min/max 包络"的语义（尖峰可能恰好落在被跳过的点上）。
 */
internal class SparkPaths(val frozen: Path, val area: Path, val line: Path)

/**
 * 算 sparkline 的冻结/曲线/面积三条路径；`values.size < 2` 返回 null（调用方画占位虚线）。
 *
 * 坐标系与 `Sparkline` 内的构建期一致：上下 8% 内边距、`coerceIn(inset, h - inset)` 裁剪。
 */
internal fun buildSparkPaths(
    values: List<Double>,
    positions: List<Float>?,
    w: Float,
    h: Float,
    strokeWidth: Float,
): SparkPaths? {
    if (values.size < 2 || w <= 0f || h <= 0f) return null
    val lo = values.min()
    val hi = values.max()
    val span = (hi - lo).takeIf { it > 1e-9 } ?: 1.0
    // 上下留 8% 内边距：否则「最高点就在第一根」的序列（指数开盘即最高）会把折线压在卡片顶边上，
    // 看起来像一条贴顶的直线，覆盖的渐变也会被裁成一块方色块。
    val padY = h * 0.08f
    val usable = h - padY * 2f
    val inset = strokeWidth
    fun yOf(v: Double): Float = (padY + (usable * (1.0 - (v - lo) / span)).toFloat()).coerceIn(inset, h - inset)

    // 每 6px 一个采样点就够（再密也画不出差别）：159px 宽 → 约 26 点，
    // 上下限 12/64 兼顾「很窄的指数卡」和「整宽的债详情走势」。
    val target = (w / 6f).toInt().coerceIn(12, 64)
    val sampled = sparkSample(values, target, positions)
    val n = sampled.size
    // 点坐标直接落在两个 FloatArray 上（不再建 List<Offset>）：
    // clip 也在这里做掉，绘制期不做任何逐点运算。
    val px = FloatArray(n)
    val py = FloatArray(n)
    for (k in 0 until n) {
        px[k] = w * sampled[k].first
        py[k] = yOf(sampled[k].second)
    }
    // 冻结路径：**16 点包络**（与旧实现同一个采样函数、同一个 target=16），然后连直线。
    // 为什么不用 px/py 隔点抽：见 [SparkPaths] 的注释（n/16 在 n≈26 时等于没抽）。
    val frozenSample = sparkSample(values, 16, positions)
    val frozenPath = Path().apply {
        frozenSample.forEachIndexed { k, p ->
            val x = w * p.first
            val y = yOf(p.second)
            if (k == 0) moveTo(x, y) else lineTo(x, y)
        }
    }
    return SparkPaths(
        frozen = frozenPath,
        area = buildSmoothPathArray(px, py, n, close = true, baseline = h),
        line = buildSmoothPathArray(px, py, n, close = false, baseline = h),
    )
}

private fun trimNumber(v: Double, step: Double): String =
    if (step >= 1.0) fixed(v, 0) else fixed(v, 2)

/**
 * 把 [values] 抽稀到约 [target] 个点，返回 `(x 位置 0..1, 值)`。
 *
 * 为什么不是等距取样：等距取样每隔 k 个点抽一个，正好会漏掉尖峰和坑
 * （分时的最高点常常只出现在一两根上），58dp 的小图上一条被抹平的红线看起来就像"这只票今天很平"。
 * 这里按桶保留**每桶的最小值和最大值**（按原始先后次序输出），几何上等价于"把区间包络住"，
 * 像素级看不出与全量曲线的差别，但点数只有原来的 1/7。
 *
 * [target] 太小时（< 6）直接返回首尾两点，避免桶数算成 0。
 */
internal fun sparkSample(values: List<Double>, target: Int): List<Pair<Float, Double>> {
    val n = values.size
    if (n <= 2) return values.mapIndexed { i, v -> (if (n <= 1) 0f else i / (n - 1f)) to v }
    if (target >= n) return values.mapIndexed { i, v -> i / (n - 1f) to v }
    if (target < 6) return listOf(0f to values.first(), 1f to values.last())
    // 每桶吐 2 个点（min/max），所以桶数取 target/2 - 1，首尾各留一个位置。
    val buckets = (target / 2 - 1).coerceAtLeast(2)
    val out = ArrayList<Pair<Float, Double>>(target + 2)
    out.add(0f to values[0])
    for (b in 0 until buckets) {
        val s = 1 + b * (n - 2) / buckets
        val e = 1 + (b + 1) * (n - 2) / buckets
        if (e <= s) continue
        var iMin = s
        var iMax = s
        for (i in s until e) {
            if (values[i] < values[iMin]) iMin = i
            if (values[i] > values[iMax]) iMax = i
        }
        // 桶内先出现的先画，曲线不会因为"min 在前还是 max 在前"而出现自交
        val first = minOf(iMin, iMax)
        val second = maxOf(iMin, iMax)
        out.add(first / (n - 1f) to values[first])
        if (second != first) out.add(second / (n - 1f) to values[second])
    }
    out.add(1f to values[n - 1])
    return out
}


internal fun sparkSample(
    values: List<Double>,
    target: Int,
    positions: List<Float>?,
): List<Pair<Float, Double>> {
    val n = values.size
    if (positions == null || positions.size != n) return sparkSample(values, target)
    if (n <= 2) return values.mapIndexed { i, v -> positions[i] to v }
    if (target >= n) return values.mapIndexed { i, v -> positions[i] to v }
    if (target < 6) return listOf(positions.first() to values.first(), positions.last() to values.last())
    val buckets = (target / 2 - 1).coerceAtLeast(2)
    val out = ArrayList<Pair<Float, Double>>(target + 2)
    for (b in 0 until buckets) {
        val lo = b.toFloat() / buckets
        val hi = (b + 1).toFloat() / buckets
        var iMin = -1
        var iMax = -1
        for (i in 0 until n) {
            val x = positions[i]
            // 末点归到最后一个桶，避免 (x == 1f) 被 hi 排除掉
            if (x < lo || (x >= hi && !(b == buckets - 1 && x <= 1f))) continue
            if (iMin < 0 || values[i] < values[iMin]) iMin = i
            if (iMax < 0 || values[i] > values[iMax]) iMax = i
        }
        if (iMin < 0) continue
        val first = minOf(iMin, iMax)
        val second = maxOf(iMin, iMax)
        out.add(positions[first] to values[first])
        if (second != first) out.add(positions[second] to values[second])
    }
    if (out.size < 2) return values.mapIndexed { i, v -> positions[i] to v }
    return out
}

internal fun movingAverage(values: List<Double>, period: Int): List<Double?> {
    if (period <= 0) return values.map { null }
    val out = ArrayList<Double?>(values.size)
    var sum = 0.0
    for (i in values.indices) {
        sum += values[i]
        if (i >= period) sum -= values[i - period]
        out.add(if (i >= period - 1) sum / period else null)
    }
    return out
}

/**
 * Market-session dial borrowed from Ceres's landing hero: a 270° arc split into
 * pre / regular / after segments with a needle marking "now".
 * [progress] 0..1 across the whole session window, [segments] fractions of pre/regular/after.
 */
@Composable
fun MarketDial(
    progress: Float,
    segments: List<Float> = listOf(0.08f, 0.70f, 0.22f),
    trackColor: Color,
    activeColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier,
    /**
     * 是否处于交易时段。null = 自己按交易所时钟判断（MarketSession）；
     * 这样调用方不传也能拿到正确的休市表现，不必为了一个表盘再改行情页。
     */
    closed: Boolean? = null,
    center: @Composable () -> Unit = {},
) {
    /*
     * 休市时原来的画法（进度环按分档上色 + 指针钉在开盘/收盘两端）会让人觉得「还在交易、
     * 只是刚好走到头」：周末也会看到一个 100% 的亮环（tdx 报的就是这条）。
     * 休市改成：进度环整段用 trackColor 那档（浅色≈outlineVariant），指针干脆不画，
     * 只留中间那行「休市 / 已收盘」。
     */
    val isClosed = closed ?: !MarketSession.now().isOpen
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = size.minDimension * 0.055f
            val pad = stroke
            val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
            val startAngle = 135f
            val sweepTotal = 270f
            drawArc(
                color = trackColor, startAngle = startAngle, sweepAngle = sweepTotal,
                useCenter = false, topLeft = Offset(pad, pad), size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            var acc = 0f
            segments.forEachIndexed { i, seg ->
                val sweep = sweepTotal * seg
                drawArc(
                    color = when {
                        isClosed -> trackColor
                        i == 1 -> accentColor.copy(alpha = 0.35f)
                        else -> activeColor.copy(alpha = 0.18f)
                    },
                    startAngle = startAngle + sweepTotal * acc,
                    sweepAngle = sweep - 2f,
                    useCenter = false,
                    topLeft = Offset(pad, pad), size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                acc += seg
            }
            if (isClosed) return@Canvas
            val angle = startAngle + sweepTotal * progress.coerceIn(0f, 1f)
            val radians = Math.toRadians(angle.toDouble())
            val cx = size.width / 2f
            val cy = size.height / 2f
            val rOuter = size.minDimension / 2f - stroke * 0.2f
            val rInner = size.minDimension / 2f - stroke * 2.4f
            drawLine(
                color = accentColor,
                start = Offset(cx + (rInner * kotlin.math.cos(radians)).toFloat(), cy + (rInner * kotlin.math.sin(radians)).toFloat()),
                end = Offset(cx + (rOuter * kotlin.math.cos(radians)).toFloat(), cy + (rOuter * kotlin.math.sin(radians)).toFloat()),
                strokeWidth = stroke * 0.5f, cap = StrokeCap.Round,
            )
        }
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize(),
            contentAlignment = androidx.compose.ui.Alignment.Center,
        ) { center() }
    }
}


internal fun visibleBuckets(buckets: List<Pair<String, Int>>): List<Pair<String, Int>> =
    buckets.filter { it.second >= 0 }

/** 比例条的一段：`(原始 color 下标, 宽度, 起点 x)`。抽成纯函数是为了让门能钉住"颜色不错位"。 */
internal fun bucketSegments(
    buckets: List<Pair<String, Int>>,
    width: Float,
): List<Triple<Int, Float, Float>> {
    val total = visibleBuckets(buckets).sumOf { it.second }.coerceAtLeast(1)
    var x = 0f
    val out = ArrayList<Triple<Int, Float, Float>>(buckets.size)
    buckets.forEachIndexed { i, pair ->
        if (pair.second < 0) return@forEachIndexed
        val w = width * pair.second / total.toFloat()
        if (w > 0f) out += Triple(i, w, x)
        x += w
    }
    return out
}

/**
 * 涨跌分布: a single stacked bar from 跌停 → 跌 → 平 → 涨 → 涨停 plus optional tick labels.
 */
@Composable
fun HeatDistribution(
    buckets: List<Pair<String, Int>>, // label to count, ordered
    colors: List<Color>,
    modifier: Modifier = Modifier,
    corner: Float = 6f,
) {
    Canvas(modifier) {
        // **负数不是"很小的一段"**：`Breadth.limitUp/limitDown` 用 -1 表示未知
        // （`data/src/main/kotlin/com/ceres/data/Model.kt:450-471`）。直接加进分母会让
        // 「5382 涨 + 181 跌 + 13 平 + (-1) + (-1)」算出 5574，段宽也带负号——
        // 靠下面 `if (w > 0f)` 才没画出来，属"看起来没错、其实总量已经错了"。
        // 所以这里先剔掉未知项：它既不出段，也不进分母（剩下四段按真实家数比例铺满）。
        val segs = bucketSegments(buckets, size.width)
        segs.forEach { (idx, w, x) ->
            drawRect(
                color = colors.getOrElse(idx) { Color.Gray },
                topLeft = Offset(x, 0f),
                size = Size(w, size.height),
            )
        }
    }
}

// 2026-12-13 删除 `pctLabel(value, base)`：全库零引用（"定义了却没人调"= 假装接线），
// 而它正是清单②要消灭的那种裸算。分时右轴的百分比现在直接走 `pctChange(..., PREV_CLOSE)`。
internal fun priceLabel(value: Double): String = fixed(value, 2)

internal fun roundTo1(v: Double): Double = (v * 10).roundToInt() / 10.0

/** Rect helper kept for crosshair/future pan gestures. */
internal fun DrawScope.horizontalLine(color: Color, y: Float, w: Float, stroke: Float = 1f) =
    drawLine(color, Offset(0f, y), Offset(w, y), strokeWidth = stroke)

internal fun Rect.midY(): Float = top + height / 2f

// ─────────────────────────────────────────────────────────── 画线（仅全屏 K 线）


enum class DrawKind(val label: String) {
    /** 水平线：长按落点，取该处价格，横跨全宽。 */
    HLINE("水平线"),

    /** 趋势线：两次点击连一条线，端点吸附到最近的收盘/影线。 */
    TREND("趋势线"),

    /** 文字标注：点一下写短句（≤[Drawings.MAX_TEXT] 字）。 */
    TEXT("文字"),
}


data class DrawPoint(val index: Int, val price: Double)

/** 一条已经画好的图形。`id` 只用于选中/删除，单调递增。 */
sealed interface Drawing {
    val id: Long

    data class HLine(override val id: Long, val price: Double) : Drawing

    data class Trend(override val id: Long, val a: DrawPoint, val b: DrawPoint) : Drawing

    data class Note(override val id: Long, val at: DrawPoint, val text: String) : Drawing
}

/**
 * 画线的纯函数层：坐标换算走查、吸附、命中、撤销栈。
 *
 * 全部是纯函数（无 Compose、无时间、无 IO），所以能被 `DrawingsProbe` 直接测——
 * 触屏交互在离屏渲染里点不到，能自动验的只有这一层。
 */
object Drawings {


    const val MAX_TEXT = 12

    /** 新图形的 id：比现有最大 id 大 1（删掉中间那条也不会复用 id）。 */
    fun nextId(existing: List<Drawing>): Long = (existing.maxOfOrNull { it.id } ?: 0L) + 1L

    /** 文字规范化：去首尾空白、截到 [MAX_TEXT] 字；空串返回 null（不允许落一条空标注）。 */
    fun clampNote(raw: String): String? = raw.trim().take(MAX_TEXT).ifEmpty { null }


    fun snapPrice(bars: List<Bar>, index: Int, price: Double, toleranceRatio: Double = 0.005): Double {
        val bar = bars.getOrNull(index) ?: return price
        val nearest = listOf(bar.close, bar.high, bar.low)
            .minByOrNull { v: Double -> kotlin.math.abs(v - price) } ?: return price
        val base = bar.close.takeIf { it.isFinite() && it > 0.0 } ?: return price
        return if (kotlin.math.abs(nearest - price) <= base * toleranceRatio) nearest else price
    }

    /** 像素 x → K 线序号（相对整条 bars，不是窗口内下标）。 */
    fun indexAt(x: Float, plotW: Float, visible: Int, start: Int, barCount: Int): Int {
        if (barCount <= 0) return 0
        if (plotW <= 0f || visible <= 0) return start.coerceIn(0, barCount - 1)
        val slot = plotW / visible
        val rel = (x / slot).toInt()
        // 夹到**可见窗口**而不是整条序列：窗口外的序号画出来根本看不见，

        val lo = start.coerceIn(0, barCount - 1)
        val hi = (start + visible - 1).coerceIn(lo, barCount - 1)
        return (start + rel).coerceIn(lo, hi)
    }

    /** 像素 y → 价格。与 [yAt] 必须互为往返（探针钉住）。 */
    fun priceAt(y: Float, lo: Double, hi: Double, plotH: Float): Double {
        if (plotH <= 0f) return lo
        val span = hi - lo
        if (!span.isFinite() || span <= 1e-9) return lo
        return hi - (y / plotH).toDouble() * span
    }

    /** 价格 → 像素 y。与 [priceAt] 共用同一套线性映射。 */
    fun yAt(price: Double, lo: Double, hi: Double, plotH: Float): Float {
        val span = hi - lo
        if (!span.isFinite() || span <= 1e-9) return plotH / 2f
        return (plotH * (1.0 - (price - lo) / span)).toFloat()
    }

    /**
     * 水平线的价格标签。
     *
     * 口径：价格单位是**元**（`Units` 的口径约定），A 股 2 位小数。
     * 这里不走 `String.format`（绘制路径上每帧调用，见 `ChartStyle.fixed` 的注释），
     * 但**精度**必须与 `Units` 的元口径一致，所以固定 2 位。
     */
    fun labelText(price: Double): String =
        if (!price.isFinite()) "--" else fixed(price, 2)

    /** 撤销一条：删掉最后画的（栈语义，不区分类型）。 */
    fun undo(list: List<Drawing>): List<Drawing> = if (list.isEmpty()) list else list.dropLast(1)

    /** 删掉指定一条（选中后点删除）。 */
    fun remove(list: List<Drawing>, id: Long): List<Drawing> = list.filterNot { it.id == id }

    /**
     * 命中测试：点到哪条图形上（返回最近的一条）。
     *
     * 判定是对「已经算好像素」的几何做的 —— 传进来的 `xOf`/`yOf` 把序号/价格映射到像素，
     * 这样命中判定与绘制用的是**同一套映射**（不要在两边各写一份换算）。
     */
    fun hitTest(
        list: List<Drawing>,
        tapX: Float,
        tapY: Float,
        xOf: (Int) -> Float,
        yOf: (Double) -> Float,
        slop: Float,
    ): Drawing? {
        var best: Drawing? = null
        var bestDist = slop
        list.forEach { d ->
            val dist = when (d) {
                // 水平线：只看纵向距离（它横跨全宽）
                is Drawing.HLine -> kotlin.math.abs(tapY - yOf(d.price))
                is Drawing.Trend -> {
                    val x1 = xOf(d.a.index); val y1 = yOf(d.a.price)
                    val x2 = xOf(d.b.index); val y2 = yOf(d.b.price)
                    distanceToSegment(tapX, tapY, x1, y1, x2, y2)
                }
                is Drawing.Note -> {
                    val x = xOf(d.at.index); val y = yOf(d.at.price)
                    kotlin.math.hypot(tapX - x, tapY - y)
                }
            }
            if (dist <= bestDist) {
                bestDist = dist
                best = d
            }
        }
        return best
    }

    /** 点到线段的距离（趋势线命中判定）。 */
    private fun distanceToSegment(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val len2 = dx * dx + dy * dy
        if (len2 <= 1e-6f) return kotlin.math.hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / len2).coerceIn(0f, 1f)
        return kotlin.math.hypot(px - (x1 + t * dx), py - (y1 + t * dy))
    }
}
