package com.ceres.data.eastmoney
import com.ceres.data.units.FastDouble

import com.ceres.data.FinancialReport
import com.ceres.data.FinancialRow
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result


internal object FinancialSource {

    private const val BASE = "https://datacenter-web.eastmoney.com/api/data/v1/get"

    /** datacenter-web 必须带这个 Referer，否则经常被断连（实测）。 */
    private const val REFERER = "https://data.eastmoney.com/"

    /** 最多取 8 期（契约上限）。 */
    private const val MAX_ROWS = 8

    // --------------------------------------------------------------- 入口

    /** secid 形如 `1.600519` / `0.000001` / `116.00700` / `105.AAPL`。 */
    fun load(secid: String): Result<FinancialReport> {
        val id = secid.trim()
        val dot = id.indexOf('.')
        if (dot <= 0) return Result.Err("financials($id): secid 形如 \"1.600519\"")
        val market = id.substring(0, dot)
        val code = id.substring(dot + 1).uppercase()
        if (code.isEmpty()) return Result.Err("financials($id): 缺代码")
        return when (market) {
            // 0=深 1=沪 2=北：同一套 A 股报表
            "0", "1", "2" -> aShare(id, code)
            "116" -> hk(id, code)
            "105" -> us(id, code)
            else -> Result.Err("该市场暂不提供财报（market=$market）")
        }
    }

    // ------------------------------------------------------------- A 股

    /** A 股：业绩报表 + 资产负债表 + 现金流量表，按报告期左连接。 */
    private fun aShare(secid: String, code: String): Result<FinancialReport> {
        val flt = "(SECURITY_CODE=\"$code\")"

        val lico = fetchRows(
            reportName = "RPT_LICO_FN_CPD",
            filter = flt,
            columns = "REPORTDATE,TOTAL_OPERATE_INCOME,PARENT_NETPROFIT,XSMLL,WEIGHTAVG_ROE,BASIC_EPS",
            sortColumn = "REPORTDATE",
        )
        val periods = lico.rows
        if (periods.isEmpty()) {
            return Result.Err("financials($secid): 东财业绩报表无数据" + (lico.error?.let { "（$it）" } ?: ""))
        }

        // 负债率、经营现金流各期可能比业绩报表少（新股/退市），所以按日期做成 map 再补。
        val debt = fetchRows(
            reportName = "RPT_DMSK_FN_BALANCE",
            filter = flt,
            columns = "REPORT_DATE,DEBT_ASSET_RATIO",
            sortColumn = "REPORT_DATE",
        ).rows.associate { dateOf(it) to dbl(it, "DEBT_ASSET_RATIO") }

        val cash = fetchRows(
            reportName = "RPT_DMSK_FN_CASHFLOW",
            filter = flt,
            columns = "REPORT_DATE,NETCASH_OPERATE",
            sortColumn = "REPORT_DATE",
        ).rows.associate { dateOf(it) to dbl(it, "NETCASH_OPERATE") }

        val rows = ArrayList<FinancialRow>(periods.size)
        for (p in periods) {
            val period = dateOf(p)
            if (period.isEmpty()) continue
            rows += FinancialRow(
                period = period,
                revenue = dbl(p, "TOTAL_OPERATE_INCOME"),
                netProfit = dbl(p, "PARENT_NETPROFIT"),
                grossMargin = dbl(p, "XSMLL"),
                roe = dbl(p, "WEIGHTAVG_ROE"),
                debtRatio = debt[period],
                eps = dbl(p, "BASIC_EPS"),
                ocf = cash[period],
            )
        }
        if (rows.isEmpty()) return Result.Err("financials($secid): 报表行缺报告期")
        return Result.Ok(finish(rows, "eastmoney:RPT_LICO_FN_CPD+RPT_DMSK_FN_BALANCE+RPT_DMSK_FN_CASHFLOW"))
    }

    // --------------------------------------------------------------- 港股

    /**
     * 港股：`RPT_HKF10_FN_MAININDICATOR` 一张表就够（实测 00700 返回 16 期）。
     *
     * 字段：`OPERATE_INCOME` 营业额、`HOLDER_PROFIT` 股东应占溢利、`GROSS_PROFIT_RATIO` 毛利率、
     * `ROE_AVG` 平均 ROE、`DEBT_ASSET_RATIO` 资产负债率、`BASIC_EPS` 基本 EPS、`NETCASH_OPERATE` 经营现金流。
     * 同样是**累计口径**（2026 年三季报 = 前三季累计）。
     *
     * 坑：币种随公司而定（00700 报表是人民币、09988 是人民币、部分港股是港元或美元），
     * 这张报表**不回币种**，所以 UI 不要硬写「元」。
     */
    private fun hk(secid: String, code: String): Result<FinancialReport> {
        val padded = if (code.length in 1..4) code.padStart(5, '0') else code
        val data = fetchRows(
            reportName = "RPT_HKF10_FN_MAININDICATOR",
            filter = "(SECURITY_CODE=\"$padded\")",
            columns = "REPORT_DATE,REPORT_TYPE,OPERATE_INCOME,HOLDER_PROFIT,GROSS_PROFIT_RATIO,ROE_AVG," +
                "DEBT_ASSET_RATIO,BASIC_EPS,NETCASH_OPERATE",
            sortColumn = "REPORT_DATE",
        )
        if (data.rows.isEmpty()) {
            return Result.Err("financials($secid): 东财港股主要指标无数据" + (data.error?.let { "（$it）" } ?: ""))
        }
        val rows = data.rows.mapNotNull { r ->
            val period = dateOf(r).ifEmpty { return@mapNotNull null }
            FinancialRow(
                period = period,
                revenue = dbl(r, "OPERATE_INCOME"),
                netProfit = dbl(r, "HOLDER_PROFIT"),
                grossMargin = dbl(r, "GROSS_PROFIT_RATIO"),
                roe = dbl(r, "ROE_AVG"),
                debtRatio = dbl(r, "DEBT_ASSET_RATIO"),
                eps = dbl(r, "BASIC_EPS"),
                ocf = dbl(r, "NETCASH_OPERATE"),
            )
        }
        if (rows.isEmpty()) return Result.Err("financials($secid): 港股报表行缺报告期")
        return Result.Ok(finish(rows, "eastmoney:RPT_HKF10_FN_MAININDICATOR（币种随公司报表，可能非人民币）"))
    }

    // --------------------------------------------------------------- 美股


    private fun us(secid: String, code: String): Result<FinancialReport> {
        val flt = "(SECURITY_CODE=\"$code\")"

        val income = fetchRows(
            reportName = "RPT_USF10_FN_INCOME",
            filter = flt,
            columns = "REPORT_DATE,DATE_TYPE_CODE,STD_ITEM_CODE,AMOUNT",
            sortColumn = "REPORT_DATE",
            pageSize = 400,
        )
        if (income.rows.isEmpty()) {
            return Result.Err("financials($secid): 东财美股利润表无数据" + (income.error?.let { "（$it）" } ?: ""))
        }
        val balance = fetchRows(
            reportName = "RPT_USF10_FN_BALANCE",
            filter = flt,
            columns = "REPORT_DATE,DATE_TYPE_CODE,STD_ITEM_CODE,AMOUNT",
            sortColumn = "REPORT_DATE",
            pageSize = 400,
        )

        // 透视：date → (itemCode → amount)，只留累计口径的报告期。
        val incByPeriod = pivot(income.rows)
        val balByPeriod = pivot(balance.rows)

        val rows = ArrayList<FinancialRow>(MAX_ROWS)
        for ((period, items) in incByPeriod) {
            val revenue = items["004001999"]
            val netProfit = items["004015999"]
            val gross = items["004005999"]
            val b = balByPeriod[period]
            val assets = b?.get("004005999")
            val liab = b?.get("004011999")
            rows += FinancialRow(
                period = period,
                revenue = revenue,
                netProfit = netProfit,
                grossMargin = if (revenue != null && revenue != 0.0 && gross != null) gross / revenue * 100.0 else null,
                roe = null,
                debtRatio = if (assets != null && assets != 0.0 && liab != null) liab / assets * 100.0 else null,
                eps = items["004017003"],
                ocf = null,
            )
        }
        if (rows.isEmpty()) return Result.Err("financials($secid): 美股报表透视后为空（科目代码可能变了）")
        return Result.Ok(
            finish(
                rows,
                "eastmoney:RPT_USF10_FN_INCOME+RPT_USF10_FN_BALANCE（累计口径；ROE/经营现金流美股不提供）",
            )
        )
    }

    /** 长表 → `报告期 → 科目代码 → 金额`，只保留累计口径（001/002/003/004），同科目取第一行。 */
    private fun pivot(items: List<JsonValue>): Map<String, Map<String, Double>> {
        val out = LinkedHashMap<String, LinkedHashMap<String, Double>>()
        for (r in items) {
            val type = r.str("DATE_TYPE_CODE")
            if (type != "001" && type != "002" && type != "003" && type != "004") continue
            val period = dateOf(r)
            if (period.isEmpty()) continue
            val code = r.str("STD_ITEM_CODE")
            val amount = dbl(r, "AMOUNT") ?: continue
            out.getOrPut(period) { LinkedHashMap() }.putIfAbsent(code, amount)
        }
        return out
    }

    // ------------------------------------------------------------- 工具

    /** 排序（报告期降序）+ 上限 8 期 + 同期去重（东财偶尔同一天给两行）。 */
    private fun finish(rows: List<FinancialRow>, source: String): FinancialReport {
        val seen = HashSet<String>()
        val out = rows.sortedByDescending { it.period }.filter { seen.add(it.period) }.take(MAX_ROWS)
        return FinancialReport(rows = out, source = source)
    }

    /** `REPORTDATE`（业绩报表）与 `REPORT_DATE`（其余报表）都有，统一取到 `yyyy-MM-dd`。 */
    private fun dateOf(r: JsonValue): String {
        val raw = r.str("REPORT_DATE").ifEmpty { r.str("REPORTDATE") }
        return if (raw.length >= 10) raw.substring(0, 10) else raw
    }

    /**
     * 取数值字段；`null`、字符串 `"-"`、空串一律当"未披露"返回 null。
     * 这就是「不许填 0」的落点：只有真的拿到 0 才返回 0.0。
     */
    private fun dbl(r: JsonValue, key: String): Double? =
        FastDouble.parse(r.get(key)?.asStringOrNull()?.trim())

    private class Table(val rows: List<JsonValue>, val error: String?)

    /**
     * 打一张报表。`filter` 里的双引号原样写（`(SECURITY_CODE="600519")`），[Em.encode] 会转成 %22。
     * 注意 `sortColumns` 各报表不同：业绩报表是 `REPORTDATE`（无下划线），其余是 `REPORT_DATE`，
     * 传错不算报错、只是**返回空列表**（踩过：一开始给 RPT_LICO_FN_CPD 传 REPORT_DATE，结果 0 行）。
     */
    private fun fetchRows(
        reportName: String,
        filter: String,
        columns: String,
        sortColumn: String,
        pageSize: Int = MAX_ROWS,
    ): Table {
        val url = "$BASE?reportName=$reportName&columns=${Em.encode(columns)}" +
            "&filter=${Em.encode(filter)}&pageSize=$pageSize&pageNumber=1" +
            "&sortColumns=$sortColumn&sortTypes=-1&source=WEB&client=WEB"
        val body = Em.httpGet(url, REFERER) ?: return Table(emptyList(), "datacenter 不可达")
        val json = Json.tryParse(body) ?: return Table(emptyList(), "返回非 JSON")
        val result = json.child("result")
            ?: return Table(emptyList(), json.str("message", "无 result（报表名或参数不对）"))
        return Table(result.list("data"), null)
    }
}
