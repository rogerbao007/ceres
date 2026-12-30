package com.ceres.ui

import com.ceres.data.Quote
import com.ceres.data.MarketMode
import com.ceres.data.clock.MarketClock
import com.ceres.data.status.SecurityKind
import com.ceres.data.status.SecurityStatus
import com.ceres.data.status.SecurityStatusStore
import com.ceres.data.status.isResumedQuote
import com.ceres.data.units.Units
import com.ceres.data.units.FastDouble
import com.ceres.ui.data.WatchlistKvStore
import com.ceres.ui.data.WatchlistStorage
import java.util.Locale
import kotlin.math.abs



/** 预警条件类型。新增类型只要在这里加一项，UI 与判定器都会自动跟上。 */
enum class AlertKind(
    /** 列表里显示的短标签。 */
    val label: String,
    /** 阈值单位，同时决定输入框后缀。 */
    val unit: String,

    val hint: String,
) {
    // 标签故意不写「上穿/下破」：实现是**水平判定**（达到即响，只看当前价与阈值），
    // 不是"从下方穿越那一刻"。写「上穿」会让人以为要在穿越瞬间抓到它，
    // 而预警是轮询快照，两次轮询之间穿过去又回来是抓不到的。
    PRICE_ABOVE("价格达到", "元", "现价 ≥ 目标价时提醒（是水平判定，不要求刚刚上穿）"),
    PRICE_BELOW("价格跌到", "元", "现价 ≤ 目标价时提醒（是水平判定，不要求刚刚下破）"),
    PCT_UP("涨幅达到", "%", "当日涨幅 ≥ 阈值时提醒（如 5 表示 +5%）"),
    PCT_DOWN("跌幅达到", "%", "当日跌幅 ≤ −阈值时提醒（填 5 表示 −5%）"),
    TURNOVER("换手率超过", "%", "当日换手率 ≥ 阈值时提醒"),
    VOLUME("成交量超过", "万手", "当日成交量 ≥ 阈值时提醒（单位万手）"),
    ;

    val isPercent: Boolean get() = this == PCT_UP || this == PCT_DOWN || this == TURNOVER
}

/**
 * 一条预警。
 *
 * 与老模型的差别：多了 [id]（增删改都靠它，`secid+target` 做键会让"同一只票两条不同阈值"打架）、
 * [kind]（不再只有上穿下破）、[firedAtMs]（触发过一次就留痕，见 [AlertEngine] 的去重规则）、
 * [expiresAtMs] 与 [sessionOnly]（时间维度：限期有效 / 只在交易时段判定）。
 */
data class PriceAlert(
    val id: String,
    val secid: String,
    val name: String,
    val kind: AlertKind,
    val threshold: Double,
    val enabled: Boolean = true,
    /** 创建时间（毫秒）。用于列表排序与去重展示。 */
    val createdAtMs: Long = 0L,
    /** 触发时间；null = 还没触发过。 */
    val firedAtMs: Long? = null,
    /** 触发时的价格，展示用。 */
    val firedPrice: Double? = null,
    /** null = 长期有效；否则到点自动失效（默认给"今日收盘"）。 */
    val expiresAtMs: Long? = null,
    /** 只在交易时段判定：非交易时段的价格跳变（盘前/集合竞价/数据源补全）不算触发。 */
    val sessionOnly: Boolean = true,
) {
    /** 列表副标题：条件本身，例如 "价格 ≥ 1500.00 元"、"涨幅 ≥ 5.0%"。 */
    val condition: String
        get() = when (kind) {
            AlertKind.PRICE_ABOVE -> "价格 ≥ ${fmt2(threshold)} 元"
            AlertKind.PRICE_BELOW -> "价格 ≤ ${fmt2(threshold)} 元"
            AlertKind.PCT_UP -> "涨幅 ≥ ${fmt1(threshold)}%"
            AlertKind.PCT_DOWN -> "跌幅 ≥ ${fmt1(threshold)}%"
            AlertKind.TURNOVER -> "换手率 ≥ ${fmt1(threshold)}%"
            AlertKind.VOLUME -> "成交量 ≥ ${fmt1(threshold)} 万手"
        }


    val fired: Boolean get() = firedAtMs != null

    /** 过期（只对设了期限的预警有意义）。 */
    fun expiredAt(nowMs: Long): Boolean = expiresAtMs != null && nowMs >= expiresAtMs!!

    companion object {
        /** 生成稳定 id：不做随机，测试与预览都可复现。 */
        fun newId(secid: String, kind: AlertKind, threshold: Double, nowMs: Long): String =
            "${secid}_${kind.name}_${fmt2(threshold).replace('.', 'x')}_$nowMs"

        /**
         * 「只今天有效」的到期点：按 [secid] 推出所属市场，交给 [MarketClock.nextCloseAt]。
         *
         * 旧写法是「UTC 日界 + 15 小时」（北京时区下是 23:00 而不是 15:00，且港美/期货全错）；
         * 现在：CN 15:00、HK/US 各自时区 16:00、FUT 含夜盘 02:30；已收盘或非交易日建 → 下一交易日收盘。
         */
        fun endOfTradingDay(secid: String, nowMs: Long): Long {
            val market = when (MarketMode.of(secid)) {
                MarketMode.HK -> MarketClock.ClockMarket.HK
                MarketMode.US -> MarketClock.ClockMarket.US
                MarketMode.FUT -> MarketClock.ClockMarket.FUT
                MarketMode.CN -> MarketClock.ClockMarket.CN
            }
            return MarketClock.nextCloseAt(market, nowMs)
        }


        fun longTermExpiry(nowMs: Long): Long = nowMs + LONG_TERM_DAYS * 86_400_000L
    }
}

/** 数值格式化统一走 Locale.US：某些区域会把小数点点成逗号，数字列会错位。 */
internal fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
internal fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)

/** 触发事件：判定器只产出它，写回状态由 [AlertEngine.apply] 负责（纯函数，便于测试）。 */
data class AlertFiring(
    val alert: PriceAlert,
    /** 触发时用来比较的价格（成交价/现价）。 */
    val price: Double,
    /**
     * 触发时的观测值（涨幅% / 换手% / 成交量万手）。价格类条件这里就是价格本身，
     * 列表里回显"触发于 …（+5.3%）"比只说价格有用。
     */
    val observed: Double,
    val atMs: Long,
    /** 一句人话，例如 "现价 1520.00 元 ≥ 1500.00 元"。 */
    val reason: String,
)


/**
 * 本文件里还剩的时间常数，**全部是产品规则，不是数据新鲜度口径**（新鲜度只看 [Quote.stale]）：
 * - [LONG_TERM_DAYS]：「长期」预警活多久 —— 产品选择（上游 90 天，我们 60 天）。
 * - 交易时段判定不在 UI 里做，统一问 `MarketClock`（见 [isTradingSession]）。
 * 想改"什么算实时"，改数据层的 stale 判定，别在 UI 里加阈值。
 */
const val LONG_TERM_DAYS = 60L


const val MAX_ALERTS = 50

/** 正在占位（启用中且未触发）的预警条数，与 [MAX_ALERTS] 同一口径。 */
fun List<PriceAlert>.activeAlertCount(): Int = count { it.enabled && it.firedAtMs == null }

object AlertEngine {

    /**
     * 收盘后缓冲（分钟）：15:00 收盘后仍判定到 15:05。
     *
     * **这是我们的产品选择，不是交易所规则**——15:00 那根收盘价要过几秒才定稿，
     * 老版本就带着这个缓冲，贸然去掉会让"盯收盘价"的预警在最后几秒漏报。
     * 交易所的角度 15:00 就是收市，所以它必须和 [MarketClock.CLOSE] 分开写。
     */
    const val POST_CLOSE_GRACE_MIN = 5


    fun isTradingSession(
        clock: MarketClock.ClockNow = MarketClock.now(),
        market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    ): Boolean =
        // 口径统一到 MarketClock.canAlert（isLiveQuote + 秒级收盘缓冲 [收盘, 收盘+settleMinutes)）。
        // POST_CLOSE_GRACE_MIN 与 MarketProfile.settleMinutes 默认值同为 5，不要只改一边。
        MarketClock.canAlert(clock, market)

    /**
     * 提示条的**次行**：解释"为什么现在不判定、什么时候恢复"。
     *
     * 刻意不复述短标题（[sessionBlockTitle]）里的「预警不判定」——标题说结论，次行说原因与后续，
     * 两行写同一句话只是浪费一行高度（第一版就是这样，读图后改的）。
     */
    fun sessionBlockNote(clock: MarketClock.ClockNow = MarketClock.now()): String? {
        val state = MarketClock.sessionState(clock)
        return when (state.session) {
            MarketClock.Session.NON_TRADE_DAY ->
                "${clock.date} ${weekdayName(clock.dayOfWeek)}· 非交易日，下一交易日开盘后自动开始判定" +
                    if (clock.daySource == MarketClock.DaySource.WEEKDAY_FALLBACK)
                        "（这天是不是交易日日历还没确认，按「非周末即交易日」近似，确认后会纠正）" else ""

            MarketClock.Session.LUNCH_BREAK -> "11:30–13:00 休市，13:00 开盘后继续判定"
            MarketClock.Session.PRE_OPEN -> "09:15 开始集合竞价，届时自动开始判定"
            MarketClock.Session.CLOSED -> "15:00 已收盘，下一交易日开盘后恢复"
            else -> null
        }
    }

    /** 星期几的中文名（[ClockNow.dayOfWeek] 是 `Calendar` 常量）。 */
    private fun weekdayName(dayOfWeek: Int): String = when (dayOfWeek) {
        java.util.Calendar.MONDAY -> "周一"
        java.util.Calendar.TUESDAY -> "周二"
        java.util.Calendar.WEDNESDAY -> "周三"
        java.util.Calendar.THURSDAY -> "周四"
        java.util.Calendar.FRIDAY -> "周五"
        java.util.Calendar.SATURDAY -> "周六"
        else -> "周日"
    }

    /**
     * 提示条的**短标题**（一行放得下，不带日期）。
     * 完整的"为什么"由 [sessionBlockNote] 给次行——标题里塞 30 个字会被右侧按钮挤成两行。
     */
    fun sessionBlockTitle(clock: MarketClock.ClockNow = MarketClock.now()): String =
        when (MarketClock.sessionState(clock).session) {
            MarketClock.Session.NON_TRADE_DAY -> "今天休市，预警不判定"
            MarketClock.Session.LUNCH_BREAK -> "午间休市，预警暂停判定"
            MarketClock.Session.PRE_OPEN -> "未开盘，预警待命"
            MarketClock.Session.CLOSED -> "已收盘，预警暂停判定"
            else -> "当前不判定"
        }

    /** 允许判定但要标注的情况（集合竞价 / 收盘缓冲）；null 表示不需要额外说明。 */
    fun sessionJudgingHint(clock: MarketClock.ClockNow = MarketClock.now()): String? {
        val state = MarketClock.sessionState(clock)
        return when {
            state.session == MarketClock.Session.CALL_AUCTION ->
                "集合竞价（09:15–09:25）：按集合竞价参考价判定，正式开盘价可能与之不同"

            state.session == MarketClock.Session.AUCTION_GAP ->
                "已停止撮合（09:25–09:30）：按最后一笔参考价判定，开盘时可能跳空"

            state.session == MarketClock.Session.CLOSED && isTradingSession(clock) ->
                "收盘缓冲（15:00–15:0${POST_CLOSE_GRACE_MIN}）：按收盘价做最后一次判定"

            else -> null
        }
    }


    var lastEvalNote: String? = null
        private set

    /**
     * 判定一轮。纯函数：不改入参，只返回本次新触发的预警。
     *
     * 跳过条件（顺序即优先级，日志里也能看出为什么没报）：
     * 停用 → 已触发过 → 已过期 → 非交易时段且要求只在盘中判定 → 没有这只票的行情
     * → 报价不新鲜（骨架 / 超龄）→ 条件未命中。
     */
    fun evaluate(
        alerts: List<PriceAlert>,
        quotes: List<Quote>,
        clock: MarketClock.ClockNow = MarketClock.now(),
        sessionOpen: Boolean = isTradingSession(clock),
    ): List<AlertFiring> = evaluateEx(alerts, quotes, clock, sessionOpen).firings


    data class EvalOutcome(
        val firings: List<AlertFiring> = emptyList(),
        /** 本轮判定时间（= clock.epochMillis）；页面用它显示"上次判定 13:40"。 */
        val judgedAtMs: Long = 0,
        /**
         * 真正参与比较的报价数：新鲜**且可交易**。
         *
         * 停牌 / 无报价（`suspended` 或 `price <= 0`）的票不算在这里 —— 它们永远不可能命中，
         * 算进来会让页面写出「5 只报价已判定」，而其中一只今天根本不能交易。
         */
        val judgedQuotes: Int = 0,
        /** 因陈旧/超龄被跳过的报价数。 */
        val skippedQuotes: Int = 0,

        val skippedTradeless: Int = 0,

        val skippedNoBase: Int = 0,
        /** 非 null 时页面要挂提示条，且本轮不触发任何预警。 */
        val note: String? = null,
        /** [note] 的性质：休市/时段问题 vs 数据源降级。两者文案不能混，见页面分支。 */
        val noteKind: NoteKind = NoteKind.NONE,
        /** 提示条短标题（只有 SESSION 类有；数据源降级用页面里固定的那句）。 */
        val noteTitle: String? = null,
        /** 本轮判定时所处的市场状态中文标签（如「交易中」「非交易日」），给页面顶部那行用。 */
        val sessionLabel: String = "",
        /** 允许判定但要提醒的情况（集合竞价 / 收盘缓冲），null = 无需说明。 */
        val sessionNote: String? = null,
    ) {
        enum class NoteKind { NONE, SESSION, STALE }
    }

    /** 旧 suspended 位只说明报价不宜比较，并不证明停牌。复牌也不能重用停牌前的旧价。 */
    internal fun blockedReason(q: Quote?, status: SecurityStatus?, day: String): String? = when {
        status?.blocksTrading == true -> status.label
        status?.kind == SecurityKind.RESUMED && (q == null || !isResumedQuote(q, day)) -> "等待复牌后成交确认"
        q == null -> null
        q.suspended || !q.price.isFinite() || q.price <= 0.0 -> "无有效报价"
        else -> null
    }

    fun evaluateEx(
        alerts: List<PriceAlert>,
        quotes: List<Quote>,
        clock: MarketClock.ClockNow = MarketClock.now(),
        sessionOpen: Boolean = isTradingSession(clock),
    ): EvalOutcome {
        val nowMs = clock.epochMillis
        val sessionLabel = MarketClock.sessionState(clock).label
        if (alerts.isEmpty() || quotes.isEmpty()) {
            lastEvalNote = null
            return EvalOutcome(judgedAtMs = nowMs, sessionLabel = sessionLabel)
        }
        // 时段闸门放在新鲜度之前：休市时"没有新鲜报价"是正常现象，

        if (!sessionOpen) {
            val note = sessionBlockNote(clock) ?: "当前不在判定时段"
            lastEvalNote = note
            return EvalOutcome(
                judgedAtMs = nowMs,
                note = note,
                noteKind = EvalOutcome.NoteKind.SESSION,
                noteTitle = sessionBlockTitle(clock),
                sessionLabel = sessionLabel,
                sessionNote = sessionJudgingHint(clock),
            )
        }
        // 先把不新鲜的报价筛掉。**判据只有数据层的 `Quote.stale`** —— UI 不再拿
        // `quoteAt` 减当前时间去和自定阈值比（那个阈值已删）：陈旧口径属于数据层，
        // 两边各拍一个常数，迟早出现"页面显示实时价、引擎却拒绝判定"的自相矛盾。
        val fresh = ArrayList<Quote>(quotes.size)
        var skipped = 0
        quotes.forEach { q -> if (q.stale) skipped++ else fresh += q }
        // 同一份过滤结果用于计数与触发。以判定日查证，不以旧行情日期反推当日可交易。
        val comparable = fresh.filter { q ->
            blockedReason(q, SecurityStatusStore.lookup(q.secid, clock.date), clock.date) == null
        }
        val tradeless = fresh.size - comparable.size
        val note = when {
            fresh.isEmpty() -> "数据源降级中，本轮未判定"
            skipped > 0 -> "数据源降级中，$skipped 只标的的报价是缓存快照，本轮跳过它们"
            else -> null
        }
        lastEvalNote = note
        if (fresh.isEmpty()) {
            return EvalOutcome(
                judgedAtMs = nowMs,
                skippedQuotes = skipped,
                note = note,
                noteKind = EvalOutcome.NoteKind.STALE,
                sessionLabel = sessionLabel,
                sessionNote = sessionJudgingHint(clock),
            )
        }

        val bySecid = comparable.associateBy { it.secid }
        val out = ArrayList<AlertFiring>(2)
        var noBase = 0
        alerts.forEach { a ->
            if (!a.enabled || a.fired || a.expiredAt(nowMs)) return@forEach
            if (a.sessionOnly && !sessionOpen) return@forEach
            val q = bySecid[a.secid] ?: return@forEach
            if (!hasBaseFor(a.kind, q)) {
                noBase++
                return@forEach
            }
            val hit = hitOf(a, q) ?: return@forEach
            out += AlertFiring(
                alert = a,
                price = q.price,
                observed = hit.observed,
                atMs = nowMs,
                reason = hit.reason + (limitDownBoardNote(q) ?: ""),
            )
        }
        val noBaseNote = if (noBase > 0) {
            "$noBase 条预警缺少判定依据（无昨收 / 换手 / 成交量），本轮跳过"
        } else null
        val finalNote = listOfNotNull(note, noBaseNote).ifEmpty { null }?.joinToString("；")
        return EvalOutcome(
            firings = out,
            judgedAtMs = nowMs,
            judgedQuotes = fresh.size - tradeless,
            skippedQuotes = skipped,
            skippedTradeless = tradeless,
            skippedNoBase = noBase,
            note = finalNote,
            noteKind = if (finalNote != null) EvalOutcome.NoteKind.STALE else EvalOutcome.NoteKind.NONE,
            sessionLabel = sessionLabel,
            sessionNote = sessionJudgingHint(clock),
        )
    }

    /**
     * 按**每条预警自己所属市场**的时段闸门跑一轮前台判定（1-6，2026-12-28）。
     *
     * 为什么不能统一按 A 股：美股盘中（北京 21:30–04:00）按 A 股口径是「已收盘」→ 页面
     * 不判定、轮询也停 ⇒ 美股预警在前台永远不响。分组口径与后台
     * `AlertCheck.runOnceByMarket` 一致（各组用本市场时钟 + 本市场 sessionOpen 调 [evaluateEx]）。
     * 单市场时直接返回那一组的结果，与旧行为逐字段相同。
     */
    fun evaluateExByMarket(
        alerts: List<PriceAlert>,
        quotes: List<Quote>,
        nowMs: Long = System.currentTimeMillis(),
        marketOf: (String) -> MarketClock.ClockMarket = { MarketClock.ClockMarket.CN },
    ): EvalOutcome {
        if (alerts.isEmpty() || quotes.isEmpty()) {
            lastEvalNote = null
            return EvalOutcome(judgedAtMs = nowMs)
        }
        val byMarket = LinkedHashMap<MarketClock.ClockMarket, MutableList<PriceAlert>>()
        alerts.forEach { a -> byMarket.getOrPut(marketOf(a.secid)) { mutableListOf() } += a }
        val parts = byMarket.map { (market, group) ->
            val clock = MarketClock.at(nowMs, market)
            val ids = group.mapTo(HashSet()) { it.secid }
            market to evaluateEx(group, quotes.filter { it.secid in ids }, clock, isTradingSession(clock, market))
        }
        if (parts.size == 1) return parts[0].second
        val outcomes = parts.map { it.second }
        val firings = outcomes.flatMap { it.firings }
        val judgedAny = outcomes.any { it.judgedQuotes > 0 }
        val allSessionBlocked = outcomes.all { it.noteKind == EvalOutcome.NoteKind.SESSION }
        val stale = outcomes.filter { it.noteKind == EvalOutcome.NoteKind.STALE }
        val note: String?
        val noteKind: EvalOutcome.NoteKind
        when {
            allSessionBlocked -> {
                note = outcomes.mapNotNull { it.note }.distinct().joinToString("；").ifEmpty { null }
                noteKind = EvalOutcome.NoteKind.SESSION
            }
            !judgedAny -> {
                note = outcomes.mapNotNull { it.note }.distinct().joinToString("；").ifEmpty { null }
                noteKind = if (stale.isNotEmpty()) EvalOutcome.NoteKind.STALE else EvalOutcome.NoteKind.NONE
            }
            stale.isNotEmpty() -> {
                note = stale.mapNotNull { it.note }.distinct().joinToString("；").ifEmpty { null }
                noteKind = if (note != null) EvalOutcome.NoteKind.STALE else EvalOutcome.NoteKind.NONE
            }
            else -> { note = null; noteKind = EvalOutcome.NoteKind.NONE }
        }
        lastEvalNote = note
        val labelParts = outcomes.filter { it.judgedQuotes > 0 }.ifEmpty { outcomes }
        return EvalOutcome(
            firings = firings,
            judgedAtMs = nowMs,
            judgedQuotes = outcomes.sumOf { it.judgedQuotes },
            skippedQuotes = outcomes.sumOf { it.skippedQuotes },
            skippedTradeless = outcomes.sumOf { it.skippedTradeless },
            skippedNoBase = outcomes.sumOf { it.skippedNoBase },
            note = note,
            noteKind = noteKind,
            noteTitle = if (allSessionBlocked) outcomes.mapNotNull { it.noteTitle }.distinct().joinToString(" / ").ifEmpty { null } else null,
            sessionLabel = labelParts.map { it.sessionLabel }.filter { it.isNotEmpty() }.distinct().joinToString(" / "),
            sessionNote = (labelParts + outcomes).mapNotNull { it.sessionNote }.distinct().joinToString("；").ifEmpty { null },
        )
    }

    private class Hit(val observed: Double, val reason: String)

    /**
     * 这条预警有没有判定依据（见 [EvalOutcome.skippedNoBase]）。
     *
     * 缺依据 ≠ 条件不满足：前者是"我们没数"，后者是"数够了但没到"。
     * 把它们混成一句"没触发"，等于替数据源撒谎。
     */
    internal fun hasBaseFor(kind: AlertKind, q: Quote): Boolean = when (kind) {
        AlertKind.PRICE_ABOVE, AlertKind.PRICE_BELOW -> q.price > 0.0
        AlertKind.PCT_UP, AlertKind.PCT_DOWN -> q.prevClose > 0.0
        AlertKind.TURNOVER -> q.turnover > 0.0
        AlertKind.VOLUME -> q.volume > 0.0
    }


    internal fun limitDownBoardNote(q: Quote): String? =
        if (q.limitDown > 0 && q.price in 0.0001..(q.limitDown * 1.0001)) "（跌停封板，有价无市）" else null

    private fun hitOf(a: PriceAlert, q: Quote): Hit? = when (a.kind) {
        AlertKind.PRICE_ABOVE -> if (q.price >= a.threshold) {
            Hit(q.price, "现价 ${fmt2(q.price)} 元 ≥ 目标 ${fmt2(a.threshold)} 元")
        } else null

        AlertKind.PRICE_BELOW -> if (q.price <= a.threshold) {
            Hit(q.price, "现价 ${fmt2(q.price)} 元 ≤ 目标 ${fmt2(a.threshold)} 元")
        } else null

        AlertKind.PCT_UP -> if (q.pct >= a.threshold) {
            Hit(q.pct, "今日涨 ${fmt1(q.pct)}%，达到 ${fmt1(a.threshold)}%")
        } else null


        AlertKind.PCT_DOWN -> if (-q.pct >= abs(a.threshold)) {
            Hit(q.pct, "今日跌 ${fmt1(-q.pct)}%，达到 ${fmt1(abs(a.threshold))}%")
        } else null

        AlertKind.TURNOVER -> if (q.turnover >= a.threshold) {
            Hit(q.turnover, "换手 ${fmt1(q.turnover)}%，超过 ${fmt1(a.threshold)}%")
        } else null

        // volume 单位是手：1 万手 = 10000 手。
        AlertKind.VOLUME -> {
            // 手 → 万手走 Units：这个除数以前在 Alerts / AnalystsTechnical 各写一遍。
            val wan = Units.handsToWanHands(q.volume)
            if (wan >= a.threshold) Hit(wan, "成交 ${fmt1(wan)} 万手，超过 ${fmt1(a.threshold)} 万手") else null
        }
    }

    /**
     * 把触发结果写回预警表：命中的那些打上 `firedAtMs` / `firedPrice` 并停用。
     * 返回新列表（不就地改，调用方决定怎么落盘）。
     */
    fun apply(alerts: List<PriceAlert>, firings: List<AlertFiring>): List<PriceAlert> {
        if (firings.isEmpty()) return alerts
        val fired = firings.associateBy { it.alert.id }
        return alerts.map { a ->
            val f = fired[a.id] ?: return@map a
            a.copy(enabled = false, firedAtMs = f.atMs, firedPrice = f.price)
        }
    }

    /** 重新启用：清掉触发痕迹、打开开关、期限顺延到"今日收盘"（否则一条今日有效的预警永远启用不了）。 */
    fun rearm(alert: PriceAlert, nowMs: Long): PriceAlert = alert.copy(
        enabled = true,
        firedAtMs = null,
        firedPrice = null,
        expiresAtMs = alert.expiresAtMs?.let { if (it <= nowMs) PriceAlert.endOfTradingDay(alert.secid, nowMs) else it },
    )
}

/**
 * 预警的本地存储。
 *
 * 文本格式（一行一条，`\t` 分隔）：`id\tsecid\tname\tkind\tthreshold\tenabled\tcreated\tfired\tprice\texpires\tsessionOnly`。
 * 选文本而不是 JSON：三十行就能写完，出问题能直接看、能手工改，和自选本的取舍一致。
 *
 * 键名 `alerts.v2`：老版本根本没有落盘（`AppState.alerts` 是写死的内存列表），
 * 所以不存在需要迁移的 v1 数据，也就不写迁移分支。
 */
object AlertStorage {

    const val KEY = "alerts.v2"

    /** 宿主注入。为 null 时退到自选的 KV（真机两处是同一个 SharedPreferences 文件）。 */
    var kv: WatchlistKvStore? = null

    /** 预览/单测用：不注入任何存储时的兜底，只在内存里活着。 */
    private var memory: String? = null

    /**
     * 外部整份替换（备份恢复 / WebDAV 拉回）之后的通知钩子。
     *
     * 为什么必须和自选一样有一个：`BackupCollector.apply()` 只写存储，而界面用的是
     * `AppState.alerts` 这个内存列表。没有钩子的话，「恢复成功」之后预警页还是旧的，
     * 要杀进程才看到 —— 与自选那条 P0-2 完全同型（那边已经有 `WatchlistStorage.onExternalWrite`）。
     */
    @Volatile
    var onExternalWrite: (() -> Unit)? = null

    /** 由写存储的外部入口（[com.ceres.ui.data.BackupCollector.apply]）调用，让界面重读。 */
    fun notifyExternalWrite() {
        onExternalWrite?.invoke()
    }

    /**
     * 备份恢复：把**盘上**的预警整份换成 [raw]（null/空串 = 清空）。
     *
     * 只动存储，不动内存 —— 内存由 [notifyExternalWrite] 之后的 `AppState.reloadAlertsFromStore()` 重读。
     * 故意不做「合并」：恢复的语义是"变成备份里那一份"，合并会让删掉的预警复活。
     */
    fun replaceFromBackup(raw: String?) {
        val text = raw.orEmpty()
        // **先落盘再写内存**：写盘失败时不污染内存（否则盘上还是旧预警、内存是新预警，
        // 回滚若也失败就会一直错到重启）。以前的顺序是 `memory = text` 在前，
        // 失败后靠回滚把内存复位 —— 回滚失败就没有第二道保险了。
        val s = store() ?: run { memory = text; return }

        // 否则回执会说「预警 N 条已恢复」，而重启后一条都没有（以前 runCatching 把失败咽掉，
        // 加上 apply 侧的读回校验其实是自证，两个缺陷互相掩护 —— 接线审查四.2）。
        s.put(KEY, text)
        memory = text
    }

    /** 备份导出用：当前预警的落盘原文（空列表返回 null，免得备份里出现一个空串段）。 */
    fun encodedOrNull(alerts: List<PriceAlert>): String? {
        if (alerts.isEmpty()) return null
        val text = encode(alerts)
        return text.ifBlank { null }
    }

    private fun store(): WatchlistKvStore? = kv ?: WatchlistStorage.kv

    fun load(): List<PriceAlert> = decode(runCatching { store()?.get(KEY) }.getOrNull() ?: memory)


    fun mergeFired(current: List<PriceAlert>, stored: List<PriceAlert>): List<PriceAlert> {
        if (stored.isEmpty() || current.isEmpty()) return current
        val byId = stored.associateBy { it.id }
        var changed = false
        val out = current.map { a ->
            val s = byId[a.id]
            if (s?.firedAtMs != null && a.firedAtMs == null) {
                changed = true
                a.copy(firedAtMs = s.firedAtMs, firedPrice = s.firedPrice, enabled = false)
            } else {
                a
            }
        }
        return if (changed) out else current
    }

    fun save(alerts: List<PriceAlert>) {
        val text = encode(alerts)
        memory = text
        val s = store() ?: return
        runCatching { s.put(KEY, text) }
    }

    fun encode(alerts: List<PriceAlert>): String = alerts.joinToString("\n") { a ->
        listOf(
            a.id,
            a.secid,
            a.name.replace('\t', ' '),
            a.kind.name,
            fmt2(a.threshold),
            if (a.enabled) "1" else "0",
            a.createdAtMs.toString(),
            a.firedAtMs?.toString() ?: "",
            a.firedPrice?.let { fmt2(it) } ?: "",
            a.expiresAtMs?.toString() ?: "",
            if (a.sessionOnly) "1" else "0",
        ).joinToString("\t")
    }

    fun decode(raw: String?): List<PriceAlert> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < 5) return@mapNotNull null
            val kind = AlertKind.entries.firstOrNull { it.name == f[3] } ?: return@mapNotNull null
            val threshold = FastDouble.parse(f[4]) ?: return@mapNotNull null
            val secid = f[1].trim()
            if (secid.isEmpty()) return@mapNotNull null
            PriceAlert(
                id = f[0].ifBlank { PriceAlert.newId(secid, kind, threshold, 0L) },
                secid = secid,
                name = f[2].ifBlank { secid },
                kind = kind,
                threshold = threshold,
                enabled = f.getOrNull(5) != "0",
                createdAtMs = f.getOrNull(6)?.toLongOrNull() ?: 0L,
                firedAtMs = f.getOrNull(7)?.toLongOrNull(),
                firedPrice = FastDouble.parse(f.getOrNull(8)),
                expiresAtMs = f.getOrNull(9)?.toLongOrNull(),
                sessionOnly = f.getOrNull(10) != "0",
            )
        }.toList()
    }
}

/**
 * 预览/样张用的一组预警（真机不读它：`AppState` 从 [AlertStorage] 载入）。
 *
 * 时间戳都相对"现在"生成：写死的绝对时间会在截图里显示成 2023 年，
 * 一眼假（上一版就踩过，被截图审出来过）。
 */
internal val sampleAlerts: List<PriceAlert>
    get() {
        val now = System.currentTimeMillis()
        val hour = 60L * 60 * 1000
        return listOf(
            PriceAlert("a1", "1.600519", "贵州茅台", AlertKind.PRICE_ABOVE, 1500.0, createdAtMs = now - 30 * hour),
            // 已触发的样例必须同时 enabled=false：引擎命中时会一并停用它（`apply`），
            // 样例若只写 firedAtMs 不写 enabled，页面上就出现"待触发 3 条 / 已启用 4 条"
            // 这种只有旧版本遗留数据才该有的分裂（那条假数据也顺便成了 A3 的活例）。
            PriceAlert(
                "a2", "0.300750", "宁德时代", AlertKind.PRICE_BELOW, 260.0, enabled = false,
                createdAtMs = now - 26 * hour, firedAtMs = now - 2 * hour, firedPrice = 258.4,
            ),
            PriceAlert("a3", "1.688981", "中芯国际", AlertKind.PCT_UP, 5.0, createdAtMs = now - 20 * hour),
            PriceAlert("a4", "0.002594", "比亚迪", AlertKind.TURNOVER, 8.0, enabled = false, createdAtMs = now - 8 * hour),
            PriceAlert("a5", "1.601899", "紫金矿业", AlertKind.PCT_DOWN, 3.0, createdAtMs = now - 4 * hour),
        )
    }
