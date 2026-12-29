package com.ceres.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import com.ceres.data.getOrNull
import com.ceres.data.toMarketMode
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext


object PollPolicy {
    private const val IDLE_RECHECK_MS = 60_000L
    private const val MISS_RETRY_BASE_MS = 20_000L
    private const val MISS_RETRY_MAX_MS = 300_000L
    private const val MAX_SHIFT = 4

    // 盘前仅在本市场首个事件前五分钟预热。停表时只查时钟，不重新加载。
    private fun period(userSeconds: Int, session: MarketClock.Session, untilOpen: Int?): Int = when {
        userSeconds <= 0 -> 0
        session == MarketClock.Session.TRADING -> userSeconds
        session == MarketClock.Session.PRE_OPEN && untilOpen != null && untilOpen in 1..5 -> 60
        session == MarketClock.Session.CALL_AUCTION || session == MarketClock.Session.AUCTION_GAP -> 20
        else -> 0
    }



    fun effectivePeriod(userSeconds: Int, st: MarketClock.SessionState): Int =
        period(userSeconds, st.session, st.minutesToNextEvent)


    fun effectivePeriod(
        userSeconds: Int,
        st: MarketClock.SessionState,
        dataset: com.ceres.data.perf.DayPolicy.Dataset?,
        market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    ): Int = withDayPolicy(
        effectivePeriod(userSeconds, st),
        dataset,
        userSeconds,
        st.session,
        st.clock.minutes,
        market,
    )

    private fun withDayPolicy(
        seconds: Int,
        dataset: com.ceres.data.perf.DayPolicy.Dataset?,
        userSeconds: Int,
        session: MarketClock.Session,
        minutes: Int,
        market: MarketClock.ClockMarket,
    ): Int {
        if (dataset == null || seconds <= 0 || session != MarketClock.Session.TRADING) return seconds
        val policy = runCatching {
            com.ceres.data.perf.DayPolicy.refreshSecondsFor(
                dataset, userSeconds, session, minutes, market = market.toMarketMode(),
            )
        }.getOrNull() ?: return seconds
        // 0 = 该数据集「不轮询」（BARS 靠 BarsGate、SCREEN/BOND 按需）——照办，不能当"没意见"回落成 userSeconds。
        if (policy <= 0) return 0
        return minOf(seconds, policy)
    }

    /**
     * 纯函数版（探针用）：给定 session 与"当天第几分钟"，不依赖真实时钟就能算档位。
     * 探针要在一天里任意时刻取样跑 30 秒窗口，不能等真到 11:30，所以把时钟参数拆出来。
     */
    fun effectivePeriod(userSeconds: Int, session: MarketClock.Session, minutes: Int): Int {
        return period(userSeconds, session, MarketClock.AUCTION_OPEN - minutes)
    }



    fun missRetryMs(streak: Int): Long =
        if (streak <= 0) 0L else (MISS_RETRY_BASE_MS shl (streak - 1).coerceIn(0, MAX_SHIFT))
            .coerceAtMost(MISS_RETRY_MAX_MS)

    fun waitMs(effSeconds: Int, st: MarketClock.SessionState): Long {
        val secOfMinute = st.clock.hhmmss.takeLast(2).toIntOrNull() ?: 0
        val toBoundary = st.minutesToNextEvent?.let { (it * 60L - secOfMinute) * 1000L }?.coerceAtLeast(200L)
        if (effSeconds <= 0) return minOf(toBoundary ?: IDLE_RECHECK_MS, IDLE_RECHECK_MS)
        val byPeriod = effSeconds * 1000L
        return minOf(byPeriod, toBoundary ?: byPeriod)
    }

    fun nextWaitMs(eff: Int, st: MarketClock.SessionState, misses: Int): Long =
        if (eff <= 0 && misses in 1..2) minOf(waitMs(eff, st), missRetryMs(misses)) else waitMs(eff, st)
}

/**
 * 页面是否在前台可见（Android 切后台/锁屏后停发请求，上游 `useLiveQuotes` 就是这么做的）。
 *
 * 两道保险：
 * 1. 离屏预览（:preview 的 `ImageComposeScene`）里没人 provide `LocalLifecycleOwner`，它的默认值是
 *    `error(...)` —— 所以读取处一律 `runCatching { }.getOrNull()`（见调用点注释）；
 * 2. 桌面渲染里即使有 owner 也永远不会走到 RESUMED，所以用"**见过 RESUMED 之后才算数**"的判据：
 *    没见过（或拿不到 owner）就一律当可见，避免把预览卡成空白。
 */
private class VisibilityGate {
    private var sawResumed = false

    fun isVisible(owner: Lifecycle?): Boolean {
        if (owner == null) return true
        val state = runCatching { owner.currentState }.getOrNull() ?: return true
        if (state.isAtLeast(Lifecycle.State.RESUMED)) {
            sawResumed = true
            return true
        }
        return !sawResumed
    }
}

/**
 * Fire-and-keep data loading for a composable. Re-runs when [key] changes, keeps the previous value
 * while the new one is in flight (so lists don't flash empty), and never throws: a failure leaves
 * the last good value in place.
 *
 * [refreshSeconds] > 0 turns it into a polling source. The poll is deliberately cheap: the data
 * layer answers from its LRU/disk cache immediately (stale-while-revalidate), so a 3-second poll on
 * a visible list costs one in-flight request at most.
 */
@Composable
fun <T> rememberData(
    key: Any?,
    initial: T,
    refreshSeconds: Int = 0,
    /**
     * 这一份数据属于哪个数据集（自选 = QUOTES、分时 = TRENDS、K 线 = BARS…）。
     * 给了才会受「今日策略」约束；null ＝ 只吃 [PollPolicy] 的时段表（老行为）。
     */
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,

    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    block: suspend () -> Result<T>,
): T {
    var value by remember(key) { mutableStateOf(initial) }
    val period = if (refreshSeconds > 0) refreshSeconds else 0
    val gate = remember(key) { VisibilityGate() }
    // 离屏预览（:preview 的 ImageComposeScene）里没人 provide LocalLifecycleOwner，
    // 而它的默认值就是 `error(...)`——直接读会让整条出图链路崩掉（2026-11-22 实测）。
    // 读失败按 null 处理：VisibilityGate 对 null 一律当"可见"，真机行为不变。
    val owner = runCatching { LocalLifecycleOwner.current }.getOrNull()
    val latestBlock by androidx.compose.runtime.rememberUpdatedState(block)
    LaunchedEffect(key, period, dataset, market) {
        var first = true
        var missStreak = 0
        while (true) {
            if (!gate.isVisible(owner?.lifecycle)) {
                // 后台/锁屏：不发请求，但保持循环——回到前台立刻恢复，不用等重组
                delay(2_000L)
                continue
            }
            val st = MarketClock.sessionState(market)
            // 变化率反馈（调度引擎 ⑤）：连续若干轮"值没变"就把这条数据集的间隔放长，

            val eff = cadenceAdjusted(PollPolicy.effectivePeriod(period, st, dataset, market), dataset, market)
            if (eff > 0 || first || missStreak in 1..2) {
                when (val result = withContext(Dispatchers.IO) { latestBlock() }) {
                    is Result.Ok -> {
                        if (result.value != null) value = result.value
                        missStreak = 0
                    }
                    is Result.Err -> missStreak++
                }
                // 冷启动缓冲（2026-12-23）：首屏首轮取数结算即算"就绪"（成功或失败都算 —— 失败
                // 也不能让开屏一直挡着）。开屏浮层的 isReady 读的就是这个信号。
                if (first) {
                    com.ceres.data.perf.StartupSignal.markReady(if (missStreak == 0) "load" else "load-err")
                }
                first = false
            }
            // 盘外失败只补两次；无关脉冲不能跳过退避或提前打破预热档位。
            val sleep = PollPolicy.nextWaitMs(eff, st, missStreak)
            if (eff > 0 && st.session == MarketClock.Session.TRADING) {
                val seen = com.ceres.data.DataPulse.tick.value
                withTimeoutOrNull(sleep) {
                    // **作用域过滤**（T5，对标上游 `revalidatePath` 的作用域失效）：
                    // 只对自己这个数据集（且与自己这几只票有关）的脉冲醒来。
                    // 以前任何源成功都推一次 —— 于是同屏 5 个页面一起重取，缓存再热也是五次重组。
                    com.ceres.data.DataPulse.tick.first {
                        it != seen && (dataset == null || com.ceres.data.DataPulse.datasetMatches(dataset.name))
                    }
                }
            } else {
                delay(sleep)
            }
        }
    }
    return value
}

/** Same as [rememberData] but reads the poll interval from the user's settings. */
@Composable
fun <T> rememberLiveData(
    key: Any?,
    initial: T,
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    block: suspend () -> Result<T>,
): T = rememberData(key, initial, DisplayPrefs.quoteRefreshSeconds, dataset, market, block)

/**
 * 三态版 [rememberLiveData]：除了数值，还把「是不是首载中」与「最后一次失败原因」交出来。
 *
 * 为什么要有它：`rememberLiveData` 只回值，调用方无法区分「确实没有这条数据」与「网络/源失败」——
 * 全屏图表的空态因此把断网说成「K 线确实为空，可能是停牌退市」，且没有重试入口（c-2）。
 * 有了 [DataState.error] 就能把「取不到」与「为空」分开写，并给一个真的会重取的按钮。
 */
@Composable
fun <T> rememberLiveDataState(
    key: Any?,
    initial: T,
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    block: suspend () -> Result<T>,
): DataState<T> = rememberDataState(key, initial, DisplayPrefs.quoteRefreshSeconds, dataset, market, block)


@Composable
fun <T> rememberDataWithError(
    key: Any?,
    initial: T,
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,
    block: suspend () -> Result<T>,
): Pair<T, String?> {
    var value by remember(key) { mutableStateOf(initial) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, dataset) {
        var first = true
        while (true) {
            val seen = com.ceres.data.DataPulse.tick.value
            val r = withContext(Dispatchers.IO) { block() }
            when (r) {
                is Result.Ok -> {
                    value = r.value
                    error = null
                }
                is Result.Err -> error = r.message
            }
            if (first) {
                com.ceres.data.perf.StartupSignal.markReady(if (r is Result.Ok) "load" else "load-err")
                first = false
            }
            // 只等"与自己这个数据集有关"的脉冲；`dataset == null` 时退化成"任何脉冲都醒"（老行为）
            com.ceres.data.DataPulse.tick.first {
                it != seen && (dataset == null || com.ceres.data.DataPulse.datasetMatches(dataset.name))
            }
        }
    }
    return value to error
}

/**
 * 多数据集版 [rememberDataWithError]：一页的数据同时关乎**几个**数据集时用它。
 *
 * 为什么需要（2026-12-24，热力图）：热力图的数据既是 `BOARDS`（板块目录，在 `inDataset("BOARDS")`
 * 里取）又是 `QUOTES`（成分股行情）。旧调用点没有 `dataset` 参数 → "任何脉冲都醒"：交易时段
 * 60s 窗口一过，**任何**无关页面的成功都会把它叫醒，再触发一轮 **1 + 48 个请求**。
 * 现在只认列出来的这几个数据集；集合为空 = 老行为（任何脉冲都醒），由调用方显式表达。
 */
@Composable
fun <T> rememberDataWithError(
    key: Any?,
    initial: T,
    datasets: Collection<com.ceres.data.perf.DayPolicy.Dataset>,
    block: suspend () -> Result<T>,
): Pair<T, String?> {
    var value by remember(key) { mutableStateOf(initial) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, datasets.toList()) {
        var first = true
        while (true) {
            val seen = com.ceres.data.DataPulse.tick.value
            val r = withContext(Dispatchers.IO) { block() }
            when (r) {
                is Result.Ok -> {
                    value = r.value
                    error = null
                }
                is Result.Err -> error = r.message
            }
            if (first) {
                com.ceres.data.perf.StartupSignal.markReady(if (r is Result.Ok) "load" else "load-err")
                first = false
            }
            com.ceres.data.DataPulse.tick.first {
                it != seen && (datasets.isEmpty() || datasets.any { d -> com.ceres.data.DataPulse.datasetMatches(d.name) })
            }
        }
    }
    return value to error
}

/**
 * 「加载中 / 有数据 / 失败」三态齐备的取数结果。
 *
 * 为什么需要它：`rememberData` 只返回一个值，调用方无从区分「还没到」和「取不到」——
 * 板块页因此出现过「成分股 · 加载中」与「数据源暂不可用」同屏共存，真失败时"加载中"永不消失。
 * [value] 仍是"上一次的好值"（失败不闪空），[loading] 只在**首次**没有数据时为 true，
 * [error] 是最后一次失败的原因（成功后清空）。
 */
data class DataState<T>(val value: T, val loading: Boolean, val error: String?)

/** 三态版 [rememberData]：轮询模式下失败不清空 [DataState.value]。 */
@Composable
fun <T> rememberDataState(
    key: Any?,
    initial: T,
    refreshSeconds: Int = 0,
    /** 同 [rememberData]：只有知道数据集时才受「今日策略」约束，null ＝ 老行为。 */
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    block: suspend () -> Result<T>,
): DataState<T> {
    var value by remember(key) { mutableStateOf(initial) }
    var loadedOnce by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val period = if (refreshSeconds > 0) refreshSeconds else 0
    val gate = remember(key) { VisibilityGate() }
    // 离屏预览（:preview 的 ImageComposeScene）里没人 provide LocalLifecycleOwner，
    // 而它的默认值就是 `error(...)`——直接读会让整条出图链路崩掉（2026-11-22 实测）。
    // 读失败按 null 处理：VisibilityGate 对 null 一律当"可见"，真机行为不变。
    val owner = runCatching { LocalLifecycleOwner.current }.getOrNull()
    val latestBlock by androidx.compose.runtime.rememberUpdatedState(block)
    LaunchedEffect(key, period, dataset, market) {
        var first = true
        var missStreak = 0
        while (true) {
            if (!gate.isVisible(owner?.lifecycle)) {
                delay(2_000L)
                continue
            }
            val st = MarketClock.sessionState(market)
            val eff = cadenceAdjusted(PollPolicy.effectivePeriod(period, st, dataset, market), dataset, market)
            if (eff > 0 || first || missStreak in 1..2) {
                val r = withContext(Dispatchers.IO) { latestBlock() }
                when (r) {
                    is Result.Ok -> {
                        value = r.value
                        loadedOnce = true
                        error = null
                        missStreak = 0
                    }
                    is Result.Err -> {
                        error = r.message.ifBlank { "数据源暂不可达" }
                        missStreak++
                    }
                }
                if (first) {
                    com.ceres.data.perf.StartupSignal.markReady(if (r is Result.Ok) "load" else "load-err")
                }
                first = false
            }
            // 盘外失败只补两次；无关脉冲不能跳过退避或提前打破预热档位。
            val sleep = PollPolicy.nextWaitMs(eff, st, missStreak)
            if (eff > 0 && st.session == MarketClock.Session.TRADING) {
                // 与 rememberData 同一语义：脉冲来了就提前醒（数据层刚补到东西），否则等满这一轮。
                // 缺数据时也醒（`retryMs > 0`），否则"数据层补到了"这条信号永远叫不醒这一屏。
                val seen = com.ceres.data.DataPulse.tick.value
                withTimeoutOrNull(sleep) {
                    com.ceres.data.DataPulse.tick.first {
                        it != seen && (dataset == null || com.ceres.data.DataPulse.datasetMatches(dataset.name))
                    }
                }
            } else {
                delay(sleep)
            }
        }
    }
    return DataState(value, loading = !loadedOnce, error = error)
}

/**
 * 把 `PollPolicy` 算出的秒数按 [com.ceres.data.perf.Cadence] 的倍率放慢。
 *
 * 放在 UI 的轮询循环里而不是 `PollPolicy` 内部，是因为倍率是**运行期统计**、不是纯函数：
 * `PollPolicy` 的所有重载都被探针按"给定时钟/时段"直接断言（纯函数才好测），
 * 把有状态的统计塞进去会让那些断言结果随进程历史漂移。这里做一层组合，纯函数保持纯粹。
 */
private fun cadenceAdjusted(
    base: Int,
    dataset: com.ceres.data.perf.DayPolicy.Dataset?,
    market: MarketClock.ClockMarket,
): Int = if (dataset == null || base <= 0) {
    base
} else {
    com.ceres.data.perf.Cadence.periodFor(dataset.name, market.name, base)
}
