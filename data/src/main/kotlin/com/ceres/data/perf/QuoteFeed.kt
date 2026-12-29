package com.ceres.data.perf

import com.ceres.data.Quote
import com.ceres.data.QuoteBatch
import com.ceres.data.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 订阅式增量流（调度引擎第 ②步）。
 *
 * ## 它解决的是哪一句话
 *
 * 自选页 3 秒轮询、指数卡片 3 秒轮询、个股页 10 秒轮询 —— 三个页面**各自**按自己的相位打网。
 * 同一批票在 1 秒内被要了三次，就出三次网。第 ① 步（[Scheduler]）只能合并"**同一时刻**在飞"的
 * 请求，而三个页面的相位天然错开几十到上千毫秒，所以 ① 的实测结论是"没减少出网"。
 *
 * 这里换一个模型：**订阅者表 + 一轮一轮广播**。
 *  - 页面不再自己打网，而是 [subscribe] 登记"我要这几只、我要这个节拍"；
 *  - 数据层维护**一张表**，按"谁到期了"合并成**一轮**，把这一轮的结果**只过滤给到期的那几个订阅者**；
 *  - cursor 只有一份（在 lane 背后那个仓库里，见 `HybridRepository.deltaCursor`），所以一轮增量
 *    对所有订阅者来说是**同一份差量**，不存在"两个页面各自一份 cursor 各推一次"。
 *
 * ## 四条不许改的语义
 *
 * 1. **节拍只能放慢，不能加快**：每个订阅者算自己的 `nextDueAt`，到期才进这一轮，进完 `+= 有效节拍`；
 *    有效节拍 = `max(订阅者要的, Cadence 退让后的)`，见 [Sub.effectivePeriodMs]。合并窗口
 *    [coalesceMs] 只把**最早到期的那一个**往后凑 ≤50ms 去等同伴，绝不提前。
 * 2. **合并只合并"同一时刻同一份"**：只有到期时刻落在同一窗口内的订阅者才合进一轮；
 *    过期很久的（页面刚回前台）单独成一轮，不拖别人、也不被别人的旧请求喂。
 * 3. **超时/失败只"少给几只"，并且要说出来**：一块失败就投 [Frame.FAILED]（不带行），
 *    绝不把上一次的值当这一轮投出去；空差量投 [Frame.NO_CHANGE] —— 三者对 UI 是**可区分**的，
 *    不存在"沉默的失败"（HANDOVER §4.3「部分 ≠ 全部」）。
 * 4. **不 bump 数据版本**：本文件没有也不许有 `DataPulse.bump`。bump 只由"真的变了"的那条腿做
 *    （`deltaTry` 已经这么做），否则就退回 B4 之前"无变化也刷一遍"的病。
 *
 * ## 与 ⑤ 变化率退让（[Cadence]）的关系
 *
 * **不另做一套**：每轮推进 `nextDueAt` 时读 [Cadence.periodFor]（只可能 ≥ 订阅者要的秒数），
 * 于是"连续无变化 → ×2/×3"这个 1.9.60 已有能力对订阅流同样生效。
 * 采样点也不重复：`Cadence.observe` 仍然只由取数腿（`HybridRepository.observeQuotesSignal`）打，
 * 这里**只读倍率、不写采样** —— 两处都写会让指纹互相打架，退让永远触发不了。
 *
 * ## 泄漏兜底（三条，缺一条就可能变成"永远在打网"）
 *
 * 1. `subs` 是 **WeakHashMap**：订阅者句柄被 GC（页面被回收但没走到 `DisposableEffect`）时，
 *    条目自动消失 —— 下一轮 lane 循环 touch 一次就清掉了。
 * 2. lane 循环每轮都重新算"还有没有活订阅者"，空了就 break 并**销毁 lane**（`laneCount()` 归零）。
 * 3. [sweep] 给探针/设置页一个显式入口，能立刻回收（探针就是靠它断言"泄漏确实被回收"）。
 */
object QuoteFeed {

    /** 一帧的状态。三态必须可区分：`OK` 有行、`NO_CHANGE` 无新数据、`FAILED` 这轮没拿到。 */
    enum class State {
        /** 这轮拿到了行（可能是全部，也可能是除缺失之外的部分）。 */
        OK,

        /** 这轮取数成功但**差量为空**＝值没变。UI 保留旧值，不要当成失败。 */
        NO_CHANGE,

        /** 这轮取数失败。UI 保留旧值 + 可以显示"更新失败"，原因在 [Frame.message]。 */
        FAILED,
    }

    /**
     * 一次投递。**不要退回裸 `List<Quote>`**：那样 UI 无法区分"无变化"和"源挂了"，
     * 也拿不到"这批是什么时候取的"（R5：陈旧阈值由数据层给，UI 不算）。
     */
    data class Frame(
        /** 这轮取数的**完成时刻**（`System.currentTimeMillis()`），不是投递时刻。 */
        val at: Long,
        val state: State,
        /** 属于这个订阅者的行（已按它的 secid 过滤；`NO_CHANGE`/`FAILED` 时为空）。 */
        val rows: List<Quote> = emptyList(),
        /** 这个订阅者要了、但这轮源没给的 secid（`OK` 时才有意义；缺 ≠ 0，绝不用占位行填）。 */
        val missing: List<String> = emptyList(),
        /** `FAILED` 的人话原因（不含 URL/内部字样）。 */
        val message: String = "",
        /** 这一轮从发起取数到拿到结果的墙钟（ms）。 */
        val tookMs: Long = 0,
        /** 这一轮合并了几个订阅者（>1 才说明"两个页面要同一批票只发一轮"真的发生了）。 */
        val mergedSubs: Int = 1,
    )

    /**
     * 一条 lane = 一个取数器（通常就是"一个仓库实例"）。
     *
     * 为什么按 lane 分组而不是全局一张表：A 股仓库与港美仓库是两个 `HybridRepository` 实例，
     * 它们的 secid 不能混进同一次请求（混批会被 `quotesCore` 的 foreign 过滤掉，表现成"凭空少几只"）。
     * [id] 必须能区分实例。
     */
    class Lane(
        val id: String,
        /**
         * 这条 lane 背后的东西**还活着吗**（仓库没被 `close()`、没被换掉）。
         *
         * 为什么要有它：`unsubscribe` 之外唯一能可靠观测的"上游已经不要我了"信号。
         * 返回 false 时本 lane 立刻停线程、给还在场的订阅者各投一帧 `FAILED`（不静默），
         * 于是"页面没 cancel、但仓库已经关了"不会变成永远打网。
         */
        val alive: () -> Boolean = { true },
        /**
         * 真正的取数。必须返回**这一批的全集**（缺失的进 `QuoteBatch.missing`，不要静默少行）。
         * 不许抛异常；抛了也会被兜成 `FAILED`，但那样就看不出是谁的错。
         */
        val fetch: suspend (List<String>) -> Result<QuoteBatch>,
    )

    /** 一个订阅者。**用完必须 [cancel]**（Compose 里挂 `DisposableEffect`）；忘了也不会永远打网，见类注释。 */
    class Sub internal constructor(
        val laneId: String,
        val owner: String,
        /** 这个页面自己要的节拍（ms）。实际只会更长，见 [effectivePeriodMs]。 */
        val basePeriodMs: Long,
        /** 用于向 [Cadence] 问"这条数据集现在该退让几倍"。 */
        internal val dataset: String,
        internal val market: String,
        internal val sink: (Frame) -> Unit,
    ) {
        internal val ids = LinkedHashSet<String>()

        /** ids 的独占锁（**不要拿集合本身当锁**：`synchronized` 的重载解析会歧义）。 */
        internal val idsLock = Any()

        /** 下一次到期时刻（`System.currentTimeMillis()` 口径）。只在 [QuoteFeed] 的锁内读写。 */
        internal var nextDueAt: Long = 0L

        /**
         * 加入时 lane 里已有别的订阅者：首拍仍然立刻到期，但首拍跑完后把相位对齐到
         * 已有订阅者的节拍网格（见 [dueOf]）。否则新页面的 nextDueAt 相位会永久错开一轮取数耗时，
         * 两个页面要同一批票也永远合不到一轮（2026-12-29 QuoteStream 实测稳态 4 次而非 2 次）。
         */
        internal var alignAfterFirstRound: Boolean = false

        @Volatile
        internal var closed: Boolean = false

        /** 当前订阅的票（快照）。 */
        fun secids(): List<String> = synchronized(idsLock) { ids.toList() }

        /**
         * 这一轮实际该等多久：**只加长**。
         *
         * 为什么在这里读 [Cadence] 而不是在每个调用点算：退让是"数据集@市场"级别的，
         * 两个订阅同一批票的页面必须用同一个倍率，否则它们会被拆成两种节拍、永远合不到一轮。
         */
        internal fun effectivePeriodMs(): Long {
            val base = (basePeriodMs / 1000L).toInt()
            if (base <= 0) return basePeriodMs
            val scaled = Cadence.periodFor(dataset, market, base).toLong() * 1000L
            return maxOf(basePeriodMs, scaled)
        }

        fun cancel() {
            QuoteFeed.unsubscribe(this)
        }
    }

    /** 单批上限：与 `HybridRepository.DELTA_MAX_SECIDS` / `TdxRepository.quoteBatch` 同一个数（80）。 */
    @Volatile
    var maxIdsPerRound: Int = 80

    /**
     * 合并窗口：到期时刻相差不超过它的订阅者算"同一时刻"，合成一轮。
     *
     * 为什么允许推迟（红线是"只能放慢不能加快"）：把最早的推迟 ≤50ms 去凑同伴，拿到的是
     * "同一份数据、只出一次网"；不推迟就是各发各的。50ms 相对 3 秒节拍是 1.7%，且**只推后**。
     */
    @Volatile
    var coalesceMs: Long = 50L

    /** 节拍下限（防调用方传 0/负数把 lane 变成忙等）。 */
    @Volatile
    var minPeriodMs: Long = 200L

    /** 探针对照用：false 时 [subscribe] 只登记不取数（等价于"没接这一步"）。 */
    @Volatile
    var enabled: Boolean = true

    // ---------------------------------------------------------------- 计数器

    private val roundsCount = AtomicLong(0)       // 跑了几轮（一轮 = 一次"到期集合"的取数）
    private val requestsCount = AtomicLong(0)     // 实际发出去的取数次（一轮可能被 maxIdsPerRound 切成多块）
    private val idsRequested = AtomicLong(0)      // 累计请求了多少"只次"
    private val okFrames = AtomicLong(0)          // 投递出去的 OK 帧数
    private val noChangeFrames = AtomicLong(0)    // 投递出去的 NO_CHANGE 帧数
    private val failedFrames = AtomicLong(0)      // 投递出去的 FAILED 帧数
    private val rowsDelivered = AtomicLong(0)     // 累计投递的行数
    private val peerRounds = AtomicLong(0)        // 有 ≥2 个订阅者同时到期的轮数（合并生效的证据）
    private val sweptSubs = AtomicLong(0)         // 被自动回收（GC/关闭）的订阅者数
    private val lastRoundMs = AtomicLong(0)
    private val lastIntervalMs = AtomicLong(0)

    @Volatile
    private var peakSubscribers = 0

    /** 一行诊断用的快照。 */
    data class Snapshot(
        val rounds: Long,
        val requests: Long,
        val idsRequested: Long,
        val okFrames: Long,
        val noChangeFrames: Long,
        val failedFrames: Long,
        val rowsDelivered: Long,
        val peerRounds: Long,
        val sweptSubs: Long,
        val peakSubscribers: Int,
        val lastRoundMs: Long,
        val lastIntervalMs: Long,
    ) {
        fun line(): String = "订阅流：轮 $rounds · 取数 $requests（只次 $idsRequested）· " +
            "帧 OK $okFrames / 无变化 $noChangeFrames / 失败 $failedFrames（行 $rowsDelivered）· " +
            "合并轮 $peerRounds · 回收订阅 $sweptSubs · 峰值订阅 $peakSubscribers · " +
            "末轮 ${lastRoundMs}ms · 末间隔 ${lastIntervalMs}ms"
    }

    fun stats(): Snapshot = Snapshot(
        rounds = roundsCount.get(),
        requests = requestsCount.get(),
        idsRequested = idsRequested.get(),
        okFrames = okFrames.get(),
        noChangeFrames = noChangeFrames.get(),
        failedFrames = failedFrames.get(),
        rowsDelivered = rowsDelivered.get(),
        peerRounds = peerRounds.get(),
        sweptSubs = sweptSubs.get(),
        peakSubscribers = peakSubscribers,
        lastRoundMs = lastRoundMs.get(),
        lastIntervalMs = lastIntervalMs.get(),
    )

    fun resetStats() {
        roundsCount.set(0)
        requestsCount.set(0)
        idsRequested.set(0)
        okFrames.set(0)
        noChangeFrames.set(0)
        failedFrames.set(0)
        rowsDelivered.set(0)
        peerRounds.set(0)
        sweptSubs.set(0)
        lastRoundMs.set(0)
        lastIntervalMs.set(0)
        peakSubscribers = 0
    }

    // ---------------------------------------------------------------- 内部状态

    private class LaneState(var lane: Lane) {
        /** **WeakHashMap**：句柄被回收时条目自动消失（泄漏兜底第 1 条）。 */
        val subs = WeakHashMap<Sub, Boolean>()
        var job: Job? = null
        /**
         * 叫醒牌（R4 B-16）。
         *
         * 以前 lane 线程按"最早到期时间"`delay(wait)` 睡，新订阅进来**叫不醒它**：
         * 新页面第一次 `nextDueAt = now`（本应立即出数），但如果老订阅者刚推进过，
         * lane 正在睡 3s/5s，新页面就要等到那个时间点才拿到首帧（表现：刚打开的个股页空白几秒）。
         * CONFLATED：只保留"有一件事发生了"这一个信号，重复唤醒不会堆积。
         */
        val wake = Channel<Unit>(Channel.CONFLATED)
    }

    private val lock = Any()
    private val lanes = LinkedHashMap<String, LaneState>()
    private val scope = CoroutineScope(SupervisorJob() + Pools.prefetch)

    /** 当前订阅者数。 */
    fun subscriberCount(): Int = synchronized(lock) {
        var n = 0
        for (st in lanes.values) {
            st.subs.entries.removeAll { it.key.closed }
            n += st.subs.size
        }
        n
    }

    /** 当前在跑的 lane 数（全部取消/回收后必须回到 0）。 */
    fun laneCount(): Int = synchronized(lock) { lanes.size }

    /**
     * 显式回收：清掉已关闭/已被 GC 的订阅者，空 lane 停线程并移除。
     *
     * @return 这次回收掉的订阅者数。
     */
    fun sweep(): Int = synchronized(lock) {
        var removed = 0
        val it = lanes.values.iterator()
        while (it.hasNext()) {
            val st = it.next()
            val before = st.subs.size
            st.subs.entries.removeAll { e -> e.key.closed }
            val gone = before - st.subs.size
            removed += gone
            if (st.subs.isEmpty()) {
                st.job?.cancel()
                st.job = null
                it.remove()
            }
        }
        if (removed > 0) sweptSubs.addAndGet(removed.toLong())
        removed
    }

    /**
     * 订阅一批票。
     *
     * @param periodMs 这个页面**自己**想要的节拍（通常就是 `DisplayPrefs.quoteRefreshSeconds * 1000`）。
     *                 实际投递间隔只会 ≥ 它。
     */
    fun subscribe(
        lane: Lane,
        owner: String,
        secids: List<String>,
        periodMs: Long,
        dataset: String,
        market: String,
        sink: (Frame) -> Unit,
    ): Sub {
        val period = periodMs.coerceAtLeast(minPeriodMs)
        val sub = Sub(lane.id, owner, period, dataset, market, sink)
        synchronized(sub.idsLock) { sub.ids.addAll(secids) }
        if (!enabled || sub.ids.isEmpty()) {
            // enabled=false / 空标的：返回一个"已关闭"的句柄，调用方照常 cancel，不报错
            sub.closed = true
            return sub
        }
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val st = lanes.getOrPut(lane.id) { LaneState(lane) }
            // 同一个 lane id 换了取数器（仓库被重建）：换成新的那份。
            // 旧仓库的 cursor 随实例失效，下一轮自然回到全量快照 —— 只慢一轮，不会给错票。
            if (st.lane !== lane) st.lane = lane
            // 第一次**立刻**到期：页面刚打开就要有数据（与轮询的第一次调用同一语义）。
            // 这不是"加快节拍"——之后每次推进都是 `now + effectivePeriodMs()`，间隔只会 ≥ 订阅者要的。
            sub.nextDueAt = now
            // 已有别的订阅者在跑这条 lane：首拍立即，但首拍后对齐到它们的相位（下次就能合并）。
            if (st.subs.keys.any { !it.closed }) sub.alignAfterFirstRound = true
            st.subs[sub] = true
            peakSubscribers = maxOf(peakSubscribers, st.subs.size)
            // 立刻出数：新订阅到期时间是 now，必须把正在睡的 lane 叫醒（否则要等它睡满才轮到我们）。
            st.wake.trySend(Unit)
            if (st.job == null) startLane(lane.id)
        }
        return sub
    }

    /** 取消订阅；lane 空了就停线程（**没有订阅者时一行取数代码都不跑**）。 */
    fun unsubscribe(sub: Sub) {
        synchronized(lock) {
            sub.closed = true
            val st = lanes[sub.laneId] ?: return
            st.subs.remove(sub)
            if (st.subs.isEmpty()) {
                st.job?.cancel()
                st.job = null
                lanes.remove(sub.laneId)
            }
        }
    }

    /** 全停（探针收尾 / App 退后台）。 */
    fun stop() {
        synchronized(lock) {
            for (st in lanes.values) {
                st.job?.cancel()
                st.job = null
                for (sub in st.subs.keys) sub.closed = true
                st.subs.clear()
            }
            lanes.clear()
        }
    }

    /**
     * 只停某一条 lane（仓库 `close()` 时用）：剩下的订阅者各收一帧 `FAILED`，然后线程退出。
     *
     * 为什么不是直接 `stop()`：全局 stop 会把别的仓库（港美 lane 之类）一起停掉。
     */
    fun stopLane(laneId: String) {
        val subs = synchronized(lock) {
            val st = lanes.remove(laneId) ?: return
            st.job?.cancel()
            st.job = null
            st.subs.keys.filter { !it.closed }
        }
        if (subs.isEmpty()) return
        val frame = Frame(System.currentTimeMillis(), State.FAILED, message = "订阅通道已关闭")
        for (s in subs) {
            s.closed = true
            failedFrames.incrementAndGet()
            runCatching { s.sink(frame) }
        }
    }

    private fun startLane(laneId: String) {
        val st = lanes[laneId] ?: return
        st.job = scope.launch {
            while (currentCoroutineContext().isActive) {
                val waitUntil = synchronized(lock) {
                    val s = lanes[laneId]
                    if (s == null) {
                        Long.MIN_VALUE
                    } else {
                        // touch 一次 WeakHashMap：被 GC 的句柄在这里就清掉了（泄漏兜底第 1 条的落地处）
                        val alive = ArrayList<Sub>(s.subs.size)
                        val iter = s.subs.entries.iterator()
                        while (iter.hasNext()) {
                            val sub = iter.next().key
                            if (sub.closed) {
                                iter.remove()
                                sweptSubs.incrementAndGet()
                            } else {
                                alive.add(sub)
                            }
                        }
                        if (alive.isEmpty()) Long.MIN_VALUE else alive.minOf { sub -> sub.nextDueAt }
                    }
                }
                if (waitUntil == Long.MIN_VALUE) break
                val wait = waitUntil - System.currentTimeMillis()
                if (wait > 0) {
                    // 睡到"最早到期"，但期间若有新订阅（subscribe 发的叫醒牌）立刻重算一次，
                    // 让新页面不必等老订阅者的节拍（R4 B-16）。
                    withTimeoutOrNull(wait) { synchronized(lock) { lanes[laneId]?.wake }?.receive() }
                }
                val due = synchronized(lock) { dueOf(laneId) }
                if (due.isEmpty()) {
                    // 被提前叫醒/时钟抖动：睡一下再看，别忙等
                    delay(5)
                    continue
                }
                runRound(laneId, due)
            }
            synchronized(lock) {
                val s = lanes[laneId]
                if (s != null) {
                    s.job = null
                    if (s.subs.isEmpty()) lanes.remove(laneId)
                }
            }
        }
    }

    /** 到期集合（含 `coalesceMs` 窗口内即将到期的），并把他们各自的 `nextDueAt` 推后。调用方须持 [lock]。 */
    private fun dueOf(laneId: String): List<Sub> {
        val s = lanes[laneId] ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val cut = nowMs + coalesceMs
        val ready = ArrayList<Sub>(s.subs.size)
        val iter = s.subs.entries.iterator()
        while (iter.hasNext()) {
            val sub = iter.next().key
            if (sub.closed) {
                iter.remove()
                sweptSubs.incrementAndGet()
                continue
            }
            if (sub.nextDueAt <= cut) ready.add(sub)
        }
        if (ready.isEmpty()) return emptyList()
        // 上一轮的"最早一个"是什么时候该跑的：用**每个订阅者自己的** nextDueAt 回推它的上一轮，
        // 不能拿 ready.first() 的 basePeriodMs 去还原 ready.minOf 那一个（两者可能不是同一个人）。
        lastIntervalMs.set(maxOf(0L, nowMs - ready.minOf { sub -> sub.nextDueAt - sub.basePeriodMs }))
        // 到期者按**自己的**有效节拍推进。
        //
        // 为什么不是 `nowMs + period`（首版写法，tdx 2026-11-28 指出）：`coalesceMs` 窗口里后到的人
        // 本来该在 nowMs 之后才到期，被改写成 `nowMs + period` 就是**把它的相位提前了 ≤50ms**，
        // 与类注释第 1 条"只能放慢不能加快"冲突。这里取 `maxOf(自己的基准, 实际跑的时刻) + period`：
        //  - 准时到期的：`nextDueAt + period`（相位稳定，无累积漂移）；
        //  - 被凑进窗口的：`nextDueAt + period`（原相位保持，绝不会更早）；
        //  - 严重迟到（页面刚从后台回来，nextDueAt 早了几分钟）：`nowMs + period`，不补跑、不连发。
        for (sub in ready) sub.nextDueAt = maxOf(nowMs, sub.nextDueAt) + sub.effectivePeriodMs()
        // 新加入者：首拍已立刻跑过，这里把它的下一次到期对齐到 lane 现有订阅者的相位网格，
        // 让"两个页面要同一批票"从下一轮起就合成一轮（2026-12-29）。只放慢不加快：
        // 对齐点必须 ≥ now + period - coalesceMs（相位前移不超过合并窗口本身）。
        val aligners = ready.filter { it.alignAfterFirstRound }
        if (aligners.isNotEmpty()) {
            for (sub in aligners) {
                sub.alignAfterFirstRound = false
                val others = s.subs.keys.filter { it !== sub && !it.closed }
                if (others.isEmpty()) continue
                val period = sub.effectivePeriodMs()
                val minAllowed = nowMs + period - coalesceMs
                var t = others.minOf { it.nextDueAt }
                while (t < minAllowed) t += period
                sub.nextDueAt = t
            }
        }
        return ready
    }

    /**
     * 跑一轮：把这一批订阅者的票**取一次**，然后按人过滤投递。
     *
     * `fetch` 在锁外调（它要走网络，绝不能持锁）。
     */
    private suspend fun runRound(laneId: String, due: List<Sub>) {
        val lane = synchronized(lock) { lanes[laneId]?.lane } ?: return
        if (!lane.alive()) {
            // 上游仓库已经关了/换了：不静默停，先把"我没了"投给还在场的人，再让 lane 退出。
            val frame = Frame(System.currentTimeMillis(), State.FAILED, message = "取数通道已关闭（仓库已释放）")
            for (s in due) {
                if (s.closed) continue
                failedFrames.incrementAndGet()
                runCatching { s.sink(frame) }
            }
            // 只摘表、不 cancel 自己：循环下一次算 waitUntil 时 lanes[id] 已为 null，自然 break 退出
            synchronized(lock) { lanes.remove(laneId) }
            return
        }
        val union = LinkedHashSet<String>()
        for (s in due) synchronized(s.idsLock) { union.addAll(s.ids) }
        if (union.isEmpty()) return
        if (due.size > 1) peerRounds.incrementAndGet()
        val t0 = System.nanoTime()
        val per = maxIdsPerRound.coerceAtLeast(1)
        for (batch in union.toList().chunked(per)) {
            requestsCount.incrementAndGet()
            idsRequested.addAndGet(batch.size.toLong())
            val r = runCatching { lane.fetch(batch) }
                .getOrElse { e -> Result.Err("订阅取数异常：${e.message ?: e::class.simpleName}") }
            val tookMs = (System.nanoTime() - t0) / 1_000_000
            val at = System.currentTimeMillis()
            when (r) {
                is Result.Err -> {
                    // 一块失败只少这几只，并且**说出来**：UI 能区分"源挂了"与"值没变"。
                    // 只投给"这批里有它的票"的人 —— 否则 A 的票在上一块已成功，却收到这一块的失败帧。
                    val frame = Frame(at = at, state = State.FAILED, message = r.message, tookMs = tookMs, mergedSubs = due.size)
                    deliver(due, frame, batch) { f, _ -> f.state == State.FAILED }
                }
                is Result.Ok -> {
                    val rows = r.value.rows
                    if (rows.isEmpty()) {
                        // 空差量 = 无变化（`0x0547` 的约定）：不 bump、不清 cursor，但要让 UI 知道"我看过了"
                        deliver(
                            due,
                            Frame(at = at, state = State.NO_CHANGE, tookMs = tookMs, mergedSubs = due.size),
                            batch,
                        ) { _, _ -> true }
                    } else {
                        val missingAll = r.value.missing.map { it.secid }
                        deliver(
                            due,
                            Frame(at = at, state = State.OK, rows = rows, missing = missingAll, tookMs = tookMs, mergedSubs = due.size),
                            batch,
                        ) { f, _ -> f.rows.isNotEmpty() || f.missing.isNotEmpty() }
                    }
                }
            }
        }
        roundsCount.incrementAndGet()
        lastRoundMs.set((System.nanoTime() - t0) / 1_000_000)
    }

    /**
     * 把一轮（一块）结果按人过滤后投出去。
     *
     * @param batch 这一块请求的 secid。`FAILED`/`NO_CHANGE` 也要按它过滤：一块的范围就是"这一轮我尽力了
     *              的这些票"，别的票的结果由别的块负责，不能张冠李戴。
     */
    private fun deliver(due: List<Sub>, frame: Frame, batch: List<String>, keep: (Frame, Set<String>) -> Boolean) {
        val inBatch = batch.toHashSet()
        for (s in due) {
            if (s.closed) continue
            val ids = synchronized(s.idsLock) { s.ids.toSet() }
            // 这块票与这个订阅者没有交集：它的事不由这一块负责，不打扰
            if (ids.none { it in inBatch }) continue
            val mine: Frame = when (frame.state) {
                State.FAILED, State.NO_CHANGE -> frame
                State.OK -> frame.copy(
                    rows = frame.rows.filter { it.secid in ids },
                    missing = frame.missing.filter { it in ids },
                )
            }
            if (!keep(mine, ids)) continue
            when (mine.state) {
                State.OK -> {
                    okFrames.incrementAndGet()
                    rowsDelivered.addAndGet(mine.rows.size.toLong())
                }
                State.NO_CHANGE -> noChangeFrames.incrementAndGet()
                State.FAILED -> failedFrames.incrementAndGet()
            }
            // 订阅者的回调不许把整条 lane 弄死（Compose 侧写 state 可能抛）
            runCatching { s.sink(mine) }
        }
    }
}
