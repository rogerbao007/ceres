
package com.ceres.android.gpu

import android.util.Log
import com.ceres.data.ScreenFilter
import com.ceres.ui.perf.ComputeEngine
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object OclFilter {

    private const val TAG = "ceres-ocl"

    /** 超过这个行数就不走 GPU：float 精度开始吃亏，转换+上传也不划算。 */
    const val MAX_ROWS = 20_000

    private val lock = ReentrantLock()
    private var handle: Long = 0L
    private var rows: Int = 0

    @Volatile private var probed = false
    @Volatile private var availableCache: Boolean = false
    @Volatile private var detailCache: String = ""

    val available: Boolean
        get() { ensureProbe(); return availableCache }

    val detail: String
        get() { ensureProbe(); return detailCache }

    private fun ensureProbe() {
        if (probed) return
        lock.withLock {
            if (probed) return
            if (!OclNative.loaded) {
                detailCache = "ceres_ocl 未加载"
                availableCache = false
                probed = true
                return
            }
            val ok = try { OclNative.nativeProbe(null) } catch (t: Throwable) {
                Log.w(TAG, "probe 抛异常：${t.message}"); false
            }
            detailCache = try { OclNative.nativeLastDetail() } catch (t: Throwable) { "" }
            availableCache = ok
            probed = true
            Log.i(TAG, if (ok) "OpenCL 可用：$detailCache" else "OpenCL 不可用：$detailCache")
        }
    }

    /**
     * 用 GPU 筛一遍。返回命中行号；失败返回 null 让调用方退回 CPU。
     * 顺序不保证与 CPU 路径一致（GPU 是并行的）——调用方不要依赖顺序。
     */
    fun screen(columns: ComputeEngine.Columns, filter: ScreenFilter, outCap: Int = 64): IntArray? {
        if (!available) return null
        if (columns.size <= 0 || columns.size > MAX_ROWS) return null
        val bounds = boundsOf(filter)

        return lock.withLock {
            try {
                if (handle == 0L || rows != columns.size) {
                    if (handle != 0L) { OclNative.nativeClose(handle); handle = 0L }
                    handle = OclNative.nativeOpen(null)
                    if (handle == 0L) {
                        availableCache = false
                        detailCache = OclNative.nativeLastDetail()
                        Log.w(TAG, "打开会话失败：$detailCache")
                        return@withLock null
                    }
                    rows = 0
                }
                // 行情每 3 秒整体换一遍，所有列都会变 —— 每次全量重传是正确选择。
                // 缓冲是复用的（ocl_upload 里尺寸不变就不重建），所以这里是拷贝不是分配。
                if (!uploadAll(columns, columns.size)) return@withLock null
                rows = columns.size

                val out = IntArray(outCap)
                val total = OclNative.nativeFilter(
                    handle, bounds, flagsOf(filter), requireMissingOf(filter), out, outCap,
                )
                if (total < 0) { Log.w(TAG, "nativeFilter 返回 $total"); return@withLock null }
                // 命中数达到输出容量 = 结果被截断（内核只写前 outCap 个，OCL_OUT_MAX 还可能更小）。
                // 预筛返回"不完整子集"会漏票，所以截断时整体退回 CPU，而不是交半个池子出去。
                if (total >= outCap) {
                    Log.w(TAG, "GPU 命中 $total 行已到输出上限 $outCap，结果被截断，退回 CPU")
                    return@withLock null
                }
                out.copyOf(minOf(total, outCap))
            } catch (t: Throwable) {
                Log.w(TAG, "GPU 筛选异常，退回 CPU：${t.message}")
                null
            }
        }
    }

    private fun uploadAll(c: ComputeEngine.Columns, n: Int): Boolean {
        // 一次性把 double 列转 float。5585 行 × 7 列 ≈ 39k 次转换，实测 <0.05ms。
        val slots = intArrayOf(
            OclNative.SLOT_PCT, OclNative.SLOT_TURNOVER, OclNative.SLOT_PE,
            OclNative.SLOT_CAP, OclNative.SLOT_AMOUNT, OclNative.SLOT_AMPLITUDE, OclNative.SLOT_PRICE,
        )
        val cols = arrayOf(c.pct, c.turnover, c.pe, c.cap, c.amount, c.amplitude, c.price)
        val f = FloatArray(n)
        for (k in slots.indices) {
            val src = cols[k]
            // 市值：Quote.marketCap 是「元」，而 boundsOf() 把市值界换算成「亿」（±1e30 才装得进 float）。
            // 两边必须同一单位，否则有市值条件时 GPU 会把所有票判不通过（亿界 vs 元值）。
            val scale = if (slots[k] == OclNative.SLOT_CAP) 1e-8 else 1.0
            for (i in 0 until n) {
                val v = src[i]
                // NaN/Inf 表示"源没给"（ComputeEngine 的约定）。kernel 用区间比较，
                // NaN 的比较恒 false → 会走进"通过"分支（命中），必须换成不可能命中的哨兵。
                f[i] = if (v.isNaN() || v.isInfinite()) -1e30f else (v * scale).toFloat()
            }
            if (OclNative.nativeUpload(handle, slots[k], f, n) < 0) return false
        }
        return true
    }

    /**
     * ScreenFilter → kernel 的 9 个区间参数。
     * 顺序与 `ocl_filter` 的 bounds 布局逐字一致：
     * [minPct, maxPct, minTurn, maxTurn, minPe, maxPe, minCap亿, maxCap亿, minAmt]
     *
     * **未设的界**传 ±1e30 而不是 0：内核只在对应 flags 位打开时才读这一对，
     * 所以未设时传什么都不影响；但若将来有人漏传 flags，±1e30 是"不限制"，安全侧。
     */
    private fun boundsOf(f: ScreenFilter): FloatArray {
        fun lo(v: Double?) = if (v == null) -1e30f else v.toFloat()
        fun hi(v: Double?) = if (v == null) 1e30f else v.toFloat()
        // 市值：契约单位是"元"，内核收"亿"（float 装不下 3000 亿的元值）
        return floatArrayOf(
            lo(f.minPct), hi(f.maxPct),
            lo(f.minTurnover), hi(f.maxTurnover),
            lo(f.minPe), hi(f.maxPe),
            lo(f.minMarketCap?.div(1e8)), hi(f.maxMarketCap?.div(1e8)),
            lo(f.minAmount),
        )
    }

    /**
     * 哪几个轴参与 —— 逐条对齐 `Screening.legacyPass` 的 `if (filter.minX != null || filter.maxX != null)`。
     *
     * **容易漏的是"只设一边也算参与"**：`minPct=null, maxPct=9` 时必须打开 pct 位，
     * 否则内核跳过该轴 → 涨停股会全都通过 → 命中数虚高。这就是探针里报 1800 vs 1454 的形状。
     */
    private fun flagsOf(f: ScreenFilter): Int {
        var flags = 0
        if (f.minPct != null || f.maxPct != null) flags = flags or 0x1
        if (f.minTurnover != null || f.maxTurnover != null) flags = flags or 0x2
        if (f.minPe != null || f.maxPe != null) flags = flags or 0x4
        if (f.minMarketCap != null || f.maxMarketCap != null) flags = flags or 0x8
        if (f.minAmount != null) flags = flags or 0x10
        return flags
    }

    /** 缺数据是否否决：对齐 `ScreenFilter.legacyMissing`（默认 REQUIRE = 否决）。 */
    private fun requireMissingOf(f: ScreenFilter): Boolean =
        f.legacyMissing == com.ceres.data.Missing.REQUIRE

    fun close() {
        lock.withLock {
            if (handle != 0L) { OclNative.nativeClose(handle); handle = 0L; rows = 0 }
        }
    }
}
