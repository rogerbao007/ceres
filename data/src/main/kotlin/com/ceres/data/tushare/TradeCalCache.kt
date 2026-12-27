package com.ceres.data.tushare

import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * tushare `trade_cal` 的**内存日历缓存**，给 [com.ceres.data.clock.MarketClock] 当第 3 档来源用。
 *
 * 为什么要单独一层：
 * - `MarketClock.isTradeDay()` 是**同步**的（UI 线程在问"现在开不开盘"），不能在里面等网络；
 * - 所以这里做成"先查缓存，缺了就由 `warmUp`/`isTradeDayVerified` 去拉"，[isTradeDay] 只读内存。
 *
 * 分工（刻意不重叠）：
 * - `ExchangeCalendar`（深交所官方月历）是**A 股权威源**，任何时候优先；
 * - 内置 `HOLIDAYS` 表只覆盖已公告年份（2026）；
 * - 这里排在两者之后，作用是**给表外年份（2027+）一个真实答案**，而不是把"非周末即交易日"当成事实。
 *
 * token 从哪来：data 层不依赖 ui，所以用 [bind] 注入一个读取函数
 * （`App` 启动时 `TradeCalCache.bind { DisplayPrefs.tushareToken }`）。
 * 没注入 / token 为空时，[isTradeDay] 恒返回 null（等于这档不存在），不影响任何现有行为。
 *
 * 失败处理：一次失败就冷却 10 分钟（tushare 会惩罚重试），冷却期内的请求直接返回 null。
 */
object TradeCalCache {

    /** 内存 TTL：日历一年只变一次，但跨年那天必须能自己刷新，所以按"日期"失效而不是固定毫秒。 */
    private const val FAIL_COOLDOWN_MS = 10 * 60_000L

    private val lock = Any()
    private var tokenReader: (() -> String)? = null

    /** year -> 开市日集合（`yyyyMMdd`）。 */
    private val openDays = HashMap<Int, Set<String>>()

    /** year -> 该年日历是否"已经拉过且失败"。 */
    private val lastFail = HashMap<Int, Long>()

    private val ZONE: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    // R9-TZ：这里漏了 timeZone（设备时区）→ 北京 00:00–08:00 时"today"会取成前一天，
    // 交易日日历按错日期查，结论自然错。钉死市场时区。
    private val YMD = ThreadLocal.withInitial { SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = ZONE } }

    /** 注入 token 读取函数（ui 启动时调用一次）。 */
    fun bind(reader: (() -> String)?) {
        synchronized(lock) { tokenReader = reader }
    }

    /**
     * 当前 token（给同包内的 tushare 补字段/校核用）。
     *
     * 为什么放在这里而不是新开一个绑定：token 只该有**一个**注入点。
     * 多处 bind 会让"设置里改了 token，日历更新了但 PE 没更新"这类问题极难查。
     */
    fun token(): String? = runCatching { tokenReader?.invoke() }.getOrNull()

    /** 当前是否有可用 token（没有就说明这一档不生效，探针/文档都能据此判断）。 */
    fun hasToken(): Boolean = runCatching { tokenReader?.invoke()?.trim()?.isNotEmpty() == true }.getOrDefault(false)

    /** 清缓存（token 换了以后必须调，否则旧账号的日历会继续用）。 */
    fun clear() = synchronized(lock) {
        openDays.clear()
        lastFail.clear()
    }

    /**
     * 同步查询：**只读内存**。
     *
     * @param ymd8 `yyyyMMdd`
     * @return true/false 表示已知；null 表示"这一档没数据"（无 token、没拉过、刚失败过）
     */
    fun isTradeDay(ymd8: String): Boolean? {
        if (ymd8.length != 8) return null
        val year = ymd8.take(4).toIntOrNull() ?: return null
        synchronized(lock) {
            val set = openDays[year] ?: return null
            return set.contains(ymd8)
        }
    }

    /** 这一年的日历是否已在内存里（探针用来区分"没有这天"和"整年都没拉"）。 */
    fun hasYear(year: Int): Boolean = synchronized(lock) { openDays.containsKey(year) }

    /**
     * 确保某一年的日历在内存里。返回 true 表示"现在可以查了"。
     *
     * 已经加载过 → 直接 true（不重复请求）；失败冷却中 → false（不请求）。
     */
    suspend fun ensureYear(year: Int): Boolean = withContext(Dispatchers.IO) {
        val token = runCatching { tokenReader?.invoke()?.trim() }.getOrNull().orEmpty()
        if (token.isEmpty()) return@withContext false
        synchronized(lock) {
            if (openDays.containsKey(year)) return@withContext true
            val failedAt = lastFail[year]
            if (failedAt != null && System.currentTimeMillis() - failedAt < FAIL_COOLDOWN_MS) {
                return@withContext false
            }
        }
        val from = "%04d0101".format(year)
        val to = "%04d1231".format(year)
        when (val r = TushareClient.tradeCal(token, from, to)) {
            is Result.Ok -> {
                val set = TushareClient.openDates(r.value).toHashSet()
                // 一年至少几十个交易日；少于 20 个基本是服务端给了半截数据，宁可信其无
                if (set.size < 20) {
                    if (RuntimeLog.enabled) {
                        RuntimeLog.warn("tradecal", "$year 年只有 ${set.size} 个开市日，拒绝采信")
                    }
                    synchronized(lock) { lastFail[year] = System.currentTimeMillis() }
                    return@withContext false
                }
                synchronized(lock) {
                    openDays[year] = set
                    lastFail.remove(year)
                }
                if (RuntimeLog.enabled) RuntimeLog.warn("tradecal", "$year 年开市 ${set.size} 天（tushare）")
                true
            }
            is Result.Err -> {
                synchronized(lock) { lastFail[year] = System.currentTimeMillis() }
                if (RuntimeLog.enabled) RuntimeLog.warn("tradecal", "$year 年取不到：${r.message.take(60)}")
                false
            }
        }
    }

    /** 确保 [from]..[to]（`yyyy-MM-dd`）覆盖的每一年都加载过；返回成功加载的年数。 */
    suspend fun ensureRange(from: String, to: String): Int {
        val y1 = from.take(4).toIntOrNull() ?: return 0
        val y2 = to.take(4).toIntOrNull() ?: return 0
        if (y2 < y1) return 0
        var ok = 0
        for (y in y1..y2) if (ensureYear(y)) ok++
        return ok
    }

    /** 今天（上海时区）的 `yyyyMMdd`——只在本模块内部用于日志/兜底，不要拿去当"交易日"。 */
    private fun todayYmd8(): String = YMD.get()!!.format(Date())
}
