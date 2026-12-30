package com.ceres.ui.analysis

import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.Bar
import com.ceres.data.MarketRepository
import com.ceres.data.NewsItem
import com.ceres.data.Quote
import com.ceres.data.RankKind
import com.ceres.data.Result
import com.ceres.data.SearchHit
import com.ceres.data.clock.MarketClock
import com.ceres.data.units.FastDouble
import com.ceres.ui.component.formatAmount
import com.ceres.ui.component.formatPct
import com.ceres.ui.data.WatchlistKvStore
import com.ceres.ui.data.WatchlistStorage
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone


object NewsBrief {

    /** 报告字数目标（prompt 写 400–500；硬上限 [GEN_MAX_CHARS] 在句末截断）。 */
    const val TARGET_CHARS = 500
    const val GEN_MAX_CHARS = 520
    const val NEWS_COUNT = 10

    /** 覆盖面的三段配额（政策/金融各自保底，见 [collect]）。 */
    const val POLICY_QUOTA = 15
    const val FINANCE_QUOTA = 20

    /** 抓正文的上限：篇数 / 并发 / 单条超时 / 总预算 / 每篇截断。 */
    const val BODY_MAX = 30
    const val BODY_CONCURRENCY = 4
    const val BODY_TIMEOUT_MS = 8_000L
    const val BODY_BUDGET_MS = 45_000L
    const val BODY_CHARS = 1_500

    /** 语料窗口：近 24 小时（当日新闻优先，但 00:xx 跨日时不能只剩几十分钟的池子）。 */
    const val WINDOW_MS = 24 * 3_600_000L

    const val FRESH_MS = 90 * 60_000L
    const val RETRY_MS = 10 * 60_000L

    private const val KV_PREFIX = "newsbrief.v2."
    private const val KV_DAY = KV_PREFIX + "day"
    private const val KV_PHASE = KV_PREFIX + "phase"
    private const val KV_TEXT = KV_PREFIX + "text"
    private const val KV_MODEL = KV_PREFIX + "model"
    private const val KV_MODEL_KEY = KV_PREFIX + "modelKey"
    private const val KV_AT = KV_PREFIX + "at"
    private const val KV_WORDS = KV_PREFIX + "words"
    private const val KV_SNIPPETS = KV_PREFIX + "snippets"
    private const val KV_MARKET = KV_PREFIX + "market"
    private const val KV_FALLBACK = KV_PREFIX + "fallback"
    private const val KV_DIMS = KV_PREFIX + "dims"

    // 旧格式（v1）只读键：读出后标 version=1，界面渲染纯文本 + "旧版简报"提示
    private const val KV1_DAY = "newsbrief.v1.day"
    private const val KV1_PHASE = "newsbrief.v1.phase"
    private const val KV1_TEXT = "newsbrief.v1.text"
    private const val KV1_MODEL = "newsbrief.v1.model"
    private const val KV1_MODEL_KEY = "newsbrief.v1.modelKey"
    private const val KV1_AT = "newsbrief.v1.at"

    /** 一份热词（页面 chips 用；落盘时压成一行）。 */
    data class HotWord(val text: String, val df: Int, val dims: List<String>) {
        val isPolicy: Boolean get() = dims.contains("P")
        val isFinance: Boolean get() = dims.contains("F")
    }

    /** 一条原句（页面列表用；带来源/时间/链接，点开即原文）。 */
    data class Snippet(
        val text: String,
        val word: String,
        val url: String,
        val time: String,
        val source: String,
        val title: String,
    )

    /** 大盘一行（**与简报同一生成时刻**，不独立刷新：刷新隔开就会同屏两个时间口径）。 */
    data class IndexRow(
        val secid: String,
        val name: String,
        val lastDate: String,
        val dayPct: Double?,
        val pct5: Double?,
        val ytdPct: Double?,
        val quarterPct: Double?,
        /** true = 这一行是盘中实时口径（dayPct=现价 vs 昨收；lastDate=今日）；老 kv 读出为 false。 */
        val live: Boolean = false,
    )

    data class MarketLine(
        val atMs: Long,
        val basis: String,
        val mode: String,
        val rows: List<IndexRow>,
    )

    /** 生成一次的简报（也是 kv 里存的东西）。 */
    data class Stored(
        val day: String,
        val phase: String,
        val text: String,
        val model: String,
        val at: Long,
        val modelKey: String = "",
        /** 1 = 旧格式（只有文本）；2 = 新版（热词/原句/大盘行齐全）。 */
        val version: Int = 2,
        val words: List<HotWord> = emptyList(),
        val snippets: List<Snippet> = emptyList(),
        val market: MarketLine? = null,
        /** true = 本地规则版兜底（模型没返回），只保 [RETRY_MS]。 */
        val fallback: Boolean = false,
        val policyCount: Int = 0,
        val financeCount: Int = 0,
    )

    data class Outcome(
        val ok: Boolean,
        val text: String = "",
        val error: String? = null,
        val model: String = "",
        val at: Long = 0L,
        val phase: String = "",
        val modelKey: String = "",
        val stored: Stored? = null,
        val fallback: Boolean = false,
    )

    data class Doc(
        val id: String,
        val title: String,
        val text: String,
        val url: String,
        val time: String,
        val source: String,
        val dims: Set<NewsBriefText.Dim>,
        val bodyChars: Int = 0,
    )

    /** 一次生成用到的全部输入（纯数据，便于探针直接构造）。 */
    data class Snapshot(
        val atMs: Long,
        val date: String,
        val hhmm: String,
        val weekday: String,
        val phase: String,
        val sessionLabel: String,
        val news: List<NewsItem>,
        val industryTop: List<Board>,
        val industryBottom: List<Board>,
        val conceptTop: List<Board>,
        val conceptBottom: List<Board>,
        val gainers: List<Quote>,
        val losers: List<Quote>,
        val amount: List<Quote>,
        val hot: List<SearchHit>,
        val missing: List<String> = emptyList(),
        /** 新版：语料 / 热词 / 原句 / 大盘 / 维度配额实际条数。 */
        val docs: List<Doc> = emptyList(),
        val words: List<HotWord> = emptyList(),
        val snippets: List<Snippet> = emptyList(),
        val market: MarketLine? = null,
        val policyCount: Int = 0,
        val financeCount: Int = 0,
        val bodiesFetched: Int = 0,
    )

    data class Prompt(val system: String, val user: String)

    // ------------------------------------------------------------------ 时段与缓存键

    private fun zone(): TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    private fun fmt(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = zone() }

    fun todayKey(atMs: Long = System.currentTimeMillis()): String = fmt("yyyy-MM-dd").format(Date(atMs))

    /** 盘前 / 上午 / 午间 / 下午 / 收盘后 / 非交易日 —— 同一档里复用同一份简报。 */
    fun phaseOf(atMs: Long = System.currentTimeMillis()): String {
        val clock = MarketClock.at(atMs, MarketClock.ClockMarket.CN)
        val st = MarketClock.sessionState(clock, MarketClock.ClockMarket.CN)
        return when (st.session) {
            MarketClock.Session.PRE_OPEN, MarketClock.Session.CALL_AUCTION, MarketClock.Session.AUCTION_GAP -> "PRE"
            MarketClock.Session.TRADING -> if (clock.minutes < 12 * 60) "AM" else "PM"
            MarketClock.Session.LUNCH_BREAK -> "LUNCH"
            MarketClock.Session.CLOSED -> "CLOSE"
            MarketClock.Session.NON_TRADE_DAY -> "OFF"
        }
    }

    fun phaseKey(atMs: Long = System.currentTimeMillis()): String = todayKey(atMs) + ":" + phaseOf(atMs)

    // ------------------------------------------------------------------ kv（v2 + 旧格式兼容）

    fun stored(kv: WatchlistKvStore? = null): Stored? {
        val k = kv ?: WatchlistStorage.kv ?: return null
        val text = k.get(KV_TEXT)?.takeIf { it.isNotBlank() }
        if (text != null) {
            val day = k.get(KV_DAY) ?: return null
            return Stored(
                day = day,
                phase = k.get(KV_PHASE).orEmpty(),
                text = text,
                model = k.get(KV_MODEL).orEmpty(),
                at = k.get(KV_AT)?.toLongOrNull() ?: 0L,
                modelKey = k.get(KV_MODEL_KEY).orEmpty(),
                version = 2,
                words = decodeWords(k.get(KV_WORDS)),
                snippets = decodeSnippets(k.get(KV_SNIPPETS)),
                market = decodeMarket(k.get(KV_MARKET)),
                fallback = k.get(KV_FALLBACK) == "1",
                policyCount = (k.get(KV_DIMS)?.substringBefore('/')?.toIntOrNull() ?: 0),
                financeCount = (k.get(KV_DIMS)?.substringAfter('/')?.toIntOrNull() ?: 0),
            )
        }
        // 旧格式：v1 只有文本 → version=1（界面据此标"旧版简报"、不给热词/原句/大盘）
        val day1 = k.get(KV1_DAY) ?: return null
        val text1 = k.get(KV1_TEXT)?.takeIf { it.isNotBlank() } ?: return null
        return Stored(
            day = day1,
            phase = k.get(KV1_PHASE).orEmpty(),
            text = text1,
            model = k.get(KV1_MODEL).orEmpty(),
            at = k.get(KV1_AT)?.toLongOrNull() ?: 0L,
            modelKey = k.get(KV1_MODEL_KEY).orEmpty(),
            version = 1,
        )
    }

    /** 新鲜度：同一天 + 90 分钟（[FRESH_MS]）；本地规则版只保 [RETRY_MS]。 */
    fun cachedFresh(kv: WatchlistKvStore? = null, atMs: Long = System.currentTimeMillis()): Stored? {
        val s = stored(kv) ?: return null
        if (s.day != todayKey(atMs)) return null
        if (!isFresh(s, atMs)) return null
        return s
    }

    fun isFresh(s: Stored, atMs: Long = System.currentTimeMillis()): Boolean {
        val age = atMs - s.at
        val keep = if (s.fallback) RETRY_MS else FRESH_MS
        return age in -60_000L..keep
    }

    fun freshRemainingMs(s: Stored?, atMs: Long = System.currentTimeMillis()): Long {
        if (s == null || s.day != todayKey(atMs)) return 0L
        val keep = if (s.fallback) RETRY_MS else FRESH_MS
        return (s.at + keep - atMs).coerceAtLeast(0L)
    }

    private fun save(kv: WatchlistKvStore?, s: Stored) {
        val k = kv ?: WatchlistStorage.kv ?: return
        k.put(KV_DAY, s.day)
        k.put(KV_PHASE, s.phase)
        k.put(KV_TEXT, s.text)
        k.put(KV_MODEL, s.model)
        k.put(KV_MODEL_KEY, s.modelKey)
        k.put(KV_AT, s.at.toString())
        k.put(KV_WORDS, encodeWords(s.words))
        k.put(KV_SNIPPETS, encodeSnippets(s.snippets))
        k.put(KV_MARKET, encodeMarket(s.market))
        k.put(KV_FALLBACK, if (s.fallback) "1" else "0")
        k.put(KV_DIMS, "${s.policyCount}/${s.financeCount}")
    }

    internal fun clearForTest(kv: WatchlistKvStore) {
        for (key in listOf(
            KV_DAY, KV_PHASE, KV_TEXT, KV_MODEL, KV_MODEL_KEY, KV_AT, KV_WORDS, KV_SNIPPETS, KV_MARKET, KV_FALLBACK, KV_DIMS,
            KV1_DAY, KV1_PHASE, KV1_TEXT, KV1_MODEL, KV1_MODEL_KEY, KV1_AT,
        )) kv.put(key, "")
    }

    // 落盘编码：全部"竖线/分号分隔"的紧凑文本，坏行丢弃（宁可少一条，不许整份读不出）
    private fun encodeWords(words: List<HotWord>): String =
        words.take(18).joinToString(";") { it.text + "|" + it.df + "|" + it.dims.joinToString("") }

    private fun decodeWords(raw: String?): List<HotWord> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').mapNotNull { row ->
            val p = row.split('|')
            val t = p.getOrNull(0)?.trim().orEmpty()
            if (t.isBlank()) return@mapNotNull null
            HotWord(t, p.getOrNull(1)?.toIntOrNull() ?: 0, p.getOrNull(2)?.map { it.toString() } ?: emptyList())
        }
    }

    private fun encodeSnippets(list: List<Snippet>): String =
        list.take(22).joinToString(";") { s ->
            listOf(s.word, s.text, s.url, s.time, s.source, s.title).joinToString("|") { it.replace('\n', ' ').replace(';', ' ') }
        }

    private fun decodeSnippets(raw: String?): List<Snippet> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').mapNotNull { row ->
            val p = row.split('|')
            if (p.size < 6 || p[1].isBlank()) return@mapNotNull null
            Snippet(text = p[1], word = p[0], url = p[2], time = p[3], source = p[4], title = p[5])
        }
    }

    private fun encodeMarket(m: MarketLine?): String {
        if (m == null) return ""
        val head = listOf(m.atMs.toString(), m.mode, m.basis).joinToString("|")
        val rows = m.rows.joinToString(";") { r ->
            listOf(
                r.secid, r.name, r.lastDate, num(r.dayPct), num(r.pct5), num(r.ytdPct), num(r.quarterPct),
                if (r.live) "1" else "0",
            ).joinToString(",")
        }
        return head + "\n" + rows
    }

    // 落盘用固定 2 位小数（不带百分号、不带正负号）：这是存储格式，不受显示偏好影响；格式化仍需走 `Units`。
    private fun num(v: Double?): String = if (v == null) "n" else com.ceres.data.units.Units.fmtPctBare(v, 2)

    private fun decodeMarket(raw: String?): MarketLine? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split('\n')
        if (parts.size != 2) return null
        val head = parts[0].split('|')
        val at = head.getOrNull(0)?.toLongOrNull() ?: return null
        val rows = parts[1].split(';').mapNotNull { r ->
            val p = r.split(',')
            if (p.size < 7) return@mapNotNull null
            IndexRow(
                p[0], p[1], p[2],
                dbl(p[3]), dbl(p[4]), dbl(p[5]), dbl(p[6]),
                live = p.getOrNull(7) == "1",
            )
        }
        if (rows.isEmpty()) return null
        return MarketLine(at, head.getOrNull(2).orEmpty(), head.getOrNull(1).orEmpty(), rows)
    }

    private fun dbl(s: String): Double? = if (s == "n") null else FastDouble.parse(s)

    // ------------------------------------------------------------------ 维度词表（政策 ×2 / 金融 ×1）

    private val POLICY_WORDS = listOf(
        "政策", "国务院", "国常会", "发改委", "工信部", "商务部", "财政部", "央行", "人民银行", "证监会",
        "金融监管", "外汇局", "统计局", "海关", "关税", "出口管制", "法案", "参议院", "众议院",
        "国会", "白宫", "美联储", "欧盟", "制裁", "反垄断", "监管", "规划", "意见", "通知", "方案",
        "部署", "会议", "全会", "中央", "经济工作会议", "十五五", "十四五", "条例", "试行", "审批", "试点",
    )

    private val FINANCE_WORDS = listOf(
        "金融", "银行", "保险", "证券", "基金", "债", "股市", "A股", "港股", "美股", "汇率", "利率", "贷款",
        "货币", "IPO", "融资", "投资", "市值", "券商", "资本", "上市公司", "业绩", "财报", "减持",
        "增持", "回购", "分红", "退市", "风险", "加息", "降息", "降准", "通胀", "GDP", "PMI", "CPI", "信贷",
        "涨停", "跌停", "大盘", "指数", "板块", "成交", "营收", "净利",
    )

    /** 一条新闻的「金融/政策相关度」分（政策 ×2 + 金融 ×1，只看标题与摘要；旧探针沿用此函数名）。 */
    fun relevance(item: NewsItem): Int {
        val t = item.title + " " + item.summary
        var s = 0
        for (w in POLICY_WORDS) if (t.contains(w)) s += 2
        for (w in FINANCE_WORDS) if (t.contains(w)) s += 1
        return s
    }

    /** 政策维分 / 金融维分（分开算：一条可以同时进两维）。 */
    fun dimensionOf(item: NewsItem): Pair<Int, Int> = NewsBriefText.dims(item.title + " " + item.summary)

    /**
     * 从 [items] 里挑当日金融/政策相关的前 [n] 条（**旧 API，保留给探针与"日更"路径**）。
     * 新路径用 [pickByDims]：两维各自配额，不再只挑 10 条。
     */
    fun pickNews(items: List<NewsItem>, n: Int = NEWS_COUNT, atMs: Long = System.currentTimeMillis()): List<NewsItem> {
        if (items.isEmpty() || n <= 0) return emptyList()
        val prefix = fmt("MM-dd").format(Date(atMs))
        val today = items.filter { timeWithin(it, atMs) && it.time.startsWith(prefix) }
        val pool = if (today.isNotEmpty()) today else items.filter { timeWithin(it, atMs) }.ifEmpty { items }
        val indexed = pool.withIndex()
        val scored = indexed.sortedWith(
            compareByDescending<IndexedValue<NewsItem>> { relevance(it.value) }.thenBy { it.index }
        )
        return scored.take(n).sortedBy { it.index }.map { it.value }
    }

    /** 是否落在近 [WINDOW_MS]（用条目的 "MM-dd HH:mm" 反推日期；认不出就当作窗口内）。 */
    fun timeWithin(item: NewsItem, atMs: Long): Boolean {
        val t = parseItemTime(item.time, atMs) ?: return true
        val age = atMs - t
        return age in -2 * 60_000L..WINDOW_MS
    }

    private fun parseItemTime(s: String, atMs: Long): Long? {
        val m = Regex("""(\d{1,2})-(\d{1,2})\s+(\d{1,2}):(\d{2})""").find(s) ?: return null
        val mo = m.groupValues[1].toIntOrNull() ?: return null
        val d = m.groupValues[2].toIntOrNull() ?: return null
        val h = m.groupValues[3].toIntOrNull() ?: return null
        val mi = m.groupValues[4].toIntOrNull() ?: return null
        val year = todayKey(atMs).substring(0, 4).toIntOrNull() ?: return null
        // 12 月看 1 月的条目 = 去年（跨年场景）
        val y = if (mo > parseMonth(atMs) + 1) year - 1 else year
        return runCatching { fmt("yyyy-MM-dd HH:mm").parse(String.format(Locale.US, "%04d-%02d-%02d %02d:%02d", y, mo, d, h, mi))?.time }
            .getOrNull()
    }

    private fun parseMonth(atMs: Long): Int = todayKey(atMs).substring(5, 7).toIntOrNull() ?: 1

    /**
     * 双维度挑料：政策维按政策分降序取 [POLICY_QUOTA]、金融维按金融分降序取 [FINANCE_QUOTA]，
     * 两维取并集（一条可同时在两维），再按时间新→旧；不足配额时按相关度补足（不足数由调用方记进 missing）。
     */
    fun pickByDims(
        items: List<NewsItem>,
        atMs: Long,
        policyQuota: Int = POLICY_QUOTA,
        financeQuota: Int = FINANCE_QUOTA,
    ): Triple<List<NewsItem>, Int, Int> {
        val pool = items.filter { timeWithin(it, atMs) }
        if (pool.isEmpty()) return Triple(emptyList(), 0, 0)
        fun byScore(which: Int): List<NewsItem> = pool
            .map { it to (if (which == 0) dimensionOf(it).first else dimensionOf(it).second) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<NewsItem, Int>> { it.second }.thenBy { it.first.id })
            .map { it.first }
        val policy = byScore(0)
        val finance = byScore(1)
        val policyPick = policy.take(policyQuota)
        val financePick = finance.take(financeQuota)
        val union = LinkedHashMap<String, NewsItem>()
        for (n in policyPick + financePick) union[n.id] = n
        // 两维都不沾的（宏观/外盘类）在配额没满时补足：按原文顺序（新→旧）
        if (union.size < maxOf(policyQuota, financeQuota)) {
            for (n in pool.sortedWith(compareByDescending { relevance(it) })) {
                if (union.size >= maxOf(policyQuota, financeQuota)) break
                union[n.id] = n
            }
        }
        val ordered = union.values.sortedWith(compareByDescending<NewsItem> { parseItemTime(it.time, atMs) ?: 0L })
        return Triple(ordered, policyPick.size, financePick.size)
    }

    // ------------------------------------------------------------------ 采数

    private suspend fun <T> safe(timeoutMs: Long = 10_000L, block: suspend () -> Result<T>): Result<T> =
        withTimeoutOrNull(timeoutMs) {
            runCatching { block() }.getOrElse { Result.Err(it.message ?: it.javaClass.simpleName) }
        } ?: Result.Err("取数超时")

    /**
     * 收集一次简报要用的数据。任何一块失败只在 [Snapshot.missing] 里记一笔，不让整份简报失败。
     * [seedNews]/[seedConcepts]/[seedHot] 是页面已经拿到的那份（省一次重复请求）。
     */
    suspend fun collect(
        repo: MarketRepository,
        atMs: Long = System.currentTimeMillis(),
        seedNews: List<NewsItem> = emptyList(),
        seedConcepts: List<Board> = emptyList(),
        seedHot: List<SearchHit> = emptyList(),
    ): Snapshot {
        val missing = ArrayList<String>()
        val pool = ArrayList<NewsItem>()
        val seen = HashSet<String>()
        fun addNews(list: List<NewsItem>) {
            for (n in list) {
                if (n.id.isBlank()) continue
                val key = dedupeKey(n)
                if (!seen.add(key)) continue
                pool.add(n)
            }
        }
        addNews(seedNews)

        val r1 = safe { repo.news(null, 20) }
        when (r1) { is Result.Ok -> addNews(r1.value); is Result.Err -> missing += "资讯第1页" }
        for (page in 2..5) {
            if (pool.size >= 80) break
            val r = safe { repo.newsPage(page = page, limit = 20) }
            when (r) {
                is Result.Ok -> { if (r.value.isEmpty()) break else addNews(r.value) }
                is Result.Err -> { missing += "资讯第${page}页"; break }
            }
        }
        // ② 多源快讯（见闻/金十；数据层已走腿体系与调度闸）
        val flash = safe { repo.flashNews(30) }
        when (flash) {
            is Result.Ok -> addNews(flash.value)
            is Result.Err -> missing += "快讯(见闻/金十)"
        }

        val industry = safe { repo.boards(BoardKind.INDUSTRY, 20) }.also { if (it is Result.Err) missing += "行业板块" }
        val concept = if (seedConcepts.isNotEmpty()) Result.Ok(seedConcepts)
        else safe { repo.boards(BoardKind.CONCEPT, 20) }.also { if (it is Result.Err) missing += "概念板块" }
        val gainers = safe { repo.rank(RankKind.GAINERS, 10) }.also { if (it is Result.Err) missing += "涨幅榜" }
        val losers = safe { repo.rank(RankKind.LOSERS, 5) }.also { if (it is Result.Err) missing += "跌幅榜" }
        val amount = safe { repo.rank(RankKind.AMOUNT, 10) }.also { if (it is Result.Err) missing += "成交额榜" }
        val hot = if (seedHot.isNotEmpty()) Result.Ok(seedHot)
        else safe { repo.hotSearch() }.also { if (it is Result.Err) missing += "热榜" }

        // ③ 双维度挑料 → 正文 → 热词/原句
        val (picked, policyN, financeN) = pickByDims(pool, atMs)
        if (policyN < POLICY_QUOTA) missing += "政策维仅 $policyN 条"
        if (financeN < FINANCE_QUOTA) missing += "金融维仅 $financeN 条"
        val (docs, bodies) = buildDocs(picked, atMs)
        val words = NewsBriefText.keywords(docs.map { it.toTextDoc() })
        val snippets = NewsBriefText.picks(docs.map { it.toTextDoc() }, words)
        val hotWords = words.map {
            HotWord(
                text = it.text,
                df = it.df,
                dims = buildList {
                    if (it.dims.contains(NewsBriefText.Dim.POLICY)) add("P")
                    if (it.dims.contains(NewsBriefText.Dim.FINANCE)) add("F")
                },
            )
        }
        val snips = snippets.map {
            Snippet(text = it.text, word = it.word, url = it.url, time = it.time, source = it.source, title = it.docTitle)
        }

        // ④ 大盘（本地算，只用已完成日线）
        val market = marketBlock(repo, atMs, missing)

        val ind = (industry as? Result.Ok)?.value ?: emptyList()
        val con = (concept as? Result.Ok)?.value ?: emptyList()
        return snapshotOf(
            atMs = atMs,
            news = picked.take(40),
            industry = ind,
            concept = con,
            gainers = (gainers as? Result.Ok)?.value ?: emptyList(),
            losers = (losers as? Result.Ok)?.value ?: emptyList(),
            amount = (amount as? Result.Ok)?.value ?: emptyList(),
            hot = (hot as? Result.Ok)?.value ?: emptyList(),
            missing = missing,
            docs = docs,
            words = hotWords,
            snippets = snips,
            market = market,
            policyCount = policyN,
            financeCount = financeN,
            bodiesFetched = bodies,
        )
    }

    /** 去重键：url（去 query/尾斜杠）优先，无 url 用标题归一 + 前 40 字。 */
    internal fun dedupeKey(n: NewsItem): String {
        val u = n.url.substringBefore('?').substringBefore('#').trimEnd('/').lowercase()
        if (u.isNotEmpty()) return "u:$u"
        return "t:" + n.title.replace(Regex("[\\s\\u3000]+"), "").trim('【', '】', '「', '」').take(40)
    }

    /**
     * 选中条 → 语料（含正文）。
     *
     * 抓正文只对东财文章页做（[com.ceres.data.news.NewsArticleFetcher] 的 `#ContentBody` 抽取已在数据层）；
     * 其它源用摘要（快讯本身就是全文）。并发 [BODY_CONCURRENCY]、单条 [BODY_TIMEOUT_MS]、总预算 [BODY_BUDGET_MS]。
     * **总预算到点就停**：剩下的条目直接用摘要，不阻塞生成；协程取消也随之收敛。
     */
    private suspend fun buildDocs(items: List<NewsItem>, atMs: Long): Pair<List<Doc>, Int> {
        val dimLabels = items.associateWith { dimensionOf(it) }
        val docs = items.map { n ->
            Doc(
                id = n.id,
                title = NewsBriefText.clean(n.title),
                text = NewsBriefText.clean(n.summary),
                url = n.url,
                time = n.time,
                source = n.source,
                dims = buildSet {
                    val (p, f) = dimLabels[n] ?: (0 to 0)
                    if (p > 0) add(NewsBriefText.Dim.POLICY)
                    if (f > 0) add(NewsBriefText.Dim.FINANCE)
                },
            )
        }.toMutableList()
        val targets = docs.withIndex().filter { (_, d) -> isEastmoneyArticle(d.url) }.take(BODY_MAX)
        var fetched = 0
        val sem = Semaphore(BODY_CONCURRENCY)
        withTimeoutOrNull(BODY_BUDGET_MS) {
            coroutineScope {
                targets.map { (idx, doc) ->
                    async {
                        sem.withPermit {
                            val body = withTimeoutOrNull(BODY_TIMEOUT_MS) {
                                runCatching { com.ceres.data.news.NewsArticleFetcher.fetch(doc.url) }.getOrNull()
                            }
                            val art = (body as? Result.Ok)?.value
                            val text = art?.paragraphs?.joinToString("\n").orEmpty()
                            if (text.length >= 200) {
                                docs[idx] = doc.copy(text = NewsBriefText.clean(text.take(BODY_CHARS)), bodyChars = text.length)
                                fetched++
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        return docs to fetched
    }

    internal fun isEastmoneyArticle(url: String): Boolean {
        if (url.isBlank()) return false
        // 不用 `java.net.URI`（UI 层不许碰网络栈，arch-check 会拦）：纯字符串切 scheme/authority，
        // 判 host 是否 eastmoney.com 或其子域（后缀比对，不允许 `x-eastmoney.com` 这类包含式匹配）。
        val authority = url.substringAfter("://", "").substringBefore('/').substringBefore('?').lowercase()
        val host = authority.substringAfterLast('@').substringBefore(':')
        val em = host == "eastmoney.com" || host.endsWith(".eastmoney.com")
        return em && (url.contains("/a/") || url.contains("news"))
    }

    private fun Doc.toTextDoc(): NewsBriefText.Doc =
        NewsBriefText.Doc(id, title, text, source, time, url, dims)

    /**
     * 大盘块：三个指数各自取日线（并发）。盘中直接用日线末根（未完成，close=现价）算价格类统计，
     * 不再额外请求实时指数；失败的进 missing，不猜。
     */
    private suspend fun marketBlock(
        repo: MarketRepository,
        atMs: Long,
        missing: MutableList<String>,
    ): MarketLine? = coroutineScope {
        val maps = NewsBriefMarket.INDEX_SECIDS.map { secid ->
            async {
                val r = safe(12_000L) { repo.bars(secid, 101, NewsBriefMarket.BARS_NEEDED) }
                secid to (r as? Result.Ok)?.value.orEmpty()
            }
        }.awaitAll().toMap()
        val block = NewsBriefMarket.block(atMs, maps)
        if (block.missing.isNotEmpty()) missing += "大盘(${block.missing.joinToString("、")})"
        if (!block.usable) return@coroutineScope null
        MarketLine(
            atMs = atMs,
            basis = block.basis,
            mode = block.mode.name,
            rows = block.stats.map {
                IndexRow(it.secid, it.name, it.lastDate, it.dayPct, it.pct5, it.ytdPct, it.quarterPct, live = it.live)
            },
        )
    }

    /** 纯函数：把各块数据整理成 [Snapshot]（旧探针入口，新增字段都有默认值）。 */
    fun snapshotOf(
        atMs: Long,
        news: List<NewsItem>,
        industry: List<Board>,
        concept: List<Board>,
        gainers: List<Quote>,
        losers: List<Quote>,
        amount: List<Quote>,
        hot: List<SearchHit>,
        missing: List<String> = emptyList(),
        docs: List<Doc> = emptyList(),
        words: List<HotWord> = emptyList(),
        snippets: List<Snippet> = emptyList(),
        market: MarketLine? = null,
        policyCount: Int = 0,
        financeCount: Int = 0,
        bodiesFetched: Int = 0,
    ): Snapshot {
        val clock = MarketClock.at(atMs, MarketClock.ClockMarket.CN)
        val st = MarketClock.sessionState(clock, MarketClock.ClockMarket.CN)
        val moved = (industry + concept).any { kotlin.math.abs(it.pct) > 0.001 }
        fun top(bs: List<Board>): List<Board> =
            if (!moved) emptyList() else bs.sortedByDescending { it.pct }.take(4)
        fun bottom(bs: List<Board>): List<Board> =
            if (!moved) emptyList() else bs.sortedBy { it.pct }.filter { it.pct < -0.001 }.take(2)
        return Snapshot(
            atMs = atMs,
            date = fmt("yyyy-MM-dd").format(Date(atMs)),
            hhmm = clock.hhmmss.substring(0, 5),
            weekday = fmt("EEEE").format(Date(atMs)),
            phase = phaseOf(atMs),
            sessionLabel = st.label,
            news = news,
            industryTop = top(industry),
            industryBottom = bottom(industry),
            conceptTop = top(concept),
            conceptBottom = bottom(concept),
            gainers = gainers.take(10),
            losers = losers.take(5),
            amount = amount.take(10),
            hot = hot.take(10),
            missing = missing,
            docs = docs,
            words = words,
            snippets = snippets,
            market = market,
            policyCount = policyCount,
            financeCount = financeCount,
            bodiesFetched = bodiesFetched,
        )
    }

    // ------------------------------------------------------------------ prompt

    private const val SYSTEM =
        "你是中文财经编辑。只依据用户提供的当日数据，写一份当日消息面综合分析（400–500 个汉字，不得超过 520 字）。" +
            "硬性要求：" +
            "1) 只能使用给定数据中出现的数字、日期、公司名、关键词与编号，不得补充数据中没有的内容；" +
            "2) 结构固定：①一句话定调 ②政策线（引用【热点关键词】里的政策词或【原句】编号）" +
            "③金融/市场线（引用金融词或原句编号）④大盘一句话（只能引用【大盘】里的数字，并复述其口径）⑤风险提示一句；" +
            "3) 引用原句时在句末标 `（见N）`，N 是【原句】里的编号；不得改写原句成结论；" +
            "4) 若某块数据缺失、或涨跌全为 0（盘前/非交易时段），直接说明暂无变化，不要编造；" +
            "5) 若【时间】里的市场状态是未开盘、集合竞价或待开盘，必须写明「盘前」，不得说成「截至收盘」；" +
            "6) 只输出报告正文，不要标题、不要解释、不要 Markdown 标记。"

    fun buildPrompt(s: Snapshot): Prompt {
        val d = StringBuilder(4200)
        d.append("【时间】").append(s.date).append(' ').append(s.hhmm).append('（').append(s.weekday)
            .append("）· 市场状态：").append(s.sessionLabel).append('\n')

        // ① 大盘（本地算的定长口径；缺就写缺）
        d.append("\n【大盘】")
        val m = s.market
        if (m == null || m.rows.isEmpty()) d.append("（未取到）\n")
        else {
            d.append(m.basis).append('\n')
            for (r in m.rows) {
                // 这一行只有 bars 派生出来的涨跌（收盘点位在页面行上，不塞 prompt 里当第二种口径）
                val pctParts = ArrayList<String>(5)
                r.dayPct?.let { pctParts += "日 ${NewsBriefMarket.pct(it)}" }
                r.pct5?.let { pctParts += "5日 ${NewsBriefMarket.pct(it)}" }
                r.ytdPct?.let { pctParts += "年初至今 ${NewsBriefMarket.pct(it)}" }
                r.quarterPct?.let { pctParts += "本季 ${NewsBriefMarket.pct(it)}" }
                d.append("· ").append(r.name)
                    .append(if (r.live) "（实时）：" else "（截至 " + r.lastDate + "）：")
                    .append(if (pctParts.isEmpty()) "缺" else pctParts.joinToString("；")).append('\n')
            }
        }

        // ② 热词
        d.append("\n【热点关键词 ").append(s.words.size).append(" 个（括号内为出现篇数，P=政策 F=金融）】\n")
        if (s.words.isEmpty()) d.append("（未提取到）\n")
        else d.append(s.words.joinToString("、") { "${it.text}(${it.df}${if (it.dims.isEmpty()) "" else "," + it.dims.joinToString("")})" }).append('\n')

        // ③ 原句（编号 + 原文照抄；正文不塞 prompt）
        //   没有原句（未抓到底文/语料过短）时退化成标题列表：宁可给 20 条标题，也不要让模型"无料可写"

        d.append("\n【原句（均为原文照抄，共 ").append(s.snippets.size).append(" 条）】\n")
        if (s.snippets.isEmpty()) {
            d.append("（未提取到，以下为标题）\n")
            val titles = s.docs.map { it.title }.filter { it.isNotBlank() }.ifEmpty { s.news.map { it.title } }
            titles.take(20).forEachIndexed { i, t -> d.append(i + 1).append(". ").append(t.take(80)).append('\n') }
        } else s.snippets.forEachIndexed { i, sn ->
            d.append(i + 1).append(". [").append(sn.source.ifBlank { "?" }).append(' ').append(sn.time).append("] ")
                .append(sn.text.take(80)).append('\n')
        }

        fun boards(label: String, top: List<Board>, bottom: List<Board>) {
            d.append("\n【").append(label).append("】")
            if (top.isEmpty() && bottom.isEmpty()) d.append("涨跌全为 0（盘前/非交易时段或未取到）")
            else {
                d.append("领涨：").append(if (top.isEmpty()) "（无）" else top.joinToString("、") { "${it.name} ${formatPct(it.pct)}" })
                if (bottom.isNotEmpty()) d.append("；领跌：").append(bottom.joinToString("、") { "${it.name} ${formatPct(it.pct)}" })
            }
            d.append('\n')
        }
        boards("行业板块", s.industryTop, s.industryBottom)
        boards("概念板块", s.conceptTop, s.conceptBottom)

        fun rank(label: String, list: List<Quote>, withAmount: Boolean) {
            d.append("【").append(label).append("】")
            if (list.isEmpty()) d.append("（未取到）")
            else d.append(list.joinToString("、") {
                val extra = if (withAmount) " ${formatAmount(it.amount)}" else ""
                "${it.name} ${formatPct(it.pct)}$extra"
            })
            d.append('\n')
        }
        rank("涨幅榜前${s.gainers.size.ifZero(1)}", s.gainers, false)
        rank("跌幅榜前${s.losers.size.ifZero(1)}", s.losers, false)
        rank("成交额榜前${s.amount.size.ifZero(1)}", s.amount, true)
        d.append("【东财热股榜】")
        if (s.hot.isEmpty()) d.append("（未取到）")
        else d.append(s.hot.joinToString("、") { it.name })
        d.append('\n')
        d.append("\n【覆盖面】政策维 ").append(s.policyCount).append(" 条、金融维 ").append(s.financeCount)
            .append(" 条；已抓正文 ").append(s.bodiesFetched).append(" 篇。\n")
        if (s.missing.isNotEmpty()) d.append("\n【本次未取到】").append(s.missing.joinToString("、")).append('\n')
        d.append("\n请基于以上数据生成当日消息面综合分析（400–500 字，引用原句标 `（见N）`）。")
        return Prompt(SYSTEM, d.toString())
    }

    private fun Int.ifZero(fallback: Int): Int = if (this <= 0) fallback else this

    // ------------------------------------------------------------------ 生成

    /** 同一进程内同一时刻只跑一份生成：页面手动「重新生成」与后台静默更新共用这把锁。 */
    private val genLock = kotlinx.coroutines.sync.Mutex()

    suspend fun generate(
        repo: MarketRepository,
        kv: WatchlistKvStore? = null,
        atMs: Long = System.currentTimeMillis(),
        seedNews: List<NewsItem> = emptyList(),
        seedConcepts: List<Board> = emptyList(),
        seedHot: List<SearchHit> = emptyList(),
        route: LlmRoute? = AnalysisSettings.llmRoute(),
    ): Outcome = genLock.withLock {
        generateLocked(repo, kv, atMs, seedNews, seedConcepts, seedHot, route)
    }

    /**
     * 后台静默更新入口：只有 kv 里**没有新鲜简报**时才生成；已有新鲜的直接返回 null。
     * 与 [generate] 共用 [genLock]（后来者在锁内复查后拿到别人生成好的那份）。
     */
    suspend fun ensureFresh(
        repo: MarketRepository,
        kv: WatchlistKvStore? = null,
        atMs: Long = System.currentTimeMillis(),
        seedNews: List<NewsItem> = emptyList(),
        seedConcepts: List<Board> = emptyList(),
        seedHot: List<SearchHit> = emptyList(),
        route: LlmRoute? = AnalysisSettings.llmRoute(),
    ): Outcome? {
        if (cachedFresh(kv, atMs) != null) return null
        return genLock.withLock {
            if (cachedFresh(kv, atMs) != null) return@withLock null
            generateLocked(repo, kv, atMs, seedNews, seedConcepts, seedHot, route)
        }
    }

    private suspend fun generateLocked(
        repo: MarketRepository,
        kv: WatchlistKvStore?,
        atMs: Long,
        seedNews: List<NewsItem>,
        seedConcepts: List<Board>,
        seedHot: List<SearchHit>,
        route: LlmRoute?,
    ): Outcome {

        if (route == null) return Outcome(false, error = "大模型未启用（设置 → 大模型开关）")
        val snap = collect(repo, atMs, seedNews, seedConcepts, seedHot)
        val prompt = buildPrompt(snap)
        val prefer = stored(kv)?.modelKey?.ifBlank { null }
        val r = LlmPolisher.generate(
            prompt.system,
            prompt.user,
            route,
            preferModelKey = prefer,
            maxChars = GEN_MAX_CHARS,
            reasoningOff = true,
        )
        if (!r.ok) {
            // 失败/超时/全冷却 → **本地规则版**（热词 + 原句 + 大盘数字），不显示空；
            // 但它**不落 kv**：既不覆盖旧的成功简报（"失败态不许污染 90 分钟缓存"），
            // 也让 ensureFresh/定时器在 10 分钟内继续重试模型。ok=false 由界面标"模型未返回"。
            return Outcome(
                ok = false,
                text = localFallback(snap),
                error = r.error ?: "生成失败",
                model = "本地规则版",
                at = atMs,
                phase = snap.phase,
                fallback = true,
            )
        }
        val base = Stored(
            day = todayKey(atMs),
            phase = snap.phase,
            text = r.text,
            model = r.model,
            at = atMs,
            modelKey = r.modelKey,
            version = 2,
            words = snap.words,
            snippets = snap.snippets,
            market = snap.market,
            fallback = false,
            policyCount = snap.policyCount,
            financeCount = snap.financeCount,
        )
        save(kv, base)
        return Outcome(
            ok = true,
            text = base.text,
            model = base.model,
            at = atMs,
            phase = base.phase,
            modelKey = base.modelKey,
            stored = base,
        )
    }


    fun localFallback(s: Snapshot): String {
        val sb = StringBuilder(620)
        sb.append("（本地规则版）")
        val policy = s.words.filter { it.isPolicy }.take(4).joinToString("、") { it.text }
        val finance = s.words.filter { it.isFinance }.take(4).joinToString("、") { it.text }
        if (policy.isNotBlank() || finance.isNotBlank()) {
            sb.append("今日政策面关注：").append(policy.ifBlank { "无" })
                .append("；市场面关注：").append(finance.ifBlank { "无" }).append("。")
        } else sb.append("今日热词：").append(s.words.take(6).joinToString("、") { it.text }).append("。")
        val m = s.market
        if (m != null && m.rows.isNotEmpty()) {
            sb.append("大盘：")
            sb.append(m.rows.joinToString("；") { r ->
                val pp = ArrayList<String>(4)
                r.dayPct?.let { pp += "日 ${NewsBriefMarket.pct(it)}" }
                r.pct5?.let { pp += "5日 ${NewsBriefMarket.pct(it)}" }
                r.ytdPct?.let { pp += "年初至今 ${NewsBriefMarket.pct(it)}" }
                r.quarterPct?.let { pp += "本季 ${NewsBriefMarket.pct(it)}" }
                r.name + " " + if (pp.isEmpty()) "缺" else pp.joinToString(" ")
            })
            sb.append("（").append(m.basis).append("）。")
        }
        for (sn in s.snippets.take(3)) {
            sb.append("· ").append(sn.text.take(60))
                .append(if (sn.source.isBlank()) "" else "（${sn.source}）").append("。")
        }
        return LlmPolisher.trimAtSentence(sb.toString(), GEN_MAX_CHARS)
    }
}
