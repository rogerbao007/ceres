package com.ceres.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.ui.perf.CachedNumText


internal object NumTextBenchState {
    var tick by mutableIntStateOf(0)
    var frozen by mutableIntStateOf(0)
}

// 行数/列数可调：12×4 是合成基准，24×4 是真实自选页一屏（24 只 × 价格/涨跌/额/量）。
internal var NROWS = 12
internal var NCOLS = 4

@Composable
internal fun BenchNumTextScene(mode: String, still: Boolean = false) {
    val tick = NumTextBenchState.tick
    val frozen = NumTextBenchState.frozen != 0
    val t = if (frozen || still) 0 else tick
    Column(Modifier.fillMaxSize().background(Color(0xFF0B0C0E))) {
        repeat(NROWS) { i ->
            Box(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "股票名称${i}",
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color(0xFFEDEFF2),
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                    )
                    val font = com.ceres.ui.theme.OsFonts.current
                    val tabular = com.ceres.ui.theme.DisplayPrefs.tabularDigits
                    repeat(NCOLS) { c ->
                        val text = if (mode == "E") numUnique(i, c, t) else numFor(i, c, t)
                        val color = if (c == 1) Color(0xFFB01F1F) else Color(0xFFEDEFF2)
                        val size = if (c == 0) 16.sp else 12.sp
                        val w = if (c == 0) 76.dp else 58.dp
                        val weight = if (c == 0) FontWeight.SemiBold else FontWeight.Medium
                        val numStyle = androidx.compose.runtime.remember(font, size, weight, tabular) {
                            androidx.compose.ui.text.TextStyle(
                                fontFamily = font,
                                fontSize = size,
                                fontWeight = weight,
                                letterSpacing = (-0.2).sp,
                                fontFeatureSettings = if (tabular) "tnum" else null,
                            )
                        }
                        if (mode == "A" || mode == "B" || mode == "F") {
                            com.ceres.ui.component.NumText(
                                text = text,
                                color = color,
                                size = size,
                                weight = weight,
                                modifier = Modifier.width(w),

                            )
                        } else {
                            CachedNumText(
                                text = text,
                                // **必须与 NumText 完全同源**：否则像素比对会假红（字体/字号/字距任一不同
                                // 都会把字形全画歪），代价是"缓存版长得不一样"而不是"缓存版更快"。
                                style = numStyle,

                                styleId = "numtext-$c-${size.value}-${weight.weight}",
                                color = color,
                                width = w,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 定宽列对照（模拟 `WatchlistScreen.kt:1345` 的 `Modifier.width(88.dp)` + End 对齐）：
 * 左半用 `NumText(Modifier.width(88.dp), align=End)`，右半用 `CachedNumText(width=88.dp, alignEnd=true)`。
 * 两列内容相同，像素应完全一致——这是"能不能接到真实价格列"的判据。
 */
@Composable
internal fun BenchNumTextFixed(a: Boolean, alphaMod: Float = 1f) {
    Column(Modifier.fillMaxSize().background(Color(0xFF0B0C0E))) {
        val font = com.ceres.ui.theme.OsFonts.current
        val tabular = com.ceres.ui.theme.DisplayPrefs.tabularDigits
        repeat(12) { i ->
            Box(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 14.dp)) {
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    Text("股票名称$i", style = MaterialTheme.typography.bodyLarge, color = Color(0xFFEDEFF2),
                        modifier = Modifier.weight(1f), maxLines = 1)
                    val price = String.format(java.util.Locale.US, "%.2f", 12.34 + i / 10.0)
                    val pct = String.format(java.util.Locale.US, "%+.2f%%", 0.5 + i / 10.0)
                    val priceStyle = androidx.compose.runtime.remember(font, tabular) {
                        androidx.compose.ui.text.TextStyle(fontFamily = font, fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp,
                            fontFeatureSettings = if (tabular) "tnum" else null)
                    }
                    val pctStyle = androidx.compose.runtime.remember(font, tabular) {
                        androidx.compose.ui.text.TextStyle(fontFamily = font, fontSize = 12.sp,
                            fontWeight = FontWeight.Medium, letterSpacing = (-0.2).sp,
                            fontFeatureSettings = if (tabular) "tnum" else null)
                    }
                    Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(88.dp)) {
                        if (a) {
                            com.ceres.ui.component.NumText(price, Color(0xFFB01F1F), 16.sp, FontWeight.SemiBold,
                                modifier = Modifier.width(88.dp).alpha(alphaMod), align = androidx.compose.ui.text.style.TextAlign.End)
                        } else {
                            CachedNumText(price, priceStyle, "fixed-16", Color(0xFFB01F1F), width = 88.dp, alignEnd = true, modifier = Modifier.alpha(alphaMod))
                        }
                        Spacer(Modifier.height(1.dp))
                        if (a) {
                            com.ceres.ui.component.NumText(pct, Color(0xFFEDEFF2), 12.sp, FontWeight.Medium,
                                modifier = Modifier.width(88.dp), align = androidx.compose.ui.text.style.TextAlign.End)
                        } else {
                            CachedNumText(pct, pctStyle, "fixed-12", Color(0xFFEDEFF2), width = 88.dp, alignEnd = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BenchNumTextStill(mode: String) {
    BenchNumTextScene(mode, still = true)
}

/** 最坏档：值永不重复 → 每次都 miss（测"命中率低时会不会反而更慢"）。 */
private fun numUnique(row: Int, col: Int, t: Int): String =
    when (col) {
        0 -> String.format(java.util.Locale.US, "%d.%02d", 1000 + (t + row) % 9000, (t * 7 + row) % 100)
        1 -> String.format(java.util.Locale.US, "%+.2f%%", ((t * 13 + row) % 1900 - 950) / 100.0)
        2 -> String.format(java.util.Locale.US, "%d.%d亿", (t * 3 + row) % 90, (t + row) % 10)
        else -> String.format(java.util.Locale.US, "%d.%d万", (t * 5 + row) % 900, (t * 2 + row) % 10)
    }

/** 12 行 × 4 列的样本值：价格/涨跌/额/量，种类有限（正是缓存能命中的前提）。 */
private fun numFor(row: Int, col: Int, t: Int): String {
    val drift = ((t * (row + 3)) % 97) / 100.0
    return when (col) {
        0 -> String.format(java.util.Locale.US, "%.2f", 12.34 + drift)
        1 -> String.format(java.util.Locale.US, "%+.2f%%", 0.5 + drift)
        2 -> String.format(java.util.Locale.US, "%.2f亿", 1.2 + drift)
        else -> String.format(java.util.Locale.US, "%.1f万", 320.0 + drift)
    }
}
