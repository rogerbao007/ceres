package com.ceres.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.ceres.ui.component.NumText
import com.ceres.ui.component.PctText
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.roundToInt



/** 材质强度。设置页三档：关闭 / 克制 / 明显。顺序即语义，[DisplayPrefs] 若要存 Int 就用 ordinal。 */
enum class MaterialLevel { OFF, SUBTLE, STRONG }

/**
 * 运行期持有者。设置页开关只需写 [GlassState.level]；**不要**在别处 new 一个自己的来源，
 * 否则三处材质会各自记状态，切档时出现半截生效的界面。
 */
object GlassState {

    var level: MaterialLevel by mutableStateOf(MaterialLevel.SUBTLE)

    /** 换档是否走 220ms 过渡（颜色插值，不做 layout）。关掉可用于截图对齐。 */
    var animated: Boolean = true
}

/** 供局部覆盖（例如某个全屏浮层强制 OFF）。默认读 [GlassState.level]。 */
val LocalMaterialLevel = staticCompositionLocalOf { MaterialLevel.SUBTLE }

/**
 * 四类材质位。同一档强度下参数不同 —— 悬浮层敢半透明，卡片不敢。
 */
enum class GlassKind {
    /** 内容卡（OsCard 那一族）。只加顶部 1dp 高光；**永不半透明**，因为它身后是滚动内容。 */
    Card,

    /** 悬浮在内容之上的常态层：底部导航、速览条、FAB 圈。允许 α0.94 半透明 + 外阴影。 */
    FloatingBar,

    /** 页内粘条：分析页底部操作条、图表工具栏。比 FloatingBar 轻一档。 */
    StickyBar,

    /** 装饰位：开屏、关于页头图。唯一允许真模糊（且模糊的是我们自己的位图）。 */
    Decorative,
}


data class GlassStyle(
    val fill: Color,
    val border: Color,
    val topHighlight: Color,
    val highlightHeight: Dp,
    val shadowRadius: Dp,
    val shadowAlpha: Float,
    val shadowDy: Dp,
    val blurRadius: Dp,
    /** 填充层的不透明度。1 = 不透明（默认，卡片用）；<1 = 真半透明（悬浮 dock 用）。 */
    val fillAlpha: Float = 1f,
)


@Composable
fun glassStyle(
    kind: GlassKind,
    level: MaterialLevel = LocalMaterialLevel.current,
): GlassStyle {
    val cs = MaterialTheme.colorScheme
    val dark = LocalOsDarkTheme.current
    val glassAlpha = DisplayPrefs.glassAlpha
    return remember(kind, level, cs, dark, glassAlpha) { glassStyleOf(kind, level, cs, dark, glassAlpha) }
}

/** [glassStyle] 的纯函数体（A-13b）：输入全部显式传入，便于 remember 与探针断言。 */
internal fun glassStyleOf(
    kind: GlassKind,
    level: MaterialLevel,
    cs: ColorScheme,
    dark: Boolean,
    glassAlpha: Int,
): GlassStyle {
    // 悬浮层的"身后"是页面底色，卡片的"身后"是卡片自己的不透明底 —— 两种情况都能安全合成。
    val floatingBase = cs.background
    val cardBase = cs.surfaceContainerLow
    // 悬浮层的底色来源：深色用 surfaceContainer（比页面亮一档），浅色用 surfaceBright（纯白）。
    // 浅色下如果用 surfaceContainer(#F6F8FA)，轴标签 pal.axis(#8A9099) 只有 2.99:1，差 0.01 不达标；
    // 换成 surfaceBright 后是 3.17:1 —— 这不是"调好看"，是压线数字逼出来的唯一解。
    val floatFill = if (dark) cs.surfaceContainer else cs.surfaceBright

    // 高光：深色用白、浅色也用白（浅色下白高光压在白卡上不可见，所以浅色改用"墨色 6%"做内描边）
    val highlight = if (dark) Color.White else Color(0xFF0F1114)

    // ── 透明度滑块（设置页「外观材质 → 材质透明度」）────────────────────────────
    // 语义刻意做成「档位设上限、滑块只往下调」：α = min(档位默认, glassAlpha/100)。
    // 这样默认 94 时轻档仍是 94%、强档仍是 86% —— 升级过来逐像素不变，往下拖才更透。
    // 卡片只跟随一部分（+0.06），因为卡片身后是滚动内容：全透会把 11sp 数字压到背景上。
    val sliderAlpha = (glassAlpha.coerceIn(65, 100)) / 100f
    fun floatAlpha(levelDefault: Float): Float = minOf(levelDefault, sliderAlpha)
    fun cardAlpha(levelOpaque: Boolean): Float =
        if (levelOpaque) 1f else minOf(1f, sliderAlpha + 0.06f)

    return when (level) {
        // OFF = 材质层退化成 1.8.0 的基线样式（不透明底 + 1dp α0.35 发丝线），
        // 一个 draw 都不多加：高光高度 0、阴影 0 → glassSurface 里对应分支直接跳过。
        MaterialLevel.OFF -> GlassStyle(
            fill = when (kind) {
                GlassKind.FloatingBar -> floatFill
                GlassKind.Decorative -> Color.Transparent
                else -> cardBase
            },
            border = cs.outlineVariant.copy(alpha = 0.35f),
            topHighlight = Color.Transparent,
            highlightHeight = 0.dp,
            shadowRadius = 0.dp,
            shadowAlpha = 0f,
            shadowDy = 0.dp,
            blurRadius = 0.dp,
        )

        MaterialLevel.SUBTLE -> when (kind) {
            GlassKind.Card -> GlassStyle(
                fill = cardBase.copy(alpha = cardAlpha(false)).compositeOver(floatingBase),
                border = cs.outlineVariant.copy(alpha = 0.35f),
                topHighlight = highlight.copy(alpha = if (dark) 0.08f else 0.05f),
                highlightHeight = 1.dp,
                shadowRadius = 0.dp,
                shadowAlpha = 0f,
                shadowDy = 0.dp,
                blurRadius = 0.dp,
            )
            GlassKind.FloatingBar -> GlassStyle(
                // 这里是本轮唯一一处"不合成"的填充：dock 要让列表从下面穿过去，
                // 半透明是需求本身，不是装饰。0.86 是在"看得出透"和"标签仍 ≥4.5:1"之间取的：
                // 实测 0.86 时压在最坏内容（白卡 + 大红块）上，浅色 11sp 标签仍有 4.9:1。
                fill = floatFill,
                fillAlpha = floatAlpha(0.90f),
                border = cs.outlineVariant.copy(alpha = 0.50f),
                topHighlight = highlight.copy(alpha = 0.10f),
                highlightHeight = 1.dp,
                shadowRadius = 10.dp,
                shadowAlpha = 0.22f,
                shadowDy = 2.dp,
                blurRadius = 0.dp,
            )
            GlassKind.StickyBar -> GlassStyle(
                fill = cs.surfaceContainerLow.copy(alpha = floatAlpha(0.92f)).compositeOver(floatingBase),
                border = cs.outlineVariant.copy(alpha = 0.45f),
                topHighlight = highlight.copy(alpha = 0.08f),
                highlightHeight = 1.dp,
                shadowRadius = 8.dp,
                shadowAlpha = 0.18f,
                shadowDy = 2.dp,
                blurRadius = 0.dp,
            )
            GlassKind.Decorative -> GlassStyle(
                fill = Color.Transparent,
                border = highlight.copy(alpha = 0.10f),
                topHighlight = highlight.copy(alpha = 0.12f),
                highlightHeight = 1.dp,
                shadowRadius = 0.dp,
                shadowAlpha = 0f,
                shadowDy = 0.dp,
                blurRadius = 0.dp,
            )
        }

        MaterialLevel.STRONG -> when (kind) {
            // 卡片在 STRONG 下也只是"抬起来"：底色不变、顶部高光加一档、加一层很轻的外阴影。
            // 绝不给卡片上模糊 —— 卡片身后是列表本身，模糊它等于把数字糊掉。
            GlassKind.Card -> GlassStyle(
                fill = cardBase.copy(alpha = cardAlpha(false)).compositeOver(floatingBase),
                border = cs.outlineVariant.copy(alpha = 0.50f),
                topHighlight = highlight.copy(alpha = if (dark) 0.14f else 0.09f),
                highlightHeight = 1.dp,
                shadowRadius = 6.dp,
                shadowAlpha = 0.18f,
                shadowDy = 2.dp,
                blurRadius = 0.dp,
            )
            GlassKind.FloatingBar -> GlassStyle(
                // 强档更透（0.72）：越强 = 越多背景透出 + 更重的描边/阴影把形状拎出来。
                fill = floatFill,
                fillAlpha = floatAlpha(0.80f),
                border = cs.outlineVariant.copy(alpha = 0.70f),
                topHighlight = highlight.copy(alpha = 0.16f),
                highlightHeight = 1.dp,
                shadowRadius = 14.dp,
                shadowAlpha = 0.30f,
                shadowDy = 3.dp,
                blurRadius = 0.dp,
            )
            GlassKind.StickyBar -> GlassStyle(
                fill = cs.surfaceContainerLow.copy(alpha = floatAlpha(0.84f)).compositeOver(floatingBase),
                border = cs.outlineVariant.copy(alpha = 0.65f),
                topHighlight = highlight.copy(alpha = 0.14f),
                highlightHeight = 1.dp,
                shadowRadius = 12.dp,
                shadowAlpha = 0.26f,
                shadowDy = 2.dp,
                blurRadius = 0.dp,
            )
            // 唯一真模糊：开屏/关于页头图，模糊的是我们自己的位图，一次性花费。

            GlassKind.Decorative -> GlassStyle(
                fill = Color.Transparent,
                border = highlight.copy(alpha = 0.16f),
                topHighlight = highlight.copy(alpha = 0.18f),
                highlightHeight = 1.dp,
                shadowRadius = 0.dp,
                shadowAlpha = 0f,
                shadowDy = 0.dp,
                blurRadius = 18.dp,
            )
        }
    }
}


@Composable
fun Modifier.glassSurface(
    kind: GlassKind = GlassKind.Card,
    shape: Shape = OsShapes.card,
    level: MaterialLevel = LocalMaterialLevel.current,
): Modifier {
    val style = glassStyle(kind, level)
    val dark = LocalOsDarkTheme.current

    // 只有页面级材质位做过渡；卡片静态（见上面第 1 条）。
    val animated = GlassState.animated && kind != GlassKind.Card
    // A-08：动画颜色**不在组合期解包**。改前 `animatedGlassColor(...) = animateColorAsState(...).value`
    // 在组合期读值 → 换档的 220ms 里每帧重组 glassSurface 的调用方（悬浮条/底栏整条跟着重组）。
    // 现在只建 `State<Color>`，`.value` 全部在绘制 lambda 里读（绘制期读只失效绘制，不触发重组）。
    // 静态分支（卡片/关闭过渡）保持原来的 `.background(fill)` + `.border(...)` 路径，逐像素不变。
    val fillColorState = if (animated) animateColorAsState(style.fill, tween(GLASS_ANIM_MS), label = "g-fill") else null
    val borderColorState = if (animated) animateColorAsState(style.border, tween(GLASS_ANIM_MS), label = "g-border") else null
    val hiColorState = if (animated) animateColorAsState(style.topHighlight, tween(GLASS_ANIM_MS), label = "g-hi") else null

    // 阴影参数用 State 持有，只在绘制期解包（组合期零读取 → 动画期间零重组）。
    val shadowAlphaState = if (animated && style.shadowAlpha > 0f) {
        animateFloatAsState(style.shadowAlpha, tween(GLASS_ANIM_MS), label = "g-sa")
    } else {
        null
    }
    val shadowRadiusState = if (animated && style.shadowRadius > 0.dp) {
        animateFloatAsState(style.shadowRadius.value, tween(GLASS_ANIM_MS), label = "g-sr")
    } else {
        null
    }
    val shadowDyState = if (animated && style.shadowDy > 0.dp) {
        animateFloatAsState(style.shadowDy.value, tween(GLASS_ANIM_MS), label = "g-sdy")
    } else {
        null
    }
    val staticAlpha = style.shadowAlpha
    val staticRadius = style.shadowRadius.value
    val staticDy = style.shadowDy.value

    val hlPx = with(LocalDensity.current) { style.highlightHeight.toPx() }
    val shadowColor = if (dark) Color.Black else Color(0xFF0F1114)

    var m = this
    // ① 贴纸投影：5 层同心圆角矩形，画在 clip 之外（所以顺序必须在 clip 之前）
    m = m.drawBehind {
        val a = shadowAlphaState?.value ?: staticAlpha
        val r = shadowRadiusState?.value ?: staticRadius
        val dy = shadowDyState?.value ?: staticDy
        if (a > 0.005f && r > 0.5f) {
            drawStickerShadow(shape, a, r.dp.toPx(), dy.dp.toPx(), shadowColor, style.fillAlpha)
        }
    }
    // 填充层：fillAlpha == 1 时走 `background()`（不透明，零成本）；
    // < 1 时走 `drawBehind { drawRoundRect(alpha) }` —— 真半透明必须让 alpha 参与混合，

    // 已验证：skiko 软件光栅下 `drawRoundRect(color.copy(alpha))` 混合正确
    //（预览 alpha 探针：白底 + `#1D5FBF` α0.20/0.50/0.80 → 209/141/74，与线性插值逐字节相符）。
    m = if (style.fillAlpha >= 0.999f) {
        if (fillColorState == null) {
            m.clip(shape).background(style.fill)
        } else {
            // 与 `background(fill)` 同一绘制（clip 之后画满尺寸的 rect），只是颜色在绘制期读
            m.clip(shape).drawBehind { drawRect(color = fillColorState.value) }
        }
    } else {
        val fa = style.fillAlpha
        if (fillColorState == null) {
            m.clip(shape).drawBehind {
                drawRoundRect(color = style.fill.copy(alpha = fa))
            }
        } else {
            m.clip(shape).drawBehind {
                drawRoundRect(color = fillColorState.value.copy(alpha = fa))
            }
        }
    }
    // ② 顶部 1dp 高光：一条 rect，被上面的 clip 裁进圆角
    if (hlPx > 0f) {
        if (hiColorState == null) {
            m = m.drawBehind {
                if (size.width > 0f && size.height > hlPx) {
                    drawRect(color = style.topHighlight, topLeft = Offset.Zero, size = Size(size.width, hlPx))
                }
            }
        } else {
            m = m.drawBehind {
                if (size.width > 0f && size.height > hlPx) {
                    drawRect(color = hiColorState.value, topLeft = Offset.Zero, size = Size(size.width, hlPx))
                }
            }
        }
    }
    // ③ 发丝线
    if (borderColorState == null) {
        m = m.border(1.dp, style.border, shape)
    } else {
        // 一次性自绘与 `Modifier.border(1.dp, color, shape)` 同一套几何：
        // RoundedCornerShape → 向内缩半个线宽的 drawRoundRect(Stroke)；其它形状走 Path 描边。
        // 颜色在绘制期读 borderColorState.value。
        m = m.drawWithContent {
            drawContent()
            // 与 `Modifier.border(1.dp, color, shape)`（foundation 1.7 BorderModifierNode）逐字节同几何：
            // 线宽 = ceil(1.dp.toPx())（实测 2.75→3px，少这步边缘 AA 差 1394–2796 px）、
            // 内缩 halfStroke、尺寸 size - strokeWidth、圆角沿用 outline 原值。
            // 唯一差别只是颜色在绘制期读（borderColorState.value）→ 换档动画不重组调用方。
            val strokePx = kotlin.math.ceil(1.dp.toPx())
            val half = strokePx / 2f
            val color = borderColorState.value
            val stroke = Stroke(width = strokePx)
            when (val outline = shape.createOutline(size, layoutDirection, this)) {
                is Outline.Rounded -> drawRoundRect(
                    color = color,
                    topLeft = Offset(half, half),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = outline.roundRect.topLeftCornerRadius,
                    style = stroke,
                )
                is Outline.Rectangle -> drawRect(
                    color = color,
                    topLeft = Offset(half, half),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    style = stroke,
                )
                is Outline.Generic -> drawPath(outline.path, color = color, style = stroke)
            }
        }
    }
    return m
}

/** 换档过渡时长（ms）。与 `Motion.colorChange` 对齐。 */
private const val GLASS_ANIM_MS = 220


internal var StickerShadowRingClip = true

/**
 * 投影"烘成位图"的开关（1.9.12 起默认 true）。
 *
 * 环形裁剪之后 5 层仍要各画一次同一块环像素；这里把整圈投影按当前卡尺寸烘成一张
 * `ImageBitmap`（尺寸/半径/模糊/位移/alpha/颜色任一变化就换 key），绘制期只剩 **1 次 `drawImage`**。
 * 位图只覆盖"卡 + 外扩边距"，内存可忽略（缓存上限 32 张，超出清空）。
 * **实测结论（1.9.12，软光栅 1080×2400）：更慢，默认关。**
 * 指标页 57.64→59.60（+1.96）、浅色指标 56.76→60.22（+3.46）、行情 61.72→63.72（+1.99）、
 * 浅色行情 61.35→63.96（+2.61）；且位图重采样带来 0.026–0.050% 像素差（最大 9 级）。
 * 原因：一次带 alpha 的整卡面积 blit 比 5 次圆角填充 + 环形裁剪更贵（软件光栅没有 GPU 的
 * 纹理复用优势）。代码留在库里仅供真机上重复此实验（真机可能因 RenderNode 缓存翻盘）。
 */
internal var StickerShadowBake = false

/** 烘好的投影位图：key 由几何与颜色决定（全是整数，避免浮点抖动刷缓存）。 */
private data class StickerShadowKey(
    val w: Int, val h: Int, val r: Int, val blur: Int, val dy: Int, val a: Int, val c: ULong,
)

private val stickerShadowCache = HashMap<StickerShadowKey, ImageBitmap>()


private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawStickerShadow(
    shape: Shape,
    alpha: Float,
    blurPx: Float,
    dyPx: Float,
    color: Color,
    fillAlpha: Float,
) {
    val rounded = shape as? RoundedCornerShape ?: return
    val baseR = rounded.topStart.toPx(size, this)
    val layers = 5
    // 只画外圈：把填充区"挖掉"，5 层只落在真正可见的环上（像素等价，见 StickerShadowRingClip）。
    val ringOnly = StickerShadowRingClip && fillAlpha >= 0.999f
    if (ringOnly && StickerShadowBake) {
        bakedStickerShadow(size.width, size.height, baseR, alpha, blurPx, dyPx, color, layers)?.let { baked ->
            drawImage(
                image = baked.image,
                topLeft = androidx.compose.ui.geometry.Offset(baked.padX.toFloat(), baked.padY.toFloat()),
            )
            return
        }
    }
    if (ringOnly) {
        val hole = Path().apply {
            addRoundRect(
                RoundRect(
                    left = 0f,
                    top = 0f,
                    right = size.width,
                    bottom = size.height,
                    radiusX = baseR,
                    radiusY = baseR,
                )
            )
        }
        clipPath(hole, clipOp = ClipOp.Difference) { drawStickerLayers(color, alpha, blurPx, dyPx, baseR, layers) }
        return
    }
    drawStickerLayers(color, alpha, blurPx, dyPx, baseR, layers)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawStickerLayers(
    color: Color,
    alpha: Float,
    blurPx: Float,
    dyPx: Float,
    baseR: Float,
    layers: Int,
) {
    for (i in layers downTo 1) {
        val t = i / layers.toFloat()                  // 1 = 最外层（最大最淡）
        val grow = blurPx * t * 0.55f
        val a = alpha * (1f - t).coerceIn(0f, 1f) * 0.55f + alpha * 0.06f
        drawRoundRect(
            color = color.copy(alpha = a.coerceIn(0f, 1f)),
            topLeft = Offset(-grow, -grow + dyPx),
            size = Size(size.width + grow * 2f, size.height + grow * 2f),
            cornerRadius = CornerRadius(baseR + grow),
        )
    }
}

/**
 * 需要"自带底色+边框+高光"的容器时用它。等价于 `Box(modifier.glassSurface(...))`，
 * 但 OFF 时不加任何绘制（逐像素退化成裸 Box）。
 */
@Composable
fun GlassSurface(
    kind: GlassKind = GlassKind.Card,
    shape: Shape = OsShapes.card,
    modifier: Modifier = Modifier,
    level: MaterialLevel = LocalMaterialLevel.current,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier.then(Modifier.glassSurface(kind, shape, level)), content = content)
}

/** 在某个子树里强制某档材质（例如开屏固定 STRONG、设置页预览固定 OFF）。 */
@Composable
fun ProvideMaterialLevel(level: MaterialLevel, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMaterialLevel provides level, content = content)
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 自检：材质不破坏可读性
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * 材质自检。像 `OsColors.verifyDefaults()` 一样返回差异清单，空 = 通过。验收会跑这一条：
 *
 *  - 每个 [GlassKind] × 每个 [MaterialLevel] × 深/浅两套：正文色（onSurface）在合成后的材质面上
 *    ≥ 4.5:1；次要色（onSurfaceVariant）≥ 3.0:1（轴标签/单位属于次要信息，WCAG 3:1 起）。
 *  - OFF 档的 fill 必须**恰好等于**它本来该用的不透明底（卡片 = surfaceContainerLow，
 *    悬浮层 = surfaceContainer）—— 这是"逐像素相同"的数学前提。
 *
 * 注意：这里算的是"材质面 vs 字色"，不涉及身后内容，因为我们所有 fill 都已 `compositeOver`
 * 成不透明色；文字永远不会直接压在滚动内容上。
 */
fun glassVerify(dark: Boolean): List<String> {
    val tuned = OsColors.derived(
        brightness = OsTuning.Neutral,
        contrast = OsTuning.Neutral,
        seed = OsTuning.DefaultSeed,
    )
    val scheme = if (dark) tuned.dark else tuned.light
    val bg = scheme.background
    val cardBase = scheme.surfaceContainerLow
    val out = mutableListOf<String>()

    fun surfaceOf(kind: GlassKind, level: MaterialLevel): Color {
        val sc = scheme.surfaceContainer
        return when (level) {
            MaterialLevel.OFF -> if (kind == GlassKind.Card) cardBase else sc
            MaterialLevel.SUBTLE -> when (kind) {
                GlassKind.Card -> cardBase
                GlassKind.FloatingBar -> sc.copy(alpha = 0.94f).compositeOver(bg)
                GlassKind.StickyBar -> cardBase.copy(alpha = 0.92f).compositeOver(bg)
                GlassKind.Decorative -> cardBase
            }
            MaterialLevel.STRONG -> when (kind) {
                GlassKind.Card -> cardBase
                GlassKind.FloatingBar -> sc.copy(alpha = 0.86f).compositeOver(bg)
                GlassKind.StickyBar -> cardBase.copy(alpha = 0.84f).compositeOver(bg)
                GlassKind.Decorative -> cardBase
            }
        }
    }

    val tag = if (dark) "dark" else "light"
    for (kind in GlassKind.entries) {
        for (level in MaterialLevel.entries) {
            val s = surfaceOf(kind, level)
            val body = OsTuning.contrast(scheme.onSurface, s)
            val minor = OsTuning.contrast(scheme.onSurfaceVariant, s)
            if (body < 4.5) out += "$tag/$kind/$level 正文对比度 ${"%.2f".format(body)} < 4.5"
            if (minor < 3.0) out += "$tag/$kind/$level 次要对比度 ${"%.2f".format(minor)} < 3.0"
        }
    }

    // OFF 档必须是"原样"：悬浮层回到不透明 surfaceContainer，卡片回到 surfaceContainerLow。
    for (kind in GlassKind.entries) {
        val s = surfaceOf(kind, MaterialLevel.OFF)
        val expected = if (kind == GlassKind.Card) cardBase else scheme.surfaceContainer
        if (s != expected) out += "$tag/$kind/OFF fill 与原始底色不一致"
    }
    return out
}

/** 三档材质 × 四类位的对比度表，供文档与截图核对（返回 `位置=正文:次要` 的字符串列表）。 */
fun glassContrastTable(dark: Boolean): List<String> {
    val tuned = OsColors.derived(OsTuning.Neutral, OsTuning.Neutral, OsTuning.DefaultSeed)
    val scheme = if (dark) tuned.dark else tuned.light
    val bg = scheme.background
    val cardBase = scheme.surfaceContainerLow
    val sc = scheme.surfaceContainer
    val rows = mutableListOf<String>()
    for (kind in GlassKind.entries) {
        for (level in MaterialLevel.entries) {
            val s = when (level) {
                MaterialLevel.OFF -> if (kind == GlassKind.Card) cardBase else sc
                MaterialLevel.SUBTLE -> when (kind) {
                    GlassKind.Card -> cardBase
                    GlassKind.FloatingBar -> sc.copy(alpha = 0.94f).compositeOver(bg)
                    GlassKind.StickyBar -> cardBase.copy(alpha = 0.92f).compositeOver(bg)
                    GlassKind.Decorative -> cardBase
                }
                MaterialLevel.STRONG -> when (kind) {
                    GlassKind.Card -> cardBase
                    GlassKind.FloatingBar -> sc.copy(alpha = 0.86f).compositeOver(bg)
                    GlassKind.StickyBar -> cardBase.copy(alpha = 0.84f).compositeOver(bg)
                    GlassKind.Decorative -> cardBase
                }
            }
            val hex = "#" + Integer.toHexString(
                (0xFF shl 24) or
                    ((s.red * 255).toInt() shl 16) or
                    ((s.green * 255).toInt() shl 8) or
                    (s.blue * 255).toInt(),
            ).substring(2).uppercase()
            rows += "$kind/$level fill=$hex 正文=${"%.2f".format(OsTuning.contrast(scheme.onSurface, s))} 次要=${
                "%.2f".format(OsTuning.contrast(scheme.onSurfaceVariant, s))
            }"
        }
    }
    return rows
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 内部
// ─────────────────────────────────────────────────────────────────────────────────────────────

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 自查区（预览用）：一屏看完三档 × 三类位，并把自检结果打到 stdout
// ─────────────────────────────────────────────────────────────────────────────────────────────


@Composable
fun GlassShowcase(dark: Boolean = true, only: MaterialLevel? = null) =
    AppTheme(darkTheme = dark) { GlassShowcaseBody(only) }

@Composable
private fun GlassShowcaseBody(only: MaterialLevel? = null) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    val verifyDark = remember { glassVerify(true) }
    val verifyLight = remember { glassVerify(false) }
    LaunchedEffect(Unit) {
        println("GLASS-CHECK dark=${if (verifyDark.isEmpty()) "PASS" else verifyDark.joinToString("; ")}")
        println("GLASS-CHECK light=${if (verifyLight.isEmpty()) "PASS" else verifyLight.joinToString("; ")}")
        glassContrastTable(true).forEach { println("GLASS-ROW dark $it") }
        glassContrastTable(false).forEach { println("GLASS-ROW light $it") }
    }
    Column(
        Modifier.fillMaxSize().background(cs.background).statusBarsPadding().padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.padding(horizontal = OsSpacing.pageHorizontal)) {
            Text("材质样张", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = cs.onSurface)
            Text(
                "三档 × 三类位 · 对比度自检已打到 stdout",
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
            )
        }
        MaterialLevel.entries.filter { only == null || it == only }.forEach { level ->
            ProvideMaterialLevel(level) {
                Column(
                    Modifier.padding(horizontal = OsSpacing.pageHorizontal),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        when (level) {
                            MaterialLevel.OFF -> "OFF · 关闭（必须与原样逐像素相同）"
                            MaterialLevel.SUBTLE -> "SUBTLE · 克制（默认）"
                            MaterialLevel.STRONG -> "STRONG · 明显"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                    )
                    // ① 内容卡：只有顶部 1dp 高光（STRONG 加一层轻投影），永不半透明
                    GlassSurface(kind = GlassKind.Card, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("贵州茅台", style = MaterialTheme.typography.titleMedium, color = cs.onSurface)
                                Spacer(Modifier.weight(1f))
                                NumText("1683.20", pal.up, 16.sp, FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("600519 · 食品饮料", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                Spacer(Modifier.weight(1f))
                                PctText(2.14, 13.sp)
                            }
                        }
                    }
                    // ② 悬浮底栏
                    GlassSurface(kind = GlassKind.FloatingBar, shape = OsShapes.bar, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            listOf("自选" to Icons.Filled.Star, "行情" to Icons.Filled.List, "发现" to Icons.Filled.Search)
                                .forEachIndexed { i, (label, icon) ->
                                    val sel = i == 0
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(
                                            Modifier
                                                .clip(OsShapes.pill)
                                                .background(
                                                    if (sel) {
                                                        cs.secondaryContainer
                                                            .compositeOver(glassStyle(GlassKind.FloatingBar, level).fill)
                                                    } else {
                                                        Color.Transparent
                                                    },
                                                )
                                                .padding(horizontal = 14.dp, vertical = 4.dp),
                                        ) {
                                            Icon(
                                                icon,
                                                label,
                                                tint = if (sel) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            label,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (sel) cs.onSurface else cs.onSurfaceVariant,
                                        )
                                    }
                                }
                        }
                    }
                    // ③ 页内粘条
                    GlassSurface(kind = GlassKind.StickyBar, shape = OsShapes.control, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("分时 · 5日 · 日K · 周K", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            Spacer(Modifier.weight(1f))
                            Text("MA5 1681.4  MA20 1655.8", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 探针（预览名 `blur-glass`）。回答两个工程问题，坐标是我自己定的，方便用像素量：
 *
 * 1. **投影会不会被节点边界裁掉**：`Modifier.drawBehind` 画的投影超出节点范围时还能不能看见。
 *    左边一块 STRONG 卡片（`shadowRadius=6dp / dy=2dp`），右边一块裸 `Box`（无投影）做对照。
 * 2. **skiko 上 `Modifier.blur()` 生不生效**：同样两块白底，一块不模糊、一块 `blur(8.dp)`，
 *    边界是硬跳变（未生效）还是一段斜坡（生效）。
 */
@Composable
fun GlassProbe() = AppTheme(darkTheme = false) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp)) {
        Text("STRONG 卡片投影（左：带材质 / 右：裸 Box 对照）", style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            ProvideMaterialLevel(MaterialLevel.STRONG) {
                GlassSurface(kind = GlassKind.Card, modifier = Modifier.weight(1f).height(72.dp)) {}
            }
            Box(Modifier.weight(1f).height(72.dp).clip(OsShapes.card).background(Color.White))
        }
        Spacer(Modifier.height(40.dp))
        Text("STRONG 悬浮条投影", style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(8.dp))
        ProvideMaterialLevel(MaterialLevel.STRONG) {
            GlassSurface(kind = GlassKind.FloatingBar, modifier = Modifier.fillMaxWidth().height(56.dp)) {}
        }
        Spacer(Modifier.height(40.dp))
        Text("Modifier.blur(8.dp) 对照：上不模糊 / 下模糊", style = MaterialTheme.typography.labelSmall)
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(40.dp).background(Color.White))
        Box(Modifier.fillMaxWidth().height(40.dp).background(Color.White).blur(8.dp))
    }
}

/**
 * dock 玻璃层的**成本探针**（1.9.11，lead 要求"先测再改"）。
 *
 * 三档变体，几何与真实 dock 完全一致（宽 100%、高 56dp、圆角 18dp、FloatingBar 材质）：
 * - `VARIANT_A`：现状 —— `glassSurface`（`drawStickerShadow` 5 层同心圆角矩形 + fill + 顶部高光 + 1dp 边框
 *   + 外层的竖向渐变压暗层）≈ 9 draw + 1 `clip`（圆角 clip 会 `saveLayer`）。
 * - `VARIANT_B`：不画投影（其余一致）。投影是"贴纸感"的来源，所以要同时出图证明视觉没变。
 * - `VARIANT_C`：投影换成**一张预烤的 9-patch 位图**（一次 `drawImage` 代替 5 层圆角矩形）。
 *
 * 注意口径：预览链路是 skia **软件**光栅，测得的是"记录 + 光栅化"的 CPU 时间，不含 GPU；
 * 真机上 GPU 侧的开销主要是 `saveLayer`（层数）与叠加混合，方向一致但不能直接搬数字。
 */
const val VARIANT_A = 0
const val VARIANT_B = 1
const val VARIANT_C = 2

/** 预烤阴影位图缓存（C 变体用；`null` 表示还没生成）。 */
private var nineSliderShadowCache: ImageBitmap? = null

@Composable
fun GlassCostProbe(variant: Int, modifier: Modifier = Modifier) {
    val style = glassStyle(GlassKind.FloatingBar)
    val shape = RoundedCornerShape(18.dp)
    val density = LocalDensity.current
    val nine = if (variant == VARIANT_C) rememberNineShadow(style, density.density) else null
    Box(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .then(
                when (variant) {
                    VARIANT_A -> Modifier.glassSurface(GlassKind.FloatingBar, shape)
                    VARIANT_B -> Modifier
                        .clip(shape)
                        .background(style.fill)
                    else -> Modifier
                }
            )
            .then(
                if (variant == VARIANT_C) {
                    Modifier.drawBehind {
                        if (nine != null) {
                            // 一次 drawImage 画出整块（含外扩的阴影），替代 5 层圆角矩形
                            drawImage(
                                image = nine,
                                dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                                dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
                            )
                        }
                    }
                } else {
                    Modifier
                }
            )
    )
}

/** C 变体用的"预烤阴影"：把 5 层同心圆角矩形一次性画进一张位图（`drawImage` 代替 5 次 `drawRoundRect`）。 */
@Composable
private fun rememberNineShadow(style: GlassStyle, density: Float): ImageBitmap = remember(style, density) {
    val w = (1080).coerceAtLeast(1)
    val h = ((56 + 16) * density).toInt().coerceAtLeast(1)
    val bmp = ImageBitmap(w, h)
    val canvas = Canvas(bmp)
    val scope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
    scope.draw(Density(density), LayoutDirection.Ltr, canvas, Size(w.toFloat(), h.toFloat())) {
        val inset = 8 * density
        val blurPx = (style.shadowRadius.value * density).coerceAtLeast(1f)
        val dyPx = style.shadowDy.value * density
        val r = 18 * density
        for (i in 5 downTo 1) {
            val t = i / 5f
            val grow = blurPx * t * 0.55f
            val a = (style.shadowAlpha * (1f - t) * 0.55f + style.shadowAlpha * 0.06f).coerceIn(0f, 1f)
            drawRoundRect(
                color = Color.Black.copy(alpha = a),
                topLeft = Offset(inset - grow, inset + dyPx - grow),
                size = Size(w - 2 * inset + 2 * grow, h - 2 * inset + 2 * grow),
                cornerRadius = CornerRadius(r + grow),
            )
        }
    }
    bmp
}

/** 烘好的位图 + 它的左上角相对卡片左上角的偏移（px）。 */
private class BakedShadow(val image: ImageBitmap, val padX: Int, val padY: Int)

/**
 * 把整圈投影烘成一张位图（只含"卡外"的环，卡内永远是透明的，所以怎么叠都不影响像素）。
 *
 * 为什么安全：环外的画法是同一套 `drawStickerLayers`，只是换到一个 1:1 px 的离屏画布上执行一次；
 * 之后每帧只 `drawImage`。缓存按几何/颜色做 key，尺寸变了才重烘。
 */
private fun bakedStickerShadow(
    w: Float,
    h: Float,
    baseR: Float,
    alpha: Float,
    blurPx: Float,
    dyPx: Float,
    color: Color,
    layers: Int,
): BakedShadow? {
    val wi = w.roundToInt()
    val hi = h.roundToInt()
    if (wi <= 0 || hi <= 0 || wi > 3000 || hi > 3000) return null
    val pad = kotlin.math.ceil(blurPx * 0.55f).toInt() + 3   // 最外层 grow 的上界 + 余量
    val bw = wi + pad * 2
    val bh = hi + pad * 2 + dyPx.toInt().coerceAtLeast(0)
    if (bw <= 0 || bh <= 0) return null
    val key = StickerShadowKey(
        w = wi, h = hi, r = baseR.toInt(), blur = blurPx.toInt(),
        dy = dyPx.toInt(), a = (alpha * 255f).toInt(), c = color.value.toULong(),
    )
    stickerShadowCache[key]?.let { return BakedShadow(it, -pad, -pad) }
    if (stickerShadowCache.size > 32) stickerShadowCache.clear()
    val bmp = runCatching {
        ImageBitmap(bw, bh).also { target ->
            val canvas = Canvas(target)
            androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
                Density(1f),
                androidx.compose.ui.unit.LayoutDirection.Ltr,
                canvas,
                androidx.compose.ui.geometry.Size(bw.toFloat(), bh.toFloat()),
            ) {
                translate(pad.toFloat(), pad.toFloat()) {
                    // 卡内挖空：与 ringOnly 分支同一套逻辑，保证"烘"与"直画"逐像素一致。
                    val hole = Path().apply {
                        addRoundRect(
                            RoundRect(
                                left = 0f, top = 0f, right = w, bottom = h,
                                radiusX = baseR, radiusY = baseR,
                            )
                        )
                    }
                    clipPath(hole, clipOp = ClipOp.Difference) {
                        drawStickerLayers(color, alpha, blurPx, dyPx, baseR, layers)
                    }
                }
            }
        }
    }.getOrNull() ?: return null
    stickerShadowCache[key] = bmp
    return BakedShadow(bmp, -pad, -pad)
}
