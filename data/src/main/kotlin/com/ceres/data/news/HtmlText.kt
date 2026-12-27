package com.ceres.data.news

/**
 * 极简 HTML → 结构化正文（纯字符串扫描，零依赖、零正则回溯风险）。
 *
 * 为什么不用正则跑整页：资讯页动辄 60–90 KB、内嵌 script/style 里有大量尖括号，
 * 正则在该量级上既慢又容易整页失配（Kotlin/Java 的 `.*?` 在跨行 HTML 上是二次复杂度）。
 * 这里只做三件事：定位正文容器 → 顺序扫 `<p>`/`<img>` → 逐段清洗。
 *
 * 站点差异（实测 2026-11-22）：
 *  - 东财 finance 与 stock 域名的 /a/ 文章页：<div class="txtinfos" id="ContentBody">，
 *    段落里混着 `stock_/bk_/quote_` 的行情内联 span，图片包在 `<center><img>` 里；
 *  - 新浪新模板（finance 域名的 c/doc 文章页、7x24 直播页）**正文是 JS 渲染的**，
 *    服务端只回 17 KB 壳，`id="artibody"` 不存在 → 抽不到就返回 null，让调用方走"原文入口"，
 *    不要硬编一段空正文当成功；
 *  - 财联社/巨潮等如将来接入，只要正文段落在 `<p>` 里即可走通用启发式。
 */
internal object HtmlText {

    /** 正文容器候选，按优先级。找到哪个就只扫它后面的一段。 */
    private val BODY_MARKERS = listOf(
        "id=\"ContentBody\"",
        "id='ContentBody'",
        "id=\"artibody\"",
        "id='artibody'",
        "itemprop=\"articleBody\"",
        "class=\"article-content\"",
        "class=\"txtinfos\"",
    )

    /** 正文结束标记：命中即停，避免把"相关阅读/评论区/免责声明"当正文。 */
    private val STOP_MARKERS = listOf(
        "<!--文章主体 end",
        "id=\"articleBottom\"",
        "class=\"foot",
        "class=\"zwfoot",
        "id=\"relatedNews\"",
        "相关阅读",
        "相关报道",
        "责任编辑",
        "免责声明",
        "点击进入专题",
    )

    /** 站务/广告段特征，即使混在正文里也丢掉。 */
    private val BOILERPLATE = listOf(
        "责任编辑", "免责声明", "本文来自", "本文仅供", "扫码", "下载APP", "下载 App",
        "东方财富发布此内容", "海量资讯", "点击进入专题", "新浪声明", "版权所有",
        "分享到", "微信扫一扫", "打开微信",
    )

    /** 东财会把行情内联 span 塞进正文；这些 id 前缀对应的整段 span 直接删。 */
    private val NOISE_SPANS = listOf("quote_", "bkquote_")

    /**
     * 抽出结构化正文。抽不到正文（无 `<p>` 或有正文但全是站务段）返回 null。
     */
    fun extract(html: String, url: String): NewsArticle? {
        val bodyStart = BODY_MARKERS.map { html.indexOf(it) }.filter { it >= 0 }.minOrNull()
        // 没有已知容器时退化为全页扫（有些站点只给 <article><p>…）
        val region = if (bodyStart != null) html.substring(bodyStart) else html
        val stop = STOP_MARKERS.map { region.indexOf(it) }.filter { it > 200 }.minOrNull()
        val body = if (stop != null) region.substring(0, stop) else region

        val paragraphs = ArrayList<String>()
        val images = ArrayList<ArticleImage>()
        var i = 0
        while (i < body.length) {
            val p = indexOfIgnoreCase(body, "<p", i)
            val img = indexOfIgnoreCase(body, "<img", i)
            if (p < 0 && img < 0) break
            val takeP = p >= 0 && (img < 0 || p < img)
            if (takeP) {
                val open = body.indexOf('>', p)
                val close = if (open >= 0) indexOfIgnoreCase(body, "</p>", open) else -1
                if (open < 0 || close < 0) break
                val raw = body.substring(open + 1, close)
                val text = cleanText(raw)
                if (isArticleText(text) && paragraphs.lastOrNull() != text) paragraphs += text
                i = close + 4
            } else {
                val open = body.indexOf('>', img)
                if (open < 0) break
                val tag = body.substring(img, open + 1)
                val src = attr(tag, "src") ?: attr(tag, "data-src")
                if (src != null && !src.startsWith("data:") && !src.contains("/icon", true)) {
                    val abs = absolute(src, url)
                    if (abs != null && images.none { it.url == abs }) images += ArticleImage(abs)
                }
                i = open + 1
            }
        }
        if (paragraphs.isEmpty()) return null
        return NewsArticle(
            title = title(html),
            source = source(html),
            time = time(html),
            paragraphs = paragraphs,
            images = images,
            canonicalUrl = url,
        )
    }

    /** 页面标题：优先 og:title，退 <title>，再去站点后缀。 */
    fun title(html: String): String {
        attrOfMeta(html, "og:title")?.let { return it.trim() }
        val i = indexOfIgnoreCase(html, "<title>", 0)
        if (i < 0) return ""
        val j = indexOfIgnoreCase(html, "</title>", i)
        if (j < 0) return ""
        return cleanText(html.substring(i + 7, j))
            .substringBefore("_")
            .substringBefore("－")
            .trim()
    }

    /** "来源：南方都市报" 里的媒体名。 */
    fun source(html: String): String {
        val marker = "来源"
        var from = 0
        repeat(6) {
            val i = html.indexOf(marker, from)
            if (i < 0) return ""
            val after = html.substring(i + marker.length, minOf(html.length, i + marker.length + 90))
            val colon = after.indexOfFirst { it == '：' || it == ':' }
            if (colon >= 0) {
                val tail = after.substring(colon + 1)
                val name = cleanText(tail).substringBefore(" ").substringBefore("（").trim()
                if (name.length in 2..20) return name
            }
            from = i + marker.length
        }
        return ""
    }

    /** 发布时间：东财是中文格式、其余取 ISO 占位；抽不到返回空串（UI 回落到列表时间）。 */
    fun time(html: String): String {
        val cn = Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日\s*(\d{1,2}):(\d{2})""").find(html)
        if (cn != null) {
            val (y, mo, d, h, mi) = cn.destructured
            return "%s-%02d-%02d %02d:%s".format(y, mo.toInt(), d.toInt(), h.toInt(), mi)
        }
        val iso = Regex("""(20\d{2}-\d{2}-\d{2})[ T](\d{2}:\d{2})""").find(html)
        if (iso != null) return iso.value.replace('T', ' ')
        return ""
    }

    /** 去标签 + 解实体 + 压空白；顺带删掉行情内联 span 的残留文字（它们本来就在 <p> 里）。 */
    fun cleanText(raw: String): String {
        var s = stripNoiseSpans(raw)
        s = removeTagBlock(s, "script")
        s = removeTagBlock(s, "style")
        val sb = StringBuilder(s.length)
        var i = 0
        var inTag = false
        while (i < s.length) {
            val c = s[i]
            when {
                c == '<' -> inTag = true
                c == '>' -> inTag = false
                !inTag -> sb.append(c)
            }
            i++
        }
        return collapse(unescape(sb.toString()))
    }

    private fun stripNoiseSpans(s: String): String {
        var out = s
        for (prefix in NOISE_SPANS) {
            var from = 0
            while (true) {
                val i = out.indexOf("id=\"$prefix", from)
                if (i < 0) break
                val open = out.lastIndexOf('<', i)
                val close = indexOfIgnoreCase(out, "</span>", i)
                if (open < 0 || close < 0) break
                out = out.removeRange(open, close + 7)
                from = open
            }
        }
        return out
    }

    private fun removeTagBlock(s: String, tag: String): String {
        var out = s
        while (true) {
            val a = indexOfIgnoreCase(out, "<$tag", 0)
            if (a < 0) return out
            val b = indexOfIgnoreCase(out, "</$tag>", a)
            if (b < 0) return out
            out = out.removeRange(a, b + tag.length + 3)
        }
    }

    private fun isArticleText(t: String): Boolean {
        if (t.length < 8) return false
        if (BOILERPLATE.any { t.contains(it) }) return false
        // 纯数字/纯符号段（页码、时间轴）丢掉
        return t.any { it.isLetter() || it.code > 0x3000 }
    }

    private fun attr(tag: String, name: String): String? {
        for (quote in listOf('"', '\'')) {
            val key = "$name=$quote"
            val i = indexOfIgnoreCase(tag, key, 0)
            if (i >= 0) {
                val start = i + key.length
                val end = tag.indexOf(quote, start)
                if (end > start) return tag.substring(start, end).trim()
            }
        }
        return null
    }

    private fun attrOfMeta(html: String, prop: String): String? {
        var from = 0
        while (true) {
            val i = indexOfIgnoreCase(html, "property=\"$prop\"", from)
            if (i < 0) return null
            val open = html.lastIndexOf('<', i)
            val close = html.indexOf('>', i)
            if (open >= 0 && close > open) {
                val tag = html.substring(open, close + 1)
                attr(tag, "content")?.let { return it }
            }
            from = i + 10
        }
    }

    /** `//host/x.png` → `https://host/x.png`；相对路径按原文 URL 补全（保留原域，防盗链要带 Referer）。 */
    private fun absolute(src: String, pageUrl: String): String? {
        val s = src.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("http://") || s.startsWith("https://")) return s
        if (s.startsWith("//")) return "https:" + s
        if (s.startsWith("/")) {
            val host = pageUrl.substringAfter("://").substringBefore('/')
            return "https://$host$s"
        }
        return null
    }

    private fun unescape(s: String): String {
        if (s.indexOf('&') < 0) return s
        var out = s
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&mdash;", "—")
            .replace("&hellip;", "…")
        // 数值实体 &#12345; / &#x3000;
        val m = Regex("""&#(x?)([0-9a-fA-F]{1,6});""")
        if (m.containsMatchIn(out)) {
            out = m.replace(out) { mr ->
                val code = try {
                    if (mr.groupValues[1].isEmpty()) mr.groupValues[2].toInt()
                    else mr.groupValues[2].toInt(16)
                } catch (e: NumberFormatException) {
                    return@replace mr.value
                }
                if (code in 1..0x10FFFF) String(Character.toChars(code)) else mr.value
            }
        }
        return out
    }

    private fun collapse(s: String): String {
        val sb = StringBuilder(s.length)
        var space = false
        for (c in s) {
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u3000' || c == '\u00a0') {
                space = true
            } else {
                if (space && sb.isNotEmpty()) sb.append(' ')
                space = false
                sb.append(c)
            }
        }
        return sb.toString().trim()
    }

    private fun indexOfIgnoreCase(s: String, needle: String, from: Int): Int {
        if (needle.isEmpty()) return -1
        val limit = s.length - needle.length
        var i = from.coerceAtLeast(0)
        while (i <= limit) {
            if (s[i].equals(needle[0], ignoreCase = true)) {
                if (s.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            }
            i++
        }
        return -1
    }
}
