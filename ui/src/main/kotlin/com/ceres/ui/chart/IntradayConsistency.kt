// gate: full

package com.ceres.ui.chart


internal enum class IntradaySkew {
    NONE,
    /** 分时峰值高于快照的最高价。 */
    PEAK_ABOVE_HIGH,
    /** 分时末点与快照相价不符（收盘后末点**必须**等于现价）。 */
    LAST_NOT_PRICE,
    BOTH,
}

internal fun intradaySkewOf(
    prices: List<Double>,
    quoteHigh: Double,
    quotePrice: Double,
    tolFraction: Double = 0.001,
): IntradaySkew {
    val valid = prices.filter { it > 0.0 && it.isFinite() }
    if (valid.isEmpty() || quoteHigh <= 0.0 || quotePrice <= 0.0) return IntradaySkew.NONE
    val tol = maxOf(quoteHigh, quotePrice) * tolFraction
    val peakOut = valid.max() > quoteHigh + tol
    val lastOut = kotlin.math.abs(valid.last() - quotePrice) > tol
    return when {
        peakOut && lastOut -> IntradaySkew.BOTH
        peakOut -> IntradaySkew.PEAK_ABOVE_HIGH
        lastOut -> IntradaySkew.LAST_NOT_PRICE
        else -> IntradaySkew.NONE
    }
}
