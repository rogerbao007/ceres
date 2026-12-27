package com.ceres.data.perf

import com.ceres.data.MarketMode
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.gate.SourceRegistry
import com.ceres.data.perf.DayPolicy.Dataset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong


object Scheduler {

    /** 需求的紧迫程度，对应现有的并发预算（交互 8 / 预取 4 / 建库 2，由 NetGate 那边执行）。 */
    enum class Pri(val label: String) {
        INTERACTIVE("交互"),
        PREFETCH("预取"),
        BUILD("建库"),
    }

    /**
     * 一次取数需求。
     *
     * [owner] 只用于日志（"是谁要的"），不参与合并判定 —— 合并看的是 dataset+market，
     * 因为"两个页面要同一批票"正是要合并的情形。
     */
    data class Demand(
        val dataset: Dataset,
        val secids: List<String>,
        val market: MarketMode,
        val priority: Pri = Pri.INTERACTIVE,
        /** 从调用时刻算起的硬上限；到点返回已到的部分。 */
        val deadlineMs: Long = 2_500L,
        val owner: String = "",
    )

    /** 一次需求的结果：拿到了哪些、请求了哪些、有没有超时批。 */
    data class Merged(
        val rows: List<Quote>,
        val requested: List<String>,
        val timedOut: Boolean,
        val waitedMs: Long,
    )

    /** 计数器快照（探针与 `RuntimeLog.event(api="sched")` 都用它）。 */
    data class Snapshot(
        val calls: Long,
        val merged: Long,
        val deduped: Long,
        val batches: Long,
        val timeouts: Long,
    ) {
        /** 一行诊断串：真机日志里要能一眼看出"它到底有没有生效"。 */
        fun line(): String = "调用 $calls · 合并 $merged · 去重 $deduped · 切批 $batches · 超时 $timeouts"
    }


    @Volatile
    var enabled: Boolean = true

    /**
     * 合并窗口。设 0 就退化成"只做 in-flight 去重"（不等待、不发呆）。
     *
     * 为什么是 60ms：一次页面加载里几个 part 是并发起来的，彼此的间隔通常在 1–20ms；
     * 但**单调用者不发呆**（见 [quotes]），所以这个值只影响"第二个调用者出现以后要不要再攒一下"。
     */
    @Volatile
    var mergeWindowMs: Long = 60L

    private val calls = AtomicLong(0)
    private val mergedCount = AtomicLong(0)
    private val dedupedCount = AtomicLong(0)
    private val batchCount = AtomicLong(0)
    private val timeoutCount = AtomicLong(0)

    fun stats(): Snapshot = Snapshot(
        calls = calls.get(),
        merged = mergedCount.get(),
        deduped = dedupedCount.get(),
        batches = batchCount.get(),
        timeouts = timeoutCount.get(),
    )

    fun resetStats() {
        calls.set(0)
        mergedCount.set(0)
        dedupedCount.set(0)
        batchCount.set(0)
        timeoutCount.set(0)
    }

    /** 一个合并槽位：属于同一 `(dataset, market, pri)` 的在飞需求。 */
    private class Slot(val key: String, val priority: Pri) {
        val ids = LinkedHashSet<String>()
        var leader: CompletableDeferred<Result<List<Quote>>>? = null
        var openedAt = 0L
        var timedOut = false
        /** 已经在飞、被本次需求"挂上去"的标的数（去重口径）。 */
        var joined = 0
    }

    private val lock = Mutex()
    private val slots = HashMap<String, Slot>()

    private fun slotKey(d: Demand): String =
        d.dataset.name + "|" + d.market.tag + "|" + d.priority.name

    /**
     * 走调度取行情。
     *
     * 行为：
     *  - 槽位空 → 我是 leader：把 secid 记进槽位，等 [mergeWindowMs] 收口，切批发出去；
     *  - 槽位有人 → 我把 secid 并进去、挂在它的 `Deferred` 上等（[mergedCount] +1，[dedupedCount] += 我已经有结果的那些）。
     *
     * [broker] 只负责"给定一批 secid 去取"；分批、超时、合并都在这里做。
     * 关掉 [enabled] 时**完全不碰槽位**，直接 `broker(demand.secids)`。
     */
    suspend fun quotes(
        demand: Demand,
        broker: suspend (List<String>) -> Result<List<Quote>>,
    ): Result<List<Quote>> = when (val r = quotesMerged(demand, broker)) {
        is Result.Ok -> Result.Ok(r.value.rows)
        is Result.Err -> r
    }

    /**
     * 同 [quotes]，但把"要了哪些、拿到哪些、有没有超时"一起返回。
     *
     * `quotesBatch` 用它填 `MissingQuote.reason`：超时未齐与"源没这只票"是两回事，
     * 人话必须分开（"等待超时（1500ms 内没回齐）" vs "源本次没返回"）。
     */
    suspend fun quotesMerged(
        demand: Demand,
        broker: suspend (List<String>) -> Result<List<Quote>>,
    ): Result<Merged> {
        calls.incrementAndGet()
        if (!enabled) {
            val r = broker(demand.secids)
            return when (r) {
                is Result.Ok -> Result.Ok(Merged(r.value, demand.secids, false, 0L))
                is Result.Err -> r
            }
        }
        if (demand.secids.isEmpty()) {
            val r = broker(demand.secids)
            return when (r) {
                is Result.Ok -> Result.Ok(Merged(r.value, emptyList(), false, 0L))
                is Result.Err -> r
            }
        }

        val key = slotKey(demand)
        val t0 = System.currentTimeMillis()

        // ---- 抢占：要么当 leader，要么挂到已有 leader 上
        var mine: Slot? = null
        var leaderD: CompletableDeferred<Result<List<Quote>>>? = null
        var followIds: List<String> = emptyList()
        lock.withLock {
            val slot = slots[key]
            when {
                slot == null -> {
                    val s = Slot(key, demand.priority)
                    s.ids.addAll(demand.secids)
                    s.leader = CompletableDeferred()
                    s.openedAt = System.currentTimeMillis()
                    slots[key] = s
                    mine = s
                }
                else -> {
                    // 已经在飞的标的：并进请求，但不重复发（这就是"同 secid 并发只 1 次在飞"）
                    val dup = demand.secids.count { it in slot.ids }
                    slot.ids.addAll(demand.secids)
                    slot.joined += dup
                    if (dup > 0) dedupedCount.addAndGet(dup.toLong())
                    leaderD = slot.leader
                    followIds = demand.secids
                    mergedCount.incrementAndGet()
                }
            }
        }

        // ---- 跟随者：挂上去等 leader 的结果，只取自己要的那些
        if (leaderD != null) {
            val r = leaderD.await()
            return when (r) {
                is Result.Ok -> {
                    // R4 B-13：领队的批在**开跑前**就拍了快照，我若是它发出去之后才挂上来的，
                    // 我的 secid 不在它这一批里 —— 以前直接 `filter { in followIds }` 就返回，
                    // 于是我这边表现为"票不在结果里"（页面显示缺数据，实际是自己没发请求）。
                    // 这里把差集补一次（只补一次，不再递归合并，避免风暴）。
                    val got = r.value.filter { it.secid in followIds }
                    val missing = followIds.filter { id -> got.none { it.secid == id } }
                    val extra = if (missing.isEmpty()) emptyList() else {
                        val rr = broker(missing)
                        if (rr is Result.Ok) rr.value else emptyList()
                    }
                    Result.Ok(
                        Merged(
                            rows = (got + extra).distinctBy { it.secid },
                            requested = followIds,
                            timedOut = false,
                            waitedMs = System.currentTimeMillis() - t0,
                        )
                    )
                }
                is Result.Err -> r
            }
        }

        val slot = mine ?: run {
            val r = broker(demand.secids)
            return when (r) {
                is Result.Ok -> Result.Ok(Merged(r.value, demand.secids, false, 0L))
                is Result.Err -> r
            }
        }
        // R4 B-07：领队可能被**取消**（页面切走、`withTimeout`、结构化并发收口）或在 broker 里抛异常。
        // 以前 `slot.leader?.complete(...)` 只在两个成功/失败的收尾点各调一次，取消路径一个都不走，
        // 于是挂在上面的 follower `leaderD.await()` **永久**等待（不是超时，是永不返回），
        // 表现为"个股页一直转圈，日志里一条失败都没有"。用 finally 兜底：无论怎么离开，
        // 都把同伴放出来（`Deferred.complete` 幂等，重复调不会报错也不会改已有结果）。
        try {
        // 合并窗口：**单调用者 0 延迟**，只在"真的有同伴"时才等。
        //
        // 关键点：先 `yield()` 一次再看有没有同伴。同一批 part 是同一个事件循环里起来的
        // （探针实测：3 个 async 在 yield 之前只有第一个能跑到 `lock`），不 yield 就永远看不见同伴 ——
        // 第一版就是这么错的：3 个并发调用各自成 leader、各发一次网、合并计数恒 0。
        // yield 的代价是微秒级；真正"只有一个调用者"的场景仍然不睡任何时间。
        if (mergeWindowMs > 0 && demand.priority == Pri.INTERACTIVE) {
            kotlinx.coroutines.yield()
            var sawPeer = false
            lock.withLock { sawPeer = slot.ids.size > demand.secids.size }
            if (sawPeer) delay(mergeWindowMs)
        }
        // R4 B-13：以前在这里就 `slots.remove(key)`，而 broker 还没发出去 ——
        // 于是"在飞"这段最长的窗口里，槽位是空的：同 key 的下一个调用者看不到同伴，
        // 自己另开一个 leader 把**同一批票再请求一遍**（合并计数还不会涨）。
        // 现在槽位留到 broker 结束（`finally` 里摘），期间的调用者都挂到 leader 的 Deferred 上。
        val ids = lock.withLock { slot.ids.toList() }

        // ---- 切批：按"这条数据集首腿真正能塞多少"切
        val per = batchSizeOf(demand)
        val out = ArrayList<Quote>(ids.size)
        var timedOut = false
        val budget = demand.deadlineMs + mergeWindowMs
        val deadlineAt = t0 + budget
        for (batch in ids.chunked(per)) {
            val remain = deadlineAt - System.currentTimeMillis()
            if (remain <= 0) {
                timedOut = true
                timeoutCount.incrementAndGet()
                break
            }
            batchCount.incrementAndGet()
            val r = withTimeoutOrNull(remain) { broker(batch) }
            when {
                r == null -> {
                    timedOut = true
                    timeoutCount.incrementAndGet()
                }
                r is Result.Ok -> out.addAll(r.value)
                r is Result.Err -> {
                    // 单批失败不掀整桌：留着已到的，最后按"有没有拿到东西"决定 Ok/Err
                    if (out.isEmpty() && ids.size == batch.size) {
                        slot.leader?.complete(r)
                        return r
                    }
                }
            }
        }
        val rows = out.distinctBy { it.secid }
        val res: Result<List<Quote>> =
            if (rows.isEmpty()) Result.Err("行情暂不可达：这批票源一条都没回") else Result.Ok(rows)
        slot.leader?.complete(res)
        logOnce(demand, ids, rows, timedOut, System.currentTimeMillis() - t0)
        return when (res) {
            // 合并来的行里有一部分是**别人的**（同伴要的 secid），只回自己要的那些：
            // 多给不算错但会误导调用方（探针第一版就量到"要 14 只拿到 22 条"）。
            is Result.Ok -> Result.Ok(
                Merged(
                    rows = rows.filter { it.secid in demand.secids },
                    requested = demand.secids,
                    timedOut = timedOut,
                    waitedMs = System.currentTimeMillis() - t0,
                )
            )
            is Result.Err -> res
        }
        } finally {
            // 只有"还没完成"才会被写上（成功路径早已 complete，这里的 Err 被静默忽略）。
            // follower 拿到这条 Err 会按自己的降级链重试，比永久挂住强。
            runCatching { slot.leader?.complete(Result.Err("行情领队中断（取消或异常）：请重试")) }
            // 槽位摘除也跟着收口走：成功/失败/取消都要摘，否则下一次调用会挂在已结算的 Deferred 上。
            lock.withLock { if (slots[key] === slot) slots.remove(key) }
        }
    }

    /**
     * 切批大小 = 该数据集在**这个市场**的首腿单请求上限。
     *
     * 为什么不用 `SourceSpec.maxBatch`：那是接口参数允许多少，`itemsPerRequest` 才是
     * "实测塞多了会被静默截断"的那个数（新浪 `gb_` 塞 50 只只回 30 行，见 `SourceSpec.kt:150`）。
     */
    fun batchSizeOf(d: Demand): Int {
        // 2026-11-30 修：以前取的是**候选表的静态首腿**（`candidatesFor(...).firstOrNull()`），
        // 而真正出网的是 `HybridRepository.run()` 按 `SourceMatrix` 排出来的腿 —— 首腿一换，
        // 批大小没跟着换，新浪 `gb_` 那种"塞 50 只只回 30 行"的静默截断就会重新出现。
        // 现在先问"上一轮真正赢的那条腿"（矩阵里按 lastGood 记着），退不到才用候选表首腿。
        val actual = preferredLegOf(d.dataset, d.market)
        val spec = actual?.let { SourceRegistry.byId(it) }
        val per = spec?.itemsPerRequest ?: 0
        return per.coerceIn(1, 200)
    }

    /**
     * 该数据集此刻**最可能出网的那条腿**（只用于切批，不用于选源）。
     *
     * 取值顺序：矩阵 lastGood（上一轮真赢过） → 候选表首腿（冷启第一拍）。
     * 为什么不去问 `HybridRepository.run()`：那要跑一遍完整排序，而切批发生在出网**之前**，
     * 两者会互相等待。这里只求"和 run() 大概率一致"，差一条腿的代价是多切一批，不是错数据。
     */
    internal fun preferredLegOf(dataset: DayPolicy.Dataset, market: MarketMode): String? {
        val api = apiOf(dataset) ?: return DayPolicy.candidatesFor(dataset, market).firstOrNull()
        val lastGood = matrix?.lastGood(api)
        return lastGood ?: DayPolicy.candidatesFor(dataset, market).firstOrNull()
    }

    /**
     * 矩阵实例由 `HybridRepository` 在构造时注入（与 `DayPolicy.bindDir`/`bindTdxProbe` 同一手法）：
     * `perf` 包不能反向依赖具体仓库，又不该自己再造一份矩阵 —— **两份矩阵 = 两套健康分**，
     * 正是本轮要消掉的那种双轨。
     */
    @Volatile
    private var matrix: com.ceres.data.SourceMatrix? = null

    internal fun bindMatrix(m: com.ceres.data.SourceMatrix) {
        matrix = m

        // 只加这一行登记，不改本对象的任何调度逻辑；`adopt` 自己处理"已经有在位实例"的冲突。
        com.ceres.data.SourceMatrixHub.adopt(m)
    }

    /**
     * 取当前矩阵实例（**只读通道**，端口里没有就退回进程级 hub 的唯一那具）。
     *
     * 存在的理由：`GlobalRepository` 拿不到矩阵的引用（它不在 `perf` 包，也不经
     * `HybridRepository`），而再造一具就会有两套 EWMA 战绩。这个 getter 只回答
     * "用哪一具"，不做绑定、不造影子、不改排序。
     */
    internal fun matrixOrShared(): com.ceres.data.SourceMatrix =
        matrix ?: com.ceres.data.SourceMatrixHub.shared()

    /** 数据集 → 矩阵行（`SourceMatrix.Api`）。判定不了就返回 null（调用方退回候选表首腿）。 */
    private fun apiOf(dataset: DayPolicy.Dataset): com.ceres.data.SourceMatrix.Api? =
        when (dataset) {
            DayPolicy.Dataset.QUOTES, DayPolicy.Dataset.GLOBAL -> com.ceres.data.SourceMatrix.Api.QUOTES
            DayPolicy.Dataset.TRENDS -> com.ceres.data.SourceMatrix.Api.TRENDS
            DayPolicy.Dataset.BARS -> com.ceres.data.SourceMatrix.Api.BARS
            DayPolicy.Dataset.RANK -> com.ceres.data.SourceMatrix.Api.RANK
            DayPolicy.Dataset.BOARDS -> com.ceres.data.SourceMatrix.Api.BOARDS
            DayPolicy.Dataset.NEWS -> com.ceres.data.SourceMatrix.Api.NEWS
            DayPolicy.Dataset.BOND -> com.ceres.data.SourceMatrix.Api.BONDS
            DayPolicy.Dataset.FUND -> null
            // 条件选股有独立的矩阵行（`SourceMatrix.Api.SCREEN`，在 `HybridRepository.screenEx`
            // 里被 `run(Api.SCREEN, ...)` 记录健康分）。不映射的话这条腿的成功/失败只会
            // 记在别的行上，诊断面板里永远看不到"筛选这条腿今天稳不稳"。
            DayPolicy.Dataset.SCREEN -> com.ceres.data.SourceMatrix.Api.SCREEN
        }

    private fun logOnce(
        demand: Demand,
        ids: List<String>,
        rows: List<Quote>,
        timedOut: Boolean,
        ms: Long,
    ) {
        if (!com.ceres.data.diag.RuntimeLog.enabled) return
        val detail = buildString {
            append("dataset=").append(demand.dataset.name)
            append(" market=").append(demand.market.tag)
            append(" pri=").append(demand.priority.name)
            append(" owner=").append(demand.owner.ifBlank { "-" })
            append(" 要=").append(ids.size).append(" 得=").append(rows.size)
            append(" 合并=").append(mergedCount.get()).append(" 去重=").append(dedupedCount.get())
            append(" 批=").append(batchCount.get())
            if (timedOut) append(" 超时批=").append(timeoutCount.get())
        }
        com.ceres.data.diag.RuntimeLog.event(
            com.ceres.data.diag.RuntimeLog.Kind.NET,
            "sched",
            detail,
            ms,
            ok = rows.isNotEmpty(),
        )
    }

    /** 探针用：清空槽位与计数（不改 [enabled]）。 */
    fun resetAll() {
        resetStats()
        slots.clear()
    }

    /** 只读给探针/诊断：当前在飞的槽位数。 */
    fun inflightSlots(): Int = slots.size
}
