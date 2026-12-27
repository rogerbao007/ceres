package com.ceres.ui.perf

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout

/**
 * 排版压力探针（1.9.12）。
 *
 * ## 为什么要自己数「measure 次数」
 *
 * Compose 没有公开 API 能拿到「一帧里有几个 layout 节点被 measure 了」——
 * `Composition` / `ComposeScene` 都不暴露节点树（离屏场景里连 `scene.roots` 都抛
 * `NotImplementedError`）。能自己埋点的最小钩子就是 `Modifier.layout {}`：
 * **它的 lambda 每被 measure 一次就跑一次**，所以挂在行根节点上，
 * 累计值就等于「这些行一共被 measure 了多少次」。
 *
 * 于是三类数字都能拿到：
 * 1. 滚动中 measure 是否为 0（= 滚动没有触发重排版，只是 content offset）；
 * 2. 一次数据刷新触发多少行 measure（= 刷新帧的真实排版成本）；
 * 3. 改布局（定高 / 去 weight / 去 Spacer）之后这同一批数字降了多少。
 *
 * ## 为什么默认关闭
 *
 * 打开时会多挂一个 layout 节点，本身就有成本，量「有没有 measure」没问题，
 * 但量绝对帧时间会失真。所以生产路径上 [enabled] 恒为 false，
 * `Modifier.probeLayout()` 直接返回 receiver（零节点、零分配），
 * 只有探针在创建场景前把它置 true。
 */
object LayoutProbe {
    /** 探针开关：必须在组合前设置（组合期改变不会立即生效，也没有重组的必要）。 */
    var enabled: Boolean = false

    /** 累计 measure 次数（挂在被埋点节点上的 layout lambda 调用次数）。 */
    var measures: Long = 0L
        private set

    /** 累计 place 次数，用来区分「measure 了但没 place」的情况。 */
    var placements: Long = 0L
        private set

    fun countMeasure() {
        measures++
    }

    fun countPlace() {
        placements++
    }

    fun reset() {
        measures = 0L
        placements = 0L
    }

    fun snapshot(): String = "measures=$measures placements=$placements"
}

/**
 * 给布局节点埋 measure/place 计数。
 *
 * 关闭时返回 receiver 本身（不产生节点），打开时才注入 `Modifier.layout`。
 * 注意 `enabled` 在组合期读一次：探针在场景构建前打开，所以整段生命周期都走同一条分支。
 */
@Composable
fun Modifier.probeLayout(): Modifier =
    if (!LayoutProbe.enabled) this
    else this.layout { measurable, constraints ->
        LayoutProbe.countMeasure()
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            LayoutProbe.countPlace()
            placeable.place(0, 0)
        }
    }

/**
 * 非 Composable 版本的埋点（给不想多一个 `@Composable` 调用点的地方用）。
 *
 * `Modifier.layout` 本身不需要组合上下文，只是 `probeLayout()` 在 Composable 里读
 * [LayoutProbe.enabled] 更自然；这个版本直接读，供 `drawBehind` 之类的地方复用。
 */
fun Modifier.probeLayoutRaw(): Modifier =
    if (!LayoutProbe.enabled) this
    else this.layout { measurable, constraints ->
        LayoutProbe.countMeasure()
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            LayoutProbe.countPlace()
            placeable.place(0, 0)
        }
    }
