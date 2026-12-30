package com.ceres.ui.perf

import com.ceres.data.perf.MemoryBudget
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.ui.quant.PoolKind
import com.ceres.ui.quant.PoolStore

/**
 * B13（UI 侧）：把 UI 持有的计算型缓存挂进 [MemoryBudget] 的 CALC 水位闸门，并注册 D-1 的保留名单。
 *
 * 为什么要有这份注册（方案 `preview/build/perf-memory-plan-final.md` §1 B13+D-1 行）：
 *  - 数据层 `MemoryBudget.gates` 只认 `registerCalcBudget` / `registerKeepProvider` 两个槽；
 *    UI 侧不注册，CALC 裁剪就没有持有者、600MB 闸门的 `enforce` 也没有保留名单（会把自选分时/日K也淘汰）。
 *  - `CalcBudget` 只有单槽 → 多个持有者必须先用 [MemoryBudget.CompositeCalcBudget] 合成一个再注册。
 *
 * 本文件包含的持有者（与方案 §1 的归属一致）：
 *  1. **A-03** `CachedNumText` 布局缓存（[LayoutCacheBudget]）：512 条上限，**实测** 511 条增量 1631KB
 *     ≈ 3.19KB/条（`NumTextWrapProbe` 上界臂），`usedBytes` 按该均摊估算；`trimTo` 按 LRU 从头裁条数。
 *     这是 UI 侧唯一体积到 MB 级、且能按条数真正裁掉的持有者。
 *  2. **A-04** QuantOnePage 的派生行（[QuantOneDerivedBudget]）：只是快照 `ScreenHit` 的引用视图
 *     （≤4000 行 × 8B ≈ 32KB），可统计但**不裁**——清掉只会立刻重算同一份列表，没有内存可回收；
 *     `remember` 随页面生命周期释放。
 *  3. **A-06/A-07**（StockScreen/KLineChart 的 remember 派生/图例/tones）：都是单个页面的组合期小对象
 *     （图例 3 个 ArrayList + tones ≤5 个 Color，合计 < 2KB），随页面 dispose 自动释放，**不做持有者**，
 *     也不该为它们引入全局引用（否则反而把页面对象钉在进程里）。
 *  4. **B6** QuantMemo（8 条/10MB）与 QuantSaved 明细在 `ui/quant/QuantData.kt`、`QuantSaved.kt`，
 *     属 perf-data 写权限，由 perf-data 实现并注册（同挂 [composite] 之外的 Composite 亦可），本文件不碰。
 *
 * 做不到按字节精确统计/裁剪的入口：`MainActivity.onTrimMemory(>=TRIM_MEMORY_RUNNING_LOW)` 仍保留
 * `clearLayoutCache()` 作为系统内存压力的兜底（A-03 任务落的那条）。
 *
 * 保留名单（D-1 的 UI 定义）：**自选 + 焦点页 + 邻居 + 量化窗口**，见 [keepSecids]。
 * 注意 `MemoryBudget.enforceResolved` 用 `key.contains(secid)` 匹配缓存 key，所以这里给完整 secid
 * （转债/基金路由只有 code 时给 code，同样能被 `key.contains` 命中）。
 */
object UiMemoryHolders {

    /** 单条 `TextLayoutResult` 的实测均摊内存（bytes）：`NumTextWrapProbe` 511 条增量 1631KB ≈ 3.19KB/条。 */
    const val LAYOUT_BYTES_PER_ENTRY: Long = 3190L

    /** A-04 派生行每行的估算内存：列表引用（压缩 oops 4B）+ 余量，按 8B 计。 */
    const val ROW_BYTES_ESTIMATE: Long = 8L

    /**
     * A-03：`CachedNumText` 进程级布局缓存（[clearLayoutCacheCount] / [trimLayoutCacheTo] / [layoutCacheSize]）。
     */
    class LayoutCacheBudget : MemoryBudget.CalcBudget {
        override fun usedBytes(): Long = layoutCacheSize().toLong() * LAYOUT_BYTES_PER_ENTRY

        override fun trimTo(bytes: Long): Int {
            val target = (bytes.coerceAtLeast(0L) / LAYOUT_BYTES_PER_ENTRY).toInt()
            return trimLayoutCacheTo(target)
        }

        override fun clear(): Int = clearLayoutCacheCount()
    }

    /**
     * A-04：QuantOnePage 派生行（baseRows / rows / shownRows）的只读统计持有者。
     *
     * 为什么 `trimTo`/`clear` 返回 0：这些列表是 `OneState` 快照行对象的引用视图，不持有独立数据；
     * 清空不会释放任何真实内存、只会让 remember 立刻重算同一份排序结果（与 A-04 的「阈值拖动只重排
     * baseRows 一次」收益相悖）。
     *
     * 为什么**不放进 [composite]**：`CompositeCalcBudget.trimTo` 第二轮会对每个持有者调 `trimTo(0)`
     * 直到总字节降到目标以下——一个裁不动的 BC 级持有者只要还在合计里，就会让能裁的布局缓存被一裁到底
     * （实测 650MB 档会从「裁 50%」变成「清空布局缓存」）。所以它只做统计上报，不进合成预算。
     */
    object QuantOneDerivedBudget : MemoryBudget.CalcBudget {
        @Volatile
        private var baseCount: Int = 0

        @Volatile
        private var rowsCount: Int = 0

        @Volatile
        private var shownCount: Int = 0

        /** 由 QuantOnePage 每次成功重组上报（SideEffect）；页面离开时归零。 */
        fun report(base: Int, rows: Int, shown: Int) {
            baseCount = base.coerceAtLeast(0)
            rowsCount = rows.coerceAtLeast(0)
            shownCount = shown.coerceAtLeast(0)
        }

        fun counts(): IntArray = intArrayOf(baseCount, rowsCount, shownCount)

        override fun usedBytes(): Long = (baseCount + rowsCount + shownCount).toLong() * ROW_BYTES_ESTIMATE

        override fun trimTo(bytes: Long): Int = 0

        override fun clear(): Int = 0
    }


    object QuantOneWindow {
        @Volatile
        private var ids: List<String> = emptyList()

        /** 只在内容变化时换引用（阈值拖动会高频触发调用）。 */
        fun setIds(list: List<String>) {
            val prev = ids
            if (prev.size == list.size) {
                var same = true
                for (i in list.indices) {
                    if (prev[i] != list[i]) {
                        same = false
                        break
                    }
                }
                if (same) return
            }
            ids = list.toList()
        }

        fun secids(): Set<String> = ids.toSet()

        fun clear() {
            ids = emptyList()
        }
    }

    private val layoutBudget = LayoutCacheBudget()

    /**
     * 参与合成的持有者列表。为什么是可变列表：`MemoryBudget.registerCalcBudget` 是**单槽**，
     * 而 B6（QuantMemo/QuantSaved，perf-data 的文件）也要挂一个持有者；如果两边各调一次
     * `registerCalcBudget`，后调的那边会把先注册的整个覆盖掉（CALC 裁剪就少了 A-03 这份）。
     * 所以约定：其它 owner 通过 [addCalcHolder] 追加到这里，由 UI 侧唯一一次注册合成实例；
     * 不要直接调 `MemoryBudget.registerCalcBudget`。
     */
    private val holders = java.util.concurrent.CopyOnWriteArrayList<MemoryBudget.CalcBudget>().apply {
        add(layoutBudget)
    }

    @Volatile
    private var installed: Boolean = false

    /** 当前合成视图（`registerCalcBudget` 注册的和这个内容一致；探针/诊断读它）。 */
    val composite: MemoryBudget.CalcBudget
        get() = MemoryBudget.CompositeCalcBudget(holders.toList())

    /** 追加一个 CALC 持有者（如 B6 QuantMemo/QuantSaved）；已安装时立即重建并重新注册。 */
    fun addCalcHolder(holder: MemoryBudget.CalcBudget) {
        if (holder in holders) return
        holders.add(holder)
        if (installed) MemoryBudget.registerCalcBudget(composite)
    }

    /** 移除追加的持有者（A-03 内置布局缓存不可移除）；已安装时立即重建并重新注册。 */
    fun removeCalcHolder(holder: MemoryBudget.CalcBudget) {
        if (holder === layoutBudget || holder !in holders) return
        holders.remove(holder)
        if (installed) MemoryBudget.registerCalcBudget(composite)
    }

    /**
     * 安装 UI 侧的水位持有者与保留名单（在 `CeresRoot` 里以 `DisposableEffect(state)` 调用）。
     * 重复调用幂等；[uninstall] 清掉注册，避免页面/探测销毁后留下悬空 provider。
     */
    fun install(state: AppState) {
        installed = true
        MemoryBudget.registerCalcBudget(composite)
        MemoryBudget.registerKeepProvider { keepSecids(state) }
    }

    fun uninstall() {
        installed = false
        MemoryBudget.registerCalcBudget(null)
        MemoryBudget.registerKeepProvider(null)
        QuantOneWindow.clear()
        QuantOneDerivedBudget.report(0, 0, 0)
    }


    fun keepSecids(state: AppState): Set<String> {
        val out = LinkedHashSet<String>(64)
        fun add(id: String?) {
            if (!id.isNullOrBlank()) out.add(id)
        }
        runCatching { state.watchlist.toList() }.getOrDefault(emptyList()).forEach { add(it) }
        when (val r = runCatching { state.current }.getOrNull()) {
            is Route.Stock -> add(r.secid)
            is Route.ChartFull -> add(r.secid)
            is Route.Metrics -> add(r.secid)
            is Route.BondDetail -> add(r.code)
            is Route.Fund -> add(r.code)
            is Route.Analysis -> {
                add(r.secid)
                r.quantSecids.forEach { add(it) }
                r.quantHits.forEach { add(it.secid) }
            }
            else -> Unit
        }
        if (runCatching { state.current }.getOrNull() is Route.Analysis) {
            runCatching { state.analysisList.toList() }.getOrDefault(emptyList()).forEach { add(it) }
        }
        runCatching {
            add(state.siblingNeighbor(-1)?.first)
            add(state.siblingNeighbor(1)?.first)
        }
        runCatching { PoolStore.load(PoolKind.WATCH).forEach { add(it.secid) } }
        runCatching { PoolStore.load(PoolKind.NEXT).forEach { add(it.secid) } }
        QuantOneWindow.secids().forEach { add(it) }
        return out
    }
}
