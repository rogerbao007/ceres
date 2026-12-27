package com.ceres.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt


@Composable
fun ThemeCheckBoard(dark: Boolean = true) {
    val diffs = OsColors.verifyDefaults()
    val pass = diffs.isEmpty()
    // 命令行可判读的出口：渲染这张板的同时把结论打到 stdout，

    LaunchedEffect(Unit) {
        println("THEME-CHECK: " + if (pass) "PASS (0 diffs of 40)" else "FAIL " + diffs.joinToString(" | "))
    }
    val bg = if (dark) OsColors.DarkBackground else OsColors.LightBackground
    val fg = if (dark) OsColors.DarkOnSurface else OsColors.LightOnSurface
    val fgVar = if (dark) OsColors.DarkOnSurfaceVariant else OsColors.LightOnSurfaceVariant
    val card = if (dark) OsColors.DarkContainer else OsColors.LightContainerLow
    val hair = if (dark) OsColors.DarkOutlineVariant else OsColors.LightOutlineVariant

    Column(
        Modifier.fillMaxSize().background(bg).padding(horizontal = 16.dp, vertical = 40.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("主题引擎自检", color = fg, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(
            if (dark) "dark · OsTheme(brightness/contrast/seed)" else "light · OsTheme(brightness/contrast/seed)",
            color = fgVar, fontSize = 12.sp,
        )

        Box(Modifier.fillMaxWidth().background(card, OsShapes.card).border(1.dp, hair, OsShapes.card).padding(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (pass) "① 默认参数 = 基线 ✓ PASS" else "① 默认参数 ≠ 基线 ✗ FAIL",
                    color = if (pass) OsColors.DownDark else OsColors.UpDark,
                    fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "OsColors.verifyDefaults().size = ${diffs.size}（20 角色 × 2 模式 = 40 项比对）",
                    color = fgVar, fontSize = 12.sp,
                )
                diffs.take(6).forEach { Text(it, color = OsColors.UpDark, fontSize = 11.sp) }
            }
        }

        // 亮度三档
        Text("② 亮度滑块（0 / 50 / 100）· 表面阶梯", color = fg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BrightCell(scheme(0, 50, dark), dark, "b=0", Modifier.weight(1f))
            BrightCell(scheme(50, 50, dark), dark, "b=50", Modifier.weight(1f))
            BrightCell(scheme(100, 50, dark), dark, "b=100", Modifier.weight(1f))
        }

        // 对比度三档
        Text("③ 对比度滑块（0 / 50 / 100）· 墨色", color = fg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ContrastCell(scheme(50, 0, dark), dark, "c=0", Modifier.weight(1f))
            ContrastCell(scheme(50, 50, dark), dark, "c=50", Modifier.weight(1f))
            ContrastCell(scheme(50, 100, dark), dark, "c=100", Modifier.weight(1f))
        }

        // 种子色
        Text("④ 种子色（涨跌色不动）", color = fg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                OsTuning.DefaultSeed to "默认 #1D5FBF",
                0xFF00897B to "青 #00897B",
                0xFF6750A4 to "紫 #6750A4",
                0xFFB3261E to "红 #B3261E",
            ).forEach { (seed, label) ->
                val s = OsColors.derived(50, 50, seed).let { if (dark) it.dark else it.light }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(34.dp).background(s.primary, RoundedCornerShape(9.dp)))
                    Box(Modifier.size(34.dp).background(s.primaryContainer, RoundedCornerShape(9.dp)))
                    Box(Modifier.size(34.dp).background(s.tertiary, RoundedCornerShape(9.dp)))
                    Box(
                        Modifier.size(34.dp)
                            .background(
                                if (dark) OsColors.UpDark else OsColors.UpLight,
                                RoundedCornerShape(9.dp),
                            ),
                    )
                    Box(
                        Modifier.size(34.dp)
                            .background(
                                if (dark) OsColors.DownDark else OsColors.DownLight,
                                RoundedCornerShape(9.dp),
                            ),
                    )
                    Text(label, color = fgVar, fontSize = 11.sp)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "#" + "%06X".format(s.primary.value.toULong().toLong() and 0xFFFFFF) + " " +
                            OsTuning.contrast(s.primary, s.background).string1(),
                        color = fgVar, fontSize = 10.sp,
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            "涨跌语义色（第 4/5 块）在四种种子下完全相同 —— 红色永远是涨、绿色永远是跌,",
            color = fgVar, fontSize = 10.sp,
        )
        Text("用户换主色不会污染行情语义。", color = fgVar, fontSize = 10.sp)
    }
}

private fun Double.string1(): String = ((this * 10).roundToInt() / 10.0).toString().padStart(4, '0')

private fun Color.hex(): String = "#%08X".format(value.toULong().shr(32).toLong() and 0xFFFFFFFFL)

@Suppress("unused")
private fun Byte.previewOnly() = Unit

private fun scheme(b: Int, c: Int, dark: Boolean) =
    OsColors.derived(b, c, OsTuning.DefaultSeed).let { if (dark) it.dark else it.light }

@Composable
private fun BrightCell(s: androidx.compose.material3.ColorScheme, dark: Boolean, label: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.fillMaxWidth().height(74.dp).background(s.background, OsShapes.control)
                .border(1.dp, s.outlineVariant, OsShapes.control),
        ) {
            Column(
                Modifier.padding(8.dp).align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.fillMaxWidth().height(30.dp).background(s.surfaceContainerHigh, OsShapes.thumb))
                Spacer(Modifier.height(4.dp))
                Text("Aa 12.34", color = s.onSurface, fontSize = 11.sp)
                Text(
                    "涨 +2.35%",
                    color = if (dark) OsColors.UpDark else OsColors.UpLight,
                    fontSize = 10.sp,
                )
            }
        }
        Text(
            "$label  正文 ${OsTuning.contrast(s.onSurface, s.background).string1()}",
            color = if (dark) OsColors.DarkOnSurfaceVariant else OsColors.LightOnSurfaceVariant,
            fontSize = 10.sp,
        )
    }
}

@Composable
private fun ContrastCell(s: androidx.compose.material3.ColorScheme, dark: Boolean, label: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.fillMaxWidth().height(74.dp).background(s.background, OsShapes.control)
                .border(1.dp, s.outlineVariant, OsShapes.control).padding(8.dp),
        ) {
            Column {
                Text("主文 Aa", color = s.onSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text("次文 Aa 8.88", color = s.onSurfaceVariant, fontSize = 11.sp)
                Text("— 分隔线", color = s.outline, fontSize = 10.sp)
            }
        }
        Text(
            "$label  ${OsTuning.contrast(s.onSurface, s.background).string1()} / " +
                OsTuning.contrast(s.onSurfaceVariant, s.background).string1(),
            color = if (dark) OsColors.DarkOnSurfaceVariant else OsColors.LightOnSurfaceVariant,
            fontSize = 10.sp,
        )
    }
}
