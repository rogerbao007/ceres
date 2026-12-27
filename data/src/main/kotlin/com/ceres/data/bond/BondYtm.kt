package com.ceres.data.bond

import java.util.Calendar
import java.util.TimeZone


object BondYtm {

    /** 个人投资者利息税（20%）。 */
    const val TAX_RATE = 0.20

    /**
     * 算 YTM，返回**百分数**（如 `3.85` 表示 3.85%）。
     *
     * @param price 现价（元/张，面值 100 口径）
     * @param flows 未来现金流（元/张），`t` 是距今天的年数
     * @return 无解（现金流不足/价格非正）返回 null
     */
    fun ytm(price: Double, flows: List<CashFlow>): Double? {
        if (price <= 0.0 || flows.isEmpty()) return null
        val positive = flows.filter { it.amount > 0.0 && it.t >= -1e-9 }
        if (positive.isEmpty()) return null
        fun npv(r: Double): Double =
            positive.sumOf { it.amount / Math.pow(1.0 + r, it.t) }
        var lo = -0.99
        var hi = 5.0
        val fLo = npv(lo) - price
        val fHi = npv(hi) - price
        if (fLo * fHi > 0) {
            // 价格高到连 -99% 折现都低于它，或低到 500% 折现还高于它：数据不可能，判无解
            return null
        }
        repeat(200) {
            val mid = (lo + hi) / 2
            val fMid = npv(mid) - price
            if (Math.abs(fMid) < 1e-10) return mid * 100.0
            if (fLo * fMid <= 0) hi = mid else lo = mid
        }
        return (lo + hi) / 2 * 100.0
    }

    /**
     * 按票息阶梯生成未来现金流。
     *
     * @param couponRates 每一年的票面利率（%），下标 0 = 第一年
     * @param valueDate 起息日 `yyyy-MM-dd`（票息周年日以它为基准）
     * @param expireDate 到期日 `yyyy-MM-dd`
     * @param maturityPct 到期赎回价（占面值 %，107 表示 107 元）；0 = 按面值 100 计
     * @param afterTax 是否扣 20% 利息税
     * @param nowMs 今天（毫秒），测试可注入
     */
    fun flows(
        couponRates: List<Double>,
        valueDate: String,
        expireDate: String,
        maturityPct: Double,
        afterTax: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): List<CashFlow> {
        if (couponRates.isEmpty()) return emptyList()
        val start = parseDate(valueDate) ?: return emptyList()
        val end = parseDate(expireDate) ?: return emptyList()
        if (end <= nowMs) return emptyList()
        val mat = if (maturityPct in 100.0..200.0) maturityPct else 100.0
        val out = ArrayList<CashFlow>(couponRates.size)
        for (i in couponRates.indices) {
            val payMs = anniversary(start, i + 1)
            if (payMs <= nowMs) continue
            val isLast = payMs >= end - 86_400_000L || i == couponRates.lastIndex
            // 末期：到期赎回价**已含**最后一期年度利息（条款原文括号里那句），只再加面值
            val gross = if (isLast) mat else couponRates[i]
            val principal = if (isLast) 100.0 else 0.0
            val interest = if (isLast) (mat - 100.0) else couponRates[i]
            val amount = if (afterTax) principal + interest * (1.0 - TAX_RATE) else principal + interest
            if (amount > 0.0) out.add(CashFlow(t = (payMs - nowMs) / 365.0 / 86_400_000.0, amount = amount))
            if (isLast) break
            if (gross <= 0.0) break
        }
        return out
    }

    /** 起息日的第 n 个周年（毫秒）。用 Calendar 而不是 java.time：本模块要能在任意 Android API 上跑。 */
    private fun anniversary(startMs: Long, n: Int): Long {
        val c = Calendar.getInstance(TZ).apply {
            timeInMillis = startMs
            add(Calendar.YEAR, n)
        }
        return c.timeInMillis
    }

    private fun parseDate(s: String): Long? {
        if (s.length < 10) return null
        val y = s.substring(0, 4).toIntOrNull() ?: return null
        val m = s.substring(5, 7).toIntOrNull() ?: return null
        val d = s.substring(8, 10).toIntOrNull() ?: return null
        if (m !in 1..12 || d !in 1..31) return null
        return Calendar.getInstance(TZ).apply {
            clear()
            set(y, m - 1, d, 15, 0, 0)
        }.timeInMillis
    }

    private val TZ = TimeZone.getTimeZone("Asia/Shanghai")
}

/**
 * 一笔未来现金流。
 *
 * @param t 距今天的年数（实际天数 / 365）
 * @param amount 金额（元/张，面值 100 口径；税前/税后由生成它的 [BondYtm.flows] 决定）
 */
data class CashFlow(val t: Double, val amount: Double)
