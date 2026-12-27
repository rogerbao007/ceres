package com.ceres.data.eastmoney

import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.JsonValue
import com.ceres.data.StockProfile
import java.net.URLEncoder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 股息与公司简介（A 股）。
 *
 * 两个来源都在东财 datacenter（`datacenter-web.eastmoney.com/api/data/v1/get`），一次报表一次请求：
 *  - **分红**：`RPT_SHAREBONUS_DET`。`PRETAX_BONUS_RMB` 是**每 10 股**税前派息（元），
 *    所以要 /10 才是每股。只认 `ASSIGN_PROGRESS` 含「实施」且金额非空的记录——预案、
 *    预披露、股东大会通过但没除权的都不算（2026-11-22 实测：茅台 2026-06-30 那条是「预披露」、
 *    `PRETAX_BONUS_RMB` 为空，如果不过滤会算出一个 0 元的"最新分红"）。
 *  - **公司简介**：`RPT_F10_ORG_BASICINFO`（`RPT_F10_BASIC_ORGINFO` 也有 ORG_NAME，但
 *    没有 `MAIN_BUSINESS`/`REGIONBK`，所以用前者）。
 *
 * 港股/美股：`RPT_F10_ORG_BASICINFO` 与 `RPT_SHAREBONUS_DET` 都查不到（实测 code=9201 空结果，
 * `RPT_HKF10_*`/`RPT_USF10_ORG_BASICINFO` 全部"报表配置不存在"）→ 返回 `known=false` + 空简介，
 * 由 UI 决定不渲染，绝不编一个 0% 的股息率。
 */
internal object CompanySource {
    private const val HOST = "https://datacenter-web.eastmoney.com/api/data/v1/get"

    /**
     * 探针用：把 F10 主机指到别处（默认 null = 正式主机）。
     *
     * 用途是证明"公司资料取不到不影响看盘"——把这里设成一个必然连不上的地址，
     * `detail()` 仍应成功、`profile == null`、`dividendKnown == false`。
     */
    internal var hostOverride: String? = null
    private const val REFERER = "https://data.eastmoney.com/"

    /** 分红/简介一年才变几次，内存里放一天；键是 secid。 */
    private const val MEM_TTL_MS = 24 * 60 * 60 * 1000L
    private const val MEM_MAX = 256


    private const val NEG_TTL_MS = 60 * 1000L

    /** 失败重试一次，间隔 300ms（别立刻重打：立刻重打大概率撞同一个出口/同一台机器）。 */
    private const val RETRY_DELAY_MS = 300L

    /**
     * 一次查全部的结果。
     * - [dividendKnown]=false 表示"没查到/没这个市场"，`dividendPerShare` 恒 0.0 但**不代表不分红**；
     * - [dividendKnown]=true 且 `dividendPerShare=0.0` 才是"披露过、但没有现金分红"。
     */
    class Info(
        val dividendPerShare: Double,
        val dividendYear: Int,
        val dividendKnown: Boolean,
        val profile: StockProfile?,
    )

    private class Entry(val at: Long, val info: Info, val ttlMs: Long)

    private val memo = HashMap<String, Entry>()

    /**
     * 同一只票的并发请求只打一次网络（一屏里详情/骨架帧/分析可能同时问）。
     *
     * 用 Mutex 而不是 `synchronized`：重试里有 `delay`，Kotlin 2 明确禁止"suspension point
     * 落在 critical section 内"（会直接编译报错），而且持锁阻塞 IO 线程也不划算。
     */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /** 最近一次 load 的可读结论，给探针/日志用：`ok` / `network-fail: …` / `empty-200: …` / `market-unsupported`。 */
    private val notes = HashMap<String, String>()

    suspend fun load(secid: String): Info {
        synchronized(memo) {
            val e = memo[secid]
            if (e != null && System.currentTimeMillis() - e.at < e.ttlMs) return e.info
        }
        // 按 secid 串行化：第二个调用者等第一个写完 memo 后直接命中，不再打一次网络
        if (locks.size > 512) locks.clear()
        val mutex = locks.getOrPut(secid) { Mutex() }
        mutex.withLock {
            synchronized(memo) {
                val e = memo[secid]
                if (e != null && System.currentTimeMillis() - e.at < e.ttlMs) return e.info
            }
            val out = fetchWithRetry(secid)
            synchronized(memo) {
                if (memo.size >= MEM_MAX) memo.clear()
                memo[secid] = Entry(System.currentTimeMillis(), out.info, out.ttlMs)
                notes[secid] = out.note
            }
            return out.info
        }
    }

    // ------------------------------------------------ 分红记录（清单，给 dividendsEx 用）

    private class RowsEntry(val at: Long, val rows: List<com.ceres.data.DividendRecord>)
    private val rowsMemo = HashMap<String, RowsEntry>()

    /**
     * 分红记录清单（A 股，`RPT_SHAREBONUS_DET`）。
     *
     * 与 [fetchDividend]（算股息率那一份）**共用口径但要分两处**：
     *  - 这里要的是"每一期已实施的记录"，UI 一行一条；
     *  - 那里要的是"最近一个完整年度合计"（1 个数字）。
     *  两者都只认 `ASSIGN_PROGRESS` 含「实施」且 `PRETAX_BONUS_RMB > 0`：预案阶段金额是 null，
     *  不筛会多出一条 `10派0元` 的假记录（茅台 2026-06-30 那条就是）。
     *
     * `PRETAX_BONUS_RMB` 是**每 10 股**，所以要 /10 才是 `cashPerShare`。`currency` 恒 CNY。
     * 有条数上限（[limit]），按 `REPORT_DATE` 倒序取最近若干期。
     */
    suspend fun dividendRecords(secid: String, limit: Int): Result<List<com.ceres.data.DividendRecord>> {
        val n = limit.coerceIn(1, 80)
        val key = "$secid#$n"
        synchronized(rowsMemo) {
            val e = rowsMemo[key]
            if (e != null && System.currentTimeMillis() - e.at < MEM_TTL_MS) return Result.Ok(e.rows)
        }
        val secucode = toSecucode(secid) ?: return Result.Err("分红记录只覆盖 A 股（$secid）")
        val url = buildUrl(
            reportName = "RPT_SHAREBONUS_DET",
            filter = "(SECUCODE=\"$secucode\")",
            sortColumns = "REPORT_DATE",
            pageSize = n,
        )
        val body = Em.httpGet(url, REFERER) ?: return Result.Err("分红记录暂时取不到（东财 datacenter）")
        val json = Json.tryParse(body) ?: return Result.Err("分红记录解析失败（东财 datacenter）")
        val raw = json.path("result", "data")?.asArray().orEmpty()
        val out = ArrayList<com.ceres.data.DividendRecord>(raw.size)
        for (r in raw) {
            val status = r.str("ASSIGN_PROGRESS", "").trim()
            if (!status.contains("实施")) continue          // 预案/预披露：金额为空，筛掉
            val per10 = r.num("PRETAX_BONUS_RMB", 0.0)
            if (per10 <= 0.0) continue                       // 送股/转增没有现金：不算分红记录
            val reportDate = r.str("REPORT_DATE", "").take(10)
            out.add(
                com.ceres.data.DividendRecord(
                    period = periodOf(reportDate),
                    exDate = r.str("EX_DIVIDEND_DATE", "").take(10),
                    payDate = "",                            // 东财该表没有"派息日"字段，不猜
                    planText = r.str("IMPL_PLAN_PROFILE", "").trim(),
                    status = status,
                    cashPerShare = per10 / 10.0,
                    currency = "CNY",
                )
            )
        }
        synchronized(rowsMemo) {
            if (rowsMemo.size > 256) rowsMemo.clear()
            rowsMemo[key] = RowsEntry(System.currentTimeMillis(), out)
        }
        return Result.Ok(out)
    }

    /** `2025-12-31` → `2025 年度`；`2025-06-30` → `2025 中报`；`2025-09-30` → `2025 三季报`。 */
    private fun periodOf(reportDate: String): String {
        if (reportDate.length < 10) return reportDate
        val year = reportDate.take(4)
        return when (reportDate.substring(5)) {
            "12-31" -> "$year 年度"
            "06-30" -> "$year 中报"
            "09-30" -> "$year 三季报"
            "03-31" -> "$year 一季报"
            else -> "$year ${reportDate.substring(5)}"
        }
    }

    /** `1.600519` → `600519.SH`；`0.000001` → `000001.SZ`；市场号不认识/非沪深 → null。 */
    internal fun toSecucode(secid: String): String? {
        val head = secid.substringBefore('.', "")
        val code = secid.substringAfter('.', "")
        if (code.length != 6 || code.any { !it.isDigit() }) return null
        return when (head) {
            "1" -> "$code.SH"
            // 北交所在东财 secid 里与深市同市场号（0），代码段是 43/83/87/88/92。
            // 以前一律 `0.→ .SZ`，北交所的分红接口拿 `.SZ` 查 → 恒空（R4 D-07）。
            "0" -> if (code.startsWith("43") || code.startsWith("83") || code.startsWith("87") ||
                code.startsWith("88") || code.startsWith("92")) "$code.BJ" else "$code.SZ"
            else -> null
        }
    }

    /** 最近一次的诊断结论（探针断言"失败可分辨"用）。 */
    internal fun lastNote(secid: String): String? = synchronized(memo) { notes[secid] }

    fun clear() {
        synchronized(memo) { memo.clear(); notes.clear() }
    }

    /** 一次抓取的结论：数据 + 该缓存多久 + 一句可读诊断。 */
    private class Out(val info: Info, val ttlMs: Long, val note: String)

    /**
     * 抓一次；**请求失败（RST/超时/非 200/JSON 坏）就 300ms 后重试一次**。
     *
     * 区分两种"没资料"，文案跟 `np-listapi unreachable` / `np-listapi empty for …` 同风格：
     *  - `network-fail: …`  → 请求失败，**可重试**，60 秒负缓存；
     *  - `empty-200: …`     → 接口 200 但字段缺失/该市场没有这张表，**重试没有意义**，24 小时缓存。
     */
    private suspend fun fetchWithRetry(secid: String): Out {
        var last: Out? = null
        var attempt = 0
        val t0 = System.currentTimeMillis()
        while (attempt < 2) {
            attempt++
            val out = fetch(secid)
            last = out
            val ms = System.currentTimeMillis() - t0
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    "company:$secid",
                    "第${attempt}次 ${out.note}",
                    ms,
                    ok = !out.note.startsWith("network-fail"),
                )
            }
            // 只有"请求失败"才值得重试；200 但没数据重试也还是没数据
            if (!out.note.startsWith("network-fail")) return out
            if (attempt < 2) {
                com.ceres.data.diag.RuntimeLog.warn(
                    "company",
                    "$secid 第1次失败（${out.note}），${RETRY_DELAY_MS}ms 后重试",
                )
                kotlinx.coroutines.delay(RETRY_DELAY_MS)
            }
        }
        val fin = last ?: Out(Info(0.0, 0, false, null), NEG_TTL_MS, "network-fail: unknown")
        return Out(fin.info, NEG_TTL_MS, fin.note)
    }

    private fun fetch(secid: String): Out {
        val code = secid.substringAfter('.', "")
        val market = secid.substringBefore('.', "")
        // 只有 A 股（沪/深/北）有这两张表；指数的 8 位 secid（1.000001）也走这里但会空表
        val suffix = when {
            market == "1" -> "SH"
            market == "0" -> if (isBeijing(code)) "BJ" else "SZ"
            else -> ""
        }
        if (suffix.isEmpty() || code.length != 6) {
            return Out(Info(0.0, 0, false, null), MEM_TTL_MS, "market-unsupported: $secid 不在 F10 覆盖范围")
        }
        // 指数不是公司：SECURITY_CODE 只看数字会让 1.000001（上证指数）撞上 000001（平安银行），
        // 所以先按 secid 把指数挡掉，再靠 SECUCODE 的交易所后缀做第二道隔离。
        if (isIndexSecid(market, code)) {
            return Out(Info(0.0, 0, false, null), MEM_TTL_MS, "market-unsupported: $secid 是指数，没有公司资料")
        }
        val secucode = "$code.$suffix"
        val p = fetchProfile(secucode)
        val d = fetchDividend(code, suffix)
        // 任一条"请求失败" → 整只票走负缓存（下次进来再试）；两条都只是"没数据" → 长缓存
        val fails = ArrayList<String>(2)
        if (p.fail) fails.add("profile")
        if (d.fail) fails.add("dividend")
        if (fails.isNotEmpty()) {
            return Out(
                Info(d.dps, d.year, d.known, p.profile),
                NEG_TTL_MS,
                "network-fail: ${fails.joinToString("+")} 请求失败（$secucode）",
            )
        }
        val empties = ArrayList<String>(2)
        if (p.profile == null) empties.add("profile")
        if (!d.known) empties.add("dividend")
        val note = if (empties.isEmpty()) "ok" else "empty-200: ${empties.joinToString("+")} 无字段（$secucode）"
        return Out(Info(d.dps, d.year, d.known, p.profile), MEM_TTL_MS, note)
    }

    /** 沪市 000xxx 与深市 399xxx 在本项目的 secid 约定里都是指数（个股不会是 1.000001）。 */
    private fun isIndexSecid(market: String, code: String) =
        (market == "1" && code.startsWith("000")) || (market == "0" && code.startsWith("399"))

    private fun isBeijing(code: String) =
        code.startsWith("43") || code.startsWith("83") || code.startsWith("87") ||
            code.startsWith("88") || code.startsWith("92")

    // ---------------------------------------------------------------- 分红


    private class Div(val dps: Double, val year: Int, val known: Boolean, val fail: Boolean)

    private fun fetchDividend(code: String, suffix: String): Div {
        val url = buildUrl(
            reportName = "RPT_SHAREBONUS_DET",
            filter = "(SECUCODE=\"$code.$suffix\")",
            sortColumns = "REPORT_DATE",
            pageSize = 40,
        )
        // 走 Em.httpGet：UA/gzip/超时/RuntimeLog 埋点都是东财这层统一处理的，别自己再造一个客户端
        val body = Em.httpGet(url, REFERER) ?: return Div(0.0, 0, false, fail = true)
        val json = Json.tryParse(body) ?: return Div(0.0, 0, false, fail = true)
        val rows = json.path("result", "data")?.asArray().orEmpty()

        // 会计年度 → 该年度已实施的每 10 股派息合计
        val byYear = LinkedHashMap<Int, Double>()
        val annualDone = HashSet<Int>()
        for (r in rows) {
            val status = r.str("ASSIGN_PROGRESS", "")
            if (!status.contains("实施")) continue
            val per10 = r.num("PRETAX_BONUS_RMB", 0.0)
            val reportDate = r.str("REPORT_DATE", "")
            val year = reportDate.take(4).toIntOrNull() ?: continue
            if (per10 <= 0) continue
            byYear[year] = (byYear[year] ?: 0.0) + per10
            // 年报（12-31）已实施，这个年度才算"完整"
            if (reportDate.contains("-12-31")) annualDone.add(year)
        }
        if (annualDone.isEmpty()) {
            // 没有完整年度（次新股/只在中期分过红）：退回最近一个年度，UI 靠 dividendYear 标注。
            // 注意这里返回 known=true：
            //  - 有金额、但算不出"完整年度" → dps>0、year=最近那个年度；
            //  - 表查到了却一条"已实施现金分红"都没有（如中芯国际）→ dps=0.0、year=0，
            //    含义是**真的没分现金**，不是解析失败（解析失败的路径在上面已经 return fail=true）。
            val latest = byYear.keys.maxOrNull() ?: return Div(0.0, 0, true, fail = false)
            return Div(byYear[latest]!! / 10.0, latest, true, fail = false)
        }
        val year = annualDone.max()
        return Div((byYear[year] ?: 0.0) / 10.0, year, true, fail = false)
    }

    // ---------------------------------------------------------------- 简介

    private class Prof(val profile: StockProfile?, val fail: Boolean)

    private fun fetchProfile(secucode: String): Prof {
        val url = buildUrl(
            reportName = "RPT_F10_ORG_BASICINFO",
            filter = "(SECUCODE=\"$secucode\")",
            pageSize = 1,
        )
        val body = Em.httpGet(url, REFERER) ?: return Prof(null, fail = true)
        val json = Json.tryParse(body) ?: return Prof(null, fail = true)
        val row: JsonValue? = json.path("result", "data")?.asArray()?.firstOrNull()
        if (row == null) return Prof(null, fail = false)
        val fullName = row.str("ORG_NAME", "").trim()
        if (fullName.isEmpty()) return Prof(null, fail = false)
        // EM2016 形如 "食品饮料-饮料-白酒"：取最后一段当"东财行业"，太长的一串在 1080 宽下会折行
        val em2016 = row.str("EM2016", "").trim()
        val industry = if (em2016.contains('-')) em2016.substringAfterLast('-') else em2016
        return Prof(
            StockProfile(
            fullName = fullName,
            industry = industry,
            business = row.str("MAIN_BUSINESS", "").trim(),
            listDate = row.str("LISTING_DATE", "").take(10),
            region = row.str("REGIONBK", "").trim(),
            ),
            fail = false,
        )
    }

    private fun buildUrl(
        reportName: String,
        filter: String,
        sortColumns: String = "",
        pageSize: Int = 1,
    ): String {
        val sb = StringBuilder(hostOverride ?: HOST)
        sb.append("?reportName=").append(enc(reportName))
        sb.append("&columns=ALL")
        sb.append("&pageSize=").append(pageSize)
        sb.append("&pageNumber=1")
        sb.append("&filter=").append(enc(filter))
        if (sortColumns.isNotEmpty()) {
            sb.append("&sortColumns=").append(enc(sortColumns)).append("&sortTypes=-1")
        }
        sb.append("&source=WEB&client=WEB")
        return sb.toString()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
