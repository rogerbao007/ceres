package com.ceres.data.gate


object SourceTiers {

    /** T1 的令牌目标负载（== 可用令牌上限 = `burst × 0.7`）。 */
    const val T1_LOAD_TARGET = 0.7

    /** 同 (数据集, 标的) 的 T2 顶替，多久之内只许一次（5 分钟）。 */
    const val T2_ONCE_WINDOW_MS = 300_000L

    /**
     * 高风险的源：同时在飞只许这么多个。
     *
     * 依据都是实测过的单请求代价/对方容忍度：`sina-us-bar` 一次 943KB 且 1 QPS 写明；
     * `em-his` 是慢页（回包几秒）；`hithink` 0.8 QPS 且按天计费。
     */
    private val CONCURRENCY = mapOf("sina-us-bar" to 1, "em-his" to 2, "hithink" to 1, "jisilu" to 1)

    /** 这条源属于哪一层（读 `SourceSpec.tier`；spec 不在册时按主力腿算，宁可保守）。 */
    fun of(spec: SourceSpec): LegTier = spec.tier

    /** 按 id 查层（诊断/探针用；查不到按主力腿）。 */
    fun of(id: String): LegTier = SourceRegistry.byId(id)?.tier ?: LegTier.PRIMARY

    /**
     * 该源同时在飞的请求上限：`min(spec.maxConcurrency, 高风险覆盖)`。
     *
     * 数据侧给了 `maxConcurrency`（= 对方能容忍的并发），闸门再加一层"我们已经实测过的"
     * 高风险覆盖：两边取小，谁更保守听谁的。
     */
    fun concurrencyCap(spec: SourceSpec): Int {
        val declared = spec.maxConcurrency.coerceAtLeast(1)
        val risky = CONCURRENCY[spec.id] ?: Int.MAX_VALUE
        return minOf(declared, risky)
    }

    /** 桶的容量上限（就是 `burst`；T1 的"余量"不靠压容量，靠下面的 [reserve]）。 */
    fun tokenCap(spec: SourceSpec): Double = spec.burst.coerceAtLeast(1).toDouble()


    fun reserve(spec: SourceSpec): Double =
        if (spec.tier == LegTier.PRIMARY) (spec.burst * (1.0 - T1_LOAD_TARGET)).coerceAtLeast(0.0) else 0.0
}
