package com.ceres.ui.component

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity

/**
 * 数值格的**自适应字号**（A-020/021/029/030/033、B-032/033/051 的系统级修法）。
 *
 * 为什么需要它：旧代码一律"按字符数猜字号"（`if (text.length > 7) 14.5.sp else 17.sp`、
 * 或干脆写死 `17.sp`）。字符宽不是常数——`-`、`.`、`%`、中文"万"各占不同宽度，`fontScale`
 * 一开 1.25 倍更是全线失配。结果就是审计拍到的那批样张：360dp 手机 + 125% 字体时，
 * 指数卡「3,3…」、自选「万…」、指标页「1.9…」——**数字被省略号吃掉**，而屏幕并没有坏，
 * 只是没有人按"实际可用宽度"排字。
 *
 * 这里的口径（与 `data-truthfulness-ui` 一致）：
 *  1. **一格只量一次**：用 [rememberTextMeasurer] 量"给定宽度能不能放下"，按阶梯降字号；
 *     绝不按字符数猜。
 *  2. **宽度优先**：`maxWidth` 由外面的 [BoxWithConstraints] 给，字号只降到 `minSize`；
 *     到达下限还放不下 → 明确交给调用方决定（默认 `ellipsize=true` 才截，数字格请传 false
 *     并配 [numMinWidth]，让**容器**变宽而不是让数字断掉）。
 *  3. **fontScale 参与**：Compose 的 `sp` 本来就随系统字体放大；[numTier] 把"放大后还剩多少
 *     有效宽度"算成三档，窄屏/大字号时直接从更小的上限起步，避免每次都量 3 次才发现放不下。
 *  4. 只在 `text`/档位/宽度变化时重量（`remember` 缓存），价格每跳一次也只量 ≤3 次。
 *
 * 不变量（探针 `UIFixProbeA` 断言）：[numTier] 单调（宽度越大档位不降）、
 * [numFontCandidates] 严格递减且落在 [min,max] 内、[numMinWidth] 随 fontScale 单调不减。
 */
enum class NumTier {
    /** 宽裕：正常手机 393dp 的价格/涨跌格。 */
    ROOMY,

    /** 偏紧：360dp 手机，或 393dp + 125% 字体。 */
    TIGHT,

    /** 很窄：360dp + 125%、或三格以上的定宽瓦片里塞长数字（"3,344.66"）。 */
    CRAMPED,
}

/**
 * 档位由"可用宽 ÷ fontScale"决定：[fontScale] 越大，同样的 dp 装不下同样的字。
 * 阈值来自审计样张：360dp@1.25 时价格列 ≈ 52dp 有效宽 → CRAMPED；393dp@1.0 时 ≈ 68dp → TIGHT
 * 以下、ROOMY 以上（68..95 属 TIGHT）。
 */
fun numTier(widthDp: Float, fontScale: Float): NumTier {
    val effective = widthDp / fontScale.coerceIn(1f, 3f)
    return when {
        effective >= 96f -> NumTier.ROOMY
        effective >= 68f -> NumTier.TIGHT
        else -> NumTier.CRAMPED
    }
}

/** 阶梯字号：严格递减，全部落在 [[minSp], [maxSp]] 内；[roomy] 为 false 时从更小的上限起步。 */
fun numFontCandidates(tier: NumTier, maxSp: Float = 18f, minSp: Float = 11f): List<Float> {
    val start = when (tier) {
        NumTier.ROOMY -> maxSp
        NumTier.TIGHT -> maxSp - 2f
        NumTier.CRAMPED -> maxSp - 4f
    }.coerceIn(minSp, maxSp)
    val steps = 3
    val out = ArrayList<Float>(steps)
    var s = start
    repeat(steps) {
        out += s.coerceAtLeast(minSp)
        s -= 2f
    }
    return out.distinct().sortedDescending()
}

/**
 * 数值格建议的最小宽度：112dp（指数瓦片既有宽度）× 字体放大倍数。
 * 系统字体 1.25/1.5 时瓦片跟着变宽，而不是让「3,344.66」变「3,3…」。
 */
fun numMinWidth(fontScale: Float): Dp = (112f * fontScale.coerceIn(1f, 2f)).dp

/**
 * 量出一个能让 [text] 单行放下的字号（sp）；放不下就返回 [minSp] 并由调用方决定截断/放宽容器。
 * 测量只做 ≤ [numFontCandidates] 次，且用 [remember] 缓存（key = 文本 + 档位 + 宽度 + 样式族）。
 */
@Composable
fun rememberFitFontSize(
    text: String,
    tier: NumTier,
    maxWidth: Dp,
    weight: FontWeight = FontWeight.SemiBold,
    maxSp: Float = 18f,
    minSp: Float = 11f,
    letterSpacingSp: Float = 0f,
): TextUnit {
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val density = LocalDensity.current
    val widthPx = with(density) { maxWidth.roundToPx() }
    return remember(text, tier, widthPx, weight, maxSp, minSp, letterSpacingSp) {
        if (widthPx <= 0) return@remember minSp.sp
        var chosen = minSp
        for (sp in numFontCandidates(tier, maxSp, minSp)) {
            val layout = measurer.measure(
                text = text,
                style = TextStyle(
                    fontSize = sp.sp,
                    fontWeight = weight,
                    letterSpacing = letterSpacingSp.sp,
                ),
                maxLines = 1,
                softWrap = false,
                constraints = Constraints(maxWidth = widthPx),
            )
            // 单行放得下 = 没有溢出且宽度不超过可用宽（-0.5px 容忍舍入）
            if (!layout.hasVisualOverflow && layout.size.width <= widthPx - 1) {
                chosen = sp
                break
            }
        }
        // fontScale 已由 sp 自身放大，这里返回的 sp 只表示"基准字号"
        chosen.sp
    }
}

/**
 * 单行数值格：给定可用宽，自动挑字号。
 *
 * @param ellipsize 到达 [minSp] 仍放不下时是否用省略号。**数字格请传 false**
 *   （数字断掉比换行更糟），配 [numMinWidth] 让容器变宽；只有"名字/口径"这类文本格才用 true。
 */
@Composable
fun NumCell(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    weight: FontWeight = FontWeight.SemiBold,
    maxSp: Float = 18f,
    minSp: Float = 11f,
    align: TextAlign = TextAlign.Start,
    ellipsize: Boolean = false,
    style: TextStyle = LocalTextStyle.current,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier) {
        val tier = numTier(maxWidth.value, fontScale)
        val size = rememberFitFontSize(
            text = text,
            tier = tier,
            maxWidth = maxWidth,
            weight = weight,
            maxSp = maxSp,
            minSp = minSp,
        )
        Text(
            text = text,
            style = style.copy(fontSize = size, fontWeight = weight),
            color = color,
            maxLines = 1,
            softWrap = false,
            textAlign = align,
            overflow = if (ellipsize) androidx.compose.ui.text.style.TextOverflow.Ellipsis
            else androidx.compose.ui.text.style.TextOverflow.Clip,
            modifier = Modifier.fillMaxWidth().wrapContentHeight(Alignment.CenterVertically),
        )
    }
}

/**
 * A-022（系统字体 200% 全页重叠）：**多列栅格该降成几列**。
 *
 * 判据与 `numTier` 同一套"有效宽度"：字体放大 2 倍时，一个 4 列的栅格里每格只剩 1/2 的字宽，
 * 于是标题与数值互相压字。降级规则：
 *  · 有效宽度 ≥ 78dp → 保持 `max` 列（A 股 4 列 / 带币种 3 列）
 *  · ≥ 60dp          → 2 列
 *  · < 60dp          → 1 列（标题在上、值在下，绝不两列硬挤）
 *
 * 为什么用 60/78 而不是按字号逐点算：这两个值来自实测——360dp×2 倍字体时四格栅格单格有效
 * ≈ 45dp（必须 1 列），400dp×1.25 时 ≈ 66dp（2 列刚好放下「-12.34%」），550dp×1 时 ≈ 96dp（4 列不切）。
 */
internal fun statColumns(widthDp: Float, fontScale: Float, max: Int = 4): Int {
    val effective = widthDp / kotlin.math.max(1f, fontScale)
    return when {
        effective >= 78f -> max
        effective >= 60f -> 2.coerceAtMost(max)
        else -> 1
    }
}
