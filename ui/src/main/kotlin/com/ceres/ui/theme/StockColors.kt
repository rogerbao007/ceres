package com.ceres.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/**
 * Semantic market colours. Kept separate from Material3's ColorScheme because "涨/跌" is not a
 * theme role — it is a user preference (A股 红涨绿跌 vs 国际 绿涨红跌) that must flip at runtime
 * without rebuilding the whole scheme.
 */
@Immutable
data class StockPalette(
    val up: Color,
    val down: Color,
    val flat: Color,
    val limitUp: Color,
    val limitDown: Color,
    val upSoft: Color,
    val downSoft: Color,
    val grid: Color,
    val axis: Color,
    val ma5: Color,
    val ma10: Color,
    val ma20: Color,
    // 长周期均线与成交量配额色（charts 里原本用扩展属性绕开，现收归正式字段）
    val ma60: Color = Color(0xFF56C8D8),
    val quota: Color = Color(0xFFB0B7C3),
    val buy: Color,
    val sell: Color,
    /** Chrome accent for buttons / dock / selected states. Equals MaterialTheme.colorScheme.primary
     *  (seed-derived) after [AppTheme]; never use it as a market-data semantic colour. */
    val accent: Color,
    // 交易时段药丸的三状态色。**与涨跌色正交**：A 股口径下红=涨，用红表示"正在交易"会被读成

    val statusOpen: Color,
    val statusPending: Color,
    val statusIdle: Color,
    val heroSurface: Color,
    val raisedSurface: Color,
)

val LocalStockPalette = staticCompositionLocalOf {
    StockPalette(
        up = Color(0xFFE5484D), down = Color(0xFF1FA97C), flat = Color(0xFF8A8F98),
        limitUp = Color(0xFFC1222A), limitDown = Color(0xFF0F7A57),
        upSoft = Color(0x1FE5484D), downSoft = Color(0x1F1FA97C),
        grid = Color(0xFF23262B), axis = Color(0xFF6E747D),
        ma5 = Color(0xFFE9A23B), ma10 = Color(0xFF5B8DEF), ma20 = Color(0xFFB56BE8),
        ma60 = Color(0xFF56C8D8), quota = Color(0xFFB0B7C3),
        buy = Color(0xFFE5484D), sell = Color(0xFF1FA97C),
        accent = Color(0xFFA8C7FA),
        statusOpen = Color(0xFFA8C7FA), statusPending = Color(0xFFE9A23B), statusIdle = Color(0xFF9AA0A9),
        heroSurface = Color(0xFF141619), raisedSurface = Color(0xFF1B1E22),
    )
}

/** Shorthand: `pal.up` inside any composable. */
object Pal {
    val current: StockPalette
        @Composable get() = LocalStockPalette.current
}

/**
 * Root theme. Owns: Material3 scheme (from [OsTheme]), market palette injection, and the
 * up-is-red preference. [OsTheme] is provided by DesignTokens.kt.
 */
@Composable
fun AppTheme(
    darkTheme: Boolean = true,
    upIsRed: Boolean = true,
    content: @Composable () -> Unit,
) {
    // 显示比例 / 字号缩放：改 LocalDensity 就能让每一条 dp 与 sp 一起缩放，
    // 不用去改几百处硬编码（设置页的「显示比例」「字号」滑杆靠它生效）
    val base = LocalDensity.current
    val scale = DisplayPrefs.uiScale
    val fScale = DisplayPrefs.fontScale
    val scaled = remember(base, scale, fScale) {
        Density((base.density * scale).coerceIn(0.5f, 8f), (base.fontScale * fScale).coerceIn(0.5f, 3f))
    }
    CompositionLocalProvider(LocalDensity provides scaled) {
        OsTheme(darkTheme = darkTheme, upIsRed = upIsRed) {
            // 主色（seed）派生出的 primary 是 UI 强调色的唯一来源：dock 选中态、OsButton、
            // OsChip、链接、标签都经 Pal.accent / statusOpen 读这里，保证「改一个主色全站生效」。
            val accent = MaterialTheme.colorScheme.primary
            val palette = remember(darkTheme, upIsRed, accent) {
                paletteFor(darkTheme = darkTheme, upIsRed = upIsRed, accent = accent)
            }
            CompositionLocalProvider(
                LocalStockPalette provides palette,
                content = content,
            )
        }
    }
}


fun paletteFor(darkTheme: Boolean, upIsRed: Boolean, accent: Color? = null): StockPalette {
    // 浅色行情色在 1.3.0 下沉了一档：卡片/容器底色改灰（containerHighest #DDE1E6）后，
    // 旧的 #C81E1E/#0B7A57 压在 #DDE1E6 上只有 4.2:1，不达 AA。新值 12 组对比度全 ≥4.5:1。
    val up = if (darkTheme) Color(0xFFFF6B6B) else Color(0xFFB01F1F)
    val down = if (darkTheme) Color(0xFF34D399) else Color(0xFF08694B)
    val flat = if (darkTheme) Color(0xFF9AA0A9) else Color(0xFF525A64)
    val a = if (upIsRed) up else down
    val d = if (upIsRed) down else up
    val chromeAccent = accent ?: if (darkTheme) Color(0xFFA8C7FA) else Color(0xFF1D5FBF)
    return StockPalette(
        up = a,
        down = d,
        flat = flat,
        limitUp = if (upIsRed) (if (darkTheme) Color(0xFFE5484D) else Color(0xFFA3161A))
        else (if (darkTheme) Color(0xFF19C37D) else Color(0xFF075C42)),
        limitDown = if (upIsRed) (if (darkTheme) Color(0xFF19C37D) else Color(0xFF075C42))
        else (if (darkTheme) Color(0xFFE5484D) else Color(0xFFA3161A)),
        upSoft = a.copy(alpha = if (darkTheme) 0.16f else 0.10f),
        downSoft = d.copy(alpha = if (darkTheme) 0.16f else 0.10f),
        grid = if (darkTheme) Color(0xFF23262B) else Color(0xFFECEFF3),
        // 浅色 #8A9099 只有 3.2:1（压在 #ECEEF1 上 2.77:1），而它同时被当作 9.5–12sp 的口径脚注色，
        // 叠 alpha 0.7 后低到 2.15:1（r3d-12）。轴标本身也是文字，所以整条轴色一起加深到 5.7:1；
        // 文字脚注另外换成 `onSurfaceVariant`（6.47:1），不靠这条颜色兜底。
        axis = if (darkTheme) Color(0xFF7A828C) else Color(0xFF5F666F),
        ma5 = Color(0xFFE9A23B),
        ma10 = Color(0xFF5B8DEF),
        ma20 = Color(0xFFB56BE8),
        ma60 = Color(0xFF56C8D8),
        quota = Color(0xFFB0B7C3),
        buy = a,
        sell = d,
        // chrome accent = theme primary (seed-derived); default seed gives #A8C7FA / #1D5FBF.
        accent = chromeAccent,
        // 状态色实测（文字 vs 药丸填充 α0.14 压卡底 / 括号内为页底）：
        //   深 LIVE #A8C7FA 7.71(8.83) · PAUSE #E9A23B 6.41(7.31) · IDLE #9AA0A9 5.39(6.13)
        //   浅 LIVE #1D5FBF 4.98(4.32✗) · PAUSE #8A5A00 4.86(4.21✗) · IDLE #525A64 5.70(4.93)
        // 浅色两个 ✗ 就是"药丸必须坐卡底（surfaceContainerLow）不能坐页底 #ECEEF1"的证据；
        // 浅色琥珀取 #8A5A00 而不是 ma5 的 #B26A00——后者在自家填充上只有 3.56:1，不达 AA。
        // LIVE 与 chrome 强调同源
        statusOpen = chromeAccent,
        statusPending = if (darkTheme) Color(0xFFE9A23B) else Color(0xFF8A5A00),
        statusIdle = if (darkTheme) Color(0xFF9AA0A9) else Color(0xFF525A64),
        heroSurface = if (darkTheme) Color(0xFF16181C) else Color(0xFFF4F6F8),
        raisedSurface = if (darkTheme) Color(0xFF1E2126) else Color(0xFFFFFFFF),
    )
}
