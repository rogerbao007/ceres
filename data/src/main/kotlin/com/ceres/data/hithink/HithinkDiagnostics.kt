package com.ceres.data.hithink

import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory


object HithinkDiagnostics {

    private const val HOST = "fuyao.aicubes.cn"
    private const val PATH = "/api/a-share/prices/snapshot"
    private const val CONTROL = "https://www.baidu.com/"

    fun diagnose(timeoutMs: Int = 4_000): String {
        val sb = StringBuilder()
        sb.append("=== 同花顺接口体检 ").append(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())).append(" ===\n")

        // ① DNS
        sb.append("[DNS] ").append(HOST).append('\n')
        try {
            val addrs = InetAddress.getAllByName(HOST)
            if (addrs.isEmpty()) sb.append("  （没解析到任何地址）\n")
            addrs.forEach { sb.append("  ").append(it.hostAddress).append("  ").append(it.javaClass.simpleName).append('\n') }
        } catch (e: Throwable) {
            sb.append("  解析失败：").append(e.javaClass.simpleName).append(": ").append(e.message).append('\n')
        }

        // ② 系统代理
        sb.append("[代理] ProxySelector\n")
        try {
            val uri = URI("https://$HOST$PATH")
            val proxies = ProxySelector.getDefault()?.select(uri).orEmpty()
            if (proxies.isEmpty()) {
                sb.append("  （无）\n")
            } else {
                proxies.forEach { p ->
                    sb.append("  ").append(p.type())
                    if (p.type() != Proxy.Type.DIRECT) sb.append(" ").append(p.address())
                    sb.append('\n')
                }
            }
        } catch (e: Throwable) {
            sb.append("  读取失败：").append(e.message).append('\n')
        }

        // ③ TLS 对端证书
        sb.append("[TLS] $HOST:443\n")
        try {
            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(HOST, 443), timeoutMs)
            raw.soTimeout = timeoutMs
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, HOST, 443, true) as SSLSocket
            ssl.startHandshake()
            val cert = ssl.session.peerCertificates.firstOrNull() as? java.security.cert.X509Certificate
            if (cert != null) {
                sb.append("  issuer=").append(cert.issuerDN.name.take(90)).append('\n')
                sb.append("  subject=").append(cert.subjectDN.name.take(90)).append('\n')
                sb.append("  notAfter=").append(cert.notAfter).append('\n')
            } else {
                sb.append("  握手成功但没拿到证书（少见）\n")
            }
            ssl.close()
        } catch (e: Throwable) {
            sb.append("  握手失败：").append(e.javaClass.simpleName).append(": ").append(e.message).append('\n')
        }

        // ④ HTTP 实际回什么
        sb.append("[HTTP] https://$HOST$PATH\n")
        sb.append("  ").append(probe("https://$HOST$PATH", timeoutMs)).append('\n')

        // ④b 逐个 IP 探活：DNS 同时给了 v6/v4 时，"只有一条路被拦"很常见（浏览器可能走的是另一条）
        sb.append("[逐 IP] $HOST:443（SNI 固定为该域名）\n")
        runCatching {
            InetAddress.getAllByName(HOST).take(4).forEach { addr ->
                sb.append("  ").append(addr.hostAddress).append(" → ")
                sb.append(probeIp(addr, timeoutMs)).append('\n')
            }
        }.onFailure { sb.append("  枚举失败：").append(it.message).append('\n') }

        // ⑤ 对照
        sb.append("[对照] $CONTROL\n")
        sb.append("  ").append(probe(CONTROL, timeoutMs)).append('\n')

        sb.append("说明：若 [HTTP] 回的是 HTML/Unknown Host，而 [对照] 正常 → 只有这个域被中间层拦；\n")
        sb.append("      两者都异常 → 整机出口被拦；[TLS] issuer 不是公共 CA → 被中间人解密。\n")
        return sb.toString()
    }

    /** 直连某个 IP、SNI 仍用域名，只读状态行——用来区分"v6 通 v4 不通"这类问题。 */
    private fun probeIp(addr: InetAddress, timeoutMs: Int): String = try {
        val raw = java.net.Socket()
        raw.connect(java.net.InetSocketAddress(addr, 443), timeoutMs)
        raw.soTimeout = timeoutMs
        val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(raw, HOST, 443, true) as SSLSocket
        ssl.startHandshake()
        val req = "GET $PATH HTTP/1.1\r\nHost: $HOST\r\nAccept: application/json\r\nConnection: close\r\n\r\n"
        ssl.outputStream.write(req.toByteArray(Charsets.UTF_8))
        ssl.outputStream.flush()
        val line = ssl.inputStream.bufferedReader().readLine().orEmpty()
        ssl.close()
        line.ifBlank { "（无响应）" }
    } catch (e: Throwable) {
        "${e.javaClass.simpleName}: ${e.message}"
    }

    private fun probe(url: String, timeoutMs: Int): String = try {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            // 不带 Authorization：这一步只想知道"链路回了什么"，不是要 Key 授权
            setRequestProperty("Accept", "application/json")
        }
        val code = conn.responseCode
        val type = conn.contentType ?: "?"
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.let { s ->
            val buf = ByteArray(160)
            val n = s.read(buf)
            if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
        }.orEmpty().replace("\n", " ").replace("\r", " ")
        conn.disconnect()
        "HTTP $code · $type · ${body.take(120)}"
    } catch (e: Throwable) {
        "${e.javaClass.simpleName}: ${e.message}"
    }
}
