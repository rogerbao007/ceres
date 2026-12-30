package com.ceres.ui.component

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import com.ceres.data.clock.CacheRevalidate
import com.ceres.data.clock.MarketClock
import kotlinx.coroutines.flow.first


object PageRetain {
    /** LRU 上限：自选+行情两个 tab 约 15 条 key，32 条够用又不至于无限涨。 */
    private const val MAX_ENTRIES = 32

    /** 离屏预览/出图脚本可置 false：每次样张都从干净的初始态开始。 */
    @Volatile
    var enabled: Boolean = true

    /** 探针用可替换时钟（默认系统时钟）：判据里的 nowMs 全从这里取，测试才能不依赖跑的时刻。 */
    @Volatile
    var now: () -> Long = { System.currentTimeMillis() }

    private class Entry(val value: Any?, val at: Long)

    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)

    /**
     * 清空计数：取数回来时 epoch 变了就丢弃写入。
     * 防的是「慢请求在 clear 之后才回来，把旧值又写进清空后的新状态」。
     */
    private var epochValue = 0L
    val epoch: Long get() = synchronized(this) { epochValue }

    fun put(key: String, value: Any?, nowMs: Long = System.currentTimeMillis()) {
        synchronized(this) {
            map[key] = Entry(value, nowMs)
            while (map.size > MAX_ENTRIES) {
                val it = map.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }
    }

    fun get(key: String): Any? = synchronized(this) { map[key]?.value }

    /** 值与写入时刻**原子**读出；`null` 表示没有这一条（值本身可以是 null）。 */
    fun getWithTime(key: String): Pair<Any?, Long>? = synchronized(this) {
        map[key]?.let { it.value to it.at }
    }

    fun clear() {
        synchronized(this) {
            map.clear()
            epochValue++
        }
    }

    fun size(): Int = synchronized(this) { map.size }
}


fun shouldSkipFirstFetch(
    hasRetained: Boolean,
    market: MarketClock.ClockMarket,
    storedAtMs: Long,
    nowMs: Long,
): Boolean {
    if (!hasRetained) return false
    if (storedAtMs > nowMs) return false
    if (CacheRevalidate.isMarketLive(nowMs, market)) return false
    return storedAtMs >= CacheRevalidate.lastCloseBefore(nowMs, market)
}

/**
 * B 方案（tab 根常驻）用：这棵保活组合当前是否处于前台活动态。
 *
 * 隐藏的 tab 仍在组合树里，但它的取数循环要停：A-01 起改为**挂起等待**（[awaitPageActive]），
 * `active == false` 时协程停在 `snapshotFlow` 上不再醒，切回该 tab 立刻继续 —— 没有 2 秒轮询。
 * 用普通 `@Volatile var` 而不是 Compose State：读它发生在协程里，不该触发重组。
 */
class PageGate(initial: Boolean = true) {
    private val state = androidx.compose.runtime.mutableStateOf(initial)

    /**
     * 普通读：在协程里读（`rememberData` 的循环）**不订阅重组**；
     * 在组合期读（如 `LaunchedEffect(..., pageActive)` 的 key）才会跟着切换重组。
     */
    val active: Boolean get() = state.value

    internal fun set(active: Boolean) {
        if (state.value != active) state.value = active
    }
}

/** 当前组合所在 tab 根的活动闸门；`null`（非 tab 根/探针/预览直接调屏幕）一律当活动。 */
val LocalPageGate = staticCompositionLocalOf<PageGate?> { null }

/**
 * A-01 唤醒式等待：隐藏 tab（被 [TabKeepAlive] 保活）时**挂起**，直到回到前台才返回。
 *
 * - `pageGate == null`（非 tab 路由、预览出图、探针、普通 Compose 场景）**一律视为可见、立即返回**。
 *   绝不能写成 `snapshotFlow { pageGate?.active == true }.first { it }` —— null 时永远等不到 true，
 *   非 tab 页面会死锁在加载前（B2 评审点名的坑，回归见 PageRetainProbe「无 LocalPageGate 仍加载」）。
 * - 已经是 active 时直接返回（不建 flow，不挂起）。切回 tab 由 `PageGate.set` 写 State 唤醒。
 */
suspend fun awaitPageActive(pageGate: PageGate?) {
    if (pageGate == null || pageGate.active) return
    snapshotFlow { pageGate.active }.first { it }
}

/**
 * B 方案的保活壳：`content` 永远留在组合里，只有 [active] 时参与测量/绘制。
 *
 * - 隐藏时**不测量**子节点（`layout(0,0){}`）→ 不布局、不绘制，只付组合维持的代价；
 * - 通过 [LocalPageGate] 把活动态交给子树里的取数循环（`rememberData` 系列）：
 *   `active == false` 时协程挂起在 [awaitPageActive] 上（A-01：无轮询唤醒），回到前台立刻恢复。
 */
@Composable
fun TabKeepAlive(active: Boolean, content: @Composable () -> Unit) {
    // 初值直接取 active：首帧的 LaunchedEffect 可能在 SideEffect 之前就跑起来（隐藏页一挂载就取数）
    val gate = remember { PageGate(active) }
    SideEffect { gate.set(active) }
    CompositionLocalProvider(LocalPageGate provides gate) {
        Box(
            Modifier.layout { measurable, constraints ->
                if (active) {
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                } else {
                    layout(0, 0) {}
                }
            },
        ) { content() }
    }
}
