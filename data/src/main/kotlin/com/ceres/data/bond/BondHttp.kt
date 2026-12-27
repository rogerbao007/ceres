package com.ceres.data.bond

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 转债源专用的小 HTTP 客户端（阻塞式，零第三方依赖，JVM + Android 都能跑）。
 *
 * 为什么自己写一份而不是复用 data/eastmoney 里的：那套是 perf 的地盘，转债源要独立可回归；
 * 而且转债要用到 GBK（腾讯/新浪）与 datacenter 的 Referer 白名单，需求不完全一样。
 * 只依赖 java.net / java.util，Android 上无需任何权限之外的适配。
 */
internal object BondHttp {

    /** 手机上 UA 也可以，但带上桌面 UA 更少被风控断连（东财对陌生 UA 直接 RST） */
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val CONNECT_TIMEOUT = 8_000
    private const val READ_TIMEOUT = 12_000

    /**
     * GET 一个 URL，返回解码后的文本；失败返回 null（调用方决定降级还是报错）。
     * [referer] 对东财 datacenter 与新浪是必需的，缺了会被 403/断连。
     * [charset] 腾讯 qt.gtimg.cn 与新浪 hq.sinajs.cn 是 GBK，其余是 UTF-8。
     */
    fun get(url: String, referer: String? = null, charset: String = "UTF-8"): String? {
        // 2026-11-25：以前这里直接发，既不做频率闸也不进 [GATE] 台账 —— 于是"转债池撞墙"在日志里
        // 和无网长得一模一样。现在统一走 `GatedHttp`：拿不到令牌就**不发**并给出人话原因，
        // 发出去的结果按 spec 记账（冷却只封这一类端点）。
        val spec = com.ceres.data.gate.SourceRegistry.forHost(url)
            ?: com.ceres.data.gate.SourceRegistry.EASTMONEY_DATACENTER
        val out = com.ceres.data.gate.GatedHttp.gatedBlocking(
            spec,
            com.ceres.data.gate.SourceScheduler.EndpointClass.OTHER,
            interactive = true,
        ) {
            rawGet(url, referer, charset)?.let { com.ceres.data.Result.Ok(it) }
                ?: com.ceres.data.Result.Err("转债源无回包/HTTP≠200：$url")
        }
        return (out as? com.ceres.data.Result.Ok)?.value
    }

    private fun rawGet(url: String, referer: String? = null, charset: String = "UTF-8"): String? {
      // 运行日志（v1.9）：转债池三个源（东财 datacenter / 新浪 / 腾讯）都走这里
      val tag = "bond:" + url.substringAfter("://").substringBefore('/')
      val t0 = System.nanoTime()
      var nBytes = 0
      return try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "*/*")
            // 手工解 gzip：HttpURLConnection 不会自动解压，不解会拿到乱码
            setRequestProperty("Accept-Encoding", "gzip")
            if (referer != null) setRequestProperty("Referer", referer)
            // 每次新建连接：东财 keep-alive 复用偶尔会被判定为爬虫
            setRequestProperty("Connection", "close")
        }
        try {
            if (conn.responseCode != 200) return null
            val raw = conn.inputStream.use { input ->
                val stream = if (conn.contentEncoding?.contains("gzip") == true) GZIPInputStream(input) else input
                stream.use { s ->
                    val out = ByteArrayOutputStream(16 * 1024)
                    val buf = ByteArray(8 * 1024)
                    while (true) {
                        val n = s.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
            nBytes = raw.size
            String(raw, charset(charset))
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        // 网络问题不是崩溃点：转债池在没网时显示失败文案，不能白屏
        null
      }.also { r ->
        if (com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.NET,
                tag,
                if (r == null) "no-body" else "charset=" + charset,
                (System.nanoTime() - t0) / 1_000_000,
                nBytes,
                r != null,
            )
        }
      }
    }

    /** 东财 push2his 会按 Host 拒绝连接，重试一次再放弃（实测同一请求会间歇性通/不通） */
    fun getWithRetry(url: String, referer: String? = null, attempts: Int = 2): String? {
        var last: String? = null
        for (i in 0 until attempts) {
            last = get(url, referer)
            if (last != null && last.isNotBlank()) return last
            try {
                Thread.sleep(120L)
            } catch (_: InterruptedException) {
            }
        }
        return last
    }

    private fun charset(name: String) = try {
        java.nio.charset.Charset.forName(name)
    } catch (e: Exception) {
        java.nio.charset.Charset.forName("UTF-8")
    }

    fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
