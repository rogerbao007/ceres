package com.ceres.data.gate

import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong


object SourceScheduler {

    /**
     * 端点类别：**冷却/限速按"源 + 类别"分桶，而不是按源**。
     *
     * 为什么必须分：实测（lead `DataMatrixAudit`）——push2 的 `ulist.np` 被 WAF 断连后，
     * 按源冷却把**同一个 host 下的 clist（榜单）、datacenter 报表**一起拖黑 5 分钟，
     * 于是"冷进程第一轮榜单 OK、热进程榜单 Err"，notes 里还统一写成 `unreachable`。
     * 真实情况是：那几条请求**根本没发出去**，被自家闸门拒了。
     *
     * 分类按"服务端怎么限流"来切，不按我们的业务概念切：
     * - `QUOTE`：批量/单只行情快照（ulist.np、qt/stock/get）——push2 一族，最容易被 WAF 断；
     * - `KLINE`：K 线（kline/get）——push2his；
     * - `TREND`：分时（trends2）；
     * - `LIST`：榜单类列表（clist/get）；
     * - `RANK`：新浪榜单/家数（Market_Center.getHQNodeData）；
     * - `BOARD`：新浪板块（newSinaHy / newFLJK）；
     * - `NEWS`：资讯（np-listapi、kuaixun）；
     * - `OTHER`：其余（搜索、F10、财报……）。
     */
    enum class EndpointClass(val key: String, val zh: String) {
        QUOTE("quote", "行情"),
        KLINE("kline", "K线"),
        TREND("trend", "分时"),
        LIST("list", "榜单"),
        RANK("rank", "排行/家数"),
        BOARD("board", "板块"),
        NEWS("news", "资讯"),
        OTHER("", "其它"),
    }

    /** 交互请求最多愿意为"等令牌/等冷却"付出多久；超过就拒发并**把原因带出去**。 */
    const val INTERACTIVE_MAX_WAIT_MS = 1_500L


    data class Decision(val waitMs: Long, val reason: String?) {
        val allowed: Boolean get() = reason == null
    }

    /** 最近一次被拒的原因（线程本地）：`Em.httpGet` 返回 null 后，调用方/探针能立刻知道"是被谁拒的"。 */
    private val lastReject = ThreadLocal<String?>()

    fun peekReject(): String? = lastReject.get()
    fun takeReject(): String? = lastReject.get().also { lastReject.remove() }
    private fun reject(reason: String, spec: SourceSpec? = null): Decision = reject(null, reason, spec)

    /**
     * 拒发（自家闸门挡下）。
     *
     * [spec] 必须尽量给：数据集桶的"被自家挡了多少"（`mirrorDsRefused`）靠它定位，
     * 以前所有调用点都走默认 null，于是 `dsStats` 里的 refused **恒为 0**，
     * 设置页"该源被限速挡了 N 次"永远显示 0（R4 B-17）——那不是"没挡过"，是"没记"。
     */
    private fun reject(b: Bucket?, reason: String, spec: SourceSpec? = null): Decision {
        markRefused(b, reason, spec)
        return Decision(Long.MAX_VALUE, reason)
    }

    /** 最近 1 分钟统计窗口（毫秒）。改了要同步改 [quotaRemaining] 的注释与文档。 */
    const val WINDOW_MS = 60_000L

    /** 延迟样本数（p95 用 16 个样本，够看出"最近变慢了"，又不会被远古数据拖住）。 */
    private const val LAT_SAMPLES = 16

    /** 令牌占用率样本上限（够算 p90，又不涨内存）。 */
    private const val OCC_SAMPLES = 64

    /** 一次请求允许为"等令牌"付出的最大时间；超过就判定"本源现在不该用"。 */
    const val WAIT_CAP_MS = 400L


    const val COOLDOWN_AFTER = 3


    const val PREFETCH_WEIGHT = 0.34


    const val INTERACTIVE_WEIGHT = 1.0


    const val FAIL_DECAY_MS = 60_000L

    /** 探针用：注入时间源，验证"失败随时间过期"，生产永远不设。 */
    @Volatile
    var clockForTest: (() -> Long)? = null

    private fun nowMs(): Long = clockForTest?.invoke() ?: System.currentTimeMillis()


    const val INTERACTIVE_WAIT_MS = 1_200L

    private class Bucket {
        /** 桶是否已经"开局"。新建的桶要**先灌满 burst**，否则第一次调用就被限速（实测踩过）。 */
        var initialized: Boolean = false
        var tokens: Double = 0.0
        var lastRefillNs: Long = System.nanoTime()
        var lastFailAt: Long = 0L
        /** 最近成功/失败次数（窗口内） */
        var ok: Int = 0
        var fail: Int = 0
        var windowStartAt: Long = System.currentTimeMillis()
        /** 延迟样本（毫秒，环形，最多 [LAT_SAMPLES]） */
        val lat = ArrayDeque<Long>()
        /** 冷却截止时刻（epoch ms） */
        var cooldownUntil: Long = 0L
        /** 最近一次被拒发的中文原因与时刻（给设置页"腿表"用；0 = 从没被拒过）。 */
        var lastReject: String? = null
        var lastRejectAt: Long = 0L
        /** 被拒发次数（**没发出请求**，所以不会出现在 ok/fail 里；单独计数才能解释"为什么没数据"）。 */
        var refused: Int = 0

        var softFail: Int = 0
        var lastSoftFailAt: Long = 0L
        /** 连续失败次数（成功即清零）：冷却按"连续 N 次"进，不是"失败一次就封" */
        var streakFail: Int = 0
        /** 加权失败累计（预取权重低：攒到同一个阈值要更多次） */
        var failWeight: Double = 0.0
        /**
         * 令牌占用率样本（`1 - tokens/cap`，最多 [OCC_SAMPLES] 条）。
         *
         * 记的是"这一发拿令牌时桶有多空"，给探针算 T1 的 p90：T1 的桶上限被
         * [SourceTiers.tokenCap] 压到 `burst × 0.7`，所以占用率永远到不了 1.0 ——
         * 这是"贴满就没有余量"这条约束的可观测形态。
         */
        val occ = ArrayDeque<Double>()
        /** 成功计数（累计，给日志/探针看趋势） */
        val totalOk = AtomicLong(0)
        val totalFail = AtomicLong(0)
    }

    private val buckets = ConcurrentHashMap<String, Bucket>()

    // ---------------------------------------------------------------- 三层度量
    //
    // 这里只放"闸门自己看得见"的计数：授予令牌的时刻、赢家、T2 顶替。**不猜调用方的意图**——
    // 预取/交互的区分仍由 `NetGate` 的三级令牌给，T2 的"顶替标记"必须由调用方显式打
    // （见 [withBackupKey]），因为只有它知道"这是第几只标的的备用腿"。

    /** 每次授予令牌记一条时刻；统计在飞时只数 [INFLIGHT_TTL_MS] 内的（漏减会自动失效）。 */
    private val grants = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<Long>>()
    private const val INFLIGHT_TTL_MS = 60_000L
    /** 每个源见过的峰值在飞数（诊断/探针断言用）。 */
    private val peakInflight = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    /** `(源, 数据集) → 成为最终返回值的次数`。分母走 `totalOk + totalFail`（拒发不算）。 */
    private val winsByKey = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /**
     * Key 腿的"缺 Key"计数（`src → 次数`）。
     *
     * 为什么单独记：Key 腿（同花顺连板天梯/异动/龙虎榜）无 Key 时**不发请求**，桶里永远 0 ok/0 fail；
     * 只靠腿表只能看出"没样本"，分不清"没有 Key"与"接错了/没调用"。这里记一笔 + 进 `Refusals`，
     * 腿表与诊断就能直接说「缺 Key（keyMissing）」。
     */
    private val keyMissingCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()


    private val userProbeAt = ConcurrentHashMap<String, Long>()


    enum class RefreshReason { USER, BACKGROUND }


    data class RetryPlan(
        val datasets: List<String>,
        /** 本次允许探测的腿（源 id；调用方逐个 `SourceGate.allowProbe(it)`，一次性令牌）。 */
        val allowedLegs: List<String>,
        /** 本次真正清掉冷却的桶数（冷却未到期的桶）。 */
        val clearedBuckets: Int,
        /** 被同源限频（3 秒内已试过）跳过的源。 */
        val rateLimited: List<String>,
        /** 给人看的一行说明（进 RuntimeLog/错误文案）。 */
        val message: String,
    ) {
        val hasProbe: Boolean get() = allowedLegs.isNotEmpty()
    }


    const val USER_RETRY_MIN_INTERVAL_MS = 3_000L


    private val dsStats = ConcurrentHashMap<String, Bucket>()
    /** T2 顶替过的 `(数据集|源|标的)` → 最近一次允许的时刻。 */
    private val t2Takeovers = ConcurrentHashMap<String, Long>()
    private val t2Granted = java.util.concurrent.atomic.AtomicInteger()
    private val t2Blocked = java.util.concurrent.atomic.AtomicInteger()
    /** 本次线程是不是"T2 备用顶替"，值 = 标的键（由 [withBackupKey] 设置）。 */
    @PublishedApi
    internal val backupKey = ThreadLocal<String>()

    /**
     * 打一个"这是一次 T2 备用顶替"的标记，作用域内有效。
     *
     * 为什么不自动推断：闸门只看得见 `SourceSpec` 与线程分级，看不见"这次请求是为哪只标的、
     * 前面几条主力腿是不是都失败了"。让它猜的结果是 T2 被当成主力腿反复打（备用腿变成事故源）。
     * 调用方（能拿到 secid 的那一层）用它在真正顶替的那一次外面包一层。
     */
    inline fun <T> withBackupKey(key: String, block: () -> T): T {
        val prev = backupKey.get()
        backupKey.set(key)
        try {
            return block()
        } finally {
            if (prev == null) backupKey.remove() else backupKey.set(prev)
        }
    }

    /** 当前在飞（[INFLIGHT_TTL_MS] 内授予且未过期）的请求数。 */
    fun inflightNow(src: String): Int {
        val q = grants[src] ?: return 0
        val now = System.currentTimeMillis()
        while (true) {
            val head = q.peek() ?: break
            if (now - head <= INFLIGHT_TTL_MS) break
            q.poll()
        }
        return q.size
    }

    fun inflightPeakOf(src: String): Int = peakInflight[src]?.get() ?: 0

    /**
     * **只归还一个在飞名额，不记账**（R4 B-08）。
     *
     * 为什么需要：在飞名额是在 `tryAcquire` 成功时记的，本来是"谁 `report` 谁还"。
     * 但协程被取消（页面切走/`withTimeout`）或在 `block` 里抛异常时，`report` 根本走不到，
     * 名额就一直挂在 `grants` 里，只能等 `INFLIGHT_TTL_MS`(60s) 过期 ——
     * 这 60 秒里 `inflightNow >= cap` 会**拒发正常请求**（表现：切页后一段时间全源"该源并发已满"）。
     * 所以取消/异常路径要显式还牌：不记成功、不记失败、不动冷却。
     */
    fun releaseGrant(spec: SourceSpec) {
        grants[spec.id]?.poll()
    }


    fun hedgedOf(src: String, dataset: String, market: String? = null): Int {
        val ok = if (market == null) {
            dsStats.entries.sumOf { (k, b) -> if (k.startsWith(src + "|" + dataset)) b.totalOk.get() else 0L }
        } else {
            dsStats[dsKeyOf(src, dataset, market)]?.totalOk?.get() ?: 0L
        }.toInt()
        return (ok - winsOf(src, dataset, market)).coerceAtLeast(0)
    }


    data class AggStats(val ok: Int, val fail: Int, val avgMs: Long, val refused: Int, val samples: Int)

    fun aggregateStats(src: String, market: String? = marketOf()): AggStats {
        val spec = SourceRegistry.byId(src) ?: return AggStats(0, 0, 0L, 0, 0)
        var ok = 0
        var fail = 0
        var refused = 0
        var latSum = 0L
        var latN = 0
        for (b in bucketsOf(spec, market)) {
            synchronized(b) {
                ok += b.ok
                fail += b.fail
                refused += b.refused
                latSum += b.lat.sum()
                latN += b.lat.size
            }
        }
        return AggStats(ok, fail, if (latN == 0) 0L else latSum / latN, refused, ok + fail)
    }

    /** 这个源在所有数据集上"该赢没赢"的合计（给只看源级的摘要用，口径同 [hedgedOf]）。 */
    fun hedgedSum(src: String): Int =
        dsStats.keys.filter { it.startsWith("$src|") }.sumOf { k -> hedgedOf(src, k.substringAfter('|')) }


    private val lastOkByDataset = ConcurrentHashMap<String, Pair<String, Long>>()

    /** 这个数据集上最近一次成功的真源 id（超过 [WIN_ATTRIBUTION_MS] 视为过期）。 */
    fun lastOkSourceOf(dataset: String): String? {
        val e = lastOkByDataset[dataset + mkSeg()] ?: return null
        return if (System.currentTimeMillis() - e.second <= WIN_ATTRIBUTION_MS) e.first else null
    }

    /**
     * 记一次"这条腿赢了"（由 `HybridRepository.run()` 在判赢处调用，一批并发只有一次）。
     *
     * `src` 是复合腿名（`http`/`cls`）时，归因给它最近一次成功的那条**真源**：
     * 否则分子记在 `http`、分母记在 `tencent`，两套名字永远不会相交。
     */
    fun recordWin(src: String, dataset: String) {
        if (src.isBlank()) return
        // 复合腿名（`http`）不是真源：归因给这个数据集上最近一次成功的真源。
        // `SourceMatrix` 里 `http` 是"HTTP 族"的合称，不是任何一个 `SourceSpec`。
        val composite = src == "http" || src == "HTTP"
        val real = if (composite) lastOkSourceOf(dataset) ?: src else src
        winsByKey.computeIfAbsent(winKeyOf(real, dataset)) { java.util.concurrent.atomic.AtomicInteger() }
            .incrementAndGet()
        if (real != src) {
            // 复合腿自己的合计也记一笔（诊断用；UI 只读真源）
            winsByKey.computeIfAbsent(winKeyOf(src, dataset)) { java.util.concurrent.atomic.AtomicInteger() }
                .incrementAndGet()
        }
    }

    /** 分子键：`源|数据集[|市场]`，与 [dsKeyOf] 同一条拼法（两处各写一份必然漂）。 */
    private fun winKeyOf(src: String, dataset: String): String = dsKeyOf(src, dataset)

    /** 归因窗口：一次 `run()` 从首腿到判赢通常 < 3s，超过就认为不是同一次尝试。 */
    const val WIN_ATTRIBUTION_MS = 5_000L

    /**
     * 源级合计（跨所有数据集）。**带市场过滤**：`market == null` 时是"这个源在所有市场"，
     * 否则只数当前市场 —— 否则 A 股 tencent 的胜场会被读成港美 tencent 的命中率。
     */
    fun winsOf(src: String): Int = winsByKey.entries.sumOf { (k, v) ->
        if (!k.startsWith("$src|")) 0 else if (marketOf() == null) v.get() else if (k.endsWith(mkSeg())) v.get() else 0
    }

    /**
     * 某个源在某个数据集上的胜场。[market] 为空 = **跨市场合计**（老调用点与"源级摘要"的语义），
     * 给了市场就只看那一份 —— 这正是 2026-12-03 修"A 股 tencent 的胜场被读进港股"的那一刀。
     */
    fun winsOf(src: String, dataset: String, market: String? = null): Int {
        if (market == null) {
            return winsByKey.entries.sumOf { (k, v) -> if (k.startsWith(src + "|" + dataset)) v.get() else 0 }
        }
        return winsByKey[dsKeyOf(src, dataset, market)]?.get() ?: winsOfLegacy(src, dataset)
    }

    /** 源级胜场（可按市场过滤）；[market] 为空串 = 跨市场合计。 */
    fun winsOf(src: String, market: String): Int = winsByKey.entries.sumOf { (k, v) ->
        if (!k.startsWith("$src|")) 0 else if (market.isBlank()) v.get() else if (k.endsWith(":$market")) v.get() else 0
    }

    /** 兜底：老键（不带市场）里的累计 —— 报表换代时把它算进当前市场，不让历史凭空消失。 */
    private fun winsOfLegacy(src: String, dataset: String): Int = winsByKey["$src|$dataset"]?.get() ?: 0

    /** T2 真正顶替成功的次数 / 被"只许一次"与"没有标记"挡掉的次数。 */
    fun t2TakeoverCount(): Int = t2Granted.get()
    fun t2BlockedCount(): Int = t2Blocked.get()

    /** 某个源（或全部）最近 N 条令牌占用率的 p90；无样本给 -1。 */
    fun occupancyP90(src: String? = null): Double {
        val samples = ArrayList<Double>(256)
        val keys = if (src == null) buckets.keys.toList() else buckets.keys.filter { it.startsWith("$src|") || it == src }
        for (k in keys) {
            val id = k.substringBefore('|')
            if (SourceTiers.of(id) != LegTier.PRIMARY) continue
            val b = buckets[k] ?: continue
            synchronized(b) { samples.addAll(b.occ) }
        }
        if (samples.isEmpty()) return -1.0
        samples.sort()
        val idx = ((samples.size - 1) * 0.9).toInt().coerceIn(0, samples.size - 1)
        return samples[idx]
    }

    /** 探针用：把层相关计数清零（不动 ok/fail 与冷却）。 */
    fun resetTierCounters() {
        winsByKey.clear()
        t2Takeovers.clear()
        t2Granted.set(0)
        t2Blocked.set(0)
        peakInflight.clear()
        grants.clear()
        buckets.values.forEach { b -> synchronized(b) { b.occ.clear() } }
    }

    private fun noteGrant(src: String, tier: LegTier, b: Bucket, spec: SourceSpec) {
        grants.computeIfAbsent(src) { java.util.concurrent.ConcurrentLinkedQueue() }.add(System.currentTimeMillis())
        val now = inflightNow(src)
        val pk = peakInflight.computeIfAbsent(src) { java.util.concurrent.atomic.AtomicInteger() }
        while (true) {
            val cur = pk.get()
            if (now <= cur || pk.compareAndSet(cur, now)) break
        }
        if (tier == LegTier.PRIMARY) {
            // 分母是**名义容量** `burst`，不是被压过的 `tokenCap`：
            // T1 的桶上限被压到 0.7×burst，所以"占用率"结构上永远 ≤0.7 —— 这正是约束的可观测形态。
            // 若拿 tokenCap 当分母，那么"桶被抽干"会读成 100%，与"这部分余量是故意留的"自相矛盾。
            val nominal = spec.burst.coerceAtLeast(1).toDouble()
            synchronized(b) {
                b.occ.addLast(((1.0 - b.tokens / nominal).coerceIn(0.0, 1.0)))
                while (b.occ.size > OCC_SAMPLES) b.occ.removeFirst()
            }
        }
    }

    /**
     * "当前线程上的失败是预取造成的，不算源失败"（见 [withSoftFail]）。
     *
     * 为什么用 ThreadLocal 而不是参数：失败是在 `EastmoneyEndpoints.httpGet` 的 `finally` 里上报的，
     * 那一层离调用点（`warmFor`）隔了 5–6 个函数、40+ 个调用点；给它加参数等于把"这次是不是预取"
     * 一路透传，透传漏一处就会出现"预取失败被记成源失败 → 冷却 → 交互请求被拒"。
     * **代价**：标记只在同一线程有效，所以预取必须钉在单线程调度器上跑（`HybridRepository.warmFor` 已这么做）。
     */
    private val softFail = ThreadLocal<Boolean>()

    /** 在这个块里发生的失败只记 `softFail`，不累计 `fail`、不进冷却、不拉低健康分。 */
    fun <T> withSoftFail(block: () -> T): T {
        val prev = softFail.get()
        softFail.set(true)
        try {
            return block()
        } finally {
            if (prev == null) softFail.remove() else softFail.set(prev)
        }
    }

    /**
     * 挂起版 [withSoftFail]：预取块里有 `suspend` 调用，`withSoftFail` 的 lambda 不是 suspend 的，
     * 直接用会报 "Suspension functions can only be called within coroutine body"。
     *
     * 通过"进入/退出"两个同步函数实现，而不是 `suspend inline`：标志位必须**设置在真正执行请求的那条线程**上
     * （`report` 在 `httpGet` 的 finally 里读它），所以预取钉在单线程调度器上跑（`HybridRepository.warmFor`）。
     */
    fun enterSoftFail(): Boolean? {
        val prev = softFail.get()
        softFail.set(true)
        return prev
    }

    fun exitSoftFail(prev: Boolean?) {
        if (prev == null) softFail.remove() else softFail.set(prev)
    }

    /** 累计的预取软失败次数（诊断/探针用：这些失败**没有**计入任何源的健康分）。 */
    fun softFailTotal(): Long = buckets.values.sumOf { it.softFail.toLong() }

    /** 桶键：`源` 或 `源:类别`（OTHER 不分类，保持旧键，历史数据/探针不受影响）。 */
    private fun keyOf(spec: SourceSpec, cls: EndpointClass): String =
        if (cls == EndpointClass.OTHER) spec.id else spec.id + ":" + cls.key

    /**
     * 报价类按**数据集**分的健康桶（2026-11-28，调度引擎第 ①步）。
     *
     * 为什么只切"健康"，不切令牌：
     *  - 连坐的机制是 `cooldownUntil`/`streakFail` 挂在同一个桶上 —— 11 只 SPDR 代理被限速拒发攒到
     *    三次失败，整桶冷却 60s，于是**指数**也跟着"不可达"。所以冷却与健康分必须按数据集分开。
     *  - 但令牌**不能分**：服务端限流是按主机算的，给 QUOTES/INDICES 各发一份令牌等于把我们对源的
     *    总速率翻倍，最后被源掐回来（"随机少几只"，比连坐更难查）。
     *
     * 只对 `EndpointClass.QUOTE` 生效，其它类别行为逐字节不变。
     */
    private fun stateBucket(spec: SourceSpec, cls: EndpointClass): Bucket {
        if (cls != EndpointClass.QUOTE) return bucket(spec, cls)
        val ds = datasetOf().orEmpty()
        if (ds.isBlank()) return bucket(spec, cls)
        return bucket(spec.id + ":" + cls.key + ":" + ds + mkSeg())
    }

    private fun bucket(key: String) = buckets.getOrPut(key) { Bucket() }
    private fun bucket(spec: SourceSpec, cls: EndpointClass) = bucket(keyOf(spec, cls))

    /** 某个源的所有桶（打分/摘要按源聚合：一个类别挂了，不该让整源在排序里沉底）。 */
    /**
     * 某个源的所有桶。传 [market] 时只取该市场注册的桶（报价类桶键尾是 `:<dataset>:<market>`），
     * 不传则跨市场合计（`marketOf() == null` 的老调用点行为）。
     */
    private fun bucketsOf(spec: SourceSpec, market: String? = null): List<Bucket> =
        buckets.entries.filter { (it.key == spec.id || it.key.startsWith(spec.id + ":")) }.let { list ->
            if (market == null) list.map { it.value }
            else list.filter { e -> e.key.endsWith(":$market") || bucketsCityWide(e.key, spec, market) }
                .map { it.value }
        }

    /**
     * 非报价类桶（`源:类别`）没有市场维，它们**跨市场共用** —— 但那种桶的请求量本来就按源计，
     * 含进任何市场的合计都会把另一市场的流量算过来，所以只在该市场**没有任何专属桶**时兜底计入。
     */
    private fun bucketsCityWide(key: String, spec: SourceSpec, market: String): Boolean =
        key == spec.id || (key.startsWith(spec.id + ":" ) && !key.endsWith(":cn") &&
            !key.endsWith(":hk") && !key.endsWith(":us") && !key.endsWith(":fut") &&
            buckets.none { it.key.endsWith(":$market") })

    /**
     * 取令牌。返回 0 表示"立刻可以发"；返回 >0 表示"建议等这么久再发"
     * （调用方在后台线程可以 `Thread.sleep`，在前台/首屏应该直接换源）。
     * 返回 [Long.MAX_VALUE] 表示该源正在冷却，别等。
     */
    fun acquire(spec: SourceSpec): Long = acquire(spec, EndpointClass.OTHER, 1)


    fun acquire(spec: SourceSpec, cls: EndpointClass, cost: Int, interactive: Boolean = isInteractive()): Long {
        lastCost.set(cost)
        return acquire0(spec, cls, costOf(spec, cost), allowWait = true, interactiveHint = interactive)
    }

    /** 最近一次 [acquire] 的原始成本（诊断用）。 */
    private val lastCost = ThreadLocal<Int>()

    fun lastCost(): Int = lastCost.get() ?: 1

    /** 成本换算成令牌数：至少 1，最多一桶（见 [acquire] 的第 1 条边界）。 */
    private fun costOf(spec: SourceSpec, cost: Int): Double =
        cost.coerceIn(1, SourceTiers.tokenCap(spec).toInt().coerceAtLeast(1)).toDouble()

    /**
     * 取令牌（带端点类别）。返回值语义同旧版：0=立刻可发，>0=建议等待，[Long.MAX_VALUE]=别等。
     *
     * 类别只影响**桶**（冷却/令牌），不影响源级健康分——一个类别被封，源本身仍可能是好的。
     */
    fun acquire(spec: SourceSpec, cls: EndpointClass): Long = acquire0(spec, cls, 1.0)

    /**
     * P1（2026-11-26 夜间实测抓到的）：`allowWait=false` 的调用方**一次都不许睡**。
     *
     * 原来 `acquire0` 里的"要不要就地等"看的是 `isInteractive()`——线程本地的
     * `NetGate` 分级，跟调用方传进 `tryAcquire(interactive = false)` 的意思**不是一回事**。
     * 于是预取线程只要恰好跑在交互分级上，就会在桶空时睡到令牌回补，把
     * "预取立刻让路"这条承诺悄悄作废（实测：burst=1 的腿连发 3 次全部 `allowed=true`，
     * 3 次共等了约 2 秒，而调用方以为自己是 0 等待）。
     */
    private fun acquireNoWait(spec: SourceSpec, cls: EndpointClass, want: Double): Long =
        acquire0(spec, cls, want, allowWait = false, interactiveHint = false)

    private fun acquire0(
        spec: SourceSpec,
        cls: EndpointClass,
        want: Double,
        allowWait: Boolean = true,

        interactiveHint: Boolean = isInteractive(),
    ): Long {
        if (spec.maxQps <= 0.0) return Long.MAX_VALUE
        // 被停用的源：等价于"永久冷却"，返回一个大值让调用方立刻换源（不睡觉、不请求）。
        if (SourceGate.isDisabled(spec.id)) {
            Refusals.note(spec.id, "disabled", 0L); return Long.MAX_VALUE
        }
        val b = bucket(spec, cls)
        // 冷却看**数据集级**的健康桶（报价类），令牌仍从 `(源, 类别)` 桶领 —— 见 stateBucket 的注释。
        val st = stateBucket(spec, cls)
        synchronized(b) {
            val nowMs = System.currentTimeMillis()
            val cd = synchronized(st) { st.cooldownUntil }
            if (cd > nowMs) {
                Refusals.note(keyOf(spec, EndpointClass.OTHER), "cooling", cd - nowMs)
                return cd - nowMs
            }
            refill(b, spec, nowMs)
            // T1 的余量：预取/建库/对冲**不许**吃到底，交互请求可以（见 `SourceTiers.reserve`）。
            val floor = if (!interactiveHint) SourceTiers.reserve(spec) else 0.0
            if (b.tokens - floor >= want) {
                b.tokens -= want
                return 0L
            }
            val need = (want - b.tokens) / spec.maxQps * 1000.0
            // 交互腿：值得等就等（本轮改动的核心）；预取/建库：立刻让路，绝不排队。
            if (allowWait && interactiveHint && need <= INTERACTIVE_WAIT_MS) {
                return if (waitForToken(spec, cls, b, need.toLong(), want, st)) 0L else INTERACTIVE_WAIT_MS
            }
            if (need > WAIT_CAP_MS) Refusals.note(keyOf(spec, cls), "rate", need.toLong(), tierLabel())
            return need.toLong().coerceIn(1L, WAIT_CAP_MS + 1)
        }
    }


    private fun isInteractive(): Boolean =
        runCatching { com.ceres.data.axdata.NetGate.currentTier() == com.ceres.data.axdata.NetGate.Tier.INTERACTIVE }
            .getOrDefault(true)

    private fun tierLabel(): String =
        runCatching { com.ceres.data.axdata.NetGate.currentTier().label }.getOrDefault("interactive")

    /**
     * 就地等一个令牌（交互腿专用）：按 20ms 粒度轮询，最多 [INTERACTIVE_WAIT_MS]。
     *
     * 不用 `Thread.sleep(need)` 一把睡完：期间可能有别的交互请求把令牌放回来，
     * 也可能这个源刚被判冷却——两种情况都该立刻结束等待。
     * 调用方保证只在后台线程进来（`Em.httpGet` 的阻塞路径）。
     */
    private fun waitForToken(
        spec: SourceSpec,
        cls: EndpointClass,
        b: Bucket,
        needMs: Long,
        want: Double = 1.0,
        /** 数据集级健康桶（报价类才与 [b] 不同）：冷却只看它，令牌只看 [b]。 */
        st: Bucket = b,
    ): Boolean {
        val deadline = System.currentTimeMillis() + INTERACTIVE_WAIT_MS.coerceAtLeast(needMs)
        val started = System.currentTimeMillis()
        val who = if (cls == EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}"
        var waited = 0L
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
                synchronized(b) {
                    val nowMs = System.currentTimeMillis()
                    val cdLeft = synchronized(st) { st.cooldownUntil }
                    if (cdLeft > nowMs) {
                        val left = cdLeft - nowMs
                        Refusals.note(keyOf(spec, cls), "cooling", left, tierLabel())
                        // 拒发原因必须是人话并且透到腿表：只写 `cooling` 这种英文码，
                        // 设置页与 RuntimeLog 里看到的是"没数据"而不是"这个源还在冷却 2 分钟"。
                        markRefused(b, "$who 冷却中 ${(left + 999) / 1000}s（就地等待放弃）", spec)
                        return false
                    }
                    refill(b, spec, nowMs)
                    if (b.tokens >= want) {
                        b.tokens -= want
                        waited = System.currentTimeMillis() - started
                        com.ceres.data.axdata.NetGate.recordInteractiveWait(keyOf(spec, cls), waited)
                        return true
                    }
                }
            }
            waited = System.currentTimeMillis() - started
            com.ceres.data.axdata.NetGate.recordInteractiveWait(keyOf(spec, cls), INTERACTIVE_WAIT_MS)
            Refusals.note(keyOf(spec, cls), "rate-wait-timeout", waited, tierLabel())
            markRefused(b, "$who 限速排队超时（已等 ${waited}ms，每秒上限 ${spec.maxQps} 次）", spec)
            return false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            markRefused(b, "$who 等待令牌时线程被中断（请求没发出去）", spec)
            return false
        }
    }

    /**
     * 记一次"被自己拒发"：线程本地原因 + 桶内台账。**不碰 ok/fail、不碰冷却、不碰健康分**
     * —— 拒发是我们自己不发，源没有错。`refused` 单独计数才能在腿表里解释"为什么没数据"。
     */
    private fun markRefused(b: Bucket?, reason: String, spec: SourceSpec? = null) {
        lastReject.set(reason)
        if (b != null) synchronized(b) {
            b.lastReject = reason
            b.lastRejectAt = System.currentTimeMillis()
            b.refused++
        }
        // 展示层也要能按数据集看"被自家闸门挡了多少"。数据集取自**当前协程**（由 `inDataset` 设置），
        // 拿不到就不记——不猜。
        mirrorDsRefused(spec, SourceScheduler.datasetOf(), reason)
    }


    fun tryAcquire(
        spec: SourceSpec,
        cls: EndpointClass = EndpointClass.OTHER,
        interactive: Boolean = true,
        maxWaitMs: Long = INTERACTIVE_MAX_WAIT_MS,
        /**
         * 这一次请求要花几个令牌（= 这条 URL 里塞了几个符号）。
         *
         * 为什么要么：上游服务的限速是按**符号数**算的（新浪 `isRateLimited(key, 300, 60, symbols.length)`），
         * 一条"200 只票"的批量请求与一条单票请求对服务端的压力差 200 倍。按 1 记账会让
         * 批量腿拿到远超配额的吞吐，然后被对方按实际符号数掐掉——表现是"偶发整批失败"，最难查。
         */
        cost: Int = 1,
    ): Decision {
        val who = if (cls == EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}"
        if (spec.maxQps <= 0.0) return reject("$who 已禁用（maxQps<=0）", spec)
        if (SourceGate.isDisabled(spec.id)) return reject("${spec.id} 已被用户停用", spec)
        val tier = SourceTiers.of(spec)
        // ① 并发上限：同一条源同时在飞的请求数封顶（默认 min(burst,4)，高风险源 1–2）。
        //    为什么必须在这里挡：源侧的限速是按"并发+速率"一起算的，令牌只约束了后者；
        //    24 只票一次轮询全压上去，令牌够、对方照样掐。
        val cap = SourceTiers.concurrencyCap(spec)
        val now0 = System.currentTimeMillis()
        if (inflightNow(spec.id) >= cap) {
            return reject(bucket(spec, cls), "$who 该源并发已满（上限 $cap 个同时进行，此刻 ${inflightNow(spec.id)} 个）")
        }
        // ② T2 的两条硬约束：必须带"备用顶替"标记；同 (数据集,标的) 窗口内只许一次。
        //    没有标记就挡掉——否则 T2 会顺着腿表被当成主力腿反复打（备用腿变成新事故源）。
        val bk = backupKey.get()
        val t2Key = if (bk.isNullOrBlank()) null else "${SourceScheduler.datasetLabelOf()}|${spec.id}|$bk"
        if (tier == LegTier.BACKUP) {

            // 这一条必须写在 BACKUP 分支的**内部**——写成 `else if` 时后一个分支永远到不了。
            val prefetchCtx = runCatching {
                com.ceres.data.axdata.NetGate.currentTier() == com.ceres.data.axdata.NetGate.Tier.PREFETCH
            }.getOrDefault(false)
            if (prefetchCtx) {
                t2Blocked.incrementAndGet()
                return reject(bucket(spec, cls), "$who 是 T2 备用腿，预取队列不许用它（${SourceScheduler.datasetLabelOf()}）")
            }
            if (t2Key == null) {
                t2Blocked.incrementAndGet()
                return reject(bucket(spec, cls), "$who 是 T2 备用腿但没有顶替标记（T2 不许站主力位、不许进预取）")
            }
            val prev = t2Takeovers[t2Key]
            if (prev != null && now0 - prev < SourceTiers.T2_ONCE_WINDOW_MS) {
                t2Blocked.incrementAndGet()
                val left = (SourceTiers.T2_ONCE_WINDOW_MS - (now0 - prev) + 999) / 1000
                return reject(bucket(spec, cls), "$who 备用腿本窗口已顶过一次（$t2Key，还差 ${left}s 才允许再顶）")
            }
        }
        val b = bucket(spec, cls)
        val st = stateBucket(spec, cls)
        val budget = if (interactive) maxWaitMs.coerceAtLeast(0L) else 0L
        // 等待预算按**墙钟**算，不按"本函数自己睡了多少"（R4 B-12）。
        // `acquire(...)` 内部还有一层就地等待（`waitForToken`，最多 INTERACTIVE_WAIT_MS），
        // 那段时间不计进旧的 `slept`，于是 4 轮循环最坏能睡到 4×1200ms ≈ 4.8s，
        // 一屏数据的感知上限（1200ms）形同虚设。
        val t0 = System.currentTimeMillis()
        var rounds = 0
        while (rounds++ < 4) {
            val now = System.currentTimeMillis()
            val slept = now - t0
            val cd = synchronized(st) { (st.cooldownUntil - now).coerceAtLeast(0L) }
            if (cd > 0L) {
                if (slept + cd <= budget) {
                    runCatching { Thread.sleep(cd) }
                    continue
                }
                return reject(b, "$who 冷却中 ${(cd + 999) / 1000}s", spec)
            }
            // 预取/建库（interactive=false）走 no-wait 通道：`budget` 已经是 0，
            // 但如果这里还调 `acquire`，桶空时它仍可能就地睡到回补（见 acquireNoWait 的注释）。
            val wait = if (interactive) acquire(spec, cls, cost, interactive = true)
            else acquireNoWait(spec, cls, costOf(spec, cost))
            if (wait <= 0L) {
                noteGrant(spec.id, tier, b, spec)
                if (tier == LegTier.BACKUP && t2Key != null) {
                    t2Takeovers[t2Key] = System.currentTimeMillis()
                    t2Granted.incrementAndGet()
                }
                return Decision(0L, null)
            }
            if (wait == Long.MAX_VALUE) return reject(b, "$who 已停用/无配额", spec)
            if (System.currentTimeMillis() - t0 + wait <= budget) {
                runCatching { Thread.sleep(wait) }
                continue
            }
            return reject(b, "$who 限速拒发（需等 ${wait}ms）", spec)
        }
        return reject(b, "$who 排队超时（已等 ${System.currentTimeMillis() - t0}ms）", spec)
    }

    /** 补充令牌（按经过的时间 × 每秒速率，容量封顶 [SourceSpec.burst]）。 */
    private fun refill(b: Bucket, spec: SourceSpec, nowMs: Long) {
        val nowNs = System.nanoTime()
        if (!b.initialized) {
            // 开局即满桶：手机冷启动第一屏要能连发 burst 个请求，不该因为"桶还没补"就先睡 125ms。
            // 注意"满"指 [SourceTiers.tokenCap]（T1 = 0.7×burst），不是 spec.burst。
            b.tokens = SourceTiers.tokenCap(spec)
            b.initialized = true
            b.lastRefillNs = nowNs
            return
        }
        val elapsedMs = ((nowNs - b.lastRefillNs) / 1_000_000L).coerceAtLeast(0L)
        if (elapsedMs > 0) {
            b.tokens = (b.tokens + elapsedMs * spec.maxQps / 1000.0).coerceAtMost(SourceTiers.tokenCap(spec))
            b.lastRefillNs = nowNs
        }
        if (nowMs - b.windowStartAt >= WINDOW_MS) {
            b.ok = 0
            b.fail = 0
            b.windowStartAt = nowMs
        }
    }

    /**
     * 上报一次结果。`ok=false` 会按 `spec.cooldownMs` 触发整源冷却，
     * 并把失败原因写进 `RuntimeLog`（`Kind.FALLBACK`），方便事后看"到底是被封还是超时"。
     */
    fun report(spec: SourceSpec, ok: Boolean, ms: Long, detail: String = "") =
        // 自动带上当前协程的数据集键：这些调用点（THS/百度/新浪港美批量）都是"已经在某个
        // `inDataset` 里"的阻塞代码，自己不知道数据集，靠上下文传下来才是唯一不会猜错的来源。
        // 以前这里不带 dataset，于是它们的请求只进 `(源, 类别)` 桶，腿表上恒「未使用」

        report(spec, EndpointClass.OTHER, ok, ms, detail, dataset = datasetOf())

    /**
     * 上报结果（带端点类别）：冷却只封**这个类别**的桶。
     *
     * 关键区别：`push2` 的行情端点被 WAF 断连，不该让同 host 的 `clist` 榜单陪葬——
     * 它们在服务端是两套限流规则（实测榜单 1 QPS 能过、行情 0/10）。
     */
    fun report(
        spec: SourceSpec,
        cls: EndpointClass,
        ok: Boolean,
        ms: Long,
        detail: String = "",
        weight: Double = INTERACTIVE_WEIGHT,
        /**
         * 这条请求属于哪个数据集（`QUOTES`/`BARS`/`BOARDS`…，取 `DayPolicy.Dataset.name` 或
         * `SourceMatrix.Api.name`）。给了就额外镜像进 `(源, 数据集)` 统计桶供腿表/散点图使用；
         * 不给（null）就只记旧的 `(源, 类别)` 桶——老调用点行为完全不变。
         */
        dataset: String? = null,
    ) {
        // 一次请求结束 → 让出一个在飞名额。不释放的话"该源并发已满"会一直挂到
        // `INFLIGHT_TTL_MS`（60s）才自动过期，期间正常请求全被自家闸门挡掉。
        grants[spec.id]?.poll()

        // 如果照常记 fail，就会形成「后台预取撞限速 → 记失败 → 冷却 → 交互请求反而被拒」

        if (!ok && softFail.get() == true) {
            val soft = bucket(spec, cls)
            synchronized(soft) {
                soft.softFail++
                soft.lastSoftFailAt = System.currentTimeMillis()
            }
            // 预取软失败虽然不进健康分，但"这条源在这个数据集上被问过、没成"仍是事实，
            // 展示层要能看见（否则预取永远显示 0 请求、像没接线）。
            if (dataset != null) mirrorDs(spec, dataset, ok = false, ms = ms)
            return
        }
        // R4 B-09：QUOTE 类请求以前记在**共享**的 `src:quote` 桶里，而冷却判定读的是
        // `stateBucket`（`src:quote:<dataset>:<market>`）—— 于是"一个数据集失败 → 另一个数据集的成功
        // 把 streakFail/failWeight 清零"，两条互不相干的数据集互相洗账，冷却永远攒不起来
        // （或反之被拖累）。现在**计数直接落在数据集专属桶**（`datasetOf()` 为空时
        // `stateBucket` 原样返回共享桶，老行为不变），共享桶只作对外聚合视图（见下面的镜像）。
        val b = stateBucket(spec, cls)
        var gainedData = false
        var gainedTag = ""
        synchronized(b) {
            refill(b, spec, System.currentTimeMillis())
            if (ok) {
                // 必须在清零**之前**取：这两行下面的 `streakFail = 0` / `cooldownUntil = 0`
                // 会把"刚才还在坏"这个事实抹掉，之后再判就永远是"没恢复"。
                val wasDegraded = b.streakFail > 0 || b.cooldownUntil > System.currentTimeMillis()
                b.ok++
                b.totalOk.incrementAndGet()
                b.streakFail = 0
                b.failWeight = 0.0
                // 真有请求成功了，说明"冷却"这个判断已经过时：立刻解封，
                // 并且**连续计数与权重都清零**（只解封不清计数的话，长期跑仍会攒到阈值）。

                b.cooldownUntil = 0L
                b.lat.addLast(ms.coerceAtLeast(0))
                while (b.lat.size > LAT_SAMPLES) b.lat.removeFirst()
                // **只在"从坏到好"那一刻叫醒 UI**，不再每次成功都推。
                //
                // 2026-11-26 实测的问题：这一行原来是无条件 `gainedData = true`，而它挂在
                // `report(ok=true)` 上——也就是**每一条腿每一次成功**都发一次全局脉冲
                // （`dataset = null` 对谁都算有关）。一次首屏二三十条请求 = 二三十次

                //
                // 现在只在真有恢复时推：刚从冷却里出来，或者失败连续次数不清零就直接好了。
                // 数据到手≠要重取——真正该重取的是"换了腿/补到了缺的那块"，
                // 那两条路径在 `HybridRepository` 里各自 `bumpScoped`（带数据集与 secid）。
                gainedData = wasDegraded
                if (gainedData) {
                    gainedTag = if (cls == EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}"
                }
            } else {
                b.fail++
                b.totalFail.incrementAndGet()
                val now = nowMs()
                // 超过衰减窗口的失败不算"连续"：一次误报不该在半小时后还替我们做决定
                if (b.lastFailAt > 0L && now - b.lastFailAt > FAIL_DECAY_MS) {
                    b.streakFail = 0
                    b.failWeight = 0.0
                }
                b.lastFailAt = now
                b.streakFail++
                b.failWeight += weight.coerceIn(0.05, 1.0)
                // 连续失败攒够阈值才进冷却（预取权重低 → 需要更多次）
                if (spec.cooldownMs > 0 && b.failWeight >= COOLDOWN_AFTER) {
                    b.cooldownUntil = System.currentTimeMillis() + spec.cooldownMs
                }
            }
        }
        // 报价类：把数据集级状态**反向**镜像到共享桶，只为"按源汇总"的读法（腿表/设置页/散点）
        // 仍能看到量级。方向反了正是 B-09 的一半：以前是共享桶 → 数据集桶（单向复制），
        // 共享桶才是真账本，所以别处的成功会把本处的失败抹平。
        if (cls == EndpointClass.QUOTE && b !== bucket(spec, cls)) {
            val agg = bucket(spec, cls)
            synchronized(agg) {
                agg.ok = b.ok
                agg.fail = b.fail
                agg.totalOk.set(b.totalOk.get())
                agg.totalFail.set(b.totalFail.get())
                agg.streakFail = b.streakFail
                agg.failWeight = b.failWeight
                agg.cooldownUntil = b.cooldownUntil
                agg.lastFailAt = b.lastFailAt
            }
        }
        if (dataset != null) {
            mirrorDs(spec, dataset, ok = ok, ms = ms)
            // 记一笔"这个数据集上真的成功了哪个源"：复合腿（`http`）判赢时用它归因。

            if (ok) lastOkByDataset[dataset + mkSeg()] = spec.id to System.currentTimeMillis()
        }
        if (gainedData) {

            // 没给就按端点类别推一个最接近的数据集，实在映射不出来（`OTHER`）才回退全局。
            //
            // 为什么不直接全局：恢复本身是源级事件，但**被叫醒的代价**是页面级——收盘后
            // `PollPolicy` 不轮询，一次多余的全局脉冲就是一次白重组 + 一次缓存重取；
            // 而按类别映射到数据集，能保证"TENCENT 的 kline 腿恢复了"只叫醒要 BARS 的页面。
            val ds = dataset ?: datasetOfClass(cls)
            if (ds == null) {
                com.ceres.data.DataPulse.bump("recover:$gainedTag")
            } else {
                com.ceres.data.DataPulse.bumpScoped(ds, emptyList(), "recover:$gainedTag")
            }
        }
        if (!ok && spec.cooldownMs > 0) {
            val tag = if (cls == EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}"
            RuntimeLog.event(
                RuntimeLog.Kind.FALLBACK, "cooldown:" + tag,
                (detail.ifBlank { "cooldown ${spec.cooldownMs}ms" }) +
                    "（连续失败 ${b.streakFail} 次，权重 ${"%.2f".format(b.failWeight)}）", ms, 0, false,
            )
        }
    }

    /**
     * 端点类别 → 最接近的数据集名（`SourceMatrix.Api.name`）。
     *
     * 只用于"没有显式 dataset 时"的脉冲作用域（恢复脉冲）。**映射不出来就返回 null**
     * ——调用方会退化成全局脉冲：宁可多叫醒几个页面，也不能把恢复事件记到一个错的数据集上
     * （记错了不会报错，只会让真正需要刷新的页面永远等不到叫醒）。
     */
    private fun datasetOfClass(cls: EndpointClass): String? = when (cls) {
        EndpointClass.QUOTE -> "QUOTES"
        EndpointClass.KLINE -> "BARS"
        EndpointClass.TREND -> "TRENDS"
        EndpointClass.LIST -> "RANK"
        EndpointClass.BOARD -> "BOARDS"
        EndpointClass.NEWS -> "NEWS"
        // RANK 这一类既跑榜单也跑涨跌家数（BREADTH），一个名字对不上两种数据集 → 交给全局脉冲
        EndpointClass.RANK -> null
        EndpointClass.OTHER -> null
    }

    /** 把一次结果镜像进 `(源, 数据集)` 展示桶（不动令牌、不动冷却、不进健康分）。 */
    private fun mirrorDs(spec: SourceSpec, dataset: String, ok: Boolean, ms: Long) {
        val b = dsStats.computeIfAbsent(dsKeyOf(spec.id, dataset)) { Bucket() }
        synchronized(b) {
            if (ok) {
                b.ok++
                b.totalOk.incrementAndGet()
                b.lat.addLast(ms.coerceAtLeast(0))
                while (b.lat.size > LAT_SAMPLES) b.lat.removeFirst()
            } else {
                b.fail++
                b.totalFail.incrementAndGet()
                b.lastFailAt = nowMs()
            }
        }
    }

    /**
     * 由**绕开闸门**的腿（通达信二进制、tushare 直连）上报"我在这个数据集上打过一次"。
     *
     * 和 `report()` 的区别：不动令牌、不动冷却、不进健康分，**只写展示统计**。
     * 这些腿没有 HTTP 出口，闸门那条路根本不会为它们记数，散点图于是永远缺一个点。
     */
    fun noteDatasetStats(src: String, dataset: String, ok: Boolean, ms: Long) {
        val spec = SourceRegistry.byId(src) ?: return
        mirrorDs(spec, dataset, ok = ok, ms = ms)
    }
    /**
     * 绕闸门的腿（或闸门内部的预算）自己报告"这次没有发出去（额度用尽/缺 Key）"。
     * 只记拒发（refused），不算请求、不算失败、不进冷却 —— 腿表因此能说「被自家额度挡了 N 次」
     * 而不是每次都显示「未使用 0 次」（那会让人以为这条腿根本没接上）。
     */
    fun noteDatasetRefused(src: String, dataset: String, reason: String) {
        val spec = SourceRegistry.byId(src) ?: return
        mirrorDsRefused(spec, dataset, reason)
    }

    /**
     * 当前正在处理的数据集**键**（`QUOTES`/`BARS`/`BOARDS`…，取 `SourceMatrix.Api.name`）。
     *
     * 为什么不许用全局 `@Volatile`：一个页面会并发拉好几个数据集（自选页同时要 QUOTES + TRENDS），
     * 全局变量的结果是"后开始的覆盖前一个的名"，请求被记到别的数据集名下（2026-12-02 实测
     * 「QUOTES 的请求记进 BARS」）；`inDataset` 的 `finally` 恢复更糟，它会把别人刚设的值写回去。
     *
     * 为什么不用裸 `java.lang.ThreadLocal` 当唯一手段：协程会跨线程恢复（`withContext(io)` 之后
     * 换了线程，标签就丢）。所以取 `java.lang.ThreadLocal` + **`asContextElement()`** 的组合：
     * 挂起协程靠上下文携带（换线程不丢、并发互不干扰），而 `Em.httpGet` 那种**非挂起**的阻塞
     * 代码跑在同一线程上，直接 `get()` 就能读到 —— 两种调用形态都必须成立。
     */
    private val dsKeyLocal = java.lang.ThreadLocal<String?>()
    private val dsLabelLocal = java.lang.ThreadLocal<String?>()
    /**
     * 当前请求属于哪个**市场**（`cn`/`hk`/`us`/`fut`）。
     *
     * 为什么必须有：健康桶、展示统计、命中率分子分母原来是**按源切**的，A 股与港美共用同一个
     * `tencent`（同一个 host、同一个 SourceSpec），于是 A 股 tencent 连挂两次会把港股 tencent
     * 一起打成冷却，命中率也是两边的和（2026-12-03 实测）。令牌桶**不能**按市场再切一份
     * （服务端限流按主机算），所以只切健康与展示。
     */
    private val dsMarketLocal = java.lang.ThreadLocal<String?>()

    /** 当前协程/线程的数据集键；不在任何 `inDataset` 里返回 null（不猜）。 */
    fun datasetOf(): String? = dsKeyLocal.get()?.takeIf { it.isNotBlank() }

    /** 当前协程/线程的市场标签；没设过返回 null（老调用点与探针因此保持原键空间）。 */
    fun marketOf(): String? = dsMarketLocal.get()?.takeIf { it.isNotBlank() }

    /** 市场后缀（`:cn`），没设市场就是空串 —— 保证 `A 股与港美同源` 只在**都标了市场**时才分开。 */
    private fun mkSeg(): String = marketOf()?.let { ":" + it } ?: ""

    /**
     * 展示桶的键：`源|数据集[|市场]`。
     *
     * 显式传 [market] 是给**离线读取**用的（设置页腿表按市场展示时要看哪个市场的数据，
     * 而它跑在 UI 线程、没有请求上下文）。不传则用当前请求上下文，两处拼法必须一致。
     */
    fun dsKeyOf(src: String, dataset: String, market: String? = null): String {
        val m = market ?: marketOf()
        return if (m.isNullOrBlank()) src + "|" + dataset else src + "|" + dataset + "|" + m
    }


    fun noteLegWin(src: String, dataset: String) {
        if (src.isBlank() || dataset.isBlank()) return
        recordWin(src, dataset)
    }

    /**
     * Key 腿无 Key：记一笔"缺 Key"（不发请求、不进冷却、不改健康分）。
     *
     * 调用方（HybridRepository 的 limitUpLadder/anomalies/dragonTiger 包装）在无 Key 时调它，
     * 然后返回显式 `Result.Err`。腿表读 [keyMissingCount] 与 `KeyStore.usableReason` 显示「缺 Key」行。
     */
    fun noteKeyMissing(src: String, dataset: String, feature: String = "") {
        keyMissingCounts.computeIfAbsent(src) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        runCatching {
            Refusals.note(src, "缺 Key（keyMissing）", 0L, "key", dataset)
            RuntimeLog.event(
                kind = RuntimeLog.Kind.FALLBACK,
                api = "keyMissing:$src",
                detail = if (feature.isBlank()) "缺 Key，未发请求" else "$feature 需要 Key，未发请求",
                ms = 0L,
                bytes = 0,
                ok = false,
            )
        }
    }

    /** 某个源累计的"缺 Key"次数（腿表/探针用；0 = 没缺过或从未调用）。 */
    fun keyMissingCount(src: String): Int = keyMissingCounts[src]?.get() ?: 0

    /** 当前所有源的缺 Key 计数快照（诊断/探针用）。 */
    fun keyMissingSnapshot(): Map<String, Int> = keyMissingCounts.mapValues { it.value.get() }

    /** 数据集 → 端点类别（与 `SourceAdmin.clsOf` 同表；gate 不能反向依赖 SourceAdmin，故留一份）。 */
    private fun clsOfDataset(dataset: String): EndpointClass = when (dataset) {
        "QUOTES", "INDICES", "GLOBAL" -> EndpointClass.QUOTE
        "BARS" -> EndpointClass.KLINE
        "TRENDS" -> EndpointClass.TREND
        "RANK", "BREADTH" -> EndpointClass.RANK
        "BOARDS" -> EndpointClass.BOARD
        "CONSTITUENTS" -> EndpointClass.LIST
        "NEWS" -> EndpointClass.NEWS
        else -> EndpointClass.OTHER
    }


    fun requestUserRetry(
        datasets: Collection<String>,
        market: com.ceres.data.MarketMode = com.ceres.data.MarketMode.CN,
    ): RetryPlan {
        val dsList = datasets.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
        if (dsList.isEmpty()) return RetryPlan(emptyList(), emptyList(), 0, emptyList(), "无相关数据集，未清冷却")
        val now = System.currentTimeMillis()
        val allowed = LinkedHashSet<String>()
        val rateLimited = ArrayList<String>()
        // 源 → 它在本页相关数据集里的 (dataset, cls) 列表：同一源的多个类别桶都要清（报价与 K 线是两桶），
        // 但限频按源算一次（防连点）。
        val bySrc = LinkedHashMap<String, LinkedHashSet<Pair<String, EndpointClass>>>()
        for (ds in dsList) {
            val sources = LinkedHashSet<String>()
            sources.addAll(com.ceres.data.LegRegistry.candidatesFor(ds, market))
            sources.addAll(
                com.ceres.data.LegRegistry.overflowLegs(ds, market).map { it.source }
            )
            val cls = clsOfDataset(ds)
            for (src in sources) {
                if (SourceRegistry.byId(src) == null) continue
                bySrc.getOrPut(src) { LinkedHashSet() }.add(ds to cls)
            }
        }
        var cleared = 0
        for ((src, pairs) in bySrc) {
            val last = userProbeAt[src]
            if (last != null && now - last >= 0L && now - last < USER_RETRY_MIN_INTERVAL_MS) {
                rateLimited += src
                continue
            }
            for ((ds, cls) in pairs) cleared += clearCooldownBuckets(src, ds, cls, now)
            userProbeAt[src] = now
            allowed += src
        }
        val msg = buildString {
            append("用户刷新：清 ").append(cleared).append(" 个冷却桶，允许探测 ")
            append(if (allowed.isEmpty()) "无" else allowed.joinToString("/"))
            if (rateLimited.isNotEmpty()) append("（同源限频跳过 ").append(rateLimited.joinToString("/")).append("）")
        }
        return RetryPlan(dsList, allowed.toList(), cleared, rateLimited, msg)
    }

    /** 清某个源在某个 dataset 桶上的 `cooldownUntil`（只动冷却，不动 failWeight/streakFail/lastReject）。 */
    private fun clearCooldownBuckets(
        src: String,
        dataset: String,
        cls: EndpointClass,
        now: Long,
    ): Int {
        var cleared = 0
        for ((k, b) in buckets) {
            val hit = if (cls == EndpointClass.QUOTE) {
                // 报价类有 dataset 作用域桶 `src:quote:DS:market`，以及无 dataset 上下文的旧桶 `src:quote`
                k == "$src:quote" || k == "$src:quote:$dataset" || k.startsWith("$src:quote:$dataset:")
            } else {
                // 其它类别桶按 `src:clsKey` 共享（服务端限流本来按端点族算）；OTHER 的键就是 src 本身
                val base = if (cls == EndpointClass.OTHER) src else "$src:${cls.key}"
                k == base || (cls != EndpointClass.OTHER && k.startsWith("$base:"))
            }
            if (!hit) continue
            synchronized(b) {
                if (b.cooldownUntil > now) {
                    b.cooldownUntil = 0L
                    cleared++
                }
            }
        }
        return cleared
    }


    fun clearUserProbeState() {
        userProbeAt.clear()
    }

    /** 当前协程/线程的数据集中文标签（只给日志与拒发台账加人话）；拿不到返回 null。 */
    fun datasetLabelOf(): String? = dsLabelLocal.get()?.takeIf { it.isNotBlank() }

    /**
     * 当前线程的数据集键/标签（**仅给阻塞代码与探针**用）。
     *
     * 为什么保留这两个属性：`Em.httpGet` 那种非挂起调用、以及探针（`fun main` 里直接跑）
     * 没有协程上下文可挂，只能写当前线程。**挂起路径一律走 [inDataset]**
     * —— 它会随协程一起搬，并发拉两个数据集时不会互相改名（2026-12-02 修的根因）。
     */
    var datasetKeyForThread: String
        get() = dsKeyLocal.get().orEmpty()
        set(value) { if (value.isBlank()) dsKeyLocal.remove() else dsKeyLocal.set(value) }

    var datasetHintForThread: String
        get() = dsLabelLocal.get().orEmpty()
        set(value) { if (value.isBlank()) dsLabelLocal.remove() else dsLabelLocal.set(value) }

    /** 阻塞版 `inDataset`：给"本来就是阻塞 IO、没有协程上下文"的调用点（探针、`Em.httpGet` 的调用方）。 */
    fun <T> inDatasetBlocking(dataset: String, label: String? = null, block: () -> T): T {
        val oldKey = dsKeyLocal.get()
        val oldLabel = dsLabelLocal.get()
        dsKeyLocal.set(dataset)
        dsLabelLocal.set(label ?: dataset)
        return try {
            block()
        } finally {
            if (oldKey.isNullOrBlank()) dsKeyLocal.remove() else dsKeyLocal.set(oldKey)
            if (oldLabel.isNullOrBlank()) dsLabelLocal.remove() else dsLabelLocal.set(oldLabel)
        }
    }


    /**
     * 在"某个数据集"的上下文里跑一段挂起代码：期间所有经闸门的请求都会把结果记进
     * `(源, 数据集)` 的展示统计。**不影响**限速（令牌/冷却仍在类别桶里）。
     *
     * 为什么需要它：`HybridRepository.run()` 会自己设置数据集键，但港美/东财那几条仓库
     * 是直接调 HTTP 腿、没有经过 `run()` 的 —— 不包一层，它们的请求只能记进类别桶，
     * 设置页于是看到"同一条源每个数据集数字一样"。
     */
    suspend fun <T> inDataset(
        dataset: String,
        label: String? = null,
        market: String? = null,
        block: suspend () -> T,
    ): T {
        // 这三个 ThreadLocal 是 `ThreadContextElement`：`withContext` 结束时自动恢复成外层的值，
        // 不需要（也不能）自己存 prev —— 旧写法 `finally { datasetKey = prev }` 在并发下会把
        // 别人刚设的标签改回去（2026-12-02 实测）。
        // 市场缺省沿用外层（不传 = 不切市场 = 老键空间，探针与旧调用点因此零破坏）。
        return withContext(
            dsKeyLocal.asContextElement(dataset) +
                dsLabelLocal.asContextElement(label ?: dataset) +
                dsMarketLocal.asContextElement(market ?: marketOf()),
        ) { block() }
    }

    /**
     * 跨市场把同一 `(源, 数据集)` 的桶合起来（market 为空时用）。
     *
     * 为什么要合而不是随便挑一个：`tencent` 同时服务 CN/HK/US，老调用点问"tencent 在 QUOTES 上
     * 表现如何"时语义上是**整机合计**；随便挑一个市场会让数字随最后请求的市场跳动。
     */
    private fun datasetStatsAgg(src: String, dataset: String): BucketStats? {
        val prefix = src + "|" + dataset
        val hit = dsStats.entries.filter { it.key.startsWith(prefix) }
        if (hit.isEmpty()) return null
        var ok = 0; var fail = 0; var refused = 0
        var latSum = 0L; var latN = 0
        var lastReject: String? = null; var lastRejectAt = 0L
        var totalOk = 0L; var totalFail = 0L
        for ((_, b) in hit) synchronized(b) {
            ok += b.ok; fail += b.fail; refused += b.refused
            latSum += b.lat.sum(); latN += b.lat.size
            if (b.lastRejectAt > lastRejectAt) { lastRejectAt = b.lastRejectAt; lastReject = b.lastReject }
            totalOk += b.totalOk.get(); totalFail += b.totalFail.get()
        }
        return BucketStats(
            ok = ok, fail = fail, avgMs = if (latN == 0) 0L else latSum / latN,
            totalOk = totalOk.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            totalFail = totalFail.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            cooldownMs = 0L, lastReject = lastReject, lastRejectAtMs = lastRejectAt,
            quotaLeft = 0, refused = refused,
        )
    }

    /** 某个源在某个数据集上的展示统计（没打过就是空桶，返回 null 让调用方回落）。 */
    fun datasetStats(spec: SourceSpec, dataset: String, market: String? = null): BucketStats? {
        // market 为空 → **跨市场合计**（老调用点/源级摘要语义）；给了市场才只看那一份。
        if (market == null) return datasetStatsAgg(spec.id, dataset)
        // 先找该市场**专属桶**；找不到才退到"不带市场的旧键"（升级前写的历史 + 探针直接写的那份）。
        // 退的时候**不做跨市场合计** —— 那正是要修的连坐。
        val b = dsStats[dsKeyOf(spec.id, dataset, market)]
            ?: dsStats[spec.id + "|" + dataset]
            ?: return null
        val cls = EndpointClass.OTHER
        return synchronized(b) {
            BucketStats(
                ok = b.ok, fail = b.fail,
                avgMs = if (b.lat.isEmpty()) 0L else b.lat.sum() / b.lat.size,
                totalOk = b.totalOk.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                totalFail = b.totalFail.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                cooldownMs = 0L, lastReject = b.lastReject, lastRejectAtMs = b.lastRejectAt,
                quotaLeft = 0, refused = b.refused,
            )
        }.also { _ -> cls }
    }

    /** 探针用：把 `(源, 数据集)` 的拒发次数也记一笔（与 `markRefused` 同一语义，不碰健康分）。 */
    private fun mirrorDsRefused(spec: SourceSpec?, dataset: String?, reason: String) {
        if (spec == null || dataset.isNullOrEmpty()) return
        val b = dsStats.computeIfAbsent(dsKeyOf(spec.id, dataset)) { Bucket() }
        synchronized(b) {
            b.refused++
            b.lastReject = reason
            b.lastRejectAt = System.currentTimeMillis()
        }
    }

    /**
     * 后台任务专用：如果本源在冷却中，就地等一会儿（最多 [maxWaitMs]）。
     * **不要在 UI 线程调用**——它的存在是为了"离线建库"这种场景：一年一个请求要拉十几年，
     * 撞上冷却干等 60s 没意义，但立刻放弃又拿不全，所以给一个有上限的等待。
     */
    fun waitOutCooldown(spec: SourceSpec, maxWaitMs: Long = 8_000L): Long {
        val remaining = cooldownRemainingMs(spec)
        if (remaining <= 0L) return 0L
        val sleep = remaining.coerceAtMost(maxWaitMs)
        if (sleep > 0L) runCatching { Thread.sleep(sleep) }
        return sleep
    }

    /** 桶的内部状态（连续失败/权重）：给探针断言"成功是否真的清零"，也给诊断行。 */
    /** 探针用：当前桶里还剩几份令牌（[acquire] 按成本扣费后验算）。 */
    fun tokensForTest(spec: SourceSpec, cls: EndpointClass = EndpointClass.OTHER): Double =
        synchronized(bucket(spec, cls)) { bucket(spec, cls).tokens }

    /**
     * 与 [stateOf] 同样的文本，但读的是**当前数据集专属桶**（`stateBucket`，报价类冷却判定的那份）。
     *
     * 为什么需要两条：`stateOf` 读的是共享的 `源:类别` 桶（对外聚合视图），而真正的冷却/连续失败
     * 判定读的是 `源:类别:数据集:市场`。R4 B-09 修复后两者不再同一个账本，探针必须能分别看到
     * "本数据集还在坏"与"聚合视图被别的数据集洗绿了"这两件事。
     */
    fun stateOfDataset(spec: SourceSpec, cls: EndpointClass = EndpointClass.OTHER): String {
        val b = stateBucket(spec, cls)
        return synchronized(b) {
            "streak=${b.streakFail} weight=${"%.2f".format(b.failWeight)} tokens=${"%.1f".format(b.tokens)} " +
                "cool=${(b.cooldownUntil - nowMs()).coerceAtLeast(0)}ms " +
                "refused=${b.refused} reject=${b.lastReject ?: "-"}"
        }
    }

    fun stateOf(spec: SourceSpec, cls: EndpointClass = EndpointClass.OTHER): String {
        val b = bucket(spec, cls)
        return synchronized(b) {
            "streak=${b.streakFail} weight=${"%.2f".format(b.failWeight)} tokens=${"%.1f".format(b.tokens)} " +
                "cool=${(b.cooldownUntil - nowMs()).coerceAtLeast(0)}ms " +
                // 拒发（投币桶不给）与失败是两件事：`refused` 与 `reject=` 只是台账，
                // 绝不进 `streakFail`/`cooldownUntil`。诊断时必须能一眼分开"源坏了"和"我拦了"。
                "refused=${b.refused} reject=${b.lastReject ?: "-"}"
        }
    }

    fun inCooldown(spec: SourceSpec): Boolean = cooldownRemainingMs(spec) > 0L

    fun inCooldown(spec: SourceSpec, cls: EndpointClass): Boolean = cooldownRemainingMs(spec, cls) > 0L

    /** 源级剩余冷却 = 各类别里最长的那个（UI 上写"该源冷却 12s"取最坏情况，别美化）。 */
    fun cooldownRemainingMs(spec: SourceSpec): Long =
        bucketsOf(spec).maxOfOrNull { b ->
            synchronized(b) { (b.cooldownUntil - System.currentTimeMillis()).coerceAtLeast(0) }
        } ?: 0L

    fun cooldownRemainingMs(spec: SourceSpec, cls: EndpointClass): Long =
        stateBucket(spec, cls).let { b ->
            synchronized(b) { (b.cooldownUntil - System.currentTimeMillis()).coerceAtLeast(0) }
        }

    /** 冷却剩余（按**当前市场**的桶）；探针可配合 [inDatasetMarketScope] 逐市场问。 */
    fun cooldownOf(spec: SourceSpec): Long = cooldownRemainingMs(spec, EndpointClass.QUOTE)

    /**
     * 探针用：在"某个市场 + 某个数据集"的上下文里跑**阻塞**代码。
     *
     * 生产路径是协程（`inDataset` + `asContextElement`）；探针里那些不带 suspend 的断言
     * 也需要同一套标签，所以单独给一条非挂起入口 —— 它直接写 ThreadLocal，退出时恢复。
     */
    fun <T> inDatasetBlocking(dataset: String, label: String?, market: String?, block: () -> T): T {
        val oK = dsKeyLocal.get(); val oL = dsLabelLocal.get(); val oM = dsMarketLocal.get()
        dsKeyLocal.set(dataset)
        dsLabelLocal.set(label ?: dataset)
        if (market != null) dsMarketLocal.set(market)
        return try {
            block()
        } finally {
            if (oK == null) dsKeyLocal.remove() else dsKeyLocal.set(oK)
            if (oL == null) dsLabelLocal.remove() else dsLabelLocal.set(oL)
            if (oM == null) dsMarketLocal.remove() else dsMarketLocal.set(oM)
        }
    }

    /** 探针用：只切市场、不切数据集。 */
    fun <T> inDatasetMarketScope(market: String?, block: () -> T): T =
        inDatasetBlocking(datasetOf() ?: "QUOTES", datasetOf(), market, block)

    /**
     * 网络切换/恢复（Wi-Fi ↔ 蜂窝 / 断网后恢复）时调用：把所有源桶的 `cooldownUntil` 清零，
     * 让下一发请求立刻能重试。旧网络下的失败（超时/断连）不该把新网络下的源锁住。
     *
     * 边界：只清 `cooldownUntil`，**保留** `failWeight`/`streakFail`（失败记账不能因为换网被洗白）；
     * 不清 `SourceGate.tempDisable`（那是对方 429/封禁的记忆，放行靠一次性 `allowProbe` 令牌）。
     *
     * @return 清掉的冷却桶数（写 RuntimeLog / 探针断言用）。
     */
    fun onNetworkChanged(): Int {
        val now = nowMs()
        var cleared = 0
        for (b in buckets.values) {
            synchronized(b) {
                if (b.cooldownUntil > now) {
                    b.cooldownUntil = 0L
                    cleared++
                }
            }
        }
        return cleared
    }

    /** 探针用：清空展示桶/胜场/冷却，让每个市场的断言从零开始。 */
    fun resetForMarketProbe() {
        dsStats.clear()
        winsByKey.clear()
        lastOkByDataset.clear()
        buckets.values.forEach { b -> synchronized(b) { b.cooldownUntil = 0L; b.streakFail = 0 } }
    }

    /** 1 分钟内还能发多少次（按窗口内已用次数估算；窗口跨过自动清零）。 */
    fun quotaRemaining(spec: SourceSpec): Int {
        if (spec.maxQps <= 0.0) return 0
        val cap = (spec.maxQps * 60.0).toInt()
        var used = 0
        for (b in bucketsOf(spec)) {
            val pair = synchronized(b) {
                refill(b, spec, System.currentTimeMillis()); b.ok to b.fail
            }
            used += pair.first + pair.second
        }
        return (cap - used).coerceAtLeast(0)
    }

    /** 速度分：p95 延迟越低越高；没样本给 0.7（未知不惩罚）。 */
    fun speedScore(spec: SourceSpec): Double {
        val sorted = bucketsOf(spec).flatMap { b -> synchronized(b) { b.lat.toList() } }.sorted()
        if (sorted.isEmpty()) return 0.7
        val p95 = sorted[((sorted.size - 1) * 95 / 100).coerceIn(0, sorted.size - 1)]
        val timeout = spec.timeoutMs.coerceAtLeast(1)
        return (1.0 - p95.toDouble() / timeout).coerceIn(0.0, 1.0)
    }

    /** 最近 1 分钟内的成功率；窗口内没有样本时给 0.7（"未知"不当作"坏"）。 */
    /**
     * 今天这条源**一共被调用过几次**（成功+失败）。
     *
     * 为什么单独暴露：`successRate` 在没样本时返回 **0.7**（打分用的中性先验，故意不返回 0，
     * 否则"没测过"会被当成"全挂"排到最后）。但**界面上不能写"今日 70%"** —— 那是在编数据。
     * 调用方用本函数区分"今日 —（0 次）"与真实的 70%。
     */
    fun samples(spec: SourceSpec): Int =
        bucketsOf(spec).sumOf { b -> synchronized(b) { b.ok + b.fail } }

    fun successRate(spec: SourceSpec): Double {
        var ok = 0
        var fail = 0
        for (b in bucketsOf(spec)) {
            val pair = synchronized(b) {
                refill(b, spec, System.currentTimeMillis()); b.ok to b.fail
            }
            ok += pair.first
            fail += pair.second
        }
        val n = ok + fail
        return if (n == 0) 0.7 else ok.toDouble() / n
    }

    /**
     * 选源打分：0.55 成功率 + 0.30 速度 + 0.15 配额剩余。冷却中给 -1（排到最后但保留）。
     * 这三个权重写死是有意的：先看"能不能用"（成功率），再看"快不快"，最后才看"还能打几次"，
     * 因为真实场景里 95% 的失败来自前两项，配额只有在批量预取时才会撞上。
     */
    fun score(spec: SourceSpec): Double {

        // 排序时落到末尾而不是被剔除：`order()` 的契约是"永远给得出一个候选"，
        // 全部源都停用时调用方仍能拿到明确答案（而不是空列表 → NPE），
        // 但 `acquire()` 会拒绝发令牌（见下），不会真的去请求它。
        if (SourceGate.isDisabled(spec.id)) return -1.0
        if (inCooldown(spec)) return -1.0
        val s = successRate(spec)
        val v = speedScore(spec)
        val cap = spec.maxQps * 60.0
        val q = if (cap <= 0.0) 0.0 else (quotaRemaining(spec) / cap).coerceIn(0.0, 1.0)
        return 0.55 * s + 0.30 * v + 0.15 * q
    }


    data class BucketStats(
        val ok: Int,
        val fail: Int,
        /** 平均延迟（毫秒）；0 = 无样本。 */
        val avgMs: Long,
        /**
         * **累计**成功/失败次数（跨分钟窗口不清零）。
         *
         * 为什么必须跟 [ok]/[fail] 分开：`ok`/`fail` 是**当前配额窗口**的计数，`refill()` 每 60 秒
         * 把它们清零；而 `avgMs` 取自累计的 `lat`。只读窗口值时会出现「samples=0 但平均 90ms」
         * 这种自相矛盾的读数——腿表于是把明明在用的源显示成「未测」（1.9.32 真机日志实锤：
         * 闸门 calls=707，腿表却 29 条全写"未测"）。界面统计一律读累计值，配额判断才读窗口值。
         */
        val totalOk: Int = 0,
        val totalFail: Int = 0,
        val cooldownMs: Long,
        val lastReject: String?,
        val lastRejectAtMs: Long,
        val quotaLeft: Int,
        /** 被闸门拒发的次数（没发出请求；`ok+fail` 里看不到它）。 */
        val refused: Int = 0,
    )

    /**
     * 按 `(源, 数据集)` 取展示统计；该数据集还没请求过就返回 null（调用方回落 [bucketStats]）。
     *
     * 令牌/冷却字段仍然取 `(源, 类别)` 桶：配额就是按类别算的，这份统计不参与限速。
     */
    fun datasetBucketStats(spec: SourceSpec, dataset: String, market: String? = null): BucketStats? =
        datasetStats(spec, dataset, market)

    fun bucketStats(spec: SourceSpec, cls: EndpointClass): BucketStats {
        val b = bucket(spec, cls)
        val now = System.currentTimeMillis()
        var ok = 0
        var fail = 0
        var avgMs = 0L
        var totalOk = 0
        var totalFail = 0
        var cd = 0L
        var rej: String? = null
        var rejAt = 0L
        var refused = 0
        synchronized(b) {
            refill(b, spec, now)
            ok = b.ok
            fail = b.fail
            totalOk = b.totalOk.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            totalFail = b.totalFail.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            avgMs = if (b.lat.isEmpty()) 0L else b.lat.sum() / b.lat.size
            cd = (b.cooldownUntil - now).coerceAtLeast(0L)
            rej = b.lastReject
            rejAt = b.lastRejectAt
            refused = b.refused
        }
        val cap = (spec.maxQps * 60.0).toInt()
        return BucketStats(
            ok = ok,
            fail = fail,
            avgMs = avgMs,
            totalOk = totalOk,
            totalFail = totalFail,
            cooldownMs = cd,
            lastReject = rej,
            lastRejectAtMs = rejAt,
            quotaLeft = (cap - ok - fail).coerceAtLeast(0),
            refused = refused,
        )
    }

    /** 把候选源 ids 按打分降序排好（冷却中的排最后，同分保持原顺序 —— 稳定排序）。 */
    fun order(candidateIds: List<String>): List<String> {
        val scored = candidateIds.mapIndexed { idx, id ->
            val spec = SourceRegistry.byId(id)
            Triple(id, if (spec == null) 0.0 else score(spec), idx)
        }
        return scored.sortedWith(compareByDescending<Triple<String, Double, Int>> { it.second }.thenBy { it.third })
            .map { it.first }
    }

    /** 探针/设置页用的一行摘要。 */
    fun snapshot(): List<String> = SourceRegistry.ALL.map { spec ->
        val bs = bucketsOf(spec)
        val ok = bs.sumOf { b -> synchronized(b) { b.ok } }
        val fail = bs.sumOf { b -> synchronized(b) { b.fail } }
        val cd = cooldownRemainingMs(spec)
        String.format(
            java.util.Locale.US, "%-12s qps=%.1f ok=%d fail=%d score=%.2f speed=%.2f quotaLeft=%d cd=%dms",
            spec.id, spec.maxQps, ok, fail, score(spec), speedScore(spec), quotaRemaining(spec), cd,
        )
    }

    fun reset() {
        buckets.clear()
        keyMissingCounts.clear()
        userProbeAt.clear()
    }

    /** 单测/探针：人为注入一次失败（验"选源会切换"）。 */
    fun injectFailure(specId: String) {
        SourceRegistry.byId(specId)?.let { report(it, ok = false, ms = 0L, detail = "injected") }
    }
}

/**
 * 拒发原因台账（1.9.10 P0 修复）。
 *
 * 之前"缺数据"只有一个笼统的 `Result.Err("…暂不可达")`，分不清是网络断了、被自家闸门按冷却拒发、
 * 还是这一路本来就没腿。这里按"源:类别"记最近 N 条拒发，供 `RuntimeLog` 的 `[GATE]` 行与
 * `data doctor` 按数据集列出来。
 *
 * 容量 [CAP] 很小且定长：这是诊断用的，不是指标系统，宁可丢最旧也不许涨内存。
 */
object Refusals {
    data class Entry(
        val at: Long,
        val src: String,
        val reason: String,   // cooling / rate / disabled / tier-full / total-full
        val waitMs: Long,
        val tier: String,
        val dataset: String,
    )

    private const val CAP = 128
    private val ring = java.util.ArrayDeque<Entry>(CAP)
    private val byReason = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val byDataset = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    fun note(src: String, reason: String, waitMs: Long, tier: String = "", dataset: String = "") {
        val ds = dataset.ifEmpty { SourceScheduler.datasetLabelOf().orEmpty() }
        val e = Entry(System.currentTimeMillis(), src, reason, waitMs, tier, ds)
        synchronized(ring) {
            ring.addLast(e)
            while (ring.size > CAP) ring.removeFirst()
        }
        byReason.getOrPut(reason) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        if (ds.isNotEmpty()) byDataset.getOrPut(ds) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        if (com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.GATE, "dataset=" + ds.ifEmpty { "?" },
                "src=$src decision=refuse reason=$reason wait=${waitMs}ms" + if (tier.isEmpty()) "" else " tier=$tier",
                waitMs, 0, false,
            )
        }
    }

    fun last(n: Int = 8): List<Entry> = synchronized(ring) { ring.toList().takeLast(n) }

    fun byDataset(): String = byDataset.entries.sortedByDescending { it.value.get() }
        .joinToString(" · ") { "${it.key} ${it.value.get()} 次" }.ifEmpty { "无拒发记录" }

    fun line(): String {
        val reasons = byReason.entries.sortedByDescending { it.value.get() }
            .joinToString(" · ") { "${it.key} ${it.value.get()}" }.ifEmpty { "无" }

        // `Decision(Long.MAX_VALUE, …)` 的语义是"别等"，不是"要等 292 年"。
        val tail = last(4).joinToString("；") { e ->
            val wait = when (e.waitMs) {
                Long.MAX_VALUE -> "别等"
                0L -> "即发"
                else -> "${e.waitMs}ms"
            }
            "${e.dataset}/${e.src}:${e.reason}($wait)"
        }
        return "拒发：$reasons" + (if (tail.isEmpty()) "" else " · 最近 $tail")
    }

    fun reset() {
        synchronized(ring) { ring.clear() }
        byReason.clear(); byDataset.clear()
    }
}
