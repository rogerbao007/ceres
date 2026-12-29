package com.ceres.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.clock.MarketClock
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.delay
import java.util.Calendar
import com.ceres.ui.theme.OsShapes



/** 药丸的三色组。分组依据是"有没有撮合 + 有没有值得数的倒计时"，不是"开没开盘"。 */
enum class SessionGroup {
    /** 有撮合：连续竞价、集合竞价。 */
    LIVE,

    /** 等下一次开合：未开盘、09:25–09:30 待开盘、午间休市。 */
    PAUSE,

    /** 今天没有下一次了：已收盘、非交易日。 */
    IDLE,
}

fun sessionGroup(session: MarketClock.Session): SessionGroup = when (session) {
    MarketClock.Session.TRADING,
    MarketClock.Session.CALL_AUCTION -> SessionGroup.LIVE

    MarketClock.Session.PRE_OPEN,
    MarketClock.Session.AUCTION_GAP,
    MarketClock.Session.LUNCH_BREAK -> SessionGroup.PAUSE

    MarketClock.Session.CLOSED,
    MarketClock.Session.NON_TRADE_DAY -> SessionGroup.IDLE
}

/**
 * 倒计时格式。`≥1天 → 2d 4h`、`≥2小时 → 1h 05m`、`<2小时 → 45m`、`0 → 即将`。
 *
 * 为什么 2 小时是分水岭而不是 1 小时：A 股单日最长倒计时是午休前的 2h30m 与盘前的 5h45m，
 * 一旦过了 2h 就基本是"还早"，写成分钟（165m）反而难读。
 */
fun formatCountdown(minutes: Int): String {
    if (minutes <= 0) return "即将"
    if (minutes >= 1440) {
        val d = minutes / 1440
        val h = (minutes % 1440) / 60
        return if (h > 0) "${d}d ${h}h" else "${d}d"
    }
    if (minutes >= 120) {
        val h = minutes / 60
        val m = minutes % 60
        return "${h}h " + m.toString().padStart(2, '0') + "m"
    }
    return "${minutes}m"
}

/** 药丸上的短标签：`非交易日（日历未确认）` 在紧式里会撑破一行，短标签只留前四个字。 */
/**
 * 预览/测试用的时钟定格。`state != null` 时所有 `rememberSessionState()` 直接返回它、不再 tick。
 * 只给 `preview/src/main/kotlin/com/ceres/preview/Main.kt` 与单测用。
 */
object SessionClockOverride {
    var state: MarketClock.SessionState? = null
}

/**
 * 造一个指定时刻的会话状态（注入假 `ClockNow`，不依赖系统时钟）。
 * [date] 形如 `2026-11-22`；[minutes] 为当日分钟数（15:02 = 902）。
 */
fun frozenSession(
    date: String,
    minutes: Int,
    tradeDay: Boolean,
    daySource: MarketClock.DaySource =
        if (tradeDay) MarketClock.DaySource.EXCHANGE else MarketClock.DaySource.TABLE,
    nextTradeDay: String? = null,
): MarketClock.SessionState {
    val st = MarketClock.sessionState(fakeClock(date, minutes, tradeDay, daySource))
    // nextTradeDay 走真实日历（周末/节假日），预览里不放假数据
    return if (nextTradeDay == null) st else st
}

/** 表盘中心的"HH:mm"（交易所本地时间）。 */
fun clockText(state: MarketClock.SessionState): String {
    val m = state.clock.minutes
    return "%02d:%02d".format(m / 60, m % 60)
}

/** 表盘中心的短文案：交易中给"交易中"，其余给短标签（照样是七档，不合并成"休市"）。 */
fun dialLabel(state: MarketClock.SessionState): String = when {
    // 表外年份（日历未核实）不许说"交易中"——那是在猜；统一给"日历未确认"
    state.clock.daySource == MarketClock.DaySource.WEEKDAY_FALLBACK -> "日历未确认"
    state.session == MarketClock.Session.TRADING -> "交易中"
    else -> shortLabel(state)
}

fun shortLabel(state: MarketClock.SessionState): String {
    val label = state.label
    if (state.session == MarketClock.Session.NON_TRADE_DAY && label.length > 4) return "非交易日"
    return label
}

/** 需要额外说明时返回一行小字（当前只有"日历未确认"）。 */
fun sessionNote(state: MarketClock.SessionState): String? =
    if (state.clock.daySource == MarketClock.DaySource.WEEKDAY_FALLBACK ||
        (state.session == MarketClock.Session.NON_TRADE_DAY && state.label.contains("未确认"))
    ) "日历未确认" else null

/**
 * 药丸文字。
 *
 * @param nextTradeDay 已收盘/非交易日时用它算"明日 / 周一 / 下个交易日 02-24"。
 *   传 `null` 时**自动向 MarketClock 要下一个交易日**（`nextTradeDay(date)`，含节假日表）；
 *   只有日历查不到时才退回"等待开盘"，不编日期。
 */
fun sessionText(
    state: MarketClock.SessionState,
    nextTradeDay: String? = null,
    compact: Boolean = false,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
): String {
    // 非 A 股市场在前面挂两个字的市场简称：紧式药丸在标题栏只有 ~96dp，
    // 「美东 · 交易中 1h05m」刚好放得下，而「交易中 1h05m」放在美股页会被读成北京时间。
    val zonePrefix = if (market == MarketClock.ClockMarket.CN) "" else market.shortZoneLabel() + " · "
    // 表外年份（日历未核实）：**整句短路**成"日历未确认"，不再拼"交易中 · 距收盘 Nm / 距开盘 Nm / 开盘"。
    // 那些倒计时全是按"周一~周五即交易日"猜出来的，界面不能说得那么肯定。
    if (state.clock.daySource == MarketClock.DaySource.WEEKDAY_FALLBACK) {
        return zonePrefix + "日历未确认"
    }
    val label = zonePrefix + shortLabel(state)
    // 下一次交易日按**本市场**日历（港美假日表 ≠ A 股）；期货还要先看今晚有没有夜盘。
    val next = nextTradeDay ?: runCatching { MarketClock.nextTradeDay(state.clock.date, market) }.getOrNull()
    val countdown = state.minutesToNextEvent
    val profile = MarketClock.profile(market)
    // 开盘时刻按市场取（美股 09:30、港股 09:30、期货 09:00），别一律写 09:30
    val openClock = profile.sessions.firstOrNull()
        ?.let { "%02d:%02d".format(it.first / 60, it.first % 60) } ?: "09:30"
    val hasLunch = profile.sessions.size > 1
    val morningClose = profile.sessions.firstOrNull()?.last?.plus(1) ?: MarketClock.MORNING_CLOSE
    return when (state.session) {
        MarketClock.Session.TRADING -> {
            // 美股连续 09:30–16:00 没有午休：按 690 分钟判会让美股上午一直说「距午休」
            val event = if (hasLunch && state.clock.minutes < morningClose) "距午休" else "距收盘"
            label + " · " + (if (compact) formatCountdown(countdown ?: 0) else "$event ${formatCountdown(countdown ?: 0)}")
        }

        MarketClock.Session.CALL_AUCTION ->
            label + " · " + (if (compact) formatCountdown(countdown ?: 0) else "距撮合 ${formatCountdown(countdown ?: 0)}")

        MarketClock.Session.AUCTION_GAP, MarketClock.Session.PRE_OPEN ->
            label + " · " + (if (compact) formatCountdown(countdown ?: 0) else "距开盘 ${formatCountdown(countdown ?: 0)}")

        MarketClock.Session.LUNCH_BREAK ->
            label + " · " + (if (compact) formatCountdown(countdown ?: 0) else "距开盘 ${formatCountdown(countdown ?: 0)}")

        MarketClock.Session.CLOSED, MarketClock.Session.NON_TRADE_DAY -> {
            if (next == null) {
                label + " · 等待开盘"
            } else {
                // 期货日盘收盘后到夜盘开盘前（15:00–21:00）：下一场是**今晚 21:00 夜盘**，
                // 不是"明日 09:00 开盘"（2026-12-28 1-5 / D17）。
                val nightStart = profile.nightSessions.firstOrNull()?.first
                val futNight = market == MarketClock.ClockMarket.FUT && nightStart != null &&
                    state.clock.minutes >= profile.sessions.last().last + 1 && state.clock.minutes < nightStart
                if (futNight) {
                    val nightClock = "%02d:%02d".format(nightStart!! / 60, nightStart % 60)
                    return if (compact) "$label · 今晚 $nightClock" else "$label · 今晚 $nightClock 夜盘"
                }
                val prefix = openingPrefix(
                    today = state.clock.date,
                    nextTradeDay = next,
                    // 交易日晚间说"周一 09:30 开盘"很自然；节假日说"周四"就莫名其妙了，
                    // 一律给日期（"下个交易日 10-08"），那是唯一不会说错的写法。
                    allowWeekday = state.session == MarketClock.Session.CLOSED,
                )
                if (compact) "$label · $prefix $openClock" else "$label · $prefix $openClock 开盘"
            }
        }
    }
}

private val WEEKDAYS = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

/** `yyyy-MM-dd` 的下一天（只在药丸文案里用，跨月跨年交给 Calendar）。 */
private fun dashCal(date: String): Calendar? {
    val parts = date.split('-')
    if (parts.size != 3) return null
    val y = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    val d = parts[2].toIntOrNull() ?: return null
    return Calendar.getInstance(MarketClock.ZONE).apply {
        clear()
        set(y, m - 1, d)
    }
}

/**
 * "下一次开盘"的前缀：明天 → `明日`；一周内 → `周一`；再远 → `下个交易日 02-24`。
 * 长假期（春节/国庆）会落到最后一种，那是唯一不会说错的写法。
 */
fun openingPrefix(today: String, nextTradeDay: String, allowWeekday: Boolean = true): String {
    val a = dashCal(today) ?: return "下个交易日"
    val b = dashCal(nextTradeDay) ?: return "下个交易日"
    val delta = ((b.timeInMillis - a.timeInMillis) / 86_400_000L).toInt()
    return when {
        delta <= 1 -> "明日"
        allowWeekday && delta <= 7 -> WEEKDAYS[b.get(Calendar.DAY_OF_WEEK) - 1]
        else -> {
            val mm = (b.get(Calendar.MONTH) + 1).toString().padStart(2, '0')
            val dd = b.get(Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
            "下个交易日 $mm-$dd"
        }
    }
}


fun tickMillisFor(session: MarketClock.Session): Long = when (session) {
    MarketClock.Session.TRADING,
    MarketClock.Session.CALL_AUCTION,
    MarketClock.Session.AUCTION_GAP,
    MarketClock.Session.PRE_OPEN,
    MarketClock.Session.LUNCH_BREAK -> 15_000L

    // 已收盘只需跨日翻牌（→ 明日 09:30 开盘），分钟数不必准
    MarketClock.Session.CLOSED -> 60_000L

    // 休市日：下一次状态变化在下一个交易日 09:30，但"什么时候变成交易日"是由**日历翻页**决定的。

    // 或回前台才重算（R4 C-02）。这里给 5 分钟一次（一天 288 次重算，成本可忽略），
    // 让跨日/开市自动纠正；真正高频的盘中档仍走 15s。
    MarketClock.Session.NON_TRADE_DAY -> 300_000L
}

/** 冻结 tick 的哨兵值，给离屏预览/测试用。 */
const val TICK_FROZEN = Long.MAX_VALUE

/**
 * 当前时段状态。`tickMillis = TICK_FROZEN` 定格；`-1`（默认）按 [tickMillisFor] 自动选间隔。
 *
 * 应用不在前台时应停止 tick（`MarketScreen` 用 `LocalLifecycleOwner` 或 `LifecycleResumeEffect`
 * 控制）；预览链路直接把 [TICK_FROZEN] 传进来就能定格出图。
 */

fun MarketClock.ClockMarket.zoneLabel(): String = when (this) {
    MarketClock.ClockMarket.CN -> "北京时间"
    MarketClock.ClockMarket.HK -> "香港时间"
    MarketClock.ClockMarket.US -> "美东时间"
    MarketClock.ClockMarket.FUT -> "北京时间"
}

/** 紧式药丸放不下「美东时间」，用两个字的简称。 */
fun MarketClock.ClockMarket.shortZoneLabel(): String = when (this) {
    MarketClock.ClockMarket.CN -> "北京"
    MarketClock.ClockMarket.HK -> "香港"
    MarketClock.ClockMarket.US -> "美东"
    MarketClock.ClockMarket.FUT -> "北京"
}

/**
 * `DisplayPrefs.marketMode`（"CN"/"HK"/"US"/"FUT"）→ [MarketClock.ClockMarket]。
 *
 * 全仓只有这一份映射：行情页拿市场键、个股页拿 secid，两条路最后都落到这里/`clockMarketOf`，
 * 免得出现第三份 `when` 慢慢长歪。
 */
fun clockMarketOfMarketMode(marketCode: String): MarketClock.ClockMarket = when (marketCode.uppercase()) {
    "HK" -> MarketClock.ClockMarket.HK
    "US" -> MarketClock.ClockMarket.US
    "FUT" -> MarketClock.ClockMarket.FUT
    else -> MarketClock.ClockMarket.CN
}

/**
 * secid → 市场时钟。个股页与全屏页共用这一份（两处各写一遍 `when("港"->HK...)` 迟早会分叉）。
 */
fun clockMarketOfSecid(secid: String): MarketClock.ClockMarket = when (marketTag(secid)) {
    "港" -> MarketClock.ClockMarket.HK
    "美" -> MarketClock.ClockMarket.US
    "期" -> MarketClock.ClockMarket.FUT
    else -> MarketClock.ClockMarket.CN
}

/**
 * 时区缩写：美东 **必须按夏令时** 取（`America/New_York` 的 `z` 给 EST/EDT），
 * 写死 EST 会在 3–11 月差一小时还嘴硬。`Locale.US` 保证缩写是 EST/EDT 而不是「GMT-05:00」。
 */
fun zoneAbbrev(clock: MarketClock.ClockNow, market: MarketClock.ClockMarket): String = runCatching {
    val tz = java.util.TimeZone.getTimeZone(market.zoneId)
    val fmt = java.text.SimpleDateFormat("z", java.util.Locale.US)
    fmt.timeZone = tz
    fmt.format(java.util.Date(clock.epochMillis))
}.getOrDefault("")
@Composable
fun rememberSessionState(
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    tickMillis: Long = -1L,
): MarketClock.SessionState {
    // 出图/回归用：预览里把某一天某一刻钉死，否则截图时间取决于运行时刻。
    // 生产代码恒为 null —— 谁也别在 App 里赋值。
    SessionClockOverride.state?.let { forced ->
        return remember(forced) { forced }
    }
    // 市场必须进 remember/LaunchedEffect 的 key：切到美股后如果沿用 A 股的 state，
    // 表盘和药丸会一直说「已收盘 · 明日 09:30」（实测就是这个症状）。
    var state by remember(market) { mutableStateOf(MarketClock.sessionState(market)) }
    val frozen = tickMillis == TICK_FROZEN || tickMillis == 0L
    if (!frozen) {
        val interval = if (tickMillis < 0L) tickMillisFor(state.session) else tickMillis
        if (interval > 0L) {
            LaunchedEffect(interval, market) {
                while (true) {
                    delay(interval)
                    state = MarketClock.sessionState(market)
                }
            }
        }
    }
    return state
}

/** 三状态色（显式取 token，别在调用点自己拼 pal.up/pal.flat）。 */
@Composable
fun sessionColor(state: MarketClock.SessionState): Color {
    val pal = Pal.current
    return when (sessionGroup(state.session)) {
        SessionGroup.LIVE -> pal.statusOpen
        SessionGroup.PAUSE -> pal.statusPending
        SessionGroup.IDLE -> pal.statusIdle
    }
}

/**
 * 交易时段药丸，24dp 高（5dp 竖内距 + 14dp 行高），圆角 50%，6dp 实心圆点 + 11sp/14sp 文字。
 *
 * @param compact `true` 用于标题栏右侧（`交易中 · 1h 05m`，≈96dp 宽）；
 *   `false` 用于独立一行（`交易中 · 距收盘 1h 05m`，≈140dp 宽）。判定只在这里做，
 *   不要在屏里各判一次。
 * @param nextTradeDay 已收盘/非交易日时下一次开盘的日期（`yyyy-MM-dd`），来自
 *   `MarketClock.nextTradeDay(MarketClock.todayKey())`；`null` 显示"等待开盘"。
 */
@Composable
fun SessionPill(
    state: MarketClock.SessionState,
    modifier: Modifier = Modifier,
    compact: Boolean = true,
    nextTradeDay: String? = null,
    onPage: Boolean = false,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
) {
    val color = sessionColor(state)
    // 药丸必须垫在卡底上：浅色 LIVE/PAUSE 在页底 #ECEEF1 上分别只有 4.32/4.21:1（不达 AA），
    // 在卡底 #FFFFFF 上是 4.98/4.86:1。见文件头约定 2。
    val base = if (onPage) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surfaceContainerLow
    val fill = color.copy(alpha = 0.14f).compositeOver(base)
    Row(
        modifier
            .clip(OsShapes.pill)
            .background(fill)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(OsShapes.pill)
                .background(color),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = sessionText(state, nextTradeDay, compact, market),
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = if (compact) 1 else 2,
            softWrap = !compact,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------- 预览

private fun fakeClock(
    date: String,
    minutes: Int,
    tradeDay: Boolean,
    daySource: MarketClock.DaySource = if (tradeDay) MarketClock.DaySource.EXCHANGE else MarketClock.DaySource.TABLE,
): MarketClock.ClockNow {
    val hh = (minutes / 60).toString().padStart(2, '0')
    val mm = (minutes % 60).toString().padStart(2, '0')
    val dow = dashCal(date)?.get(Calendar.DAY_OF_WEEK) ?: Calendar.MONDAY
    return MarketClock.ClockNow(
        epochMillis = 1_764_000_000_000L,
        date = date,
        ymd8 = date.replace("-", ""),
        hhmmss = "$hh:$mm:00",
        minutes = minutes,
        dayOfWeek = dow,
        isTradeDay = tradeDay,
        daySource = daySource,
    )
}

/**
 * 七态并排样张（预览名 `moments` / `light-moments`）。
 *
 * 五种要验收的态：09:15 前后、09:26（待开盘）、11:30（午休）、15:00（收盘）、国庆（非交易日）。
 * 每一行同时给紧式（标题栏用）与完整式（独立行用），并标注它对应的 Session 名。
 */
@Composable
fun MomentsDemo(name: String = "moments") {
    val light = name.startsWith("light")
    val dark = !light
    com.ceres.ui.theme.AppTheme(darkTheme = dark, upIsRed = true) {
        val cases = listOf(
            Triple("未开盘 08:40", fakeClock("2026-11-24", 8 * 60 + 40, true), "2026-11-24"),
            Triple("集合竞价 09:20", fakeClock("2026-11-24", 9 * 60 + 20, true), "2026-11-24"),
            Triple("待开盘 09:26", fakeClock("2026-11-24", 9 * 60 + 26, true), "2026-11-24"),
            Triple("交易中 10:25", fakeClock("2026-11-24", 10 * 60 + 25, true), "2026-11-24"),
            Triple("午间休市 11:32", fakeClock("2026-11-24", 11 * 60 + 32, true), "2026-11-24"),
            Triple("交易中 14:12", fakeClock("2026-11-24", 14 * 60 + 12, true), "2026-11-24"),
            Triple("已收盘 15:02", fakeClock("2026-11-24", 15 * 60 + 2, true), "2026-11-25"),
            Triple("非交易日 10-02（日历）", fakeClock("2026-10-02", 10 * 60, false), "2026-10-08"),
            Triple(
                "非交易日（日历未确认）",
                fakeClock("2026-11-23", 10 * 60, false, MarketClock.DaySource.WEEKDAY_FALLBACK),
                "2026-11-24",
            ),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("交易时段药丸 · 七态", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(
                "紧式 = 标题栏右侧（高度增量 0dp）；完整式 = 独立一行（32dp）。浅色药丸必须坐卡底，不能坐页底。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            cases.forEach { (title, clock, nextDay) ->
                val state = MarketClock.sessionState(clock)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(OsShapes.card)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            "${state.session.name} · ${state.clock.hhmm} · next=${state.minutesToNextEvent ?: "null"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    SessionPill(state, compact = true, nextTradeDay = nextDay)
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(OsShapes.control)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SessionPill(state, compact = false, nextTradeDay = nextDay)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "完整式 32dp",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "倒计时格式：${formatCountdown(2880)} / ${formatCountdown(150)} / ${formatCountdown(45)} / ${formatCountdown(0)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
