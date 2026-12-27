package com.ceres.data.news

import com.ceres.data.Json
import com.ceres.data.NewsItem
import com.ceres.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone


object WscnSource {

    const val HOST = "api-one-wscn.awtmt.com"

    private const val BASE = "https://$HOST/apiv1/content/lives"

    /** 见闻自己的域名（快讯详情只在墙街见闻站内）；逐条校验 url 用。 */
    private val OWN_HOSTS = listOf("wallstreetcn.com", "wscn.com", "awtmt.com")

    /** 解析后少于这么多条判失败（见 KDoc 的阈值依据）。 */
    const val MIN_ITEMS = 3

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    private val CN_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    fun url(limit: Int = 30, channel: String = "global-channel"): String =
        BASE + "?channel=" + channel + "&limit=" + limit.coerceIn(1, 60)

    suspend fun lives(limit: Int = 30): Result<List<NewsItem>> = withContext(Dispatchers.IO) {
        val url = url(limit)
        // Host 白名单：URL 是常量拼出来的，这里再断一次，防止将来有人把参数塞进来
        if (!url.startsWith("https://$HOST/")) return@withContext Result.Err("见闻快讯：URL 不在白名单 Host")
        val resp = com.ceres.data.axdata.AxHttp.get(url, timeoutMs = 4_000, ua = UA, host = HOST)
            ?: return@withContext Result.Err("见闻快讯：网络失败")
        if (resp.code != 200) return@withContext Result.Err("见闻快讯：HTTP ${resp.code}")
        val json = Json.parseLoose(resp.body) ?: return@withContext Result.Err("见闻快讯：不是合法 JSON")
        // 解析只留一份实现（[parse]）：真机路径与探针跑的必须是同一段代码
        val out = fromJson(json)
        if (out.isEmpty()) return@withContext Result.Err("见闻快讯：解析后为空")
        if (out.size < MIN_ITEMS) Result.Err("见闻快讯：解析后只有 ${out.size} 条（< $MIN_ITEMS）")
        else Result.Ok(out)
    }

    /** 是否是见闻自家域名（各级子域都算）。 */
    fun isOwnHost(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        if (host.isBlank()) return false
        return OWN_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /** `display_time` 是**秒**（实测 1766...×10^9 量级）；给 0 或异常值时写空串，不编时间。 */
    internal fun fmt(sec: Long): String {
        if (sec <= 0L) return ""
        val ms = if (sec < 100_000_000_000L) sec * 1000L else sec
        return SimpleDateFormat("MM-dd HH:mm", Locale.US).apply { timeZone = CN_TZ }.format(Date(ms))
    }

    /** 探针用：给一段回包原文跑解析（不联网）；真机走 [lives] → 同一段 [fromJson]。 */
    internal fun parse(raw: String): List<NewsItem> {
        val json = Json.parseLoose(raw) ?: return emptyList()
        return fromJson(json)
    }

    private fun fromJson(json: com.ceres.data.JsonValue): List<NewsItem> {
        val items = json.child("data")?.list("items") ?: return emptyList()
        val out = ArrayList<NewsItem>(items.size)
        for (it in items) {
            val id = it.get("id")?.asLongOr(0L) ?: continue
            val body = it.str("content_text").ifEmpty { it.str("content") }
            if (id <= 0L || body.isBlank()) continue
            val uri = it.str("uri").ifEmpty { it.str("url") }
            if (uri.isNotBlank() && !isOwnHost(uri)) continue
            out.add(
                NewsItem(
                    id = "wscn:$id",
                    title = it.str("title").ifEmpty { body.take(40) },
                    summary = body,
                    source = "华尔街见闻",
                    time = fmt(it.get("display_time")?.asLongOr(0L) ?: 0L),
                    url = uri.ifBlank { "https://wallstreetcn.com/livenews/$id" },
                ),
            )
        }
        return out
    }
}
