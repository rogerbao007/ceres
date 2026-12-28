package com.ceres.ui.data

import com.ceres.data.Quote
import com.ceres.data.clock.MarketClock
import com.ceres.ui.AlertEngine
import com.ceres.ui.AlertFiring
import com.ceres.ui.PriceAlert

/**
 * 后台预警检查的**纯函数内核**：Worker 只负责取数与落盘，判定全部在这里。
 *
 * 为什么拆成纯函数：`androidx.work` 的 Worker 在离屏环境里跑不起来（没有真实调度器），
 * 而"该不该报警"是这个功能唯一容易错的地方。把判定提出来以后，
 * `AlertWorkerProbe` 能用假报价离线断言命中/去重/时段闸门。
 *
 * 与前台页面共用同一套 `AlertEngine`：两条路径的判断规则不可能分叉
 * （前台 `AlertsScreen` 每次行情轮询调 `evaluateEx`；后台 Worker 每 15 分钟调这里）。
 */
object AlertCheck {

    /** Android 宿主注入，只等待本地证据恢复，绝不等待网络。离线预览不需要装宿主。 */
    @Volatile
    var awaitStatusRestore: suspend () -> Unit = {}

    /** 由已有行情轮询投递，实际批量请求和退让归宿主/数据层；不因状态变更而轮询。 */
    @Volatile
    var requestStatusRefresh: () -> Unit = {}

    /**
     * @param skipped 因为时间/数据原因没参与的条数（停牌、陈旧、无行情）
     * @param judged  真正比对过报价的条数（=0 表示这一轮什么都没判，不该写"上次检查"）
     */
    data class Outcome(
        val alerts: List<PriceAlert>,
        val firings: List<AlertFiring> = emptyList(),
        val judged: Int = 0,
        val skipped: Int = 0,
        val note: String? = null,
    ) {
        val changed: Boolean get() = firings.isNotEmpty()
    }


    fun runOnce(
        alerts: List<PriceAlert>,
        quotes: List<Quote>,
        clock: MarketClock.ClockNow = MarketClock.now(),
        sessionOpen: Boolean = AlertEngine.isTradingSession(clock),
    ): Outcome {
        if (alerts.isEmpty()) return Outcome(alerts, note = "没有预警")
        if (quotes.isEmpty()) return Outcome(alerts, note = "这一轮没取到行情")

        val result = AlertEngine.evaluateEx(alerts, quotes, clock, sessionOpen)
        if (result.firings.isEmpty()) {
            return Outcome(
                alerts = alerts,
                judged = result.judgedQuotes,
                skipped = result.skippedQuotes + result.skippedTradeless,
                note = result.note,
            )
        }
        // 命中即写回：与前台 `applyAlertFirings` 走同一个 `AlertEngine.apply`，
        // 所以"一条只报一次"的语义只有一处实现。
        val updated = AlertEngine.apply(alerts, result.firings)
        return Outcome(
            alerts = updated,
            firings = result.firings,
            judged = result.judgedQuotes,
            skipped = result.skippedQuotes + result.skippedTradeless,
            note = result.note,
        )
    }

    /**
     * 后台一次检查要取哪些票的行情：只要**还有可能触发**的那几条。
     * 已停用/已触发/已过期的不用取（省流量，也避免把额度花在永远不会响的票上）。
     */
    fun secidsToWatch(alerts: List<PriceAlert>, nowMs: Long): List<String> = alerts
        .asSequence()
        .filter { it.enabled && it.firedAtMs == null }
        .filter { it.expiresAtMs == null || it.expiresAtMs > nowMs }
        .map { it.secid }
        .distinct()
        .toList()

    /**
     * 按**每条预警自己所属市场**的时段闸门跑一轮（后台 Worker 用这个）。
     *
     * 为什么不能像前台那样统一用 A 股时钟：主线程的预警页是"人在看"，跨市场统一按 A 股算
     * 顶多让非 A 股那几条早/晚判一会儿；而**后台**是唯一能在美股时段发通知的通道，
     * 用它一套 A 股时段表等于「美股 21:30–04:00 一条都不判」——恰好把功能最需要的时间全错过。
     *
     * 分组后各组独立判定、各自写回，合并时保持入参顺序；去重语义不变（同一条只在一个分组里、
     * 命中即 `firedAtMs` + `enabled=false`），所以"一生一次"仍然成立。
     */
    fun runOnceByMarket(
        alerts: List<PriceAlert>,
        quotes: List<Quote>,
        nowMs: Long = System.currentTimeMillis(),
        marketOf: (String) -> MarketClock.ClockMarket = { MarketClock.ClockMarket.CN },
    ): Outcome {
        if (alerts.isEmpty()) return Outcome(alerts, note = "没有预警")
        if (quotes.isEmpty()) return Outcome(alerts, note = "这一轮没取到行情")

        val byMarket = LinkedHashMap<MarketClock.ClockMarket, MutableList<PriceAlert>>()
        alerts.forEach { a -> byMarket.getOrPut(marketOf(a.secid)) { mutableListOf() } += a }

        val updatedById = LinkedHashMap<String, PriceAlert>()
        val firings = ArrayList<AlertFiring>(2)
        var judged = 0
        var skipped = 0
        val notes = LinkedHashSet<String>()
        byMarket.forEach { (market, group) ->
            val clock = MarketClock.at(nowMs, market)
            val secids = group.mapTo(HashSet()) { it.secid }
            val one = runOnce(
                alerts = group,
                quotes = quotes.filter { it.secid in secids },
                clock = clock,
                sessionOpen = AlertEngine.isTradingSession(clock, market),
            )
            one.alerts.forEach { updatedById[it.id] = it }
            firings += one.firings
            judged += one.judged
            skipped += one.skipped
            one.note?.let { notes += it }
        }
        // 保持入参顺序：分组只是为了各用各的时段表，不许把列表顺序也改了。
        val merged = alerts.map { updatedById[it.id] ?: it }
        return Outcome(
            alerts = merged,
            firings = firings,
            judged = judged,
            skipped = skipped,
            note = notes.ifEmpty { null }?.joinToString("；"),
        )
    }
}
