package com.ceres.ui.perf

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 1.9.7 滑动渲染压力：**滚动中冻结重活**的统一开关。
 *
 * 为什么需要它：滚动时每一帧都在重新绘制可见行，而行里最贵的东西（sparkline 的 Path 构建 +
 * 渐变填充）跟"这一帧滚动到哪"毫无关系 —— 数据没变，只是行在屏幕上移动了。
 * 把这些每帧重算的东西冻住，滚动结束后 150ms 解冻（留一段缓冲，避免停止瞬间抖一下）。
 *
 * 为什么用全局状态而不是给每个调用点加参数：`Sparkline` 在自选行、指数卡、转债行、详情页都在用，
 * 逐处传参很容易漏一处。绘制层读的是 `ScrollFreeze.frozen` 这个快照状态 —— 读发生在 draw 阶段，
 * 只让 draw 失效、**不触发重组**，比 CompositionLocal 更便宜（后者会让读它的组合整体重组）。
 *
 * [forceFrozen] 只给探针用（离屏渲染里模拟不了真实手指滑动的完整时间线时，用它做同一份
 * 渲染路径的 A/B 对照），生产路径永远由 [rememberScrollFrozen] 从 `isScrollInProgress` 驱动。
 */
object ScrollFreeze {

    /** 停止滚动后再等这么久才解冻：松手瞬间还有一段惯性/回弹，立刻解冻等于白冻。 */
    const val RELEASE_MS = 150L

    private val _frozen = mutableStateOf(false)

    /** 当前是否处于「冻结重活」状态（Compose 状态下发，读取它会参与重组）。 */
    var frozen: Boolean
        get() = _frozen.value
        set(value) {
            _frozen.value = value
        }

    /** 仅供探针：不看真实滚动状态，强制冻结/解冻。 */
    @Volatile
    var forceFrozen: Boolean = false

    /** 冻结核心里真正省掉的工作量，给文档和探针提供数字。 */
    private val frozenDraws = AtomicInteger()
    private val fullDraws = AtomicInteger()
    private val frozenNanos = AtomicLong()

    fun countFrozen(nanos: Long) {
        frozenDraws.incrementAndGet()
        frozenNanos.addAndGet(nanos)
    }

    fun countFull() {
        fullDraws.incrementAndGet()
    }

    /** 行内容被组合（重组）的次数：滚动期这个数应该接近 0，否则就是"每帧都在重组"。 */
    private val rowComposes = AtomicInteger()

    fun countRow() = rowComposes.incrementAndGet()

    fun rowComposes(): Int = rowComposes.get()

    fun resetCounters() {
        rowComposes.set(0)
        frozenDraws.set(0)
        fullDraws.set(0)
        frozenNanos.set(0)
    }

    private val pinnedHolds = AtomicInteger()
    private val pinnedCommits = AtomicInteger()

    fun countPinnedHold() = pinnedHolds.incrementAndGet()

    fun countPinnedCommit() = pinnedCommits.incrementAndGet()

    /** 冻结期被压住的数据更新次数（探针读它证明"这条路径真的在省活"）。 */
    fun pinnedHolds(): Int = pinnedHolds.get()

    fun pinnedStats(): String = "冻结期压住数据更新 ${pinnedHolds.get()} 次 · 解冻后提交 ${pinnedCommits.get()} 次"

    fun stats(): String {
        val f = frozenDraws.get()
        val t = fullDraws.get()
        val avg = if (f == 0) 0.0 else frozenNanos.get().toDouble() / f / 1000.0
        return "冻结绘制 $f 次（均 ${"%.1f".format(java.util.Locale.US, avg)}µs） · 全量绘制 $t 次 · 冻结中 ${if (frozen) "是" else "否"}"
    }
}



@Composable
fun <T> rememberPinned(frozen: Boolean, value: T): T {
    val holder = remember { arrayOfNulls<Any?>(1) }
    if (!frozen) {
        if (holder[0] !== value) {
            if (holder[0] != null) ScrollFreeze.countPinnedCommit()
            holder[0] = value
        }
        return value
    }
    val held = holder[0] ?: run {
        holder[0] = value
        return value
    }
    if (held !== value) ScrollFreeze.countPinnedHold()
    @Suppress("UNCHECKED_CAST")
    return held as T
}

/**
 * 「一条龙」版本：`val pinned = rememberPinnedList()` + `LazyColumn(state = pinned.state)`。
 *
 * 为什么把它做成一个类型而不是让每页自己写两行：滚动冻结要成立必须**同时**做到三件事
 * （列表有 state、行有稳定 key、行有 contentType），漏一件就退化成"每帧全量重建"，
 * 而漏了在运行时不报错、只是慢 —— 这种约定靠文档传不住的，靠类型传得住。
 *
 * 用法（铺到每个列表页只需这三处）：
 * ```
 * val pinned = rememberPinnedList()
 * LazyColumn(state = pinned.state) {
 *     items(list, key = { it.id }, contentType = { "row" }) { row ->
 *         ScrollFreeze.countRow()          // 探针数它，证明滚动期不重组
 *         RowContent(pinned.frozen && data)
 *     }
 * }
 * ```
 * `Sparkline` 不用管：它自己读 `ScrollFreeze.frozen`（draw 阶段读，只失效 draw）。
 */
class PinnedList(val state: LazyListState, val frozen: Boolean)

@Composable
fun rememberPinnedList(): PinnedList {
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    return PinnedList(state, rememberScrollFrozen(state))
}

/**
 * 页面级开关：滚动中为 true，停止后 [ScrollFreeze.RELEASE_MS] 毫秒回落为 false。
 *
 * 用 `distinctUntilChanged` + `collectLatest`：连续滚动期间只发一次 true，
 * `collectLatest` 会在"停→又滑"时取消上一个未到期的解冻，不会出现解冻一帧又冻回去的抖动。
 */
@Composable
fun rememberScrollFrozen(state: LazyListState): Boolean {
    var frozen by remember(state) { mutableStateOf(false) }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress || ScrollFreeze.forceFrozen }
            .distinctUntilChanged()
            .collectLatest { moving ->
                if (moving) {
                    frozen = true
                    ScrollFreeze.frozen = true
                } else {
                    delay(ScrollFreeze.RELEASE_MS)
                    frozen = false
                    ScrollFreeze.frozen = false
                }
            }
    }
    return frozen
}

