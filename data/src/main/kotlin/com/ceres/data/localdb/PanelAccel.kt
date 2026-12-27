package com.ceres.data.localdb


object PanelAccel {

    /** 一次批量请求：行主序，stride = m；aux 每只 8 个（含义见 ocl_bridge.c 的 PANEL_SRC 注释）。 */
    interface Impl {
        /** 设备是否可用（内部缓存探测结果，不许在调用线程上做 JIT）。 */
        fun available(): Boolean

        /** 返回 k×[COLS] 的列值（NaN = 缺失）；失败返回 null（原因由实现自己记）。 */
        fun compute(
            m: Int, k: Int,
            close: FloatArray, high: FloatArray, low: FloatArray, vol: FloatArray,
            aux: FloatArray,
        ): FloatArray?

        /** 可读一行，进设置页/诊断。 */
        fun summary(): String
    }

    /**
     * 输出列数，必须等于 `DerivedMatrix.Col.ALL.size`（探针钉住）。
     *
     * 2026-12-14：21 → 29 —— v6 八列（MACD DIF/DEA/柱 · RSI14 · KDJ K/D · BOLL %b/带宽）搬进内核。
     * 搬之前先用 `FloatDriftProbe` 量了 float32 漂移（maxAbs ≤ 1.8e-4，抽样复核门内 0 次越线），
     * 搬之后 CPU 侧不再补算这 8 列。
     */
    const val COLS = 29

    /** 低于这个只数就不值得上 GPU（上传/读回固定开销摊不开）。1500 来自实测交叉点附近。
     *  允许探针改小（否则验证要么真去建 1500 只的库、要么根本跑不到 GPU 分支）。 */
    @Volatile
    var minCodes: Int = 1_500

    /** 每轮抽样复核的只数（不一致就整轮回退）。 */
    const val SAMPLE_CODES = 6

    @Volatile
    var impl: Impl? = null

    /** 最近一次构建走的路径（诊断用，界面/探针直接读它，不是自测值）。 */
    @Volatile
    var lastPath: String = "未构建"
        private set

    fun notePath(text: String) { lastPath = text }
}
