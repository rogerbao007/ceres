package com.ceres.data.news

/**
 * 资讯正文的结构化结果 —— UI 侧（Compose 原生排版或 WebView 本地 HTML）只吃这个对象，
 * 永远不需要再看到"网页加载中"的中间态。
 *
 * 为什么把标题/来源/时间也一起抽出来，而不是让 UI 从列表项里拿：
 * 列表项（[com.ceres.data.NewsItem]）的 title/source 是东财列表接口给的，
 * 与正文页可能不一致（列表用简称、正文页带"｜某某"前缀）；正文页只展示一次，以正文页为准更可靠。
 * 抽不到时字段为空串，UI 回落到列表项，**不要伪造**。
 */
data class NewsArticle(
    /** 正文页 <title>，已去掉"_ 东方财富网"这类站点尾巴。 */
    val title: String,
    /** "来源：南方都市报" 里的媒体名；抽不到为空串。 */
    val source: String,
    /** 原文发布时间，原样保留网页写法（东财是「2026年11月21日 20:09」）；抽不到为空串。 */
    val time: String,
    /** 正文段落，已去标签、去全角缩进、去空段、去"责任编辑/免责声明"等站务段。 */
    val paragraphs: List<String>,
    /** 正文图片（保留原始域名与协议，防盗链靠 UI 侧带 Referer）。 */
    val images: List<ArticleImage>,
    /** 跟随 meta refresh / 30x 之后的最终地址，用来做缓存键与"查看原文"。 */
    val canonicalUrl: String,
) {
    /** 正文字数（不含空白），用于判断"抽出来的是不是空壳"。 */
    val length: Int get() = paragraphs.sumOf { it.count { c -> !c.isWhitespace() } }
}

/** 正文里的一张图。[caption] 目前只在 <figure><figcaption> 结构里有值，东财/新浪多为空串。 */
data class ArticleImage(val url: String, val caption: String = "")

/** 预取统计：命中率的分母是"被要求预取的条数"，不是"整个进程抓过多少"。 */
data class PrefetchStat(
    val requested: Int,
    val ready: Int,
    val failed: Int,
    val memHit: Int,
    val diskHit: Int,
    val fetched: Int,
    val elapsedMs: Long,
) {
    /** 预取命中率（已在本地或预取成功）：0.0–1.0。 */
    val hitRate: Double get() = if (requested == 0) 0.0 else ready.toDouble() / requested
    override fun toString(): String =
        "预取 $requested 条：就绪 $ready（内存 $memHit / 磁盘 $diskHit / 现抓 $fetched）" +
            " 失败 $failed 命中率 ${(hitRate * 100).toInt()}% 用时 ${elapsedMs}ms"
}
