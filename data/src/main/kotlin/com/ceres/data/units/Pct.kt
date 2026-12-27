package com.ceres.data.units


enum class PctBasis(val label: String) {
    /** 相对昨收：跨日比较的唯一正确口径（列表涨跌幅、指数涨跌幅都必须是它）。 */
    PREV_CLOSE("相对昨收"),

    /** 相对上一根 K 线：分时逐点、K 线长按读数用它；**不能**与昨收混用于同一个数字。 */
    PREV_BAR("相对上一根"),

    /** 相对开盘价：只用于"日内从开盘走了多少"，盘前/停牌时不可用。 */
    OPEN("相对开盘"),

    /** 相对本场首个有效点（分时图右轴 0% 的锚点）。 */
    SESSION_START("相对本场首点"),

    /** 相对任意参考价（成本价、区间中点、基准指数）。调用方负责说清参考价是什么。 */
    REF("相对参考价"),
}

/**
 * 按给定口径算百分比。**参考价 ≤0 或出现非有限值一律返回 `null`**，
 * 不返回 0、不返回 NaN、不返回 Double.MAX —— 缺值不许冒充"没涨没跌"。
 *
 * 注意：这里不做除零/负数保护以外的任何"修正"（不取绝对值、不夹取到 ±999%）。
 * 真出现离谱值时该由调用方据 `null`/数值判断是否展示，而不是在算式里悄悄改数。
 */
fun pctChange(now: Double, ref: Double, basis: PctBasis): Double? {
    if (!now.isFinite() || !ref.isFinite() || ref <= 0.0) return null
    if (now <= 0.0) return null
    val v = (now / ref - 1.0) * 100.0
    return if (v.isFinite()) v else null
}
