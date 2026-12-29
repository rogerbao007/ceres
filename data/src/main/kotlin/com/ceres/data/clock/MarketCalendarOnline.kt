package com.ceres.data.clock

import com.ceres.data.axdata.AxHttp
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.EastmoneyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.TimeZone


object MarketCalendarOnline {

    const val TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

    const val HK_URL: String =
        "https://www.hkex.com.hk/Services/Trading/Derivatives/Overview/Trading-Calendar-and-Holiday-Schedule?sc_lang=en"
    const val US_URL: String = "https://www.nyse.com/markets/hours-calendars"

    /** 一个市场从官方页解析出的日历（日期一律 `yyyyMMdd`）。 */
    data class CalendarData(
        val market: MarketClock.ClockMarket,
        /** 整日休市日。 */
        val holidays: Set<String>,
        /** 半日市：日期 → 早收分钟（HK 12:00=720，US 13:00=780）。 */
        val shortDays: Map<String, Int>,
        /** 这份数据覆盖的年份（页面实际列出的年份）。 */
        val years: Set<String>,
        val fetchedAt: Long,
        val source: String,
    ) {
        fun coversYear(year: String): Boolean = year in years
        fun isHoliday(ymd8: String): Boolean = ymd8 in holidays
        fun shortCloseMinute(ymd8: String): Int? = shortDays[ymd8]
    }

    /** 一次抓取的结果（探针要报条数/耗时/来源，所以把 code/ms/error 也带出来）。 */
    data class FetchResult(
        val html: String?,
        val code: Int?,
        val ms: Long,
        val error: String? = null,
    )

    private val lock = Any()
    private val store = HashMap<MarketClock.ClockMarket, CalendarData>()
    private var cacheDir: File? = null
    private var diskLoaded = false

    private val MARKETS = listOf(MarketClock.ClockMarket.HK, MarketClock.ClockMarket.US)

    private val MONTHS = mapOf(
        "January" to 1, "February" to 2, "March" to 3, "April" to 4,
        "May" to 5, "June" to 6, "July" to 7, "August" to 8,
        "September" to 9, "October" to 10, "November" to 11, "December" to 12,
    )

    // ---------------------------------------------------------------- 读取（同步，只查内存）

    /**
     * 指定缓存目录（null = 用默认目录）。探针指到临时目录，避免污染真缓存。
     * 会清空内存并从新目录重读盘。
     */
    fun attachCacheDir(dir: File?) {
        synchronized(lock) {
            cacheDir = dir
            diskLoaded = false
            store.clear()
        }
    }

    /** 探针用：清内存，不删盘（下次 lookup 会重新读盘）。 */
    fun clearMemory() {
        synchronized(lock) {
            store.clear()
            diskLoaded = false
        }
    }

    /** 探针用：直接装一份数据（不走网络/解析）。 */
    fun install(market: MarketClock.ClockMarket, data: CalendarData?) {
        synchronized(lock) {
            if (data == null) store.remove(market) else store[market] = data
        }
    }

    fun data(market: MarketClock.ClockMarket): CalendarData? {
        ensureDiskLoaded()
        return synchronized(lock) { store[market] }
    }

    /** 在线数据是否覆盖这一年。 */
    fun coversYear(market: MarketClock.ClockMarket, year: String): Boolean =
        data(market)?.coversYear(year) == true

    /**
     * 某天是否在线数据里的休市日；**年份未被在线数据覆盖时返回 null**（调用方退回内置表）。
     */
    fun isHoliday(market: MarketClock.ClockMarket, ymd8: String): Boolean? {
        val d = data(market) ?: return null
        if (!d.coversYear(ymd8.take(4))) return null
        return d.isHoliday(ymd8)
    }

    /** 某天的半日市早收分钟；没有则 null。 */
    fun shortCloseMinute(market: MarketClock.ClockMarket, ymd8: String): Int? =
        data(market)?.shortCloseMinute(ymd8)

    /** 在线半日市表（只读，诊断/探针用）。 */
    fun shortDays(market: MarketClock.ClockMarket): Map<String, Int> =
        data(market)?.shortDays ?: emptyMap()

    // ---------------------------------------------------------------- 解析 + 校验（纯函数，fixture 可测）

    /** 解析并校验；不合法返回 null（调用方保留旧数据）。 */
    fun parse(
        market: MarketClock.ClockMarket,
        html: String,
        nowMs: Long = System.currentTimeMillis(),
    ): CalendarData? = when (market) {
        MarketClock.ClockMarket.HK -> parseHk(html, nowMs)
        MarketClock.ClockMarket.US -> parseUs(html, nowMs)
        else -> null
    }

    /**
     * 接受一份 HTML：解析校验通过才替换内存 + 落盘；失败返回 false 且**不动**旧数据/旧文件。
     */
    fun ingest(
        market: MarketClock.ClockMarket,
        html: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val d = parse(market, html, nowMs)
        if (d == null) {
            RuntimeLog.warn("CALENDAR", "在线日历解析/校验未通过，保留旧数据（market=$market）")
            return false
        }
        synchronized(lock) {
            store[market] = d
            saveDiskLocked(market, d)
        }
        return true
    }

    private fun parseHk(html: String, nowMs: Long): CalendarData? {
        val mkt = MarketClock.ClockMarket.HK
        // 必须含 Holiday 标记（页面改版/拿到错误页时不能把空表当"全交易日"）
        if (!html.contains("Holiday (no trading)")) return null
        val rows = HK_ROW.findAll(html).mapNotNull { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val mo = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val y = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            if (d !in 1..31 || mo !in 1..12 || y !in 2020..2100) null
            else "%04d%02d%02d".format(y, mo, d)
        }.toList()
        if (rows.size < 10) return null
        // 日期严格递增（页面按时间排；解析错位/重复行会在这里暴露）
        if (rows.zipWithNext().any { (a, b) -> a >= b }) return null
        val byYear = rows.groupBy { it.take(4) }
        if (byYear.any { (_, v) -> v.size !in 10..20 }) return null
        val years = byYear.keys
        if (years.maxOf { it.toInt() } < yearNow(mkt, nowMs)) return null
        // 半日市：只认 "no afternoon and after-hours trading session" 那一段
        val note = HK_HALF_NOTE.find(html)?.groupValues?.get(1) ?: return null
        val short = LinkedHashMap<String, Int>()
        for (m in HK_HALF_DATE.findAll(note)) {
            val day = m.groupValues[1].toIntOrNull() ?: return null
            val mon = MONTHS[m.groupValues[2]] ?: return null
            val y = m.groupValues[3].toIntOrNull() ?: return null
            if (day !in 1..31) return null
            val ymd8 = "%04d%02d%02d".format(y, mon, day)
            if (ymd8.take(4) !in years) return null
            if (ymd8 in rows) return null
            if (!isWeekday(ymd8, mkt)) return null
            short[ymd8] = 12 * 60
        }
        if (short.size > 10) return null
        return CalendarData(mkt, rows.toSet(), short, years, nowMs, HK_URL)
    }

    private fun parseUs(html: String, nowMs: Long): CalendarData? {
        val mkt = MarketClock.ClockMarket.US
        if (!html.contains("Holiday")) return null
        // 找到 thead 首格是 Holiday、且带年份列的表格（页面里还有别的 table）
        var table: String? = null
        var heads: List<String> = emptyList()
        for (t in TABLE.findAll(html).map { it.groupValues[1] }) {
            val h = THEAD.find(t)?.groupValues?.get(1) ?: continue
            val hs = TH.findAll(h).map { stripTags(it.groupValues[1]) }.toList()
            if (hs.isNotEmpty() && hs.first().startsWith("Holiday") && hs.any { YEAR.matches(it) }) {
                table = t
                heads = hs
                break
            }
        }
        val tab = table ?: return null
        val years = heads.filter { YEAR.matches(it) }
        if (years.isEmpty() || years.size > 5) return null
        if (years.maxOf { it.toInt() } < yearNow(mkt, nowMs)) return null
        val body = TBODY.find(tab)?.groupValues?.get(1) ?: return null
        val trs = TR.findAll(body).map { it.groupValues[1] }.toList()
        if (trs.size !in 5..20) return null
        val holidays = HashSet<String>()
        val perYear = years.associateWith { ArrayList<String>() }
        for (tr in trs) {
            val tds = TD.findAll(tr).map { it.groupValues[1] }.toList()
            // 每行必须正好一年一格（少了/多了说明表格结构变了，不能猜）
            if (tds.size != years.size) return null
            for ((i, cell) in tds.withIndex()) {
                val text = stripTags(cell)
                if (text.startsWith("--")) continue
                val m = US_DATE.find(text) ?: return null
                val weekday = m.groupValues[1]
                val mon = MONTHS[m.groupValues[2]] ?: return null
                var day = m.groupValues[3].toIntOrNull() ?: return null
                if (day !in 1..31) return null
                val y = years[i]
                val yInt = y.toInt()
                // NYSE 官方页 2026-12-29 实测有个笔误：2028/2029 独立日写成 "July 5"，
                // 但星期名分别是 Tuesday / Wednesday（= 7 月 4 日的星期）。星期名优先：
                // 日期与星期名不符时，只允许在 ±1 天内找与星期名一致的那一天（找不到就拒绝整页）。
                if (weekday.isNotEmpty() && !weekdayMatches(yInt, mon, day, weekday, mkt)) {
                    day = when {
                        day > 1 && weekdayMatches(yInt, mon, day - 1, weekday, mkt) -> day - 1
                        weekdayMatches(yInt, mon, day + 1, weekday, mkt) -> day + 1
                        else -> return null
                    }
                }
                val ymd8 = "%s%02d%02d".format(y, mon, day)
                val list = perYear[y]!!
                if (ymd8 in list) return null
                list.add(ymd8)
                holidays.add(ymd8)
            }
        }
        for ((y, list) in perYear) {
            if (list.size !in 5..15) return null
            // 同一列内日期递增（表按时间排）
            if (list.zipWithNext().any { (a, b) -> a >= b }) return null
            if (list.any { it.take(4) != y }) return null
        }
        // 早收：正文 "close early at 1:00 p.m." 的句子（只取到下一个 NYSE/晚市句之前）
        val short = LinkedHashMap<String, Int>()
        for (m in US_EARLY.findAll(html)) {
            val start = m.range.last + 1
            var end = minOf(html.length, start + 500)
            for (stop in listOf(" late trading", " NYSE ", " Each market")) {
                val i = html.indexOf(stop, start)
                if (i in start until end) end = i
            }
            val win = stripTags(html.substring(start, end))
            for (dm in US_EARLY_DATE.findAll(win)) {
                val mon = MONTHS[dm.groupValues[1]] ?: return null
                val day = dm.groupValues[2].toIntOrNull() ?: return null
                val y = dm.groupValues[3]
                if (day !in 1..31 || y !in years) return null
                val ymd8 = "%s%02d%02d".format(y, mon, day)
                if (ymd8 in holidays || !isWeekday(ymd8, mkt)) return null
                short[ymd8] = 13 * 60
            }
        }
        if (short.size > 10) return null
        return CalendarData(mkt, holidays, short, years.toSet(), nowMs, US_URL)
    }

    private fun stripTags(s: String): String = s
        .replace(TAG, " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&#x27;", "'")
        .replace(WS, " ")
        .trim()

    private fun yearNow(market: MarketClock.ClockMarket, nowMs: Long): Int {
        val cal = Calendar.getInstance(TimeZone.getTimeZone(market.zoneId))
        cal.timeInMillis = nowMs
        return cal.get(Calendar.YEAR)
    }

    private fun isWeekday(ymd8: String, market: MarketClock.ClockMarket): Boolean {
        val cal = Calendar.getInstance(TimeZone.getTimeZone(market.zoneId)).apply { clear() }
        cal.set(ymd8.substring(0, 4).toInt(), ymd8.substring(4, 6).toInt() - 1, ymd8.substring(6, 8).toInt())
        val d = cal.get(Calendar.DAY_OF_WEEK)
        return d != Calendar.SATURDAY && d != Calendar.SUNDAY
    }

    private val WEEKDAY_NAMES = arrayOf(
        "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday",
    )

    private fun weekdayMatches(y: Int, mon: Int, day: Int, want: String, market: MarketClock.ClockMarket): Boolean {
        if (day !in 1..31 || mon !in 1..12) return false
        val cal = Calendar.getInstance(TimeZone.getTimeZone(market.zoneId)).apply { clear() }
        cal.set(y, mon - 1, day)
        // 防止 2 月 30 日之类被 Calendar 滚动到下个月还"匹配"上
        if (cal.get(Calendar.YEAR) != y || cal.get(Calendar.MONTH) != mon - 1 || cal.get(Calendar.DAY_OF_MONTH) != day) return false
        return WEEKDAY_NAMES[cal.get(Calendar.DAY_OF_WEEK) - 1] == want
    }

    // ---------------------------------------------------------------- 抓取 + 后台 warmUp

    /** 抓官方页原文（失败返回 html=null + error；不抛异常）。阻塞 IO，调用方在 IO 线程。 */
    suspend fun fetch(
        market: MarketClock.ClockMarket,
        timeoutMs: Int = 15_000,
    ): FetchResult = withContext(Dispatchers.IO) {
        val url = when (market) {
            MarketClock.ClockMarket.HK -> HK_URL
            MarketClock.ClockMarket.US -> US_URL
            else -> return@withContext FetchResult(null, null, 0L, "unsupported market $market")
        }
        val t0 = System.nanoTime()
        try {
            val resp = AxHttp.get(url, timeoutMs = timeoutMs)
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (resp == null) FetchResult(null, null, ms, "no response")
            else if (resp.code !in 200..299) FetchResult(null, resp.code, ms, "http ${resp.code}")
            else FetchResult(resp.body, resp.code, ms, null)
        } catch (t: Throwable) {
            FetchResult(null, null, (System.nanoTime() - t0) / 1_000_000, t.javaClass.simpleName)
        }
    }

    /**
     * 刷新一个市场：抓 → 解析校验 → 替换内存 + 落盘。失败保留旧数据，返回 false。
     */
    suspend fun refreshOne(
        market: MarketClock.ClockMarket,
        nowMs: Long = System.currentTimeMillis(),
        timeoutMs: Int = 15_000,
    ): Boolean {
        val r = fetch(market, timeoutMs)
        if (r.html == null) {
            RuntimeLog.warn("CALENDAR", "在线日历抓取失败（market=$market code=${r.code} ${r.error} ${r.ms}ms），保留旧数据")
            return false
        }
        val ok = ingest(market, r.html, nowMs)
        if (ok) {
            val d = data(market)
            RuntimeLog.warn(
                "CALENDAR",
                "在线日历已更新 market=$market years=${d?.years?.sorted()} holidays=${d?.holidays?.size} shortDays=${d?.shortDays?.size} ${r.ms}ms",
            )
        }
        return ok
    }

    /**
     * 后台预热：对 HK/US 逐个检查，TTL 内（且非 force）跳过，否则抓一次。
     * 返回本次成功更新的市场数；失败静默降级（内置表/旧缓存继续生效）。
     */
    suspend fun warmUp(
        force: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        timeoutMs: Int = 15_000,
    ): Int {
        var updated = 0
        for (m in MARKETS) {
            val cur = data(m)
            if (!force && cur != null && nowMs - cur.fetchedAt < TTL_MS) continue
            if (refreshOne(m, nowMs, timeoutMs)) updated++
        }
        return updated
    }

    // ---------------------------------------------------------------- 落盘

    private fun fileFor(market: MarketClock.ClockMarket): File? {
        val dir = cacheDir ?: EastmoneyRepository.defaultCacheDir() ?: return null
        return File(dir, "market-calendar-${market.name.lowercase()}.txt")
    }

    private fun ensureDiskLoaded() {
        if (diskLoaded) return
        synchronized(lock) {
            if (diskLoaded) return
            diskLoaded = true
            for (m in MARKETS) {
                val f = fileFor(m) ?: continue
                if (!f.isFile) continue
                try {
                    readDisk(m, f)?.let { store[m] = it }
                } catch (e: Throwable) {
                    RuntimeLog.warn("CALENDAR", "在线日历缓存读取失败（$m）：${e.message}")
                }
            }
        }
    }

    private fun readDisk(market: MarketClock.ClockMarket, f: File): CalendarData? {
        var fetchedAt = 0L
        var source = ""
        val years = HashSet<String>()
        val holidays = HashSet<String>()
        val short = LinkedHashMap<String, Int>()
        for (line in f.readLines()) {
            when {
                line.startsWith("#fetchedAt=") -> fetchedAt = line.removePrefix("#fetchedAt=").trim().toLongOrNull() ?: 0L
                line.startsWith("#source=") -> source = line.removePrefix("#source=").trim()
                line.startsWith("#years=") -> line.removePrefix("#years=").split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { years.add(it) }
                line.startsWith("H=") -> line.removePrefix("H=").trim().takeIf { it.length == 8 }?.let { holidays.add(it) }
                line.startsWith("S=") -> {
                    val body = line.removePrefix("S=").trim()
                    val p = body.split('=')
                    if (p.size == 2 && p[0].length == 8) {
                        p[1].toIntOrNull()?.let { short[p[0]] = it }
                    }
                }
            }
        }
        if (fetchedAt <= 0L || years.isEmpty() || holidays.isEmpty()) return null
        if (holidays.any { it.take(4) !in years }) return null
        if (short.keys.any { it.take(4) !in years || it in holidays }) return null
        return CalendarData(market, holidays, short, years, fetchedAt, source.ifEmpty { if (market == MarketClock.ClockMarket.HK) HK_URL else US_URL })
    }

    private fun saveDiskLocked(market: MarketClock.ClockMarket, d: CalendarData) {
        val f = fileFor(market) ?: return
        try {
            f.parentFile?.mkdirs()
            val sb = StringBuilder()
            sb.append("#market=").append(market.name).append('\n')
            sb.append("#fetchedAt=").append(d.fetchedAt).append('\n')
            sb.append("#source=").append(d.source).append('\n')
            sb.append("#years=").append(d.years.sorted().joinToString(",")).append('\n')
            for (h in d.holidays.sorted()) sb.append("H=").append(h).append('\n')
            for ((k, v) in d.shortDays.toSortedMap()) sb.append("S=").append(k).append('=').append(v).append('\n')
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(sb.toString())
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) RuntimeLog.warn("CALENDAR", "在线日历落盘重命名失败：${f.name}")
            }
        } catch (e: Throwable) {
            RuntimeLog.warn("CALENDAR", "在线日历落盘失败（$market）：${e.message}")
        }
    }

    // ---------------------------------------------------------------- 正则（按 2026-12-29 实测页面）

    private val HK_ROW = Regex("""<td[^>]*class="[^"]*xl76[^"]*"[^>]*>\s*(?:<span>)?\s*(\d{1,2})/(\d{1,2})/(\d{4})\s*\([^)]*\)""")
    private val HK_HALF_NOTE = Regex(
        """On the following trading day, there will be no afternoon and after-hours trading session for(.*?)</p>""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val HK_HALF_DATE = Regex(
        """(\d{1,2})\s+(January|February|March|April|May|June|July|August|September|October|November|December)\s+(\d{4})\s*\([^)]+\)""",
    )

    private val TABLE = Regex("""<table[^>]*>(.*?)</table>""", RegexOption.DOT_MATCHES_ALL)
    private val THEAD = Regex("""<thead>(.*?)</thead>""", RegexOption.DOT_MATCHES_ALL)
    private val TBODY = Regex("""<tbody>(.*?)</tbody>""", RegexOption.DOT_MATCHES_ALL)
    private val TH = Regex("""<th[^>]*>(.*?)</th>""", RegexOption.DOT_MATCHES_ALL)
    private val TR = Regex("""<tr[^>]*>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
    private val TD = Regex("""<td[^>]*>(.*?)</td>""", RegexOption.DOT_MATCHES_ALL)
    private val YEAR = Regex("""20\d\d""")
    private val TAG = Regex("""<[^>]*>""")
    private val WS = Regex("""\s+""")
    private val US_DATE = Regex(
        """(?:(Sunday|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday),\s*)?(January|February|March|April|May|June|July|August|September|October|November|December)\s+(\d{1,2})""",
    )
    private val US_EARLY = Regex("""close early at 1:00 p\.m\.""")
    private val US_EARLY_DATE = Regex(
        """(?:[A-Z][a-z]+day,\s*)?(January|February|March|April|May|June|July|August|September|October|November|December)\s+(\d{1,2}),\s*(\d{4})""",
    )
}
