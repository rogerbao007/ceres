package com.ceres.ui.data

import com.ceres.data.SearchHit


object SearchPipeline {


    const val DEBOUNCE_MS = 300L


    const val HOT_TTL_MS = 10 * 60 * 1000L


    fun key(raw: String): String? {
        if (raw.isBlank()) return null
        val sb = StringBuilder(raw.length)
        for (c in raw) if (!c.isWhitespace()) sb.append(c.lowercaseChar())
        return if (sb.isEmpty()) null else sb.toString()
    }

    /** 按 secid 去重、保留首次出现的顺序（东财在前、腾讯在后，见数据层合并顺序）。 */
    fun dedupe(hits: List<SearchHit>): List<SearchHit> {
        if (hits.size < 2) return hits
        val seen = LinkedHashSet<String>(hits.size * 2)
        val out = ArrayList<SearchHit>(hits.size)
        for (h in hits) if (seen.add(h.secid)) out.add(h)
        return out
    }

    /**
     * 去重 + 重排：完全等于 query 的代码/名称最前，其次前缀命中，再次包含命中，其余保持原序。
     * 只在本地做比较，不发请求，成本可忽略（20 条结果 × 字符串比较）。
     */
    fun rank(raw: String, hits: List<SearchHit>): List<SearchHit> {
        val uniq = dedupe(hits)
        if (uniq.size < 2) return uniq
        val q = key(raw) ?: return uniq
        return uniq.sortedWith(
            compareBy<SearchHit> { h -> weight(q, h.code, h.name, h.pinyin) }
                .thenBy { h -> uniq.indexOf(h) }
        )
    }

    private fun weight(q: String, code: String, name: String, pinyin: String?): Int {
        val c = code.lowercase()
        val n = name.lowercase()
        val p = pinyin?.lowercase().orEmpty()
        return when {
            c == q || n == q -> 0
            c.startsWith(q) -> 1
            n.startsWith(q) -> 2
            p.isNotEmpty() && p.startsWith(q) -> 3
            n.contains(q) -> 4
            p.isNotEmpty() && p.contains(q) -> 5
            else -> 6
        }
    }
}
