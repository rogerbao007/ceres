package com.ceres.ui.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.Pal
import com.ceres.ui.theme.StockPalette
import kotlin.math.abs

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 开屏页的**纯视觉**部分，放在 ui 模块的理由：
//   1. 它要能在 Compose Desktop 上出截图（`:preview`），否则我没法给你看效果、
//      也没法在改配色后一分钟内自查；app 模块的代码进不了预览器。
//   2. 时间轴（1500ms/250ms）属于平台行为，留在 app 侧的 SplashScreen.kt；
//      这里只接受一个 0..1 的 progress —— 谁驱动它都行，预览器直接给常量。
//

//   · 「开屏页面的图标我觉得还是前一版好」→ AppMark 回到 1.5.0 的 3×3 热力图 + 白折线
//     （1.6.0 那版 24 块 + 金属金点是桌面图标，不再进开屏）；
//   · 「想要背景从黑色变成热力图这样一个动画」→ 不再是斜向扫入，而是**整体渐显 + 由暗到亮**：
//     每块从纯黑插值到目标色，alpha 0→1，只有 1 个 float 在变（见 Treemap.kt 的 reveal 语义）。
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 开屏底色：与暗色主题的 background 同值，避免开屏→首屏出现色差。 */
val SplashBlack = Color(0xFF0B0C0E)

/**
 * 一整屏开屏画面：纯黑底 → 当日板块热力图由暗到亮渐显（峰值 alpha 0.62，再压一层 40% 黑）
 * → 居中 96dp 图标。
 *
 * @param progress 0..1 的全局进度。0.68 对应 1020ms（背景亮足），1.0 对应 1500ms。
 *   逐块的显影延迟按「距中心的距离」解析式算出（中心先亮、外圈随后，但不是方向性扫入），
 *   所以**没有任何逐块动画对象**，一帧只有一个 float 在变。
 */
@Composable
fun SplashStage(
    progress: Float,
    tiles: List<Pair<Double, Color>> = emptyList(),
    /**
     * 真实快照的涨跌幅（%）。调用方（`SplashHost`）从本地库 `cachedQuotes` 里取上次收盘的
     * 自选 + 指数，交给这里按 `pal.up/down` 上色 —— **这才是"当日热力图逐渐显现"**。
     * 空 = 本地库还没有快照（首次安装/清过缓存），退回装饰块（不表达涨跌）。
     */
    pcts: List<Double> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val pal = Pal.current

    //  · tiles 非空 = 调用方给了真实快照（板块涨跌 → `pal.up/pal.down`，与热力图页同一套色阶）；
    //  · tiles 为空 = 冷启动时本地库还没有板块快照（`MarketRepository` 只有 cachedQuotes，
    //    没有 cachedBoards），此时画**装饰性块面**：同一色系的 accent 蓝灰、五档明暗，
    //    只表达"这是一张热力图的形态"，**不表达任何涨跌**。

    val blocks = remember(pal, tiles, pcts) {
        when {
            tiles.isNotEmpty() -> tiles
            pcts.isNotEmpty() -> pcts.map { pct ->
                // 与自选/热力图同一套色阶（涨红跌绿，深浅按幅度），不做额外的"好看"处理。
                // **第一个元素是 squarify 的面积权重，不是涨跌幅** —— 这里曾直接把 pct 当权重，
                // 负值/近零值让碎块尺寸失控（截图里整屏只有 5 块巨砖）。面积按 |涨跌幅| 给一个
                // 温和的 0.7~1.5 区间：波动大的板块块略大，视觉上像热力图，但不改变颜色语义。
                val base = when {
                    pct > 0.05 -> pal.up
                    pct < -0.05 -> pal.down
                    else -> pal.flat
                }
                val k = (kotlin.math.abs(pct) / 6.0).coerceIn(0.0, 1.0)
                val weight = 0.7 + 0.8 * k
                weight to base.copy(alpha = 0.35f + 0.55f * k.toFloat())
            }
            else -> decorativeTiles(pal)
        }
    }
    val iconT = (progress / 0.10f).coerceIn(0f, 1f)

    Box(
        modifier
            .fillMaxSize()
            .graphicsLayer { alpha = 1f },
        contentAlignment = Alignment.Center,
    ) {
        // 背景热力图：从纯黑渐显 + 由暗到亮。reveal 是 lambda，逐帧只在绘制期读。
        TreemapBackdrop(
            tiles = blocks,
            reveal = { ((progress - 0.04f) / 0.68f).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxSize(),
            gutterDp = 1.5f,
            maxAlpha = 0.62f,
            stagger = 0.30f,
        )
        // 整体压暗一层：让"背景"退到图标后面（0.40 是实测：0.22 时红绿墙盖住图标，
        // 0.62 又回到"看不出分布"）。
        Canvas(Modifier.fillMaxSize()) {
            drawRect(SplashBlack.copy(alpha = 0.30f))
        }
        Canvas(
            Modifier
                .align(Alignment.Center)
                .size(96.dp)      // 少了 size 就是 0×0：画布退化成一个点，图标根本不出现（1.7.0 踩过）
                .graphicsLayer {
                    val s = 0.92f + 0.08f * iconT
                    scaleX = s
                    scaleY = s
                    alpha = iconT
                },
        ) {
            drawAppMark(size.width, pal)
        }
    }
}


/**
 * 无数据时的装饰块：**不含涨跌语义**。
 *
 * 12 个块面（每个再切 2~3 份，共 32 块），权重按固定伪随机序列，颜色只有一个色相
 * —— accent 往 surface 里混出的蓝灰，五档明暗（1.00/0.72/0.52/0.36/0.24）。
 * 视觉上是"一张热力图的骨架"，看不出红涨绿跌，也就不会被读成假行情。
 */
private fun decorativeTiles(pal: StockPalette): List<Pair<Double, Color>> {
    val base = pal.accent
    val tiers = floatArrayOf(1.00f, 0.72f, 0.52f, 0.36f, 0.24f)
    // 固定权重（不要用 Random：同一台机器两次冷启动的构图必须一致，否则像加载失败）
    val weights = doubleArrayOf(
        1.9, 1.4, 1.1, 0.9, 1.7, 1.2, 0.8, 1.5, 1.0, 0.7, 1.3, 1.6,
        0.6, 1.2, 0.9, 1.4, 0.8, 1.1, 1.7, 0.7, 1.3, 0.9, 1.0, 1.5,
        0.8, 1.2, 1.1, 0.6, 1.4, 0.9, 1.3, 1.0,
    )
    return weights.mapIndexed { i, w ->
        val t = tiers[(i * 7 + i / 3) % tiers.size]
        // 明暗档 = 往黑里插值，保证 32 块有层次但不出现第二个色相
        ((w * 1_000_000.0) to androidx.compose.ui.graphics.lerp(Color.Black, base, 0.22f + 0.60f * t))
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// AppMark = 图标 v5（1.9.4）：与桌面图标**同一份几何**，不再各画一套。
// 来源 tools/icon_v5.py --kotlin（那个脚本才是唯一来源，这里只是它吐出来的常量）。

// 坐标全部按 108×108 视口写死，`drawAppMark(侧边 px)` 里乘 k = 侧边/108。
// ─────────────────────────────────────────────────────────────────────────────────────────────


private val MarkCells = listOf(
    Color(0xFFA23024), Color(0xFF1B4330), Color(0xFF89221C),
    Color(0xFF5E1714), Color(0xFF992A1F), Color(0xFF2D6448),
    Color(0xFF481310), Color(0xFF751E19), Color(0xFF1C3A2C),
)


private val MarkLine = listOf(
    -4.00f to 69.36f, 10.85f to 69.36f, 13.59f to 70.30f, 14.96f to 70.20f,
    16.33f to 68.85f, 17.70f to 66.53f, 20.44f to 63.05f, 21.35f to 62.67f,
    22.72f to 62.95f, 24.55f to 63.70f, 25.46f to 64.38f, 26.37f to 64.48f,
    27.74f to 65.17f, 28.66f to 65.12f, 29.57f to 64.79f, 30.03f to 64.30f,
    33.68f to 59.45f, 35.05f to 57.94f, 35.51f to 57.73f, 35.96f to 57.76f,
    36.42f to 58.10f, 37.79f to 60.75f, 41.90f to 71.84f, 42.81f to 73.08f,
    43.27f to 73.06f, 43.73f to 72.75f, 45.55f to 69.69f, 48.29f to 63.19f,
    50.58f to 58.86f, 51.49f to 57.64f, 52.86f to 56.40f, 56.05f to 54.35f,
    56.97f to 53.35f, 57.88f to 52.14f, 58.34f to 51.17f, 58.79f to 50.74f,
    71.58f to 50.05f, 73.41f to 51.90f, 73.86f to 51.89f, 75.69f to 50.59f,
    77.97f to 48.45f, 78.89f to 47.84f, 79.34f to 47.90f, 80.71f to 49.80f,
    82.08f to 52.54f, 84.82f to 59.37f, 85.74f to 61.23f, 86.19f to 61.84f,
    87.11f to 62.14f, 87.56f to 61.95f, 88.47f to 60.29f, 89.84f to 56.71f,
    91.67f to 49.35f, 92.58f to 46.75f, 93.95f to 43.67f, 94.41f to 42.80f,
    94.87f to 42.40f, 95.78f to 41.91f, 96.69f to 41.88f, 97.15f to 41.67f,
    112.00f to 41.67f,
)

private const val MARK_LINE_W = 3.73f       // 3.45%
private const val MARK_SEAM_W = 0.74f       // 竖分隔线宽
private const val MARK_CELL = 36f           // 108 / 3

/**
 * 折线的几何缓存：开屏是逐帧动画，每次 `draw` 都 new `Path()` + `Stroke()` 等于每帧多次分配，
 * 120Hz 上就是每秒几百次。尺寸只有 96dp（开屏）/44dp（我的页、关于页）两三种，
 * 按 px 边长整数化做 key 缓存即可（绘制只在主线程，不需要锁）。
 */
private class MarkGeometry(
    val path: androidx.compose.ui.graphics.Path,
    val plate: androidx.compose.ui.graphics.Path,
    val line: androidx.compose.ui.graphics.drawscope.Stroke,
    /** 9 个格子的纵向渐变（图标里每格都是 top×1.06 → bottom×0.94，不是纯色）。 */
    val cells: List<Color>,
)

private val markGeometries = HashMap<Int, MarkGeometry>()

/** 全高乘性明度阶（1.00 → 0.887，即 0.94/1.06）；按 px 边长缓存，避免每帧新建 shader。 */
private val markShadeBrushes = HashMap<Int, Brush>()
private fun markShadeBrush(side: Float): Brush {
    val key = side.toInt()
    markShadeBrushes[key]?.let { return it }
    val b = Brush.verticalGradient(
        colors = listOf(Color.White, Color(0xFFE2E2E2)),   // 0xE2/0xFF = 0.887
        startY = 0f,
        endY = side,
    )
    if (markShadeBrushes.size > 8) markShadeBrushes.clear()
    markShadeBrushes[key] = b
    return b
}

/** 图标背景的纵向明度阶：与 tools/icon_v5.py 的 SHADE_TOP/SHADE_BOT 一致（乘性，不是插值）。 */
private fun shade(c: Color, f: Float) = Color(
    red = (c.red * f).coerceIn(0f, 1f),
    green = (c.green * f).coerceIn(0f, 1f),
    blue = (c.blue * f).coerceIn(0f, 1f),
    alpha = 1f,
)

private fun markGeometry(side: Float): MarkGeometry {
    val key = side.toInt()
    markGeometries[key]?.let { return it }
    val k = side / 108f
    val path = androidx.compose.ui.graphics.Path().apply {
        MarkLine.forEachIndexed { i, (x, y) ->
            if (i == 0) moveTo(x * k, y * k) else lineTo(x * k, y * k)
        }
    }
    val plate = androidx.compose.ui.graphics.Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                left = 0f, top = 0f, right = side, bottom = side,
                cornerRadius = CornerRadius(side * 0.235f),
            )
        )
    }
    val g = MarkGeometry(
        path = path,
        plate = plate,
        line = androidx.compose.ui.graphics.drawscope.Stroke(
            width = MARK_LINE_W * k,
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
            join = androidx.compose.ui.graphics.StrokeJoin.Round,
        ),
        // 明度阶只在**纵向**变化（1.06 → 0.94），9 个格子的差别只是底色不同 —— 所以不必给每格
        // 建一个 gradient shader（每帧 9 个 shader 对象）。做法：格子画成纯色（底色先乘 1.06），
        // 再盖一层 **一次** 的全高 multiply 渐变（1.00 → 0.887 = 0.94/1.06），视觉上等价。
        // （lead 提的「一次多色 verticalGradient」在这里不成立：colorStops 只能纵向排，而 9 格
        //   是 3×3 各自不同底色，横向必须变。乘性覆盖层才是这个几何下的"一次"。）
        cells = MarkCells.map { c -> shade(c, 1.06f) },
    )
    if (markGeometries.size > 8) markGeometries.clear()   // 只防御，正常永远到不了
    markGeometries[key] = g
    return g
}

/**
 * 画一枚 App 标记到当前画布的左上方 `side` 见方区域。与桌面图标同一份几何：
 * 圆角方形（0.235）满铺 3×3 热力图 + 2 条竖分隔 + 贯穿白折线（无游标、无点位）。
 *
 * @param side 侧边长（px）。
 * @param simplified 小尺寸（< 40dp）时跳过 0.74 单位的竖分隔线（44dp 下只有 0.3dp，画出来是灰雾），
 *   色块照常满铺 —— v5 的格子本来就是满幅的，不存在旧版"内缩 62/108 漏边"的问题。
 */
@Suppress("UNUSED_PARAMETER")
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawAppMark(
    side: Float,
    pal: StockPalette,
    simplified: Boolean = false,
) {
    val k = side / 108f
    val geo = markGeometry(side)
    // 圆角裁剪只能用 canvas.clipPath（Compose 1.7 的 DrawScope 只有 clipRect，没有 clipPath）
    drawIntoCanvas { canvas ->
        canvas.save()
        canvas.clipPath(geo.plate, androidx.compose.ui.graphics.ClipOp.Intersect)
        drawRect(color = SplashBlack, topLeft = Offset.Zero, size = Size(side, side))
        // ① 3×3 色块：满铺，格子之间只靠 0.74 单位的细分隔线分家（与图标一致）
        geo.cells.forEachIndexed { i, color ->
            val col = i % 3
            val row = i / 3
            drawRect(
                color = color,
                topLeft = Offset(col * MARK_CELL * k, row * MARK_CELL * k),
                size = Size(MARK_CELL * k, MARK_CELL * k),
            )
        }
        // 单次乘性明度阶：把 9 个 cell 的 gradient 收成 1 个 shader / 1 次 draw
        drawRect(
            brush = markShadeBrush(side),
            topLeft = Offset.Zero,
            size = Size(side, side),
            blendMode = androidx.compose.ui.graphics.BlendMode.Multiply,
        )
        if (!simplified) {
            val seam = MARK_SEAM_W * k
            listOf(MARK_CELL, MARK_CELL * 2f).forEach { x ->
                drawRect(
                    color = Color(0xFF0E1014),
                    topLeft = Offset(x * k - seam / 2f, 0f),
                    size = Size(seam, side),
                )
            }
        }

        drawPath(path = geo.path, color = Color(0xFFFAFAFC), style = geo.line)
        canvas.restore()
    }
}

/**
 * App 标记（v5）：与桌面图标一致。
 * 用在：开屏页中央（96dp）、我的页头像（44dp）、关于页图标（44dp）。
 */
@Composable
fun AppMark(modifier: Modifier = Modifier, simplified: Boolean = false) {
    val pal = Pal.current
    Canvas(modifier) {
        drawAppMark(size.width, pal, simplified)
    }
}
