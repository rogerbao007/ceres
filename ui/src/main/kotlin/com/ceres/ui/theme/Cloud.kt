package com.ceres.ui.theme

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.util.Locale


object CloudState {

    var enabled: Boolean by mutableStateOf(true)

    /**
     * 强度倍率，1f = 设计值。**这是"减少透明"的落点**：
     * 若设置里开了「减少透明度」，建议把这里降到 0.5f（不是 0）——
     * 云层最终是不透位图，不影响可读性，减半只是让界面更平。
     */
    var intensity: Float by mutableStateOf(1f)


    var suppressed: Boolean by mutableStateOf(false)
}

/** A/B 复核开关：false 时 [SuppressCloudWhileVisible] 不生效（发行保持 true）。 */
internal var SuppressCloudActive = true

/**
 * 声明"本页整屏不透明底会盖住云雾"，在页面存活期间跳过云雾那一次全屏 blit。
 *
 * 用法：页面根节点第一行调一次即可（`DisposableEffect` 离开时自动复位）。
 * ⚠️ 只给**真的整屏不透明**的页面用 —— 半透明底/局部卡片不要用，否则云会露馅。
 */
@Composable
fun SuppressCloudWhileVisible() {
    if (!SuppressCloudActive) return
    DisposableEffect(Unit) {
        CloudState.suppressed = true
        onDispose { CloudState.suppressed = false }
    }
}

/** 一朵云：归一化坐标（0..1，相对容器宽高），半径相对容器宽度。 */
private data class CloudBlob(
    val cx: Float,
    val cy: Float,
    val r: Float,
    val alpha: Float,
    val tint: Color,
)

/**
 * 云的形状表 —— 唯一来源。改观感只改这张表。
 *
 * 布局意图：左上、右上、中下三团主云（半径 0.9–1.3 倍屏宽，边缘几乎覆盖整屏，所以看不到"圆形"），
 * 再撒 4 团小云打破对称。深色用冷蓝/靛紫（比 #000 略亮），浅色用白 + 极浅蓝（比 #ECEEF1 略亮）。
 */
private fun cloudBlobs(dark: Boolean): List<CloudBlob> = if (dark) {
    listOf(
        // 全场薄雾（与 `tools/gen_cloud.py` 的第一条同值）：保证任何像素都不落在纯底色上。
        CloudBlob(0.46f, 0.42f, 2.60f, 0.020f, Color(0xFF33507A)),
        CloudBlob(0.10f, 0.05f, 0.62f, 0.055f, Color(0xFF4C6EA8)),  // 左上冷蓝主云
        CloudBlob(1.02f, 0.21f, 0.58f, 0.050f, Color(0xFF6A5FA8)),  // 右上靛紫
        CloudBlob(0.44f, 1.02f, 0.72f, 0.038f, Color(0xFF2E6F73)),  // 底部青灰
        CloudBlob(0.88f, 0.64f, 0.40f, 0.030f, Color(0xFF7E93B8)),
        CloudBlob(0.14f, 0.74f, 0.34f, 0.026f, Color(0xFF48607E)),
    )
} else {
    listOf(
        // 全场薄雾（浅色必须比深色重很多：浅底与白只差 19/255，α 小到 0.06 会被量化吃掉）
        CloudBlob(0.46f, 0.42f, 2.60f, 0.250f, Color(0xFFEFF6FF)),
        CloudBlob(0.10f, 0.04f, 0.66f, 0.050f, Color(0xFFFFFFFF)),  // 左上白主云
        CloudBlob(1.02f, 0.19f, 0.60f, 0.044f, Color(0xFFF4F8FF)),  // 右上带蓝的白
        CloudBlob(0.46f, 1.02f, 0.74f, 0.032f, Color(0xFFE3ECF8)),  // 底部极浅蓝
        CloudBlob(0.86f, 0.60f, 0.42f, 0.026f, Color(0xFFFFFFFF)),
        CloudBlob(0.12f, 0.72f, 0.36f, 0.022f, Color(0xFFFFFFFF)),
    )
}

/** 生成位图时的降采样倍数：1/4 分辨率。 */

fun interface CloudImageLoader {
    /** 返回预渲染好、且**已合成到页面底色上**的不透明位图；拿不到返回 null（退回运行时渲染）。 */
    fun load(dark: Boolean): ImageBitmap?
}

object CloudAssets {
    var loader: CloudImageLoader? = null
        set(value) {
            field = value
            cache.clear()
        }

    private val cache = HashMap<Boolean, ImageBitmap?>()

    /** 只在第一次取时解码；解码失败（或没注入）缓存 null，避免每帧重试。 */
    internal fun image(dark: Boolean): ImageBitmap? {
        if (cache.containsKey(dark)) return cache[dark]
        val loaded = runCatching { loader?.load(dark) }.getOrNull()
        cache[dark] = loaded
        return loaded
    }
}

private const val CLOUD_DOWNSCALE = 4

/**
 * 抖动噪声（抗色带）。
 *
 * 为什么需要：云是 alpha 峰值 0.05 的极浅渐变，铺在 8 位色深的屏上，**相邻两级的距离只有
 * 1–2/255**，平滑渐变很容易被量化成一条条可见的色带（真实的"塑料感"来源）。
 * NeriPlayer 的做法是原生 `Paint.isDither = true`（`CleanTabLens.kt:361` 注释：*Dithered
 * native paints keep the faint gradients free of banding*）；Compose 没有这个开关，
 * 所以我们把一层 ±0.8/255 的随机噪声**烘进位图**里 —— 代价是一次性 4096 次 1px 绘制，
 * 运行时零成本。
 */
private const val NOISE_SIZE = 64
private const val NOISE_ALPHA = 0.016f

private fun noiseBitmap(): ImageBitmap {
    val image = ImageBitmap(NOISE_SIZE, NOISE_SIZE)
    val canvas = Canvas(image)
    val rnd = java.util.Random(20251122L) // 固定种子：每次启动的云纹一模一样，不会"闪"
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(NOISE_SIZE.toFloat(), NOISE_SIZE.toFloat())) {
        for (y in 0 until NOISE_SIZE) {
            for (x in 0 until NOISE_SIZE) {
                val v = rnd.nextFloat()
                // 亮/暗交替，幅度压到肉眼不可见、但足以打碎量化台阶
                val tint = if (v > 0.5f) Color.White else Color.Black
                val a = NOISE_ALPHA * kotlin.math.abs(v - 0.5f) * 2f
                drawRect(color = tint.copy(alpha = a), topLeft = Offset(x.toFloat(), y.toFloat()), size = Size(1f, 1f))
            }
        }
    }
    return image
}

/**
 * 把云画进一张离屏位图。**只画云（透明底），不画底色** ——
 * 底色由调用方（`OsTheme`）用 `colorScheme.background` 打底，这样主题色变化时云不用重算。
 */
private fun renderCloud(w: Int, h: Int, dark: Boolean, intensity: Float): ImageBitmap {
    val image = ImageBitmap(w, h)
    val canvas = Canvas(image)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(w.toFloat(), h.toFloat())) {
        cloudBlobs(dark).forEach { blob ->
            val cx = blob.cx * size.width
            val cy = blob.cy * size.height
            val r = (blob.r * size.width).coerceAtLeast(1f)
            val a = (blob.alpha * intensity).coerceIn(0f, 1f)
            drawCircle(
                brush = Brush.radialGradient(
                    // 三段停靠：中心最实、55% 处已降到一半、边缘归零。
                    // 停靠点不能太靠后，否则云会露出圆边（这是"没有模糊可用"时的唯一柔化手段）。
                    0.00f to blob.tint.copy(alpha = a),
                    0.55f to blob.tint.copy(alpha = a * 0.55f),
                    1.00f to blob.tint.copy(alpha = 0f),
                    center = Offset(cx, cy),
                    radius = r,
                ),
                radius = r,
                center = Offset(cx, cy),
            )
        }
        // 抗色带：把 64×64 噪声按块平铺整张位图。
        // 不用 `Brush.ShaderBrush(ImageShader(...))` —— CMP 1.7.3 里 `ShaderBrush` 不是公共 API
        // （`Unresolved reference`），平铺只有 270/64 × 600/64 ≈ 45 次 drawImage，一次性成本可忽略。
        val noise = noiseBitmap()
        var ty = 0f
        while (ty < size.height) {
            var tx = 0f
            while (tx < size.width) {
                drawImage(
                    image = noise,
                    dstOffset = androidx.compose.ui.unit.IntOffset(tx.toInt(), ty.toInt()),
                    dstSize = androidx.compose.ui.unit.IntSize(NOISE_SIZE, NOISE_SIZE),
                )
                tx += NOISE_SIZE
            }
            ty += NOISE_SIZE
        }
    }
    return image
}

/**
 * 把"底色 + 云"合成到一个 Modifier 里。
 *
 * 这是给**已经自己画了一层不透明底**的容器用的（`App.kt:625` 的根 `Box` 就是这种）：
 * 把 `.background(MaterialTheme.colorScheme.background)` 换成 `.cloudBackdrop()` 即可，
 * 一行、语义等价、且底色与云一起画在同一个 draw 阶段（不会出现"底色画了两遍"）。
 */
/**
 * 等比 cover 的源矩形：位图与目标宽高比不同时，裁掉多出来的那一维（居中裁）。
 *
 * 为什么不用 `dstSize = 全屏` 直接画：那是 `FillBounds`（拉伸）。竖图铺横屏会把云横向拉宽、
 * 纵向压扁，形状都变了；Crop 同样**不露底**（只裁不缩放不变形），横屏只是少看到上下两段云。
 */
private fun coverSrc(
    imgW: Int,
    imgH: Int,
    dstW: Int,
    dstH: Int,
): Pair<androidx.compose.ui.unit.IntOffset, androidx.compose.ui.unit.IntSize> {
    if (imgW <= 0 || imgH <= 0 || dstW <= 0 || dstH <= 0) {
        return androidx.compose.ui.unit.IntOffset.Zero to androidx.compose.ui.unit.IntSize(imgW, imgH)
    }
    val imgAspect = imgW.toFloat() / imgH
    val dstAspect = dstW.toFloat() / dstH
    return if (imgAspect > dstAspect) {
        // 位图更宽 → 裁左右
        val w = (imgH * dstAspect).toInt().coerceIn(1, imgW)
        androidx.compose.ui.unit.IntOffset((imgW - w) / 2, 0) to androidx.compose.ui.unit.IntSize(w, imgH)
    } else {
        // 位图更高 → 裁上下
        val h = (imgW / dstAspect).toInt().coerceIn(1, imgH)
        androidx.compose.ui.unit.IntOffset(0, (imgH - h) / 2) to androidx.compose.ui.unit.IntSize(imgW, h)
    }
}

@Composable
fun Modifier.cloudBackdrop(intensity: Float = CloudState.intensity): Modifier {
    if (!CloudState.enabled || CloudState.suppressed || intensity <= 0.001f) return this
    val dark = LocalOsDarkTheme.current
    val bg = MaterialTheme.colorScheme.background
    return this.drawWithCache {
        // drawWithCache：尺寸变化才重算，滚动/重组不重算。
        // 注意：绘制必须在 `onDrawBehind { }` 里 —— `drawWithCache` 的接收者是**缓存块**，
        // 它的返回值是 DrawResult，不是"在这里画"（1.9.10 第一版把 drawImage 写在缓存块里，
        // 报 `Argument type mismatch: actual type is 'kotlin.Unit', but 'DrawResult' was expected`）。
        val baked = CloudAssets.image(dark)
        val w = (size.width / CLOUD_DOWNSCALE).toInt().coerceIn(16, 720)
        val h = (size.height / CLOUD_DOWNSCALE).toInt().coerceIn(16, 1600)
        val image = if (baked == null) renderCloud(w, h, dark, intensity) else null
        val dst = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt())
        val (srcOff, srcSize) = baked?.let { coverSrc(it.width, it.height, dst.width, dst.height) }
            ?: (androidx.compose.ui.unit.IntOffset.Zero to androidx.compose.ui.unit.IntSize.Zero)
        onDrawBehind {
            drawRect(bg)
            if (baked != null) {
                // 预渲染位图已是"底色 + 云"的不透明图，用 intensity 当整体 alpha
                // = 把云按 intensity 淡入（bg + a*(baked-bg)），语义与运行时渲染一致。
                // 等比 cover（等价 ContentScale.Crop）：只裁不拉伸 —— 横屏时裁掉上下而不是把云压扁。
                drawImage(
                    image = baked,
                    srcOffset = srcOff,
                    srcSize = srcSize,
                    dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                    dstSize = dst,
                    alpha = intensity.coerceIn(0f, 1f),
                )
            } else if (image != null) {
                drawImage(image, dstSize = dst)
            }
        }
    }
}

/**
 * 云雾底。放在窗口级（`OsTheme` 已内置），`matchParentSize` 铺满，不参与滚动。
 *
 * 关掉只需 `CloudState.enabled = false`，或给 [intensity] 传 0。
 */
@Composable
fun CloudBackdrop(modifier: Modifier = Modifier, intensity: Float = CloudState.intensity) {
    if (!CloudState.enabled || CloudState.suppressed || intensity <= 0.001f) return
    val dark = LocalOsDarkTheme.current
    val density = LocalDensity.current
    // 注意：这里不能用 `Modifier.matchParentSize()` 传进来 —— `BoxWithConstraints` 是
    // `SubcomposeLayout`，matchParentSize 的尺寸要在父节点测量后回填，子合成阶段拿不到，
    // 结果是 0×0、整层不画（1.9.1 第一版就这样静默失效，靠像素直方图才发现）。
    // 统一用 `fillMaxSize()`。
    BoxWithConstraints(modifier.fillMaxSize()) {
        // 预渲染位图（不透明、已合成底色）→ 直接整层贴，透明度即 intensity。
        val baked = CloudAssets.image(dark)
        if (baked != null) {
            Image(
                bitmap = baked,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = intensity.coerceIn(0f, 1f) },
                contentScale = ContentScale.Crop,
                filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
            )
        } else {
            val w = (with(density) { maxWidth.toPx() } / CLOUD_DOWNSCALE).toInt().coerceIn(16, 720)
            val h = (with(density) { maxHeight.toPx() } / CLOUD_DOWNSCALE).toInt().coerceIn(16, 1600)
            val image = remember(w, h, dark, intensity) { renderCloud(w, h, dark, intensity) }
            Image(
                bitmap = image,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.FillBounds,
                filterQuality = androidx.compose.ui.graphics.FilterQuality.Low,
            )
        }
    }
}

/**
 * 云雾底自检：把每朵云"中心叠满 + 三团主云叠加"的最坏情况算出来，逐档检查对比度。
 * 返回非空 = 有档位跌破门槛（正文 4.5 / 次要、轴 3.0）。
 *
 * 口径说明：云是 alpha 叠加，最坏点不是单朵云的中心，而是**多朵云重叠处**。这里用
 * "全部云按中心 alpha 依次叠加"做上界（实际几何上不会全部重合，所以这是**保守**估计）。
 */
fun cloudVerify(dark: Boolean): List<String> {
    val scheme = if (dark) OsColors.darkScheme else OsColors.lightScheme
    val blobs = cloudBlobs(dark)
    var r = scheme.background.red
    var g = scheme.background.green
    var b = scheme.background.blue
    blobs.forEach { blob ->
        val a = blob.alpha.coerceIn(0f, 1f)
        r = r * (1f - a) + blob.tint.red * a
        g = g * (1f - a) + blob.tint.green * a
        b = b * (1f - a) + blob.tint.blue * a
    }
    val worst = Color(r, g, b)
    val checks = listOf(
        "正文" to (scheme.onSurface to 4.5),
        "次要" to (scheme.onSurfaceVariant to 3.0),
        "轴标签" to (Color(if (dark) 0xFF7A828C else 0xFF8A9099) to 3.0),
    )
    return checks.mapNotNull { (name, pair) ->
        val (ink, min) = pair
        val ratio = contrastRatio(ink, worst)
        if (ratio < min) {
            String.format(Locale.US, "%s %.2f < %.1f (worst=%s)", name, ratio, min, hex(worst))
        } else {
            null
        }
    }
}


private fun hex(c: Color): String = String.format(
    Locale.US, "#%02X%02X%02X",
    (c.red * 255f).toInt().coerceIn(0, 255),
    (c.green * 255f).toInt().coerceIn(0, 255),
    (c.blue * 255f).toInt().coerceIn(0, 255),
)

/** WCAG 相对亮度对比度（sRGB 线性化）。 */
internal fun contrastRatio(a: Color, b: Color): Double {
    fun channel(v: Float): Double {
        val d = v.toDouble()
        return if (d <= 0.04045) d / 12.92 else Math.pow((d + 0.055) / 1.055, 2.4)
    }
    fun lum(c: Color) = 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    val la = lum(a)
    val lb = lum(b)
    val hi = maxOf(la, lb)
    val lo = minOf(la, lb)
    return (hi + 0.05) / (lo + 0.05)
}
