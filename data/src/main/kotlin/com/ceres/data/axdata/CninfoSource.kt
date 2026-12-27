package com.ceres.data.axdata

import com.ceres.data.Json
import com.ceres.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 巨潮资讯（cninfo）公告源，移植自 AxData `adapters/cninfo/request.py`。
 *
 * 为什么值得移植：东财的公告接口对**科创板/北交所**经常缺条目，且没有"公告类型"过滤；
 * 巨潮是交易所指定的信息披露平台（法定披露渠道），覆盖率与及时性都是第一档。
 *
 * 协议上唯一的坑：查询必须带 `stock=代码,orgId`，而 orgId 只能从
 * `https://www.cninfo.com.cn/new/data/szse_stock.json`（全 A 约 5400 条、≈700KB）里查。
 * 这份表**每天只变几只**，所以进程内缓存 12 小时；首次调用会多花一次 700KB 的下载
 * （实测 300~600ms），之后每次公告查询只要 100~300ms。
 */
object CninfoSource {

    private const val QUERY_URL = "https://www.cninfo.com.cn/new/hisAnnouncement/query"
    private const val ORGID_URL = "https://www.cninfo.com.cn/new/data/szse_stock.json"
    private const val STATIC_BASE = "https://static.cninfo.com.cn/"
    private const val ORGID_TTL_MS = 12 * 60 * 60 * 1000L

    private val CN_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    @Volatile
    private var orgMap: Map<String, String> = emptyMap()

    @Volatile
    private var orgMapAt = 0L

    /**
     * 个股公告列表。
     *
     * @param code 6 位代码（"600519"/"000001"）
     * @param from/to 公告日期区间 yyyy-MM-dd；巨潮的 seDate 格式是 `起~止`
     * @param category 公告类型过滤（可空），常见值："category_ndbg_szsh"=年报、
     *   "category_yjygjxz_szsh"=业绩预告、"category_zj_szsh"=增持、"category_gddh_szsh"=股东大会
     */
    suspend fun announcements(
        code: String,
        from: String,
        to: String,
        pageNum: Int = 1,
        pageSize: Int = 30,
        category: String = "",
    ): Result<List<Announcement>> = withContext(Dispatchers.IO) {
        val clean = code.trim().removePrefix("sh").removePrefix("sz").removePrefix("bj").take(6)
        if (clean.length != 6) return@withContext Result.Err("巨潮公告：代码不合法 $code")
        val orgId = orgIdOf(clean) ?: return@withContext Result.Err("巨潮公告：$clean 查不到 orgId（代码表未加载成功）")
        val (column, plate) = marketOf(clean)
        val form = linkedMapOf(
            "pageNum" to pageNum.toString(),
            "pageSize" to pageSize.coerceIn(1, 100).toString(),
            "column" to column,
            "tabName" to "fulltext",
            "plate" to plate,
            "stock" to "$clean,$orgId",
            "searchkey" to "",
            "secid" to "",
            "category" to category,
            "trade" to "",
            "seDate" to "$from~$to",
            "sortName" to "",
            "sortType" to "",
            "isHLtitle" to "true",
        )
        // 三态必须由**返回值**分开，不能混成一句 Err —— 混了以后调用方无法区分：
        //   · `Ok(空列表)` = 查了，这几日确实没发公告 → 这是正常事实，判 CLEAN
        //   · `Err`        = 没查成功（网络/解析/限流）  → 这是能力缺失，判 UNKNOWN（fail-closed）
        // 若把"没公告"也写成 Err，短线档会把每只一周没发公告的票都当成"未核验"否决掉。
        val anns = post(form)
            ?: return@withContext Result.Err("巨潮公告查询失败（网络或解析）：$clean $from~$to")
        Result.Ok(anns)
    }

    /**
     * 全市场最新公告（不限定个股），用于"公告雷达"。
     * [column] 只能选一个市场：szse（深+创业板）、sse（沪+科创）、bj。
     */
    suspend fun latest(
        column: String = "szse",
        from: String,
        to: String,
        pageSize: Int = 50,
    ): Result<List<Announcement>> = withContext(Dispatchers.IO) {
        val plate = when (column) {
            "sse" -> "sh"
            "bj" -> "bj"
            else -> "sz"
        }
        val form = linkedMapOf(
            "pageNum" to "1",
            "pageSize" to pageSize.coerceIn(1, 100).toString(),
            "column" to column,
            "tabName" to "fulltext",
            "plate" to plate,
            "stock" to "",
            "searchkey" to "",
            "secid" to "",
            "category" to "",
            "trade" to "",
            "seDate" to "$from~$to",
            "sortName" to "",
            "sortType" to "",
            "isHLtitle" to "true",
        )
        val anns = post(form) ?: return@withContext Result.Err("巨潮最新公告：请求失败")
        if (anns.isEmpty()) Result.Err("巨潮最新公告：没有数据") else Result.Ok(anns)
    }

    /** 代码 → orgId；表没加载就同步拉一次（受 [NetGate] 限流）。 */
    suspend fun orgIdOf(code: String): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (orgMap.isEmpty() || now - orgMapAt > ORGID_TTL_MS) ensureOrgMap()
        orgMap[code]
    }

    /** 强制刷新代码→orgId 表。 */
    suspend fun ensureOrgMap(): Boolean = withContext(Dispatchers.IO) {
        val resp = AxHttp.get(ORGID_URL, referer = "https://www.cninfo.com.cn/", timeoutMs = 8_000)
        if (resp == null || resp.code != 200) {
            NetGate.noteHttpError("cninfo:orgid", IllegalStateException("HTTP ${resp?.code ?: -1}"))
            return@withContext orgMap.isNotEmpty()
        }
        val json = Json.tryParse(resp.body) ?: return@withContext orgMap.isNotEmpty()
        val list = json.list("stockList")
        if (list.isEmpty()) return@withContext orgMap.isNotEmpty()
        val map = HashMap<String, String>(list.size * 2)
        for (r in list) {
            val c = r.get("code")?.asStringOrNull()?.trim() ?: continue
            val id = r.get("orgId")?.asStringOrNull()?.trim() ?: continue
            if (c.length == 6 && id.isNotEmpty()) map[c] = id
        }
        if (map.isEmpty()) return@withContext orgMap.isNotEmpty()
        orgMap = map
        orgMapAt = System.currentTimeMillis()
        true
    }

    fun orgIdCount(): Int = orgMap.size

    // ---------------------------------------------------------------- 内部

    private fun post(form: Map<String, String>): List<Announcement>? {
        val resp = AxHttp.postForm(
            QUERY_URL, form,
            referer = "https://www.cninfo.com.cn/new/disclosure/stock?stockCode=" + (form["stock"] ?: "").substringBefore(','),
            ua = AxHttp.UA_DESKTOP,
            timeoutMs = 5_000,
            extraHeaders = mapOf("Origin" to "https://www.cninfo.com.cn"),
        ) ?: return null
        if (resp.code !in 200..299) return null
        val json = Json.tryParse(resp.body) ?: return null
        // 实测顶层就是 announcements；有些 column 组合会包在 data 里，两种都试
        val arr = json.list("announcements").ifEmpty {
            (json.child("data") ?: json.child("payload"))?.list("announcements") ?: emptyList()
        }
        val out = ArrayList<Announcement>(arr.size)
        for (r in arr) {
            val id = r.get("announcementId")?.asStringOrNull() ?: continue
            val adj = r.get("adjunctUrl")?.asStringOrNull() ?: ""
            out.add(
                Announcement(
                    id = id,
                    code = r.get("secCode")?.asStringOrNull() ?: "",
                    name = r.get("secName")?.asStringOrNull() ?: "",
                    title = r.get("announcementTitle")?.asStringOrNull() ?: "",
                    time = formatTime(r.get("announcementTime")?.asLongOr(0L) ?: 0L),
                    url = if (adj.isEmpty()) "" else STATIC_BASE + adj,
                    type = r.get("announcementType")?.asStringOrNull() ?: "",
                ),
            )
        }
        return out
    }

    /** 代码 → (column, plate)。北交所 code 以 8/4/920 开头。 */
    private fun marketOf(code: String): Pair<String, String> = when {
        code.startsWith("6") || code.startsWith("9") -> "sse" to "sh"
        code.startsWith("8") || code.startsWith("4") || code.startsWith("920") -> "bj" to "bj"
        else -> "szse" to "sz"
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return ""
        return SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).apply { timeZone = CN_TZ }.format(Date(ms))
    }
}
