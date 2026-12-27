package com.ceres.data.us

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.NewsItem
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.Em
import com.ceres.data.keys.KeyStore

/**
 * Finnhub（`finnhub.io/api/v1`）——**只服务美股**。
 *
 * ## 能力边界（2026-11-24 用真 Key 实测，免费档）
 *
 * | 端点 | 结果 |
 * |---|---|
 * | `/quote?symbol=AAPL` | ✅ `c(现价)/d(涨跌额)/dp(涨跌幅%)/h/l/o/pc(昨收)/t(秒级时间戳)`，**没有 volume、没有 name** |
 * | `/stock/profile2?symbol=AAPL` | ✅ `name/country/currency/exchange/ipo/marketCapitalization(百万美元)/shareOutstanding(百万股)` |
 * | `/stock/metric?symbol=AAPL&metric=all` | ✅ 52 周高低、各周期收益率、换手等（可补估值） |
 * | `/company-news?symbol=AAPL&from=&to=` | ✅ 标题/时间/来源/摘要/链接 |
 * | `/search?q=apple` | ✅ 11 条（含 A 股 `603020.SS`，**但只给符号不建议当搜索腿**） |
 * | `/stock/candle` | ❌ `You don't have access to this resource.`（日线与 5 分钟都要付费档） |
 * | 指数 `^GSPC` | ❌ `Market data subscription required for CFD indices.` |
 *
 * 所以 Finnhub 在这套架构里是**两条腿**：美股**新闻**（我们港美资讯本来就薄）+ 美股**快照兜底**
 * （价格可信、但要借 `profile2` 补 `name`；量/额它不给，必须留 0 让上层显示「—」）。
 * **不做 K 线**——接了 candle 就是"看起来接了"。
 */
object FinnhubClient {

    private const val BASE = "https://finnhub.io/api/v1"
    const val SOURCE_ID = "finnhub"

    private val INDEX_CODES = setOf("DJI", "DJIA", "IXIC", "NDX", "INX", "SPX", "GSPC", "HSI")

    fun configured(): Boolean = KeyStore.has(SOURCE_ID)

    private fun key(): String? = KeyStore.get(SOURCE_ID)

    fun symbolOf(secid: String): String? {
        val code = secid.substringAfter('.', "").uppercase().trim()
        if (code.isEmpty() || !code.all { it.isLetterOrDigit() || it == '.' }) return null
        if (code in INDEX_CODES) return null
        return code
    }

    private fun get(path: String): JsonValue? {
        val k = key() ?: return null
        val sep = if (path.contains('?')) '&' else '?'
        // `interactive = false`：profile2/metric 是详情页的**补字段**请求（各 1.3–1.8s），

        val body = Em.httpGet("$BASE$path${sep}token=$k", timeoutMs = 8_000, interactive = false)
            ?: return null
        val root = Json.parseLoose(body) ?: return null
        // 免费档的拒绝也是 200：`{"error":"You don't have access to this resource."}`
        if (root is JsonValue.Obj && root.str("error").isNotEmpty()) {
            RuntimeLog.warn("finnhub", "$path → ${root.str("error")}")
            return null
        }
        return root
    }

    /** 公司资料：**补 `name` 与总市值**（`marketCapitalization` 单位是百万美元）。 */
    suspend fun profile(secid: String): Result<JsonValue.Obj> {
        if (!configured()) return Result.Err("未配置 API Key（设置 → 数据源 → Finnhub）")
        val sym = symbolOf(secid) ?: return Result.Err("Finnhub 只做美股个股")
        val o = get("/stock/profile2?symbol=$sym") as? JsonValue.Obj
            ?: return Result.Err("Finnhub profile2 无数据（$sym）")
        return Result.Ok(o)
    }

    /**
     * 批量快照：`/quote` 每只一次（官方没有批量端点），**name 借 `profile2` 补**。
     *
     * 为什么要补：`Quote.name` 是竞速闸门 `validate()` 的硬条件之一（name 空判脏），
     * 不补的话这条腿永远打不赢、白烧额度（同花顺也踩过同一个坑）。
     */
    suspend fun quotes(secids: List<String>): Result<List<Quote>> {
        if (!configured()) return Result.Err("未配置 API Key（设置 → 数据源 → Finnhub）")
        val out = ArrayList<Quote>(secids.size)
        val errs = ArrayList<String>()
        // profile2 是**慢变**数据（公司名/市值一天变一次，IPO 后就定死），而 `/quote` 是秒级。
        // 原实现每只票每轮都要 quote+profile2 两次 HTTP（60 次/分的免费档直接被砍半），
        // 且 profile2 单次 1.3–1.8s，比 quote 慢一倍。
        // 这里按 secid 缓存 10 分钟：**同一轮批量内只补一次**，跨轮也只多打一次。
        // 缓存不落盘 —— 它只用来省额度，不是数据源。
        for (secid in secids) {
            val sym = symbolOf(secid) ?: continue
            val q = get("/quote?symbol=$sym") as? JsonValue.Obj ?: run { errs += "$sym 无响应"; null } ?: continue
            val price = q.num("c").takeIf { it > 0.0 } ?: run { errs += "$sym 现价为 0"; null } ?: continue
            val prev = q.num("pc")
            val prof = profileOf(sym) ?: continue   // 没名字就不交（会被闸门判脏）
            val name = prof.str("name").ifEmpty { null } ?: continue
            out += Quote(
                secid = secid,
                code = sym,
                name = name,
                price = price,
                prevClose = prev,
                open = q.num("o").let { if (it > 0.0) it else price },
                high = q.num("h").let { if (it > 0.0) it else price },
                low = q.num("l").let { if (it > 0.0) it else price },
                // 量/额：`/quote` 与 `profile2` 都不给。按 `Quote.volume` 的仓库约定，0 = "该源不给这一列"，
                // 界面据此显示「—」；**不要写成那些看起来像真数的估计值**。
                volume = 0.0,
                amount = 0.0,
                // marketCapitalization 是百万美元
                marketCap = (prof.num("marketCapitalization")) * 1_000_000.0,
                quoteAt = (q.num("t") * 1000.0).toLong(),
            )
        }
        if (out.isEmpty()) return Result.Err("Finnhub：" + errs.joinToString("；").ifEmpty { "无数据" })
        return Result.Ok(out)
    }

    /** profile2 的 10 分钟内存缓存（只省额度，**不落盘、不进缓存账本**）。 */
    private const val PROFILE_TTL_MS = 10 * 60 * 1000L

    private class CachedProfile(val body: JsonValue.Obj, val at: Long)

    /** 上限 256 条：美股自选再多也不会超过这个量级，超了按最早写入的丢。 */
    private val profileCache = object : LinkedHashMap<String, CachedProfile>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedProfile>?): Boolean =
            size > 256
    }

    private fun profileOf(sym: String): JsonValue.Obj? {
        val now = System.currentTimeMillis()
        synchronized(profileCache) {
            profileCache[sym]?.let { if (now - it.at <= PROFILE_TTL_MS) return it.body }
        }
        val o = get("/stock/profile2?symbol=$sym") as? JsonValue.Obj ?: return null
        synchronized(profileCache) { profileCache[sym] = CachedProfile(o, now) }
        return o
    }


    data class Valuation(
        val peTtm: Double = 0.0,
        val pb: Double = 0.0,
        val marketCap: Double = 0.0,
        val shareOutstandingM: Double = 0.0,
        val industry: String = "",
        val currency: String = "",
        val exchange: String = "",
        /** 源自己声称的 52 周最高/最低（`metric.52WeekHigh/52WeekLow`），0 = 源没给。 */
        val high52w: Double = 0.0,
        val low52w: Double = 0.0,
        val known: Boolean = false,
    )

    /**
     * 纯解析（探针离线可测）：`profile` 是 `/stock/profile2` 的整包，`metric` 是 `/stock/metric` 里的 `metric` 子对象。
     *
     * 三处容易错的地方，这里一次说清：
     * 1. `marketCapitalization` 是**百万**美元，`shareOutstanding` 是**百万**股，两者都 ×1e6；
     * 2. 免费档的 `metric` 里 `peTTM` 可能是 `null`（新股/亏损），`num()` 会给 0，不能当 0 倍；
     * 3. `pbAnnual` 是年化 PB，跟 A 股的 PB(MRQ) 不是同一口径，KDoc 与本函数注释都要写明，
     *    免得以后有人拿它跟东财的 `pb` 比。
     */
    fun parseValuation(profile: JsonValue.Obj?, metric: JsonValue.Obj?): Valuation {
        val mc = (profile?.num("marketCapitalization") ?: 0.0) * 1_000_000.0
        val shares = (profile?.num("shareOutstanding") ?: 0.0) * 1_000_000.0
        val pe = metric?.num("peTTM") ?: 0.0
        val pb = metric?.num("pbAnnual") ?: 0.0
        // 52 周高低：源按自然年算（365 天），与我们自己"近 252 根日 K"不是同一个窗口，
        // 所以这两格只填进 `StockDetail.srcHigh52w/srcLow52w`，绝不覆盖 `high252d/low252d`。
        val h52 = metric?.num("52WeekHigh") ?: 0.0
        val l52 = metric?.num("52WeekLow") ?: 0.0
        val known = mc > 0.0 || pe != 0.0 || pb != 0.0
        return Valuation(
            peTtm = if (pe > 0.0) pe else 0.0,
            pb = if (pb > 0.0) pb else 0.0,
            marketCap = mc.coerceAtLeast(0.0),
            shareOutstandingM = shares,
            // 真实字段名是 `finnhubIndustry`（`industry` 不存在，写错就静默空串）
            industry = profile?.str("finnhubIndustry")?.ifEmpty { null }
                ?: profile?.str("industry") ?: "",
            currency = profile?.str("currency") ?: "",
            exchange = profile?.str("exchange") ?: "",
            high52w = if (h52 > 0.0) h52 else 0.0,
            low52w = if (l52 > 0.0) l52 else 0.0,
            known = known,
        )
    }

    /**
     * 拉一次估值（profile2 + metric 两个请求，各 1 次额度）。
     *
     * 为什么两个都要：市值只在 profile2、PE/PB 只在 metric，缺一半就没法填指标页那一屏。
     * 任一失败都返回 [Valuation.known]=false 的结果（**不是 Err**）：调用方是"补字段"，
     * 补不到就保留原值/留空，不该把整个详情页判成失败。
     */
    suspend fun valuation(secid: String): Result<Valuation> {
        if (!configured()) return Result.Err("未配置 API Key（设置 → 数据源 → Finnhub）")
        val sym = symbolOf(secid) ?: return Result.Err("Finnhub 只做美股个股")
        val profile = get("/stock/profile2?symbol=$sym") as? JsonValue.Obj
        val metricRoot = get("/stock/metric?symbol=$sym&metric=all") as? JsonValue.Obj
        val metric = metricRoot?.get("metric") as? JsonValue.Obj
        val v = parseValuation(profile, metric)
        return if (v.known) Result.Ok(v) else Result.Err("Finnhub 估值无数据（$sym）")
    }

    /** 美股新闻（`from`/`to` 用 `yyyy-MM-dd`，官方要求必填）。 */
    suspend fun news(secid: String, limit: Int = 10): Result<List<NewsItem>> {
        if (!configured()) return Result.Err("未配置 API Key（设置 → 数据源 → Finnhub）")
        val sym = symbolOf(secid) ?: return Result.Err("Finnhub 只做美股个股")
        val to = com.ceres.data.clock.MarketClock.now().date
        val from = shiftDays(to, -7)
        val arr = get("/company-news?symbol=$sym&from=$from&to=$to") as? JsonValue.Arr
            ?: return Result.Err("Finnhub 公司新闻无数据（$sym）")
        val items = arr.items.mapNotNull { v ->
            val o = v as? JsonValue.Obj ?: return@mapNotNull null
            val title = o.str("headline").trim().ifEmpty { return@mapNotNull null }
            val ts = (o.num("datetime") * 1000.0).toLong()
            NewsItem(
                id = o.num("id").toLong().toString(),
                title = title,
                summary = o.str("summary").trim(),
                source = o.str("source").ifEmpty { "Finnhub" },
                time = fmt(ts),
                url = o.str("url"),
            )
        }.take(limit.coerceIn(1, 30))
        if (items.isEmpty()) return Result.Err("Finnhub 公司新闻为空（$sym）")
        return Result.Ok(items)
    }

    private fun shiftDays(yyyymmdd: String, delta: Int): String {
        val y = yyyymmdd.substring(0, 4).toIntOrNull() ?: return yyyymmdd
        val m = yyyymmdd.substring(5, 7).toIntOrNull() ?: return yyyymmdd
        val d = yyyymmdd.substring(8, 10).toIntOrNull() ?: return yyyymmdd
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        cal.set(y, m - 1, d); cal.add(java.util.Calendar.DAY_OF_MONTH, delta)
        return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cal.time)
    }

    private fun fmt(ms: Long): String =
        if (ms <= 0L) "" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(ms))
}
