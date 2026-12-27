package com.ceres.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp


enum class WidthClass { COMPACT, MEDIUM, EXPANDED }

/**
 * 当前窗口的排布计划（`ResponsiveFrame` 在 App 层 provide 一次；页面读它做多列）。
 *
 * 默认值用 393dp 手机档：任何没被 `ResponsiveFrame` 包住的宿主（探针直调页面、单测）
 * 拿到的都是"手机布局"，与今天一致，不会因为没有 provider 就崩。
 */
val LocalLayoutPlan = staticCompositionLocalOf { layoutPlan(393f) }

/** 一页的排布计划。纯数据：UI 读它、探针断言它，一处判据两处受益。 */
data class LayoutPlan(
    val widthClass: WidthClass,
    /** 内容列上限（居中使用）。 */
    val contentMaxWidth: Dp,
    /** 是否双栏（个体页 = 图 + 盘口；自选页 = 两列列表）。 */
    val twoPane: Boolean,
    /** 个股页主图最小高度：修 B-107 的"800dp 下 5:1 拉扁"。 */
    val chartMinHeight: Dp,
    /** 主图宽高比上限（width/height）：超过就加高，而不是继续横向拉伸。 */
    val chartMaxAspect: Float,
    /** 关键指标/盘口等统计块列数。 */
    val statColumns: Int,
    /** 自选/池子列表的列数。 */
    val listColumns: Int,
    /** 行情页指数卡一排几张（定宽，不再 `weight(1f)` 平摊 → 修 B-108 的"间距大"）。 */
    val indexTilesPerRow: Int,
    /** 指数卡单张宽度（定宽；`indexTilesPerRow × 宽度 + 间距 ≤ contentMaxWidth`）。 */
    val indexTileWidth: Dp,
)

/** 排版判据（纯函数，探针直接调；`fontScale` 只影响字号，不影响这几条阈值，先保留参数以便日后接 125% 字号审计）。 */
fun layoutPlan(widthDp: Float, fontScale: Float = 1.0f): LayoutPlan {
    @Suppress("UNUSED_PARAMETER") val fs = fontScale
    val wc = when {
        widthDp < 600f -> WidthClass.COMPACT
        widthDp < 840f -> WidthClass.MEDIUM
        else -> WidthClass.EXPANDED
    }
    return when (wc) {
        // 手机：与既有 `contentMaxWidth = 720.dp` 完全一致，单列、单栏、主图维持现状（≥220dp）
        WidthClass.COMPACT -> LayoutPlan(
            widthClass = wc,
            contentMaxWidth = 720.dp,
            twoPane = false,
            chartMinHeight = 220.dp,
            chartMaxAspect = 2.6f,
            statColumns = 1,
            listColumns = 1,
            indexTilesPerRow = 0, // 0 = 维持原来的 weight(1f) 三张平摊（手机宽度本来就刚好）
            indexTileWidth = 0.dp,
        )
        // 600–839：竖拿平板/分屏。双栏从这一档开始（再窄会把图挤成柱子）
        WidthClass.MEDIUM -> LayoutPlan(
            widthClass = wc,
            contentMaxWidth = 760.dp,
            twoPane = true,
            chartMinHeight = 300.dp,
            chartMaxAspect = 2.2f,
            statColumns = 2,
            listColumns = 2,
            indexTilesPerRow = 3,
            indexTileWidth = 232.dp,
        )
        // ≥840：横拿/桌面。列更宽，仍双栏（三栏会让盘口一行太长），指数 4 张一排
        WidthClass.EXPANDED -> LayoutPlan(
            widthClass = wc,
            contentMaxWidth = 980.dp,
            twoPane = true,
            chartMinHeight = 360.dp,
            chartMaxAspect = 2.0f,
            statColumns = 2,
            listColumns = 2,
            indexTilesPerRow = 4,
            indexTileWidth = 232.dp,
        )
    }
}

/**
 * 主图高度：**先按宽度给比例，再拿最小高度兜底**（B-107 的正解）。
 *
 * 原来 `Charts.kt` 的主图吃 `Modifier.fillMaxWidth().height(220.dp)`：宽度跟着屏走（720/800+），
 * 高度钉死 → 800dp 下是 5:1 的扁条。这里反过来：高度 = max(最小高度, 宽/最大宽高比)。
 */
fun chartHeightFor(availableWidth: Dp, plan: LayoutPlan): Dp {
    val byAspect = (availableWidth.value / plan.chartMaxAspect)
    return byAspect.dp.takeIf { it > plan.chartMinHeight } ?: plan.chartMinHeight
}


@Composable
fun ResponsiveFrame(modifier: Modifier = Modifier, content: @Composable (LayoutPlan) -> Unit) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val plan = layoutPlan(maxWidth.value)
        Box(
            Modifier
                .fillMaxHeight()
                .widthIn(max = plan.contentMaxWidth)
                .align(Alignment.TopCenter),
        ) {
            CompositionLocalProvider(LocalLayoutPlan provides plan) {
                content(plan)
            }
        }
    }
}
