package com.ceres.data.axdata

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 交易所日历（深交所官方接口），移植自 AxData `adapters/exchange/request.py`。
 *
 * 为什么自己拉而不继续用 `Calendar` 跳周末：A 股一年有 7 个法定节假日（春节能连休 9 天），
 * 现在 `TdxRepository.previousTradingDate()` 只是"往前找非周末"，遇到长假就会把
 * "昨天"算成节前最后一个工作日，导致分时/日线取错日期。这是**真实的 bug**，不只是精度问题。
 *
 * 为什么用深交所的 `monthList`：它一家给出全年**沪深两市共用**的交易日（口径统一），
 * 且返回体很小（一个月 30 行），比上交所/北交所的接口稳定（那两个经常要签名或 HTML 反爬）。
 *
 * 缓存策略：按月缓存 12 小时。日历一年才变一次（节假日安排由国务院年末公布），
 * 12 小时足够吸收"下拉刷新十次"这种重复请求，又不会让节前临时调整迟迟不生效。
 */
object ExchangeCalendar {

    private const val MONTH_URL = "https://www.szse.cn/api/report/exchange/onepersistenthour/monthList?month="
    private const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L

    private val CN_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    /** month "2026-11" -> (日期 "2026-11-20" -> 是否开市)。只保留当月拉过的月份。 */
    private val months = HashMap<String, Map<String, Boolean>>()

    /** 单月拉取的尝试次数与退避（深交所 0.5 QPS → 一个令牌周期 2s，留 100ms 余量）。 */
    private const val MONTH_FETCH_ATTEMPTS = 3
    private const val MONTH_FETCH_BACKOFF_MS = 2_100L

    /**
     * 主动排队间隔：深交所这台源在 `SourceRegistry` 里是 **0.5 QPS**（一个令牌 2s）。
     *
     * 为什么必须在发请求**之前**自己等：`AxHttp.throttleOk` 的快速放弃阈值是 900ms ——
     * 桶里没令牌时它算出的 `wait` 是 1.4~2.1s，**大于 900ms 就直接不发**（返回 null）。
     * 于是每个月都白打一次：先被自己的限速挡掉，再睡 2.1s 重试成功。
     * 2026-11-28 实测（13 个月，冷缓存）：单月 2.66~2.71s、整段 33.8s、
     * 限速台账里 **47 次 rate 拒发**（平均每月 3.6 次）——探针首帧预算 40s 只剩 6s 余量，
     * 网络一慢就只贴上 4/6 个月，看起来像"日历接口坏了"。
     *
     * 现在改成自己按令牌周期排队：一次就够，不再白打。
     */
    private const val MONTH_SPACING_MS = 2_100L

    /** 上一次真正发出请求的时刻（全进程共享，跨月/跨调用都算）。 */
    private val lastRequestAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** 首帧预算：日历相关的东西最多占这么多，超过就先给降级结果。 */
    const val DEFAULT_BUDGET_MS = 700L

    const val SOURCE_EXCHANGE = "EXCHANGE"
    const val SOURCE_FALLBACK = "WEEKDAY_FALLBACK"

    /** 后台补月历的协程域：不随任何一次调用结束而取消（缓存填上是全局收益）。 */
    private val bgScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    /** 正在后台补的月份（去重）。 */
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 最近一次 [calendar] 的数据来源，供 `MarketClock.tradeDaySource()` / 诊断面板读取。 */
    @Volatile
    var lastSource: String = SOURCE_EXCHANGE
        private set
    private val fetchedAt = HashMap<String, Long>()


    @Volatile
    private var cacheFile: File? = null

    @Volatile
    private var diskLoaded = false

    /**
     * 取 [from]~[to]（yyyy-MM-dd）之间的日历，每行带前后最近开市日。
     *
     * 为什么要 prev/next：详情页"上一个交易日对比"、K 线补数据、涨跌停统计都只要"上一个开市日"，
     * 让调用方自己算就会各自写一遍跳节假日的逻辑（然后各自出错）。这里一次算好。
     */
    /**
     * 取 [from]~[to]（yyyy-MM-dd）之间的日历，每行带前后最近开市日。
     *
     * ## 为什么只拉"必需月份"，还带首帧预算
     *
     * 深交所接口被 `SourceSpec(SZSE)` 定成 **0.5 QPS**（一个月一发），原来为了"顺手算出区间边界的前后交易日"
     * 会多拉前后各一个月 → 一次 `calendar()` 要 3~4 发请求，实测 **8.7s**。首帧总预算才 2 秒出头，
     * 这等于把整页拖死。现在：
     * 1. **只拉区间覆盖到的月份**，绝不为补边界多拉；
     * 2. 缺的月份按 [budgetMs] 预算（默认 700ms）顺序拉，**拉不到就先给降级结果**并在
     *    [TradeDay.source] 上标 `WEEKDAY_FALLBACK`，同时后台继续补，补完缓存就有；
     * 3. 严格模式 `allowDegraded = false` 保留给"宁可不显示也不显示错的"调用方（探针、涨跌停统计）：
     *    缺月直接 `Result.Err` 且文案带缺哪几个月。
     *
     * ## prev/next 为什么要一次算好
     *
     * 详情页"上一个交易日对比"、K 线补数据、涨跌停统计都只要"上一个开市日"，
     * 让调用方各自写跳节假日的逻辑就会各自出错（2026-10-08 曾被算成 10-07）。
     */
    suspend fun calendar(
        from: String,
        to: String,
        budgetMs: Long = DEFAULT_BUDGET_MS,
        allowDegraded: Boolean = true,
    ): Result<List<TradeDay>> = withContext(Dispatchers.IO) {
        // 必须**先**把盘上的月历装进内存再算 missing：否则 expired/stale 的文件要等到
        // 首次 loadMonth 才被读进来，那时已经花掉了整段首帧预算（实测 705ms 白等一次网络超时）。
        ensureDiskLoaded()
        val need = monthsBetween(monthOf(from), monthOf(to))
        val deadline = System.currentTimeMillis() + budgetMs.coerceAtLeast(0)
        // 只串行拉缺的月份；缓存命中的月份零成本
        val missing = need.filter { months[it] == null }
        lastSource = SOURCE_EXCHANGE
        for (m in missing) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0L) break
            // 单月拉取内部自带 2.1s 退避重试，这里再套一层预算：**首帧绝不等满退避**
            withTimeoutOrNull(left) { loadMonth(m) }
        }
        val stillMissing = need.filter { months[it] == null }
        if (stillMissing.isNotEmpty()) {
            // 缺月：要么报错（严格），要么降级 + 后台补（默认）
            val msg = "缺少 ${stillMissing.joinToString()} 的月历（限速/网络失败，首帧预算 ${budgetMs}ms 内没贴上）"
            RuntimeLog.warn("CALENDAR", "交易所日历 $from~$to $msg")
            if (!allowDegraded) return@withContext Result.Err("交易所日历：$msg")
            lastSource = SOURCE_FALLBACK
            refreshInBackground(stillMissing)
            return@withContext Result.Ok(degradedRows(from, to))
        }
        val all = HashMap<String, Boolean>()
        for (m in need) months[m]?.let { all.putAll(it) }
        // 边界的前/后一个月是"顺带"的：缓存里有就用（不额外请求），没有就默认周末近似
        val openDays = all.filterValues { it }.keys.sorted()
        val out = ArrayList<TradeDay>()
        var d = from
        var guard = 0
        while (d <= to && guard < 400) {
            val open = all[d]
            if (open != null) {
                out.add(
                    TradeDay(
                        date = d,
                        open = open,
                        prevTradeDate = openDays.lastOrNull { it < d } ?: prevTradeDateQuiet(d) ?: "",
                        nextTradeDate = openDays.firstOrNull { it > d } ?: "",
                    ),
                )
            }
            d = shiftDay(d, 1)
            guard++
        }
        if (out.isEmpty()) Result.Err("交易所日历：区间内没有日历行") else Result.Ok(out)
    }

    /**
     * 降级行：只按"跳过周末"造，明确标 `WEEKDAY_FALLBACK`。
     *
     * 为什么不干脆返回空：调用方（自选页"今天是不是交易日"、K 线补数）在长假里拿空会更糟；
     * 而带上 source 之后，UI 和日志都能看出"这是猜的"，不会把猜的结果当权威。
     */
    private fun degradedRows(from: String, to: String): List<TradeDay> {
        val out = ArrayList<TradeDay>()
        var d = from
        var guard = 0
        var lastOpen = ""
        while (d <= to && guard < 400) {
            val open = !isWeekend(d)
            out.add(TradeDay(date = d, open = open, prevTradeDate = lastOpen, nextTradeDate = "", source = SOURCE_FALLBACK))
            if (open) lastOpen = d
            d = shiftDay(d, 1)
            guard++
        }
        return out
    }

    /**
     * 后台补缺月：首帧不等它，但它必须在**不需要调用方再触发**的情况下自己贴上。
     *
     * 用 `inFlight` 去重：多个页面同时命中降级路径时，不能对同一个月份发多次请求
     * （深交所 0.5 QPS，重复请求只会互相挤掉）。
     */
    private fun refreshInBackground(monthsNeeded: List<String>) {
        val todo = monthsNeeded.filter { inFlight.add(it) }
        if (todo.isEmpty()) return
        bgScope.launch {
            try {
                for (m in todo) loadMonth(m)
            } catch (e: Throwable) {
                RuntimeLog.warn("CALENDAR", "后台补月历失败 ${todo.joinToString()}：${e.message}")
            } finally {
                todo.forEach { inFlight.remove(it) }
            }
        }
    }

    /** 缓存里有的月份里找"上一个开市日"；找不到就给跳周末近似（不触发网络）。 */
    private fun prevTradeDateQuiet(date: String): String? {
        for (i in 1..20) {
            val d = shiftDay(date, -i)
            val open = months[monthOf(d)]?.get(d) ?: continue
            if (open) return d
        }
        return approximatePrev(date)
    }

    /** 某天是否开市；查不到返回 null（调用方应回退到"跳过周末"）。 */
    suspend fun isTradeDay(date: String): Boolean? = withContext(Dispatchers.IO) {
        loadMonth(monthOf(date))?.get(date)
    }

    /**
     * [date] 之前（不含当天）最近的交易日。
     *
     * 网络不通时**回退**到"跳过周末"的近似算法并留痕（返回值仍是可用日期），
     * 因为"取不到日历"让详情页整页失败，比偶尔把节假日当交易日更糟；但长假期间这个近似会错，
     * 所以日志里必须留下 fallback 标记。
     */
    suspend fun prevTradeDate(date: String): String? = withContext(Dispatchers.IO) {
        val month = loadMonth(monthOf(date))
        if (month == null) {
            NetGate.noteHttpError("calendar", IllegalStateException("月历拉取失败，回退到跳周末近似"))
            return@withContext approximatePrev(date)
        }
        for (i in 1..20) {
            val d = shiftDay(date, -i)
            val open = month[d] ?: loadMonth(monthOf(d))?.get(d)
            if (open == true) return@withContext d
        }
        null
    }

    private fun approximatePrev(date: String): String {
        var d = shiftDay(date, -1)
        while (isWeekend(d)) d = shiftDay(d, -1)
        return d
    }

    // ---------------------------------------------------------------- 拉取与缓存

    private suspend fun loadMonth(month: String): Map<String, Boolean>? {
        ensureDiskLoaded()
        val now = System.currentTimeMillis()
        val at = fetchedAt[month]
        if (at != null && now - at < CACHE_TTL_MS) {
            months[month]?.let { return it }
        }
        val resp = fetchMonthWithRetry(month)
        if (resp == null || resp.code != 200) {
            NetGate.noteHttpError("szse:$month", IllegalStateException("HTTP ${resp?.code ?: -1}"))
            // 回退到上一次成功的结果（哪怕过期），总比没有强
            return months[month]
        }
        val json = Json.tryParse(resp.body) ?: return months[month]
        // 返回可能是裸数组，也可能包在 data/result/rows 里；两种都兼容
        val rows = json.asArray().ifEmpty {
            (json.child("data") ?: json.child("result") ?: json.child("rows"))?.asArray() ?: emptyList()
        }
        if (rows.isEmpty()) return months[month]
        val map = LinkedHashMap<String, Boolean>(40)
        for (r in rows) {
            val date = r.strOrNull("jyrq") ?: continue
            // jybz == "1" 才是开市；"0" 是周末与节假日
            val open = r.strOrNull("jybz") == "1"
            map[date] = open
        }
        if (map.isEmpty()) return months[month]
        months[month] = map
        fetchedAt[month] = now
        // 每拉到一个新月份就落一次盘：进程随时可能被杀，等全部拉完再存等于白拉
        saveDisk()
        return map
    }

    /**
     * 拉一个月，**带节流重试**。
     *
     * 为什么必须重试：`AxHttp` 会经过 `gate/SourceRegistry` 的全局限速（深交所 **0.5 QPS**），
     * 而 `calendar()` 一次要拉「区间前后各一个月 + 中间每个月」。第一次请求用掉令牌后，
     * 紧接着的第二个月会因为"要等 2s > 250ms 快速失败阈值"直接返回 null ——
     * 实测后果：`calendar("2026-09-28","2026-10-12")` 只拿回 9 月 3 天，
     * 10 月的开市日全丢，而调用方看不出是"被限速"还是"真的没有交易日"。
     *
     * 所以这里自己排队：拿不到就按限速间隔等（0.5 QPS → 2.1s），最多 3 次。
     * 这是**唯一允许在本类里阻塞等待**的地方，因为月历一天只拉一次、拉完缓存 12h。
     */
    private suspend fun fetchMonthWithRetry(month: String): AxHttp.Response? {
        repeat(MONTH_FETCH_ATTEMPTS) { attempt ->
            // 先按令牌周期排队，再发：省掉"被自己限速挡掉"的那一次空请求。
            pace()
            val resp = AxHttp.get(
                MONTH_URL + month,
                referer = "https://www.szse.cn/aboutus/calendar/index.html",
                ua = "Mozilla/5.0 AxData/0.1",
                timeoutMs = 4_000,
                extraHeaders = mapOf("Accept" to "application/json"),
            )
            if (resp != null && resp.code == 200) return resp
            if (attempt < MONTH_FETCH_ATTEMPTS - 1) {
                // 被全局限速挡掉时返回值是 null（不是异常），等一个令牌周期再试
                delay(MONTH_FETCH_BACKOFF_MS)
            }
        }
        return null
    }

    /**
     * 等到"距上次请求已过一个令牌周期"再返回。取消安全（[delay] 可被 `withTimeoutOrNull` 打断）。
     *
     * 只做**时间**排队，不碰令牌桶：桶是 `SourceScheduler` 的，别的调用方也可能在用这台源。
     * 极端情况下（别人刚拿走了令牌）这一次仍会被 `throttleOk` 放弃，那就由外层重试兜住 —— 但那时
     * `lastRequestAt` 已经被别人刷新过，下一轮同样不会白打。
     */
    private suspend fun pace(spacingMs: Long = MONTH_SPACING_MS) {
        while (true) {
            val last = lastRequestAt.get()
            val now = System.currentTimeMillis()
            val wait = last + spacingMs - now
            if (wait <= 0L) {
                if (lastRequestAt.compareAndSet(last, now)) return
                continue
            }
            delay(wait)
        }
    }

    /**
     * 只读内存缓存判断某天是否开市；没拉过该月返回 null。
     *
     * 为什么需要非挂起版本：`EastmoneyRepository.tradingDate()` 是同步函数（给涨停池算"今天"），
     * 不能在里面 await 网络。它现在优先查这里，查不到才退回自己那张手写节假日表。
     * 这样"日历已预热"时用的是交易所权威数据，"没预热"时也不至于退化成纯跳周末。
     */
    fun cachedIsTradeDay(date: String): Boolean? {
        ensureDiskLoaded()
        return months[monthOf(date)]?.get(date)
    }

    /** 同上，往前最近开市日；缓存里没有就返回 null。 */
    fun cachedPrevTradeDate(date: String): String? {
        ensureDiskLoaded()
        val month = months[monthOf(date)] ?: return null
        for (i in 1..20) {
            val d = shiftDay(date, -i)
            val open = month[d] ?: months[monthOf(d)]?.get(d) ?: return null
            if (open) return d
        }
        return null
    }

    /**
     * 指定月历落盘位置（null = 不落盘）。探针用它指到临时目录，避免污染真缓存。
     */
    fun attachCacheDir(dir: File?) {
        synchronized(lock) {
            cacheFile = dir?.let { File(it, "exchange-calendar.txt") }
            diskLoaded = false
            months.clear()
            fetchedAt.clear()
        }
    }

    private val lock = Any()


    private fun ensureDiskLoaded() {
        if (diskLoaded) return
        var staleMonths: List<String> = emptyList()
        synchronized(lock) {
            if (diskLoaded) return
            diskLoaded = true
            val f = cacheFile ?: defaultFile()?.also { cacheFile = it } ?: return
            if (!f.isFile) return
            try {
                val lines = f.readLines()
                val savedAt = lines.firstOrNull()?.removePrefix("#savedAt=")?.toLongOrNull() ?: 0L
                for (line in lines.drop(1)) {
                    val i = line.indexOf('=')
                    // 日期是 yyyy-MM-dd（10 个字符），'=' 在下标 10。
                    // 这里曾经写成 12 —— 结果盘上明明有数据却一行都读不进来，冷启永远降级。
                    if (i != 10) continue
                    val date = line.substring(0, i)
                    val open = line.substring(i + 1).trim() == "1"
                    val m = monthOf(date)
                    @Suppress("UNCHECKED_CAST")
                    val mm = months[m] as? HashMap<String, Boolean> ?: HashMap<String, Boolean>().also {
                        months[m] = it
                    }
                    mm[date] = open
                }
                val fresh = System.currentTimeMillis() - savedAt <= CACHE_TTL_MS
                if (fresh) {
                    // 新鲜：直接当有效缓存用，一个请求都不发
                    fetchedAt.putAll(months.keys.associateWith { savedAt })
                } else {
                    // 过期：数据照用，但标成"需要后台刷新"——不写 fetchedAt，refreshInBackground 会重拉
                    staleMonths = months.keys.toList()
                    RuntimeLog.warn("CALENDAR", "月历缓存已过期（savedAt=${savedAt}），先用旧表出结果并在后台刷新")
                }
            } catch (e: Throwable) {
                // 缓存文件坏了不该让"看日历"这件事失败：清掉痕迹、下次重新拉
                RuntimeLog.warn("CALENDAR", "月历缓存读取失败，已忽略：${e.message}")
            }
        }
        if (staleMonths.isNotEmpty()) refreshInBackground(staleMonths)
    }

    private fun defaultFile(): File? = try {
        com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir()
            ?.let { File(it, "exchange-calendar.txt") }
    } catch (e: Throwable) {
        null
    }

    /** 落盘：只存"日期→是否开市"，体积上限约 12 个月 × 31 行 ≈ 4KB。 */
    private fun saveDisk() {
        val f = cacheFile ?: return
        try {
            val sb = StringBuilder()
            sb.append("#savedAt=").append(System.currentTimeMillis()).append('\n')
            for ((_, m) in months) for ((d, open) in m) sb.append(d).append('=').append(if (open) '1' else '0').append('\n')
            f.parentFile?.mkdirs()
            val tmp = File(f.absolutePath + ".tmp")
            tmp.writeText(sb.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(sb.toString())
                tmp.delete()
            }
        } catch (e: Throwable) {
            RuntimeLog.warn("CALENDAR", "月历缓存落盘失败：${e.message}")
        }
    }

    fun clearCache() {
        synchronized(lock) {
            months.clear()
            fetchedAt.clear()
            cacheFile?.delete()
        }
    }

    // ---------------------------------------------------------------- 日期小工具

    private fun JsonValue.strOrNull(key: String): String? =
        get(key)?.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun sdf(pattern: String) = SimpleDateFormat(pattern, Locale.CHINA).apply { timeZone = CN_TZ }

    private fun monthOf(date: String): String = date.take(7)

    private fun parse(date: String): Calendar =
        Calendar.getInstance(CN_TZ).apply { time = sdf("yyyy-MM-dd").parse(date) ?: java.util.Date() }

    private fun shiftDay(date: String, days: Int): String {
        val c = parse(date)
        c.add(Calendar.DAY_OF_MONTH, days)
        return sdf("yyyy-MM-dd").format(c.time)
    }

    private fun shiftMonth(month: String, delta: Int): String {
        val c = Calendar.getInstance(CN_TZ)
        c.time = sdf("yyyy-MM").parse(month) ?: java.util.Date()
        c.add(Calendar.MONTH, delta)
        return sdf("yyyy-MM").format(c.time)
    }

    private fun monthsBetween(from: String, to: String): List<String> {
        val out = ArrayList<String>()
        var m = from
        var guard = 0
        while (m <= to && guard < 120) {
            out.add(m)
            m = shiftMonth(m, 1)
            guard++
        }
        return if (out.isEmpty()) listOf(from) else out
    }

    private fun isWeekend(date: String): Boolean {
        val dow = parse(date).get(Calendar.DAY_OF_WEEK)
        return dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
    }
}
