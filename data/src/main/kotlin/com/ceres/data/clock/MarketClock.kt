package com.ceres.data.clock

import com.ceres.data.axdata.ExchangeCalendar
import com.ceres.data.tushare.TradeCalCache
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone


object MarketClock {

    /** 交易时区：A 股只有这一个，别用设备默认。 */
    val ZONE: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    // ---------------------------------------------------------------- 交易时段（分钟数，0 基）

    /** 集合竞价开始 09:15。 */
    const val AUCTION_OPEN = 9 * 60 + 15
    /** 集合竞价结束 09:25。 */
    const val AUCTION_CLOSE = 9 * 60 + 25
    /** 连续竞价开始 09:30。 */
    const val OPEN = 9 * 60 + 30
    /** 上午收盘 11:30（11:30:00 这一刻不再撮合，属于休市起点）。 */
    const val MORNING_CLOSE = 11 * 60 + 30
    /** 下午开盘 13:00。 */
    const val AFTERNOON_OPEN = 13 * 60
    /** 收盘 15:00。 */
    const val CLOSE = 15 * 60

    /** 一个交易日的有效竞价分钟数：09:30-11:30 + 13:00-15:00 = 240。 */
    const val TRADING_MINUTES = 240

    // ---------------------------------------------------------------- 内部：日期的字符串形式

    // 设计约定①说的是"任何函数都不读设备默认时区"，但这一行**曾经**是个例外：
    // `SimpleDateFormat` 的默认时区是 `TimeZone.getDefault()`（= 设备时区）。在系统时区
    // 不是 Asia/Shanghai 的设备上（实测 redroid 真机 = GMT），`at()` 里的 `minutes` 来自
    // `Calendar.getInstance(ZONE)`（上海口径），而 `date/hhmmss` 来自这三个格式化器（设备口径）
    // —— 同一条 ClockNow 里日期与时刻**分属两个时区**：真机上量化抬头印「03:25」而北京时间 11:25；
    // 更糟的是北京 00:00–08:00 时 `todayKey()` 会算成前一天，连带场次键/新鲜度/交易日判断全错。
    // 因此三个格式化器必须显式钉住市场时区（R9-TZ）。
    private val DASH = ThreadLocal.withInitial { sdf("yyyy-MM-dd") }
    private val YMD = ThreadLocal.withInitial { sdf("yyyyMMdd") }
    private val HHMM = ThreadLocal.withInitial { sdf("HH:mm:ss") }
    private val HHMM_SHORT = ThreadLocal.withInitial { sdf("HH:mm") }
    private val MD_HHMM = ThreadLocal.withInitial { sdf("MM-dd HH:mm") }

    /** 建一个**绑死市场时区**的格式化器（本文件内唯一允许 new SimpleDateFormat 的地方）。 */
    private fun sdf(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = ZONE }

    private fun fmt(threadLocal: ThreadLocal<SimpleDateFormat>, millis: Long): String =
        threadLocal.get()!!.format(Date(millis))

    // ---------------------------------------------------------------- 唯一的格式化出口

    /**
     * `HH:mm`（上海时区）。**界面/日志凡是要印"几点几分"，都走这里**，别再各自
     * `Calendar.getInstance()`（那读的是设备时区，R9-TZ 就是被它咬的）。
     */
    fun hhmmOf(millis: Long): String = fmt(HHMM_SHORT, millis)

    /** `HH:mm:ss`（上海时区）。 */
    fun hhmmssOf(millis: Long): String = fmt(HHMM, millis)

    /** `yyyy-MM-dd`（上海时区）。 */
    fun dashOf(millis: Long): String = fmt(DASH, millis)

    /** `yyyyMMdd`（上海时区）。 */
    fun ymd8Of(millis: Long): String = fmt(YMD, millis)

    /**
     * `HH:mm`；与"现在"不同日时带月-日（避免"昨天 15:00"读成今天）。
     * 这是 `DataTier.clock()` 的实现体：同一天/跨天的比较也必须在**市场时区**里做。
     */
    fun clockText(asOfMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val d = Calendar.getInstance(ZONE).apply { timeInMillis = asOfMs }
        val n = Calendar.getInstance(ZONE).apply { timeInMillis = nowMs }
        val sameDay = d.get(Calendar.YEAR) == n.get(Calendar.YEAR) &&
            d.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) fmt(HHMM_SHORT, asOfMs) else fmt(MD_HHMM, asOfMs)
    }

    // ---------------------------------------------------------------- 现在

    /**
     * 一次性把"现在"的各个口径算好，避免调用方各写一遍（然后各错一处）。
     *
     * @param date `yyyy-MM-dd`（上海时区）
     * @param minutes 当日分钟数（09:30 → 570）
     */
    data class ClockNow(
        val epochMillis: Long,
        val date: String,
        val ymd8: String,
        val hhmmss: String,
        val minutes: Int,
        /**
         * 星期几，**`java.util.Calendar` 常量口径：周日=1 … 周五=6、周六=7**。
         *
         * 与 `java.time.DayOfWeek`（周一=1 … 周日=7）**差一天**，别混着用。
         * 2026-11-27（周五）这里给的 6 是**周五**（`Calendar.FRIDAY`），不是周六 ——
         * 2026-11-28 有人按 ISO 口径读成"周五却报周六"，排查方向先跑去了时区，
         * 其实只是两套常量表不同。要 ISO 口径请自己转：
         * `if (dayOfWeek == Calendar.SUNDAY) 7 else dayOfWeek - 1`。
         * 它与同一条记录里的 [date] 一定属于同一个时区（市场时区），探针 §3b 有断言钉着。
         */
        val dayOfWeek: Int,
        val isTradeDay: Boolean,
        val daySource: DaySource,
    ) {
        val hhmm: String get() = hhmmss.substring(0, 5)
    }


    enum class DaySource {
        /** 深交所官方日历（[ExchangeCalendar] 内存缓存）。 */
        EXCHANGE,

        /** 内置节假日表（已公告年份）。 */
        TABLE,


        TRADECAL,

        /** 表外年份的普通工作日：按"非周末即交易日"猜测，**未经验证**。 */
        WEEKDAY_FALLBACK,

        /** 周末。 */
        WEEKEND,

        /** 港美交易所**官方公告的假日表**（[HK_HOLIDAYS] / [US_HOLIDAYS]，只含已公告年份）。 */
        MARKET_TABLE,
    }

    /** 现在的市场时钟（Asia/Shanghai，不看设备时区）。 */
    fun now(): ClockNow = at(System.currentTimeMillis())

    /** 把任意时刻换算成市场时钟（探针用它可以造"指定日期+时刻"而不改系统时间）。 */
    fun at(epochMillis: Long): ClockNow {
        val cal = Calendar.getInstance(ZONE).apply { timeInMillis = epochMillis }
        val date = fmt(DASH, epochMillis)
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val (trade, source) = resolveDay(date, cal.get(Calendar.DAY_OF_WEEK))
        return ClockNow(
            epochMillis = epochMillis,
            date = date,
            ymd8 = fmt(YMD, epochMillis),
            hhmmss = fmt(HHMM, epochMillis),
            minutes = minutes,
            dayOfWeek = cal.get(Calendar.DAY_OF_WEEK),
            isTradeDay = trade,
            daySource = source,
        )
    }

    /** 由 `yyyy-MM-dd` + 分钟数造一个时钟（不需要真实时刻，探针/单测专用）。 */
    fun at(date: String, minutes: Int, second: Int = 0): ClockNow {
        val millis = parseDash(date) + minutes * 60_000L + second * 1_000L
        return at(millis)
    }

    /**
     * 今天（上海时区）的 `yyyy-MM-dd`。
     *
     * 注意它与 [at] 用的是**同一批格式化器**（都钉了 [ZONE]）。R9-TZ 之前这里是设备时区，
     * 于是北京 00:00–08:00 会给出前一天。
     */
    fun todayKey(): String = fmt(DASH, System.currentTimeMillis())

    /** 今天（上海时区）的 `yyyyMMdd`（东财/交易所参数用）。 */
    fun todayYmd8(): String = fmt(YMD, System.currentTimeMillis())

    /**
     * N 个自然日之前的 `yyyy-MM-dd`（上海时区）。
     *
     * 公告/财报这类"按天数回溯"的查询都要它；单独成函数是为了不用时区与格式
     * 在好几个源里各写一遍 `SimpleDateFormat`（写错一次就是查询窗偏移一天）。
     */
    fun daysAgoKey(days: Int, nowMs: Long = System.currentTimeMillis()): String =
        fmt(DASH, nowMs - days.coerceAtLeast(0) * 24L * 60L * 60L * 1000L)

    // ---------------------------------------------------------------- 交易日判定

    /**
     * 某天是否交易日（同步，只用内存）。
     *
     * 顺序：交易所日历缓存 → 内置节假日表（仅 [VERIFIED_YEARS]）→ 周末。
     * 表外年份的工作日返回 true，但 [resolveDay] 会把来源标成 [DaySource.WEEKDAY_FALLBACK]。
     */
    fun isTradeDay(date: String): Boolean = resolveDay(date, weekdayOf(date)).first

    /** 带来源的版本（UI 想显示"未确认"时用它）。 */
    fun tradeDaySource(date: String): DaySource = resolveDay(date, weekdayOf(date)).second

    /**
     * 某天是否交易日（挂起版，会按需拉深交所月历）。
     * 拿不到网络时退回 [isTradeDay]（同步近似），不会抛异常。
     */
    suspend fun isTradeDayVerified(date: String): Boolean {
        ExchangeCalendar.isTradeDay(date)?.let { return it }

        val year = date.take(4).toIntOrNull()
        if (year != null && TradeCalCache.ensureYear(year)) {
            TradeCalCache.isTradeDay(date.replace("-", ""))?.let { return it }
        }
        return isTradeDay(date)
    }

    private fun resolveDay(date: String, dayOfWeek: Int): Pair<Boolean, DaySource> {
        ExchangeCalendar.cachedIsTradeDay(date)?.let { return it to DaySource.EXCHANGE }
        val weekend = dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY
        val year = date.take(4)
        val inTable = year in VERIFIED_YEARS
        val holiday = inTable && HOLIDAYS.contains(date.replace("-", ""))
        if (weekend) return false to DaySource.WEEKEND
        if (holiday) return false to DaySource.TABLE
        if (inTable) return true to DaySource.TABLE
        // 表外年份：先问 tushare（真数据），拿不到才退化成"非周末即交易日"
        TradeCalCache.isTradeDay(date.replace("-", ""))?.let { return it to DaySource.TRADECAL }
        return true to DaySource.WEEKDAY_FALLBACK
    }

    private fun weekdayOf(date: String): Int {
        val cal = Calendar.getInstance(ZONE).apply { timeInMillis = parseDash(date) }
        return cal.get(Calendar.DAY_OF_WEEK)
    }

    // ---------------------------------------------------------------- 开市状态

    /**
     * 一天里的六个状态。刻意把「非交易日」独立于「已收盘」：
     * 周日 10:00 的正确说法是"非交易日"，不是"已收盘"也不是"交易中"。
     */
    enum class Session {
        NON_TRADE_DAY,   // 非交易日
        PRE_OPEN,        // 未开盘（交易日 00:00-09:15）
        CALL_AUCTION,    // 集合竞价 09:15-09:25
        AUCTION_GAP,     // 集合竞价结束到连续竞价之间（09:25-09:30，不撮合）
        TRADING,         // 连续竞价（09:30-11:30、13:00-15:00）
        LUNCH_BREAK,     // 午间休市 11:30-13:00
        CLOSED,          // 已收盘（15:00 之后）
    }

    data class SessionState(
        val session: Session,
        /** 中文标签（UI 直接显示） */
        val label: String,
        val isOpen: Boolean,
        /** 0..1，按 240 个有效竞价分钟算（午休停在 0.5） */
        val progress: Float,
        val clock: ClockNow,
        /** 距下一个"开盘/收盘"还有多少分钟；null 表示需要跨到下一个交易日（这里不猜，交给调用方） */
        val minutesToNextEvent: Int?,
    )

    // ---------------------------------------------------------------- 多市场时段（1.9.12）


    enum class ClockMarket(val label: String, val zoneId: String) {
        CN("A股", "Asia/Shanghai"),
        HK("港股", "Asia/Hong_Kong"),
        /** 美股：09:30–16:00 纽约时间，没有午休，没有集合竞价（盘前忽略）。 */
        US("美股", "America/New_York"),
        /** 国内期货：只判日盘三节，夜盘不判（见 [MarketProfile.nightNote]）。 */
        FUT("期货", "Asia/Shanghai"),
    }

    /**
     * 一个市场的交易时段表（分钟数，`start until end`）。
     *
     * `sessions` 里相邻两段之间的空档就当成午休——这样 CN 的 11:30–13:00、HK 的 12:00–13:00、
     * 期货的 10:15–10:30 与 11:30–13:30 都不必各写一个特例。
     */
    data class MarketProfile(
        val market: ClockMarket,
        val sessions: List<IntRange>,
        /** 集合竞价区间；null = 这个市场不判集合竞价 */
        val auction: IntRange?,
        /** 交易日历来源（给人看的，也是"我们到底知不知道"的诚实标记） */
        val calendarLabel: String,
        val nightNote: String? = null,

        val nightSessions: List<IntRange> = emptyList(),
    ) {
        val zone: TimeZone get() = TimeZone.getTimeZone(market.zoneId)
        val totalMinutes: Int get() = sessions.sumOf { it.last - it.first + 1 }

        companion object {
            /** A 股：09:15–09:25 集合竞价、09:30–11:30、13:00–15:00，日历=交易所月历。 */
            val CN = MarketProfile(
                ClockMarket.CN,
                sessions = listOf(OPEN until MORNING_CLOSE, AFTERNOON_OPEN until CLOSE),
                auction = AUCTION_OPEN until AUCTION_CLOSE,
                calendarLabel = "深交所官方月历 + 内置节假日表",
            )
            /** 港股：09:30–12:00、13:00–16:00，没有 A 股那套 09:15 集合竞价。 */
            val HK = MarketProfile(
                ClockMarket.HK,
                sessions = listOf(9 * 60 + 30 until 12 * 60, 13 * 60 until 16 * 60),
                auction = null,
                // 港股的公众假期与 A 股不同（佛诞、重阳、圣诞…），tushare 的 trade_cal 也只覆盖
                // SSE/SZSE/CFFEX/SHFE/CZCE/DCE/INE，没有 HKEX。所以这里用港交所通告的官方假期表
                // （[HK_HOLIDAYS]，只含已公告年份）；表外年份老实退 WEEKDAY_FALLBACK 并在界面说明。
                calendarLabel = "港交所官方假期表（已公告年份）+ 周末",
            )
            /** 美股：09:30–16:00 纽约时间连场，无午休。 */
            val US = MarketProfile(
                ClockMarket.US,
                sessions = listOf(9 * 60 + 30 until 16 * 60),
                auction = null,
                calendarLabel = "NYSE 官方假日表（2026–2028）+ 周末",
            )
            /** 期货：日盘 09:00–10:15、10:30–11:30、13:30–15:00；夜盘 21:00–次日 02:30。 */
            val FUT = MarketProfile(
                ClockMarket.FUT,
                sessions = listOf(9 * 60 until 10 * 60 + 15, 10 * 60 + 30 until 11 * 60 + 30, 13 * 60 + 30 until 15 * 60),
                auction = null,
                calendarLabel = "A 股月历（期货与 A 股同节假日）",
                nightNote = "夜盘 21:00–次日 02:30 按交易中处理；夜盘归属下一个交易日",
                nightSessions = listOf(21 * 60 until 24 * 60, 0 until 2 * 60 + 30),
            )

            fun of(market: ClockMarket): MarketProfile = when (market) {
                ClockMarket.CN -> CN
                ClockMarket.HK -> HK
                ClockMarket.US -> US
                ClockMarket.FUT -> FUT
            }
        }
    }

    fun profile(market: ClockMarket = ClockMarket.CN): MarketProfile = MarketProfile.of(market)

    /** 按指定市场的时区取"现在几点"（不看设备默认时区）。 */
    fun now(market: ClockMarket): ClockNow = at(System.currentTimeMillis(), market)

    /**
     * 把任意时刻换算成**指定市场**的时钟。
     *
     * 与 [at] 的区别只有时区：CN 走 `Asia/Shanghai`，US 走 `America/New_York`。
     * 非 CN 市场的"是否交易日"只用"该时区的周一~周五"（我们确实没有港美日历），
     * 并在 [ClockNow.daySource] 里标 `WEEKDAY_FALLBACK`——比拿 A 股节假日判美股诚实。
     */
    fun at(epochMillis: Long, market: ClockMarket): ClockNow {
        if (market == ClockMarket.CN) return at(epochMillis)
        val prof = profile(market)
        val cal = Calendar.getInstance(prof.zone).apply { timeInMillis = epochMillis }
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = prof.zone }
        val tf = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = prof.zone }
        val yf = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = prof.zone }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val minutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val dateStr = df.format(Date(epochMillis))
        // 交易日要过市场的**官方假日表**（2026-12-04 起）：以前这里只看周末，
        // 于是港股圣诞、美股感恩节都被当成"已收盘的交易日"，轮询照拉、界面写"今天有开盘"。
        val trade = isTradeDayIn(dateStr, market)
        val source = tradeDaySourceIn(dateStr, market)
        // 期货夜盘归属：21:00 之后的夜盘算"下一个交易日"，00:00–02:30 的夜盘算"当天"。
        // 不这样算，周五 21:00 的夜盘（归属下周一）会被当成周五，节假日后的第一场夜盘也会判错。
        if (market == ClockMarket.FUT) {
            val ownerCal = Calendar.getInstance(prof.zone).apply { timeInMillis = epochMillis }
            // 期货的三个时段各自有各自的"这是哪一场"，不能合成一条日期减法：
            //
            //  ① 21:00–24:00 —— 今晚这场归**下一个交易日**（周五夜盘归下周一）。要一路推到下一个
            //     交易日，不能只 +1 天（节假日后第一场）。
            //  ② 00:00–02:30 —— 这一场是**前一晚 21:00 开的**。判据不是"从今天往前退一个交易日"，
            //     而是"前一晚是不是交易日"：周日晚没有夜盘，所以周一 00:00–02:30 **没有场**；
            //     周六 00:00–02:30 是周五夜盘的尾巴，有场。
            //     2026-12-07 02:2x 的 P0 就在这里：当时走的是「分钟数早于日盘首段 → 往前退一个
            //     交易日」，于是周一凌晨被算成**上周五** → `isCurrentSessionBar` 拿周五去比新浪给的
            //     周一那根，不等 → 判"只给到上一场" → 整段期货分时被丢掉（`IntradaySessionProbe`
            //     报 `113.cum n=0 day= today=2026-12-04`）。
            //  ③ 白天 —— 今天是不是交易日就是答案（2026-12-05 那次"周六白天显示交易中"的修法保留）。
            val nightTailEnd = prof.nightSessions.lastOrNull()?.last ?: -1
            var ownerDash: String
            var ownerDay: Boolean
            when {
                minutes >= NIGHT_START_MIN -> {
                    ownerCal.add(Calendar.DAY_OF_MONTH, 1)
                    // 注意：isTradeDay 收的是 `yyyy-MM-dd`（不是 yyyyMMdd），传错会抛
                    // "date must be yyyy-MM-dd"——夜盘归属这条路径第一次就是这么炸的。
                    var guard = 0
                    while (guard++ < 12 && !isTradeDay(df.format(ownerCal.time))) {
                        ownerCal.add(Calendar.DAY_OF_MONTH, 1)
                    }
                    ownerDash = df.format(ownerCal.time)
                    ownerDay = true
                }
                nightTailEnd >= 0 && minutes <= nightTailEnd -> {
                    // 归属取"开场那一晚"，也就是前一个日历日：它的 `isTradeDay` 直接回答
                    // "这一晚有没有开夜盘"。ownerDash 留成前一日而不是推演后的交易日，
                    // 是因为它同时被 `daySource` 用来解释结论来源。
                    val prevCal = Calendar.getInstance(prof.zone).apply { timeInMillis = epochMillis }
                    prevCal.add(Calendar.DAY_OF_MONTH, -1)
                    ownerDash = df.format(prevCal.time)
                    ownerDay = isTradeDay(ownerDash)
                }
                else -> {
                    ownerDash = df.format(Date(epochMillis))
                    ownerDay = isTradeDay(ownerDash)
                }
            }
            return ClockNow(
                epochMillis = epochMillis,
                date = df.format(Date(epochMillis)),
                ymd8 = yf.format(Date(epochMillis)),
                hhmmss = tf.format(Date(epochMillis)),
                minutes = minutes,
                dayOfWeek = dow,
                isTradeDay = ownerDay,
                daySource = tradeDaySource(ownerDash),
            )
        }
        return ClockNow(
            epochMillis = epochMillis,
            date = df.format(Date(epochMillis)),
            ymd8 = yf.format(Date(epochMillis)),
            hhmmss = tf.format(Date(epochMillis)),
            minutes = minutes,
            dayOfWeek = dow,
            isTradeDay = trade,
            daySource = source,
        )
    }

    /** 现在的开市状态（默认 A 股，UI 不用一次全改）。 */
    fun sessionState(market: ClockMarket = ClockMarket.CN): SessionState = sessionState(now(market), market)

    /** 指定时刻的开市状态（探针用）。[market] 决定时段表；[clock] 必须来自同一市场时区。 */
    fun sessionState(clock: ClockNow, market: ClockMarket = ClockMarket.CN): SessionState {
        val prof = profile(market)
        val m = clock.minutes
        val day = clock.isTradeDay
        val inAuction = prof.auction?.let { m in it.first until it.last + 1 } ?: false
        val nightRange = prof.nightSessions.firstOrNull { m in it.first..it.last }
        val session = when {
            !day -> Session.NON_TRADE_DAY
            nightRange != null -> Session.TRADING
            // 集合竞价之前（港股/美股/期货没有集合竞价这一段，直接从 00:00 算"未开盘"）
            prof.auction != null && m < prof.auction.first -> Session.PRE_OPEN
            inAuction -> Session.CALL_AUCTION
            prof.auction != null && m > prof.auction.last && m < prof.sessions.first().first -> Session.AUCTION_GAP
            prof.sessions.any { m in it.first..it.last } -> Session.TRADING
            // 相邻两段之间的空档＝午休（CN 11:30–13:00、HK 12:00–13:00、期货 10:15–10:30 / 11:30–13:30）
            isInGap(prof, m) -> Session.LUNCH_BREAK
            // 夜盘收完到日盘开盘之前：02:30–08:30 算"已收盘"，08:30 之后才算"未开盘"
            nightRange == null && prof.nightSessions.isNotEmpty() &&
                m > prof.nightSessions.last().last && m < prof.sessions.first().first ->
                if (m < NIGHT_TAIL_CLOSED_MIN) Session.CLOSED else Session.PRE_OPEN
            m < prof.sessions.first().first -> Session.PRE_OPEN
            else -> Session.CLOSED
        }
        val label = when (session) {
            Session.NON_TRADE_DAY -> if (clock.daySource == DaySource.WEEKDAY_FALLBACK) "非交易日（日历未确认）" else "非交易日"
            Session.PRE_OPEN -> "未开盘"
            Session.CALL_AUCTION -> "集合竞价"
            Session.AUCTION_GAP -> "待开盘"
            Session.TRADING -> if (nightRange != null) "夜盘交易" else "交易中"
            // 期货的 10:15–10:30 只有 15 分钟，叫"午休"会误导，按市场给不同文案
            Session.LUNCH_BREAK -> if (market == ClockMarket.FUT) "小节休息" else "午间休市"
            Session.CLOSED -> "已收盘"
        }
        val elapsed = if (nightRange != null) nightElapsed(prof, m) else elapsedMinutes(prof, m)
        val next = when (session) {
            Session.TRADING -> if (nightRange != null) nightRemaining(prof, m) else nextBoundaryAfter(prof, m)?.minus(m)
            Session.PRE_OPEN -> (prof.auction?.first ?: prof.sessions.first().first) - m
            Session.CALL_AUCTION -> (prof.auction!!.last + 1) - m
            Session.AUCTION_GAP -> prof.sessions.first().first - m
            Session.LUNCH_BREAK -> nextRangeStartAfter(prof, m)?.minus(m)
            Session.CLOSED, Session.NON_TRADE_DAY -> null
        }
        return SessionState(
            session = session,
            label = label,
            isOpen = session == Session.TRADING,
            progress = (elapsed.toFloat() / prof.totalMinutes).coerceIn(0f, 1f),
            clock = clock,
            minutesToNextEvent = next,
        )
    }

    /** m 落在两段交易时段的空档里（且不在最后一段之后）。 */
    private fun isInGap(prof: MarketProfile, m: Int): Boolean {
        val ss = prof.sessions
        for (i in 0 until ss.size - 1) {
            if (m > ss[i].last && m < ss[i + 1].first) return true
        }
        return false
    }

    /** 已交易分钟数（午休/小节休息不累加，收盘后等于全天）。 */
    private fun elapsedMinutes(prof: MarketProfile, m: Int): Int {
        var sum = 0
        for (r in prof.sessions) {
            when {
                m < r.first -> Unit
                m > r.last -> sum += r.last - r.first + 1
                else -> sum += m - r.first
            }
        }
        return sum
    }

    /** 夜盘已走的分钟数（跨午夜按"上一段走了多久 + 本段第几分钟"累加）。 */
    private fun nightElapsed(prof: MarketProfile, m: Int): Int {
        var sum = 0
        for (r in prof.nightSessions) {
            when {
                m > r.last -> sum += r.last - r.first + 1
                m in r.first..r.last -> sum += m - r.first
            }
        }
        return sum
    }

    /**
     * 距夜盘收盘还有多少分钟。夜盘跨午夜（21:00–24:00 + 00:00–02:30），
     * 22:00 的答案必须是 270（120 + 150），只算当前段会得到 120——这是夜盘支持第一版的错。
     */
    private fun nightRemaining(prof: MarketProfile, m: Int): Int {
        var sum = 0
        var started = false
        for (r in prof.nightSessions) {
            when {
                m in r.first..r.last -> { sum += r.last + 1 - m; started = true }
                started -> sum += r.last - r.first + 1
            }
        }
        return sum
    }

    /** 当前时段结束的时刻（闭区间末 +1）。 */
    private fun nextBoundaryAfter(prof: MarketProfile, m: Int): Int? =
        prof.sessions.firstOrNull { m in it.first..it.last }?.let { it.last + 1 }

    /** 午休之后下一段的开始。 */
    private fun nextRangeStartAfter(prof: MarketProfile, m: Int): Int? =
        prof.sessions.firstOrNull { it.first > m }?.first

    // ---------------------------------------------------------------- 交易日期（给榜单/池子用）

    /**
     * "现在该按哪个交易日取数据"（`yyyyMMdd`）。
     *
     * 规则：交易日且已过 09:00 → 今天；否则退到上一个交易日。
     * 为什么是 09:00 而不是 09:30：涨停池/涨跌家数在 09:15 集合竞价就开始报数，
     * 但 09:00 之前源里还全是昨天的数据（实测 push2ex 09:00 前仍返回前一交易日）。
     */
    fun sessionTradingDate(): String = sessionTradingDate(now())

    /** [sessionTradingDate] 的显式版：给定一个时钟，返回它对应的交易日（探针用）。 */
    fun sessionTradingDate(c: ClockNow): String {
        var millis = c.epochMillis
        if (!c.isTradeDay || c.minutes < 9 * 60) {
            // 两种情况都是"今天还没有可用的当日数据"：先退一天，再一路退回最近的交易日
            millis -= DAY_MS
            // 最多往前找 40 天（国庆 9 天 + 春节 9 天 + 周末，40 天足够）
            var guard = 0
            while (guard++ < 40 && !isTradeDay(fmt(DASH, millis))) millis -= DAY_MS
        }
        return fmt(YMD, millis)
    }

    /**
     * "上一个交易日"（不含今天）：`yyyy-MM-dd`。
     * 优先用交易所日历缓存（含调休），没有就用内置表。
     */
    fun prevTradeDay(date: String = todayKey()): String {
        ExchangeCalendar.cachedPrevTradeDate(date)?.let { return it }
        var millis = parseDash(date) - DAY_MS
        var guard = 0
        while (guard++ < 40 && !isTradeDay(fmt(DASH, millis))) millis -= DAY_MS
        return fmt(DASH, millis)
    }


    fun sessionTradingDay(market: ClockMarket): String {
        val c = now(market)
        return sessionTradingKey(c, market)
    }

    /** [sessionTradingDay] 的显式版（探针用）。返回值带横线 `yyyy-MM-dd`。 */
    fun sessionTradingKey(c: ClockNow, market: ClockMarket): String {
        val prof = profile(market)
        val firstOpen = prof.sessions.first().first
        // 期货夜盘（2026-12-07 P0）：夜盘属于**哪一场**不能走下面那条"分钟数早于日盘首段
        // 就往前退一个交易日"的 A 股规矩 —— 那会把 21:00 之后的夜盘算成今天（应为下一个交易日）、
        // 把 00:00–02:30 的夜盘尾巴算成上一个交易日（应为**开场那一晚所属**的那个交易日）。
        // 两个错都会让 `GlobalRepository.isCurrentSessionBar` 与新浪给的场次日期对不上，
        // 结果是整段期货分时被当成"只给到上一场"丢弃。
        if (market == ClockMarket.FUT) {
            val nightTailEnd = prof.nightSessions.lastOrNull()?.last ?: -1
            if (c.minutes >= NIGHT_START_MIN) {
                // 21:00–24:00：今夜这场归下一个交易日。
                return nextTradeDay(c.date)
            }
            if (nightTailEnd >= 0 && c.minutes <= nightTailEnd) {
                // 00:00–02:30：这一场是**前一晚 21:00 开的**，所以归属日是"前一晚那个交易日"的
                // 下一个交易日，不是"今天的交易日"：
                //   周二 01:00 → 前一晚是周一（交易日）→ 归周二 ✅
                //   周六 01:00 → 前一晚是周五（交易日）→ 归下周⼀ ✅（周五夜盘的尾巴属于下周一场）
                //   周日 01:00 → 前一晚是周六（没有夜盘）→ 没有这一场，退到最近交易日（周五）
                val prevDay = fmt(DASH, parseDash(c.date, prof.zone) - DAY_MS)
                return if (isTradeDayIn(prevDay, market)) {
                    nextTradeDay(prevDay)
                } else {
                    prevTradeDayMarket(c.date, market)
                }
            }
        }
        if (!c.isTradeDay || c.minutes < firstOpen) return prevTradeDayMarket(c.date, market)
        return c.date
    }

    /**
     * 某天（市场时区）之前最近的一个"交易日"。
     *
     * **不能复用 [isTradeDay]**：它查的是深交所月历 + A 股节假日表，拿 A 股的假日去挡港股/美股
     * 会把"港股佛诞日正常开盘、A 股春节休市"这类天判反（2026-12-04 就是这条路径上的第二个坑）。
     * 港美我们确实没有日历，就老实按"该时区周一~周五"退，与 [at] 里 `isTradeDay` 的口径一致。
     */
    private fun prevTradeDayMarket(date: String, market: ClockMarket): String {
        val prof = profile(market)
        val cal = Calendar.getInstance(prof.zone).apply { timeInMillis = parseDash(date, prof.zone) }
        repeat(40) {
            cal.add(Calendar.DAY_OF_MONTH, -1)
            val d = fmt(prof.zone, "yyyy-MM-dd", cal.timeInMillis)
            if (isTradeDayIn(d, market)) return d
        }
        return date
    }


    fun isTradeDayIn(date: String, market: ClockMarket): Boolean {
        if (market == ClockMarket.CN || market == ClockMarket.FUT) return isTradeDay(date)
        val prof = profile(market)
        val cal = Calendar.getInstance(prof.zone).apply { timeInMillis = parseDash(date, prof.zone) }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false
        val ymd8 = date.replace("-", "")
        return !holidaysOf(market).contains(ymd8)
    }

    /** 带来源的港美交易日判定（UI 要显示"日历未确认"时用）。 */
    fun tradeDaySourceIn(date: String, market: ClockMarket): DaySource {
        if (market == ClockMarket.CN || market == ClockMarket.FUT) return tradeDaySource(date)
        val prof = profile(market)
        val cal = Calendar.getInstance(prof.zone).apply { timeInMillis = parseDash(date, prof.zone) }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return DaySource.WEEKEND
        val ymd8 = date.replace("-", "")
        return if (verifiedYearsOf(market).contains(date.take(4)) && !holidaysOf(market).contains(ymd8)) {
            DaySource.MARKET_TABLE
        } else if (holidaysOf(market).contains(ymd8)) {
            DaySource.MARKET_TABLE
        } else {
            DaySource.WEEKDAY_FALLBACK
        }
    }

    private fun holidaysOf(market: ClockMarket): Set<String> = when (market) {
        ClockMarket.HK -> HK_HOLIDAYS
        ClockMarket.US -> US_HOLIDAYS
        else -> emptySet()
    }

    private fun verifiedYearsOf(market: ClockMarket): Set<String> = when (market) {
        ClockMarket.HK -> HK_VERIFIED_YEARS
        ClockMarket.US -> US_VERIFIED_YEARS
        else -> emptySet()
    }

    /** 指定时区的格式化（市场时区专用；CN 那套 [fmt] 写死 Asia/Shanghai，别混用）。 */
    private fun fmt(zone: TimeZone, pattern: String, millis: Long): String =
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = zone }.format(Date(millis))

    /** [parseDash] 的市场时区版本：`yyyy-MM-dd` → 该时区当天 00:00 的毫秒。 */
    private fun parseDash(date: String, zone: TimeZone): Long {
        val cal = Calendar.getInstance(zone).apply { clear() }
        cal.set(date.take(4).toIntOrNull() ?: 1970, (date.substring(5, 7).toIntOrNull() ?: 1) - 1, date.takeLast(2).toIntOrNull() ?: 1)
        return cal.timeInMillis
    }

    /** 某天之后的下一个交易日（不含当天）。 */
    fun nextTradeDay(date: String): String {
        var millis = parseDash(date) + DAY_MS
        var guard = 0
        while (guard++ < 40 && !isTradeDay(fmt(DASH, millis))) millis += DAY_MS
        return fmt(DASH, millis)
    }

    /** 区间内的交易日数（闭区间，`yyyy-MM-dd`）。 */
    fun tradeDaysBetween(from: String, to: String): Int {
        var millis = parseDash(from)
        val end = parseDash(to)
        var n = 0
        var guard = 0
        while (millis <= end && guard++ < 1000) {
            if (isTradeDay(fmt(DASH, millis))) n++
            millis += DAY_MS
        }
        return n
    }

    // ---------------------------------------------------------------- 预热

    /**
     * 把 [from]~[to] 的月历预热进 [ExchangeCalendar] 缓存（每个月份一次请求，12 小时有效）。
     * 调用点：App 启动、切到 A 股市场、详情页打开前 —— 预热之后 [isTradeDay] 就是交易所口径。
     *
     * [budgetMs] 默认 3 秒（约 2 个月份），因为每拉一个月要 1.1~1.5s；**探针/建库这类"要一次拉齐"的场合必须显式放大**
     * （例如 30 秒拉满 12 个月），否则只会拿到首帧预算内的那一个月 —— 2026-11-27 的验收红就是这么来的：
     * 探针用默认预算预热 6 个月，实际只填 1 个月，随后"交易日数 240~250"必然失败。
     */
    suspend fun warmUp(from: String, to: String, budgetMs: Long = 3_000L): Boolean =
        when (val r = ExchangeCalendar.calendar(from, to, budgetMs = budgetMs)) {
            is com.ceres.data.Result.Ok -> r.value.isNotEmpty()
            is com.ceres.data.Result.Err -> false
        }

    // ---------------------------------------------------------------- 数据

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** 期货夜盘开始（21:00）。届时起"这一场"归属下一个交易日。 */
    private const val NIGHT_START_MIN = 21 * 60

    /** 夜盘收完之后仍显示"已收盘"的截止（02:30 + 6 小时 = 08:30），之后改说"未开盘"。 */
    private const val NIGHT_TAIL_CLOSED_MIN = 8 * 60 + 30

    /**
     * 内置节假日表（**只放已由国务院公告的年份**），格式 `yyyyMMdd`。
     *
     * 与 `EastmoneyRepository.HOLIDAYS`（历史遗留）是同一份数据，但那边只到 2026 年底且不可复用；
     * 2027 年的安排要到 2026 年底才公布，所以在公布前 [VERIFIED_YEARS] 不含 2027，
     * 表外年份一律走 [DaySource.WEEKDAY_FALLBACK]，**不猜**。
     *
     * 权威口径永远是 [ExchangeCalendar]（深交所 `monthList`，含调休），这张表只是网络不通时的下限。
     */
    private val HOLIDAYS: Set<String> = setOf(
        // 2026 元旦
        "20260101", "20260102",
        // 2026 春节（正月初一 2026-02-17）
        "20260216", "20260217", "20260218", "20260219", "20260220", "20260223", // 上证公告〔2025〕45号
        // 2026 清明
        "20260406",
        // 2026 劳动节
        "20260501", "20260504", "20260505",
        // 2026 端午
        "20260619",
        // 2026 中秋
        "20260925",
        // 2026 国庆
        "20261001", "20261002", "20261005", "20261006", "20261007",
    )

    /** 内置表覆盖的年份（表外的年份不当作"已核实"）。 */
    val VERIFIED_YEARS: Set<String> = setOf("2026")


    private val HK_HOLIDAYS: Set<String> = setOf(
        // 元旦
        "20260101",
        // 农历新年（正月初一 2026-02-17）
        "20260217", "20260218", "20260219",
        // 耶稣受难节 / 清明翌日 / 复活节翌日
        "20260403", "20260406", "20260407",
        // 劳动节
        "20260501",
        // 佛诞翌日
        "20260525",
        // 端午节
        "20260619",
        // 香港特区成立纪念日
        "20260701",
        // 国庆
        "20261001",
        // 重阳翌日
        "20261019",
        // 圣诞
        "20261225",
    )


    private val US_HOLIDAYS: Set<String> = setOf(
        // 2026
        "20260101", // New Year's Day
        "20260119", // Martin Luther King, Jr. Day
        "20260216", // Washington's Birthday
        "20260403", // Good Friday
        "20260525", // Memorial Day
        "20260619", // Juneteenth
        "20260703", // Independence Day observed
        "20260907", // Labor Day
        "20261126", // Thanksgiving Day
        "20261225", // Christmas Day
        // 2027
        "20270101", // New Year's Day
        "20270118", // Martin Luther King, Jr. Day
        "20270215", // Washington's Birthday
        "20270326", // Good Friday
        "20270531", // Memorial Day
        "20270618", // Juneteenth observed
        "20270705", // Independence Day observed
        "20270906", // Labor Day
        "20271125", // Thanksgiving Day
        "20271224", // Christmas Day observed
        // 2028
        "20280117", // Martin Luther King, Jr. Day（元旦在周六，官方不补休）
        "20280221", // Washington's Birthday
        "20280414", // Good Friday
        "20280529", // Memorial Day
        "20280619", // Juneteenth
        "20280704", // Independence Day
        "20280904", // Labor Day
        "20281123", // Thanksgiving Day
        "20281225", // Christmas Day
    )

    /** 港美假日表各自覆盖的年份（表外年份仍走 WEEKDAY_FALLBACK，并在界面上说明"未确认"）。 */
    private val HK_VERIFIED_YEARS: Set<String> = setOf("2026")
    private val US_VERIFIED_YEARS: Set<String> = setOf("2026", "2027", "2028")

    private fun parseDash(date: String): Long {
        val p = date.trim().split('-')
        require(p.size == 3) { "date must be yyyy-MM-dd: $date" }
        val cal = Calendar.getInstance(ZONE)
        cal.clear()
        cal.set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt(), 0, 0, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }
}
