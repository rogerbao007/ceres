
package com.ceres.android.gpu

import android.util.Log

object OclNative {

    private const val TAG = "ceres-ocl"

    /** native 库是否加载成功。加载失败不影响任何功能，只是加速不可用。 */
    val loaded: Boolean = try {
        System.loadLibrary("ceres_ocl")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "ceres_ocl 加载失败：${t.message}")
        false
    }

    /**
     * 探测：能不能用 OpenCL，用什么设备。
     * @param paths 留空即用 native 内置的候选清单（MNN 那几条 + 我们补的 32/64 位布局）。
     */
    external fun nativeProbe(paths: Array<String>?): Boolean

    /** 最近一次 probe/open 的详细说明（设备信息，或"为什么不可用"）。 */
    external fun nativeLastDetail(): String

    /** 打开会话，返回 native 句柄（0 = 失败）。 */
    external fun nativeOpen(paths: Array<String>?): Long

    /** 关闭会话。传 0 安全。 */
    external fun nativeClose(handle: Long)

    /** 上传一列 float。返回上传的行数，负数 = 出错。 */
    external fun nativeUpload(handle: Long, slot: Int, data: FloatArray, len: Int): Int

    /**
     * 用已上传的列执行筛选。
     * @param bounds  [minPct, maxPct, minTurn, maxTurn, minPe, maxPe, minCap亿, maxCap亿, minAmt]
     * @param flags   位掩码：bit0 pct / bit1 turnover / bit2 pe / bit3 cap / bit4 amount。
     *                **没开的轴内核连读都不读** —— 与 CPU 的 `if (filter.minPct != null || …)` 一致。
     * @param requireMissing 缺数据是否否决（对应 `ScreenFilter.legacyMissing == Missing.REQUIRE`）
     * @param out     命中索引写回（长度即上限）
     * @return 命中总数（可能大于 out.size），负数 = 出错
     */
    external fun nativeFilter(
        handle: Long, bounds: FloatArray, flags: Int, requireMissing: Boolean,
        out: IntArray, outCap: Int,
    ): Int

    // ── slot 编号，必须与 ocl_bridge.h 的 OCL_SLOT_* 逐字一致 ──
    const val SLOT_PCT = 0
    const val SLOT_TURNOVER = 1
    const val SLOT_PE = 2
    const val SLOT_CAP = 3
    const val SLOT_AMOUNT = 4
    const val SLOT_AMPLITUDE = 5
    const val SLOT_PRICE = 6
}
