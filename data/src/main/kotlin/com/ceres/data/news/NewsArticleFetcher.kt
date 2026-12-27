package com.ceres.data.news

import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream


object NewsArticleFetcher {

    /** 内存 TTL。 */
    const val MEM_TTL_MS = 30 * 60 * 1000L

    /** 磁盘 TTL：一周内重开 App 也能秒开旧资讯。 */
    const val DISK_TTL_MS = 7 * 24 * 60 * 60 * 1000L

    /** 同时抓几篇。 */
    private const val MAX_CONCURRENCY = 2

    /** 单次请求超时。列表页 6s 是实测 p95（东财 1.6 KB/s 的弱网下正文页 ~400 KB？不，正文页只 60 KB）。 */
    private const val TIMEOUT_MS = 6_000

    /** meta refresh 最多跟几跳（东财个别栏目页 302→meta refresh→正文，两跳足够）。 */
    private const val MAX_HOPS = 2

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    private class Entry(val at: Long, val article: NewsArticle)

    private val mem = ConcurrentHashMap<String, Entry>()
    private val sem = Semaphore(MAX_CONCURRENCY)
    private val lock = Any()

    @Volatile
    private var dir: File? = null

    // —— 统计（给 unitsCheck / 报表用，别在 UI 里展示原始数字）——
    @Volatile private var total = 0
    @Volatile private var memHits = 0
    @Volatile private var diskHits = 0
    @Volatile private var fetched = 0
    @Volatile private var failed = 0
    @Volatile private var lastMs = 0L

    /** App 启动时注入磁盘目录（如 `context.cacheDir/news-article`）。不设就只走内存。 */
    fun init(cacheDir: File?) {
        dir = cacheDir
        cacheDir?.mkdirs()
    }

    /**
     * 抓一条正文。命中策略：内存 → 磁盘 → 网络；网络失败返回 `Result.Err(原因)`，
     * **不返回空正文**（UI 据此决定"骨架/原文入口"，拿不到样本绝不能显示成一篇空文章）。
     */
    suspend fun fetch(url: String, force: Boolean = false): Result<NewsArticle> {
        if (url.isBlank()) return Result.Err("empty url")
        val key = sha1(url)
        val now = System.currentTimeMillis()
        if (!force) {
            mem[key]?.let {
                if (now - it.at < MEM_TTL_MS) {
                    memHits++
                    if (RuntimeLog.enabled) {
                        RuntimeLog.event(
                            RuntimeLog.Kind.CACHE, "article:mem",
                            "hit ttl=${MEM_TTL_MS / 60_000}min", 0, 0, true,
                        )
                    }
                    return Result.Ok(it.article)
                }
                mem.remove(key)
            }
            readDisk(key, now)?.let {
                mem[key] = Entry(now, it)
                diskHits++
                if (RuntimeLog.enabled) {
                    RuntimeLog.event(
                        RuntimeLog.Kind.CACHE, "article:disk",
                        "hit ttl=${DISK_TTL_MS / 3_600_000}h", 0, it.length * 2, true,
                    )
                }
                return Result.Ok(it)
            }
        }
        if (RuntimeLog.enabled) RuntimeLog.event(RuntimeLog.Kind.CACHE, "article", "miss", 0, 0, false)
        total++
        val started = System.currentTimeMillis()
        return sem.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    // 明文链接先行升级：能上 https 的站绝不用 http 抓（Android 9+ 会直接
                    // 抛 CLEARTEXT_NOT_PERMITTED，表现为"秒失败 + 抽取失败"）。
                    val target = NewsUrls.preferHttps(url)
                    // 财联社是特例：详情页只会 302 到 App/分享壳，正文接口回 50101「小财正在加载中」，
                    // 通用抽取器在这条 URL 上必然失败。唯一带全文的静态入口是移动站 m.cls.cn
                    // 页面里内联的 __NEXT_DATA__（见 ClsArticle 的 KDoc，含实测证据）。
                    val clsId = if (ClsArticle.isCls(target)) ClsArticle.idOf(target) else null
                    val target2 = if (clsId != null) ClsArticle.detailUrl(clsId) else target
                    val clsTarget = clsId != null
                    // 2026-11-25：正文抓取原来完全裸发（详情页一次抓 3 条 = 3 个不受控连接）。
                    // 现在整段走统一闸门：拿不到令牌就**不发**，并把原因带回给 UI（"被自身限速"≠"站点挂了"）。
                    val articleSpec = com.ceres.data.gate.SourceRegistry.forHost(target2)
                        ?: com.ceres.data.gate.SourceRegistry.EM_ARTICLE
                    val (html, finalUrl) = runCatching {
                        val gated = com.ceres.data.gate.GatedHttp.gatedBlockingOf<Pair<String, String>>(
                            articleSpec,
                            com.ceres.data.gate.SourceScheduler.EndpointClass.NEWS,
                            interactive = true,
                        ) {
                            runCatching { load(target2) }.fold(
                                onSuccess = { com.ceres.data.Result.Ok(it) },
                                onFailure = { com.ceres.data.Result.Err(it.message ?: it.toString()) },
                            )
                        }
                        when (gated) {
                            is com.ceres.data.Result.Ok -> gated.value
                            is com.ceres.data.Result.Err -> throw IllegalStateException(gated.message)
                        }
                    }.getOrElse { e ->
                        // 升级后失败（证书/域名不支持）再回退原始链接，白名单里有这几个站
                        if (target2 != url) load(url) else throw e
                    }
                    val article = if (clsTarget) {
                        ClsArticle.extract(html, finalUrl)
                    } else {
                        HtmlText.extract(html, finalUrl)
                    }
                        ?: return@withContext Result.Err(
                            if (clsTarget) {
                                // 这条给的是可行动的线索：财联社的全文只在 __NEXT_DATA__ 里，
                                // 抽不到意味着它改了页面结构（或这条 id 在库里不存在）。
                                "财联社正文解析失败（页面结构可能已变）：${finalUrl.substringAfter("//").take(60)}"
                            } else {
                                "正文抽取失败（可能是 JS 渲染页）：${finalUrl.substringAfter("//").take(60)}"
                            },
                        )
                    if (article.length < 20) {
                        return@withContext Result.Err("正文过短（${article.length} 字），疑似空壳页")
                    }
                    mem[key] = Entry(System.currentTimeMillis(), article)
                    writeDisk(key, article)
                    fetched++
                    if (RuntimeLog.enabled) {
                        RuntimeLog.event(
                            RuntimeLog.Kind.PREFETCH, "article", "paras=${article.paragraphs.size}",
                            System.currentTimeMillis() - started, article.length * 2, true,
                        )
                    }
                    Result.Ok(article)
                } catch (e: Exception) {
                    failed++
                    if (RuntimeLog.enabled) RuntimeLog.warn("article", e)
                    Result.Err("抓取失败：${e.javaClass.simpleName}: ${e.message ?: ""}".trim())
                } finally {
                    lastMs = System.currentTimeMillis() - started
                }
            }
        }
    }


    suspend fun prefetch(urls: List<String>, n: Int = 3): PrefetchStat {
        val started = System.currentTimeMillis()
        val targets = urls.filter { it.isNotBlank() }.distinct().take(n)
        if (targets.isEmpty()) return PrefetchStat(0, 0, 0, 0, 0, 0, 0)
        val before = intArrayOf(memHits, diskHits, fetched)
        val oks = coroutineScope {
            targets.map { u -> async(Dispatchers.IO) { fetch(u) } }.awaitAll()
        }
        val ready = oks.count { it is Result.Ok }
        return PrefetchStat(
            requested = targets.size,
            ready = ready,
            failed = targets.size - ready,
            memHit = memHits - before[0],
            diskHit = diskHits - before[1],
            fetched = fetched - before[2],
            elapsedMs = System.currentTimeMillis() - started,
        )
    }

    /** 不阻塞调用方的预取（列表接口线程里调用它，正文在后台补齐）。 */
    fun prefetchInBackground(urls: List<String>, n: Int = 3) {
        if (urls.isEmpty()) return
        scope.launch { runCatching { prefetch(urls, n) } }
    }

    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    /** 一条 URL 是否已在本地（UI 可用它决定"直接画"还是"先骨架"）。 */
    fun isReady(url: String): Boolean {
        val key = sha1(url)
        val e = mem[key] ?: return false
        return System.currentTimeMillis() - e.at < MEM_TTL_MS
    }

    fun stats(): String = synchronized(lock) {
        "正文缓存：网络抓取 $total 次（成功 $fetched / 失败 $failed）内存命中 $memHits 磁盘命中 $diskHits " +
            "最近一次 ${lastMs}ms 内存条目 ${mem.size}"
    }

    fun clear() {
        mem.clear()
        dir?.listFiles()?.forEach { it.delete() }
    }

    // —— 网络 ——

    /**
     * 取 HTML，跟随 30x 与 `<meta http-equiv="refresh">`（后者东财部分栏目页会用），
     * 返回 (html, 最终 URL)。编码优先看响应头/meta，其次按"UTF-8 解出大量替换符"判 GBK。
     */
    private fun load(url: String): Pair<String, String> {
        var current = url
        var referer = "https://finance.eastmoney.com/"
        var hop = 0
        while (true) {
            val bytes = getBytes(current, referer)
            val charset = charsetOf(bytes)
            var html = String(bytes, charset)
            val refresh = metaRefresh(html)
            if (refresh != null && hop < MAX_HOPS) {
                val next = resolve(current, refresh)
                if (next != null) {
                    referer = current
                    current = next
                    hop++
                    continue
                }
            }
            // GBK 误判兜底：UTF-8 解出的替换符太多说明页面其实是 GBK
            if (charset == Charsets.UTF_8 && html.count { it == '\uFFFD' } > 20) {
                html = String(bytes, charset("GBK"))
            }
            return html to current
        }
    }

    /**
     * 取字节，**自己跟 30x**。
     * 为什么不信 `instanceFollowRedirects`：它只在同协议内跟随，东财列表给的
     * `http://finance.eastmoney.com/a/....html` 会 302 到 https，JDK 直接停在 302 上，
     * 拿到的 body 是空的 —— 表现就是"抽取失败（可能是 JS 渲染页）"，实测每条 16ms 就返回。
     */
    private fun getBytes(url: String, referer: String?): ByteArray {
        var current = url
        var ref = referer
        var hop = 0
        while (true) {
            val (bytes, location) = getOnce(current, ref)
            if (location == null) return bytes
            if (hop >= MAX_HOPS + 2) return bytes
            ref = current
            current = location
            hop++
        }
    }

    /** 返回 (body, 30x 的目标)；非 30x 时目标为 null。 */
    private fun getOnce(url: String, referer: String?): Pair<ByteArray, String?> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Accept-Encoding", "gzip")
            conn.setRequestProperty("Connection", "close")
            if (referer != null) conn.setRequestProperty("Referer", referer)
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) return ByteArray(0) to resolveFull(url, loc)
            }
            if (code >= 400) throw IllegalStateException("HTTP $code")
            val gz = conn.contentEncoding?.contains("gzip", true) == true
            val input = if (gz) GZIPInputStream(conn.inputStream) else conn.inputStream
            input.use { stream ->
                val out = ByteArrayOutputStream(64 * 1024)
                val buf = ByteArray(8 * 1024)
                var n: Int
                while (true) {
                    n = stream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    // 正文页实测 ≤ 120 KB；设上限防被塞进几十 MB 的专题页
                    if (out.size() > 1_500_000) break
                }
                return out.toByteArray() to null
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun charsetOf(bytes: ByteArray): java.nio.charset.Charset {
        val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1).lowercase(Locale.ROOT)
        val idx = head.indexOf("charset=")
        if (idx >= 0) {
            val raw = head.substring(idx + 8).take(24)
                .substringBefore('"').substringBefore('\'').substringBefore(';')
                .substringBefore('>').substringBefore(' ').trim()
            val name = when {
                raw.startsWith("gb") || raw == "gb2312" -> "GBK"
                raw.startsWith("utf") -> "UTF-8"
                raw.startsWith("big5") -> "Big5"
                else -> raw.uppercase(Locale.ROOT)
            }
            return runCatching { charset(name) }.getOrDefault(Charsets.UTF_8)
        }
        return Charsets.UTF_8
    }

    private fun metaRefresh(html: String): String? {
        val marker = html.indexOf("http-equiv", ignoreCase = true)
        var i = marker
        var guard = 0
        while (i >= 0 && guard < 4) {
            val close = html.indexOf('>', i)
            if (close < 0) return null
            val tag = html.substring(i, close)
            if (tag.contains("refresh", ignoreCase = true)) {
                val lower = tag.lowercase(Locale.ROOT)
                val u = lower.indexOf("url=")
                if (u >= 0) return tag.substring(u + 4).trim().trim('"', '\'', ' ', ';')
            }
            i = html.indexOf("http-equiv", close, ignoreCase = true)
            guard++
        }
        return null
    }

    /** 30x 的 Location 可能是相对路径、也可能换协议，统一补全。 */
    private fun resolveFull(base: String, target: String): String {
        val t = target.trim()
        return when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.startsWith("//") -> "https:" + t
            t.startsWith("/") -> base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore('/') + t
            else -> runCatching { URL(URL(base), t).toString() }.getOrDefault(t)
        }
    }

    private fun resolve(base: String, target: String): String? = try {
        when {
            target.startsWith("http") -> target
            target.startsWith("//") -> "https:$target"
            target.startsWith("/") -> base.substringBefore("://") + "://" + base.substringAfter("://").substringBefore('/') + target
            else -> URL(URL(base), target).toString()
        }
    } catch (e: Exception) {
        null
    }

    // —— 磁盘 ——

    private fun fileOf(key: String): File? {
        val d = dir ?: return null
        return File(d, key + ".txt")
    }

    private fun readDisk(key: String, now: Long): NewsArticle? {
        val f = fileOf(key) ?: return null
        if (!f.isFile) return null
        if (now - f.lastModified() > DISK_TTL_MS) return null
        return try {
            fromWire(f.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    private fun writeDisk(key: String, article: NewsArticle) {
        val f = fileOf(key) ?: return
        try {
            val tmp = File(f.parentFile, key + ".tmp")
            tmp.writeText(toWire(article), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        } catch (e: Exception) {
            // 磁盘写失败不影响内存命中
        }
    }

    /**
     * 磁盘格式：TSV（首字符是类型）。自定义而不用 JSON，是因为正文里全是引号/换行，
     * 手写 JSON 转义一次写错就是"整篇乱码"，TSV 只需转义三个字符且可肉眼检查。
     */
    private fun toWire(a: NewsArticle): String {
        val sb = StringBuilder(4096)
        sb.append("V\t1\n")
        sb.append("T\t").append(esc(a.title)).append('\n')
        sb.append("S\t").append(esc(a.source)).append('\n')
        sb.append("M\t").append(esc(a.time)).append('\n')
        sb.append("U\t").append(esc(a.canonicalUrl)).append('\n')
        a.paragraphs.forEach { sb.append("P\t").append(esc(it)).append('\n') }
        a.images.forEach { sb.append("I\t").append(esc(it.url)).append('\t').append(esc(it.caption)).append('\n') }
        return sb.toString()
    }

    private fun fromWire(text: String): NewsArticle? {
        var title = ""
        var source = ""
        var time = ""
        var url = ""
        val ps = ArrayList<String>()
        val imgs = ArrayList<ArticleImage>()
        text.lineSequence().forEach { line ->
            if (line.length < 2) return@forEach
            val tag = line.substring(0, 1)
            val body = line.substring(2)
            when (tag) {
                "T" -> title = unesc(body)
                "S" -> source = unesc(body)
                "M" -> time = unesc(body)
                "U" -> url = unesc(body)
                "P" -> ps += unesc(body)
                "I" -> {
                    val parts = body.split('\t')
                    imgs += ArticleImage(unesc(parts[0]), if (parts.size > 1) unesc(parts[1]) else "")
                }
            }
        }
        if (ps.isEmpty()) return null
        return NewsArticle(title, source, time, ps, imgs, url)
    }

    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun unesc(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> { sb.append('\t'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun sha1(s: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(40)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}
