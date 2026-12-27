package com.ceres.data


internal object ValuationMerge {

    /** 一次合并的输入：现有行 + 暂存值 + 当前时刻 + 过期判定窗口。 */
    data class Stash(
        val pe: Double,
        val pb: Double,
        val cap: Double,
        val floatCap: Double,
        val turnover: Double,
        val at: Long,
    )

    /** stash 是否还在有效期内（规则②）。 */
    fun fresh(s: Stash, nowMs: Long, cooldownMs: Long): Boolean {
        // 未来时间戳（时钟回拨）当作有效：它比"当成过期"更不容易造成"永远不补"
        val age = nowMs - s.at
        return age < cooldownMs
    }

    /**
     * 合并一只票：返回该补的字段（`null` 表示这个字段不必动）。
     *
     * 规则①在调用点已经做过一次整体短路（`pe>0 && pb>0` 直接不动），
     * 但这里仍然逐字段再判一次 —— 因为"PE 有、PB 没有"是最常见的真实形态，
     * 整体短路会让 PB 永远补不上。
     */
    fun fill(qPe: Double, qPb: Double, qCap: Double, qFloatCap: Double, qTurnover: Double, s: Stash) =
        Fill(
            pe = if (qPe > 0.0) qPe else s.pe,
            pb = if (qPb > 0.0) qPb else s.pb,
            marketCap = if (qCap > 0.0) qCap else s.cap,
            floatCap = if (qFloatCap > 0.0) qFloatCap else s.floatCap,
            turnover = if (qTurnover > 0.0) qTurnover else s.turnover,
        )

    data class Fill(
        val pe: Double,
        val pb: Double,
        val marketCap: Double,
        val floatCap: Double,
        val turnover: Double,
    )
}
