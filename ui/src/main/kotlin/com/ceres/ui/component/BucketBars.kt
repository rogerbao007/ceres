package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * 资金四档**净额条**（B-081）：中轴对称，正数从中心向右 (inflow 色)、负数从中心向左 (outflow 色)。
 *
 * 为什么是组件而不是页面里现画：`arch-check` 的「裸 `.background(`」门要求页面不直接铺底色，
 * 底色/色块归骨架组件；而且这条东西在个股页与将来的资金页都要用，各写一份就会出现
 * "左边那条往右画、右边那条往左画"（原实现正是这样：一律从左端长，负值也向右）。
 *
 * 调用方只给"这一档的净额 + 全场最大绝对值"，方向与比例都在这里算（`bucketFill`/`bucketIsOutflow`，
 * 同文件纯函数供探针断言）。
 */

/** 四档条的**填充比例**：`|v| / maxAbs`，夹在 [0.02, 1]（极小值不消失、最大值不溢出）。 */
fun bucketFill(v: Double, maxAbs: Double): Float {
    val m = maxAbs.coerceAtLeast(1e-9)
    return (kotlin.math.abs(v) / m).toFloat().coerceIn(0.02f, 1f)
}

/** 这一档是不是"净流出"（流出画在中心线左侧）。 */
fun bucketIsOutflow(v: Double): Boolean = v < 0.0

@Composable
fun BucketBar(
    value: Double,
    maxAbs: Double,
    inflow: Color,
    outflow: Color,
    track: Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
    modifier: Modifier = Modifier,
) {
    val frac = bucketFill(value, maxAbs)
    val outflowSide = bucketIsOutflow(value)
    Box(
        modifier
            .fillMaxWidth()
            // ui-size-ok: 条形厚度是视觉常量（4dp 与资金总条同厚），不是可配置尺寸
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(track),
    ) {
        Row(Modifier.fillMaxSize()) {
            // 左半：只有净流出才有条，从中心向左延伸
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
                if (outflowSide) {
                    Box(
                        Modifier.fillMaxWidth(frac).fillMaxHeight()
                            .background(outflow),
                    )
                }
            }
            // 右半：只有净流入才有条
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                if (!outflowSide) {
                    Box(
                        Modifier.fillMaxWidth(frac).fillMaxHeight()
                            .background(inflow),
                    )
                }
            }
        }
    }
}
