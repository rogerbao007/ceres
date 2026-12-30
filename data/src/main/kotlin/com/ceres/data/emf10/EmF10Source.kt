package com.ceres.data.emf10
import com.ceres.data.units.FastDouble

import com.ceres.data.DividendRecord
import com.ceres.data.Result
import com.ceres.data.StockProfile
import com.ceres.data.eastmoney.Em
import com.ceres.data.Json
import com.ceres.data.JsonValue


object EmF10Source {

    private const val HOST = "https://datacenter.eastmoney.com"
    private const val PATH = "/securities/api/data/v1/get"
    private const val TIMEOUT_MS = 8_000
    private const val REFERER = "https://emweb.securities.eastmoney.com/"
    private const val MAX_DIVIDENDS = 40

    /** 港股 116.*、美股 105/106/107.*；A 股资料走东财另一条腿（`CompanySource`），这里不接。 */
    fun supports(secid: String): Boolean {
        val h = secid.substringBefore('.')
        if (h == "116") return secid.substringAfter('.').length == 5
        return (h == "105" || h == "106" || h == "107") && secid.substringAfter('.').isNotBlank()
    }

    /** 过滤条件：港股用 `SECUCODE="00700.HK"`，美股用 `SECURITY_CODE="AAPL"`（**不猜 `.O/.N/.P` 后缀**）。 */
    internal fun filterOf(secid: String): String? {
        if (!supports(secid)) return null
        val code = secid.substringAfter('.').trim()
        val h = secid.substringBefore('.')
        return if (h == "116") "(SECUCODE%3D%22$code.HK%22)" else "(SECURITY_CODE%3D%22$code%22)"
    }

    private fun url(report: String, secid: String, pageSize: Int): String {
        val f = filterOf(secid) ?: return ""
        return "$HOST$PATH?reportName=$report&columns=ALL&pageNumber=1&pageSize=$pageSize&filter=$f"
    }

    /** 公司资料。**空 = 该标的没有资料（ETF）**，返回 `Ok(StockProfile())` 由 UI 显示「暂无」；接口错才是 `Err`。 */
    suspend fun profile(secid: String): Result<StockProfile> {
        if (!supports(secid)) return Result.Err("该市场不提供公司资料（$secid）")
        val report = if (secid.startsWith("116.")) "RPT_HKF10_INFO_ORGPROFILE" else "RPT_USF10_INFO_ORGPROFILE"
        val text = Em.httpGet(url(report, secid, 1), REFERER, Charsets.UTF_8, TIMEOUT_MS)
            ?: return Result.Err("公司资料源暂不可达（东财 F10）")
        val rows = rowsOf(text) ?: return Result.Err("公司资料返回格式异常（东财 F10）")
        val row = rows.firstOrNull()
        // 空 = 没有记录（ETF），不是失败
        if (row == null) return Result.Ok(StockProfile())
        return Result.Ok(toProfile(row, secid.startsWith("116.")))
    }

    /** 分红记录。**空 = 从未派息**（小米 / ETF），返回 `Ok(emptyList())`。 */
    suspend fun dividends(secid: String): Result<List<DividendRecord>> {
        if (!supports(secid)) return Result.Err("该市场不提供分红记录（$secid）")
        val hk = secid.startsWith("116.")
        val report = if (hk) "RPT_HKF10_INFO_DIVIDEND" else "RPT_USF10_INFO_DIVIDEND"
        val text = Em.httpGet(url(report, secid, MAX_DIVIDENDS), REFERER, Charsets.UTF_8, TIMEOUT_MS)
            ?: return Result.Err("分红记录源暂不可达（东财 F10）")
        val rows = rowsOf(text) ?: return Result.Err("分红记录返回格式异常（东财 F10）")
        return Result.Ok(rows.mapNotNull { toDividend(it, hk) })
    }

    // ---------------------------------------------------------------- 解析

    private fun rowsOf(text: String): List<JsonValue>? {
        val root = runCatching { Json.parse(text) }.getOrNull() ?: return null
        val result = root.child("result") ?: return emptyList()
        val data = result.child("data") ?: return emptyList()
        return data.asArray()
    }

    private fun JsonValue.str(key: String): String? =
        child(key)?.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 映射到 `StockProfile` 的**五个渲染字段**。多出来的 30 个字段（董事长/员工数/审计师/注册资本…）
     * 一律不进契约：UI 草图里没有位置，塞进去就是给以后挖坑（`OsMetrics` 无人用被删的教训）。
     */
    internal fun toProfile(row: JsonValue, hk: Boolean): StockProfile {
        val fullName = row.str("ORG_NAME") ?: ""
        val industry = row.str("BELONG_INDUSTRY") ?: ""
        // 港股资料里没有"主营业务"字段；美股有 ORG_PROFILE（长文本），这里不往里塞（UI 那格显示行业+地域就够）
        val business = if (hk) "" else ""
        val listDate = (row.str("LISTING_DATE") ?: "").take(10)
        // ADDRESS 是中英双语用 `;` 分隔（香港湾仔…;深圳市南山区…），地域取注册地
        val region = row.str("REG_PLACE") ?: row.str("COUNTRY") ?: ""
        return StockProfile(fullName = fullName, industry = industry, business = business, listDate = listDate, region = region)
    }

    /**
     * 方案原文 → (每股, 币种)。**只有一处数字才算得出来**，多数字（含特别股息）一律 null。
     *
     * 支持的写法（实测样本）：`每股派港币5.3元`、`每1股派0.27美元股息`、`每1份派1.88883美元股息`。
     * 分母按字面处理：`每10股派3元` → 0.3/股（这是交易所公告的固定写法，不是猜）。
     * 说不清就 null，UI 显示「未标注」——**绝不拿 TTM 或平均数冒充**。
     */
    internal fun parsePlan(text: String): Pair<Double?, String?> {
        val currency = when {
            text.contains("港元") || text.contains("港币") -> "HKD"
            text.contains("美元") -> "USD"
            text.contains("人民币") -> "CNY"
            text.contains("新加坡元") -> "SGD"
            else -> null
        }
        // ① 优先认"每N股/份…派X"的固定句式：分母 N 是公告口径，不是歧义数字
        val m = Regex("""每\s*(\d+(?:\.\d+)?)?\s*[股份]?\s*派\s*([^0-9]*?)\s*(\d+(?:\.\d+)?)""").find(text)
        if (m != null) {
            val denom = FastDouble.parse(m.groupValues[1]) ?: 1.0
            val amount = FastDouble.parse(m.groupValues[3])
            // 句式里除金额外还有别的数字（如"派0.5元及特别股息0.2元"）→ 不猜
            val rest = text.removeRange(m.range.first, m.range.last + 1)
            if (amount != null && denom > 0 && Regex("""\d""").containsMatchIn(rest)) return null to currency
            if (amount != null && denom > 0) return amount / denom to currency
        }
        val nums = Regex("""\d+(?:\.\d+)?""").findAll(text).toList()
        if (nums.size != 1) return null to currency
        return FastDouble.parse(nums[0].value) to currency
    }

    private fun toDividend(row: JsonValue, hk: Boolean): DividendRecord? {
        val plan = row.str("PLAN_EXPLAIN") ?: return null
        val period = row.str("ASSIGN_PERIOD")
        if (period == null && plan.isEmpty()) return null
        val (perShare, ccy) = parsePlan(plan)
        return DividendRecord(
            period = period ?: "",
            exDate = (row.str("EX_DIVIDEND_DATE") ?: "").take(10),
            payDate = ((if (hk) row.str("DIVIDEND_DATE") else row.str("BONUS_PAY_DATE")) ?: "").take(10),
            planText = plan,
            status = row.str("ASSIGN_PROGRESS") ?: row.str("ASSIGN_TYPE") ?: "",
            cashPerShare = perShare,
            currency = ccy,
        )
    }
}
