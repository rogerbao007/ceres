package com.ceres.ui.bond

import com.ceres.data.Missing
import com.ceres.data.NumCond
import com.ceres.data.Tri
import com.ceres.data.bond.ConvertibleBond
import com.ceres.data.bond.RedeemStatus


data class BondScreenFilter(
    /** 现价（元/张）。 */
    val price: NumCond? = null,
    /** 转股溢价率 %。 */
    val premium: NumCond? = null,
    /** 双低 = 现价 + 溢价率（点数）。 */
    val doubleLow: NumCond? = null,
    /** 剩余规模（亿元面值）。 */
    val remainSizeYi: NumCond? = null,
    /** 剩余年限（年）。 */
    val yearsLeft: NumCond? = null,
    /** 税前到期收益率 %（没有票息数据时为 null）。 */
    val ytm: NumCond? = null,
    /** 强赎状态多选；空 = 不限。 */
    val redeem: Set<RedeemStatus> = emptySet(),
    /** 正股是否 ST：`NO` 常用（避开正股有退市风险的债）。正股名缺失时进 missing。 */
    val stockSt: Tri = Tri.ANY,
) {
    val isEmpty: Boolean
        get() = price == null && premium == null && doubleLow == null && remainSizeYi == null &&
            yearsLeft == null && ytm == null && redeem.isEmpty() && stockSt == Tri.ANY

    val activeCount: Int
        get() = listOfNotNull(price, premium, doubleLow, remainSizeYi, yearsLeft, ytm).size +
            (if (redeem.isEmpty()) 0 else 1) + (if (stockSt == Tri.ANY) 0 else 1)


    fun summary(): String {
        if (isEmpty) return "不限条件"
        val parts = mutableListOf<String>()
        cond(price, "价") { fmt(it) }.let { if (it.isNotEmpty()) parts += "价${it}元" }
        cond(premium, "溢价") { fmt(it) }.let { if (it.isNotEmpty()) parts += "溢价${it}%" }
        cond(doubleLow, "双低") { fmt(it) }.let { if (it.isNotEmpty()) parts += "双低${it}" }
        cond(remainSizeYi, "剩余") { fmt(it) }.let { if (it.isNotEmpty()) parts += "剩余${it}亿" }
        cond(yearsLeft, "剩余年限") { fmt(it) }.let { if (it.isNotEmpty()) parts += "剩${it}年" }
        cond(ytm, "YTM") { fmt(it) }.let { if (it.isNotEmpty()) parts += "YTM${it}%" }
        if (redeem.isNotEmpty()) parts += "强赎：" + redeem.joinToString("/") { it.zh }
        if (stockSt != Tri.ANY) parts += if (stockSt == Tri.NO) "正股非ST" else "仅正股ST"
        return parts.joinToString(" · ")
    }

    private fun cond(c: NumCond?, label: String, f: (Double) -> String): String {
        if (c == null || c.isEmpty) return ""
        val lo = c.min?.let { (if (c.minOpen) ">" else "≥") + f(it) }
        val hi = c.max?.let { (if (c.maxOpen) "<" else "≤") + f(it) }
        return when {
            lo != null && hi != null -> "${f(c.min!!)}~${f(c.max!!)}"
            lo != null -> lo
            else -> hi.orEmpty()
        }
    }

    // 统一走数据层的口径（显示层不许自己拼格式串，见 tools/format_check.py 的门）
    private fun fmt(v: Double): String = com.ceres.data.units.Units.fmtCompact(v)
}

/** 一次判定的结果：留下的、以及每只缺了什么（界面上要能显示"这只缺 YTM，未参与判定"）。 */
data class BondFilterResult(
    val kept: List<ConvertibleBond>,
    /** code → 缺失的条件名（中文，直接可显示）。 */
    val missing: Map<String, List<String>>,
) {
    val keptCount: Int get() = kept.size
    fun missingOf(code: String): List<String> = missing[code].orEmpty()
}

/**
 * 单只判定。
 *
 * 返回 `Pair<是否留下, 缺了哪些项>`。缺项**不影响留下**（除非该条件写了 `REQUIRE`），
 * 这是"未参与判定"的定义：既不算满足、也不算违反。
 */
fun BondScreenFilter.matches(b: ConvertibleBond): Pair<Boolean, List<String>> {
    val missing = mutableListOf<String>()
    var ok = true

    // 先剔除"没有可交易价"的债（未上市/停牌）：它不是"某个条件缺数据"，而是**这只票不该出现在结果里**。

    // 比"不参与判定"更误导（其它页面遇到停牌股也是直接剔除）。
    if (b.price <= 0.0) return false to emptyList()

    fun num(c: NumCond?, value: Double?, label: String) {
        if (c == null || c.isEmpty) return
        when (c.matches(value)) {
            true -> Unit
            false -> ok = false
            null -> if (c.missing == Missing.REQUIRE) ok = false else missing += label
        }
    }

    // 现价 0 = 未上市/停牌，视作缺值而不是"0 元的债"
    num(price, b.price.takeIf { it > 0.0 }, "现价")
    num(premium, b.convPremium.takeIf { b.convValue > 0.0 && b.price > 0.0 }, "转股溢价率")
    num(
        doubleLow,
        if (b.convValue > 0.0 && b.price > 0.0) b.price + b.convPremium else null,
        "双低值",
    )
    num(remainSizeYi, b.remainSize.takeIf { it > 0.0 }, "剩余规模")
    num(yearsLeft, b.remainYears.takeIf { it > 0.0 }, "剩余年限")
    num(ytm, b.ytmPreTax, "到期收益率")
    if (redeem.isNotEmpty()) {
        if (b.redeemStatus == RedeemStatus.UNKNOWN) missing += "强赎状态" else if (b.redeemStatus !in redeem) ok = false
    }
    if (stockSt != Tri.ANY) {
        val isSt = b.stockName.contains("ST", ignoreCase = true)
        if (b.stockName.isBlank()) {
            missing += "正股名称"
        } else {
            val wantSt = stockSt == Tri.YES
            if (isSt != wantSt) ok = false
        }
    }
    return ok to missing
}

/** 批量判定（保持入参顺序，界面上的顺序由调用方再排）。 */
fun List<ConvertibleBond>.applyBondFilter(f: BondScreenFilter): BondFilterResult {
    if (f.isEmpty) return BondFilterResult(this, emptyMap())
    val kept = ArrayList<ConvertibleBond>(size)
    val missing = LinkedHashMap<String, List<String>>()
    for (b in this) {
        val (ok, miss) = f.matches(b)
        if (ok) {
            kept += b
            if (miss.isNotEmpty()) missing[b.code] = miss
        }
    }
    return BondFilterResult(kept, missing)
}
