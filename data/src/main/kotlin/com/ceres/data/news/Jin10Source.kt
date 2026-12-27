package com.ceres.data.news

import com.ceres.data.Json
import com.ceres.data.NewsItem
import com.ceres.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 金十数据「最新快讯」（`www.jin10.com/flash_newest.js`，2026-12-21 实测 200 / 0.21s）。
 *
 * 与 [WscnSource] 同类补位：金十的快讯偏**宏观数据/外盘/政策原文**（美联储、统计局、OPEC），
 * 东财与财联社都不给这一档；发现页的"政策维度"主要靠它和见闻兜住。
 *
 * 回包不是 JSON 而是**JS 片段**：`var newest=[{...},{...}];`。所以解析只做一件事：
 * 取第一个 `[` 到最后一个 `]` 之间的一段，按 JSON 解析。**不许用正则抠字段**（转义引号会炸）。
 *
 * 身份校验：Host 必须是 [HOST]；`newest` 是可解析数组；每条 `content` 非空且 `link`（若有）
 * 必须是金十自家域名；解析后 < [MIN_ITEMS] 判失败；`time` 原样保留网页写法（"2026-12-21 23:00:00"），
 * 这里只做 "MM-dd HH:mm" 的裁剪，**不改日期含义**（跨年时年份由原文保留在 title 之外不显示）。
 */
object Jin10Source {

    const val HOST = "www.jin10.com"

    private const val BASE = "https://$HOST/flash_newest.js"

    /** 金十自家域名（快讯详情页）。 */
    private val OWN_HOSTS = listOf("jin10.com", "jin10.cn")

    /** 少于这么多条判失败（依据同 [WscnSource.MIN_ITEMS]：7×24 全球快讯，只有限流才会掉到个位数）。 */
    const val MIN_ITEMS = 3

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    fun url(atMs: Long = System.currentTimeMillis()): String = BASE + "?t=" + atMs

    suspend fun flash(limit: Int = 30): Result<List<NewsItem>> = withContext(Dispatchers.IO) {
        val url = url()
        if (!url.startsWith("https://$HOST/")) return@withContext Result.Err("金十快讯：URL 不在白名单 Host")
        val resp = com.ceres.data.axdata.AxHttp.get(url, timeoutMs = 4_000, ua = UA, host = HOST)
            ?: return@withContext Result.Err("金十快讯：网络失败")
        if (resp.code != 200) return@withContext Result.Err("金十快讯：HTTP ${resp.code}")
        val out = fromJs(resp.body).take(limit.coerceAtLeast(1))
        if (out.isEmpty()) return@withContext Result.Err("金十快讯：解析后为空")
        if (out.size < MIN_ITEMS) Result.Err("金十快讯：解析后只有 ${out.size} 条（< $MIN_ITEMS）")
        else Result.Ok(out)
    }

    /** 探针用：给一段 `var newest=[...]` 原文跑解析（不联网）；真机走 [flash] → 同一段 [fromJs]。 */
    internal fun parse(raw: String): List<NewsItem> = fromJs(raw)

    private fun fromJs(raw: String): List<NewsItem> {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val arr = runCatching { Json.parse(raw.substring(start, end + 1)).asArray() }.getOrNull() ?: return emptyList()
        val out = ArrayList<NewsItem>(arr.size)
        for (it in arr) {
            val content = it.str("content").ifEmpty { it.str("data") }
            if (content.isBlank()) continue
            val id = it.get("id")?.asLongOr(0L) ?: 0L
            val link = it.str("link")
            if (link.isNotBlank() && !isOwnHost(link)) continue
            val key = if (id > 0L) "jin10:$id" else "jin10:" + content.take(24)
            out.add(
                NewsItem(
                    id = key,
                    title = it.str("title").ifEmpty { content.take(40) },
                    summary = content,
                    source = "金十数据",
                    time = fmt(it.str("time")),
                    url = link.ifBlank { "https://flash.jin10.com/" },
                ),
            )
        }
        return out
    }

    fun isOwnHost(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        if (host.isBlank()) return false
        return OWN_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /** "2026-12-21 23:00:00" → "12-21 23:00"；认不出的写法原样返回（不编时间）。 */
    internal fun fmt(t: String): String {
        val s = t.trim()
        if (s.isEmpty()) return ""
        // 形如 2026-12-21 23:00:00 或 2026-12-21T23:00:00
        val m = Regex("""(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2})""").find(s) ?: return s
        return m.groupValues[2] + "-" + m.groupValues[3] + " " + m.groupValues[4] + ":" + m.groupValues[5]
    }
}
