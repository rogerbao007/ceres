package com.ceres.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp



// ---------------------------------------------------------------------------------------------
// Colour
// ---------------------------------------------------------------------------------------------

/**
 * Material3 chrome roles + raw market hexes.
 *
 * Surface ladder (dark): background < surface < containerLow < container < containerHigh <
 * containerHighest < surfaceBright. Content sits on container/containerHigh; the page itself is
 * the darkest step. That "content lifts off the page, page stays dark" arrangement is exactly what
 * NeriPlayer does (background #0E0E10 vs container #1B1B1E) and it is what makes a 12-row watchlist
 * read as one slab instead of strips.
 */
object OsColors {

    // --- dark ladder ---------------------------------------------------------------------------
    val DarkBackground = Color(0xFF0B0C0E)      // page
    val DarkSurface = Color(0xFF0E1013)         // default surface, below content cards
    val DarkSurfaceDim = Color(0xFF08090A)
    val DarkSurfaceBright = Color(0xFF2E333A)
    val DarkContainerLowest = Color(0xFF08090A) // recessed wells (chart plot background-in-frame)
    val DarkContainerLow = Color(0xFF131519)    // list rows inside a grouped card
    val DarkContainer = Color(0xFF16181C)       // == Pal.heroSurface: the standard card
    val DarkContainerHigh = Color(0xFF1E2126)   // == Pal.raisedSurface: sheets, floating bars
    val DarkContainerHighest = Color(0xFF262A30) // pressed/hovered card, search field fill
    val DarkOnSurface = Color(0xFFEDEFF2)       // 16.99:1 on background
    val DarkOnSurfaceVariant = Color(0xFFA6ACB5) // 8.56:1 on background — secondary text ONLY ≥12sp
    val DarkOutline = Color(0xFF6E747D)         // 4.15:1 — icons/strokes, never body text
    val DarkOutlineVariant = Color(0xFF23262B)  // hairline + chart grid (== Pal.grid)
    val DarkInverseSurface = Color(0xFFE9EBEF)
    val DarkInverseOnSurface = Color(0xFF16181C)

    // --- light ladder --------------------------------------------------------------------------
    // 1.3.0：底色比 NeriPlayer 实测的 #F3F3F5 再灰一档（#ECEEF1）。理由：A 股界面几乎全是白卡叠
    // 白卡，底色太亮时卡片边界只能靠 hairline 撑；压灰一档后白卡自带一层"纸浮起来"的分离感。
    // 表格里的数字是 WCAG 对比度（fg 对该 surface），全部 ≥ 4.5:1。
    val LightBackground = Color(0xFFECEEF1)       // onSurface 16.27 · onSurfaceVariant 5.79
    val LightSurface = Color(0xFFF2F4F6)
    val LightSurfaceDim = Color(0xFFE1E4E9)       // 15.60 — 压在卡片下面的凹陷块（骨架/空态底）
    val LightSurfaceBright = Color(0xFFFFFFFF)
    val LightContainerLowest = Color(0xFFFFFFFF)
    val LightContainerLow = Color(0xFFFFFFFF)     // 卡片：与背景差 19/255，够看出层
    val LightContainer = Color(0xFFF6F8FA)        // 卡内嵌块（表头、次级行）
    val LightContainerHigh = Color(0xFFE6E9ED)    // chip / 分段控件底 / 卡内强调块（旧版是纯白，与卡片无区分）
    val LightContainerHighest = Color(0xFFDDE1E6) // 搜索框填充、下拉遮罩层
    val LightOnSurface = Color(0xFF0F1114)        // 16.27:1 on background
    val LightOnSurfaceVariant = Color(0xFF4F555E) // 6.47:1 on background, 5.72:1 on #DDE1E6
    val LightOutline = Color(0xFF7A828C)          // 3.55:1 on white — strokes only
    val LightOutlineVariant = Color(0xFFD5DAE1)   // hairline（对白卡 1.32:1，只当缝用）
    val LightInverseSurface = Color(0xFF2C2C30)
    val LightInverseOnSurface = Color(0xFFF2F2F6)


    val DarkPrimary = Color(0xFFA8C7FA)            // 11.38:1 on dark background
    val DarkOnPrimary = Color(0xFF0A2A54)
    val DarkPrimaryContainer = Color(0xFF00468C)
    val DarkOnPrimaryContainer = Color(0xFFD6E3FF)
    val DarkSecondaryContainer = Color(0xFF313946)  // selection: primary 20% over containerLow
    val DarkOnSecondaryContainer = Color(0xFFE5EAF3)
    val DarkTertiary = Color(0xFFD4A8F5)            // 8.24:1 on containerHigh (concept/板块 tags)
    val DarkOnTertiary = Color(0xFF2E1A40)
    val DarkTertiaryContainer = Color(0xFF43276B)
    val DarkOnTertiaryContainer = Color(0xFFEEDCFF)
    val DarkError = Color(0xFFFFB4AB)               // 9.51:1 on containerHigh
    val DarkOnError = Color(0xFF690005)
    val DarkErrorContainer = Color(0xFF93000A)
    val DarkOnErrorContainer = Color(0xFFFFDAD6)

    val LightPrimary = Color(0xFF1D5FBF)            // 5.49:1 on light background, 6.10:1 on white
    val LightOnPrimary = Color(0xFFFFFFFF)
    val LightPrimaryContainer = Color(0xFFD6E3FF)
    val LightOnPrimaryContainer = Color(0xFF0A2A54) // 11.07:1 on primaryContainer
    val LightSecondaryContainer = Color(0xFFE4ECF7) // selection: primary 12% over white
    val LightOnSecondaryContainer = Color(0xFF121B29)
    val LightTertiary = Color(0xFF7E3FA8)           // 6.64:1 on white
    val LightOnTertiary = Color(0xFFFFFFFF)
    val LightTertiaryContainer = Color(0xFFF2DAFF)
    val LightOnTertiaryContainer = Color(0xFF30124A)
    val LightError = Color(0xFFBA1A1A)              // 6.46:1 on white
    val LightOnError = Color(0xFFFFFFFF)
    val LightErrorContainer = Color(0xFFFFDAD6)
    val LightOnErrorContainer = Color(0xFF410002)

    // --- market semantics (raw source of truth; mirrored by StockColors.paletteFor) -------------
    // AA-verified on background / container / containerHigh in the mode it belongs to.
    // A股 = upIsRed: 涨=red 跌=green. 国际 = upIsRed false: swap these two pairs.
    val UpDark = Color(0xFFFF6B6B)          // 7.05 / 6.40 / 5.82
    val DownDark = Color(0xFF34D399)        // 10.18 / 9.25 / 8.40
    val FlatDark = Color(0xFF9AA3AE)        // 7.66 / 6.96 / 6.32
    // 浅色行情色：底色压灰后原来那组在 chip 底 (#DDE1E6) 上掉到 4.2，所以整体再沉一档。
    // 括号里依次是：对 #ECEEF1 / #FFFFFF / #E6E9ED / #DDE1E6 的对比度。
    val UpLight = Color(0xFFB01F1F)         // 5.90 / 6.86 / 5.63 / 5.22
    val DownLight = Color(0xFF08694B)       // 5.77 / 6.70 / 5.50 / 5.10
    val FlatLight = Color(0xFF525A64)       // 6.01 / 6.99 / 5.74 / 5.32

    /** 涨停/跌停 强调：实心 pill 用这两个 fill + 指定的 on 色（不是 Text 色）。 */
    val LimitUpFillDark = Color(0xFFE5484D)   // on = DarkBackground -> 5.00:1
    val LimitUpFillLight = Color(0xFFA3161A)  // on = white        -> 7.82:1
    val LimitDownFillDark = Color(0xFF19C37D) // on = DarkBackground -> 8.52:1
    val LimitDownFillLight = Color(0xFF075C42) // on = white        -> 8.02:1

    /** 涨跌 badge 底色 = fill.copy(alpha = .18 dark / .10 light) compositeOver 容器，见 docs §4.4。 */
    const val SoftAlphaDark = 0.16f
    const val SoftAlphaLight = 0.10f

    /**
     * 板块/主题 标识色。**只允许**用作 12%~18% 填充、3dp 圆点、图表 1.5dp 线；绝不作为文字色 —
     * 这样它们永远不参与对比度计算，也不与 涨/跌 语义混淆。
     */
    val BoardColors = listOf(
        Color(0xFF5B8DEF), // 半导体/电子
        Color(0xFF8A7BE8), // 计算机
        Color(0xFFC77DD8), // 医药
        Color(0xFFE08A3C), // 有色/资源
        Color(0xFF3FB6C8), // 新能源
        Color(0xFF9C8AF0), // 传媒
        Color(0xFFD7B04A), // 金融
        Color(0xFF8FA8B8), // 地产/基建
    )

    val darkScheme: ColorScheme = darkColorScheme(
        primary = DarkPrimary,
        onPrimary = DarkOnPrimary,
        primaryContainer = DarkPrimaryContainer,
        onPrimaryContainer = DarkOnPrimaryContainer,
        inversePrimary = LightPrimary,
        secondary = DarkOnSurfaceVariant,
        onSecondary = DarkOnSurface,
        secondaryContainer = DarkSecondaryContainer,
        onSecondaryContainer = DarkOnSecondaryContainer,
        tertiary = DarkTertiary,
        onTertiary = DarkOnTertiary,
        tertiaryContainer = DarkTertiaryContainer,
        onTertiaryContainer = DarkOnTertiaryContainer,
        background = DarkBackground,
        onBackground = DarkOnSurface,
        surface = DarkSurface,
        onSurface = DarkOnSurface,
        surfaceVariant = DarkContainerHighest,
        onSurfaceVariant = DarkOnSurfaceVariant,
        surfaceTint = Color.Transparent,
        inverseSurface = DarkInverseSurface,
        inverseOnSurface = DarkInverseOnSurface,
        error = DarkError,
        onError = DarkOnError,
        errorContainer = DarkErrorContainer,
        onErrorContainer = DarkOnErrorContainer,
        outline = DarkOutline,
        outlineVariant = DarkOutlineVariant,
        scrim = Color(0xFF000000),
        surfaceBright = DarkSurfaceBright,
        surfaceDim = DarkSurfaceDim,
        surfaceContainer = DarkContainer,
        surfaceContainerHigh = DarkContainerHigh,
        surfaceContainerHighest = DarkContainerHighest,
        surfaceContainerLow = DarkContainerLow,
        surfaceContainerLowest = DarkContainerLowest,
    )

    val lightScheme: ColorScheme = lightColorScheme(
        primary = LightPrimary,
        onPrimary = LightOnPrimary,
        primaryContainer = LightPrimaryContainer,
        onPrimaryContainer = LightOnPrimaryContainer,
        inversePrimary = DarkPrimary,
        secondary = LightOnSurfaceVariant,
        onSecondary = LightContainerLow,
        secondaryContainer = LightSecondaryContainer,
        onSecondaryContainer = LightOnSecondaryContainer,
        tertiary = LightTertiary,
        onTertiary = LightOnTertiary,
        tertiaryContainer = LightTertiaryContainer,
        onTertiaryContainer = LightOnTertiaryContainer,
        background = LightBackground,
        onBackground = LightOnSurface,
        surface = LightSurface,
        onSurface = LightOnSurface,
        surfaceVariant = LightContainerHighest,
        onSurfaceVariant = LightOnSurfaceVariant,
        surfaceTint = Color.Transparent,
        inverseSurface = LightInverseSurface,
        inverseOnSurface = LightInverseOnSurface,
        error = LightError,
        onError = LightOnError,
        errorContainer = LightErrorContainer,
        onErrorContainer = LightOnErrorContainer,
        outline = LightOutline,
        outlineVariant = LightOutlineVariant,
        scrim = Color(0xFF000000),
        surfaceBright = LightSurfaceBright,
        surfaceDim = LightSurfaceDim,
        surfaceContainer = LightContainer,
        surfaceContainerHigh = LightContainerHigh,
        surfaceContainerHighest = LightContainerHighest,
        surfaceContainerLow = LightContainerLow,
        surfaceContainerLowest = LightContainerLowest,
    )
}

// ---------------------------------------------------------------------------------------------
// Shape
// ---------------------------------------------------------------------------------------------

/**
 * Radius ladder. NeriPlayer runs 16 (card) / 24 (group) / 28 (dialog) with continuous corners.
 * We keep the family, drop one step (dense UI cannot afford 20dp on a 64dp row) and keep
 * `RoundedCornerShape` so the file stays platform-neutral.
 */
object OsShapes {
    val thumb = RoundedCornerShape(8.dp)         // 32dp logo well / 40dp code avatar
    val chip = RoundedCornerShape(10.dp)         // 涨跌 pill, 板块 tag
    val badge = RoundedCornerShape(6.dp)          // 市场小标、单位后缀等 14–15dp 小徽标
    val micro = RoundedCornerShape(2.dp)          // 2dp 细条/轨道/色块边（不是卡片圆角）
    val dot = RoundedCornerShape(4.dp)            // ≤8dp 的圆点/进度条/轨道帽（不是卡片圆角）
    val panel = RoundedCornerShape(18.dp)         // 18dp 面板：指数瓦片、设置分组卡、身份卡
    val control = RoundedCornerShape(12.dp)      // 按钮/分段控件/Switch 容器
    val small = RoundedCornerShape(14.dp)        // 小卡片、输入框
    val card = RoundedCornerShape(16.dp)         // 标准卡片（榜单、资讯卡、盘口）
    val group = RoundedCornerShape(20.dp)        // 成组列表容器（设置页、预警组）
    val bar = RoundedCornerShape(20.dp)          // 悬浮指数条 / mini 速览条
    val large = RoundedCornerShape(24.dp)        // 大卡（详情页 hero、图表容器）
    val dialog = RoundedCornerShape(28.dp)       // dialog / bottom sheet 顶部
    val sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp, bottomStart = 0.dp, bottomEnd = 0.dp)
    val pill = RoundedCornerShape(percent = 50)  // 搜索框、圆形徽标

    val scheme: Shapes = Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(20.dp),
        extraLarge = RoundedCornerShape(28.dp),
    )
}

// ---------------------------------------------------------------------------------------------
// Type
// ---------------------------------------------------------------------------------------------

/**
 * Type ladder. Base = NeriPlayer's Clean scale (52/30/22/20/16.5/14.5/12.5/11) compressed by one
 * step because a finance screen carries ~3x the lines: display caps at 40sp, body at 15sp,
 * label at 10.5sp. Negative tracking is kept on the big steps (large CJK + numerals otherwise
 * look spaced-out), dropped to 0 on small ones.
 *
 * Numeric styles add `fontFeatureSettings = "tnum"` so 1 12 8 and 8 12 1 occupy equal widths —
 * mandatory: without it a live-updating 现价 column visibly jitters every tick.
 */
object OsTypography {

    private fun s(
        size: Float,
        line: Int,
        weight: FontWeight,
        tracking: Float = 0f,
        tabular: Boolean = false,
    ) = TextStyle(
        fontFamily = com.ceres.ui.theme.OsFonts.current,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = line.sp,
        letterSpacing = tracking.em,
        fontFeatureSettings = if (tabular) "tnum" else null,
    )

    val material: Typography = Typography(
        displayLarge = s(40f, 44, FontWeight.Bold, -0.022f, tabular = true),
        displayMedium = s(34f, 40, FontWeight.Bold, -0.02f, tabular = true),
        displaySmall = s(28f, 34, FontWeight.Bold, -0.018f, tabular = true),
        headlineLarge = s(26f, 32, FontWeight.Bold, -0.016f),
        headlineMedium = s(22f, 28, FontWeight.SemiBold, -0.012f),
        headlineSmall = s(18f, 24, FontWeight.SemiBold, -0.01f),
        titleLarge = s(20f, 26, FontWeight.SemiBold, -0.01f),
        titleMedium = s(16f, 22, FontWeight.SemiBold, -0.006f),
        titleSmall = s(14f, 20, FontWeight.Medium, -0.004f),
        bodyLarge = s(15f, 22, FontWeight.Normal, -0.004f),
        bodyMedium = s(14f, 20, FontWeight.Normal, -0.002f),
        bodySmall = s(12f, 17, FontWeight.Normal, 0f),
        labelLarge = s(14f, 20, FontWeight.SemiBold, -0.002f),
        labelMedium = s(12f, 16, FontWeight.Medium, 0f),
        labelSmall = s(10.5f, 13, FontWeight.Medium, 0.02f),
    )

    // ---- numeric styles: always tabular, always lining ----------------------------------------
    /** 详情页 hero 现价（displayLarge 的孪生，但保持 34sp 以便与涨跌并列一行）。 */
    val PriceHero = s(34f, 38, FontWeight.Bold, -0.02f, tabular = true)
    /** 指数条、榜单行主数字。 */
    val PriceLarge = s(22f, 26, FontWeight.SemiBold, -0.012f, tabular = true)
    /** 自选行现价 / 表格价格列。 */
    val PriceRow = s(16f, 20, FontWeight.SemiBold, -0.006f, tabular = true)
    /** 涨跌幅（带符号）——行内小一号，避免整行被数字占据。 */
    val DeltaRow = s(14f, 18, FontWeight.SemiBold, 0f, tabular = true)
    /** pill 内涨跌幅 / 次要数字列（成交额、换手率、市值）。 */
    val DeltaSmall = s(12f, 16, FontWeight.Medium, 0f, tabular = true)
    /** 盘口五档（价/量）——比正文更小，横向 4 列才塞得下。 */
    val LevelRow = s(13f, 18, FontWeight.Medium, 0f, tabular = true)
    /** 图表坐标轴与十字线读数。 */
    val Axis = s(10f, 12, FontWeight.Medium, 0.01f, tabular = true)
    /** 列头（名称/最新/涨跌幅）：小号、灰、+0.04em 拉开。 */
    val ColumnHead = s(11f, 14, FontWeight.Medium, 0.04f)
}

// ---------------------------------------------------------------------------------------------
// Spacing & component metrics
// ---------------------------------------------------------------------------------------------

/** 4dp 基准；页面左右 16dp（NeriPlayer Clean 用 20dp，金融页更宽的内容要多 4dp 给数字列）。 */
object OsSpacing {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp

    val pageHorizontal = 16.dp
    val rowHorizontal = 16.dp
    val hairline = 1.dp         // 0.5dp on >400dpi via LocalDensity is overkill; 1dp reads as hairline
    // 2026-11-28 收口（designscout T2）：删掉 0 引用的 `xl 20 / xxl 24 / xxxl 32 /
    // sectionGap 20 / cardPadding 12 / rowVertical 10`。它们此前只在文档表格里当"规范"，
    // 代码里没有一个调用点 —— 与 `OsMetrics` 同一课：**声明了没接线比写死更坏**，

    // 其中两个语义槽其实**已被更合适的机制接管**，不该在这里复活：
    //   · 卡内边距 → `DisplayPrefs.cardPadding`（`theme/DisplayPrefs.kt:530`，随密度档 12/16 走）；
    //   · 分组间距 → 各屏自己按信息密度取（`QuantScreen.kt:243` 紧凑 10 / 常规 14，
    //     与 `DisplayPrefs.blockGap` 的 14/20 是两套语义，硬统一会把紧凑档顶开）。
    // 真要第四个值？先有第二个调用点再说（`OsMetrics` 头注释同规矩）。
}

/** 组件尺寸。All values are the numbers the mocks were measured against. */

object OsMetrics {

    /** 列表行右侧价格列。涨跌幅与价格共列宽，避免逐笔刷新时列抖动。 */
    val priceColumn = 88.dp

    /** 首页搜索胶囊高度（`PillSearchBar`）。原由 padding 推出的 ~40dp 与文档不符，已统一到 46dp。 */
    val searchFieldHeight = 46.dp

    // ── 屏幕适配：两条宽度上限（唯一入口，页面里不许再硬编码 720/480）─────────────────
    //

    // 没必要撑满屏幕」「手机竖屏状态也得匹配好，规则要写好才能适配不同屏幕状态」。
    //
    // 规则（`arch-check` 有一条机器门钉住，见 `tools/arch-check.sh` 的「屏幕适配」段）：
    //   ① **内容列**：任何页面的根容器一律 `widthIn(max = contentMaxWidth)` + 居中。
    //      手机竖屏 392dp < 720dp → 不生效，视觉零变化；平板/横屏收成一条可读宽度。
    //   ② **悬浮 dock**：`widthIn(max = dockMaxWidth)` + 居中。它内部是 5 个 `weight(1f)`
    //      等分格，宽度跟着屏幕走 —— 不设上限的话横屏一格 147dp，图标孤零零挂在中间，

    //   ③ 两条上限**互不嵌套依赖**：dock 在 Box 里单独居中，不受内容列的 720dp 约束。
    //
    // 为什么是 720 / 480：

    //   720dp 以上一行的字符数才落在 40–60 的舒适区）。
    //   480dp = 5 格 × 96dp —— 比竖屏的 73.6dp/格略宽松（横屏手指落点更散），
    //   但仍比撑满少一半，能看出"这是浮起来的药丸"。
    /** 内容列最大宽度。 */
    val contentMaxWidth = 720.dp

    /** 底部悬浮 dock 最大宽度（5 格 × 96dp）。 */
    val dockMaxWidth = 480.dp

    // ── 1.7.0 DPI 自适应 ───────────────────────────────────────────────────────────────

    //
    // dp/sp 本身已经按 density 线性缩放，所以问题不在"单位错了"，而在**比例**：
    //   · mdpi(1.0) 上 1dp = 1px，64dp 的行高配 12dp 内边距显得松，字在行里偏小；
    //   · xxxhdpi(3.5/4.0) 上 10sp ≈ 35~40px 已可读，但行高/图表在大屏上偏扁，容易被"撑开"。
    // 因此只调**结构性尺寸**（行高/图表/hero），不动字号 ——
    // 字号归 `DisplayPrefs.fontScale`（设置页「字号」滑杆），两套机制不要互相打架。
    //
    // **基线锁定 xxhdpi(3.0) = 1.00**：xxhdpi 机器上逐像素等于 1.6.0。
    // 否则"改前/改后截图 diff"会全红，没人分得清是真回归还是孔径漂移。
    // 消费方：`OsTheme` → `LocalOsScale`；`ui/.../chart/KLineChart.kt`、
    // `ui/.../screen/StockScreen.kt`、`ui/.../screen/ChartFullScreen.kt` 用 `228.dp * LocalOsScale.current`。
    fun scale(density: Float): Float = when {
        density <= 1.05f -> 0.92f   // mdpi 1.0
        density <= 1.60f -> 0.95f   // hdpi 1.5
        density <= 2.10f -> 0.97f   // xhdpi 2.0
        density <= 2.60f -> 0.99f   // 2.5（部分 640dp 宽的中端屏）
        density <= 3.10f -> 1.00f   // xxhdpi 3.0 ← 基线，必须 1.0
        density <= 3.60f -> 1.03f   // xxxhdpi 3.5
        else -> 1.05f               // 4.0+（少数 1440p 旗舰）
    }
}

// ---------------------------------------------------------------------------------------------
// Tuning engine (1.6.0): 亮度 / 对比度 / 种子色
// ---------------------------------------------------------------------------------------------
//

// 调整明暗，避免太刺眼，全局对比度最好也可以加个滑块调整。主题里再增加一个 MD3 主色设置，

//
// 设计约束（改这里之前先读）：
//  1. **默认参数必须逐字段等于基线**。brightness=50 / contrast=50 / seed=DEFAULT_SEED 时，
//     [OsColors.derived] 返回的两套 scheme 与 [OsColors.darkScheme]/[OsColors.lightScheme]
//     完全相等 —— 否则"改了个默认值全站截图全变"，没人能看出真回归还是配色漂移。
//     [OsColors.verifyDefaults] 就是这条断言，可跑（见 theme/ThemeCheck.kt）。
//  2. **涨跌语义色绝不受种子色影响**。up/down/limitUp/limitDown 在 StockColors.kt，

//  3. **纯 Compose**：不引 androidx.core / android.graphics，颜色运算全部自己做
//     （HCT 太重，这里用 HSL + WCAG 相对亮度，够用且可预测）。
//  4. 亮度只动**表面阶梯**（background/surface/container*），对比度只动**前景墨色**

//
// 为什么不给「任意界面色相」而只给种子色：整页底色跟着色相走会让"红涨绿跌"失去参照（粉底上
// 的红字、青底上的绿字都不成立），也会让 12 个中性阶梯失去明度秩序。种子色只影响 primary /
// primaryContainer / secondary / tertiary 四组强调色，中性阶梯保持无彩 —— 这是能同时满足
// "个性化"与"金融数据可信"的唯一折中。

object OsTuning {

    /** 设计稿基线：浅色主题的默认种子（与 DisplayPrefs.seedColor 默认值一致）。 */
    const val DefaultSeed: Long = 0xFF1D5FBF

    /** brightness/contrast 的中性值。 */
    const val Neutral: Int = 50

    // 对比度区间：0 → 4.5:1（WCAG AA 地板）、50 → 设计稿基线、100 → 18:1（上限，再高就刺眼）。
    const val MinRatio: Double = 4.5
    const val MaxRatio: Double = 18.0

    // ---- 颜色工具（全部纯函数，无平台依赖）--------------------------------------------------

    /** sRGB 通道 → 线性光。WCAG 2.1 定义。 */
    fun linear(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    /** 相对亮度 Y（0=黑，1=白）。 */
    fun luminance(c: Color): Double =
        0.2126 * linear(c.red) + 0.7152 * linear(c.green) + 0.0722 * linear(c.blue)

    /** WCAG 对比度。 */
    fun contrast(a: Color, b: Color): Double {
        val ya = luminance(a)
        val yb = luminance(b)
        val hi = if (ya > yb) ya else yb
        val lo = if (ya > yb) yb else ya
        return (hi + 0.05) / (lo + 0.05)
    }

    /** 线性插值（含 alpha 取前者）。 */
    fun mix(a: Color, b: Color, t: Float): Color {
        val k = t.coerceIn(0f, 1f)
        return Color(
            red = a.red + (b.red - a.red) * k,
            green = a.green + (b.green - a.green) * k,
            blue = a.blue + (b.blue - a.blue) * k,
            alpha = a.alpha,
        )
    }

    /** 只动 RGB、保留 alpha。 */
    fun withAlpha(c: Color, a: Float): Color = Color(c.red, c.green, c.blue, a)

    /**
     * 把 [fg] 朝白（[towardWhite]）或黑推，直到它对 [bg] 的对比度 ≈ [ratio]。
     * 用二分混色而不是直接改亮度：保住色相，才不会有"紫色主色被拉成灰蓝"的怪味。
     */
    fun fitRatio(fg: Color, bg: Color, ratio: Double, towardWhite: Boolean): Color {
        val target = if (towardWhite) Color.White else Color.Black
        if (contrast(fg, bg) >= ratio) return fg
        var lo = 0f
        var hi = 1f
        var best = target
        repeat(22) {
            val mid = (lo + hi) / 2f
            val c = mix(fg, target, mid)
            if (contrast(c, bg) >= ratio) {
                best = c
                hi = mid
            } else {
                lo = mid
            }
        }
        return best
    }

    /** sRGB → HSL（h 0..360, s/l 0..1）。 */
    fun toHsl(c: Color): Triple<Float, Float, Float> {
        val r = c.red
        val g = c.green
        val b = c.blue
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val l = (max + min) / 2f
        if (max == min) return Triple(0f, 0f, l)
        val d = max - min
        val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
        val h = when (max) {
            r -> ((g - b) / d + if (g < b) 6f else 0f)
            g -> ((b - r) / d + 2f)
            else -> ((r - g) / d + 4f)
        } * 60f
        return Triple(h, s, l)
    }

    /** HSL → sRGB。 */
    fun fromHsl(h: Float, s: Float, l: Float): Color {
        val hh = ((h % 360f) + 360f) % 360f / 360f
        val ss = s.coerceIn(0f, 1f)
        val ll = l.coerceIn(0f, 1f)
        if (ss == 0f) return Color(ll, ll, ll)
        val q = if (ll < 0.5f) ll * (1f + ss) else ll + ss - ll * ss
        val p = 2f * ll - q
        fun hue(t0: Float): Float {
            var t = t0
            if (t < 0f) t += 1f
            if (t > 1f) t -= 1f
            return when {
                t < 1f / 6f -> p + (q - p) * 6f * t
                t < 1f / 2f -> q
                t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
                else -> p
            }
        }
        return Color(hue(hh + 1f / 3f), hue(hh), hue(hh - 1f / 3f))
    }

    // ---- 三条派生 ---------------------------------------------------------------------------

    /**
     * 亮度：只压/提表面阶梯。
     *
     * 深色主题 b<50：底板向黑收（最多 -45%），同时把墨色朝白抬一点 ——只要"更暗"，不要"更灰"，
     * 灰底+灰字在夜里比纯黑+白字更累眼。
     * 浅色主题 b<50：表面向黑收最多 -16%。浅色模式的刺眼来源是白卡而不是底，所以收敛的是卡片；
     * 再收多就该看不清表头灰字了（5.72 → 4.5 是下限）。
     */
    fun applyBrightness(c: Color, dark: Boolean, brightness: Int): Color {
        val b = brightness.coerceIn(0, 100)
        if (b == Neutral) return c
        return if (b < Neutral) {
            val t = (Neutral - b) / 50f
            mix(c, Color.Black, t * if (dark) 0.45f else 0.16f)
        } else {
            val t = (b - Neutral) / 50f
            if (dark) mix(c, Color.White, t * 0.22f) else mix(c, Color.White, t * 0.50f)
        }
    }

    /** 亮度对墨色的附加位移（只在深色主题、往暗调时抬亮，保证文字不跟着一起沉）。 */
    fun applyInkBias(c: Color, dark: Boolean, brightness: Int): Color {
        val b = brightness.coerceIn(0, 100)
        if (!dark || b >= Neutral) return c
        val t = (Neutral - b) / 50f
        return mix(c, Color.White, t * 0.25f)
    }

    /**
     * 对比度：先算**正文**的目标比值（4.5:1 地板 … 基线 … 18:1 上限，分段插值，所以 50 恒等于
     * 基线），再把次要文字 / 描边按一条幂曲线跟随。
     *
     * 为什么次要色不一起用绝对比值：outline 的基线本来就只有 3.55:1（它只画线，不是字），
     * 要是也按 4.5 去拉，hairline 会亮成一条白缝。所以次要色只跟随"正文变化了多少"——
     * 见 [followRatio]。
     */
    fun textRatio(baseRatio: Double, contrastLevel: Int): Double {
        val c = contrastLevel.coerceIn(0, 100)
        return when {
            c == Neutral -> baseRatio
            c < Neutral -> MinRatio + (baseRatio - MinRatio) * (c / 50.0)
            else -> baseRatio + (MaxRatio - baseRatio) * ((c - 50) / 50.0)
        }
    }

    /** 次要角色跟随系数：正文比值变化 2 倍时，次要只变 2^0.6 倍。 */
    fun followRatio(baseRatio: Double, baseText: Double, targetText: Double, power: Double): Double =
        baseRatio * Math.pow(targetText / baseText, power)

    /**
     * 把 [fg] 调到对 [bg] 的比值 ≈ [ratio]。朝白/黑推而不是朝背景推，是为了保住主色相
     * （紫色种子被拉成灰蓝是最常见的翻车）。
     */
    fun adjust(fg: Color, bg: Color, ratio: Double, dark: Boolean): Color {
        val cur = contrast(fg, bg)
        if (Math.abs(ratio - cur) < 0.05) return fg
        // 两种方向是两套算法，不能共用：fitRatio 是"不够就推到够"，遇到已经够的会原样返回；
        // 柔和方向要的是"从够推到刚好"，必须朝背景混。之前合并成一句直接返回原色，
        // 结果对比度滑块拉到 0 时界面一点没变（自检板 c=0 那格暴露的）。
        return if (ratio > cur) {
            fitRatio(fg, bg, ratio, towardWhite = dark)
        } else {
            soften(fg, bg, ratio)
        }
    }

    /** 朝背景混，取"刚好达到 ratio"的最深一档。给对比度柔和方向用。 */
    fun soften(fg: Color, bg: Color, ratio: Double): Color {
        if (contrast(fg, bg) <= ratio) return fg
        var lo = 0f
        var hi = 1f
        var best = fg
        repeat(22) {
            val mid = (lo + hi) / 2f
            val cand = mix(fg, bg, mid)
            if (contrast(cand, bg) >= ratio) {
                best = cand
                lo = mid
            } else {
                hi = mid
            }
        }
        return best
    }

    /**
     * 种子色 → 强调色阶梯（主/容器/次/第三）。
     *
     * 公式是"色相照抄种子，饱和/明度走固定曲线"，不是 MaterialKolor 的 HCT 全套（不引依赖）。
     * 产出必须过 AA：对各自 background 至少 4.5:1，不够就继续往背景的反方向推。
     */
    fun accentLadder(seed: Long, dark: Boolean): AccentLadder {
        val seedColor = Color(
            ((seed shr 16) and 0xFF).toInt(),
            ((seed shr 8) and 0xFF).toInt(),
            (seed and 0xFF).toInt(),
        )
        val (h, s, _) = toHsl(seedColor)
        val sat = s.coerceIn(0.25f, 0.95f)
        val bg = if (dark) OsColors.DarkBackground else OsColors.LightBackground
        return if (dark) {
            var primary = fromHsl(h, sat * 0.78f, 0.80f)
            primary = fitRatio(primary, bg, MinRatio, towardWhite = true)
            AccentLadder(
                primary = primary,
                onPrimary = fitRatio(fromHsl(h, sat * 0.55f, 0.16f), primary, 4.5, towardWhite = false),
                primaryContainer = fromHsl(h, sat * 0.60f, 0.30f),
                onPrimaryContainer = fitRatio(
                    fromHsl(h, sat * 0.75f, 0.92f),
                    fromHsl(h, sat * 0.60f, 0.30f), 4.5, towardWhite = true,
                ),
                secondary = fromHsl(h, sat * 0.20f, 0.78f),
                tertiary = fromHsl(h + 60f, sat * 0.45f, 0.80f),
            )
        } else {
            var primary = fromHsl(h, sat * 0.80f, 0.42f)
            primary = fitRatio(primary, bg, MinRatio, towardWhite = false)
            AccentLadder(
                primary = primary,
                onPrimary = if (contrast(Color.White, primary) >= 4.5) Color.White else Color.Black,
                primaryContainer = fromHsl(h, sat * 0.75f, 0.90f),
                onPrimaryContainer = fitRatio(
                    fromHsl(h, sat * 0.70f, 0.18f),
                    fromHsl(h, sat * 0.75f, 0.90f), 4.5, towardWhite = false,
                ),
                secondary = fromHsl(h, sat * 0.28f, 0.44f),
                tertiary = fromHsl(h + 60f, sat * 0.45f, 0.40f),
            )
        }
    }

    data class AccentLadder(
        val primary: Color,
        val onPrimary: Color,
        val primaryContainer: Color,
        val onPrimaryContainer: Color,
        val secondary: Color,
        val tertiary: Color,
    )
}

/** 派生结果：两套 scheme（派生层唯一的出口，`OsTheme` 直接用）。 */
data class OsTunedColors(val dark: ColorScheme, val light: ColorScheme)

/**
 * 生成"调过"的两套 scheme。
 *
 * brightness/contrast 作用在表面与墨色上；seed 只换强调色阶梯。
 * **up/down 等语义色不在这里，也不会被影响。**
 */
fun OsColors.derived(brightness: Int, contrast: Int, seed: Long): OsTunedColors =
    OsTunedColors(
        dark = tune(darkScheme, dark = true, brightness = brightness, contrastLevel = contrast, seed = seed),
        light = tune(lightScheme, dark = false, brightness = brightness, contrastLevel = contrast, seed = seed),
    )

private fun tune(
    base: ColorScheme,
    dark: Boolean,
    brightness: Int,
    contrastLevel: Int,
    seed: Long,
): ColorScheme {
    val b: (Color) -> Color = { OsTuning.applyBrightness(it, dark, brightness) }
    val bgPage = b(base.background)
    val baseText = OsTuning.contrast(base.onSurface, base.background)
    val targetText = OsTuning.textRatio(baseText, contrastLevel)
    /** 正文：直接打到目标比值。 */
    val ink: (Color) -> Color = { c ->
        OsTuning.adjust(
            OsTuning.applyInkBias(c, dark, brightness),
            bgPage,
            targetText,
            dark,
        )
    }
    /** 次要文字：按 0.6 次幂跟随（正文 17→4.5 时，次要 8.6→约 4.6，不跌破 AA）。 */
    val inkSoft: (Color) -> Color = { c ->
        val fg = OsTuning.applyInkBias(c, dark, brightness)
        OsTuning.adjust(
            fg,
            bgPage,
            // 次要文字也是文字：跟随可以，但不许跌破 AA 地板（c=0 时 8.6 → 4.5，不会再往下）。
            maxOf(
                OsTuning.MinRatio,
                OsTuning.followRatio(OsTuning.contrast(fg, base.background), baseText, targetText, 0.6),
            ),
            dark,
        )
    }
    /** 描边/hairline：按 0.45 次幂跟随，永远不抢正文。 */
    val stroke: (Color) -> Color = { c ->
        val fg = OsTuning.applyInkBias(c, dark, brightness)
        OsTuning.adjust(
            fg,
            bgPage,
            // 描边不是文字：允许很淡，但不能淡到看不见（2.2 是实测 hairline 还能分辨的最低值）。
            maxOf(
                2.2,
                OsTuning.followRatio(OsTuning.contrast(fg, base.background), baseText, targetText, 0.45),
            ),
            dark,
        )
    }
    val accent = if (seed and 0xFFFFFFFFL == OsTuning.DefaultSeed) null else OsTuning.accentLadder(seed, dark)

    return if (dark) {
        darkColorScheme(
            primary = accent?.primary ?: base.primary,
            onPrimary = accent?.onPrimary ?: base.onPrimary,
            primaryContainer = accent?.primaryContainer ?: base.primaryContainer,
            onPrimaryContainer = accent?.onPrimaryContainer ?: base.onPrimaryContainer,
            inversePrimary = base.inversePrimary,
            secondary = accent?.secondary ?: base.secondary,
            onSecondary = base.onSecondary,
            secondaryContainer = accent?.let {
                OsTuning.mix(b(base.surfaceContainerLow), it.primary, 0.20f)
            } ?: base.secondaryContainer,
            onSecondaryContainer = base.onSecondaryContainer,
            tertiary = accent?.tertiary ?: base.tertiary,
            onTertiary = base.onTertiary,
            tertiaryContainer = base.tertiaryContainer,
            onTertiaryContainer = base.onTertiaryContainer,
            background = b(base.background),
            onBackground = ink(base.onBackground),
            surface = b(base.surface),
            onSurface = ink(base.onSurface),
            surfaceVariant = b(base.surfaceVariant),
            onSurfaceVariant = inkSoft(base.onSurfaceVariant),
            surfaceTint = Color.Transparent,
            inverseSurface = base.inverseSurface,
            inverseOnSurface = base.inverseOnSurface,
            error = base.error,
            onError = base.onError,
            errorContainer = base.errorContainer,
            onErrorContainer = base.onErrorContainer,
            outline = stroke(base.outline),
            outlineVariant = b(base.outlineVariant),
            scrim = base.scrim,
            surfaceBright = b(base.surfaceBright),
            surfaceDim = b(base.surfaceDim),
            surfaceContainer = b(base.surfaceContainer),
            surfaceContainerHigh = b(base.surfaceContainerHigh),
            surfaceContainerHighest = b(base.surfaceContainerHighest),
            surfaceContainerLow = b(base.surfaceContainerLow),
            surfaceContainerLowest = b(base.surfaceContainerLowest),
        )
    } else {
        lightColorScheme(
            primary = accent?.primary ?: base.primary,
            onPrimary = accent?.onPrimary ?: base.onPrimary,
            primaryContainer = accent?.primaryContainer ?: base.primaryContainer,
            onPrimaryContainer = accent?.onPrimaryContainer ?: base.onPrimaryContainer,
            inversePrimary = base.inversePrimary,
            secondary = accent?.secondary ?: base.secondary,
            onSecondary = base.onSecondary,
            secondaryContainer = accent?.let {
                OsTuning.mix(Color.White, it.primary, 0.12f)
            } ?: base.secondaryContainer,
            onSecondaryContainer = base.onSecondaryContainer,
            tertiary = accent?.tertiary ?: base.tertiary,
            onTertiary = base.onTertiary,
            tertiaryContainer = base.tertiaryContainer,
            onTertiaryContainer = base.onTertiaryContainer,
            background = b(base.background),
            onBackground = ink(base.onBackground),
            surface = b(base.surface),
            onSurface = ink(base.onSurface),
            surfaceVariant = b(base.surfaceVariant),
            onSurfaceVariant = inkSoft(base.onSurfaceVariant),
            surfaceTint = Color.Transparent,
            inverseSurface = base.inverseSurface,
            inverseOnSurface = base.inverseOnSurface,
            error = base.error,
            onError = base.onError,
            errorContainer = base.errorContainer,
            onErrorContainer = base.onErrorContainer,
            outline = stroke(base.outline),
            outlineVariant = b(base.outlineVariant),
            scrim = base.scrim,
            surfaceBright = b(base.surfaceBright),
            surfaceDim = b(base.surfaceDim),
            surfaceContainer = b(base.surfaceContainer),
            surfaceContainerHigh = b(base.surfaceContainerHigh),
            surfaceContainerHighest = b(base.surfaceContainerHighest),
            surfaceContainerLow = b(base.surfaceContainerLow),
            surfaceContainerLowest = b(base.surfaceContainerLowest),
        )
    }
}


fun OsColors.verifyDefaults(): List<String> {
    val tuned = derived(OsTuning.Neutral, OsTuning.Neutral, OsTuning.DefaultSeed)
    val out = mutableListOf<String>()
    fun diff(name: String, a: Color, b: Color) {
        fun hex(c: Color) = "#%08X".format(c.value.toULong().shr(32).toLong() and 0xFFFFFFFFL)
        if (hex(a) != hex(b)) out += "$name: ${hex(b)} → ${hex(a)}"
    }
    fun cmp(tag: String, got: ColorScheme, want: ColorScheme) {
        diff("$tag.primary", got.primary, want.primary)
        diff("$tag.onPrimary", got.onPrimary, want.onPrimary)
        diff("$tag.primaryContainer", got.primaryContainer, want.primaryContainer)
        diff("$tag.onPrimaryContainer", got.onPrimaryContainer, want.onPrimaryContainer)
        diff("$tag.secondary", got.secondary, want.secondary)
        diff("$tag.secondaryContainer", got.secondaryContainer, want.secondaryContainer)
        diff("$tag.tertiary", got.tertiary, want.tertiary)
        diff("$tag.background", got.background, want.background)
        diff("$tag.surface", got.surface, want.surface)
        diff("$tag.onSurface", got.onSurface, want.onSurface)
        diff("$tag.onSurfaceVariant", got.onSurfaceVariant, want.onSurfaceVariant)
        diff("$tag.outline", got.outline, want.outline)
        diff("$tag.outlineVariant", got.outlineVariant, want.outlineVariant)
        diff("$tag.surfaceContainer", got.surfaceContainer, want.surfaceContainer)
        diff("$tag.surfaceContainerHigh", got.surfaceContainerHigh, want.surfaceContainerHigh)
        diff("$tag.surfaceContainerHighest", got.surfaceContainerHighest, want.surfaceContainerHighest)
        diff("$tag.surfaceContainerLow", got.surfaceContainerLow, want.surfaceContainerLow)
        diff("$tag.surfaceContainerLowest", got.surfaceContainerLowest, want.surfaceContainerLowest)
        diff("$tag.surfaceBright", got.surfaceBright, want.surfaceBright)
        diff("$tag.surfaceDim", got.surfaceDim, want.surfaceDim)
    }
    cmp("dark", tuned.dark, darkScheme)
    cmp("light", tuned.light, lightScheme)
    return out
}

// ---------------------------------------------------------------------------------------------
// Theme
// ---------------------------------------------------------------------------------------------

/** true = 深色。供少数需要原始值的组件（图表、状态栏）读取，不复述 Material 角色。 */
/** 当前 density 的排版系数（`OsMetrics.scale`），由 [OsTheme] 注入；屏幕侧只读不写。 */
val LocalOsScale = compositionLocalOf { 1f }

val LocalOsDarkTheme = staticCompositionLocalOf { true }


val LocalOsUpIsRed = staticCompositionLocalOf { true }

/**
 * Root theme. Only chrome lives here: Material3 scheme + type + shape.
 * Market colours are NOT provided here — `AppTheme` in StockColors.kt wraps this and provides
 * `LocalStockPalette` from [paletteFor], so screens read market data colours via `Pal.current`.
 */
@Composable
fun OsTheme(
    darkTheme: Boolean,
    upIsRed: Boolean,
    content: @Composable () -> Unit,
) {
    // 1.6.0 派生层：亮度/对比度/种子色。三个值都是 DisplayPrefs 里的 mutableState，
    // 拖动滑块这里立刻重组 —— 而且是**整棵树的 scheme 引用变化**，所以 MaterialTheme 会
    // 一次性把新颜色推给所有组件，不会出现"改了半个界面"的中间态。
    // 默认参数 (50/50/DefaultSeed) 下 derived() 逐字段等于 OsColors.darkScheme/lightScheme，

    val tuned = remember(DisplayPrefs.themeBrightness, DisplayPrefs.themeContrast, DisplayPrefs.seedColor) {
        OsColors.derived(DisplayPrefs.themeBrightness, DisplayPrefs.themeContrast, DisplayPrefs.seedColor)
    }
    // DPI 自适应系数：由 density 决定（xxhdpi=1.00，见 OsMetrics.scale）。
    // 放在 CompositionLocal 里而不是让每个屏各算一遍，是为了「一处改、全站同步」。
    val osScale = OsMetrics.scale(LocalDensity.current.density)
    MaterialTheme(
        colorScheme = if (darkTheme) tuned.dark else tuned.light,
        typography = OsType.material,
        shapes = OsShapes.scheme,
    ) {
        // MaterialTheme alone doesn't publish a text colour: only Surface/Scaffold(containerColor)
        // do. Our Scaffold is transparent, so without this any Text() with an unspecified colour
        // fell back to LocalContentColor's default (black) and rendered near-invisible on dark.
        CompositionLocalProvider(
            LocalOsDarkTheme provides darkTheme,
            LocalOsUpIsRed provides upIsRed,
            LocalOsScale provides osScale,
            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
        ) {
            // 1.9.1 云雾底：**窗口级**铺一层"底色 + 云"，全站零接线生效。
            // 之前根层是死的纯色（App.kt 的 Scaffold 是 Transparent，各屏大多也不画底），

            // 这里把底色与云一起画在最底层（不随内容滚动），Scaffold 与各屏照旧透明即可。
            // 少数自己画不透明底的屏（ChartFullScreen/HeatmapScreen/NewsScreen）会盖住云，属预期。
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                CloudBackdrop(Modifier.fillMaxSize())
                content()
            }
        }
    }
}
