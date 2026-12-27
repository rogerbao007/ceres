package com.ceres.data.axdata

import com.ceres.data.units.Units

import com.ceres.data.Json
import com.ceres.data.NewsItem
import com.ceres.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 财联社（cls）数据源，移植自 AxData `adapters/cls/request.py`。
 *
 * 为什么值得移植：财联社的「电报」是整个 A 股资讯里最快的一档（比东财快讯快几十秒），
 * 「涨停池」自带**涨停原因**（东财完全没有），「市场情绪」直接给涨跌家数与连板梯队。
 * 这三样正好补上我们 data 层现在最大的两个空缺：个股/大盘的资讯面与题材面。
 *
 * 鉴权有两套，别混：
 * - web 端点（x-quote.cls.cn）：固定参数 `app=CailianpressWeb&os=web&sv=8.4.6` + 每个接口写死的 sign。
 * - App 端点（api3.cls.cn）：`sign = md5(sha1(按 key 排序的 k=v&… 的 hex))`，**不需要任何 secret**，
 *   所以纯客户端就能算（见 [sign]）。实测 telegraph 端点校验 sign，签错返回 errno!=0。
 */
object ClsSource {

    private const val WEB_BASE = "https://x-quote.cls.cn"
    private const val APP_BASE = "https://api3.cls.cn"
    private const val WEB_REFERER = "https://www.cls.cn/"

    /** 涨停池固定 sign（AxData 里写死的，改动需同步）。 */
    private const val SIGN_POOL = "a6ab28604a6dbe891cdbd7764799eda1"

    /** 市场情绪/板块热度的 sign。实测该端点对 sign 不严格校验，但保持一致以防哪天收紧。 */
    private const val SIGN_QUOTE = "5bfef9d6d0b0f5d6a1e0b2e1d0e1b0f1"

    private val CN_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    // ---------------------------------------------------------------- URL 拼装

    /** web 端点的公共参数 + 固定 sign。 */
    private fun webUrl(path: String, sign: String, extra: Map<String, String> = emptyMap()): String {
        val params = LinkedHashMap<String, String>()
        params["app"] = "CailianpressWeb"
        params["os"] = "web"
        params["sv"] = "8.4.6"
        params.putAll(extra)
        params["sign"] = sign
        return WEB_BASE + path + "?" + params.entries.joinToString("&") { AxHttp.enc(it.key) + "=" + AxHttp.enc(it.value) }
    }

    /**
     * 电报列表 URL。`last_time` 决定"从哪一条往前翻"，用当日 23:59:59 保证拿到最新的一批。
     * [category]：all=全部、important=重要（红字）、company=公司公告。
     */
    fun rollUrl(limit: Int = 30, category: String = "all"): String {
        val today2300 = todayEndSeconds()
        val params = LinkedHashMap<String, String>()
        params["app"] = "cailianpress"
        params["sv"] = "8.7.4"
        params["os"] = "android"
        params["mb"] = "Xiaomi-2206123SC"
        params["ov"] = "32"
        params["channel"] = "8"
        params["motif"] = "0"
        params["net"] = ""
        params["province_code"] = "3205"
        params["token"] = ""
        params["uid"] = ""
        params["refresh_type"] = "1"
        params["last_time"] = today2300.toString()
        params["rn"] = limit.coerceIn(1, 100).toString()
        params["category"] = when (category) {
            "important" -> "red"
            "company" -> "announcement"
            else -> ""
        }
        // 必须按 key 升序拼接：服务端就是拿"排序后的串"验签，顺序错了会返回 errno=10012 签名错误
        // （实测：按插入顺序拼 → 10012；sortedBy 之后正常返回）
        val q = params.entries.sortedBy { it.key }.joinToString("&") { it.key + "=" + it.value }
        return APP_BASE + "/v1/roll/get_roll_list?" + q + "&sign=" + sign(q)
    }

    /** 涨停池 / 跌停池 URL。[pool] 取 "up_pool" 或 "down_pool"。 */
    fun poolUrl(pool: String = "up_pool"): String = webUrl(
        "/quote/index/up_down_analysis", SIGN_POOL,
        mapOf("rever" to "1", "type" to pool, "way" to "last_px"),
    )

    private fun emotionUrl(): String = webUrl("/v2/quote/a/stock/emotion", SIGN_QUOTE)

    private fun plateHeatUrl(): String = webUrl("/v2/quote/a/plate/plate_heat_list", SIGN_QUOTE)

    /** 板块成分股（hot 榜），用于"某个题材里今天谁最强"。 */
    fun plateStocksUrl(plateCode: String): String = webUrl(
        "/v2/quote/a/plate/popular_stocks", SIGN_QUOTE, mapOf("plate_code" to plateCode),
    )

    // ---------------------------------------------------------------- 业务接口

    /**
     * 电报快讯。返回的 [NewsItem.time] 已是 "MM-dd HH:mm"（与东财快讯同格式，UI 不用改）。
     *
     * 为什么用 Result 而不是抛异常：资讯面板拿不到就应该是空列表 + 一行提示，
     * 而不是让整个详情页红屏。
     */
    suspend fun telegraph(limit: Int = 30, category: String = "all"): Result<List<NewsItem>> =
        withContext(Dispatchers.IO) {
            val json = fetch(rollUrl(limit, category), ua = AxHttp.UA_OKHTTP)
                ?: return@withContext Result.Err("财联社电报：网络失败")
            val data = json.child("data") ?: return@withContext Result.Err("财联社电报：" + errMsg(json))
            val rolls = data.list("roll_data")
            if (rolls.isEmpty()) return@withContext Result.Err("财联社电报：没有返回条目")
            val list = ArrayList<NewsItem>(rolls.size)
            for (r in rolls) {
                val id = r.get("id")?.asLongOr(0L) ?: 0L
                if (id <= 0L) continue
                val title = r.str("title").ifEmpty { r.str("brief").take(40) }
                val body = r.str("brief").ifEmpty { r.str("content") }
                val ctime = r.get("ctime")?.asLongOr(0L) ?: 0L
                // 详情链接必须指向移动站：`www.cls.cn/detail/<id>` 会 302 到分享壳（2 KB「出错了」页），
                // 只有 `m.cls.cn/detail/<id>` 的静态 HTML 里内联着含全文的 __NEXT_DATA__
                // （2026-12-07 实测，见 news/ClsArticle.kt 的 KDoc）。
                list.add(
                    NewsItem(
                        id = id.toString(),
                        title = title,
                        summary = body,
                        source = "财联社",
                        time = formatTime(ctime * 1000L, "MM-dd HH:mm"),
                        url = "https://m.cls.cn/detail/$id",
                    ),
                )
            }
            if (list.isEmpty()) Result.Err("财联社电报：解析后为空") else Result.Ok(list)
        }

    /**
     * 涨停池（或跌停池）。财联社这一份的独特价值是 [LimitUpStock.reason]（涨停原因）
     * 与 [LimitUpStock.streak]（连板天数），东财的涨停池只有价格。
     */
    suspend fun limitUpPool(pool: String = "up_pool"): Result<List<LimitUpStock>> = withContext(Dispatchers.IO) {
        val json = fetch(poolUrl(pool)) ?: return@withContext Result.Err("财联社涨停池：网络失败")
        val data = json.child("data")
        val arr = data?.asArray() ?: emptyList()
        if (arr.isEmpty()) return@withContext Result.Err("财联社涨停池：" + errMsg(json))
        val out = ArrayList<LimitUpStock>(arr.size)
        for (r in arr) {
            val code = r.str("secu_code")
            if (code.isEmpty()) continue
            val plates = r.list("plate")
            val industry = plates.firstOrNull()?.str("secu_name") ?: ""
            out.add(
                LimitUpStock(
                    code = code.removePrefix("sh").removePrefix("sz").removePrefix("bj"),
                    name = r.str("secu_name"),
                    price = r.num("last_px"),
                    // 财联社的 change 是**小数**（实测涨停池 change=0.2 即 +20%），我们全项目统一用百分数。
                    // 不能调 Units.clsChangeToPct——它是给"千分位"口径（997→9.97%）准备的，
                    // 用在这里会把 0.2 变成 0.002，UI 上整列显示 0.00%。
                    pct = r.num("change") * 100.0,
                    reason = r.str("up_reason"),
                    time = r.str("time").substringAfter(' ').take(8),
                    streak = r.get("limit_up_days")?.asIntOr(0) ?: 0,
                    industry = industry,
                    source = "财联社",
                ),
            )
        }
        Result.Ok(out)
    }

    /**
     * 市场情绪。注意口径：本源的 up/down 取 rise_num/fall_num（全市场 5000+ 只），
     * 与 [KphSource.emotion] 的全市场口径一致；`limitDown` 该端点不给，返回 0。
     */
    suspend fun emotion(): Result<MarketEmotion> = withContext(Dispatchers.IO) {
        val json = fetch(emotionUrl()) ?: return@withContext Result.Err("财联社情绪：网络失败")
        val d = json.child("data") ?: return@withContext Result.Err("财联社情绪：" + errMsg(json))
        val dis = d.child("up_down_dis")
        val board = d.child("limit_up_board")
        // limit_up_board.row2 = [一板, 二板, 三板, 高度板] 的家数，加起来就是涨停总数
        val boardCounts = board?.list("row2")?.mapNotNull { it.asStringOrNull()?.toIntOrNull() } ?: emptyList()
        Result.Ok(
            MarketEmotion(
                source = "财联社",
                date = formatTime(System.currentTimeMillis(), "yyyy-MM-dd"),
                limitUp = boardCounts.sum(),
                limitDown = 0,
                up = dis?.get("rise_num")?.asIntOr(0) ?: 0,
                down = dis?.get("fall_num")?.asIntOr(0) ?: 0,
                flat = dis?.get("flat_num")?.asIntOr(0) ?: 0,
                suspend = dis?.get("suspend_num")?.asIntOr(0) ?: 0,
                maxStreak = boardCounts.lastOrNull() ?: 0,
                // market_degree 是 0~10 的温度值，直接带上，UI 显示"温度 5"
                sentiment = "温度 " + d.str("market_degree"),
                totalAmount = 0.0,
            ),
        )
    }

    /** 板块热度榜（纯热度值，源里没有涨跌幅，故 pct=0）。 */
    suspend fun plateHeat(limit: Int = 20): Result<List<PlateHeat>> = withContext(Dispatchers.IO) {
        val json = fetch(plateHeatUrl()) ?: return@withContext Result.Err("财联社板块热度：网络失败")
        val arr = json.child("data")?.asArray() ?: emptyList()
        if (arr.isEmpty()) return@withContext Result.Err("财联社板块热度：" + errMsg(json))
        val out = arr.take(limit).map { r ->
            PlateHeat(
                code = r.str("plate_code"),
                name = r.str("plate_name"),
                heat = r.num("cur_heat"),
                source = "财联社",
            )
        }
        Result.Ok(out)
    }

    // ---------------------------------------------------------------- 内部

    private fun fetch(url: String, ua: String = AxHttp.UA_DESKTOP): com.ceres.data.JsonValue? {
        val resp = AxHttp.get(url, referer = WEB_REFERER, ua = ua, timeoutMs = 3_000) ?: return null
        if (resp.code != 200) return null
        return Json.tryParse(resp.body)
    }

    private fun errMsg(json: com.ceres.data.JsonValue): String {
        val errno = json.get("errno")?.asLongOr(-1L) ?: json.get("code")?.asLongOr(-1L) ?: -1L
        return "errno=$errno " + json.str("msg")
    }

    private fun todayEndSeconds(): Long {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).apply { timeZone = CN_TZ }
        val d = f.parse(f.format(Date(System.currentTimeMillis()))) ?: Date()
        return d.time / 1000L + 86_399
    }

    private fun formatTime(ms: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.CHINA).apply { timeZone = CN_TZ }.format(Date(ms))

    /**
     * 财联社 App 签名：`md5( sha1( 按 key 升序的 k=v 用 & 连接 ) 的 hex 字符串 )` 的 hex。
     * 纯算法、无 secret —— 这是它能被客户端实现的原因。
     */
    internal fun sign(query: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1").digest(query.toByteArray(Charsets.UTF_8))
        val sha1Hex = sha1.joinToString("") { "%02x".format(it) }
        val md5 = MessageDigest.getInstance("MD5").digest(sha1Hex.toByteArray(Charsets.UTF_8))
        return md5.joinToString("") { "%02x".format(it) }
    }
}
