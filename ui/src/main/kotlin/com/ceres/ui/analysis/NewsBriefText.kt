package com.ceres.ui.analysis

import java.util.Locale


object NewsBriefText {

    enum class Dim { POLICY, FINANCE }

    /** 一篇语料（标题 + 摘要/正文）。[dims] 由调用方按词表打分后标注。 */
    data class Doc(
        val id: String,
        val title: String,
        val text: String,
        val source: String = "",
        val time: String = "",
        val url: String = "",
        val dims: Set<Dim> = emptySet(),
    ) {
        /** 语料串：标题在前（"首段命中"因此可判）。 */
        val corpus: String get() = title + "。" + text
    }

    data class Word(
        val text: String,
        val df: Int,
        val freq: Int,
        val dims: Set<Dim>,
        val score: Double,
    )

    data class Sentence(
        val text: String,
        val word: String,
        val docId: String,
        val docTitle: String,
        val url: String,
        val time: String,
        val source: String,
        val score: Double = 0.0,
    )

    /** 热词最长长度：再长就是"短语"（"务院部署扩大内需"这类 n-gram 碎片不进 chips）。 */
    const val MAX_WORD_LEN = 6

    /** 通用词/停用词：这些词出现再多也不构成"热点"（不指向任何具体事件）。 */
    private val STOP_WORDS = setOf(
        "今天", "昨天", "明天", "今年", "去年", "目前", "现在", "已经", "表示", "认为", "指出", "显示",
        "记者", "报道", "消息", "新闻", "相关", "有关", "方面", "情况", "问题", "工作", "进行", "实现",
        "需要", "可能", "应该", "必须", "成为", "作为", "由于", "因为", "如果", "但是", "而且", "以及",
        "市场", "公司", "投资者", "分析", "人士", "业内", "专家", "机构", "数据", "统计", "报告",
        "新增", "同比", "环比", "以上", "以下", "左右", "超过", "达到", "分别", "其中", "此外", "同时",
        "我们", "他们", "你们", "这个", "那个", "什么", "怎么", "为什么", "可以", "不能", "不会", "没有",
        "如何", "是否", "这样", "那样", "一些", "一个", "多个", "各种", "各项", "进一步", "持续", "不断",
        "重要", "主要", "大量", "部分", "全部", "整体", "基本", "相对", "明显", "较大", "较小", "小幅",
        "消息面", "基本面", "技术面", "盘面", "走势", "表现", "影响", "作用", "意义", "方向", "水平",
        "能力", "目标", "任务", "措施", "做法", "方式", "过程", "结果", "原因", "条件", "基础", "范围",
        "月份", "季度", "年度", "时间", "期间", "以来", "之后", "之前", "当时", "同期", "先前",
        "今日", "昨日", "明日", "本周", "上周", "本月", "上月", "早间", "晚间",
        // 数量单位碎片（从 "1万亿元" 切出来的 "万亿元" 不是词）
        "万亿元", "亿元", "万元", "亿美元", "百分点", "个百分点", "万亿",
    )

    private val HTML_TAG = Regex("<[^>]{1,80}>")
    private val ENTITY = Regex("&[a-zA-Z#0-9]{2,8};")
    private val ZERO_WIDTH = Regex("\\u200B|\\u200C|\\u200D|\\uFEFF")
    private val CJK_RUN = Regex("[A-Za-z0-9\\u4E00-\\u9FFF]+")
    private val PURE_DIGITS = Regex("[0-9]+(?:\\.[0-9]+)?%?")

    /** 清洗：去标签、实体、零宽、多余空白。保留全角标点（切句要用）。 */
    fun clean(raw: String): String {
        var s = raw.replace(HTML_TAG, " ").replace(ENTITY, " ").replace(ZERO_WIDTH, "")
        // 全角空格与不可见空白统一成半角空格，避免"看起来有词其实粘在一起"
        s = s.replace('\u3000', ' ').replace('\t', ' ').replace('\n', ' ')
        return s.replace(Regex(" {2,}"), " ").trim()
    }

    /**
     * 切句：`。！？；` 与换行为界；单句 >80 字时在最近的 `，` 处再切一刀
     * （否则"含热词但 200 字"的长段既塞不进 prompt、也不是"原句"）。
     */
    fun sentencesOf(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val raw = ArrayList<String>(16)
        val sb = StringBuilder()
        for (ch in text) {
            sb.append(ch)
            if (ch == '。' || ch == '！' || ch == '？' || ch == '；' || ch == '\n') {
                val s = sb.toString().trim()
                if (s.isNotEmpty()) raw.add(s)
                sb.clear()
            }
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) raw.add(tail)
        val out = ArrayList<String>(raw.size)
        for (s in raw) {
            val t = s.trim(' ', '。', '！', '？', '；')
            if (t.length <= 80) out.add(t) else out.addAll(splitLong(t))
        }
        return out.filter { it.isNotBlank() }
    }

    /** 超长句按 `，` 切开，每段 20–80 字；尾巴不足 20 字并回前一段（不产生碎片句）。 */
    private fun splitLong(s: String): List<String> {
        val parts = s.split('，')
        val out = ArrayList<String>(parts.size)
        val sb = StringBuilder()
        for (p in parts) {
            val t = p.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty() && sb.length + t.length > 80) {
                out.add(sb.toString().trim()); sb.clear()
            }
            if (sb.isNotEmpty()) sb.append('，')
            sb.append(t)
        }
        if (sb.isNotEmpty()) {
            val lastT = sb.toString().trim()
            if (out.isNotEmpty() && lastT.length < 20) out[out.size - 1] = out[out.size - 1] + "，" + lastT
            else out.add(lastT)
        }
        return out
    }

    /** 提取热词：见类 KDoc 的 1–4 步。 */
    fun keywords(docs: List<Doc>, top: Int = 18): List<Word> {
        if (docs.isEmpty() || top <= 0) return emptyList()
        // 词 → (df, freq, titleHit, firstParaHit)
        val df = HashMap<String, Int>()
        val freq = HashMap<String, Int>()
        val titleHit = HashMap<String, Int>()
        val firstHit = HashMap<String, Int>()
        for (doc in docs) {
            val title = clean(doc.title)
            val body = clean(doc.text)
            val seen = HashSet<String>()
            scan(title, isTitle = true, df = df, freq = freq, titleHit = titleHit, firstHit = firstHit, seen = seen)
            scan(body, isTitle = false, df = df, freq = freq, titleHit = titleHit, firstHit = firstHit, seen = seen)
        }
        val seeds = seedWords
        val cands = ArrayList<Word>(df.size)
        for ((w, n) in df) {
            if (w.length < 2) continue
            if (PURE_DIGITS.matches(w)) continue
            if (w in STOP_WORDS) continue
            // 含数字的候选一律不当词：`1万亿元`/`5个百分点`/`净买入超50亿元` 是短语不是热词；
            // 数字留给"原句"（原句照抄数字才是事实）
            if (w.any { it in '0'..'9' }) continue
            if (w.length > MAX_WORD_LEN) continue
            // 5–6 字短语（"务院部署扩大内需"这种从词中间起头的碎片）只在跨文档出现时才留
            if (w.length > 4 && n < 2) continue
            val f = freq[w] ?: 0
            val score = n * 3.0 + f * 1.0 + (titleHit[w] ?: 0) * 2.0 + (firstHit[w] ?: 0) * 1.0 +
                (if (w in seeds) 2.0 else 0.0)
            cands.add(Word(w, n, f, dimsOf(w), score))
        }
        // 重叠合并：长词吃掉短词（阈值 0.6 见 KDoc）
        val byText = HashMap<String, Word>()
        for (c in cands) if (byText[c.text] == null || byText[c.text]!!.score < c.score) byText[c.text] = c
        val kept = ArrayList<Word>(byText.size)
        outer@ for (c in byText.values) {
            for (longer in byText.values) {
                if (longer.text === c.text) continue
                if (longer.text.length <= c.text.length) continue
                if (!longer.text.contains(c.text)) continue
                if (longer.score >= c.score * 0.6 && longer.df >= c.df - 1) continue@outer
            }
            kept.add(c)
        }
        // 收尾不变量（比合并规则更硬）：**最终热词两两不互为子串**。
        // 合并规则漏掉的（换个起点的 n-gram、恰好分数接近的），在这里一次性清掉：
        // 页面上"政策/配套政策/货币政策"并列是纯噪音，探针直接断这条不变量。
        // 收尾不变量（比合并规则更硬，反复剪到稳定）：**最终热词两两不互为子串**。
        // 剪枝判据：若 O 与 W 有包含关系，且 O 覆盖面更好（df 更大；df 相同时短词优先），则丢掉 W。
        // 为什么 df 相同时也剪：`降准` 与 `降准落地` 同覆盖时，chips 要的是"降准"这个能点开一堆新闻的词。
        var cur: List<Word> = kept
        repeat(3) {
            cur = cur.filter { w ->
                cur.none { o ->
                    o.text != w.text && (o.text.contains(w.text) || w.text.contains(o.text)) &&
                        (o.df > w.df || (o.df == w.df && o.text.length < w.text.length))
                }
            }
        }
        val final = cur
        return final.sortedWith(compareByDescending<Word> { it.score }.thenBy { it.text }).take(top)
    }

    /** 在 [text] 里取 2–8 字 n-gram，累加统计。[seen] 是本篇已计过的词（DF 只计一次）。 */
    private fun scan(
        text: String,
        isTitle: Boolean,
        df: HashMap<String, Int>,
        freq: HashMap<String, Int>,
        titleHit: HashMap<String, Int>,
        firstHit: HashMap<String, Int>,
        seen: HashSet<String>,
    ) {
        for (m in CJK_RUN.findAll(text)) {
            val run = m.value
            if (run.length < 2) continue
            var i = 0
            while (i < run.length) {
                var n = 2
                while (n <= 8 && i + n <= run.length) {
                    val w = run.substring(i, i + n)
                    freq[w] = (freq[w] ?: 0) + 1
                    if (seen.add(w)) df[w] = (df[w] ?: 0) + 1
                    if (isTitle) titleHit[w] = (titleHit[w] ?: 0) + 1
                    n++
                }
                i++
            }
        }
        // 首段命中：正文里第一段（第一个句号之前）出现过的词 +1
        if (!isTitle) {
            val firstSentence = text.substringBefore('。').take(120)
            if (firstSentence.isNotEmpty()) {
                for (m in CJK_RUN.findAll(firstSentence)) {
                    val run = m.value
                    var i = 0
                    while (i < run.length) {
                        var n = 2
                        while (n <= 8 && i + n <= run.length) {
                            val w = run.substring(i, i + n)
                            firstHit[w] = (firstHit[w] ?: 0) + 1
                            n++
                        }
                        i++
                    }
                }
            }
        }
    }

    /** 词表种子（与 NewsBrief 的政策/金融词表同源；这里只做"加分"，不做归属判断的唯一依据）。 */
    private val seedWords: Set<String> = setOf(
        "降准", "降息", "加息", "政策", "会议", "美联储", "央行", "证监会", "财政部", "国务院",
        "关税", "通胀", "CPI", "PMI", "GDP", "汇率", "IPO", "回购", "减持", "增持", "财报", "营收",
        "净利", "涨停", "跌停", "成交额", "北向", "并购", "重组", "退市", "分红", "降费", "扩内需",
    )

    /** 一个词的维度归属（可同时属于两维）；不属于任何维度 = 空集（仍可作热词）。 */
    fun dimsOf(word: String): Set<Dim> {
        val out = HashSet<Dim>(2)
        if (POLICY_SEEDS.any { word.contains(it) || it.contains(word) }) out.add(Dim.POLICY)
        if (FINANCE_SEEDS.any { word.contains(it) || it.contains(word) }) out.add(Dim.FINANCE)
        return out
    }

    private val POLICY_SEEDS = setOf(
        "政策", "国务院", "国常会", "发改委", "工信部", "商务部", "财政部", "央行", "人民银行", "证监会",
        "金融监管", "外汇局", "统计局", "海关", "关税", "出口管制", "法案", "国会", "白宫", "美联储",
        "欧盟", "制裁", "反垄断", "监管", "规划", "条例", "试点", "批准", "部署", "中央", "会议",
    )

    private val FINANCE_SEEDS = setOf(
        "金融", "银行", "保险", "证券", "基金", "债", "股市", "A股", "港股", "美股", "汇率", "利率",
        "贷款", "货币", "IPO", "融资", "投资", "市值", "券商", "资本", "业绩", "财报", "减持", "增持",
        "回购", "分红", "退市", "加息", "降息", "降准", "通胀", "GDP", "PMI", "CPI", "信贷",
        "涨停", "跌停", "大盘", "指数", "板块", "成交", "营收", "净利",
    )

    /**
     * 带热词的原句（见 KDoc 第 5 步）。
     * [label] 由调用方给（`中文`/`英文`不影响逻辑）。
     */
    fun picks(docs: List<Doc>, words: List<Word>, perWord: Int = 3, max: Int = 22): List<Sentence> {
        if (docs.isEmpty() || words.isEmpty() || max <= 0) return emptyList()
        val out = ArrayList<Sentence>(max)
        val usedPrefix = HashSet<String>()
        for (w in words.sortedByDescending { it.score }) {
            var n = 0
            val cands = ArrayList<Sentence>(8)
            for (doc in docs) {
                val title = clean(doc.title)
                val body = clean(doc.text)
                val all = sentencesOf(if (body.isNotBlank()) body else title)
                for ((idx, s) in all.withIndex()) {
                    if (s.length < 12 || s.length > 80) continue
                    if (!s.contains(w.text)) continue
                    // 原句必须是原文子串（清洗后的语料也要能对上：正文里可能被标签打断，这里以"该句来自本文件的清洗文本"为准）
                    val score = w.score + (if (s.any { it in '0'..'9' }) 2.0 else 0.0) +
                        (if (idx == 0 || title.contains(w.text)) 1.0 else 0.0)
                    cands.add(Sentence(s, w.text, doc.id, title, doc.url, doc.time, doc.source, score))
                }
            }
            val sorted = cands.sortedByDescending { it.score }
            for (c in sorted) {
                if (n >= perWord) break
                val key = normKey(c.text)
                if (!usedPrefix.add(key)) continue
                out.add(c)
                n++
            }
            if (out.size >= max) break
        }
        return out.take(max)
    }

    /** 近似重复键：去掉标点空白后前 20 字（同一条快讯被两个源转发时，前 20 字几乎一样）。 */
    private fun normKey(s: String): String =
        s.replace(Regex("[\\s\\p{P}]"), "").lowercase(Locale.US).take(20)

    /** 维度打分：政策词 ×2 + 金融词 ×1（与旧 `NewsBrief.relevance` 同口径，只是拆成两维返回）。 */
    fun dims(text: String): Pair<Int, Int> {
        val t = text.lowercase(Locale.US)
        var policy = 0
        var finance = 0
        for (w in POLICY_SEEDS) if (t.contains(w.lowercase(Locale.US))) policy += 2
        for (w in FINANCE_SEEDS) if (t.contains(w.lowercase(Locale.US))) finance += 1
        return policy to finance
    }
}
