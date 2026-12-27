package com.ceres.data.eastmoney

import com.ceres.data.Json
import com.ceres.data.Result


internal object DividendSnapshot {

    private const val BASE = "https://datacenter-web.eastmoney.com/api/data/v1/get"
    private const val REFERER = "https://data.eastmoney.com/"
    private const val PAGE = 500
    private const val MAX_PAGES = 24
    private const val TTL_MS = 6L * 3600 * 1000

    data class Brief(val year: String, val cashPerShare: Double)

    @Volatile private var cached: Pair<Long, Map<String, Brief>>? = null

    fun loadCached(): Result<Map<String, Brief>> {
        val now = System.currentTimeMillis()
        val hit = cached
        if (hit != null && now - hit.first < TTL_MS) return Result.Ok(hit.second)
        val fresh = load()
        if (fresh is Result.Ok) cached = now to fresh.value
        return fresh
    }

    /**
     * **只读内存缓存**：不发网络请求，过期也不重拉（可能拿到一份过期表）。
     *
     * 存在的理由：打分路径（`QuantScoreInputs.collect`）**不许发起联网**——
     * 每次刷新量化页都去拉分红整表（最多 `MAX_PAGES=24` 页）会拖慢打分，失败还不缓存→每次重试；
     * 预热由页面入口负责（`QuantWarmup.kickRefresh` 冷启时后台预热一次，见其 KDoc）。
     *
     * @return null = 这个进程还没预热过（不是"没有分红数据"）。
     */
    fun peekCached(): Map<String, Brief>? = cached?.second

    /** 返回 code（6 位）→ 最近年度每股现金分红。 */
    fun load(): Result<Map<String, Brief>> {
        // **不能直接取"最大 REPORT_DATE"**：实测 2026-12-16 那天最大报告期是 `2026-12-31`，
        // 但那一期只有 2 条（尚在预披露），整年合计只有 2 只 —— 于是快照"成功但几乎全空"，
        // 界面照旧说"缺股息率"。所以按年份往回找**第一个真有数据的年度**（≥50 条）。
        // 年度不能只取一个：A 股很多公司是**年度派息**（2025-12-31 那期），只取"最近那个有 50 条以上
        // 的报告期"（2026-06-30 中期）会漏掉这些公司（实测 002379/601336 就因此缺股息率）。
        // 所以取最近 **两个** 有数据的年度，按 code 各留"最近一期"的合计。
        val years = pickYears(2)
        if (years.isEmpty()) return Result.Err("分红表最近几个年度都没有可用数据")
        val out0 = HashMap<String, Brief>(2048)
        for (picked in years) {
            mergeYear(picked, out0)
        }
        if (out0.isEmpty()) return Result.Err("分红表无可用数据（${years.joinToString()}）")
        return Result.Ok(out0)
    }

    private fun mergeYear(picked: String, out: MutableMap<String, Brief>) {
        val rows = fetchYear(picked)
        if (rows.isEmpty()) return
        val sums = HashMap<String, MutableList<Double>>(rows.size * 2)
        for (r in rows) {
            val code = r.str("SECURITY_CODE", "").trim()
            if (code.isEmpty()) continue
            val status = r.str("ASSIGN_PROGRESS", "").trim()
            if (!status.contains("实施")) continue
            val per10 = r.num("PRETAX_BONUS_RMB", 0.0)
            if (per10 <= 0.0) continue
            sums.getOrPut(code) { ArrayList() }.add(per10 / 10.0)
        }
        // 同一个 code 已有一期就不覆盖（years 是从新到旧遍历）
        for ((code, list) in sums) if (code !in out) out[code] = Brief(picked, list.sum())
    }

    /** 从最近报告期往回找"真有实施记录"的年度（12-31 或 06-30 都可能），最多取 [need] 个。 */
    private fun pickYears(need: Int): List<String> {
        val latest = latestYear() ?: return emptyList()
        val base = latest.substring(0, 4).toIntOrNull() ?: return emptyList()
        val found = ArrayList<String>(need)
        for (y in base downTo base - 3) {
            for (suffix in listOf("-12-31", "-06-30")) {
                val cand = "$y$suffix"
                if (cand > latest) continue
                if (fetchYear(cand).size >= 50) {
                    found += cand
                    if (found.size >= need) return found
                }
            }
        }
        return found
    }

    /** 探针用：把内部步骤拆开报数（不做任何判据）。 */
    internal fun debugRun() {
        val y = latestYear()
        println("  latestYear=$y")
        val rows = if (y != null) fetchYear(y) else emptyList()
        println("  rows=${rows.size}")
        rows.take(2).forEach { println("    ${it.str("SECURITY_CODE", "?")} ${it.str("REPORT_DATE", "?")} ${it.num("PRETAX_BONUS_RMB", -1.0)} ${it.str("ASSIGN_PROGRESS", "?")}") }
    }

    /** 最近一个"有已实施分红"的报告期（`2025-12-31` 这种）。 */
    private fun latestYear(): String? = runCatching {
        val url = "$BASE?reportName=RPT_SHAREBONUS_DET&columns=${Em.encode("REPORT_DATE")}" +
            "&pageSize=1&pageNumber=1&sortColumns=REPORT_DATE&sortTypes=-1&source=WEB&client=WEB"
        val body = Em.httpGet(url, REFERER) ?: return@runCatching null
        Json.tryParse(body)?.child("result")?.list("data")?.firstOrNull()
            ?.str("REPORT_DATE", "")?.take(10)?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun fetchYear(year: String): List<com.ceres.data.JsonValue> {
        val acc = ArrayList<com.ceres.data.JsonValue>(2048)
        for (p in 1..MAX_PAGES) {
            val filter = Em.encode("(REPORT_DATE='$year')")
            val url = "$BASE?reportName=RPT_SHAREBONUS_DET" +
                "&columns=${Em.encode("SECURITY_CODE,REPORT_DATE,PRETAX_BONUS_RMB,ASSIGN_PROGRESS")}" +
                "&pageSize=$PAGE&pageNumber=$p&sortColumns=REPORT_DATE&sortTypes=-1" +
                "&source=WEB&client=WEB&filter=$filter"
            val body = Em.httpGet(url, REFERER) ?: break
            val data = Json.tryParse(body)?.child("result")?.list("data") ?: break
            if (data.isEmpty()) break
            acc.addAll(data)
            if (data.size < PAGE) break
        }
        return acc
    }
}
