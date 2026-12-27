package com.ceres.data.axdata

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream


internal object AxHttp {

    /** 微信/App UA 都不行；这几个站只认浏览器 UA（东方财富对陌生 UA 直接 RST）。 */
    const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** 财联社 App 接口要求 okhttp UA，浏览器 UA 会返回 errno=10012。 */
    const val UA_OKHTTP = "okhttp/4.9.0"

    data class Response(val code: Int, val body: String, val bytes: Int, val ms: Long)

    fun get(
        url: String,
        referer: String? = null,
        charset: String = "UTF-8",
        timeoutMs: Int = 3_000,
        ua: String = UA_DESKTOP,
        host: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response? = request("GET", url, null, referer, charset, timeoutMs, ua, host, extraHeaders)

    /**
     * POST 一段 JSON（tushare 这类只吃 JSON body 的接口用）。
     * 与 [postForm] 走同一条 [request] 通道：并发闸 + 按源限速 + RuntimeLog 都是共享的。
     */
    fun postJson(
        url: String,
        json: String,
        referer: String? = null,
        charset: String = "UTF-8",
        timeoutMs: Int = 8_000,
        ua: String = UA_DESKTOP,
        host: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response? = request(
        "POST", url, json.toByteArray(Charsets.UTF_8), referer, charset, timeoutMs, ua, host,
        extraHeaders + ("Content-Type" to "application/json; charset=UTF-8"),
    )

    fun postForm(
        url: String,
        form: Map<String, String>,
        referer: String? = null,
        charset: String = "UTF-8",
        timeoutMs: Int = 3_000,
        ua: String = UA_DESKTOP,
        host: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response? {
        val body = form.entries.joinToString("&") { e -> enc(e.key) + "=" + enc(e.value) }
        return request(
            "POST", url, body.toByteArray(Charsets.UTF_8), referer, charset, timeoutMs, ua, host,
            extraHeaders + ("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"),
        )
    }

    /**
     * 所有请求都过 [NetGate]：并发受限、排队超时快速失败。
     * 拿不到许可时返回 null，调用方的降级链会立刻换下一个源（这正是"防堵塞"想要的行为）。
     */

    internal fun sanitizeHost(explicit: String?, url: String): String? {
        val h = explicit?.trim().orEmpty()
        if (h.isEmpty() || !h.contains('.')) return null
        val urlHost = url.substringAfter("://", "").substringBefore('/').substringBefore(':')
        return if (h.equals(urlHost, ignoreCase = true)) null else h
    }

    private fun request(
        method: String,
        url: String,
        body: ByteArray?,
        referer: String?,
        charset: String,
        timeoutMs: Int,
        ua: String,
        host: String?,
        extraHeaders: Map<String, String>,
    ): Response? {
        // 按源限速（v1.9.7 `gate/SourceRegistry`）：财联社 2 QPS、开盘红 2 QPS、深交所 0.5 QPS、
        // 巨潮 1.5 QPS——这些站点没有 CDN 兜底，连打十几发就开始 502/401，而且封了要等几分钟。
        // 拿不到令牌就直接返回 null（调用方的降级链会立刻换源），不在这一层死等。
        val spec = com.ceres.data.gate.SourceRegistry.forHost(url)
        if (spec != null && !throttleOk(spec)) return null
        val t0 = System.nanoTime()
        // 同源并发闸（v1.9.9）：与 Em.httpGet 同一套规则（默认串行、按 spec 放宽）。
        // 理由见 gate/ConcurrencyGate 的 KDoc：并发到 12 路时失败率 57%，那不是负载均衡是自我限流。
        // 带标签调 `NetGate.call(label) { }`：日志里的 `http · 读写 482.7ms` 曾经 label 为空，
        // 排查时看不出是哪条源（2026-12-02 真机诊断日志里 482.7ms 那批全是空标签）。
        // 没有 spec 时用 host（调用方传的 host，可能为 null），再退回 "ax"。
        val gateLabel = "ax" + (host ?: "")
        val resp: Response? = if (spec == null) {
            NetGate.call(gateLabel) {
                doRequest(method, url, body, referer, charset, timeoutMs, ua, host, extraHeaders)
            }
        } else {
            com.ceres.data.gate.ConcurrencyGate.withSourceBlocking(spec.id) {
                NetGate.call(spec.id) {
                    doRequest(method, url, body, referer, charset, timeoutMs, ua, host, extraHeaders)
                }
            }
        }
        if (spec != null) {
            // 与 `Em.httpGet` 同一条纪律：带上数据集，否则命中率的分母会变成"这条源的全部请求"，

            //
            // R4 B-02：`ok` 以前写成 `resp != null` —— `Response` 在**任何状态码**下都会返回
            // （调用方要靠 `resp.code` 自己判，如 `ClsSource:225`），于是 401/403/429 全记成"成功"：
            // 健康面板一片绿、冷却永不触发、`retryStatuses` 也就形同虚设。口径改成 2xx/3xx 才算成。
            // R4 B-03：被自己闸门拒发（`NetGate` 满 / 按源并发满）返回的 null **不是源失败**，
            // 只记 `Refusals`（拒发栈已经记了），这里不再 report，否则冷却会自咬。
            val refused = resp == null &&
                (com.ceres.data.axdata.NetGate.wasRefused() ||
                    com.ceres.data.gate.ConcurrencyGate.wasRefused())
            // 拒发不记账，但**令牌已经拿了**：必须还回去，否则同样会 60s 虚高（R4 B-08）。
            if (refused) com.ceres.data.gate.SourceScheduler.releaseGrant(spec)
            if (!refused) {
                val codeOk = resp != null && resp.code in 200..399
                com.ceres.data.gate.SourceScheduler.report(
                    spec,
                    com.ceres.data.gate.SourceScheduler.EndpointClass.OTHER,
                    codeOk,
                    (System.nanoTime() - t0) / 1_000_000,
                    if (resp == null) url.substringAfter("://").take(48) else "http ${resp.code}",
                    dataset = com.ceres.data.gate.SourceScheduler.datasetOf(),
                )
            }
        }
        return resp
    }

    /**
     * 见 `Em.httpGet` 的同名实现：令牌够就发、只差一点点（≤250ms）就等一下、差太多或正在冷却就放弃。
     * 这里也是阻塞路径（HttpURLConnection），调用方都在后台线程。
     */
    private fun throttleOk(spec: com.ceres.data.gate.SourceSpec, cost: Int = 1): Boolean {
        val cls = com.ceres.data.gate.SourceScheduler.EndpointClass.OTHER
        val wait = com.ceres.data.gate.SourceScheduler.acquire(spec, cls, cost)
        if (wait <= 0L) return true
        if (wait <= SHORT_WAIT_MS) {
            runCatching { Thread.sleep(wait) }
            return com.ceres.data.gate.SourceScheduler.acquire(spec, cls, cost) <= 0L
        }
        return false
    }

    /**
     * 与 `Em.SHORT_WAIT_MS` 同一个值、同一个理由（见那边的注释）：
     * 排队一会儿比"直接放弃再换源"划算——换源会多一次必败请求，而 900ms 内基本都能等到令牌。
     * 最慢的源（深交所 0.5 QPS）仍然会被放弃（等一个令牌要 2s）。
     */
    private const val SHORT_WAIT_MS = 900L

    private fun doRequest(
        method: String,
        url: String,
        body: ByteArray?,
        referer: String?,
        charset: String,
        timeoutMs: Int,
        ua: String,
        host: String?,
        extraHeaders: Map<String, String>,
    ): Response? {
        val started = System.nanoTime()
        var conn: HttpURLConnection? = null
        // 这里必须把异常转成 null 返回给调用方（每个源都有自己的降级链），但要留痕：
        // 调用方拿到 null 时会记一条 notes，最终以 Result.Err 的消息带出去，不会静默。
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
                if (referer != null) setRequestProperty("Referer", referer)
                sanitizeHost(host, url)?.let { setRequestProperty("Host", it) }
                for ((k, v) in extraHeaders) setRequestProperty(k, v)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Length", body.size.toString())
                }
            }
            if (body != null) conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { input ->
                val stream = if (conn.contentEncoding?.contains("gzip") == true) GZIPInputStream(input) else input
                stream.use { s ->
                    val out = ByteArrayOutputStream(32 * 1024)
                    val buf = ByteArray(8 * 1024)
                    while (true) {
                        val n = s.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } ?: ByteArray(0)
            val ms = (System.nanoTime() - started) / 1_000_000
            // 运行日志（v1.9）：axdata 各源（同花顺/财联社/开盘红/巨潮/深交所）共用的唯一出口
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    netTag(url),
                    if (code in 200..299) "http $code" else "http $code",
                    ms,
                    raw.size,
                    code in 200..299,
                )
            }
            Response(code, String(raw, charsetOf(charset)), raw.size, ms)
        } catch (e: Exception) {
            NetGate.noteHttpError(url, e)
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    netTag(url),
                    e.javaClass.simpleName,
                    (System.nanoTime() - started) / 1_000_000,
                    0,
                    false,
                )
            }
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
                // disconnect 失败不影响结果，忽略是安全的（连接已经关闭或对端已断）
            }
        }
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /**
     * 这次响应算不算"源成功"（R4 B-02 的口径，探针直接断言这一个函数）。
     * 2xx/3xx 成功；4xx/5xx 与"没回来"都算失败 —— 以前这里写的是 `resp != null`，
     * 于是 401/403/429 全记成功，冷却永不触发。
     */
    internal fun successOf(code: Int?): Boolean = code != null && code in 200..399

    private fun charsetOf(name: String) = try {
        java.nio.charset.Charset.forName(name)
    } catch (e: Exception) {
        Charsets.UTF_8
    }

    /** 运行日志用的短标签：`qt.gtimg.cn/q`、`d.10jqka.com.cn/v6/realhead` 这种，够认出来源又不带满串参数。 */
    private fun netTag(url: String): String {
        val host = url.substringAfter("://").substringBefore('/')
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?')
        val short = if (path.length > 24) path.substring(0, 24) else path
        return if (short.isEmpty()) host else host + "/" + short
    }
}
