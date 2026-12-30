package com.ceres.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import com.ceres.data.getOrNull
import com.ceres.data.toMarketMode
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume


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
/** A-01 尾巴：market 页自实现的 rememberDataWithRetry 复用同一个闸门（见 MarketScreen.kt）。 */
internal class VisibilityGate {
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

    /**
     * A-01：看不见时**挂起**（订阅 lifecycle 事件），不再每 2 秒醒一次轮询。
     * 回前台（RESUMED）即返回；owner 为 null（离屏预览）/读状态抛异常/加观察者失败 → 视为可见直接返回
     * （绝不死等：桌面渲染永远到不了 RESUMED，预览不能被卡成空白）。取消时摘掉观察者。
     */
    suspend fun awaitVisible(owner: Lifecycle?) {
        if (owner == null || isVisible(owner)) return
        suspendCancellableCoroutine<Unit> { cont ->
            val obs = object : LifecycleEventObserver {
                override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                    if (cont.isActive && isVisible(owner)) {
                        runCatching { owner.removeObserver(this) }
                        cont.resume(Unit)
                    }
                }
            }
            if (runCatching { owner.addObserver(obs) }.isFailure) {
                if (cont.isActive) cont.resume(Unit)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation { runCatching { owner.removeObserver(obs) } }
            // addObserver 会同步补发当前状态的事件；再查一次兜底（期间已回到 RESUMED）
            if (cont.isActive && isVisible(owner)) {
                runCatching { owner.removeObserver(obs) }
                cont.resume(Unit)
            }
        }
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
    /**
     * A 方案（页面保活）的稳定键：非空才参与「离开再回来首帧不重取」。
     * 必须稳定、含市场与类别/标的、**不含** retryTick/size；null = 老行为（每次重建都取一次）。
     */
    retainKey: String? = null,
    block: suspend () -> Result<T>,
): T {
    val pageGate = LocalPageGate.current
    val rk = retainKey?.takeIf { PageRetain.enabled }
    // 回页首帧：只有「数据晚于最近收盘且市场不在动」才拿保活值当初值并跳过首轮取数
    val retained = remember(rk) {
        if (rk == null) null else PageRetain.getWithTime(rk)?.takeIf { (_, at) ->
            shouldSkipFirstFetch(true, market, at, PageRetain.now())
        }
    }
    @Suppress("UNCHECKED_CAST")
    var value by remember(key, rk) { mutableStateOf(if (retained != null) retained.first as T else initial) }
    // 本组合生命周期的首轮是否已消费（skip 只许用一次；首轮无论 skip 还是 fetch 都置 true —— B-1）
    val skipConsumed = remember(rk) { booleanArrayOf(false) }
    val period = if (refreshSeconds > 0) refreshSeconds else 0
    val gate = remember(key) { VisibilityGate() }
    // 离屏预览（:preview 的 ImageComposeScene）里没人 provide LocalLifecycleOwner，
    // 而它的默认值就是 `error(...)`——直接读会让整条出图链路崩掉（2026-11-22 实测）。
    // 读失败按 null 处理：VisibilityGate 对 null 一律当"可见"，真机行为不变。
    val owner = runCatching { LocalLifecycleOwner.current }.getOrNull()
    val latestBlock by androidx.compose.runtime.rememberUpdatedState(block)
    LaunchedEffect(key, period, dataset, market, rk) {
        var first = true
        var missStreak = 0
        while (true) {
            if (pageGate?.active == false || !gate.isVisible(owner?.lifecycle)) {
                // A-01 唤醒式等待（不再每 2s 醒来轮询）：
                // 被保活的隐藏 tab 挂起在 gate 上（切回 tab 即醒）；后台/锁屏挂起在 lifecycle 事件上（回前台即醒）。
                // pageGate == null（非 tab 路由/预览/探针）视为可见，直接放行。
                awaitPageActive(pageGate)
                gate.awaitVisible(owner?.lifecycle)
            }
            val st = MarketClock.sessionState(market)
            // 变化率反馈（调度引擎 ⑤）：连续若干轮"值没变"就把这条数据集的间隔放长，

            val eff = cadenceAdjusted(PollPolicy.effectivePeriod(period, st, dataset, market), dataset, market)
            if (first && rk != null && !skipConsumed[0] && retained != null) {
                // 回页首帧：保活值已晚于最近收盘、市场不在动 → 不取数（A 方案）
                skipConsumed[0] = true
                first = false
                com.ceres.data.perf.StartupSignal.markReady("load-retained")
            } else if (eff > 0 || first || missStreak in 1..2) {
                val epochAt = PageRetain.epoch
                val result = withContext(Dispatchers.IO) { latestBlock() }
                when (result) {
                    is Result.Ok -> {
                        if (result.value != null) value = result.value
                        missStreak = 0
                        if (rk != null && PageRetain.epoch == epochAt) PageRetain.put(rk, result.value, PageRetain.now())
                    }
                    is Result.Err -> missStreak++
                }
                // 冷启动缓冲（2026-12-23）：首屏首轮取数结算即算"就绪"（成功或失败都算 —— 失败
                // 也不能让开屏一直挡着）。开屏浮层的 isReady 读的就是这个信号。
                if (first) {
                    com.ceres.data.perf.StartupSignal.markReady(if (missStreak == 0) "load" else "load-err")
                    first = false
                    skipConsumed[0] = true
                }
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
    retainKey: String? = null,
    block: suspend () -> Result<T>,
): T = rememberData(key, initial, DisplayPrefs.quoteRefreshSeconds, dataset, market, retainKey, block)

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
    retainKey: String? = null,
    block: suspend () -> Result<T>,
): DataState<T> = rememberDataState(key, initial, DisplayPrefs.quoteRefreshSeconds, dataset, market, retainKey, block)


@Composable
fun <T> rememberDataWithError(
    key: Any?,
    initial: T,
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,
    block: suspend () -> Result<T>,
): Pair<T, String?> {
    val pageGate = LocalPageGate.current
    var value by remember(key) { mutableStateOf(initial) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, dataset) {
        var first = true
        while (true) {
            // A-01：隐藏 tab 挂起等待（null 视为可见，不死等）
            awaitPageActive(pageGate)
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
    val pageGate = LocalPageGate.current
    var value by remember(key) { mutableStateOf(initial) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key, datasets.toList()) {
        var first = true
        while (true) {
            // A-01：隐藏 tab 挂起等待（null 视为可见，不死等）
            awaitPageActive(pageGate)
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
 *
 * [stale]（A-02 保活页旧数据契约）：被 [TabKeepAlive] 保活隐藏 / 切后台后回到前台，
 * 在恢复后的首轮刷新**成功**之前为 true —— 此时 [value] 是离开前的旧值，调用方必须同屏标陈旧
 * 或数据时间，不能把旧值当新值展示。盘外本轮不重取（旧值就是收盘后的当前值）时不标；Err 时保持 true。
 */
data class DataState<T>(
    val value: T,
    val loading: Boolean,
    val error: String?,
    val stale: Boolean = false,
)

/** 三态版 [rememberData]：轮询模式下失败不清空 [DataState.value]。 */
@Composable
fun <T> rememberDataState(
    key: Any?,
    initial: T,
    refreshSeconds: Int = 0,
    /** 同 [rememberData]：只有知道数据集时才受「今日策略」约束，null ＝ 老行为。 */
    dataset: com.ceres.data.perf.DayPolicy.Dataset? = null,
    market: MarketClock.ClockMarket = MarketClock.ClockMarket.CN,
    /** 同 [rememberData]：A 方案保活键；null = 老行为。 */
    retainKey: String? = null,
    block: suspend () -> Result<T>,
): DataState<T> {
    val pageGate = LocalPageGate.current
    val rk = retainKey?.takeIf { PageRetain.enabled }
    val retained = remember(rk) {
        if (rk == null) null else PageRetain.getWithTime(rk)?.takeIf { (_, at) ->
            shouldSkipFirstFetch(true, market, at, PageRetain.now())
        }
    }
    @Suppress("UNCHECKED_CAST")
    var value by remember(key, rk) { mutableStateOf(if (retained != null) retained.first as T else initial) }
    // 保活命中时首帧就有值：不算 loading（H4）
    var loadedOnce by remember(key, rk) { mutableStateOf(retained != null) }
    var error by remember(key, rk) { mutableStateOf<String?>(null) }
    // A-02：保活/后台回来后的旧值标记（见 DataState.stale 注释）
    var stale by remember(key, rk) { mutableStateOf(false) }
    val skipConsumed = remember(rk) { booleanArrayOf(false) }
    val period = if (refreshSeconds > 0) refreshSeconds else 0
    val gate = remember(key) { VisibilityGate() }
    // 离屏预览（:preview 的 ImageComposeScene）里没人 provide LocalLifecycleOwner，
    // 而它的默认值就是 `error(...)`——直接读会让整条出图链路崩掉（2026-11-22 实测）。
    // 读失败按 null 处理：VisibilityGate 对 null 一律当"可见"，真机行为不变。
    val owner = runCatching { LocalLifecycleOwner.current }.getOrNull()
    val latestBlock by androidx.compose.runtime.rememberUpdatedState(block)
    LaunchedEffect(key, period, dataset, market, rk) {
        var first = true
        var missStreak = 0
        while (true) {
            var resumed = false
            if (pageGate?.active == false || !gate.isVisible(owner?.lifecycle)) {
                // A-01 唤醒式等待（同 rememberData）
                awaitPageActive(pageGate)
                gate.awaitVisible(owner?.lifecycle)
                resumed = true
            }
            val st = MarketClock.sessionState(market)
            val eff = cadenceAdjusted(PollPolicy.effectivePeriod(period, st, dataset, market), dataset, market)
            val skipRetained = first && rk != null && !skipConsumed[0] && retained != null
            if (resumed) {
                // 回页旧值：本轮真的会重取（交易档/首轮/缺数据重试）才标陈旧，直到 Ok 才清；
                // 盘外不重取时旧值就是当前值，不标（否则「正在刷新」是假话）。
                stale = resumedStale(skipRetained, eff, first, missStreak)
            }
            if (skipRetained) {
                skipConsumed[0] = true
                first = false
                com.ceres.data.perf.StartupSignal.markReady("load-retained")
            } else if (eff > 0 || first || missStreak in 1..2) {
                val epochAt = PageRetain.epoch
                val r = withContext(Dispatchers.IO) { latestBlock() }
                when (r) {
                    is Result.Ok -> {
                        value = r.value
                        loadedOnce = true
                        error = null
                        stale = false
                        missStreak = 0
                        if (rk != null && PageRetain.epoch == epochAt) PageRetain.put(rk, r.value, PageRetain.now())
                    }
                    is Result.Err -> {
                        error = r.message.ifBlank { "数据源暂不可达" }
                        missStreak++
                    }
                }
                if (first) {
                    com.ceres.data.perf.StartupSignal.markReady(if (r is Result.Ok) "load" else "load-err")
                    first = false
                    skipConsumed[0] = true
                }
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
    return DataState(value, loading = !loadedOnce, error = error, stale = stale)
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

/**
 * A-02 保活页旧数据契约的判据（纯函数，探针可断言）：被保活隐藏 / 切后台后回到前台的这一轮，
 * 要不要把 rememberDataState 的旧值标成 `stale`。
 *
 * 只有这一轮**真的会重取**才标（交易档 `eff > 0` / 首轮 / 缺数据重试 `missStreak in 1..2`）——
 * 盘外 `eff == 0` 且已有数据时不重取，旧值就是收盘后的当前值，标「正在刷新」是假话。
 * 保活首帧跳过取数（`skipRetained`）时也不标。
 */
internal fun resumedStale(skipRetained: Boolean, eff: Int, first: Boolean, missStreak: Int): Boolean =
    !skipRetained && (eff > 0 || first || missStreak in 1..2)
