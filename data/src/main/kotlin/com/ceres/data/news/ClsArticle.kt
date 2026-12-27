package com.ceres.data.news

import com.ceres.data.Json
import com.ceres.data.JsonValue
import java.util.Locale


object ClsArticle {

    /** 是否财联社域名（含 `m.cls.cn` / `www.cls.cn` / 未来的其它子站）。 */
    fun isCls(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore('/').substringBefore(':')
            .lowercase(Locale.ROOT)
        return host == "cls.cn" || host.endsWith(".cls.cn")
    }

    /** 从详情/分享链接里取文章 id；取不到返回 null。 */
    fun idOf(url: String): Long? {
        val path = url.substringAfter("://", "").substringAfter('/', "")
        val segs = path.split('/').filter { it.isNotBlank() }
        // 形态：detail/<id>、share/article/<id>、article/<id>
        val hit = segs.lastOrNull()?.substringBefore('?')?.substringBefore('#') ?: return null
        return hit.toLongOrNull()
    }

    /** 移动站详情地址：唯一带全文的静态入口。 */
    fun detailUrl(id: Long): String = "https://m.cls.cn/detail/$id"

    /**
     * 从 m.cls.cn 的页面 HTML 里抽正文。
     *
     * 返回 null 的三种情形都区分开：没有 `__NEXT_DATA__`（页面结构变了）、
     * `deep_details` 不是对象（id 不存在）、`content` 为空（该条只有短讯）。
     */
    fun extract(html: String, pageUrl: String): NewsArticle? {
        val state = nextState(html) ?: return null
        val details = state.path("props", "initialState", "deep_details") ?: return null
        if (details !is JsonValue.Obj) return null
        val title = details.str("title").trim()
        val body = details.str("content").trim().ifEmpty { details.str("brief").trim() }
        if (body.isEmpty()) return null
        val paragraphs = paragraphsOf(body, title)
        if (paragraphs.isEmpty()) return null
        return NewsArticle(
            title = title.ifEmpty { paragraphs.first().take(40) },
            source = "财联社",
            time = details.str("ctime").takeIf { it.isNotBlank() } ?: "",
            paragraphs = paragraphs,
            images = emptyList(),
            canonicalUrl = details.str("shareurl").ifBlank { pageUrl },
        )
    }

    /**
     * 抠出 `__NEXT_DATA__ = {...}` 那棵 JSON。
     *
     * 为什么要手写括号匹配而不是正则：状态树里有大量 `}`（富文本、评论、关联票），
     * 非贪婪正则会在第一个 `}` 处截断，贪心正则会吞掉后面的整段脚本。
     */
    fun nextState(html: String): JsonValue? {
        val marker = "NEXT_DATA__"
        val idx = html.indexOf(marker)
        if (idx < 0) return null
        // 两种写法：`__NEXT_DATA__ = {…}`（m 站）与 `<script id="__NEXT_DATA__" type="application/json">{…}</script>`
        val assign = html.indexOf('=', idx)
        val firstBrace = html.indexOf('{', idx)
        if (firstBrace < 0) return null
        var start = firstBrace
        if (assign in idx..firstBrace) {
            // 赋值形态：从 `=` 后的第一个 `{` 开始
            val afterEq = html.indexOf('{', assign)
            if (afterEq >= 0) start = afterEq
        }
        var depth = 0
        var inStr = false
        var esc = false
        var end = -1
        for (i in start until html.length) {
            val c = html[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) {
                            end = i + 1
                            break
                        }
                    }
                }
            }
        }
        if (end < 0) return null
        return Json.tryParse(html.substring(start, end))
    }


    private fun paragraphsOf(body: String, title: String): List<String> {
        val cleaned = stripLead(body, title)
        val byLine = cleaned.split('\n', '\u2028')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (byLine.size > 1) return byLine
        val one = byLine.firstOrNull() ?: return emptyList()
        if (one.length <= 180) return listOf(one)
        // 按「N、」编号切：只在编号递增且间隔合理时才切，避免把"1、"这种数字本身拆开
        val parts = Regex("(?=\\d{1,2}、)|(?=【)").split(one).map { it.trim() }.filter { it.isNotEmpty() }
        return if (parts.size > 1) parts else listOf(one)
    }

    /** 去掉正文开头与标题重复的「【标题】」与「财联社X月X日电，」前缀（标题栏已经印过一次）。 */
    private fun stripLead(body: String, title: String): String {
        var s = body
        val bracket = Regex("^【(.+?)】")
        bracket.find(s)?.let { m ->
            val inner = m.groupValues[1].trim()
            val similar = title.isNotBlank() && (inner == title || title.contains(inner.take(8)))
            if (similar) s = s.substring(m.range.last + 1)
        }
        s = Regex("^财联社\\d{1,2}月\\d{1,2}日(电|讯)，").replace(s, "")
        s = Regex("^财联社(电|讯)，").replace(s, "")
        return s.trim()
    }
}
