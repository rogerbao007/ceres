package com.ceres.ui.chart

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * 图表排版常量与绘制小工具。字号/间距是按 1080x2400（density 2.75）实测定的：
 * 9sp ≈ 25px，是「能读清最小号数字」的下限；再小在 1080p 上会糊成一团。
 */

/** 坐标轴数字：9sp + tabular（tnum），避免逐帧跳动。 */
internal val AxisStyle = TextStyle(
    fontSize = 9.sp,
    fontFamily = FontFamily.Default,
    letterSpacing = 0.sp,
    fontFeatureSettings = "tnum",
)


internal val ZeroTickStyle = AxisStyle.copy(fontWeight = FontWeight.SemiBold)

/** 图例数字/名称：9.5sp。 */
internal val LegendStyle = AxisStyle.copy(fontSize = 9.5.sp)

internal val LegendFontSize: TextUnit = 9.5.sp

/** 「漂亮」刻度步长：1/2/2.5/5×10^n。 */
internal fun niceStep(raw: Double): Double {
    if (!raw.isFinite() || raw <= 0.0) return 1.0
    val mag = 10.0.pow(floor(log10(raw)))
    val norm = raw / mag
    val mult = when {
        norm <= 1.0 -> 1.0
        norm <= 2.0 -> 2.0
        norm <= 2.5 -> 2.5
        norm <= 5.0 -> 5.0
        else -> 10.0
    }
    return mult * mag
}

/** 刻度文字精度跟着步长走：步长 ≥1 不带小数，≥0.1 一位，其余两位/三位。 */
internal fun axisDecimals(step: Double): Int = when {
    !step.isFinite() || step <= 0.0 -> 2
    step >= 10.0 -> 0
    step >= 1.0 -> 1
    step >= 0.1 -> 2
    step >= 0.01 -> 3
    else -> 4
}

/**
 * 刻度文字。
 *
 * 为什么不用 `String.format`：它在绘制路径里（每帧每个刻度调一次），内部要建 Formatter +
 * 解析格式串，实测比重写整数算法慢一个数量级；`String.format` 还会命中 locale 分支。
 * 这里按「乘 10^n 取整再拼字符串」手写，位数由 [axisDecimals] 决定。
 */
internal fun formatTick(value: Double, step: Double): String = fixed(value, axisDecimals(step))

/**
 * 手写定点格式（等价 `String.format("%.${decimals}f", v)`），只为一件事：绘制路径里不建 Formatter。
 *
 * 不用 StringBuilder / 正则 / NumberFormat，靠整数除模拼串；非有限值退回 "--"。
 */

internal fun groupThousands(v: Long): String {
    val neg = v < 0
    val digits = kotlin.math.abs(v).toString()
    val sb = StringBuilder(digits.length + digits.length / 3 + 1)
    for ((idx, ch) in digits.withIndex()) {
        if (idx > 0 && (digits.length - idx) % 3 == 0) sb.append(',')
        sb.append(ch)
    }
    return if (neg) "-${sb}" else sb.toString()
}

/**
 * 量纲适配：图表参数里是字符串（`"手"`/`"股"`，来自 `VolumeUnit.zh`），格式化函数吃枚举。
 *
 * 只此一处做这个映射：绘图代码里各写一个 `if (unit == "股")` 迟早在某条腿上写反
 * （C-4，2026-11-27 把 `formatVol` 与 `formatVolume` 合成一个，这里只剩单位翻译）。
 */
internal fun volumeUnitOf(label: String): com.ceres.data.VolumeUnit =
    if (label.startsWith("股")) com.ceres.data.VolumeUnit.SHARES else com.ceres.data.VolumeUnit.HANDS

internal fun fixed(value: Double, decimals: Int): String {
    if (!value.isFinite()) return "--"
    val d = decimals.coerceIn(0, 4)
    var pow = 1L
    repeat(d) { pow *= 10 }
    val neg = value < 0
    // +0.5 的四舍五入对负数要朝零走，所以先取绝对值再判断符号
    val scaled = kotlin.math.abs(value) * pow + 0.5
    if (scaled >= Long.MAX_VALUE.toDouble()) return "--"
    val n = scaled.toLong()
    if (d == 0) return if (neg) "-$n" else "$n"
    val int = n / pow
    val frac = n % pow
    var fracStr = frac.toString()
    if (fracStr.length < d) fracStr = "0".repeat(d - fracStr.length) + fracStr
    return buildString(8) {
        if (neg) append('-')
        append(int)
        append('.')
        append(fracStr)
    }
}

/** 带符号百分比文字（`+1.23%` / `-0.45%`），绘制路径里替代 `String.format("%+.2f%%")`。 */
internal fun pctText(pct: Double): String {
    val body = fixed(kotlin.math.abs(pct), 2)
    return if (pct >= 0) "+$body%" else "-$body%"
}

/**
 * A-09：绘制期文本布局缓存。
 *
 * 问题：每次 draw（每帧、每根刻度、每个九转数字、每个十字气泡）都 `tm.measure(AnnotatedString(
 * text), style.copy(color = color))` —— 新建 AnnotatedString + 新建 TextStyle + 查 `TextMeasurer`
 * 的 8 条 LRU（一屏 60 根 K 线 + 刻度 + 九转 + 图例，单帧唯一 layout 数远超 8）→ 未命中就重建
 * Paragraph，全屏重算；即使命中，字符串/样式对象的分配仍每帧发生。
 *
 * 方案：按「测量器实例」持有两级 HashMap：`TextStyle → (文本 → TextLayoutResult)`。
 *  - `tinted(base, color)` 把 `style.copy(color=…)` 也缓存（粉笔色只随主题/桩变化，是个有界集合）；
 *  - 命中时零分配（HashMap 查 key 用文本的 equals/hashCode，不建对象）；未命中才调 measurer
 *    （保留 measurer 自身的 LRU 容错），并记一次 `measureMisses` 供探针断言；
 *  - 键上限（样式 ≤ 24 种、每种 ≤ 96 条）超了**整表清空**（与 `CachedNumText` 同策略，天然防泄漏，
 *    不维护 LRU 顺序）；同一 `TextMeasurer` 在组合里 `remember(tm)` 持有，离开页面即随 GC 回收。
 *  - 带 span 的 AnnotatedString 不进缓存（原样走 measurer），只缓存纯文本 —— 本文件所有
 *    `AnnotatedString("…")` 均是纯文本。
 *
 * 正确性边界：布局只取决于（文本、样式、measurer 的字体解析器/密度）；这些变了 measurer 就是新实例
 * （`rememberTextMeasurer`）。主题切换改颜色 → `tinted` 给新颜色键，不会串旧色。
 */
internal class ChartTextCache(val measurer: TextMeasurer) {
    private val byStyle = HashMap<TextStyle, HashMap<String, TextLayoutResult>>()
    private val tints = HashMap<TextStyle, HashMap<Color, TextStyle>>()

    /** `style.copy(color = color)` 的缓存版（同一 (style,color) 永远返回同一引用）。 */
    fun tinted(base: TextStyle, color: Color): TextStyle {
        val m = tints.getOrPut(base) { HashMap(4) }
        return m.getOrPut(color) {
            ChartDrawMeasureProbe.styleCopies.incrementAndGet()
            base.copy(color = color)
        }
    }

    fun measure(text: String, style: TextStyle): TextLayoutResult {
        val m = byStyle[style]
        val hit = m?.get(text)
        if (hit != null) {
            ChartDrawMeasureProbe.measureHits.incrementAndGet()
            return hit
        }
        ChartDrawMeasureProbe.measureMisses.incrementAndGet()
        if (byStyle.size > MAX_STYLES) {
            byStyle.clear()
            ChartDrawMeasureProbe.cacheClears.incrementAndGet()
        }
        val bucket = byStyle.getOrPut(style) { HashMap() }
        if (bucket.size > MAX_PER_STYLE) {
            bucket.clear()
            ChartDrawMeasureProbe.cacheClears.incrementAndGet()
        }
        val layout = measurer.measure(AnnotatedString(text), style)
        bucket[text] = layout
        return layout
    }

    /** 带 span 的文本不进缓存（原样转发）；纯文本走 [measure]。 */
    fun measure(text: AnnotatedString, style: TextStyle): TextLayoutResult =
        if (text.spanStyles.isEmpty() && text.paragraphStyles.isEmpty()) measure(text.text, style)
        else measurer.measure(text, style)

    private companion object {
        const val MAX_STYLES = 24
        const val MAX_PER_STYLE = 96
    }
}

/**
 * A-09 计数探针：绘制期文本测量的命中/未命中/样式副本分配。
 * 判据（ChartDrawMeasureProbe）：同一张 K 线图渲染两帧（第二帧不换数据、不拖十字）→
 * 第二帧 `measureMisses == 0`（静态帧不再新建任何 layout），`measureHits > 0`；
 * 拖动十字（换 index）→ 只有新文本未命中；`styleCopies` 在第二帧 == 0。
 */
object ChartDrawMeasureProbe {
    val measureMisses = java.util.concurrent.atomic.AtomicInteger()
    val measureHits = java.util.concurrent.atomic.AtomicInteger()
    val styleCopies = java.util.concurrent.atomic.AtomicInteger()
    val cacheClears = java.util.concurrent.atomic.AtomicInteger()
    fun reset() {
        measureMisses.set(0); measureHits.set(0); styleCopies.set(0); cacheClears.set(0)
    }
    fun snapshot(): Map<String, Int> = linkedMapOf(
        "measureMisses" to measureMisses.get(),
        "measureHits" to measureHits.get(),
        "styleCopies" to styleCopies.get(),
        "cacheClears" to cacheClears.get(),
    )
}

/** 右对齐画在 x 处的标签；[x] 是标签的右边界。 */
internal fun DrawScope.drawLabelRight(
    texts: ChartTextCache,
    text: String,
    color: Color,
    x: Float,
    centerY: Float,
    style: TextStyle = AxisStyle,
) {
    val layout = texts.measure(text, texts.tinted(style, color))
    drawText(layout, topLeft = Offset(x - layout.size.width, centerY - layout.size.height / 2f))
}

/** 左对齐画在 x 处的标签。 */
internal fun DrawScope.drawLabelLeft(
    texts: ChartTextCache,
    text: String,
    color: Color,
    x: Float,
    centerY: Float,
    style: TextStyle = AxisStyle,
) {
    val layout = texts.measure(text, texts.tinted(style, color))
    drawText(layout, topLeft = Offset(x, centerY - layout.size.height / 2f))
}

internal fun DrawScope.labelWidth(texts: ChartTextCache, text: String, style: TextStyle = AxisStyle): Float =
    texts.measure(text, style).size.width.toFloat()

/** 标签纵向夹紧：首末刻度贴着边时不能被裁掉一半。 */
internal fun clampLabelY(centerY: Float, labelH: Float, top: Float, bottom: Float): Float {
    val half = labelH / 2f
    return (centerY - half).coerceIn(top, (bottom - labelH).coerceAtLeast(top)) + half
}

/** 把 Bar.date 拆成「日 + 时刻」两部分，认得下面几种真实出现过的格式。 */
internal data class BarStamp(val day: String, val time: String)


internal fun parseStamp(raw: String): BarStamp? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    if (s.length >= 10 && s[4] == '-' && s[7] == '-') {
        val time = if (s.length >= 16 && (s[10] == ' ' || s[10] == 'T')) s.substring(11, 16) else ""
        return BarStamp(s.substring(0, 10), time)
    }
    if (s.length >= 8 && s.all { it.isDigit() }) {
        val day = "${s.substring(0, 4)}-${s.substring(4, 6)}-${s.substring(6, 8)}"
        val time = if (s.length >= 12) "${s.substring(8, 10)}:${s.substring(10, 12)}" else ""
        return BarStamp(day, time)
    }
    if (s.length == 5 && s[2] == '-') return BarStamp(s, "")   // 只有月日（mock 一日内分时）
    if (s.length == 7 && s[4] == '-') return BarStamp(s, "")   // 只有年月（月K干净数据）
    return null
}

/**
 * 横轴标签：必须跟周期匹配，否则 60 分图上会显示成一串日期、月K显示成日。
 * 分钟线给 HH:mm（跨天那一条补 MM-DD）；日/周给 MM-DD（跨年那条补年）；月K给 YYYY-MM。
 * prev 用来判断「跨天/跨年」，传上一条标签的解析结果。
 */
internal fun axisLabel(raw: String, klt: Int, prev: BarStamp?): String {
    val st = parseStamp(raw) ?: return raw.take(5)
    val minute = klt in 1..100
    val monthK = klt == 103
    val day = st.day
    val ymd = day.length == 10
    if (monthK) return if (ymd) day.substring(0, 7) else day
    if (minute) {
        if (st.time.isEmpty()) return if (ymd) day.substring(5) else day
        val newDay = prev == null || prev.day != day
        return when {
            !ymd -> "${st.time}"
            newDay -> "${day.substring(5)} ${st.time}"
            else -> st.time
        }
    }
    if (!ymd) return day
    val crossedYear = prev?.day?.take(4) != null && prev.day.take(4) != day.take(4)
    return if (crossedYear) day else day.substring(5)
}

/** K 线日期标签瘦身：2026-11-21 → 11-21，2026-11 → 2026-11，其它原样。 */
internal fun shortDate(raw: String): String {
    val s = raw.trim()
    if (s.isEmpty()) return s
    return when {
        s.length >= 19 -> s.substring(5, 10)      // "2026-11-21 14:00:00" → 11-21
        s.length >= 16 -> s.substring(5, 10)      // "2026-11-21 14:00"    → 11-21
        s.length == 10 -> s.substring(5)          // "2026-11-21"          → 11-21
        s.length == 7 -> s                        // "2026-11"
        else -> s
    }
}

/** 竖线：主图/副图共用同一套 x 位置，保证网格对齐。 */
internal fun DrawScope.vGrid(color: Color, xs: List<Float>, top: Float, bottom: Float, stroke: Float = 1f) {
    xs.forEach { x -> drawLine(color, Offset(x, top), Offset(x, bottom), strokeWidth = stroke) }
}

/**
 * 网格底纹：主网格之间再垫一层极淡的次级网格 + 交替行底纹（zebra）。
 *
 * 为什么要它：只有主刻度线时，深色背景上的 K 线区像一块黑玻璃，读数找不到参照。
 * 同花顺/通达信都是一层主网格 + 一层更淡的细分网格。这里次级网格取主网格的 40% 透明度，
 * 竖线放在列的四分之一处（12.5/37.5/62.5/87.5%），正好避开 25/50/75% 的主竖线，不会叠成一条。
 *
 * zebra 用 axisColor（正文色）的 2.8%：深色主题下是极淡提亮、浅色主题下是极淡压暗，
 * 一个色同时适配两套主题，不用再往图表里传主题色。
 */

internal fun chartGridLight(gridColor: Color): Boolean = gridColor.luminance() > 0.5f

internal fun chartGridMajor(gridColor: Color, light: Boolean): Color =
    if (light) Color(0xFF8A929C).copy(alpha = 0.55f) else gridColor

internal fun chartGridMinor(axisColor: Color, light: Boolean): Color =
    if (light) Color(0xFF8A929C).copy(alpha = 0.30f) else axisColor.copy(alpha = 0.16f)

/** 十字光标点亮时网格要退场（否则虚线跟网格线糊成一片）：浅色直接压到 0.12 一档，深色按比例压。 */
internal fun fadedGrid(c: Color, light: Boolean, crossOn: Boolean): Color =
    if (!crossOn) c else c.copy(alpha = if (light) 0.12f else c.alpha * 0.40f)

/** 斑马纹：浅色下用中性灰而不是 axisColor（axis 在浅色是深灰，铺满整行会发脏）。 */
internal fun zebraTone(axisColor: Color, light: Boolean, alpha: Float): Color =
    if (light) Color(0xFF8A929C).copy(alpha = alpha * 0.55f) else axisColor.copy(alpha = alpha)



internal fun chartLineInk(c: Color, light: Boolean): Color =
    if (!light) c else androidx.compose.ui.graphics.lerp(c, InkBlack, 0.34f)

internal fun chartAxisInk(axisColor: Color, gridColor: Color): Color =
    if (!chartGridLight(gridColor)) axisColor else darkenToContrast(axisColor, bgLuminance = 0.90f)

/** 逐档乘暗直到对比度达标；浅色卡底亮度取 #F2F4F6 ≈ 0.90。 */
private fun darkenToContrast(c: Color, bgLuminance: Float, target: Float = 4.6f): Color {
    // 允许的最大文字亮度：(bg + 0.05) / target - 0.05
    val allowed = (bgLuminance + 0.05f) / target - 0.05f
    if (c.luminance() <= allowed) return c
    var k = 1f
    for (step in 0 until 24) {
        k *= 0.92f
        val out = Color(c.red * k, c.green * k, c.blue * k, c.alpha)
        if (out.luminance() <= allowed) return out
    }
    return Color.Black.copy(alpha = c.alpha)
}

/**
 * 压在「胶囊」上的反色墨：胶囊底色分深浅（深色侧 axisColor 是亮灰、浅色侧是压暗过的深灰，
 * 涨跌色则饱和），写死黑或白必有一半场景读不清。判据只看底色亮度，
 * 与 [chartAxisInk] 那套「往卡底拉对比」无关——这里对的是胶囊自己的底色。
 */
internal fun pillInk(bg: Color): Color =
    if (bg.luminance() > 0.5f) Color(0xFF0E1013) else Color(0xFFF4F6F8)

/** 混墨用的近黑（比纯黑柔和，压暗后仍看得出原来的色相）。 */
private val InkBlack = Color(0xFF0F1114)

/**
 * 图例「文字」的墨色：线本身必须保持品牌色（MA5 橙、MA10 蓝…线是数据语义，改色会串味），
 * 但同一串颜色当 9.5sp 小字压在浅色卡底上只有 1.7~2.9:1，读不清（tdx 审计过）。
 * 折中做法：线用原色，图例文字把原色往近黑混一档，混到与浅色卡底 ≥4.6:1 为止。
 * 深色侧直接返回原色——深色背景上这些亮色本来就是高对比。
 */
internal fun chartTextInk(c: Color, light: Boolean, bgLuminance: Float = 0.853f, target: Float = 4.6f): Color {
    if (!light) return c
    return mixUntilReadable(c, bgLuminance, target)
}

/** 九转 1..8 这类「要弱一档但不能弱到读不出」的文字：固定混 35% 近黑，再配 alpha 使用。 */
internal fun chartTdInk(c: Color, light: Boolean): Color =
    if (!light) c else lerp(c, InkBlack, 0.35f)

private fun mixUntilReadable(c: Color, bgLuminance: Float, target: Float): Color {
    val allowed = (bgLuminance + 0.05f) / target - 0.05f
    if (c.luminance() <= allowed) return c
    var t = 0.30f
    while (t <= 0.95f) {
        val out = lerp(c, InkBlack, t)
        if (out.luminance() <= allowed) return out
        t += 0.05f
    }
    return InkBlack.copy(alpha = c.alpha)
}

internal fun DrawScope.drawGridBackdrop(
    axisColor: Color,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    hDiv: Int = 4,
    vDiv: Int = 4,
    zebraAlpha: Float = 0.045f,
    subAlpha: Float = 0.16f,
    /** 斑马纹开关：只显示二三十根时每条带子会很宽，变成大色块，这种时候关掉更干净。 */
    zebra: Boolean = true,
    /** 浅色主题一套色（调用方用 chartGridLight(gridColor) 算好传进来）。 */
    light: Boolean = false,
    /** 十字光标点亮时网格退场。 */
    crossOn: Boolean = false,
) {
    if (right <= left || bottom <= top) return
    // 交替行底纹：先铺，后面所有线都画在它上面
    val band = (bottom - top) / hDiv
    for (i in 0 until hDiv) {
        if (zebra && i % 2 == 1) {
            drawRect(
                color = fadedGrid(zebraTone(axisColor, light, zebraAlpha), light, crossOn),
                topLeft = Offset(left, top + band * i),
                size = Size(right - left, band),
            )
        }
    }
    // 次级横线（主刻度线由各 pane 自己画）。
    // 用 axisColor 的低 alpha 而不是「gridColor 再打折」：gridColor 本身已经贴近背景色，
    // 再乘 0.4 在近黑底上等于隐身（实测与背景只差 7 级 RGB，肉眼看不见）。
    val sub = fadedGrid(
        if (light) chartGridMinor(axisColor, true) else axisColor.copy(alpha = subAlpha),
        light, crossOn,
    )
    val hair = 1f * density
    for (i in 1 until hDiv) {
        val y = top + band * i
        drawLine(sub, Offset(left, y), Offset(right, y), strokeWidth = hair)
    }
    // 次级竖线：列的四分之一处，避开主竖网格
    for (i in 0 until vDiv) {
        val x = left + (right - left) * (i + 0.5f) / vDiv
        drawLine(sub, Offset(x, top), Offset(x, bottom), strokeWidth = hair)
    }
}

/**
 * 折线 Path 池。
 *
 * 拖动/缩放时每一帧都要重建 6~12 条折线（MA5/10/20/60、BOLL 三轨、量均线、副图 3 条、S/R），
 * 每帧 new 一堆 Path 会把 native 对象丢给 GC，120Hz 下就是每秒上千次分配。
 * 池子按调用顺序发牌并 reset，**调用方拿到后必须立即 drawPath，不能跨帧持有**。
 */
internal class PathPool(private val size: Int = 16) {
    private val items = Array(size) { androidx.compose.ui.graphics.Path() }
    private var cursor = 0
    fun next(): androidx.compose.ui.graphics.Path {
        val path = items[cursor]
        cursor = (cursor + 1) % items.size
        path.reset()
        return path
    }
}

/**
 * 折线路径：null 处断线（不是 0），保证暖机期不会画出一条掉到零轴的假线。
 * 传入 [pool] 就复用池里的 Path（每帧零分配），不传则新分配（一次性建图时用）。
 */
internal fun polylinePath(
    values: List<Double?>,
    xAt: (Int) -> Float,
    yAt: (Double) -> Float,
    pool: PathPool? = null,
): androidx.compose.ui.graphics.Path {
    val path = pool?.next() ?: androidx.compose.ui.graphics.Path()
    var started = false
    values.forEachIndexed { i, v ->
        if (v == null || !v.isFinite()) {
            started = false
            return@forEachIndexed
        }
        val x = xAt(i)
        val y = yAt(v)
        if (!started) {
            path.moveTo(x, y)
            started = true
        } else {
            path.lineTo(x, y)
        }
    }
    return path
}

/** 数值范围（含 5% 余量）→ (lo, hi, step)，用于副图纵轴。 */
/**
 * 零轴指标（MACD/VOL/OBV）的纵轴范围要不要把 0 塞进来。
 *
 * 为什么不是无条件塞：OBV / 极端行情里数值可能整体在 1e8 这种量级上（离 0 几十个身位），
 * 硬把 0 拉进范围会把刻度从 50 变成 1000，柱子挤成一条线 —— 那时"零轴"反而没意义。
 * 判据：0 离数据不超过两个身位（span）才算"附近"，这时把 0 纳入既保证零轴可见、又不会压扁细节。
 * MACD 是两条 EMA 的差，几乎永远满足这个条件，所以「MACD 没有零轴」被彻底修掉。
 */
internal fun shouldIncludeZero(min: Double, max: Double): Boolean {
    if (!min.isFinite() || !max.isFinite()) return false
    if (min <= 0.0 && 0.0 <= max) return true
    val span = (max - min).takeIf { it > 1e-12 } ?: return true
    return kotlin.math.min(kotlin.math.abs(min), kotlin.math.abs(max)) <= span * 2.0
}

internal fun valueRange(values: List<Double?>, targetTicks: Int = 2, pad: Double = 0.06): Triple<Double, Double, Double> {
    val finite = values.filterNotNull().filter { it.isFinite() }
    if (finite.isEmpty()) return Triple(0.0, 1.0, 0.5)
    var lo = finite.min()
    var hi = finite.max()
    if (abs(hi - lo) < 1e-9) {
        val d = if (abs(hi) < 1e-9) 1.0 else abs(hi) * 0.1
        lo -= d
        hi += d
    } else {
        val d = (hi - lo) * pad
        lo -= d
        hi += d
    }
    return niceRange(lo, hi, targetTicks)
}

/**
 * 长按等待：超时返回按下点（或其最新位置），抬手 / 被消费 / 另一指按下 / **移出 slop** 返回 null。
 *
 * 为什么不用 foundation 的 `awaitLongPressOrCancellation`：Compose 1.7.3 的实现只认抬手、被消费、
 * 出界、超时，**手指移动不会取消长按**（查其字节码，协程内没有 touchSlop 比较）。于是只要
 * `onCrosshair != null`（十字光标默认开启），一次快速横向拖动会被它吞到抬手才返回 null，落进
 * 下面「抬手=取消」分支直接 return —— 平移/缩放永远不触发。这里补上「移出 slop 即取消」，
 * 让调用方回到 ③ 的平移循环；长按成立之后再移动仍走十字分支（行为不变）。
 */
private suspend fun AwaitPointerEventScope.awaitLongPressOrCancelOnMove(
    down: PointerInputChange,
    touchSlop: Float,
): PointerInputChange? {
    var latest = down
    var canceled = false
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val ev = awaitPointerEvent()
            if (ev.changes.any { it.id != down.id && it.changedToDown() }) {
                canceled = true
                return@withTimeoutOrNull Unit
            }
            val ch = ev.changes.firstOrNull { it.id == down.id }
            if (ch == null || !ch.pressed || ch.isConsumed) {
                canceled = true
                return@withTimeoutOrNull Unit
            }
            if ((ch.position - down.position).getDistance() > touchSlop) {
                canceled = true
                return@withTimeoutOrNull Unit
            }
            latest = ch
        }
        @Suppress("UNREACHABLE_CODE") Unit
    }
    return if (canceled) null else latest
}

/**
 * 图表手势：单指横向拖动 = 平移，双指捏合 = 缩放，双击 = 复位。
 *
 * 为什么自己写而不用 detectTransformGestures：那个函数在判定为「拖动」后会把事件全吃掉，
 * 图表外面套着 LazyColumn，手指竖向划过图表就会变成「页面滚不动」；这里先看主轴，
 * 竖向意图明确时直接 return，把事件让给外层滚动，只有横向过了 slop 才 consume。
 *
 * [onPan] 收到的是像素位移（向右为正），[onZoom] 收到的是相对上一帧的距离倍数。
 */
internal suspend fun PointerInputScope.chartGestures(
    onPan: (dx: Float) -> Unit,
    onZoom: (factor: Float) -> Unit,
    onDoubleTap: () -> Unit = {},

    onCrosshair: ((Offset?) -> Unit)? = null,
    /**
     * 画线的落点：长按（[DrawKind.HLINE]）或轻点（趋势线/文字）时回调**画布坐标**。
     *
     * 为什么复用同一个手势循环：图表上叠第二个 `pointerInput` 必然互相抢事件
     * （1.9.8 的切票热区就是这么打过架的）。这里只加两个可选分支：
     * 传了 `onLongPressAt` 时长按优先于十字光标；传了 `onTapAt` 时轻点会被回调，
     * 并且**不再计入双击判定**（否则"点两下画趋势线"会被判成双击复位）。
     */
    onLongPressAt: ((Offset) -> Unit)? = null,
    onTapAt: ((Offset) -> Unit)? = null,
) {
    // 双击判定要跨手势（两次抬手之间），所以放在 awaitEachGesture 外面
    var lastTapUp = 0L
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startTime = down.uptimeMillis
        var lastTime = startTime
        var lastX = down.position.x
        var lastY = down.position.y
        var lastDist = 0f
        var horizontal = false
        var moved = false

        // 轻点/双击：拖动过、或按住的太久都不算轻点
        fun tap(at: Long) {
            if (moved || at - startTime >= 250) return
            if (onTapAt != null) {
                // 画线/选中模式：轻点只回调，不参与双击判定
                onTapAt(down.position)
                return
            }
            if (at - lastTapUp < 300) {
                onDoubleTap()
                lastTapUp = 0L
            } else {
                lastTapUp = at
            }
        }

        // ① 长按优先：它是「手指几乎不动」的分支，必须先于平移/缩放抢到事件
        if (onCrosshair != null || onLongPressAt != null) {
            val lp = awaitLongPressOrCancelOnMove(down, viewConfiguration.touchSlop)
            if (lp != null && onLongPressAt != null) {
                // 画线落点：抬手才定稿（按住时手指常会微动，先落点会画错位）
                lp.consume()
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    ch.consume()
                    if (!ch.pressed) break
                }
                onLongPressAt(lp.position)
                return@awaitEachGesture
            }
            if (lp != null) {
                onCrosshair?.invoke(lp.position)
                lp.consume()
                var pos = lp.position
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    ch.consume()
                    if (!ch.pressed) break
                    if (ch.position != pos) {
                        pos = ch.position
                        onCrosshair?.invoke(pos)
                    }
                }
                onCrosshair?.invoke(null)
                return@awaitEachGesture
            }
            // ② 长按没成立：抬手了就是轻点（awaitLongPressOrCancellation 已经把 up 吃掉了，
            //    下面的循环等不到它，必须在这里判定，否则双击复位会失效）
            val up = currentEvent.changes.firstOrNull { it.id == down.id }
            if (up == null || !up.pressed) {
                if (up != null && (up.position - down.position).getDistance() < viewConfiguration.touchSlop) {
                    lastTime = up.uptimeMillis
                    tap(lastTime)
                }
                return@awaitEachGesture
            }
        }

        // ③ 平移 / 缩放
        while (true) {
            val event = awaitPointerEvent()
            // PointerEvent 本身没有时间戳，时间在 change 上
            event.changes.firstOrNull()?.let { lastTime = it.uptimeMillis }
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break
            if (pressed.size >= 2) {
                val d = (pressed[0].position - pressed[1].position).getDistance()
                if (lastDist > 0f && d > 0f && abs(d - lastDist) > 0.5f) {
                    onZoom(d / lastDist)
                    pressed.forEach { it.consume() }
                    moved = true
                }
                lastDist = d
                horizontal = true
            } else {
                lastDist = 0f
                val change = pressed.first()
                val dx = change.position.x - lastX
                val dy = change.position.y - lastY
                if (!horizontal) {
                    // 主轴判定：横向过了 slop 才接管，竖向过了 slop 就放手让页面滚
                    if (abs(dx) > 6f * density && abs(dx) > abs(dy)) horizontal = true
                    else if (abs(dy) > 6f * density) return@awaitEachGesture
                }
                if (horizontal && dx != 0f) {
                    onPan(dx)
                    change.consume()
                    moved = true
                }
                lastX = change.position.x
                lastY = change.position.y
            }
        }
        tap(lastTime)
    }
}

/**
 * 竖网格的柱距：按「每根柱子占多少像素」挑一个整数根数的步长，缩放后自动变密/变疏。
 *
 * 为什么不是按像素等分：竖线落在蜡烛之间会显得错位，同花顺的竖网格永远压在 K 线上。
 * 取 1/2/5/10/20/40/… 这种能被整除的步长，缩放时是「台阶式」变密，不会出现半根柱子的线。
 */
internal fun gridStepBars(visibleBars: Int, plotWidthPx: Float, density: Float): Int {
    if (visibleBars <= 0) return 1
    // 目标格宽 ≈ 46dp：1080 宽手机上大致 6~8 格，比原来的 4 大格密，又不至于变成一把梳子。
    // 密度不跟着缩放变（同花顺/TradingView 都是这个数），变的是"一格代表几根 K 线"：
    // 60 根时一格 10 根、放大到 20 根时一格 4 根，看起来永远是同样的格宽。
    val target = 46f * density
    val cells = (plotWidthPx / target.coerceAtLeast(1f)).coerceIn(4f, 10f)
    val barsPerCell = (visibleBars / cells).coerceAtLeast(1f)
    // 步长只走"人手好读"的档位，避免出现"一格 7 根""一格 13 根"这种数不出来格
    val ladder = intArrayOf(1, 2, 3, 4, 5, 8, 10, 15, 20, 30, 40, 60, 80, 120, 160, 240)
    var step = ladder.first()
    for (v in ladder) {
        step = v
        if (v >= barsPerCell) break
    }
    return step.coerceAtLeast(1)
}


/**
 * A-05 探针计数（只读；不参与绘制）。钉「交互态按身份键记住、pointerInput 不随数据刷新重启」。
 *
 * - `klineStateCreates` / `intradayStateCreates`：窗口/十字状态 remember(identityKey…) 的初始化次数
 *   （同身份换数据实例应 Δ0；换身份应 Δ≥1）；
 * - `klinePointerStarts` / `intradayPointerStarts`：pointerInput 协程启动次数
 *   （旧写法 pointerInput(bars)/pointerInput(pts) 每 2s 重启；改后只在换身份时启动）；
 * - `crosshairEvents` 与 `lastCrosshairIndex`：长按十字回调进入次数与最近一次命中的点下标
 *   （用来验证「长按 + 新数据 + 窗口缩短」后下标仍落在新的合法区间内）。
 */
object ChartStateKeyProbe {
    val klineStateCreates = java.util.concurrent.atomic.AtomicInteger()
    val klinePointerStarts = java.util.concurrent.atomic.AtomicInteger()
    val intradayStateCreates = java.util.concurrent.atomic.AtomicInteger()
    val intradayPointerStarts = java.util.concurrent.atomic.AtomicInteger()
    val crosshairEvents = java.util.concurrent.atomic.AtomicInteger()
    @Volatile
    var lastCrosshairIndex: Int = Int.MIN_VALUE

    fun reset() {
        klineStateCreates.set(0); klinePointerStarts.set(0)
        intradayStateCreates.set(0); intradayPointerStarts.set(0)
        crosshairEvents.set(0); lastCrosshairIndex = Int.MIN_VALUE
    }

    fun snapshot(): Map<String, Int> = linkedMapOf(
        "klineStateCreates" to klineStateCreates.get(),
        "klinePointerStarts" to klinePointerStarts.get(),
        "intradayStateCreates" to intradayStateCreates.get(),
        "intradayPointerStarts" to intradayPointerStarts.get(),
        "crosshairEvents" to crosshairEvents.get(),
    )
}
