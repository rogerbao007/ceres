package com.ceres.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ceres.ui.theme.GlassKind
import com.ceres.ui.theme.MaterialLevel
import com.ceres.ui.theme.OsShapes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import com.ceres.ui.perf.ScrollFreeze
import com.ceres.ui.theme.glassSurface
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.Path

/**
 * 悬浮 dock 的「玻璃底版」预烤位图（1.9.10）。
 *
 * 为什么：perf 实测 dock 底每帧边际成本 **+4672µs**（软件光栅，240 帧 3 遍取最好，
 * 空场景固定开销 17.3ms）——来源是 `drawStickerShadow` 的 5 层同心圆角矩形、圆角 clip
 * 引发的 `saveLayer`、顶部高光与边框。这些都是**纯静态**形状，烘成一张带 alpha 的位图后
 * 运行时只剩一次 `drawImage`（没有 saveLayer，没有逐像素 blur）。
 *
 * 烘什么 / 不烘什么：
 * - 烘：5 层投影、填充色 × fillAlpha、顶部 1dp 高光、1dp 边框。
 * - **不烘 竖向压暗层**（`dockVeil`）：它的颜色是 `colorScheme.background`，主题/云雾一变就
 *   失效，而且只有 1 次 `drawRoundRect(brush)`，成本可忽略 —— 留在实时层（见 [dockVeil]）。
 * - 不烘：标签、选中胶囊、点击区域（要跟字重/主题/本地化/选中态一起变）。
 * - **alpha 必须保留**：底色是云雾位图，每帧不同；只烘自身形状与其上的渐变/投影，混色交给 Compose。
 *
 * 生成：`python3 tools/gen_dock.py`（写 `app/src/main/res/drawable-nodpi/dock_plate_*.png`，1094×234）。
 * 安装：Android 侧 `installDockPlates(context)`（app 模块），预览侧 `installDockPlatesForPreview()`。
 * **拿不到位图时自动退回实时 `glassSurface`**，所以没接线也不会坏，只是没省下那 4.7ms。
 */
fun interface DockPlateLoader {
    fun load(dark: Boolean, level: MaterialLevel): ImageBitmap?
}

object DockPlateAssets {
    var loader: DockPlateLoader? = null

    private val cache = HashMap<String, ImageBitmap?>()   // null 也缓存，避免每帧重试

    internal fun image(dark: Boolean, level: MaterialLevel): ImageBitmap? {
        val key = (if (dark) "dark" else "light") + "_" + level.name.lowercase()
        if (cache.containsKey(key)) return cache[key]
        val img = runCatching { loader?.load(dark, level) }.getOrNull()
        cache[key] = img
        return img
    }

    /** 切换主题/材质档后清缓存（loader 换了也要清）。 */
    fun invalidate() = cache.clear()
}

/** plate 位图里头/尾各留的 40px 边距（给投影），按生成器 DENSITY=2.75 折算成 14.545dp。 */
private val PlateMargin = 14.5455.dp

/**
 * 竖向压暗层：让 dock 下半截更实，避免穿底文字与导航标签叠字（"两层文字"比"看不到透明"更难看）。
 *
 * 强度是**滚动相关**的（1.9.11）：静止档 [STILL_FLOOR] 只压到「看得出有东西在动、读不出字」；
 * 一滚动就加深到 [SCROLL_FLOOR]，停手后按 [VEIL_MS] 缓回。理由一句话：**静止时透明是卖点，
 * 滚动时叠字是噪声**（滚动期内容在动，叠字会连续闪，比静止时更难读）。
 *
 * 只调这里、**不动 plate 的 fillAlpha** —— plate 是预烤位图，改它要重出六张图且已验收过。
 */
private const val VEIL_MS = 280
private const val STILL_TOP = 0.00f
private const val STILL_BOTTOM = 0.10f
private const val SCROLL_TOP = 0.48f
private const val SCROLL_BOTTOM = 0.78f

/**
 * 压暗层画刷的**纯函数**形式（A-08）：`scroll` 0=静止 1=滚动中；`bg`/`boost` 由调用方给
 * （绘制期不再回头读 composition 局部）。`dockVeil` 保留为组合期便捷入口（外部/样张仍可用）。
 */
internal fun dockVeilBrush(bg: Color, boost: Float, scroll: Float): Brush {
    val top = (STILL_TOP + (SCROLL_TOP - STILL_TOP) * scroll + boost).coerceAtMost(1f)
    val bottom = (STILL_BOTTOM + (SCROLL_BOTTOM - STILL_BOTTOM) * scroll + boost).coerceAtMost(1f)
    return Brush.verticalGradient(
        0f to bg.copy(alpha = top * 0.55f),
        0.30f to bg.copy(alpha = top),
        1f to bg.copy(alpha = bottom),
    )
}

/** 压暗层颜色（跟随主题底色）+ 强度。`scroll` 0=静止 1=滚动中。 */
@Composable
fun dockVeil(scroll: Float): Brush {
    val bg = MaterialTheme.colorScheme.background
    // 浅色底与白 fill 只差 19/255，同样的 alpha 压不出同样的比值（实测浅色幽灵 1.78 vs 深色 1.37），
    // 所以浅色档整体 +0.04。
    return dockVeilBrush(bg, dockVeilBoost(bg), scroll)
}

private fun dockVeilBoost(bg: Color): Float = if (bg.luminanceIsDark()) 0f else 0.04f

/**
 * 给悬浮 dock 的药丸加玻璃底：预烤位图（命中）+ 竖向压暗（实时）。
 * 位图缺失 → 退回 [glassSurface]（视觉等价，只是没省成本）。
 */
@Composable
fun Modifier.dockPlate(
    level: MaterialLevel,
    shape: Shape = OsShapes.card,
    cornerRadius: Dp = 18.dp,
): Modifier {
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val plate = DockPlateAssets.image(dark, if (level == MaterialLevel.OFF) MaterialLevel.STRONG else level)
    // 滚动必须真的来自状态（`rememberScrollFrozen`），不是摆设：本预览里没屏幕调用它时
    // `ScrollFreeze.frozen` 恒为 false，静止档就是它该有的样子。
    val scrolling = ScrollFreeze.frozen || ScrollFreeze.forceFrozen
    // 探针（`dock-scroll-*`）下直接给目标值：离屏渲染只有一帧，`animateFloatAsState` 停在初值 0，
    // 会让"滚动态"看起来和静止态一模一样 —— 之前踩过一次。
    // A-08：**不在组合期解包**这个动画 State。改前 `val animated by animateFloatAsState(...)` 在
    // 组合期读值 → 滚动起停的 280ms 里每帧重组 dockPlate 调用方（Dock 整条 Bar 跟着重组）。
    // 现在组合期只读 `scrolling` 布尔（起止各变一次），压暗强度在 drawBehind 里读 `animatedState.value`
    // —— 绘制期读快照状态只失效绘制，不触发重组。
    val animatedState = animateFloatAsState(
        targetValue = if (scrolling) 1f else 0f,
        animationSpec = tween(VEIL_MS, easing = FastOutSlowInEasing),
        label = "dock-veil",
    )
    val bg = MaterialTheme.colorScheme.background
    val boost = dockVeilBoost(bg)
    val r = cornerRadius
    if (plate == null) {
        // R10R-05：这里原来是 `println("DOCKPLATE: fallback …")` —— 生产代码不许留调试输出
        // （它每次重组都写一行 logcat，滚动起停的 220ms 动画期每帧重组一次 = 每帧一行）。
        return this.glassSurface(GlassKind.FloatingBar, shape, level)
    }

    // 这里乘一个系数 k。Compose 拿不到身后背景的位图，所以"透"就必然带文字影 ——

    //   65%（滑块最左）→ k = 0.86 明显透、看得见底下在动（幽灵文字也来了）
    //   94%（默认）    → k ≈ 0.976 可读优先，幽灵实测 1.36:1 达标
    //  100%           → k = 1.0 完全不透
    val k = dockPlateAlpha()
    // R10R-05：原来的 `println("DOCKPLATE: hit … k=${"%.3f".format(k)}")` 已删 ——
    // 每次重组都会 `String.format` 一个新串 + 一次 logcat 写；滚动起停动画期就是每帧一次。
    // 要排查仍然可以看探针（`dock-scroll-*` 样张）或临时在本地加日志，不要留在主干。
    return this.drawBehind {
        val m = PlateMargin.toPx()
        // 位图整体（药丸 + 四周投影边距）铺到节点外扩 m 的矩形上；等比，不拉伸变形。
        drawImage(
            image = plate,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(plate.width, plate.height),
            dstOffset = IntOffset(-m.roundToInt(), -m.roundToInt()),
            dstSize = IntSize((size.width + 2 * m).roundToInt(), (size.height + 2 * m).roundToInt()),
            alpha = k,
            filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
        )
        // 压暗层必须画在位图**上面**（1.9.11 实测结论）：压在下面时 plate 的 alpha 会吃掉它的话语权
        // （烘焙期 alpha 0.93 时 veil 只剩 7%，0.80→0.99 对幽灵像素毫无影响）。
        clipPath(dockRoundPath(size, r.toPx())) {
            // 探针（dock-scroll-*）的 forceFrozen 直接给 1f；否则读动画 State（绘制期读，不重组）。
            val scroll = if (ScrollFreeze.forceFrozen) 1f else animatedState.value
            drawRect(brush = dockVeilBrush(bg, boost, scroll), topLeft = Offset.Zero, size = size)
        }
    }
}

private fun dockRoundPath(size: Size, radius: Float): Path =
    Path().apply {
        addRoundRect(
            androidx.compose.ui.geometry.RoundRect(
                left = 0f, top = 0f, right = size.width, bottom = size.height,
                cornerRadius = CornerRadius(radius),
            )
        )
    }

/** 极粗的"这个底色是不是深色"判断，只用来挑 dark/light 两套预烤图。 */
private fun Color.luminanceIsDark(): Boolean =
    (0.2126f * red + 0.7152f * green + 0.0722f * blue) < 0.5f

/** 便捷容器：自带圆角形状的玻璃药丸（需要自定义内容时用）。 */
@Composable

/**
 * 位图乘的透明度系数。
 *
 * 接「外观材质 → 材质透明度」滑块 [com.ceres.ui.theme.DisplayPrefs.glassAlpha]（65–100，默认 94）：
 * `65% → 0.86`、`94% → 0.976`、`100% → 1.0`。
 *
 * 为什么不做成"烘焙期乘 alpha"：烘焙期一旦乘进去，运行时再乘就是**乘法叠加**，
 * 滑块往左也拉不出真透明（1.9.11 踩过：fill_alpha 0.90 之后 veil 只剩 7% 话语权，
 * 0.80→0.99 的调整对幽灵像素毫无影响）。所以烘焙 alpha 恒为 1.0，透明度只在这里乘。
 */
internal fun dockPlateAlpha(): Float {
    val g = com.ceres.ui.theme.DisplayPrefs.glassAlpha.coerceIn(65, 100)
    return (0.86f + (g - 65) / 35f * 0.14f).coerceIn(0f, 1f)
}
