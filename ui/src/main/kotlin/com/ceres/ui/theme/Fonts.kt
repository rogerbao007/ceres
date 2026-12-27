package com.ceres.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * MiSans 字体装载点。
 *
 * 为什么是"注册表"而不是直接写 `Font(...)`：`ui/` 的同一份源码被两个模块编译——
 * `:app`（AndroidX Compose，字体走 `res/font` 或 assets）与 `:preview`（Compose Desktop，
 * 字体走 `File`）。两边的 `Font()` 工厂签名不同且各自带平台类型参数，写在共用代码里必然
 * 有一边编不过。所以这里只留一个变量，平台各自在 **首次组合之前** 装进来：
 *
 * - Android：`app/src/main/kotlin/com/ceres/android/MiSansFonts.kt` → `installMiSansFonts(context)`
 *   读 `assets/fonts/misans_*.ttf`。
 * - 桌面预览：`preview/src/main/kotlin/com/ceres/preview/MiSansDesktop.kt` → `installMiSansForPreview()`
 *   读 `app/src/main/assets/fonts/misans_*.ttf`（同一份文件，不重复入库）。
 *
 * 约定：**必须在第一次读 [current] 之前调用 [install]**。`OsTypography` 是个 object，
 * 里面的样式在首次访问时求值一次；`MainActivity.onCreate` 与预览 `main()` 都在组合之前，
 * 所以这条约定成立。没装也不会崩，只是回落到系统字体（`FontFamily.Default`）。
 */
object OsFonts {

    /** 四个字重，顺序即文件后缀：regular / medium / semibold / bold。 */
    val weights: List<Pair<FontWeight, String>> = listOf(
        FontWeight.Normal to "regular",
        FontWeight.Medium to "medium",
        FontWeight.SemiBold to "semibold",
        FontWeight.Bold to "bold",
    )

    private var installed: FontFamily? = null

    /** 已装载的字体族；没装则回落系统默认。 */
    val current: FontFamily
        get() = installed ?: FontFamily.Default

    val isInstalled: Boolean
        get() = installed != null

    /** 由平台调用。重复调用是幂等的（后一次覆盖前一次）。 */
    fun install(family: FontFamily) {
        installed = family
        OsType.invalidate()
    }

    /** 主要给预览/测试复位用。 */
    fun reset() {
        installed = null
        OsType.invalidate()
    }
}

/**
 * `OsTypography.material` 换上当前字体的结果，**惰性缓存**。
 *
 * 为什么需要它：`withFontFamily` 每次调用会新建 15 个 `TextStyle`；在 `OsTheme` 里直接写
 * `OsTypography.material.withFontFamily(OsFonts.current)` 的话，`OsTheme` 每次重组都会重新分配
 * 这 15 个对象（主题在根部，重组不频繁，但这种浪费没有任何理由存在）。字体一装就固定，
 * 所以缓存一份即可，[OsFonts.install] / [OsFonts.reset] 会让缓存失效。
 *
 * 用法（`DesignTokens.kt` 的 `OsTheme` 内）：
 * ```
 * MaterialTheme(
 *     colorScheme = if (darkTheme) OsColors.darkScheme else OsColors.lightScheme,
 *     typography = OsType.material,   // ← 就是这一行
 *     shapes = OsShapes.scheme,
 *     content = content,
 * )
 * ```
 */
object OsType {
    private var cache: Typography? = null

    /** 上次构建缓存时的字重偏好，用来判断要不要重建（切字重必须真的变，否则设置项是摆设）。 */
    private var cacheWeight: String? = null


    val material: Typography
        get() {
            val pref = DisplayPrefs.fontWeight
            val hit = cache
            if (hit != null && cacheWeight == pref) return hit
            val built = OsTypography.material.withFontFamily(OsFonts.current).withWeightShift(weightStep(pref))
            cache = built
            cacheWeight = pref
            return built
        }

    internal fun invalidate() {
        cache = null
        cacheWeight = null
    }
}

/** 设置页的四个字重档 → 相对本设计稿的平移步数。 */
private fun weightStep(pref: String): Int = when (pref) {
    "LIGHT" -> -1
    "BOLD" -> 1
    else -> 0          // REGULAR / MEDIUM：维持设计稿既定字重
}

/** 内嵌的四个字重，按粗细排列。平移后必须落在这一组里，否则 Compose 找不到字形会回落系统字体。 */
private val WEIGHT_LADDER = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)

private fun FontWeight.shiftWithin(step: Int): FontWeight {
    if (step == 0) return this
    val idx = WEIGHT_LADDER.indexOfFirst { it.weight >= this.weight }.let { if (it < 0) WEIGHT_LADDER.lastIndex else it }
    return WEIGHT_LADDER[(idx + step).coerceIn(0, WEIGHT_LADDER.lastIndex)]
}

/** 全量字重平移（15 个槽位），字号/行高/字距/tnum 不动。 */
fun Typography.withWeightShift(step: Int): Typography {
    if (step == 0) return this
    fun TextStyle?.s(): TextStyle? = this?.copy(fontWeight = (this.fontWeight ?: FontWeight.Normal).shiftWithin(step))
    return Typography(
        displayLarge = displayLarge.s()!!,
        displayMedium = displayMedium.s()!!,
        displaySmall = displaySmall.s()!!,
        headlineLarge = headlineLarge.s()!!,
        headlineMedium = headlineMedium.s()!!,
        headlineSmall = headlineSmall.s()!!,
        titleLarge = titleLarge.s()!!,
        titleMedium = titleMedium.s()!!,
        titleSmall = titleSmall.s()!!,
        bodyLarge = bodyLarge.s()!!,
        bodyMedium = bodyMedium.s()!!,
        bodySmall = bodySmall.s()!!,
        labelLarge = labelLarge.s()!!,
        labelMedium = labelMedium.s()!!,
        labelSmall = labelSmall.s()!!,
    )
}

/** 把一个 [TextStyle] 换字体，其余属性（字号/字重/行高/`tnum` 特性）原样保留。 */
fun TextStyle.withFontFamily(family: FontFamily): TextStyle = copy(fontFamily = family)

/**
 * Material3 [Typography] 全量换字体。15 个槽位逐个 [TextStyle.copy]，因此 `5.x` 里
 * `OsTypography` 定下的字号、行高、字重、字距、`fontFeatureSettings = "tnum"` 全部保留。
 *
 * 用法（`DesignTokens.kt` 的 `OsTheme` 内）：
 * ```
 * MaterialTheme(
 *     colorScheme = if (darkTheme) OsColors.darkScheme else OsColors.lightScheme,
 *     typography = OsTypography.material.withFontFamily(OsFonts.current),
 *     shapes = OsShapes.scheme,
 *     content = content,
 * )
 * ```
 */
fun Typography.withFontFamily(family: FontFamily): Typography = Typography(
    displayLarge = displayLarge.withFontFamily(family),
    displayMedium = displayMedium.withFontFamily(family),
    displaySmall = displaySmall.withFontFamily(family),
    headlineLarge = headlineLarge.withFontFamily(family),
    headlineMedium = headlineMedium.withFontFamily(family),
    headlineSmall = headlineSmall.withFontFamily(family),
    titleLarge = titleLarge.withFontFamily(family),
    titleMedium = titleMedium.withFontFamily(family),
    titleSmall = titleSmall.withFontFamily(family),
    bodyLarge = bodyLarge.withFontFamily(family),
    bodyMedium = bodyMedium.withFontFamily(family),
    bodySmall = bodySmall.withFontFamily(family),
    labelLarge = labelLarge.withFontFamily(family),
    labelMedium = labelMedium.withFontFamily(family),
    labelSmall = labelSmall.withFontFamily(family),
)

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 预览专用样张：证明 MiSans 真的装上了、四个字重都生效、数字列在 tnum 下等宽。
// 不进 App 路由（App.kt 由 lead 维护），只在 shot.sh 里用 `misans` / `light-misans` 出图。
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
fun MiSansSample(dark: Boolean = true) {
    val pal = paletteFor(dark, upIsRed = true)
    val rows = listOf(
        Triple("贵州茅台", "600519", 1485.75 to 1.72),
        Triple("宁德时代", "300750", 268.42 to -1.14),
        Triple("中国平安", "601318", 52.18 to 0.86),
        Triple("比亚迪", "002594", 336.70 to 2.41),
        Triple("中芯国际", "688981", 92.36 to 4.63),
        Triple("东方财富", "300059", 24.87 to 3.02),
        Triple("招商银行", "600036", 41.22 to -0.36),
        Triple("五粮液", "000858", 128.66 to -1.57),
    )
    val cs = if (dark) OsColors.darkScheme else OsColors.lightScheme
    MaterialTheme(
        colorScheme = cs,
        typography = OsTypography.material.withFontFamily(OsFonts.current),
        shapes = OsShapes.scheme,
    ) {
        Column(
            Modifier.fillMaxSize().background(cs.background).statusBarsPadding().padding(16.dp),
        ) {
            Text(
                if (OsFonts.isInstalled) "MiSans 已装载" else "MiSans 未装载（回落系统字体）",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = cs.onSurface,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "四字重 / 数字 tnum / 中西文混排 A股 1485.75 亿 万亿 ·＋－％",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            // 字重阶梯
            listOf(
                FontWeight.Normal to "Regular 400 行情数据",
                FontWeight.Medium to "Medium 500 行情数据",
                FontWeight.SemiBold to "SemiBold 600 行情数据",
                FontWeight.Bold to "Bold 700 行情数据",
            ).forEach { (w, label) ->
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = w,
                    color = cs.onSurface,
                )
                Spacer(Modifier.height(4.dp))
            }

            Spacer(Modifier.height(12.dp))
            // 等宽数字：这三行的数字必须严格对齐成列（tnum 生效的直接证据）
            listOf("1111111111", "8888888888", "10.00 12.34 98.76", "1485.75 336.70 24.87").forEach {
                Text(
                    it,
                    style = OsTypography.PriceRow,
                    color = cs.onSurface,
                )
            }

            Spacer(Modifier.height(14.dp))
            // 真实列表行（与自选页同构）
            Column(Modifier.fillMaxWidth().clip(OsShapes.card).background(cs.surfaceContainerLow)) {
                rows.forEachIndexed { i, (name, code, p) ->
                    if (i > 0) Spacer(Modifier.height(0.5.dp).fillMaxWidth().background(cs.outlineVariant))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(name, style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                            Spacer(Modifier.height(2.dp))
                            Text(code + " · 换手 0.31%", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            val col = if (p.second >= 0) pal.up else pal.down
                            Text(
                                String.format(java.util.Locale.US, "%.2f", p.first),
                                style = OsTypography.PriceRow,
                                color = col,
                                textAlign = TextAlign.End,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                String.format(java.util.Locale.US, "%+.2f%%", p.second),
                                style = OsTypography.DeltaSmall,
                                color = col,
                                textAlign = TextAlign.End,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            PriceTnumProof(pal.up, cs.onSurface)
        }
    }
}

/** 三行同位数字：`tnum` 生效时 1 与 8 占同样宽度，小数点会落成一条竖线。 */
@Composable
private fun PriceTnumProof(color: androidx.compose.ui.graphics.Color, ink: androidx.compose.ui.graphics.Color) {
    Column {
        listOf("1.11", "8.88", "4.44").forEach { s ->
            Text(s, style = OsTypography.PriceLarge, color = color)
        }
        Spacer(Modifier.height(6.dp))
        Text("上面三行的 0/1/8 必须等宽（小数点成一条竖线）", style = MaterialTheme.typography.labelSmall, color = ink)
        Spacer(Modifier.height(6.dp))
        Canvas(Modifier.fillMaxWidth().height(1.dp)) {}
    }
}
