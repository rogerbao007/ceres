package com.ceres.data.fund
import com.ceres.data.units.FastDouble

/**
 * 基金分红页（`https://fundf10.eastmoney.com/fhsp_<code>.html`）解析。
 *
 * 页面里有两张表：**分红送配详情**（列：年份 / 权益登记日 / 除息日 / 每10份分红 / 分红发放日）
 * 和**拆分详情**（列：年份 / 拆分折算日 / 拆分类型 / 拆分折算比例）。本文件只取分红表，
 * 拆分不取（拆分会改净值基数，混进"每份分红"里会让收益率算错）。
 *
 * 口径坑（实测 2026-11-25）：
 * - 表头写的是 **每 10 份**，`每10份派现金0.1000元` → 每份 0.01 元。字段名就叫 `cashPer10`，
 *   折算成每份由调用方显式做，别在解析里偷偷除 10（A 股年报"每10股派X"踩过同一个坑）。
 * - 从没分过红的基金回 **`暂无分红信息!`**，不是错页 → 空列表。
 * - 年份列是 `2025年` 的**自然年**，不是报告期；跨年分红（12 月登记、次年 1 月发放）以登记日为准。
 */
object FundDividendPage {

    /** 一条分红记录的原文形态（不做单位换算）。 */
    data class Row(
        val year: String,
        val recordDate: String,
        val exDate: String,
        val planText: String,
        val cashPer10: Double?,
        val payDate: String,
    )

    private val ROW = Regex(
        """<tr>\s*<td>(\d{4})年</td>\s*<td>([\d-]{0,10})</td>\s*<td>([\d-]{0,10})</td>\s*<td>([^<]*)</td>\s*<td>([\d-]{0,10})</td>""",
    )
    private val AMOUNT = Regex("""每\s*10\s*份派现金\s*([\d.]+)\s*元""")

    fun parse(html: String): List<Row> {
        if (html.contains("暂无分红信息")) return emptyList()
        val body = html.substringAfter("分红送配详情", html)
        return ROW.findAll(body).map { m ->
            val plan = m.groupValues[4].trim()
            Row(
                year = m.groupValues[1],
                recordDate = m.groupValues[2],
                exDate = m.groupValues[3],
                planText = plan,
                cashPer10 = FastDouble.parse(AMOUNT.find(plan)?.groupValues?.get(1)),
                payDate = m.groupValues[5],
            )
        }.toList()
    }
}
