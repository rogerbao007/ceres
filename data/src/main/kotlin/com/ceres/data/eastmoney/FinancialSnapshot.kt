package com.ceres.data.eastmoney
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result


internal object FinancialSnapshot {

    private const val BASE = "https://datacenter-web.eastmoney.com/api/data/v1/get"
    private const val REFERER = "https://data.eastmoney.com/"

    /** 单页上限：实测 500 是 datacenter 允许的最大值，6015 只 → 13 页。 */
    private const val PAGE = 500

    /** 翻页硬上限（防"报告期选错把所有历史都拉下来"）。当前只需 13 页。 */
    private const val MAX_PAGES = 24

    data class Brief(val reportDate: String, val roe: Double?, val ocfToProfit: Double?, val netProfit: Double? = null)

    data class Loaded(val reportDate: String, val byCode: Map<String, Brief>, val pages: Int)

    /** 最近一个已披露报告期（`2025-09-30`）。取不到返回 null。 */
    fun latestReportDate(): String? {
        val url = "$BASE?reportName=RPT_LICO_FN_CPD&columns=${Em.encode("REPORTDATE")}" +
            "&pageSize=1&pageNumber=1&sortColumns=REPORTDATE&sortTypes=-1&source=WEB&client=WEB"
        val body = Em.httpGet(url, REFERER) ?: return null
        val row = Json.tryParse(body)?.child("result")?.list("data")?.firstOrNull() ?: return null
        return dateOf(row)
    }

    @Volatile private var cached: Pair<Long, Loaded>? = null

    /** 缓存有效期：6 小时。财报是季度数据，盘前刷一次就够。 */
    private const val TTL_MS = 6L * 3600 * 1000

    /**
     * 带内存缓存的整批（**所有调用方共用这一份**）。
     *
     * 为什么缓存放在这里而不是各 Repository：数据层有两个入口会用到它
     * （`EastmoneyRepository` 与持有 A 股腿的 `GlobalRepository`），各存一份就会出现
     * "同一个进程里拉两遍全市场"（52 次请求）。
     */
    fun loadCached(): Result<Loaded> {
        val now = System.currentTimeMillis()
        val hit = cached
        if (hit != null && now - hit.first < TTL_MS) return Result.Ok(hit.second)
        val fresh = load()
        if (fresh is Result.Ok) cached = now to fresh.value
        return fresh
    }

    /**
     * 一个报告期至少要有这么多家公司的数据才算"可用"。
     *
     * 为什么需要这条：`latestReportDate()` 取的是**接口里最大的报告期**，而报告期是"预定日期"，
     * 不是"已披露日期"。每年 12 月底～1 月中（年报预披露窗口）、4 月/8 月/10 月开头，
     * 新报告期只有几十家披露，接口照样回它 —— 于是整批财务 95% 的票是空，
     * 而这份空结果还会被缓存 6 小时（R4 D-08）。A 股约 5000+ 家，2000 是"明显不完整"的安全线。
     */
    private const val MIN_ROWS = 2000

    /** 上一个报告期（12-31 → 同年前三季，03-31 → 上一年年报）。internal 供探针 R4W2Probe 校验回退链。 */
    internal fun prevPeriod(date: String): String? = runCatching {
        val y = date.substring(0, 4).toInt()
        when (date.substring(5)) {
            "03-31" -> "${y - 1}-12-31"
            "06-30" -> "$y-03-31"
            "09-30" -> "$y-06-30"
            "12-31" -> "$y-09-30"
            else -> null
        }
    }.getOrNull()

    /** 整批：返回 code（6 位）→ Brief。失败返回 Err（调用方自己决定降级）。 */
    fun load(): Result<Loaded> {
        var date = latestReportDate() ?: return Result.Err("datacenter 未返回最近报告期")
        // 最新报告期没铺开（预披露窗口）就退一个季度；最多退 2 次，避免一路退到"很久以前"。
        var lico = fetchAll("RPT_LICO_FN_CPD", "(REPORTDATE='$date')",
            "SECURITY_CODE,REPORTDATE,WEIGHTAVG_ROE,PARENT_NETPROFIT", "REPORTDATE")
        var back = 0
        while (lico.rows.size < MIN_ROWS && back < 2) {
            val prev = prevPeriod(date) ?: break
            date = prev
            back++
            lico = fetchAll("RPT_LICO_FN_CPD", "(REPORTDATE='$date')",
                "SECURITY_CODE,REPORTDATE,WEIGHTAVG_ROE,PARENT_NETPROFIT", "REPORTDATE")
        }
        if (lico.rows.isEmpty()) return Result.Err("业绩报表无数据（报告期 $date）${lico.error?.let { "（$it）" } ?: ""}")
        val cash = fetchAll("RPT_DMSK_FN_CASHFLOW", "(REPORT_DATE='$date')",
            "SECURITY_CODE,REPORT_DATE,NETCASH_OPERATE", "REPORT_DATE")

        val ocf = HashMap<String, Double>(cash.rows.size)
        for (r in cash.rows) {
            val code = codeOf(r) ?: continue
            val v = dbl(r, "NETCASH_OPERATE") ?: continue
            ocf[code] = v
        }

        val out = HashMap<String, Brief>(lico.rows.size)
        for (r in lico.rows) {
            val code = codeOf(r) ?: continue
            val roe = dbl(r, "WEIGHTAVG_ROE")
            val profit = dbl(r, "PARENT_NETPROFIT")
            val cashFlow = ocf[code]
            val ratio = if (profit != null && cashFlow != null && profit > 0.0) {
                (cashFlow / profit).takeIf { it.isFinite() }
            } else null
            out[code] = Brief(date, roe, ratio, profit)
        }
        return Result.Ok(Loaded(date, out, lico.pages))
    }

    // ------------------------------------------------------------ 内部

    private class Table(val rows: List<JsonValue>, val pages: Int, val error: String?)

    /** 翻完这张报表（最多 [MAX_PAGES] 页）。任何一页失败都返回已拿到的部分 + error 文案。 */
    private fun fetchAll(reportName: String, filter: String, columns: String, sortColumn: String): Table {
        val rows = ArrayList<JsonValue>(PAGE * 4)
        var pages = 0
        var err: String? = null
        for (n in 1..MAX_PAGES) {
            val url = "$BASE?reportName=$reportName&columns=${Em.encode(columns)}" +
                "&filter=${Em.encode(filter)}&pageSize=$PAGE&pageNumber=$n" +
                "&sortColumns=$sortColumn&sortTypes=1&source=WEB&client=WEB"
            val body = Em.httpGet(url, REFERER)
            if (body == null) { err = "第 $n 页不可达"; break }
            val result = Json.tryParse(body)?.child("result")
            if (result == null) { err = "第 $n 页无 result"; break }
            val page = result.list("data")
            if (page.isEmpty()) break
            rows += page
            pages = result.num("pages").toInt()
            if (n >= pages) break
        }
        return Table(rows, pages, err)
    }

    private fun codeOf(r: JsonValue): String? {
        val c = r.get("SECURITY_CODE")?.asStringOrNull()?.trim()
        return if (c.isNullOrEmpty()) null else c
    }

    private fun dateOf(r: JsonValue): String? {
        val d = r.get("REPORTDATE")?.asStringOrNull()?.trim() ?: return null
        return d.substringBefore(' ').takeIf { it.length >= 10 }
    }

    private fun dbl(r: JsonValue, key: String): Double? =
        FastDouble.parse(r.get(key)?.asStringOrNull()?.trim())
}
