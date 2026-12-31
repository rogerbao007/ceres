package com.ceres.data

import com.ceres.data.axdata.LatencyProbe
import com.ceres.data.clock.MarketClock
import com.ceres.data.eastmoney.EastmoneyRepository
import com.ceres.data.hithink.HithinkClient
import com.ceres.data.tdx.TdxCircuit
import com.ceres.data.tdx.TdxRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong


class HybridRepository(
    private val http: EastmoneyRepository = EastmoneyRepository(),
    /**
     * 实时腿。
     *
     * **必须给它 `codeCacheDir`**：没有目录时 `TdxRepository` 每次冷启动都要重新拉 33 页
     * `security_list`（实测 34 次 / 1902KB，`quotes-batch` 首次 2979ms；给了目录后热启 237ms）。
     * 默认值走 [EastmoneyRepository.defaultCacheDir]，即 Android 的 `java.io.tmpdir`（= cacheDir），
     * 与 HTTP 腿共用同一个缓存根下的 `tdx-codes/`，不需要 data 层去碰 Context。
     */
    /**
     * 传给实时腿的本地 K 线库（**生产断链修复 2026-11-26**）。
     *
     * 声明位置必须**在 `fast` 之前**：Kotlin 的构造属性按声明顺序初始化，放到类体里会晚于
     * `fast`，`localDb = tdxLocalDb` 就会拿到 null（第一次改就是这么失败的）。
     *
     * 库根来自 `LocalDbService.sharedRootOrNull()`：宿主 `installLocalDb(...)` →
     * `LocalDbService.fromContextFilesDir(filesDir/localdb)` 时记下来的那个。
     * null = 宿主没注入（桌面预览/没建过库）——此时实时腿退化成"每次问服务器"，行为与修复前一致。
     */
    private val tdxLocalDb: com.ceres.data.localdb.LocalDb? =
        com.ceres.data.localdb.LocalDbService.sharedRootOrNull()
            ?.let { com.ceres.data.localdb.LocalDb(it) },
    private val fast: TdxRepository? = runCatching {
        TdxRepository(
            codeCacheDir = EastmoneyRepository.defaultCacheDir()?.let { java.io.File(it, "tdx-codes") },
            // 本地 K 线库（**生产断链修复 2026-11-26**）：以前这里只传 `codeCacheDir`，
            // `localDb` 留空 → 生产里 `fast.localDb == null`，`bars()` 的"本地已有就不出网 /
            // 拉完写回"两条路全是死代码（只有探针传了库）。库根来自
            // `LocalDbService.sharedRootOrNull()`：宿主 `installLocalDb(...)` →
            // `LocalDbService.fromContextFilesDir(filesDir/localdb)` 时记下的那个。
            localDb = tdxLocalDb,
        )
    }.getOrNull(),
    private val io: kotlin.coroutines.CoroutineContext = com.ceres.data.perf.Pools.net,
    /** 骨架文件目录：默认与 HTTP 腿共用缓存根（Android 上就是 cacheDir）；探针会传临时目录来量冷启。 */
    skeletonDir: java.io.File? = com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir(),
) : MarketRepository, AutoCloseable {


    // ---------------------------------------------------------------- 预取（warmFor）用的小执行器


    private val prefetchScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.Default
    )

    /**
     * 单线程调度器：`SourceScheduler.withSoftFail` 用 ThreadLocal 标记"这次失败不算源失败"，
     * ThreadLocal 只在同一线程上有效，所以预取必须**钉在一个线程**上跑，
     * 否则协程在挂起点恢复后换了线程，标记就丢了（失败会被记成源失败、进而进冷却）。
     */
    private val prefetchDispatcher: kotlin.coroutines.CoroutineContext =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "prefetch").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    /** 在跑的预取任务（只管住不无限增长；完成即清）。 */

    /** TDX 这一层的并发上限：二进制协议走的是共享连接，开太多会把对端打出"连接过多"。 */

    private val patrolHeavySkips = java.util.concurrent.atomic.AtomicInteger()

    private val tdxGate = java.util.concurrent.Semaphore(
        com.ceres.data.perf.NetPrefs.parallelLimit.coerceIn(2, 8), true,
    )

    // ------------------------------------------------------- 0x0547 增量刷新状态
    //

    // （实测 2 只 39–42ms、10 只 40–52ms / 11KB，全量快照要 74–82ms 且包更大），但全仓没有调用方。

    //   ① cursor 不透明、原样回传、每只票一个、进程内不持久化；
    //   ② **空列表 = 无变化**（保持旧值，绝不能当失败、更不能回退全量）；
    //   ③ 只有 Err / 没有 cursor / 距上次全量 >30s 才回退全量；
    //   ④ 只在 TDX 是当前健康腿时走增量，熔断期别硬试；
    //   ⑤ turnover/pe/pb/市值不在增量里（基本面字段沿用上一次的），所以合并基线必须是我们自己的 Quote。
    private val deltaCursor = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val deltaAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 当前 cursor 是在哪个交易日拿到的（`MarketClock.dataSourceDay()`，yyyyMMdd）。
     *
     * 为什么要它（tdx 2026-11-28 的子协议实测，`preview/build/tdx-delta-boundary.txt`）：
     * cursor 是服务端的**全局版本号**，跨日会跳。跨交易日继续回传旧 cursor 不会给错数据
     * （最坏情况是"回 1 条当前快照"），但那一条会被当成"有变化"记进 `deltaChanged`，
     * 而且头一拍本来就必须有一次全量快照来重建基本面字段。所以**跨日一律归零**，
     * 判据就是这一行：交易日变了就 `deltaCursor.clear()`。
     */
    @Volatile private var deltaDay: String = ""
    private val lastQuoteById = java.util.concurrent.ConcurrentHashMap<String, com.ceres.data.Quote>()


    @Volatile
    var lastQuotesWarning: String? = null
        private set

    /** 上一轮 [quotes] 的缺失 secid（源零行；UI 显示「—」用）。 */
    @Volatile
    private var lastMissing: List<String> = emptyList()

    /** 上一轮被丢弃的"身份错位"行数（源回了别人的记录）。 */
    @Volatile
    private var lastMismatched: Int = 0

    override fun quoteDiagnostics(): com.ceres.data.QuoteDiagnostics =
        com.ceres.data.QuoteDiagnostics(lastMissing, lastMismatched)
    /** `pageBundle()` 调用次数（诊断：确认前端真的走了页面级入口，而不是逐项调）。 */
    /**
     * 首屏缺项的后台补取：只针对 [parts]，最多两次，成功一次就停并通知 UI。
     *
     * 为什么在数据层做而不是让 UI 重试：UI 只知道"我要这一页"，它并不知道数据层这一轮打算
     * 抓哪几个数据集、哪几个失败了（那是 `PagePlan` + `problems` 的知识）。让 UI 去解析
     * `problems` 再逐项重发，等于把编排逻辑复制一份到界面层。
     */
    private fun scheduleFill(req: PageRequest, parts: List<BundlePart>) {
        val key = req.caller.name + "|" + req.market.key + "|" + req.secids.hashCode()
        val now = System.currentTimeMillis()
        val prev = fillAt[key] ?: 0L
        if (now - prev < FILL_GUARD_MS) return
        fillAt[key] = now
        bg.launch(io) {
            for (delayMs in FILL_DELAYS_MS) {
                kotlinx.coroutines.delay(delayMs)
                var got = false
                for (p in parts) {
                    val r = runCatching { fetchPart(p, req.secids) }.getOrNull()
                    if (r is Result.Ok) got = true
                }
                if (got) {
                    com.ceres.data.diag.RuntimeLog.event(
                        com.ceres.data.diag.RuntimeLog.Kind.REQ,
                        api = "fill:" + req.caller.name.lowercase(),
                        detail = "补齐 " + parts.joinToString(",") { it.name },
                        ms = delayMs,
                    )
                    // 补取的一律是"页面缺的那几段"，所以只叫醒这几段的订阅方。
                    // 以前这里是全局 `bump()`：个股页补到 BARS 会把自选页、行情页、发现页一起叫醒。
                    com.ceres.data.DataPulse.bumpScopedMany(
                        datasets = parts.map { bundlePartApi(it) },
                        secids = req.secids,
                        reason = "fill:" + req.caller.name.lowercase(),
                    )
                    return@launch
                }
            }
        }
    }

    private val pageBundles = AtomicInteger()

    /**
     * 界面报来的缺口 → 定向补取（反向通道的落点，见 [com.ceres.data.PageGapBus]）。
     *
     * 与 [scheduleFill] 的分工：
     *  - `scheduleFill` 是**数据层自己**的猜测式补取（页面整体加载完，按预设表盲补两次）；
     *  - 这里是**界面说出来的**精确缺口（缺哪一段、缺哪几只）。
     *
     * 三条纪律（都能被探针钉住）：
     *  1. **不猜数据集**：段名 → 数据集走 `PageGapBus.datasetOfPart`，翻译不到就不补
     *     （例如 `problems` 根本不是数据段），绝不"猜一个最像的"去发请求。
     *  2. **不重复催**：同一个 `(caller, market, part)` 在 `GAP_FILL_GUARD_MS` 内只补一次；
     *     界面每帧都会重组，不设这条就等于把 UI 变成请求放大器。
     *  3. **补到了只叫醒这段**：`DataPulse.bumpScopedMany(datasets = [那一段])`，
     *     不许退化成全局脉冲（那会把自选页、行情页一起叫醒）。
     *
     * 失败不进源冷却：走 `withSoftFail`（与预取同一条纪律——界面催的次数不该影响源健康分）。
     */
    private fun fillFromGap(gap: com.ceres.data.PageGap) {
        val api = com.ceres.data.PageGapBus.datasetOfPart(gap.part) ?: run {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.REQ,
                api = "gap:" + gap.part,
                detail = "段名翻译不到数据集，不补取：" + gap.summary(),
                ms = 0,
            )
            return
        }
        val now = System.currentTimeMillis()
        val key = gap.caller.name + "|" + gap.market.key + "|" + gap.part
        val prev = gapFillAt[key] ?: 0L
        if (now - prev < GAP_FILL_GUARD_MS) return
        gapFillAt[key] = now
        gapFills.incrementAndGet()
        val secids = gap.secids.ifEmpty { lastRequestSecids[gap.caller] ?: emptyList() }
        bg.launch(io) {
            // 挂起体要用 enterSoftFail/exitSoftFail（`withSoftFail` 的 lambda 不是 suspend）
            val prevSoft = com.ceres.data.gate.SourceScheduler.enterSoftFail()
            val ok = try {
                when (gap.part) {
                    // 这几段按"只"取，界面给的就是没拿到的那几只（空表时用上一次同页面的 secids）
                    "quotes" -> quotesBatch(secids) is Result.Ok
                    "trends" -> secids.any { trends(it, 1) is Result.Ok }
                    "bars" -> secids.any { bars(it, 101, 240) is Result.Ok }
                    "book" -> secids.firstOrNull()?.let { book(it) is Result.Ok } ?: false
                    "trades" -> secids.firstOrNull()?.let { trades(it, 60) is Result.Ok } ?: false
                    "capital" -> secids.any { capital(it) is Result.Ok }
                    "detail" -> secids.firstOrNull()?.let { detail(it) is Result.Ok } ?: false
                    "indices" -> indices() is Result.Ok
                    "breadth" -> breadth() is Result.Ok
                    "boards", "marketBoards" -> boards(PART_BOARDS_KIND, 10) is Result.Ok
                    // 涨停页那两段不是榜单列表：补错东西比不补更糟（会把一份涨幅榜当成"天梯已补好"）
                    "ladder" -> limitUpLadder() is Result.Ok
                    "dragon" -> dragonTiger() is Result.Ok
                    // `rank` 保持"补涨幅榜列表"的原义（注意 `"ladder"`/`"dragon"` 也归 RANK 数据集，
                    // 但补取动作不同 —— 数据集只决定"叫醒谁"，不决定"补什么"）
                    "rank" -> rank(PART_RANK_KIND, 20) is Result.Ok
                    "news" -> news(secids.firstOrNull(), 10) is Result.Ok
                    else -> false
                }
            } finally {
                com.ceres.data.gate.SourceScheduler.exitSoftFail(prevSoft)
            }
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.REQ,
                api = "gap:" + gap.part,
                detail = (if (ok) "已补 " else "未补到 ") + gap.summary(),
                ms = System.currentTimeMillis() - now,
            )
            if (ok) {
                // 只叫醒这一段（纪律 3）。secids 用界面报的那几只，没有就留空 = 不限。
                com.ceres.data.DataPulse.bumpScopedMany(
                    datasets = listOf(api),
                    secids = gap.secids,
                    reason = "gap:" + gap.caller.name.lowercase(),
                )
            }
        }
    }

    /** 缺口补取的节流账（键 = `caller|market|part`）。 */
    private val gapFillAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 缺口补取真正发生的次数（诊断：0 = 反向通道没被用起来）。 */
    private val gapFills = AtomicInteger()

    /**
     * 每个页面最后一次要过的 secids：界面报"整段缺"时用它兜底（`gap.secids` 为空）。
     *
     * 为什么不用"全部自选"兜底：那会把页面级缺口放大成"补一遍整个自选"，
     * 而界面明明只缺这一屏的几只。
     */
    private val lastRequestSecids =
        java.util.concurrent.ConcurrentHashMap<Caller, List<String>>()

    /** 页面级"缺的那几项"补取的节流账（同一页面 3 秒内只补一次，避免失败风暴）。 */
    private val fillAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 最近一次 `pageBundle()` 的 `[REQ]` 行（设置页诊断直接显示）。 */
    @Volatile
    var pageBundleLine: String? = null
        private set

    private val deltaCalls = AtomicInteger()
    private val fullCalls = AtomicInteger()
    private val deltaFallbacks = AtomicInteger()
    private val deltaMsSum = AtomicLong()
    private val deltaEmpty = AtomicInteger()
    /** 真的带回了变化量的轮次（与 `deltaEmpty` 对偶）：只有这些轮次才算"数据变了"。 */
    private val deltaChanged = AtomicInteger()


    //

    // 这里把上一轮的 Quote 骨架（代码/名称/价/昨收/开高低/量/额/换手 + 行情时间戳）落一个小文件，
    // 冷启第一次 quotes() 就把它当 Result.Ok 返回（stale=true、quoteAt=那一轮的时间），
    // 下一轮轮询（1–3 秒后）自然拿到实时价覆盖。**只补行情字段，自选顺序/分组永远以 WatchlistBook 为准。**
    // 统一骨架：一个 SkeletonStore 管所有"首屏可先画"的数据集（见 data/local/SkeletonStore.kt 顶部
    // 的「骨架 ≠ 缓存」对照表）。每个数据集一个文件、带版本号、os-local 上写、2 秒节流、超 8MB 按 mtime 淘汰。
    private val skeletons = com.ceres.data.local.SkeletonStore(skeletonDir)

    /** 探针/设置页可以临时关掉骨架（用来量"关掉之后冷启要等多久"）。 */
    @Volatile
    var skeletonEnabled: Boolean = true

    private val skeletonHits = AtomicInteger()
    private val skelLogAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val skelLastReadMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val skeletonServed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 骨架自述：文件数/占用/配额/读写计数（设置页与 RuntimeLog 都读它）。 */
    fun skeletonState(): String = skeletons.stats()

    /**
     * TDX 腿的连接/请求计数（诊断与探针用）。
     *
     * 为什么单独暴露：`cacheStats()` 是一行给人看的文案，探针要断言的是"熔断期间一个请求都没发"，
     * 只能读计数器本身。`fast` 是 private，加个只读出口比在探针里反射干净。
     */
    fun tdxStats(): com.ceres.data.tdx.TdxStats? = fast?.stats()


    fun tdxLocalDbBound(): Boolean = tdxLocalDb != null

    /** TDX 腿的代码表是否已在内存（探针报 `code_table=net` 用）。 */
    fun tdxTableReady(): Boolean = fast?.hasCodeTable() == true

    /** 某个数据集占多少字节、什么时候写的（探针用）。 */
    fun skeletonInfo(name: String): String =
        "${name}: ${com.ceres.data.local.SkeletonStore.fmt(skeletons.bytesOf(name))} · 数据时间 " +
            (skeletons.readAt(name).takeIf { it > 0 }?.let { java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = com.ceres.data.clock.MarketClock.ZONE }.format(java.util.Date(it)) } ?: "-")

    /** 骨架能不能顶这一发。返回 true 才允许读骨架。 */
    /**
     * 骨架是不是"太旧，不许当现价"（r7c-01）。
     *
     * 为什么要有这一条：冷启时 `deltaAt` 是空的，[skeletonTry] 的"内存里没有 5 秒内实时值"
     * 对每个 id 都成立 → 手边**任何年龄**的骨架都会顶上首帧。实测 12-18 23:51 自选页印
     * 招商银行 42.24/+0.31%（= 前一交易日的 prev），TDX 直连同刻 42.78/+1.28%。
     * 骨架的职责是"首帧先出行、网络随后补"，不是"用上次打开时的价格回答现在"。
     */
    private fun skelTooOld(name: String, at: Long, rows: Int): Boolean {
        val ageMs = if (at > 0L) System.currentTimeMillis() - at else Long.MAX_VALUE
        if (ageMs <= SKELETON_MAX_AGE_MS) return false
        skelLog(name, hit = false, rows = rows, ms = skelLastReadMs[name] ?: 0L)
        com.ceres.data.diag.RuntimeLog.warn(
            "SKEL",
            "骨架过旧，不用它顶现价：$name 数据时间 $at（距现在 ${ageMs / 60_000} 分钟，" +
                "上限 ${SKELETON_MAX_AGE_MS / 60_000} 分钟）",
        )
        return true
    }

    private fun skeletonGate(name: String): Boolean {
        if (!skeletonEnabled) return false
        val served = skeletonServed[name] ?: 0L
        return System.currentTimeMillis() - served >= SKELETON_COOLDOWN_MS
    }

    private fun skeletonServed(name: String, rows: Int = 1) {
        skeletonServed[name] = System.currentTimeMillis()
        skeletonHits.incrementAndGet()
        skelLog(name, hit = true, rows = rows, ms = skelLastReadMs[name] ?: 0L)
    }

    /** 骨架顶替总次数（探针判据：强制刷新后这个数**不该再涨**）。 */
    fun skeletonHitCount(): Int = skeletonHits.get()


    private fun blockSkeletonsForRefresh(names: Collection<String>) {
        val now = System.currentTimeMillis()
        names.forEach { skeletonServed[it] = now }
    }

    /**
     * 强制刷新时该"冷却"哪些骨架键。
     *
     * 覆盖全部会顶替的形状（漏一种就是留一条"刷新后仍是旧数"的路）：
     * 行情 `quotes`、指数 `indices`、涨跌家数 `breadth`、每只票的 `detail:<secid>`、
     * 每种板块 `boards:<kind>`、每种榜单 `rank:<kind>`。
     */
    private fun skeletonKeysOf(req: PageRequest): List<String> {
        val out = LinkedHashSet<String>()
        out.add(SK_QUOTES)
        out.add(SK_INDICES)
        out.add(SK_BREADTH)
        req.secids.forEach { out.add(skDetail(it)) }
        BoardKind.entries.forEach { out.add(skBoards(it)) }
        RankKind.entries.forEach { out.add(skRank(it)) }
        return out.toList()
    }


    private fun skelLog(name: String, hit: Boolean, rows: Int, ms: Long) {
        if (!com.ceres.data.perf.RuntimeLog.enabled) return
        val now = System.currentTimeMillis()
        if (now - (skelLogAt[name] ?: 0L) < SKEL_LOG_THROTTLE_MS) return
        skelLogAt[name] = now
        com.ceres.data.perf.RuntimeLog.i(
            "SKEL",
            name + " " + (if (hit) "hit" else "miss") + " rows=" + rows + " read=" + ms + "ms",
        )
    }

    /** 骨架读盘：统一在这里计时，命中/缺失都记一笔（缺失时 rows 未知记 0）。 */
    private suspend fun <T> skelRead(
        name: String,
        codec: com.ceres.data.local.SkeletonStore.Codec<T>,
    ): com.ceres.data.local.SkeletonStore.Snap<T>? {
        val t0 = System.nanoTime()
        val snap = kotlinx.coroutines.withContext(com.ceres.data.perf.Pools.local) { skeletons.read(name, codec) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        skelLastReadMs[name] = ms
        if (snap == null) skelLog(name, hit = false, rows = 0, ms = ms)
        return snap
    }


    private suspend fun skeletonTry(secids: List<String>): Result<List<Quote>>? {
        if (secids.isEmpty() || !skeletonGate(SK_QUOTES)) return null
        val now = System.currentTimeMillis()
        for (id in secids) {
            val at = deltaAt[id] ?: continue
            if (now - at < SKELETON_FRESH_MS) return null
        }
        val snap = skelRead(SK_QUOTES, com.ceres.data.local.Skeletons.quotes) ?: return null
        // ── r7c-01（P1，2026-12-19）：**跨场次骨架不许当现价顶上来** ────────────────
        // 症状：上一条"内存里没有 5 秒内的实时值"在冷启时**每个 id 都 continue**（deltaAt 是空的），
        // 于是 loop 走完、直接读盘 —— 手上任何年龄的骨架都被当成这一帧的行情。实测（12-18 23:51）：
        // 自选页印招商银行 42.24/+0.31%（= 前一交易日的 prev），而 TDX 直连与板块成分腿同刻是
        // 42.78/+1.28%；工行两天差 4 分钱看不出来，看着像"个别票错"而非"整份快照旧"。
        // 骨架存在的意义是"首帧先出行、网络随后补"，不是"用上次打开时的价格回答现在"。
        // 判据取磁盘缓存同一条时间界（`CacheKind.QUOTES.diskMaxAgeMs` = 2h）：
        // 超过它的骨架**不读**（宁可首帧空着等网络，也不许把旧价当现价）。
        if (skelTooOld(SK_QUOTES, snap.at, snap.value.size)) return null
        val byId = snap.value.associateBy { it.secid }
        // 整批命中才算数：12 只只认识 10 只就不返回（缺行比慢更糟）
        val out = ArrayList<Quote>(secids.size)
        for (id in secids) {
            val q = byId[id] ?: run {
                // 部分命中不算命中（缺行比慢更糟）：记一笔 miss，走网络
                skelLog(SK_QUOTES, hit = false, rows = byId.size, ms = skelLastReadMs[SK_QUOTES] ?: 0L)
                return null
            }
            out.add(q)
        }
        skeletonServed(SK_QUOTES, out.size)
        // 让 `parts` 能如实标出"这一帧是骨架顶的"（与港美 `onSkeleton` 同一口径）。
        // 以前 CN 侧只在日志里记，`PartMeta.skeleton` 永远是 false —— UI 无法区分
        // "缓存里的新鲜值"与"上次一屏的旧数"，也就没法显示"更新中"。
        // leg 留空：CN 的骨架不带来源（`Skeletons.quotes` 没存腿名），不许拿数据集名兜底充数。
        PartsSink.Key.current()?.onSkeleton(
            SourceMatrix.Api.QUOTES.name, "", skeletons.readAt(SK_QUOTES) ?: 0L,
        )
        return Result.Ok(out)
    }

    /** 增量刷新的自述，设置页/探针可读。 */
    fun incrementalState(): String {
        val d = deltaCalls.get().coerceAtLeast(1)
        return "增量刷新：全量 ${fullCalls.get()} 次 · 增量 ${deltaCalls.get()} 次（均 ${deltaMsSum.get() / d}ms，" +
            "其中无变化 ${deltaEmpty.get()} 次、有变化 ${deltaChanged.get()} 次）· " +
            "回退全量 ${deltaFallbacks.get()} 次 · cursor ${deltaCursorSum()}"
    }

    /**
     * 当前持有的 cursor 合计（诊断口）。
     *
     * 为什么用"合计"而不是逐票：探针要回答的是"cursor 有没有在涨/有没有被无端清空"，
     * 逐票打印 80 行没人看；而一旦某轮超时/失败，代码会把整批 cursor 删掉 → 合计会**掉回很小**，
     * 这个信号比逐票更醒目（这正是 2026-11-21 那次"增量悄悄退化成全量"的症状）。
     */
    fun deltaCursorSum(): Long = deltaCursor.values.sum()

    // ------------------------------------------------------------ 订阅式增量流（第 ②步）
    //

    // 被要三次就出三次网；第 ①步（Scheduler）只能合并"同一时刻在飞"的，实测没减少出网。
    // 这里把"谁要哪几只、多久要一次"收进一张表（`QuoteFeed`），由**数据层**按到期集合一轮取一次、
    // 按人过滤投递 —— 增量差量与 cursor 仍然只有这一份（就是上面那个 `deltaCursor`）。
    //

    // 无变化轮不许 bump（B4 已闭合）。`QuoteFeed` 的类注释逐条写了怎么保证。

    private val feedClosed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 这条仓库实例的订阅通道（同一个仓库的所有页面共用一条 lane）。 */
    private val quoteLane: com.ceres.data.perf.QuoteFeed.Lane by lazy {
        com.ceres.data.perf.QuoteFeed.Lane(
            id = "cn#${System.identityHashCode(this)}",
            // 仓库被 close() 后这条 lane 必须自己停 —— "页面忘了 cancel 就永远打网"的最后一道闸。
            alive = { !feedClosed.get() },
            fetch = { ids -> quotesBatch(ids) },
        )
    }


    fun subscribeQuotes(
        owner: String,
        secids: List<String>,
        periodMs: Long,
        sink: (com.ceres.data.perf.QuoteFeed.Frame) -> Unit,
    ): com.ceres.data.perf.QuoteFeed.Sub =
        com.ceres.data.perf.QuoteFeed.subscribe(
            lane = quoteLane,
            owner = owner,
            secids = secids,
            periodMs = periodMs,
            dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES.name,
            market = "CN",
            sink = sink,
        )

    /** 订阅通道的自述（设置页/探针）。 */
    fun quoteFeedState(): String = com.ceres.data.perf.QuoteFeed.stats().line()

    /**
     * app 层注入"当前是不是计费网络"（数据层不能引 android API）。
     * 与设置页的"仅 Wi-Fi 跑重活"配合：计费网络时跳过 K线/资讯/财报这类大包预取。
     */
    override var networkIsMetered: Boolean
        get() = com.ceres.data.perf.NetPrefs.isMetered
        set(v) {
            com.ceres.data.perf.NetPrefs.isMetered = v
        }

    /** 预取用的后台域（和 UI 生命周期解耦，App 退后台时由 [pausePrefetch] 叫停）。 */

    private val bg = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + com.ceres.data.perf.Pools.prefetch,
    )


    override fun prefetchCharts(secid: String, klt: Int, neighbours: List<String>) {
        if (secid.isBlank()) return
        if (prefetchPaused) {
            prefetchSkip.incrementAndGet()
            return
        }
        if (com.ceres.data.perf.NetPrefs.heavySkipped()) {
            prefetchSkip.incrementAndGet()
            return
        }
        val chain = ArrayList<String>(3)
        chain.add(secid)
        neighbours.filter { it.isNotBlank() && it != secid }.distinct().take(CHART_NEIGHBOURS).forEach { chain.add(it) }
        for ((i, id) in chain.withIndex()) {
            val tag = "chart:$id:$klt"
            val now = System.currentTimeMillis()
            if ((prefetched[tag] ?: 0L) + CHART_PREFETCH_TTL_MS > now) {
                prefetchSkip.incrementAndGet()
                continue
            }
            // 去重只交给 `PrefetchPlanner`（它自己维护 queued/inflight）；这里以前还多加了一层
            // `prefetching.add(tag)` 却从不摘除，10 分钟 TTL 一过就永久卡在 `continue` 上，
            // 表现是"打开过一次的票，之后再也不预热"（深度自审 2026-11-25，P1）。
            prefetched[tag] = now
            val budget = if (i == 0) CHART_BUDGET_MS else CHART_NEIGHBOUR_BUDGET_MS

            com.ceres.data.perf.PrefetchPlanner.enqueue(
                com.ceres.data.perf.PrefetchPlanner.Kind.TRENDS, id,
                priority = if (i == 0) 100 else 50,
                deadlineMs = System.currentTimeMillis() + 60_000L,
            ) {
                // 快腿（通达信）回来的数据不经过 RepoCache，`cachedBars/cachedTrends` 的同步种子
                // 一直是空的；这里顺手补灌一份，图表第一帧就能同步出线，而不是等协议往返。
                kotlinx.coroutines.withTimeoutOrNull(budget) {
                    val pts = trends(id, 1)
                    (pts as? Result.Ok)?.value?.let { http.seedTrends(id, 1, it) }
                    val mainKlt = if (i == 0) klt else 101
                    val bs = bars(id, mainKlt, CHART_BARS)
                    (bs as? Result.Ok)?.value?.let { http.seedBars(id, mainKlt, CHART_BARS, it) }
                    if (i == 0 && klt != 101) {
                        val d = bars(id, 101, CHART_BARS)   // 趋势卡/量比也要日K
                        (d as? Result.Ok)?.value?.let { http.seedBars(id, 101, CHART_BARS, it) }
                    }
                    true
                }
            }
            // 这里是**入队**，不是成功：老代码在这行记 prefetchOk，于是"排进队列"被算成"拿到了"，
            // 诊断里出现"成功 N"而缓存里什么都没有（2026-11-24 真机事故的一半原因）。
            prefetchEnq.incrementAndGet()
        }
    }

    /**
     * 预取 key 是否已经在缓存里（`peek` 只读不计命中——预取命中率不能污染真实命中率）。
     *
     * 数据层这边的 key 形如 `trends:1.600519:1`、`bars:1.600519:101:240`；planner 的 key 是
     * `KIND|secid`，所以这里做一次翻译。翻不出来（比如 QUOTE 是批量 key）就一律 false，照排不误。
     */
    private fun prefetchKeyPresent(key: String): Boolean? {
        val sep = key.indexOf('|')
        if (sep <= 0) return null
        val kind = key.substring(0, sep)
        val secid = key.substring(sep + 1)
        if (secid.isBlank()) return null
        return when (kind) {
            "TRENDS" -> http.cacheHas(
                com.ceres.data.local.TrendsKey.of(secid, 1), com.ceres.data.CacheKind.TRENDS,
            )
            "BARS" -> http.cacheHas("bars:$secid:101:$CHART_BARS", com.ceres.data.CacheKind.BARS)
            "DETAIL" -> http.cacheHas("detail:$secid", com.ceres.data.CacheKind.DETAIL)
            // 五档资金（估值卡片用）有确定 key，能真查。
            "VALUATION" -> http.cacheHas("capital:$secid", com.ceres.data.CacheKind.CAPITAL)
            // NEWS 的 key 带分页与类别参数、QUOTE/FUND 是整批或组合 key —— 探针**算不出来**，
            // 老实返回 null 让 planner 用时间窗兜底去重；硬答 false 等于放弃去重。
            else -> null
        }
    }

    /** 巡检 Job（需求 D）：前台常驻、后台暂停。 */
    @Volatile
    private var patrol: kotlinx.coroutines.Job? = null

    @Volatile
    private var patrolSource: (suspend () -> List<String>)? = null

    @Volatile
    private var patrolFocus: (suspend () -> String?)? = null

    @Volatile
    private var patrolIntervalMs: Long = PATROL_INTERVAL_MS

    private val patrolTicks = java.util.concurrent.atomic.AtomicLong()
    private val patrolErrors = java.util.concurrent.atomic.AtomicLong()
    private val patrolSkips = java.util.concurrent.atomic.AtomicLong()

    /**
     * 巡检"现在该不该跑"用的时钟。默认就是真实市场时钟。
     *
     * 留这个可替换点是为了**能证明**停表逻辑：`MarketClock.now()` 读系统时间，不注入的话
     * 探针只能在"今天恰好是什么时段"下跑，永远证明不了"午休 60 秒 0 请求"这种断言。
     * 生产路径不会改它（只有探针会 `clockProvider = { MarketClock.at(...) }`）。
     */
    @Volatile
    var clockProvider: () -> com.ceres.data.clock.MarketClock.ClockNow =
        { com.ceres.data.clock.MarketClock.now() }
    private val patrolWindowWarned = java.util.concurrent.atomic.AtomicLong()
    @Volatile
    private var lastPatrolMs: Long = 0L

    @Volatile
    private var prefetchPaused = false
    private val prefetching = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private final val prefetched = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** 入队（真正排进队列的候选数）。与"成功/失败"分开：判不出"没喂"还是"全命中"就是三个 0。 */
    private val prefetchEnq = java.util.concurrent.atomic.AtomicInteger()
    private val prefetchOk = java.util.concurrent.atomic.AtomicInteger()
    private val prefetchFail = java.util.concurrent.atomic.AtomicInteger()
    private val prefetchSkip = java.util.concurrent.atomic.AtomicInteger()

    /** TDX 单腿的硬超时：正常快照 74~82ms，留 3 秒是给抖动与故障切换的余量。 */
    private val FAST_TIMEOUT_MS = 3_000L

    /**
     * 资金流快照的超时：一次要翻 3 页逐笔（实测单只 150~450ms，冷启含握手 ~1.2s），
     * 3 秒的通用腿超时不够；但又不能放宽到 8 秒（个股页会被这一条拖住）。
     */
    private val FLOW_TIMEOUT_MS = 5_000L

    /**
     * 条件选股问 TDX 的预算。
     *
     * 原来是 8s，实测「市值下沉小盘」整轮 14.995s 里有 8s 是**纯粹在等一条注定超时的腿**
     * （TDX 正常扫全市场只要 0.95~2.83s，见 [screenEx] 的注释），超时后还要再付 HTTP 的 7s。
     * 3s = 正常上限 2.83s + 余量：TDX 真能扫的时候仍然赢，扫不动的时候少等 5 秒。
     */


    // 提到 25s 只是"别把慢当成坏"，真正的解法是单飞 + 自适应 TTL（见 TdxRepository.scanFlight）。
    /**
     * 这条腿的总上限（25s）。R12 Phase 2 起它的语义收窄了：
     * **旧盘立返**（`quantSnapshot` 的 ②/③ 分支）毫秒级返回，根本走不到 25s；
     * 只有"一份可用快照都没有"的首扫才会撞到它（首扫在 `TdxRepository` 内部另有 20s 前台等待，
     * 超时返回 Err + 后台继续扫）。
     */
    private val SCREEN_TDX_TIMEOUT_MS = 25_000L

    /**
     * 旧盘快照的交代句（可机读断言：必须同时含「旧盘快照」「场次」「后台刷新中」）。
     *
     * 形如 `旧盘快照 · 场次 2026-12-18 · 15:03 落盘（后台刷新中）`。
     * 为什么字数比 `FullQuantSnapshot.line()` 少：那句是"全市场 5587 只 · HH:mm 落盘快照（场次 …）"，
     * 它传达的是"这份是当前的"，而旧盘要传达的恰恰是"**不是**当前的、但可用"。
     */
    private fun staleNoteOf(snap: com.ceres.data.tdx.FullQuantSnapshot): String {
        // 旧盘也要把财务缺口说出口：否则 QuantData 按 note 文案判 financeMissing 时会漏掉
        // "旧盘本身是 quote-only / 财务沿用旧盘" 的情况，0 命中又被误读成市场结论。
        val tail = buildList {
            if (snap.financeCoverage == 0) add("财务未备齐（估值/财务轴未参与，仅行情轴可用）")
            if (snap.financeStale) add("财务沿用旧盘")
            snap.financeNote?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString(" · ")
        val base = "旧盘快照 · 场次 " + snap.sessionKey + " · " +
            com.ceres.data.clock.MarketClock.hhmmOf(snap.at) + " 落盘（后台刷新中）"
        return if (tail.isEmpty()) base else "$base · $tail"
    }

    /** 通达信筛选腿连续失败后，多久内不再先问它（腿级冷却，见 [screenEx]）。 */
    internal val SCREEN_TDX_COOLDOWN_MS = 5 * 60_000L

    /**
     * 大盘统计允许等的上限。
     *
     * 它是单腿（TDX 精确家数 / HTTP 池子兜底），没有别的腿能替它；
     * 而自选页首屏其余部分（行情/指数）早就回来了，p90 被它一条腿拖到 2.5s 不值得 ——
     * 超时就先渲染骨架值（[SK_BREADTH]），下一轮轮询再刷新。
     */
    private val BREADTH_BUDGET_MS = 4_000L

    /** 接口 × 源 健康矩阵（设置页可看、bench 可"断源"演练）。 */
    val matrix = SourceMatrix()

    init {
        // 设置页的「导出诊断日志」会调 RuntimeLog.dump()，这里把仓库自己知道的数字挂上去：

        com.ceres.data.perf.RuntimeLog.attach {
            buildString {
                append(cacheStats()).append('\n')
                append(incrementalState()).append('\n')
                append("预取：").append(prefetchState())
                // 主线程兜底计数：设置页「导出诊断」里要有这一行，N>0 就是有人在 UI 线程直接取数
                // （已被 NetGate 搬到 os-uihop，不会再卡帧，但说明那个调用点该改）。
                append('\n').append("线程跳转 ").append(com.ceres.data.axdata.NetGate.hopped())
                    .append(" 次（UI 线程直接取数会被搬到 os-uihop）").append('\n')
                append(skeletonState()).append('\n')
                // R12 Phase 3：重型任务闸门（谁在占、占多久、是否曾并行）+ 多作业扫描进度
                append(com.ceres.data.perf.HeavyJobGate.state()).append('\n')
                val jobs = com.ceres.data.perf.ScanJobs.summary()
                append("扫描作业：").append(if (jobs.isEmpty()) "无" else jobs).append('\n')
                append(com.ceres.data.perf.DayPolicy.summary()).append('\n')
                append(com.ceres.data.perf.DayPolicy.table()).append('\n')
                // 拒发台账：缺数据时先看这一段，能分清"网络"还是"被自家闸门拦的"
                append(gateReport())
            }
        }

        // 走 prefetch 低权重池且不占 NetGate 的令牌桶 —— 抢首屏的代价远大于晚 2 秒。
        // TDX 是二进制协议，让 DayPolicy 用仓库自己的"腿是否活着"来判断，别在这里另搞一次握手。
        com.ceres.data.perf.DayPolicy.bindDir(skeletonDir)
        com.ceres.data.perf.Scheduler.bindMatrix(matrix)
        // 复权因子的落盘目录（与骨架同根）：新增 `factors/<secid>.fx`，12h 有效
        com.ceres.data.local.FactorSignal.bindDir(skeletonDir)
        // R12 Phase 2：把量化快照的**唯一刷新入口**绑给 `QuantWarmup`。绑定放在 init 而不是
        // 调用点，是为了让"启动预热 / 旧盘后台刷新 / 前台首扫"共用同一个单飞 job（见 QuantWarmup 注释）。
        com.ceres.data.screen.QuantWarmup.bind {
            val t = fast ?: return@bind com.ceres.data.Result.Err("没有可用的实时腿（TDX 不可用）")
            t.quantSnapshotNetwork()
        }
        com.ceres.data.perf.DayPolicy.install(bg)
        // 多源校核的落盘目录（后台任务用，见 AuditRunner 的注释：它只排队，首屏一次都不跑）
        com.ceres.data.perf.AuditRunner.bindDir(skeletonDir)

        // 统一预取调度器（冷启让路 2s、停手 400ms 提优先级、同 key 去重、缓存已有就跳过）。
        com.ceres.data.perf.PrefetchPlanner.install(bg)
        // 按市场分仓绑（单槽位时代港美一绑就把 CN 的探针覆盖掉，见 PrefetchPlanner.skipProbes）。
        com.ceres.data.perf.PrefetchPlanner.bindSkipProbe(
            com.ceres.data.perf.PrefetchPlanner.MARKET_CN,
        ) { key -> prefetchKeyPresent(key) }

        // 反向通道的**唯一**订阅者（`PageGapBus` 只允许一个订阅者，多个会让同一件事被补取多次）。
        // 界面报"这一段我缺 N 只"后走 [fillFromGap]：定向补那几段、只叫醒那几段的订阅方。
        com.ceres.data.PageGapBus.listener = { gap -> fillFromGap(gap) }

        // RSS 三道闸门：10 秒采一次（不每帧采），超 600/720/800MB 依次淘汰 → 停预取 → 清内存缓存。
        bg.launch {
            while (true) {
                kotlinx.coroutines.delay(com.ceres.data.perf.MemoryBudget.RSS_SAMPLE_MS)
                runCatching {
                    // D-1：保留名单来自 UI 注册的 provider；不再写死 emptyList（否则 600MB 闸门
                    // 会把自选分时/日K 一并按"非自选"淘汰）。provider 为空时由 MemoryBudget 跳过定向淘汰。
                    com.ceres.data.perf.MemoryBudget.gates(http.cacheLimits()) {
                        com.ceres.data.perf.PrefetchPlanner.pause()
                    }
                }
            }
        }
    }

    /** 矩阵里出现过的腿名，顺序即"正常情况下"的偏好。 */
    private val legNames = listOf(LEG_TDX, LEG_HTTP)

    /** 本轮进程里"起了第二条腿"的次数（诊断用，证明对冲真的发生过）。 */
    private val hedges = AtomicInteger()
    private val rejections = java.util.concurrent.atomic.AtomicLong()
    private val winnerSwitches = java.util.concurrent.atomic.AtomicLong()


    private val valuationAskedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 估值列暂存（**零额外请求**的来源）：竞速时两条腿都发动了，tdx 先回（105ms）就把还在飞的
     * 东财腿 `cancelRest()` 掉了 —— 而那份结果里本来就带着 PE/PB/市值（东财 clist 的 f9/f23/f20）。
     *
     * 所以补位不必再发一次请求：先来这里找，找不到才发。
     * 存的是"最近一次看到的估值"，只在 `pe>0 && pb>0` 时写入（0 值没有信息量）。
     */
    private val valuationStash = java.util.concurrent.ConcurrentHashMap<String, ValuationTriple>()

    /** 估值三件套（见 [valuationStash]）。 */
    private data class ValuationTriple(val pe: Double, val pb: Double, val cap: Double, val floatCap: Double, val turnover: Double, val at: Long)

    /** 估值补位的冷却：同一只票 30 分钟内不重复问（见 [valuationAskedAt]）。 */
    private val valuationCooldownMs = 30 * 60 * 1000L

    /**
     * 估值补位的等待上限。比报价的 [QUOTES_DEADLINE_MS] 宽，因为它发生在**取数之后**、
     * 不在首屏预算里（同 `quotesBatch` 的"预算外补洞"给 FILL_EXTRA_MS 的理由）。
     * 超时就发原值：少一列 PE 比整页迟到更可接受。
     */
    private val VALUATION_FILL_MS = 3_000L

    /**
     * 一轮最多补多少只。
     *
     * 为什么需要上限：量化筛选会一次性把 400 只候选交给 `quotesBatch`，如果那 400 只全 PE=0，
     * 补位就变成一次 400 只的大请求 —— 那已经不是"顺手补一列"，而是把首屏预算整个吃掉。
     * 80 只的依据：自选页真实样本 24 只、发现页榜单一页 40 只，80 是这两者的两倍有富余；
     * 超出的部分下轮补（`valuationAskedAt` 只记问过的，没问的下一轮还在候选里）。
     */
    private val VALUATION_MAX_PER_ROUND = 80

    /** 每个数据集上次胜出的腿 + 时刻：竞速的"粘性"靠它（30 秒内不换源，见 [STICKY_MS]）。 */
    private val lastWin = java.util.concurrent.ConcurrentHashMap<SourceMatrix.Api, Pair<String, Long>>()

    /**
     * 探针专用：`false` 关掉粘性、`true` 强制粘性、`null` 按生产逻辑（默认）。
     * 为什么需要它：粘性有没有代价，只能靠"同一段代码、只切这一个开关"来量（见 `DataPathProbe`【7】）。
     */
    @Volatile
    var stickyForTest: Boolean? = null

    /**
     * 探针专用：让指定腿先"卡住"若干毫秒，用来验证对冲（生产代码不改它，默认 null）。
     * 为什么需要它：真实世界里"首腿今天很慢"是随机事件，靠等自然发生没法复现，
     * 而"最坏 8 秒"恰恰只在这种时候出现。
     */
    @Volatile
    var legDelayForTest: ((String) -> Long)? = null

    /**
     * 探针专用：临时改对冲窗口（null = 用 [HEDGE_AFTER_MS]）。
     * 设成很大的值就是"改前"的串行行为 —— 这样 A/B 用的是同一套代码、同一个网络、同一条腿，
     * 只差"要不要并行起第二条"，比拿两版代码各跑一次更可信。
     */
    @Volatile
    var hedgeWindowForTest: Long? = null

    /** 探针专用：让**本轮第一条腿**先卡住若干毫秒（不管它叫什么名字），用来复现"首腿今天很慢"。 */
    @Volatile
    var firstLegDelayForTest: Long = 0L

    /** 分时本地优先的计数与"本进程什么时候灌过"（见 [trendsLocal]）。 */
    private val trendsLocalHits = AtomicInteger()
    private val trendsLocalMisses = AtomicInteger()
    private val trendsSeededAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 交易中分时认盘上值的窗口：60s（一分钟一根 K，再长就明显滞后）。 */
    private val TRENDS_LIVE_TTL_MS = 60_000L

    private fun tdxUp(): Boolean = fast != null && !TdxCircuit.isOpen()


    /**
     * 记一次 TDX 腿的成败。**判据在 [TdxCircuit]**（数在那边，这里只转发）：
     * 连续 3 次"源本身坏了"才熔断 60 秒（到期半开探测一次）；"代码表加载中/表里没这只票/市场不归它管/
     * 结果被闸门判无效"这四种是我们自己的调用问题，**不计入**——否则某只转债不支持就能把整条
     * TDX 停一个冷却窗（1.9.10 真机：5 连接 / 275 请求 / 失败 4 就熔断了，原因就在这里）。
     */
    private fun noteFast(ok: Boolean, msg: String? = null) {
        TdxCircuit.note(ok, msg)
    }

    /** 一条腿：名字 + 现在能不能用 + 真正干活的挂起函数。 */
    private class Leg<T>(
        val name: String,
        val available: () -> Boolean,
        val call: suspend () -> Result<T>,
    )

    /**
     * 统一入口：按健康矩阵排序逐腿尝试，**空结果算失败**。
     *
     * @param api 矩阵的行（决定"哪条腿对这个接口更可靠"）
     * @param emptyIsFailure 空结果是否算失败。搜索/筛选/资讯这类"空是合法答案"的接口传 false，
     *   否则会把"没搜到"误判成"源挂了"，反而把好的源打进冷却。
     * @param isEmpty 判断"空"的口径（默认按 Collection 空；盘口/详情/债表各自覆盖）
     */
    /**
     * 通达信腿的口径归一：静态 PE 一律置 0（项目统一 TTM，见 [Units.normalizeQuote] 的注释），
     * 转债张→手、指数成交量也在这里按 amount 反推修正。
     */
    private fun Result<List<Quote>>.normalizeTdx(): Result<List<Quote>> = when (this) {
        is Result.Ok -> Result.Ok(value.map { com.ceres.data.units.Units.normalizeQuote(it, "tdx") })
        is Result.Err -> this
    }



    internal fun fallbackAllowed(api: com.ceres.data.SourceMatrix.Api): Boolean =
        api == com.ceres.data.SourceMatrix.Api.INDICES ||
            api == com.ceres.data.SourceMatrix.Api.BREADTH ||
            api == com.ceres.data.SourceMatrix.Api.BOARDS ||
            api == com.ceres.data.SourceMatrix.Api.RANK


    private val lastGoodByApi =
        java.util.concurrent.ConcurrentHashMap<com.ceres.data.SourceMatrix.Api, Any>()


    @Suppress("UNCHECKED_CAST")
    internal fun <T> age(value: T): T = when (value) {
        is List<*> -> (value.map {
            when (it) {
                is Quote -> it.copy(stale = true)
                is Bar -> it.copy(stale = true)
                is Board -> it.copy(stale = true)
                else -> it
            }
        } as T)
        is Breadth -> (value.copy(stale = true) as T)
        is MiniSeries -> (value.copy(stale = true) as T)
        is Bar -> (value.copy(stale = true) as T)
        is Board -> (value.copy(stale = true) as T)
        else -> value
    }

    /**
     * 统一入口：**先把数据集挂到协程上下文，再进竞速**。
     *
     * 为什么不能像以前那样在 `run()` 体里写 `Refusals.datasetKey = api.name`：那是全局变量，
     * 一个页面并发拉 QUOTES 与 TRENDS 时后开始的会覆盖前者（2026-12-02 实测"QUOTES 的请求记进
     * BARS"）。`inDataset` 用的是 `asContextElement`，子协程各自继承，换线程也不丢。
     */
    private suspend fun <T> run(
        api: SourceMatrix.Api,
        legs: List<Leg<T>>,
        emptyIsFailure: Boolean = true,
        isEmpty: (T) -> Boolean = { it is Collection<*> && it.isEmpty() },
        validate: ((T) -> String?)? = null,
        freshness: ((T) -> Long)? = null,
        hedgeAfterMs: Long = hedgeWindowForTest ?: HEDGE_AFTER_MS,
        backupKey: String = "",
    ): Result<T> = com.ceres.data.gate.SourceScheduler.inDataset(api.name, api.label, market = com.ceres.data.MarketMode.CN.tag) {
        runInScope(api, legs, emptyIsFailure, isEmpty, validate, freshness, hedgeAfterMs, backupKey)
    }

    private suspend fun <T> runInScope(
        api: SourceMatrix.Api,
        legs: List<Leg<T>>,
        emptyIsFailure: Boolean = true,
        isEmpty: (T) -> Boolean = { it is Collection<*> && it.isEmpty() },

        validate: ((T) -> String?)? = null,
        /**
         * 数据时点：两条腿都在对冲窗口内返回时，不按"谁先到"而是按"谁的数据更新"来选。
         * 通达信是实时快照、东财/腾讯有 1–3 秒延迟，纯先到会让同一个价格在两次轮询之间来回跳。
         */
        freshness: ((T) -> Long)? = null,
        hedgeAfterMs: Long = hedgeWindowForTest ?: HEDGE_AFTER_MS,
        /** 透传给 [attempt]：T2 顶替窗口键（能拿到 secid 的调用方给，如 `bars:$secid:$klt`）。 */
        backupKey: String = "",
    ): Result<T> = coroutineScope {
        // 数据集上下文由 `run()` 的 `inDataset` 挂好（这里不能自己写：`coroutineScope` 一进就是新
        // 作用域，`async(Pools.net)` 起的腿会换线程）。这里只做事后校验：没挂上就大声报出来，
        // 别让统计静默变空 —— 统计全空时人只会去怀疑闸门。

        // （sina-us-bar 一次 943KB 全历史、em-his 慢页）。被挡掉的条数记进探测台账，
        // 否则"预取为什么没跑这条腿"只能靠猜。
        val prefetchCtx = runCatching {
            com.ceres.data.axdata.NetGate.currentTier() == com.ceres.data.axdata.NetGate.Tier.PREFETCH
        }.getOrDefault(false)
        val tierFiltered = legs.filter { leg ->
            val t2 = com.ceres.data.gate.SourceTiers.of(leg.name) == com.ceres.data.gate.LegTier.BACKUP
            if (t2 && prefetchCtx) {
                com.ceres.data.perf.PrefetchPlanner.noteT2Blocked()
                false
            } else {
                true
            }
        }


        val halted = runCatching { com.ceres.data.gate.SourceGate.disabledNow() }.getOrDefault(emptySet())


        val userDisabled = runCatching { com.ceres.data.gate.SourceGate.disabled() }.getOrDefault(emptySet())
        val usable = tierFiltered.filter { leg ->
            val probe = leg.name in halted && leg.name !in userDisabled &&
                runCatching { com.ceres.data.gate.SourceGate.consumeProbe(leg.name) }.getOrDefault(false)
            !matrix.isDisabled(leg.name) && (leg.name !in halted || probe) && leg.available()
        }
        if (usable.isEmpty()) {
            // 所有腿都被禁用/不可用（例如 TDX 熔断中且 HTTP 被 bench 关掉）——仍然给出可读原因
            return@coroutineScope Result.Err(
                "${api.label}无可用数据源（${legs.joinToString("/") { it.name }}${disabledHint()}${legBlockedHint(legs)}）"
            )
        }
        val byName = usable.associateBy { it.name }

        //
        // 以前这里是 `sortedBy { if (health[it.name]?.status == DOWN) 1 else 0 }`：体检结论
        // （一天一次、跨日落盘）**无条件**压在矩阵（进程内 EWMA、秒级）之上。后果是"矩阵刚看见
        // 这条腿成功"也救不回一个昨天的 DOWN —— 反之昨天挂了今天好了，也得等下次体检才平反。
        // 现在分两段：
        //   ① 冷启第一阶段（这个接口在矩阵里**一条样本都还没有**）按当日体检的 `rotation` 起步，
        //      ——这让「每天按体检定首选源」这句承诺真的落地（此前 rotation 只喂腿表，run() 从不读）；
        //   ② 一旦任何一条腿采过样，排序完全交给矩阵；体检的 DOWN 位只在**该腿没有样本**时才生效。
        // 于是"体检定首腿"只在它真能起作用的头几拍成立，之后不和矩阵抢同一件事。

        // 所以这里也没有 rotation 可借：全新进程第一次调用时，所有腿要么 winsomely没有样本
        // （矩阵默认 score=1.0，按 `SourceMatrix.order` 的默认顺序），要么已有样本按战绩排。
        // 等价于原来"体检 OK 的源优先"那套——但不需要每天开机先打 13 个请求去猜。
        val matrixOrder = matrix.order(api, usable.map { it.name }).mapNotNull { byName[it] }
        val baseOrder = matrixOrder
        // 粘性：30 秒内上次赢的腿还在、没被判 DOWN，就继续让它当首腿。

        val stickyName = if (stickyForTest == false) null
        else lastWin[api]?.takeIf { System.currentTimeMillis() - it.second <= STICKY_MS }?.first
        // 粘性只看"这条腿还有没有样本在近期赢过"，不再叠体检的 DOWN 位（体检已下线）。
        val stickyLeg = baseOrder.firstOrNull { it.name == stickyName }
        val order = if (stickyLeg != null) listOf(stickyLeg) + baseOrder.filter { it !== stickyLeg } else baseOrder
        val stickyFirst = stickyLeg != null

        // 只有在"这个数据集上一条非 KEY 腿都没有"时，KEY 腿才保持原位。
        // 理由：KEY 腿有硬额度（hithink 200 次/分、tushare 1.0 QPS），把它们放在实时轮询的首位，

        val orderedByTier = run {
            val tiers = order.map { com.ceres.data.gate.SourceTiers.of(it.name) }
            if (tiers.all { it == com.ceres.data.gate.LegTier.KEY }) order
            else order.filterIndexed { i, _ -> tiers[i] != com.ceres.data.gate.LegTier.KEY } +
                order.filterIndexed { i, _ -> tiers[i] == com.ceres.data.gate.LegTier.KEY }
        }
        val orderFixed = orderedByTier
        // ① 抢跑（对冲）**按数据集**定（lead 第 2 条）：

        //   - 分时/K线/资讯：数据本身按天/按篇更新，多打一条腿只是白烧配额 → 顺序逐腿。
        val racing = api == SourceMatrix.Api.QUOTES || api == SourceMatrix.Api.INDICES ||
            api == SourceMatrix.Api.BOARDS || api == SourceMatrix.Api.RANK
        val notes = java.util.Collections.synchronizedList(ArrayList<String>(order.size))
        val firstLegName = orderFixed.firstOrNull()?.name.orEmpty()
        val running = ArrayList<Deferred<Pair<String, Result<T>>>>(HEDGE_MAX_LEGS)
        /** `running` 里每个 Deferred 对应的腿名（未完成的 Deferred 拿不到值，取消时要靠这份对齐）。 */
        val runningNames = HashMap<Deferred<Pair<String, Result<T>>>, String>()
        var next = 0


        fun cancelRest() {
            for (d in running) d.cancel()
        }

        fun launchOne(): Boolean {
            if (next >= orderFixed.size || running.size >= HEDGE_MAX_LEGS) return false
            val leg = orderFixed[next++]
            val first = next == 1
            val d = async(com.ceres.data.perf.Pools.net) {
                leg.name to attempt(api, leg, emptyIsFailure, isEmpty, notes, first, validate, backupKey)
            }
            runningNames[d] = leg.name
            running += d
            return true
        }

        launchOne()
        // 粘住的那条腿给更宽的窗口：它今天稳定，没必要 250ms 就再打一条腿（否则等于没粘）
        var wait = if (stickyFirst) hedgeAfterMs.coerceAtLeast(STICKY_HEDGE_MS) else hedgeAfterMs
        while (true) {
            if (running.isEmpty()) {
                if (launchOne()) {
                    wait = hedgeAfterMs
                    continue
                }

                // 为什么必须有这一步：`attempt` 的失败分支只把 Err 交出去，从不回落缓存——
                // 于是"所有腿同时被限流"时页面显示错误卡，而 3 秒前那份成功值明明还在。
                // 语义对齐 `Cache.kt` 的 stale-while-revalidate：**交旧值 + 标陈旧**，不是交空白。
                // **只对"整市场口径"的数据集回落**：指数 / 涨跌家数 / 板块 / 榜单。
                // 不能对按参数取数的接口（报价按 secid 列表、分时/K 线按单只、搜索按关键词、筛选按条件）
                // 回落——那会把「A 的结果」当成「B 的结果」交给界面，标了陈旧也仍然是错数据。

                @Suppress("UNCHECKED_CAST")
                val lastOk = if (fallbackAllowed(api)) lastGoodByApi[api] as? T else null
                if (lastOk != null) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "hedge",
                        "${api.label} 全部腿失败，回落上一次成功值（已标陈旧；失败 ${notes.size} 条）",
                    )
                    return@coroutineScope Result.Ok(age(lastOk))
                }
                return@coroutineScope Result.Err("${api.label}暂不可达（已尝试 ${notes.joinToString("；")}）")
            }
            val done = select<Pair<String, Result<T>>?> {
                for (d in running) d.onAwait { it }
                onTimeout(wait) { null }
            }
            if (done == null) {
                // **本地 socket 腿不参与竞速**（lead 第 2 条①）：TDX 是二进制协议、80 只快照 105ms，
                // 它慢下来只可能是"服务器在排队"或"这一批票多"，此后再打一条 HTTP 腿并不能让结果更快，
                // 只会每次都白烧一个 HTTP 请求（`hedges` 计数里那些"第二条腿"大半来自它）。
                // 所以首腿是 TDX 时就等它：真错了它会 Err/被 validate 拦，那时才轮到下一条腿。
                // 首腿是不是本地 socket（通达信）且它还在飞：`next == 1` 说明还没起过第二条腿。
                // 用它而不是"看 running 里谁在飞"——永远只有首腿会是本地 socket，且只会起一次。
                val firstIsLocal = firstLegName == LEG_TDX && next == 1
                if (firstIsLocal || !racing) {
                    // 非竞速数据集：也不起第二条，等首腿自己回（回了 Err 才顺序下一条）。
                    wait = Long.MAX_VALUE / 4
                    val only = select<Pair<String, Result<T>>?> {
                        for (d in running) d.onAwait { it }
                        onTimeout(wait) { null }
                    }
                    if (only == null) continue
                    running.removeAll { it.isCompleted }
                    if (only.second is Result.Ok) {
                        val name = only.first
                        lastWin[api] = name to System.currentTimeMillis()
                        com.ceres.data.gate.SourceScheduler.recordWin(name, api.name)
                        noteProvenance(api, name)
                        com.ceres.data.DataPulse.bumpScoped(
                            dataset = api.name,
                            secids = (only.second as? Result.Ok<T>)?.value.let(::secidsOf),
                            reason = "win:${api.name}:$name",
                        )
                        cancelRest()
                        return@coroutineScope (only.second as Result<T>)
                    }
                    // 失败：继续循环让 launchOne() 起下一条腿
                    wait = hedgeAfterMs
                    continue
                }
                // 首腿还没回：起第二条（若还有腿）。没有更多腿就无限等现有的那条。
                hedges.incrementAndGet()
                wait = if (launchOne()) hedgeAfterMs else Long.MAX_VALUE / 4
                continue
            }
            running.removeAll { it.isCompleted }
            var winner = done
            if (done.second is Result.Ok) {
                // 新鲜度优先：若还有腿在飞，给它 FRESHNESS_GRACE_MS 的机会；数据更新（时点更晚）的那条才判赢。
                if (freshness != null) {
                    val other = select<Pair<String, Result<T>>?> {
                        for (d in running) d.onAwait { it }
                        onTimeout(FRESHNESS_GRACE_MS) { null }
                    }
                    val otherOk = other?.second as? Result.Ok<T>
                    val doneOk = done.second as? Result.Ok<T>
                    if (otherOk != null && doneOk != null) {
                        val a = freshness(otherOk.value)
                        val b = freshness(doneOk.value)
                        val preferOther = when {
                            a > b -> true
                            a < b -> false
                            else -> other!!.first == stickyName // 时点相同：粘性优先，其次维持原顺序
                        }
                        if (preferOther) winner = other!!
                    }
                }
                val name = winner.first
                val prev = lastWin[api]
                if (prev?.first != null && prev.first != name && System.currentTimeMillis() - prev.second <= STICKY_MS) {
                    winnerSwitches.incrementAndGet()
                    com.ceres.data.diag.RuntimeLog.warn("hedge", "${api.label} 换了胜出的腿：${prev.first} → $name")
                }
                lastWin[api] = name to System.currentTimeMillis()
                // wins：这条腿成为"最终返回值"的次数（散点图的分子）。
                // 只在这里记——`attempt()` 里记会把"跑过但没赢"也算进去，那就成了第二个 requests。
                com.ceres.data.gate.SourceScheduler.recordWin(name, api.name)
                noteProvenance(api, name)
                // 作用域脉冲（T5，对标上游 `revalidatePath` 的作用域）：告诉 UI"这个数据集有新数据了"，
                // 而不是像以前那样任何源成功都全局推一次——全局推会让所有在等轮询的页面一起醒来重取。
                com.ceres.data.DataPulse.bumpScoped(
                    dataset = api.name,
                    secids = (winner.second as? Result.Ok<T>)?.value.let(::secidsOf),
                    reason = "win:${api.name}:$name",
                )
                // 其余在飞的腿立刻取消，别让它们继续占带宽/占闸
                cancelRest()
                return@coroutineScope (winner.second as Result<T>)
            }
            wait = if (stickyFirst) hedgeAfterMs.coerceAtLeast(STICKY_HEDGE_MS) else hedgeAfterMs
        }
        @Suppress("UNREACHABLE_CODE")
        Result.Err("${api.label}暂不可达")
    }

    /**
     * 从任意返回类型里挖出 secid 列表，供作用域脉冲带上"哪几只"。
     *
     * 只认 `Quote` 列表（`TrendPoint`/`Bar`/`OrderBook` 里没有 secid，拿不到就是空表）。
     * 空表 = "整个数据集有新数据"——比"假装知道是哪几只"安全。
     */
    private fun secidsOf(v: Any?): List<String> = when (v) {
        is List<*> -> v.mapNotNull { (it as? com.ceres.data.Quote)?.secid }.distinct()
        else -> emptyList()
    }


    private suspend fun noteProvenance(api: SourceMatrix.Api, leg: String) {
        val sink = PartsSink.Key.current() ?: return
        val tier = runCatching { com.ceres.data.gate.SourceTiers.of(leg) }.getOrNull()
        sink.onWinner(api.name.lowercase(), leg, tier)
    }

    /** 单腿尝试：记账 + 空结果口径。只有"给了可用数据"才返回 Ok。 */
    private suspend fun <T> attempt(
        api: SourceMatrix.Api,
        leg: Leg<T>,
        emptyIsFailure: Boolean,
        isEmpty: (T) -> Boolean,
        notes: MutableList<String>,
        first: Boolean = false,
        validate: ((T) -> String?)? = null,
        /** T2 备用腿的顶替窗口键（`bars:105.DJI:101` 这种）；空串=按 (数据集|腿名) 退化成粗粒度。 */
        backupKey: String = "",
    ): Result<T> {
        if (first && firstLegDelayForTest > 0) kotlinx.coroutines.delay(firstLegDelayForTest)
        legDelayForTest?.invoke(leg.name)?.takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
        val t0 = System.nanoTime()
        val r = try {
            // **T2 备用腿必须带顶替标记**（2026-11-27，datascout 的 C8 扫出来的：14 处直调全被静默拒发）。
            // 为什么放在这里统一包、而不是让 14 个调用点各写一遍：`run()` 是腿执行的唯一收口，
            // 这里能拿到 (数据集, 腿名)；标的维度由调用方通过 `backupKey` 参数给（拿得到 secid 的那一层）。
            // 语义衔接 `SourceScheduler`：无标记的 T2 = "想站主力位" → 拒；带标记的 T2 = "顶替一次" → 放行且计窗口。
            if (com.ceres.data.gate.SourceTiers.of(leg.name) == com.ceres.data.gate.LegTier.BACKUP) {
                com.ceres.data.gate.SourceScheduler.withBackupKey(
                    if (backupKey.isNotBlank()) backupKey else api.name + "|" + leg.name,
                ) { leg.call() }
            } else {
                leg.call()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.Err(t.message ?: t.javaClass.simpleName)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        val value = (r as? Result.Ok<T>)?.value
        val empty = value != null && emptyIsFailure && isEmpty(value)
        val invalid = if (value != null && !empty) validate?.invoke(value) else null
        return when {
            value != null && !empty && invalid == null -> {
                // 记下"这个数据集最近一次拿到的可用值"：**全部腿都失败时**用它回落（见下方终局分支）。
                // 记在 attempt 而不是"判赢"分支，是因为竞速/顺序/本地 socket 三条胜出路径分散在不同位置，
                // 漏掉任何一条就会在某个数据集上退化成"全失败 → 空白"。
                lastGoodByApi[api] = value
                matrix.note(api, leg.name, ok = true, ms = ms)
                // 绕闸门的腿（通达信）自己报一次 (源, 数据集) 的展示统计：
                // 闸门那条路不会为它记数，散点图/腿表于是永远少一个点。
                if (leg.name == LEG_TDX) {
                    com.ceres.data.gate.SourceScheduler.noteDatasetStats(leg.name, api.name, true, ms)
                }
                if (leg.name == LEG_TDX) noteFast(true)
                r
            }
            invalid != null -> {
                // 闸门拦住：这条腿的数据不可用。按失败记（不能按成功——否则降级链会一直信任它）
                matrix.note(api, leg.name, ok = false, ms = ms, msg = "结果无效：$invalid")
                if (leg.name == LEG_TDX) {
                    com.ceres.data.gate.SourceScheduler.noteDatasetStats(leg.name, api.name, false, ms)
                }
                if (leg.name == LEG_TDX) noteFast(false, "结果无效：$invalid")
                rejections.incrementAndGet()
                notes += "${leg.name} 结果无效（$invalid）"
                com.ceres.data.diag.RuntimeLog.warn("hedge", "${api.label} 闸门拦下 ${leg.name}：$invalid")
                Result.Err("${leg.name} 结果无效（$invalid）")
            }
            empty -> {
                matrix.note(api, leg.name, ok = true, ms = ms, empty = true, msg = "空结果")
                if (leg.name == LEG_TDX) {
                    com.ceres.data.gate.SourceScheduler.noteDatasetStats(leg.name, api.name, false, ms)
                    noteFast(false, "返回空结果")
                }
                notes += "${leg.name} 返回空结果"
                Result.Err("${leg.name} 返回空结果")
            }
            else -> {
                val msg = (r as? Result.Err)?.message ?: "未知错误"
                matrix.note(api, leg.name, ok = false, ms = ms, msg = msg)
                if (leg.name == LEG_TDX) {
                    com.ceres.data.gate.SourceScheduler.noteDatasetStats(leg.name, api.name, false, ms)
                    noteFast(false, msg)
                }
                notes += "${leg.name} $msg"
                Result.Err(msg)
            }
        }
    }

    private fun disabledHint(): String =
        matrix.disabledSources().takeIf { it.isNotEmpty() }?.let { "，已禁用 ${it.joinToString(",")}" } ?: ""


    private fun legBlockedHint(legs: List<Leg<*>>): String {
        val ids = legs.map { it.name }.distinct()
        val specs = runCatching {
            ids.mapNotNull { com.ceres.data.gate.SourceRegistry.byId(it) }
        }.getOrDefault(emptyList())
        val tempCruise = specs.filter {
            runCatching { com.ceres.data.gate.SourceGate.tempDisableRemainingMs(it.id) > 0L }.getOrDefault(false)
        }
        val schedCool = specs.filter {
            runCatching {
                com.ceres.data.gate.SourceScheduler.cooldownRemainingMs(it) > 0L
            }.getOrDefault(false)
        }
        val probed = specs.filter {
            runCatching { com.ceres.data.gate.SourceGate.probeIssuedRecently(it.id) }.getOrDefault(false)
        }
        if (tempCruise.isEmpty() && schedCool.isEmpty()) return ""
        val probedTried = probed.isNotEmpty()
        return if (probedTried) {
            "，源冷却中，已按你的刷新试一次（${(tempCruise + schedCool).map { it.label }.distinct().joinToString("/")}）"
        } else {
            val parts = ArrayList<String>()
            if (tempCruise.isNotEmpty()) {
                parts += tempCruise.joinToString("/") {
                    val ms = runCatching { com.ceres.data.gate.SourceGate.tempDisableRemainingMs(it.id) }.getOrDefault(0L)
                    "${it.label} 临时停用 ${(ms + 999) / 1000}s"
                }
            }
            if (schedCool.isNotEmpty()) {
                parts += schedCool.joinToString("/") {
                    val ms = runCatching { com.ceres.data.gate.SourceScheduler.cooldownRemainingMs(it) }.getOrDefault(0L)
                    "${it.label} 冷却中 ${(ms + 999) / 1000}s"
                }
            }
            "，源失败等待冷却（${parts.joinToString("、")}）"
        }
    }


    private fun grantUserRetry(datasets: List<String>): com.ceres.data.gate.SourceScheduler.RetryPlan {
        val plan = com.ceres.data.gate.SourceScheduler.requestUserRetry(datasets)
        plan.allowedLegs.forEach { src ->
            runCatching { com.ceres.data.gate.SourceGate.allowProbe(src) }
        }
        runCatching {
            com.ceres.data.diag.RuntimeLog.event(
                kind = com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                api = "refresh.probe",
                detail = plan.message,
                ms = 0L,
            )
        }
        return plan
    }


    private fun clsLeg(limit: Int) = Leg(LEG_CLS, {
        !matrix.isDisabled(LEG_CLS) && !com.ceres.data.gate.SourceGate.isDisabled("cls")
    }) {
        com.ceres.data.axdata.ClsSource.telegraph(limit)
    }


    private fun wscnLeg(limit: Int) = Leg(LEG_WSCN, {
        !matrix.isDisabled(LEG_WSCN) && !com.ceres.data.gate.SourceGate.isDisabled(LEG_WSCN)
    }) {
        com.ceres.data.news.WscnSource.lives(limit)
    }

    private fun jin10Leg(limit: Int) = Leg(LEG_JIN10, {
        !matrix.isDisabled(LEG_JIN10) && !com.ceres.data.gate.SourceGate.isDisabled(LEG_JIN10)
    }) {
        com.ceres.data.news.Jin10Source.flash(limit)
    }

    /** HTTP 腿（复合源）。 */
    private fun <T> httpLeg(call: suspend () -> Result<T>) =
        Leg(LEG_HTTP, { !matrix.isDisabled(LEG_HTTP) }) { call() }

    /** TDX 腿；[fast] 为 null 时永远不可用（模拟器/桌面预览）。 */
    private fun <T> tdxLeg(
        timeoutMs: Long = FAST_TIMEOUT_MS,

        ignoreCircuit: Boolean = false,
        call: suspend (TdxRepository) -> Result<T>,
    ): Leg<T> = Leg(LEG_TDX, { if (ignoreCircuit) fast != null else tdxUp() }) {
        val t = fast ?: return@Leg Result.Err("通达信不可用")
        // 半开探测：冷却到期后只放一个请求出去（[TdxCircuit.enter] 抢名额，未熔断时恒 true）；
        // 抢不到说明别的请求正在探测 → 这条腿本轮让路（文案含「半开探测」，不计入熔断计数）。
        if (!ignoreCircuit && !TdxCircuit.enter()) {
            return@Leg Result.Err("半开探测进行中（本轮由其它请求探测）")
        }
        // 硬超时：socket 卡住（换网/DNS 黑洞）时 3 秒必须落到 HTTP，不能让首屏转圈
        val r = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { call(t) }
        r ?: Result.Err("通达信超时 ${timeoutMs}ms")
    }



    /**
     * 这个 secid 归不归 A 股腿管。
     *
     * A 股/深沪 `0.`–`99.`（含北交所 `2.`）+ 境外指数 `100.`（上证页顶栏的 HSI/NDX 走这条腿）。
     * 港股 `116.` / 美股 `105.–107.` / 期货 `113.` 一律不属于这里 —— 它们由 `GlobalRepository` 处理，
     * 传进来只有两种可能：调用方忘了分组，或者 UI 直接把搜索结果塞进了 A 股页面。
     *
     * 为什么**必须挡**而不是"ETF 式静默丢弃"：东财/通达信收到 `116.00700` 会当未知代码返回空，
     * 上层 `mapNotNull` 一过滤就变成"这只票凭空消失"，比报错更难查（这正是 v1.7.0 修过的坑）。
     */
    /**
     * 给"PE/PB/市值为 0"的票补一次估值（批量、单次 HTTP、带冷却）。
     *
     * 为什么必须补在这里而不是 [EastmoneyRepository.fillValuation] 的调用点：
     * 那个函数是**逐只**的（每只一次 `quotes()`），20 只自选就是 20 次请求 —— 而东财 clist
     * 本来就支持多 secid 一次问完。批量维度只在数据层这个位置拿得到。
     *
     * 判据只看 `pe <= 0` **一个条件**，实测依据（2026-12-08 探针）：
     * 茅台 quotes 里 `pe=0` 但 `pb=7.07`、`市值=19162亿` —— 说明 tdx 那条腿只丢了 PE
     * （`Units.normalizeQuote` 只把静态 PE 置 0，PB/市值/换手是照常过的）。
     * 第一版写成"pe/pb/市值三个都为 0"就一个都不补，探针当场抓出来。
     * ETF/转债/指数/港美天生没有这一列（实测 510300/113050/159915 在东财也是 0），
     * 用 [Units.kindOf] 先剔掉，否则每轮白问一遍且恒为 0。
     * 亏损股：东财也回 `pe<=0`，出口那道 `if (v.pe <= 0.0 && v.pb <= 0.0) return@map q` 会原样保留，
     * 不会被伪造成正数 —— 这一条比"请求省一次"重要。
     */
    private suspend fun fillValuations(rows: List<Quote>, force: Boolean = false): List<Quote> {
        if (rows.isEmpty()) return rows
        val now = System.currentTimeMillis()
        val need = rows.filter { q ->
            // 非 A 股个股（港股/美股/ETF/转债/指数/期货）天生没有这一列，不参与补位
            isCnLeg(q.secid) &&
                com.ceres.data.units.Units.kindOf(q.secid) == com.ceres.data.units.SecurityKind.STOCK &&
                q.pe <= 0.0 &&
                (force || (now - (valuationAskedAt[q.secid] ?: 0L)) > valuationCooldownMs)
        }.map { it.secid }.take(VALUATION_MAX_PER_ROUND)
        if (need.isEmpty()) return rows
        // 先在暂存里找（零请求）：竞速输掉的那条 HTTP 腿刚把估值带回来过（见 [valuationStash]）。
        // 30 分钟内的都算新鲜 —— 估值随财报变，不随价格变。
        val fromStash = need.count { valuationStash[it]?.let { t -> now - t.at < valuationCooldownMs } == true }
        val stillNeed = need.filter { id ->
            val t = valuationStash[id]
            t == null || (now - t.at) >= valuationCooldownMs
        }
        // stash 命中的直接改 rows，不发请求
        if (fromStash > 0) {
            val stashed = mergeValuationStash(rows, now)
            if (stillNeed.isEmpty()) {
                if (com.ceres.data.diag.RuntimeLog.enabled) {
                    com.ceres.data.diag.RuntimeLog.warn("valuation", "估值补位：$fromStash 只来自竞速暂存（零请求）")
                }
                return stashed
            }
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.warn("valuation", "估值补位：$fromStash 只来自暂存，${stillNeed.size} 只需请求")
            }
            return fillValuationsStrict(stashed, stillNeed, now)
        }
        return fillValuationsStrict(rows, need, now)
    }


    private fun mergeValuationStash(rows: List<Quote>, now: Long): List<Quote> {
        if (rows.isEmpty() || valuationStash.isEmpty()) return rows
        var filled = 0
        val out = rows.map { q ->
            val t = valuationStash[q.secid] ?: return@map q
            if (now - t.at >= valuationCooldownMs) return@map q
            if (q.pe > 0.0 && q.pb > 0.0) return@map q
            filled++
            val f = ValuationMerge.fill(
                q.pe, q.pb, q.marketCap, q.floatCap, q.turnover,
                ValuationMerge.Stash(t.pe, t.pb, t.cap, t.floatCap, t.turnover, t.at),
            )
            q.copy(
                pe = f.pe, pb = f.pb,
                marketCap = if (f.marketCap > 0.0) f.marketCap else q.marketCap,
                floatCap = if (f.floatCap > 0.0) f.floatCap else q.floatCap,
                turnover = if (f.turnover > 0.0) f.turnover else q.turnover,
            )
        }
        if (filled > 0 && com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.warn("valuation", "零请求补位：$filled 只来自竞速暂存")
        }
        return out
    }

    /** 补位第二段：只处理 [need] 里还在冷却外的票（真正的请求在这里发）。 */
    private suspend fun fillValuationsStrict(rows: List<Quote>, needRaw: List<String>, now: Long): List<Quote> {
        val need = needRaw.take(VALUATION_MAX_PER_ROUND)
        if (need.isEmpty()) return rows
        need.forEach { valuationAskedAt[it] = now }
        val t0 = System.nanoTime()
        val asked: Result<List<Quote>>? = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(VALUATION_FILL_MS) {
                @Suppress("UNCHECKED_CAST")
                (http.quotes(need) as Any as Result<List<Quote>>)
            }
        }.getOrNull()
        val extra: List<Quote> = when (asked) {
            is Result.Ok<List<Quote>> -> asked.value
            else -> emptyList()
        }
        // 补到的也进暂存：同一只票下一轮（可能换了个调用方）就不必再问
        val nowAt = System.currentTimeMillis()
        extra.forEach { v ->
            if (v.pe > 0.0 || v.pb > 0.0) {
                valuationStash[v.secid] = ValuationTriple(v.pe, v.pb, v.marketCap, v.floatCap, v.turnover, nowAt)
            }
        }
        val byId = extra.associateBy { it.secid }
        if (byId.isEmpty()) return rows
        var fixed = 0
        val out = rows.map { q ->
            val v = byId[q.secid] ?: return@map q
            if (v.pe <= 0.0 && v.pb <= 0.0) return@map q   // 补到了也是 0（亏损股/停牌），别装作补好
            fixed++
            q.copy(
                pe = v.pe, pb = v.pb,
                marketCap = if (v.marketCap > 0.0) v.marketCap else q.marketCap,
                floatCap = if (v.floatCap > 0.0) v.floatCap else q.floatCap,
                turnover = if (v.turnover > 0.0) v.turnover else q.turnover,
            )
        }
        if (com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.warn(
                "valuation",
                "估值补位：问 ${need.size} 只，补到 $fixed 只（${need.take(3).joinToString()}）",
            )
        }
        return out
    }

    internal fun isCnLeg(secid: String): Boolean {
        val head = secid.trim().substringBefore('.', "")
        val n = head.toIntOrNull() ?: return true // 没有市场号的裸代码按 A 股处理（老调用方兼容）
        return n in 0..99 || n == 100
    }

    private fun foreign(secids: List<String>): List<String> = secids.filterNot { isCnLeg(it) }

    /** 单票接口的统一文案：说清"该找谁"，而不是只说"不支持"。 */
    private fun foreignSecid(secid: String): String =
        "该标的不属于 A 股市场的数据源（$secid）；港股/美股/期货请走对应市场仓库"

    // ------------------------------------------------------------------ 实时路径

    override suspend fun quotes(secids: List<String>): Result<List<Quote>> =
        when (val r = quotesBatch(secids)) {
            is Result.Ok -> Result.Ok(r.value.rows)
            is Result.Err -> r
        }

    /**
     * 批量行情 + 缺失清单（[MarketRepository.quotesBatch]）。
     *
     * 内部就是原来的 [quotesCore]，差别只在出口：它把"请求了但没拿到"的 id 变成 [MissingQuote]，
     * 而不是让 UI 自己算差集。**整批全缺**仍然是 `Err`（那说明源挂了，不是"这几只没有"）。
     */
    override suspend fun quotesBatch(secids: List<String>): Result<com.ceres.data.QuoteBatch> {
        if (secids.isEmpty()) return Result.Ok(com.ceres.data.QuoteBatch(emptyList(), emptyList()))
        // 统一需求入口（调度引擎第 ①步，2026-11-28）：
        // `enabled=false` 时这一行就是 `quotesCore(secids)`，行为与直连逐字节一致（灰度要求）；
        // 打开后它负责 60ms 合并、in-flight 去重、按腿上限切批、超时返回已到的部分。
        val sched = com.ceres.data.perf.Scheduler
        val merged = when (val r = sched.quotesMerged(
            com.ceres.data.perf.Scheduler.Demand(
                dataset = com.ceres.data.perf.DayPolicy.Dataset.QUOTES,
                secids = secids,
                market = MarketMode.CN,
                priority = com.ceres.data.perf.Scheduler.Pri.INTERACTIVE,
                deadlineMs = QUOTES_DEADLINE_MS,
                owner = "quotesBatch",
            ),
        ) { batch ->
            // 一批失败不许掀桌：交给 Scheduler 记账，整批都空时它自己变 Err
            quotesCore(batch)
        }) {
            is Result.Ok -> r.value
            // **整批 Err 也继续往下走**：`quotesCore` 的补洞是在 Scheduler 的 deadline 里跑的，
            // 而 deadline 一到整批就被取消（实测日志 `超时批=1` + `补齐缺失 2 只（补到 0 只）`），
            // 于是 22 只真行情明明已经拿到、却因为"补两只补不到"整批变成 Err。
            // 这里改成"Err 也当空结果继续"，由下面**预算外**的补洞决定最终给什么。
            is Result.Err -> com.ceres.data.perf.Scheduler.Merged(emptyList(), secids, true, 0L)
        }
        var rows = merged.rows
        val timedOut = merged.timedOut
        // ---- 预算外补洞（2026-12-03 自选页事故的第四层，也是最后一块）----
        //
        // 为什么必须放在 Scheduler 之外：调度器的 1500ms 是"首屏预算"，它一到就把整批取消。
        // 补洞天然发生在"主取数之后"，留在里面等于永远被取消（日志里 `补齐缺失 2 只（补到 0 只）`
        // 那一行就是这个）。补洞是**收尾工作**，允许比首屏预算多花一点：这里给 FILL_EXTRA_MS。
        val missIds = secids.filter { id -> rows.none { it.secid == id } }
        if (missIds.isNotEmpty()) {
            val extra = kotlinx.coroutines.withTimeoutOrNull(FILL_EXTRA_MS) {
                runCatching { http.quotes(missIds) }.getOrNull()
            }
            val got = (extra as? Result.Ok)?.value.orEmpty()
            if (got.isNotEmpty()) {
                rows = rows + got
                // 2026-12-29 QuoteOrderProbe 抓出来的账：预算外补洞是**真出网拿到的行**，但这里
                // 绕过了 run()，于是 lastWin 还停在上一次（或从未有过 → 诊断显示"胜出腿=(无)"）、
                // deltaAt/lastQuoteById 也没写 → 下一轮增量没有基线，又回到冷启动全量。
                // 按 run() 同口径记账：胜出腿 = http（补洞走的 HTTP 行情腿），基线时刻与值一起落。
                val gotAt = System.currentTimeMillis()
                got.forEach { q ->
                    lastQuoteById[q.secid] = q
                    deltaAt[q.secid] = gotAt
                }
                lastWin[SourceMatrix.Api.QUOTES] = "http" to gotAt
                lastMissing = secids.filter { id -> rows.none { it.secid == id } }
                if (com.ceres.data.diag.RuntimeLog.enabled) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "quotes",
                        "预算外补洞：缺 ${missIds.size} 只，补到 ${got.size} 只（${got.map { it.secid }.take(3).joinToString()}）",
                    )
                }
            }
        }
        // 休市跳过了首屏骨架。调度超时、预算外补洞也全缺时，仍允许原有时效内的参考价。
        if (rows.isEmpty() && !preferQuoteSkeleton()) {
            rows = (skeletonTry(secids) as? Result.Ok)?.value.orEmpty()
        }
        if (rows.isEmpty()) return Result.Err("行情暂不可达：这批票源一条都没回")
        // **零请求估值合并**（2026-12-09，T-010）：竞速里输掉的那条 HTTP 腿往往已经把 PE/PB/市值
        // 带回来了（写在 [valuationStash]），而这里的 `rows` 是赢家那条腿的整行 —— 以前从不读 stash，

        // 现在先在出口做一次纯内存字段合并：零请求、零延迟，把"已经有值却被丢掉"的这部分救回来。
        // 仍然**不动网络**：真缺的票还是靠下面的预热与 [quotesWithValuation]，热路径不加 RTT。
        rows = mergeValuationStash(rows, System.currentTimeMillis())
        // **估值补位放在这里**（2026-12-08 第二次修正）：`quotes()` 走的是 `quotesBatch`，
        // 它用的是调度器回了什么（`merged.rows`），而不是 `quotesCore` 的返回值 ——
        // 补在 `quotesCore` 出口等于没补（探针当场抓出来：20/20 拿到行情、PE 仍是 0/20）。
        // 所以唯一正确的补位点是**这个批量出口**：无论上游走增量/骨架/竞速/补洞，都在这里收口。
        // 估值**异步预热**，不在这里等（实测同步等会加 2.2s，自选首帧直接变慢一倍）。
        // 预热只做一件零风险的事：把估值的到手结果写进 [valuationStash]，下一轮（1 秒后）
        // 同一个出口就能零请求补上。真正需要"这一帧就有 PE"的调用方（AI 分析、量化筛选）
        // 走 [quotesWithValuation]，那里才同步等。
        kickValuationWarm(rows)
        val missing = secids.filter { id -> rows.none { it.secid == id } }
            .map { id ->
                com.ceres.data.MissingQuote(
                    secid = id,
                    // 超时时人话要说清"是我们等够了"，不是"这只票没有"
                    reason = if (timedOut) "等待超时（${QUOTES_DEADLINE_MS}ms 内没回齐）" else missingReasonFor(id),
                    name = nameFor(id),
                    code = id.substringAfter('.', "").ifBlank { null },
                )
            }
        return Result.Ok(com.ceres.data.QuoteBatch(rows, missing))
    }

    /**
     * 报价 + **同步补估值**（PE/PB/市值/换手）。
     *
     * 给"这一帧就要 PE"的调用方用：AI 分析的 `DefaultAnalysisEngine.kt:422`、量化的 `QuantData.kt`。
     * 自选页/行情页**不要**用它 —— 那里多等一次 HTTP 就是首帧变慢（实测 2.2s）。
     *
     * 为什么需要它而不是让 `quotes()` 自带补位：`quotes()` 是每秒轮询的热路径，
     * 补位在里面等于给每一轮都加一次串行 RTT。分成两个入口，热路径保持原样。
     */
    override suspend fun quotesWithValuation(secids: List<String>): Result<List<Quote>> {
        val r = quotes(secids)
        if (r !is Result.Ok) return r
        val filled = try {
            // force=true：这个入口的语义就是"这一帧必须有 PE"，预热那本的冷却账对它不适用
            // （否则刚被 `kickValuationWarm` 记账的票会被自己的冷却挡住，PE 永远补不上 ——
            //   2026-12-08 探针当场抓到的就是这个）。
            kotlinx.coroutines.withContext(io) { fillValuations(r.value, force = true) }
        } catch (t: Throwable) {
            r.value
        }
        filled.forEach { q -> if (q.pe > 0.0) lastQuoteById[q.secid] = q }
        return Result.Ok(filled)
    }

    /**
     * 估值预热（**不阻塞调用方**）。
     *
     * 只在真的有票缺 PE 时启动，且受 [valuationCooldownMs] 约束（同一只票 30 分钟内只预热一次）。
     * 失败的预热也记账：一条腿被限速时不至于每轮重打。
     */
    private fun kickValuationWarm(rows: List<Quote>) {
        if (rows.isEmpty()) return
        val now = System.currentTimeMillis()
        val need = rows.filter { q ->
            isCnLeg(q.secid) &&
                com.ceres.data.units.Units.kindOf(q.secid) == com.ceres.data.units.SecurityKind.STOCK &&
                q.pe <= 0.0 &&
                (now - (valuationAskedAt[q.secid] ?: 0L)) > valuationCooldownMs
        }.map { it.secid }.take(VALUATION_MAX_PER_ROUND)
        if (need.isEmpty()) return
        need.forEach { valuationAskedAt[it] = now }
        bg.launch(io) {
            runCatching {
                kotlinx.coroutines.withTimeoutOrNull(VALUATION_FILL_MS) {
                    @Suppress("UNCHECKED_CAST")
                    (http.quotes(need) as Any as Result<List<Quote>>) as? Result.Ok<List<Quote>>
                }?.let { ok ->
                    val at = System.currentTimeMillis()
                    ok.value.forEach { v ->
                        if (v.pe > 0.0 || v.pb > 0.0) {
                            valuationStash[v.secid] = ValuationTriple(
                                v.pe, v.pb, v.marketCap, v.floatCap, v.turnover, at,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * 缺行情那只票的**显示名**（只查本地，不发请求 —— 缺行情时再联网就变成"为了报错而请求"）。
     *
     * 顺序：上一轮快照 → 通达信代码表 → null（UI 退到去前缀代码，再退到「—」）。
     * 为什么不让 UI 自己看 map：UI 只有 secid，任何"猜名字"的写法都会把内部编号印成标题。
     */
    private fun nameFor(secid: String): String? =
        lastQuoteById[secid]?.name?.takeIf { it.isNotBlank() }
            ?: fast?.nameOf(secid)


    private fun missingReasonFor(secid: String): String {
        // 先说"这到底是不是我这个市场的东西"：CN 仓库里出现 `116.00700` / `105.AAPL` / `113.SC2601`

        when (MarketMode.of(secid)) {
            MarketMode.HK -> return "该标的由港美源提供，切到港股市场查看"
            MarketMode.US -> return "该标的由港美源提供，切到美股市场查看"
            MarketMode.FUT -> return "该标的由期货源提供，期货行情不在 A 股页显示"
            MarketMode.CN -> Unit
        }
        // 期货/期权的 `1xx.` 代码（im/ic/if 之类）在 A 股仓库里也走不到任何腿
        val bare = secid.substringAfter('.', "")
        if (Regex("^(IM|IC|IH|IF|TF|TS|T|SC|AU|AG|CU|AL|RB|RU|M|Y|P|C|I|J|JM|JD|FG|MA|TA|SR|CF|OI|RM|AP|CJ|UR|SA|PF|PK|EG|PG|L|V|PP|EB|SM|SF|HC|SS|NI|SN|PB|ZN|BC)$")
                .containsMatchIn(bare.uppercase())
        ) {
            return "该标的由期货源提供，期货行情不在 A 股页显示"
        }
        if (fast != null && !tdxUp()) return "行情源暂不可用"
        return "数据源未返回该标的行情"
    }

    private suspend fun quotesCore(secids: List<String>): Result<List<Quote>> {
        val bad = foreign(secids)
        if (bad.isNotEmpty()) {
            // 混批到这里说明上层没按市场分组（正常路径不会）。只查自家的，并把丢掉的票记进告警，
            // 绝不把 `116.00700` 发给东财/通达信（它们会回空，然后被当成"取不到"）。
            val msg = "不属于 A 股市场的 ${bad.size} 只已跳过：" + bad.take(3).joinToString(",")
            lastQuotesWarning = msg
            // 两个 RuntimeLog 同名不同职责，这里一律写全名，避免解析到另一个：
            //   perf.RuntimeLog = 线程审计（IOAudit 快照、设置页「导出诊断日志」）→ 276 行用
            //   diag.RuntimeLog = 事件流（NET/CACHE/FALLBACK…，内存环形 2000 条）→ 752 行与本行用
            com.ceres.data.diag.RuntimeLog.warn("isolation", msg)
            val mine = secids.filter { isCnLeg(it) }
            if (mine.isEmpty()) return Result.Err("这批 secid 都不属于 A 股市场：${bad.take(3).joinToString(",")}")
            return quotesCore(mine)
        }
        // 先试增量：同一批票在 30 秒内被再次请求、且有基线（我们手上已有上次的完整 Quote）时，
        // 只拉"变化量"，价格/量/额/盘口都按 delta 覆盖，基本面字段沿用基线。
        // 增量命中时也要报一次：`deltaTry` 返回的是"基线 + 变化量"的合并结果，
        // 没有任何一行变化时它就是上一轮的原样，正好是"无变化"这一档的证据。
        deltaTry(secids)?.let { r ->
            (r as? Result.Ok)?.value?.let { observeQuotesSignal(it) }
            return r
        }
        // 休市轮询可能只发一次，不把唯一一次机会交给骨架。
        if (preferQuoteSkeleton()) skeletonTry(secids)?.let { return it }
        fullCalls.incrementAndGet()
        // 闸门：**先验证再认赢**。三条硬规则，任何一条不过这条腿就作废、
        // 让另一条腿去赢（而不是"返回部分结果"——部分结果会让界面把旧行当成新行）。
        // ---------------------------------------------------------------- 身份校验（P0 2026-11-24）
        // 规则按重要性排：
        //   ① 行内的身份（secid 的代码段 + 行自带的 code）必须与请求对得上，否则**丢弃**并 warn("IDENT")；
        //   ② 丢弃后剩下的就是"拿到的"，缺的那些进 missing（不是失败——源零行是常态：退市/无此码）；
        //   ③ 只有**全缺**才算这条腿挂了（那才是源不可用）。
        // 为什么不能像以前那样"数量不一致就整批判失败"：自选里混进一只退市票会让整页行情变红，
        // 而"整批放过"又等于把别人的价格挂到自己头上 —— 逐 id 判定是唯一两头都不亏的做法。
        val mismatched = java.util.concurrent.atomic.AtomicInteger(0)
        val droppedDirty = java.util.concurrent.atomic.AtomicInteger(0)
        // 被丢掉脏行的 secid：它们必须进 missing（否则界面会以为"这只票这轮没问到"）
        val secidsDirty = java.util.Collections.synchronizedSet(HashSet<String>(4))
        val cleanLeg: (List<Quote>) -> List<Quote> = { list ->
            val identOk = cleanQuoteIdentities(list, secids) { q ->
                mismatched.incrementAndGet()
                com.ceres.data.diag.RuntimeLog.warn(
                    "IDENT",
                    "行情身份错位已丢弃：请求 $secids，回来的行 secid=${q.secid} code=${q.code} name=${q.name}",
                )
            }
            // 逐只丢掉**明显不成立的行**（价格 <=0 且不是停牌、名字为空）：
            // 它们不参与"这条腿行不行"的判定，只作为这一只的缺失留给补洞。
            val keep = ArrayList<Quote>(identOk.size)
            for (q in identOk) {
                val bad = (q.price <= 0.0 && !q.suspended) || q.name.isBlank()
                if (bad) {
                    droppedDirty.incrementAndGet()
                    com.ceres.data.diag.RuntimeLog.warn(
                        "QUOTE_DIRTY",
                        "丢弃无效行 ${q.secid} name=${q.name} price=${q.price} suspended=${q.suspended}",
                    )
                    if (q.secid in secids) secidsDirty.add(q.secid)
                } else {
                    keep.add(q)
                }
            }
            keep
        }
        // 闸门只判**这条腿整体是否可用**，不判单票的质量。
        //

        // 原来的写法是"**任何一行** price<=0（且非停牌）或 name 为空，就把**整条腿**判脏、丢掉整条腿"。
        // 后果与 §1「部分 ≠ 全部」正好相反：22 只真行情被 1 只脏行连坐——
        // `AboutScreen.kt` 1.9.20 记的是同一类事故（"一条脏数据就能让同批 13 只真行情一起没掉"），
        // 当时在 UI 侧改成了逐只成行，但数据层的闸门没跟着改，于是它又从这个入口长回来了。
        // 现在：脏行**逐只丢弃**（记 warn 带 secid），剩下的照常当这条腿的成果；
        // 只剩"零行"（一只都没回来）与"全部脏"才是这条腿不可用。
        val gate: (List<Quote>) -> String? = { list ->
            when {
                list.isEmpty() -> "零行（源没回这批票里的任何一只）"
                else -> null
            }
        }
        var r = run(
            SourceMatrix.Api.QUOTES,
            listOf(
                tdxLeg { t ->
                    val x: Result<List<Quote>> = t.quotes(secids).normalizeTdx()
                    if (x is Result.Ok) Result.Ok(cleanLeg(x.value)) else x
                },
                httpLeg {
                    val x = http.quotes(secids)
                    if (x is Result.Ok) {
                        // **赢不赢都先存估值**（见 valuationStash）：它是竞速里被 `cancelRest()` 掉的那份，
                        // 存下来就能让补位变成零请求。只存有值的，0 值没有信息量。
                        val now = System.currentTimeMillis()
                        x.value.forEach { q ->
                            if (q.pe > 0.0 || q.pb > 0.0) {
                                valuationStash[q.secid] = ValuationTriple(
                                    q.pe, q.pb, q.marketCap, q.floatCap, q.turnover, now,
                                )
                            }
                        }
                        Result.Ok(cleanLeg(x.value))
                    } else x
                },
            ),
            validate = gate,
            // 时点更新者优先（通达信实时 vs 东财/腾讯延迟 1–3 秒）：
            // 不这么做的话，两次轮询由不同源胜出，价格会来回跳几百毫秒的差。
            freshness = { list -> list.maxOfOrNull { it.quoteAt } ?: 0L },
        )
        // **部分结果不算成功**（P0 2026-11-23）：`run()` 只要拿到非空就当这轮赢了，
        // 于是 6 只转债里 TDX 只认识 2 只（另外 4 只已退市、快照里没有）时，剩下 4 只就永远没人补——

        // 这里对 QUOTES 做一次补洞：数量不够就再问另一条腿，按 secid 合并。
        // **整批 Err 时也要补洞**（2026-12-03 自选页事故的第二层）：`run()` 判 Err 意味着
        // "两条腿都没赢"，但"没赢"不等于"这批票都没数据"——实测 `0.920002` 与 `1.113050`
        // 单独问 HTTP 都有值（47.12 / 144.967），而"两只一起问"时 TDX 一只都不剩（都不在代码表）、
        // HTTP 又可能正被限速冷却挡住。这时如果按"整批失败"直接返回，那两只就永远补不回来。
        // 所以 Err 分支把**全部请求票**当成 missing 再问一次 HTTP：拿到多少算多少。
        val missing = when (val ok = r) {
            is Result.Ok<*> -> {
                @Suppress("UNCHECKED_CAST")
                val got = ok.value as List<Quote>
                // 脏行被丢掉的票也要补（它不在 got 里，但更要说清"是我们判它脏"，不是"没问到"）
                secids.filter { id -> got.none { it.secid == id } }
            }
            is Result.Err -> secids
        }
        if (missing.isNotEmpty()) {
            val second = runCatching { http.quotes(missing) }.getOrNull()
            val extra = (second as? Result.Ok)?.value.orEmpty()
            if (extra.isNotEmpty()) {
                val merged = (r as? Result.Ok)?.value.orEmpty().toMutableList()
                val have = merged.map { it.secid }.toMutableSet()
                extra.filter { have.add(it.secid) }.forEach { merged.add(it) }
                // 按调用方给的顺序还原，避免 UI 行错位（错位比缺失更像 bug）
                val byId = merged.associateBy { it.secid }
                r = Result.Ok(secids.mapNotNull { byId[it] })
            }
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.warn(
                    "quotes",
                    "补齐缺失 ${missing.size} 只：" + missing.take(3).joinToString(",") +
                        "（补到 ${(second as? Result.Ok)?.value?.size ?: 0} 只）",
                )
            }
        }
        // 逐 id 记下"这一轮到底缺了谁"（UI 据此显示「—」+ 抬头一句 N 只取不到）：
        // 放在补洞之后算，所以"补到了"就不算缺。
        val freshNow = (r as? Result.Ok)?.value.orEmpty()
        lastMissing = secids.filter { id -> freshNow.none { it.secid == id } }
        lastMismatched = mismatched.get()
        if (lastMissing.isNotEmpty() || lastMismatched > 0) {
            com.ceres.data.diag.RuntimeLog.warn(
                "quotes",
                "本轮报价：拿到 ${freshNow.size}/${secids.size}，缺 ${lastMissing.take(4).joinToString(",")}" +
                    (if (lastMismatched > 0) "，身份错位丢弃 $lastMismatched 行" else ""),
            )
        }
        // 记下基线：下次 30 秒内的同一批票才有东西可合并
        val gotAt = System.currentTimeMillis()
        val fresh = freshNow
        fresh.forEach { q ->
            lastQuoteById[q.secid] = q
            deltaAt[q.secid] = gotAt
        }

        // 没有 HTTP 状态码可看，解错列时外界没有任何信号。腾讯快照是独立的第二套数据，
        // 拉一次比对 price，偏差 >1% 记 warn（不阻断、按票 5 分钟一条）。
        // 只在 TDX 赢的这一轮触发：HTTP 赢的时候"见证人"和"被告"是同一套数据，比了等于没比。
        if (fresh.isNotEmpty() && lastWin[SourceMatrix.Api.QUOTES]?.first == "tdx") {
            com.ceres.data.perf.QuoteCrosscheck.maybeVerify(fresh, bg) { ids ->
                (http.quotes(ids) as? Result.Ok)?.value.orEmpty()
            }
        }
        // 校核只排队（延迟 1.5s、os-prefetch 池、每票每日一次），首屏路径上不做任何比对
        if (fresh.isNotEmpty()) {
            com.ceres.data.perf.AuditRunner.onQuotes(
                fresh,
                { id -> http.localStore?.cachedBars(id, 101).orEmpty() },
                bg,
            )
        }
        if (fresh.isNotEmpty() && skeletonEnabled) {
            // 落盘走 os-local（磁盘活），别占网络线程；骨架自己 2 秒节流，轮询再快也只写两秒一次。
            //
            // **必须合并写**（2026-11-24 真机事故）：`write` 是整文件替换，自选页写 24 行之后，
            // 详情页/单票刷新拿到的 1 只又把整份覆盖成 1 行 —— 诊断里 `SKEL quotes hit rows=24`
            // 与 `missing rows=1` 交替出现、冷启第一帧只剩 1 张卡，就是这个。
            // 合并放在 `writeMerged` 内部、且**在节流之后**做（节流前读到的可能是上一轮还没落盘的旧文件）。
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching {
                    skeletons.writeMerged(
                        SK_QUOTES,
                        com.ceres.data.local.Skeletons.quotes,
                        fresh,
                        at = gotAt,
                    ) { old, new -> mergeQuotesSkeleton(old, new) }
                }
            }
        }
        // 变化率采样（调度引擎 ⑤）：这一批票「值有没有变」只有这里知道 —— `quotesCore` 走
        // 增量/骨架/腿竞速，整条批量报价路径**不写 RepoCache**，缓存层那个采样点覆盖不到 QUOTES。
        observeQuotesSignal(fresh)
        // 估值补位**不在这里做**：`quotes()` 的调用方走的是 `quotesBatch`，它不读这里的返回值。
        // 唯一正确的收口点是 `quotesBatch` 的出口（见那里的注释与探针证据）。
        return r
    }

    /**
     * 给报到 [com.ceres.data.perf.Cadence] 一个"这一轮行情变没变"的指纹。
     *
     * 指纹只取**会变的三个字段**（价、量、额）：名字/市场/代码这些一轮到底不变，
     * 混进去只会让步进逻辑更容易判"变"。用 `Double.toBits()` 而不是 `toString()`——
     * 后者每秒要拼 24 个字符串，纯白付。
     */
    private fun observeQuotesSignal(rows: List<Quote>) {
        if (rows.isEmpty()) return
        // 两条**必须**做到的稳定性（第一版没做，盘前静止行情也判出 2 次"有变化"）：
        //  ① 按 secid 排序再算 —— 不同腿（TDX/HTTP）返回的行序不一定一样，顺序一变指纹就变；
        //  ② 数值先量化 —— 价按 0.001、量与额按整数取整，避免不同源的浮点尾差被当成"变了"。

        var sig = 1125899906842597L
        for (q in rows.sortedBy { it.secid }) {
            sig = sig * 31 + Math.round(q.price * 1000.0)
            sig = sig * 31 + Math.round(q.volume)
            sig = sig * 31 + Math.round(q.amount)
        }
        com.ceres.data.perf.Cadence.observe(com.ceres.data.perf.DayPolicy.Dataset.QUOTES.name, "CN", sig)
    }


    private fun mergeQuotesSkeleton(old: List<Quote>, new: List<Quote>): List<Quote> {
        if (old.isEmpty()) return new
        val byId = LinkedHashMap<String, Quote>(old.size + new.size)
        for (q in new) byId[q.secid] = q
        for (q in old) byId.putIfAbsent(q.secid, q) // 再补旧票：未出现的必须留着
        if (byId.size <= SKEL_QUOTES_MAX) return byId.values.toList()
        // 超上限：新值全留，旧值按原顺序截断
        val keep = LinkedHashSet<String>(SKEL_QUOTES_MAX * 2)
        new.forEach { keep.add(it.secid) }
        for (q in old) {
            if (keep.size >= SKEL_QUOTES_MAX) break
            keep.add(q.secid)
        }
        return byId.values.filter { keep.contains(it.secid) }
    }

    /** 增量路径。返回 null = 该走全量（任何一种前提不满足，或增量本身失败）。 */
    private suspend fun deltaTry(secids: List<String>): Result<List<Quote>>? {
        if (secids.isEmpty() || secids.size > DELTA_MAX_SECIDS) return null
        val t = fast ?: return null
        // ④ 只在 TDX 是当前健康腿时用增量：矩阵说上次成功的是 HTTP 就走全量，别在降级期硬试。
        if (!tdxUp() || matrix.isDisabled(LEG_TDX)) return null
        if (matrix.lastGood(SourceMatrix.Api.QUOTES) == LEG_HTTP) return null
        val now = System.currentTimeMillis()
        // ③b 跨交易日：cursor 是服务端全局版本号，跨日会跳（见 `deltaDay` 注释）。
        // 每轮只读一次交易日；不变时是个 volatile 读，代价可忽略。归零后本轮的 cursor 全是 0，
        // 服务端按"全量快照"语义回，`deltaChanged` 也就不会被"伪变化"污染。
        val day = runCatching { clockProvider().let { com.ceres.data.clock.MarketClock.dataSourceDay() } }
            .getOrDefault("")
        if (day.isNotEmpty() && day != deltaDay) {
            deltaDay = day
            deltaCursor.clear()
        }
        // ③ 30 秒窗口 + 必须有基线（没有基线就合并不出完整 Quote，pe/市值会变成 0）
        val baselines = ArrayList<Quote>(secids.size)
        for (id in secids) {
            val last = deltaAt[id] ?: return null
            if (now - last > DELTA_WINDOW_MS) return null
            baselines += lastQuoteById[id] ?: return null
        }

        if (!tdxGate.tryAcquire(1, java.util.concurrent.TimeUnit.SECONDS)) return null
        val t0 = System.nanoTime()
        try {
            val cursors = secids.associateWith { deltaCursor[it] ?: 0L }
            val r = kotlinx.coroutines.withTimeoutOrNull(DELTA_TIMEOUT_MS) { t.refresh(secids, cursors) }
                ?: run {
                    // 超时：cursor 可能已经"半更新"，一律作废，下一次回到 cursor=0 的快照语义
                    secids.forEach { deltaCursor.remove(it) }
                    deltaFallbacks.incrementAndGet()
                    return null
                }
            val deltas = when (r) {
                is Result.Ok -> r.value
                is Result.Err -> {
                    secids.forEach { deltaCursor.remove(it) }
                    deltaFallbacks.incrementAndGet()
                    return null
                }
            }
            val ms = (System.nanoTime() - t0) / 1_000_000
            deltaCalls.incrementAndGet()
            deltaMsSum.addAndGet(ms)
            matrix.note(SourceMatrix.Api.QUOTES, LEG_TDX, ok = true, ms = ms)
            // ② 空列表 = 无变化：把基线原样退回（这就是"保持旧值"），并记一次 empty
            if (deltas.isEmpty()) {
                deltaEmpty.incrementAndGet()
                baselines.forEach { deltaAt[it.secid] = now }
                // **无变化绝不 bump 数据版本**（Lead B4 判据）：cursor 回传 0 条 = 值没动，
                // 这时候推一次 `DataPulse` 会让自选页白白重组一遍（80 行 × 每 3 秒）。
                // 注意：这里不 bump 也能保证界面拿到最新值 —— 轮询本身会把 `Result.Ok(baselines)` 交回去。
                return Result.Ok(baselines)
            }
            val byId = HashMap<String, com.ceres.data.tdx.TdxQuoteDelta>(deltas.size)
            deltas.forEach { d ->
                val id = (if (d.market == 1) "1." else if (d.market == 0) "0." else "${d.market}.") + d.code
                byId[id] = d
                deltaCursor[id] = d.cursor
            }
            // ⑤ 合并：行情字段用 delta，基本面（pe/pb/市值/换手）沿用基线 —— 它们一天最多变一次。
            val merged = baselines.map { base ->
                // **新鲜度对整批刷新，不是只刷新"回来的那些"**。
                //
                // 为什么（2026-11-28 随 `parseRefresh` 条数门放宽一起改）：0x0547 只回版本号比 cursor
                // 新的票，已同步的票根本不出现（实测 req 6 → resp 3）。原先这里把 `deltaAt` 写在
                // `?: return@map base` 之后，于是**没变化的票永远刷不到 `deltaAt`** —— 一分钟后它们
                // 全部超过 `DELTA_WINDOW_MS`（30s），`deltaTry` 的前置检查直接 `return null`，
                // 整批退回 80 只全量，而"票没动"恰恰是最常见的状态。这一轮服务端已确认整批的版本
                // （回来的 = 变了，没回来的 = 版本等于我们传的 cursor、仍是当前值），所以整批都算新鲜。
                deltaAt[base.secid] = now
                val d = byId[base.secid] ?: return@map base
                val mergedQuote = base.copy(
                    price = d.price,
                    prevClose = d.prevClose,
                    open = d.open,
                    high = d.high,
                    low = d.low,
                    volume = d.volumeLots.toDouble(),
                    amount = d.amount,
                    amplitude = com.ceres.data.units.Units.amplitudePct(d.high, d.low, d.prevClose),
                    // 与 quotesBatch 同一判定（见 Tradeless）：过去这里只判 price，详情页与自选页会打架
                    suspended = com.ceres.data.Tradeless.ofSessionAware(d.price, d.prevClose, d.volumeLots.toDouble(), d.amount),
                )
                lastQuoteById[base.secid] = mergedQuote
                mergedQuote
            }
            deltaChanged.incrementAndGet()
            // 只把"真的变了"的票交出去：`bumpScoped` 的作用域会被 `DataPulse.datasetMatches` /
            // secids 用来判断"这次回来的数据跟我有关吗"，把整批 80 只都塞进去等于没筛。
            com.ceres.data.DataPulse.bumpScoped(
                dataset = SourceMatrix.Api.QUOTES.name,
                secids = byId.keys.toList(),
                reason = "delta:tdx",
            )
            return Result.Ok(merged)
        } finally {
            tdxGate.release()
        }
    }

    /**
     * 实时分时（给盯盘的分时图轮询用，`StockScreen`/`ChartFullScreen`）。
     *
     * 与 [trends] 的区别：
     *  - 交易时段**不走 `trendsLocal` 的 60s 本地优先**（那张图必须秒级动）；
     *  - http 腿走 [EastmoneyRepository.trendsLive]（fresh-only，不吃 stale 旧值）；
     *  - 成功结果照旧 `seedTrends` 回灌本地（实时刷新也顺手修好本地库）。
     * 非交易时段没有"实时"可言，直接退回 [trends]（本地优先 + 完整性闸）。
     */
    override suspend fun trendsLive(secid: String, days: Int): Result<List<TrendPoint>> {
        if (!isCnLeg(secid)) return Result.Err(foreignSecid(secid))
        val live = runCatching {
            val c = com.ceres.data.clock.MarketClock.now()
            com.ceres.data.clock.MarketClock.isLiveQuote(com.ceres.data.clock.MarketClock.phase(c))
        }.getOrDefault(false)
        if (!live) return trends(secid, days)
        val r = run(
            SourceMatrix.Api.TRENDS,
            listOf(
                tdxLeg { it.trends(secid, days).chronological(days) },
                Leg(LEG_THS, { days <= 1 && !matrix.isDisabled(LEG_THS) }) {
                    if (!isCnLeg(secid)) Result.Err("同花顺分时只覆盖 A 股（$secid）")
                    else com.ceres.data.ths.ThsTrends.trends(secid)
                },
                httpLeg { http.trendsLive(secid, days).chronological(days) },
            ),
            backupKey = "trends:" + secid,
            validate = if (days == 1) {
                { pts -> com.ceres.data.local.TrendsCompleteness.checkTrends(pts, com.ceres.data.clock.MarketClock.ClockMarket.CN, 1) }
            } else null,
        )
        if (r is Result.Ok && r.value.isNotEmpty()) {
            val pts = r.value
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching { http.seedTrends(secid, days, pts) }
                trendsSeededAt[secid + ":" + days] = System.currentTimeMillis()
            }
        }
        return r
    }

    override suspend fun trends(secid: String, days: Int): Result<List<TrendPoint>> {
        if (!isCnLeg(secid)) return Result.Err(foreignSecid(secid))
        // 本地优先：有盘上分时且"还不该变"就直接返回，别让"有本地还要等网络"发生在分时这条最热的路径上。
        trendsLocal(secid, days)?.let {
            trendsLocalHits.incrementAndGet()
            return Result.Ok(it)
        }
        trendsLocalMisses.incrementAndGet()
        val r = run(
            SourceMatrix.Api.TRENDS,
            listOf(
                tdxLeg { it.trends(secid, days).chronological(days) },

                // 只覆盖 A 股、只给当天——`days > 1` 时让给 em-push2（它才有多日）。
                Leg(LEG_THS, { days <= 1 && !matrix.isDisabled(LEG_THS) }) {
                    if (!isCnLeg(secid)) Result.Err("同花顺分时只覆盖 A 股（$secid）")
                    else com.ceres.data.ths.ThsTrends.trends(secid)
                },
                // 实时腿不吃缓存旧值（getStrict）：旧值当成功结果回灌 seed 会把缓存变成"永远新鲜"，

                httpLeg { http.trendsLive(secid, days).chronological(days) },
            ),
            // T2 顶替窗口按 (数据集, 标的)：分时第二腿（同花顺）每只票 5 分钟最多顶一次
            backupKey = "trends:" + secid,
            validate = if (days == 1) {
                { pts -> com.ceres.data.local.TrendsCompleteness.checkTrends(pts, com.ceres.data.clock.MarketClock.ClockMarket.CN, 1) }
            } else null,
        )
        // 通达信腿返回的数据**不经过 RepoCache**（它是二进制协议直出），所以必须在这里补灌一次，
        // 否则 `cachedTrends` 永远是 0 行 —— 这正是"每次冷启都要重新拉分时"的根因。

        // 哪几条腿试过、各自的理由是什么（`notes` 已在 run() 里攒好），而不是只有一张空卡片。
        if (r is Result.Ok && r.value.isNotEmpty()) {
            val pts = r.value
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching { http.seedTrends(secid, days, pts) }
                trendsSeededAt[secid + ":" + days] = System.currentTimeMillis()
            }
        } else if (com.ceres.data.diag.RuntimeLog.enabled) {
            val why = when (r) {
                is Result.Err -> r.message
                is Result.Ok -> "全部腿返回空结果"
            }
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.PARSE, "trends",
                "$secid days=$days 失败：$why",
                0L, 0, false,
            )
        }
        return r
    }


    private fun trendsLocal(secid: String, days: Int): List<TrendPoint>? {
        val local = http.localStore?.cachedTrends(secid, days) ?: return null
        if (local.isEmpty()) return null
        // 2026-12-31：网络腿闸门同口径兜底（盘上旧值可能是「上一交易日整段冒充今日」）
        if (com.ceres.data.local.TrendsCompleteness.checkTrends(local, com.ceres.data.clock.MarketClock.ClockMarket.CN, days) != null) return null
        val session = runCatching {
            com.ceres.data.clock.MarketClock.sessionState().session
        }.getOrNull()
        val trading = session == com.ceres.data.clock.MarketClock.Session.TRADING ||
            session == com.ceres.data.clock.MarketClock.Session.CALL_AUCTION

        // ① 交易中：只认"本进程 60 秒内刚灌过"的值（分时是活的，必须动）。
        //    但即使是交易中，盘上那条曲线也不可能已经画到收盘之后（换日残留、上一场整段）。
        //    盘上分时的时区就是本市场时区，`now()` 与本进程同一时钟，可直接比。
        // 首个时段的开盘时刻之前，"末点在未来"这件事不成立（时间轴还没走到今天），
        // 上限由 `maxAllowedLastMinute` 自己判 —— 见其注释里 2026-12-10 那个反向 bug。
        val now = runCatching { com.ceres.data.clock.MarketClock.now() }.getOrNull()
        val lastMin = com.ceres.data.local.TrendsCompleteness.minuteOfDay(local.maxOf { it.time })
        val sessionsNow = runCatching {
            com.ceres.data.clock.MarketClock.profile().sessions
        }.getOrNull().orEmpty()
        if (now != null && lastMin >= 0) {
            val cap = com.ceres.data.local.TrendsCompleteness.maxAllowedLastMinute(sessionsNow, now.minutes)
            if (cap != null &&
                lastMin > cap + com.ceres.data.local.TrendsCompleteness.FUTURE_TOLERANCE_MIN
            ) {
                return null
            }
        }
        if (trading) {
            val seededAt = trendsSeededAt[secid + ":" + days] ?: 0L
            return if (System.currentTimeMillis() - seededAt <= TRENDS_LIVE_TTL_MS) local else null
        }

        // ② 非交易时段：过 [TrendsCompleteness.isComplete]（末点不许在未来 + 必须画到刚结束那一节）。
        val sessions = sessionsNow
        val last = local.maxByOrNull {
            com.ceres.data.local.TrendsCompleteness.minuteOfDay(it.time)
        }?.time.orEmpty()
        // 带日期判：盘前只要"末点时刻合法"就把**标着今天日期**的昨收整段放行过（2026-12-10
        // criterion-same 审计的反例）。`expectedDay` 在盘前由 `sessionTradingDay` 自然退回上一交易日。
        // HybridRepository 只服务 A 股，时钟市场写死 CN（与上面的 `MarketClock.now()` 同一市场）。
        val expectedDay = runCatching {
            com.ceres.data.clock.MarketClock.sessionTradingDay(
                com.ceres.data.clock.MarketClock.ClockMarket.CN,
            )
        }.getOrNull()
        val dataDay = local.firstOrNull { it.day.isNotBlank() }?.day
        return if (com.ceres.data.local.TrendsCompleteness.isComplete(
                last, sessions.orEmpty(), now?.minutes, expectedDay, dataDay,
            )
        ) local else null
    }

    /** 分时本地命中/未命中（探针与诊断用）。 */
    /** 诊断：对冲起腿次数 + 分时本地命中（`cacheStats()` 尾部也会带一行）。 */
    fun hedgeState(): String = "对冲：起第二条腿 ${hedges.get()} 次（窗口 ${HEDGE_AFTER_MS}ms，最多 ${HEDGE_MAX_LEGS} 条并行）"

    /** 起过多少次"第二条腿"（探针断言"顺序数据集不起对冲"用）。 */
    fun hedgeCount(): Long = hedges.get().toLong()

    /** 通达信这条路现在能不能用（给探针分支用：腿在不在，会直接改变"要不要抢跑"的行为）。 */
    fun tdxAlive(): Boolean = tdxUp()

    fun trendsState(): String =
        "分时本地：命中 ${trendsLocalHits.get()} 次 · 未命中 ${trendsLocalMisses.get()} 次" +
            "（交易中 ${TRENDS_LIVE_TTL_MS / 1000}s 内认盘上值，其余时段直接认盘上值）"


    private fun Result<List<TrendPoint>>.chronological(days: Int): Result<List<TrendPoint>> {
        if (days <= 1 || this !is Result.Ok) return this
        val v = value
        if (v.size < 2) return this
        val first = v.first().time
        val last = v.last().time
        if (first.length < 11 || last.length < 11) return this
        return if (first <= last) this else Result.Ok(v.asReversed())
    }


    override suspend fun manualRefresh(secids: List<String>) {
        manualRefresh(secids, com.ceres.data.gate.SourceScheduler.RefreshReason.USER)
    }

    /**
     * 手刷带原因的重载（G-04）：默认（接口契约）是 [RefreshReason.USER]；
     * 轮询/后台路径若走这里必须显式传 `BACKGROUND`，不会触发任何解冷却/探测令牌。
     */
    suspend fun manualRefresh(
        secids: List<String>,
        reason: com.ceres.data.gate.SourceScheduler.RefreshReason,
    ) {
        val ids = secids.filter { isCnLeg(it) }
        if (ids.isEmpty()) return
        if (reason == com.ceres.data.gate.SourceScheduler.RefreshReason.USER) {
            grantUserRetry(listOf("QUOTES"))
        }
        // 先把增量窗口与骨架的"已给过"记录清掉，免得下一轮又命中同类快路径
        ids.forEach {
            deltaAt.remove(it)
            lastQuoteById.remove(it)
            deltaCursor.remove(it)
        }
        // 注意：这里**不能** `skeletonServed.clear()`（清空 = 重新允许顶替）。

        blockSkeletonsForRefresh(listOf(SK_QUOTES) + ids.map { skDetail(it) })
        val fresh = (runCatching { http.forceQuotes(ids) }.getOrNull() as? Result.Ok)?.value.orEmpty()
        if (fresh.isEmpty()) return
        val now = System.currentTimeMillis()
        fresh.forEach { q ->
            lastQuoteById[q.secid] = q
            deltaAt[q.secid] = now
        }
    }

    /** 手动刷新 K 线：跳缓存取一次（图表页的刷新按钮 / 下拉刷新走这里）。 */
    override suspend fun manualRefreshBars(secid: String, klt: Int, limit: Int) {
        manualRefreshBars(secid, klt, limit, com.ceres.data.gate.SourceScheduler.RefreshReason.USER)
    }

    suspend fun manualRefreshBars(
        secid: String,
        klt: Int,
        limit: Int,
        reason: com.ceres.data.gate.SourceScheduler.RefreshReason,
    ) {
        if (!isCnLeg(secid)) return
        if (reason == com.ceres.data.gate.SourceScheduler.RefreshReason.USER) {
            grantUserRetry(listOf("BARS"))
        }
        runCatching { http.forceBars(secid, klt, limit) }
    }

    override suspend fun bars(secid: String, klt: Int, limit: Int): Result<List<Bar>> =
        if (!isCnLeg(secid)) Result.Err(foreignSecid(secid)) else run(
        SourceMatrix.Api.BARS,
        listOf(
            tdxLeg { it.bars(secid, klt, limit) },
            httpLeg { http.bars(secid, klt, limit) },
        ),
        // A 股日 K 第三腿（新浪 `sina-cn-bar`，T2）顶替窗口按 (数据集, 标的, 周期)
        backupKey = "bars:" + secid + ":" + klt,
    )

    override suspend fun book(secid: String): Result<OrderBook> =
        // 指数没有买卖盘：它的快照记录里根本不带五档字段，按股票结构去解析只会读到别的字段
        // （实测 1.000001 → bid1=447003.12×817，那是成交额一类的东西被当成了买一价）。
        // 这一类必须在**数据层**拒掉，而不是让 UI 拿到一堆看着合法的假价位再决定藏不藏。
        if (com.ceres.data.Markets.kindOf(secid) == SecurityKind.INDEX) {
            Result.Err("指数没有五档盘口（指数由成分股加权得出，没有买卖挂单）")
        } else if (!isCnLeg(secid)) Result.Err(foreignSecid(secid)) else run(
        SourceMatrix.Api.BOOK,
        listOf(
            tdxLeg { it.book(secid) },

            // 它**不进 QUOTES**：参数组合一改就 403，当报价主力等于把行情押在一个随时会翻脸的源上。
            // `Ok(null)` 表示"这次源没给五档"（收盘后/停牌/整片填 0），要让给下一条腿，不能当成功。
            Leg(LEG_BAIDU, { !matrix.isDisabled(LEG_BAIDU) }) {
                if (!isCnLeg(secid)) Result.Err("百度五档只覆盖 A 股（$secid）")
                else when (val r = com.ceres.data.baidu.BaiduQuote.book(secid)) {
                    is Result.Ok -> r.value?.let { Result.Ok(it) } ?: Result.Err("百度这次没给五档")
                    is Result.Err -> r
                }
            },
            httpLeg { http.book(secid) },
        ),
        isEmpty = { it.bids.isEmpty() && it.asks.isEmpty() },
    )

    override suspend fun trades(secid: String, count: Int): Result<List<Trade>> = run(
        SourceMatrix.Api.TRADES,
        listOf(
            tdxLeg { t ->
                when (val r = t.trades(secid, count)) {
                    is Result.Ok -> Result.Ok(
                        r.value.map {
                            // TDX 的 status：0=主动买、1=主动卖；对外统一成 +1/-1/0
                            val side = when (it.status) {
                                0 -> 1
                                1 -> -1
                                else -> 0
                            }
                            Trade(it.time, it.price, it.volume.toDouble(), it.amount, side)
                        },
                    )
                    is Result.Err -> Result.Err(r.message)
                }
            },
            httpLeg { http.trades(secid, count) },
        ),
    )

    /**
     * 详情页是最吃实时性的页面：快照+分时+K线+五档+逐笔**并行**，资讯只有 HTTP 有。
     * 每一段各自走 failover，任何一段失败都不影响其它段（用 null/空列表降级，而不是整页报错）；
     * 但**行情这一段必须是真实数据**——行情都空的时候返回 Err（UI 显示"行情暂不可达"），
     * 而不是渲染一个字段全 0 的"假股票"。
     *
     * 允许首帧吃磁盘骨架：骨架命中时 [StockDetail.skeleton] 标出 present/pending；
     * pending 段只是"骨架没存、等待补取"，**不写进 `problems`**（那里只放真实错误）。
     */
    override suspend fun detail(secid: String): Result<StockDetail> =
        detailImpl(secid, allowSkeleton = true)

    /**
     * 强制网络刷新详情：绕过 `skeletonGate` 直接走下面的七段网络并行路径。
     * 调用方保留骨架显示直到本方法返回新 `StockDetail`（新结果 `skeleton == null`）。
     */
    suspend fun refreshDetail(secid: String): Result<StockDetail> =
        detailImpl(secid, allowSkeleton = false)

    private suspend fun detailImpl(secid: String, allowSkeleton: Boolean): Result<StockDetail> = if (!isCnLeg(secid)) {
        Result.Err(foreignSecid(secid))
    } else coroutineScope {
        // 个股页首屏：磁盘骨架（价格 + 五档）先画，K线/分时各自有同步种子（见 prefetchCharts），
        // 这一发只是"让标题栏的价格不是空的"。冷却 10 秒后必须回网络，不会一直吃旧值。
        val sk = skDetail(secid)
        if (allowSkeleton && skeletonGate(sk)) {
            val snap = skelRead(sk, com.ceres.data.local.Skeletons.detail)
            if (snap != null) {
                skeletonServed(sk)
                PartsSink.Key.current()?.onSkeleton(
                    SourceMatrix.Api.DETAIL.name, "", skeletons.readAt(sk) ?: 0L,
                )
                // 骨架只存"价格 + 五档"（几百字节），所以资讯/情绪卡这一帧是空的。
                // 而本地库里通常有上一次的详情分片（含资讯 10 条），读它只要几毫秒，

                val extra = runCatching {
                    kotlinx.coroutines.withContext(io) { http.cachedDetail(secid) }
                }.getOrNull()
                // 52 周高低也要在这一帧补齐（2026-08-12 空值普查）：骨架快照里**没有**这三格
                // （它只存"价格 + 五档"），而骨架命中时这里是**提前 return** —— 于是详情页
                // 命中骨架的那一帧永远看不到「距 52 周高」，要等第二次进页面才有了。

                val skBars = runCatching {
                    kotlinx.coroutines.withContext(io) { http.cachedBars(secid, 101) }
                }.getOrNull().orEmpty()
                val skHl = com.ceres.data.stat.RangeStats.highLow(skBars)
                // 骨架首帧的真实披露：哪些段这一帧里有（QUOTE 必有；BOOK 看骨架是否存了五档；
                // 资讯/公司资料/分红看上面的补位是否命中），哪些段还没有、需要网络补取。
                // pending 只是"还没补到"，绝不能写进 problems（problems 只表示真实错误）。
                val skPresent = LinkedHashSet<String>().apply {
                    add(com.ceres.data.SkeletonFrame.QUOTE)
                    if (snap.value.book != null) add(com.ceres.data.SkeletonFrame.BOOK)
                    if (!extra?.news.isNullOrEmpty()) add(com.ceres.data.SkeletonFrame.NEWS)
                    if (extra?.profile != null) add(com.ceres.data.SkeletonFrame.PROFILE)
                    if (extra?.dividendKnown == true) add(com.ceres.data.SkeletonFrame.DIVIDEND)
                }
                val skPending = LinkedHashSet<String>().apply {
                    add(com.ceres.data.SkeletonFrame.TRENDS)
                    add(com.ceres.data.SkeletonFrame.BARS)
                    add(com.ceres.data.SkeletonFrame.TRADES)
                    if (snap.value.book == null) add(com.ceres.data.SkeletonFrame.BOOK)
                    if (extra?.news.isNullOrEmpty()) add(com.ceres.data.SkeletonFrame.NEWS)
                    if (extra?.profile == null) add(com.ceres.data.SkeletonFrame.PROFILE)
                    if (extra?.dividendKnown != true) add(com.ceres.data.SkeletonFrame.DIVIDEND)
                }
                return@coroutineScope Result.Ok(
                    snap.value.copy(
                        news = extra?.news.orEmpty(),
                        dividendPerShare = extra?.dividendPerShare ?: 0.0,
                        dividendYear = extra?.dividendYear ?: 0,
                        dividendKnown = extra?.dividendKnown ?: false,
                        profile = extra?.profile,
                        high252d = skHl?.first ?: snap.value.high252d,
                        low252d = skHl?.second ?: snap.value.low252d,
                        offHighPct = skHl?.let {
                            com.ceres.data.stat.RangeStats.offHighPct(snap.value.quote?.price ?: 0.0, it.first)
                        } ?: snap.value.offHighPct,
                        skeleton = com.ceres.data.SkeletonFrame(
                            at = snap.at,
                            present = skPresent,
                            pending = skPending,
                        ),
                    )
                )
            }
        }
        val t0 = System.currentTimeMillis()
        // 显式给 io：async 默认继承调用方的 dispatcher，如果调用方是 runBlocking/主线程，
        // 六个 async 会挤在同一个线程上排队 —— 看起来"写了并发"，实际一条条跑（实测 peakInflight=1）。
        val q = async(io) { quotes(listOf(secid)) }
        val t = async(io) { trends(secid) }
        val b = async(io) { bars(secid, 101, 240) }
        val k = async(io) { book(secid) }
        val n = async(io) { news(secid, 10) }
        val tr = async(io) { trades(secid, 60) }
        // 股息/公司简介（东财 F10，CompanySource 自带 24h 内存缓存）：和其它六段**并行**，
        // 不额外加一个 RTT；失败一律降级成"未知"——看盘不该因为查不到公司资料而整页报错。
        val co = async(io) {
            runCatching { com.ceres.data.eastmoney.CompanySource.load(secid) }.getOrNull()
        }

        // 这里组装的 quote 直接来自 `quotes()`，而那条链上赢的腿可能**天生不带估值**——
        // 通胜信（tdx）给的是静态 PE，被 `Units.normalizeQuote` 按口径置 0；同花顺快照只给
        // 价/量/额（`quoteOf()` 里 PE/PB/市值/换手 全写死 0）。两者都会让「关键指标」卡
        // 只剩「股息率」（那一格来自东财 F10，与 quote 无关）。
        // 补位必须放在**这一层**而不是 `EastmoneyRepository.detailUncached()`：后者全仓零调用，
        // 它那段 tushare/同花顺补估值的逻辑从来没被执行过。
        val rawQuote = (q.await() as? Result.Ok)?.value?.firstOrNull()
            ?: return@coroutineScope Result.Err("行情暂不可达：$secid（行情/分时/K 线/盘口均已尝试两条腿）")
        val quote = runCatching { http.fillValuation(secid, rawQuote) }.getOrDefault(rawQuote)
        // 每一段到底是"没有"还是"取失败"——以前全都降级成 emptyList()，UI 只能写「暂无资讯」。
        // 现在把失败原因留进 `problems`，空块也能说自己为什么空。
        val problems = LinkedHashMap<String, String>()
        // 每段实际是哪条腿服务成功的：`run()` 在判赢那一刻把 winner 写进 `lastWin`，
        // 这里读它比"猜"可靠 —— 复合接口的每一段本来就是独立走的 `run()`。
        val legsUsed = LinkedHashMap<String, String>()
        fun part(r: Result<*>, name: String, api: SourceMatrix.Api) {
            val why = (r as? Result.Err)?.message
            if (!why.isNullOrBlank()) problems[name] = why
            else lastWinner(api)?.let { legsUsed[name] = it }
        }
        val tRes = t.await()
        val bRes = b.await()
        val kRes = k.await()
        val nRes = n.await()
        val trRes = tr.await()
        part(tRes, "trends", SourceMatrix.Api.TRENDS)
        part(bRes, "bars", SourceMatrix.Api.BARS)
        part(kRes, "book", SourceMatrix.Api.BOOK)
        part(nRes, "news", SourceMatrix.Api.NEWS)
        part(trRes, "trades", SourceMatrix.Api.TRADES)
        // 逐笔：`Ok` 但 0 笔**不等于**"这只票今天没有成交"——收盘后源的逐笔缓存可能已经清空，
        // 也可能翻页只拿到一页且那一页是空的。以前这里什么都不记，界面就理直气壮地写
        // 「该标的今天没有逐笔成交」（2026-11-25 18:10 出图时抓到的假陈述）。
        // 记一条 problem，让 UI 说"这次没拿到"，把"确实没有"留给数据自己证明。
        val tradeRows = (trRes as? Result.Ok)?.value.orEmpty()
        if (tradeRows.isEmpty() && "trades" !in problems) {
            problems["trades"] = "逐笔源这次返回 0 笔（收盘后可能已清理，或该源此刻不给明细）"
        }
        // 52 周高低（近 252 根日 K 的 high/low，见 `RangeStats`）：与下面 `StockDetail` 同一批 bars，
        // 不额外请求。必须在构造详情**之前**算好（构造处只做赋值）。
        val detailBars = (bRes as? Result.Ok)?.value ?: emptyList()
        val hl = com.ceres.data.stat.RangeStats.highLow(detailBars)
        val trends = (tRes as? Result.Ok)?.value ?: emptyList()
        val company = co.await()
        if (company == null) problems["dividend"] = "公司资料/分红取不到（东财 F10 未响应）"
        val detail = StockDetail(
            quote = quote,
            trends = trends,
            bars = detailBars,
            book = (kRes as? Result.Ok)?.value,
            news = (nRes as? Result.Ok)?.value ?: emptyList(),
            trades = tradeRows,
            dividendPerShare = company?.dividendPerShare ?: 0.0,
            dividendYear = company?.dividendYear ?: 0,
            dividendKnown = company?.dividendKnown ?: false,
            profile = company?.profile,
            // **52 周高低必须在这里算**（2026-12-08 空值普查抓出的第二个"静默为空"）：
            // `GlobalRepository.kt:1719` 有 `RangeStats.highLow(bars)`，而 Hybrid 这条（A 股主路径）
            // 一直没接 —— `StockDetail.high252d/low252d/offHighPct` 恒为 0，界面 `StockScreen.kt:967`

            // 与 PE 那次同型：**能力已有、调用点漏了，且没有任何门发现**（`problems` 里也没提）。
            //
            // 只在 K 线够 [RangeStats.WINDOW_252D] 的 60 根下限时才算；算不出就保持 0，
            // 界面已按"0 = 算不出来"处理（见 `Model.kt:553` 的 KDoc），不拿最近的 10 天冒充 52 周。
            high252d = hl?.first ?: 0.0,
            low252d = hl?.second ?: 0.0,
            offHighPct = if (hl != null) {
                com.ceres.data.stat.RangeStats.offHighPct(quote?.price ?: 0.0, hl.first)
            } else 0.0,
            problems = problems,
        )


        // 落盘放 os-local：审计实测这条路径跑在 DefaultDispatcher 上（均 5–7ms，最慢 59ms），
        // 而 DefaultDispatcher 是组合/图表的算力池，一次写盘就可能顶掉一帧。
        runCatching {
            kotlinx.coroutines.withContext(com.ceres.data.perf.Pools.local) {
                http.localStore?.putDetail(detail)
                // 骨架只存"价格 + 五档"（整页最重的 K线/分时/资讯另有缓存），几百字节
                skeletons.write(sk, com.ceres.data.local.Skeletons.detail, detail, minIntervalMs = 2_000L)
            }
        }
        // 复合接口怎么记账（Lead 2026-11-25 裁定）：**按段记，不按整体猜**。
        // 每一段上面的 `run()` 已经按各自真实腿记过账（含真实 ms），所以这里只记一条"汇总行"：
        //  - 来源标签：所有成功段同一条腿 → 就用它；跨腿 → `mixed`（不冒充任何真实源）；
        //  - `ok`：只有"行情之外的段至少有一段成功"才算成功 —— 只剩行情时说明分时/K线/资讯全挂了，
        //    记成成功会让 DETAIL 这一行永远绿，正是以前那个假象；
        //  - `ms`：真实墙钟（六段并行，所以不是各段之和）。
        val segLegs = legsUsed.values.toSet()
        val detailLeg = when {
            segLegs.size == 1 -> segLegs.first()
            segLegs.isEmpty() -> matrix.lastGood(SourceMatrix.Api.QUOTES) ?: LEG_HTTP
            else -> LEG_MIXED
        }
        val detailMs = System.currentTimeMillis() - t0
        val detailOk = legsUsed.isNotEmpty()
        matrix.note(
            SourceMatrix.Api.DETAIL,
            detailLeg,
            ok = detailOk,
            ms = detailMs,
            empty = detail.trends.isEmpty() && detail.bars.isEmpty(),
            msg = (if (detailOk) "" else "只有行情（分时/K线/盘口/资讯/逐笔全失败）· ") +
                "分时${detail.trends.size}${legsUsed["trends"]?.let { "(" + it + ")" }.orEmpty()}" +
                "/K线${detail.bars.size}${legsUsed["bars"]?.let { "(" + it + ")" }.orEmpty()}" +
                "/盘口${if (detail.book == null) 0 else 1}${legsUsed["book"]?.let { "(" + it + ")" }.orEmpty()}" +
                "/资讯${detail.news.size}${legsUsed["news"]?.let { "(" + it + ")" }.orEmpty()}" +
                " · ${detailMs}ms",
        )
        Result.Ok(detail)
    }

    // ------------------------------------------------------------------ 低频路径（HTTP 优先）

    override suspend fun indices(): Result<List<Quote>> {
        // 首屏指数条：磁盘骨架先画（每行 stale=true + quoteAt），下一轮刷新覆盖
        if (skeletonGate(SK_INDICES)) {
            val snap = skelRead(SK_INDICES, com.ceres.data.local.Skeletons.quotes)
            // r7c-01 同族：跨场次的指数快照也不能顶成"现在的点位"（个股页与指数条必须同一口径）。
            if (snap != null && snap.value.isNotEmpty() && !skelTooOld(SK_INDICES, snap.at, snap.value.size)) {
                skeletonServed(SK_INDICES, snap.value.size)
                PartsSink.Key.current()?.onSkeleton(
                    SourceMatrix.Api.INDICES.name, "", skeletons.readAt(SK_INDICES) ?: 0L,
                )
                return Result.Ok(snap.value)
            }
        }
        val r = run(SourceMatrix.Api.INDICES, listOf(httpLeg { http.indices() }))
        (r as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let { list ->
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching { skeletons.write(SK_INDICES, com.ceres.data.local.Skeletons.quotes, list) }
            }
        }
        return r
    }

    override suspend fun search(keyword: String, scope: SearchScope): Result<List<SearchHit>> = run(
        SourceMatrix.Api.SEARCH,
        listOf(httpLeg { http.search(keyword, scope) }),
        emptyIsFailure = false, // "没搜到"是合法答案，不能当成源故障
    )

    override suspend fun hotSearch(): Result<List<SearchHit>> = run(
        SourceMatrix.Api.HOT,
        listOf(httpLeg { http.hotSearch() }),
    )

    /**
     * A 股的"板块"走真实行业板块（东财 `m:90+t:2`），按 [BoardQuote] 的轻量形状返回，
     * 这样 UI 一份代码能同时渲染 A 股与港美/期货（港美期货是代理，见 [MarketBoards]）。
     */
    override suspend fun marketBoards(): Result<com.ceres.data.MarketBoards> = when (val r = boards(BoardKind.INDUSTRY, 16)) {
        is Result.Ok -> Result.Ok(
            com.ceres.data.MarketBoards(
                rows = r.value.map {
                    com.ceres.data.BoardQuote(
                        label = it.name,
                        code = it.code,
                        pct = it.pct,
                        leaderName = it.leaderName,
                        leaderPct = it.leaderPct,
                        proxy = "index",
                        members = it.upCount + it.downCount,
                    )
                },
                note = "东财行业板块（真实行业指数）",
                known = true,
            )
        )
        is Result.Err -> Result.Err("行业板块暂不可达：${r.message}")
    }

    override suspend fun boards(kind: BoardKind, limit: Int): Result<List<Board>> {
        val sk = skBoards(kind)
        if (skeletonGate(sk)) {
            val snap = skelRead(sk, com.ceres.data.local.Skeletons.boards)

            // 骨架是首屏写下的（默认 limit=12），而这里原样 `take(limit)` —— 于是之后所有
            // `boards(kind, 500)` 都被悄悄截成 12 个，界面看起来"板块就这么几个"，
            // 且「共 N 个」还是按 12 算的。小骨架只允许服务不大于它的请求。
            if (snap != null && snap.value.size >= limit) {
                skeletonServed(sk, snap.value.size)
                PartsSink.Key.current()?.onSkeleton(
                    SourceMatrix.Api.BOARDS.name, "", skeletons.readAt(sk) ?: 0L,
                )
                return Result.Ok(snap.value.take(limit))
            }
        }
        val r = run(SourceMatrix.Api.BOARDS, listOf(httpLeg { http.boards(kind, limit) }))
        // 通达信板块**不进竞速**：它的 code 是自己的体系（`881376`/`880675`），成分股在我们这边
        // 靠东财 BK 码或新浪 `new_/gn_` 码取，混用会让"点板块看成分"直接空。
        // 所以它只做兜底：HTTP 两条腿都挂时才有板块可看，此时成分股由下面的原因说明。
        if (r is Result.Err) {
            val t = run(SourceMatrix.Api.BOARDS, listOf(tdxLeg(timeoutMs = 6_000) { it.boards(kind, limit) }))
            if (t is Result.Ok) return t
        }
        // 写骨架：**只让更长的列表覆盖更短的**（否则一次 `limit=12` 的首屏刷新会把全量骨架打回 12 条，
        // 下次进量化页又只剩 12 个板块——这正是"板块太少"的复发路径）。
        (r as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let { list ->
            bg.launch(com.ceres.data.perf.Pools.local) {
                val old = skelRead(sk, com.ceres.data.local.Skeletons.boards)?.value?.size ?: 0
                if (list.size >= old) {
                    runCatching { skeletons.write(sk, com.ceres.data.local.Skeletons.boards, list) }
                }
            }
        }
        return r
    }

    // ---------------------------------------------------------------- 板块三层

    /**
     * 取**全量**板块（不是首屏那 12 个）。
     *
     * 500 是东财 clist 单次上限（与 `EM_RANK_MAX` 同一个数字），新浪腿会被自己夹到 100 ——
     * 所以这里拿到的是"源肯给的全部"，`boardGroups` 分的是这些板块的组，不是市场里所有板块的组。
     */
    private suspend fun fullBoards(kind: BoardKind): List<Board> = when (val r = boards(kind, 500)) {
        is Result.Ok -> r.value
        is Result.Err -> emptyList()
    }

    override suspend fun boardGroups(kind: BoardKind): Result<List<BoardGroup>> {
        val all = fullBoards(kind)
        if (all.isEmpty()) return Result.Err("板块列表取不到（${kind.name}），无法分组")
        val byGroup = all.groupBy { com.ceres.data.boards.BoardGroups.groupOf(kind, it.name) }
        val out = com.ceres.data.boards.BoardGroups.groupsOf(kind).map { g ->
            val rows = byGroup[g.name].orEmpty()
            val top = rows.maxByOrNull { it.pct }
            BoardGroup(
                name = g.name,
                kind = kind,
                count = rows.size,
                avgPct = if (rows.isEmpty()) 0.0 else rows.sumOf { it.pct } / rows.size,
                topCode = top?.code ?: "",
                topName = top?.name ?: "",
            )
        }
        // 分类表的顺序就是界面顺序（「其他」/「全部」在最后）；count=0 的类由 UI 决定不渲染。
        return Result.Ok(out)
    }

    override suspend fun boardPage(
        kind: BoardKind,
        group: String?,
        offset: Int,
        limit: Int,
    ): Result<List<Board>> {
        val all = fullBoards(kind)
        if (all.isEmpty()) return Result.Err("板块列表取不到（${kind.name}）")
        if (group != null && group !in com.ceres.data.boards.BoardGroups.names(kind)) {
            return Result.Err("没有叫「$group」的板块大类（${kind.name}）")
        }
        val inGroup = if (group == null) all
        else all.filter { com.ceres.data.boards.BoardGroups.groupOf(kind, it.name) == group }
        val from = offset.coerceAtLeast(0)
        val n = if (limit <= 0) 20 else limit
        // 只切窗口、不重排：源已按涨幅降序，翻页时重排会让第二页出现第一页出现过的板块。
        return Result.Ok(inGroup.drop(from).take(n))
    }

    override suspend fun boardSearch(keyword: String, kind: BoardKind?): Result<List<Board>> {
        val kw = keyword.trim()
        // known：调用方给了空关键字，空进空出（不是"取不到"）。
        if (kw.isEmpty()) return Result.Ok(emptyList())
        val kinds = if (kind == null) BoardKind.values().toList() else listOf(kind)
        val all = kinds.associateWith { fullBoards(it) }
        if (all.values.all { it.isEmpty() }) return Result.Err("板块列表取不到，搜索不可用")
        val hits = all.values.flatten().filter { it.name.contains(kw, ignoreCase = true) }
        // 搜索走全量、不按大类过滤：这样「其他」类里的板块也能被搜到。
        return Result.Ok(hits.sortedByDescending { it.pct })
    }

    override suspend fun rank(kind: RankKind, limit: Int): Result<List<Quote>> {
        val sk = skRank(kind)
        suspend fun cachedRank(): Result<List<Quote>>? {
            if (!skeletonGate(sk)) return null
            val snap = skelRead(sk, com.ceres.data.local.Skeletons.quotes)
            // 骨架只能"凑够这次请求"才算数：旧骨架可能只有 5 条（早先 TDX 对成交额榜只回 5 条，
            // 那份残缺结果被落盘了）。拿 5 条当"成交额榜前 10"就是在缩小世界，所以条数不够就走网络。
            if (snap != null && snap.value.size >= limit.coerceAtMost(20).coerceAtLeast(1)) {
                skeletonServed(sk, snap.value.size)
                PartsSink.Key.current()?.onSkeleton(
                    SourceMatrix.Api.RANK.name, "", skeletons.readAt(sk) ?: 0L,
                )
                return Result.Ok(snap.value.take(limit))
            }
            return null
        }
        val skeletonFirst = preferQuoteSkeleton()
        if (skeletonFirst) cachedRank()?.let { return it }
        // 通达信 `0x054B` 是服务端排序榜（单页 80 只、热 204ms），实测涨幅榜前 10 与 HTTP 榜
        // 10/10 一致 → 让它当首腿；资金榜它没有排序键（返回 Err），那种情况干脆不发这条腿，
        // 免得白烧一次连接又让竞速闸门多一次"脏数据"。
        val legs = buildList {
            if (kind != RankKind.NET_INFLOW) add(tdxLeg { it.rank(kind, limit) })
            add(httpLeg { http.rank(kind, limit) })
        }
        val r = run(SourceMatrix.Api.RANK, legs)
        if (!skeletonFirst && (r as? Result.Ok)?.value.isNullOrEmpty()) cachedRank()?.let { return it }
        // 竞速只看"谁先回、数据干净"，不看"回了几条"。实测 TDX 对 `SORT_AMOUNT` 只回 5 条

        // 补一手：赢家的条数不到请求数一半时，再问一次别的腿，取更长的那个（同样保留赢家优先）。
        val won = (r as? Result.Ok)?.value
        val want = limit.coerceAtMost(20).coerceAtLeast(1)
        if (won != null && won.size < want) {
            val altRows = (http.rank(kind, limit) as? Result.Ok)?.value.orEmpty()
            if (altRows.size > won.size) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.REQ,
                    "rank",
                    "rank($kind) 赢家只有 ${won.size} 条，改用另一腿 ${altRows.size} 条",
                    0,
                )
                bg.launch(com.ceres.data.perf.Pools.local) {
                    runCatching { skeletons.write(sk, com.ceres.data.local.Skeletons.quotes, altRows) }
                }
                return Result.Ok(altRows)
            }
        }
        (r as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let { list ->
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching { skeletons.write(sk, com.ceres.data.local.Skeletons.quotes, list) }
            }
        }
        return r
    }

    /**
     * 外盘期货：直接打新浪 `hf_*`（`GlobalFuturesSource` 之前完全没有调用方，等于写了没用上）。
     * 走 `os-net` 池；结果按 5 秒缓存，期货页刷新频率本来就低，没必要每次都发。
     * 空入参 = 全部 live 合约（`LIVE_CONTRACTS`，22 个）。
     */
    override suspend fun globalFutures(symbols: List<String>): Result<List<com.ceres.data.markets.FuturesQuote>> {
        val list = symbols.ifEmpty {
            com.ceres.data.markets.GlobalFuturesSource.LIVE_CONTRACTS.map { it.symbol }
        }
        return withContext(com.ceres.data.perf.Pools.net) {
            val t0 = System.nanoTime()
            val out = com.ceres.data.markets.GlobalFuturesSource.quotes(list)
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    "globalFutures",
                    "请求 ${list.size} 个合约，拿到 ${out.size}",
                    (System.nanoTime() - t0) / 1_000_000,
                    ok = out.isNotEmpty(),
                )
            }
            if (out.isEmpty()) {
                com.ceres.data.Result.Err("外盘期货源（新浪 hf_*）没有返回数据")
            } else {
                com.ceres.data.Result.Ok(out)
            }
        }
    }

    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> = run(
        SourceMatrix.Api.CONSTITUENTS,
        listOf(httpLeg { http.constituents(boardCode, limit) }),
    )

    override suspend fun constituentsEx(boardCode: String, limit: Int): Result<com.ceres.data.Constituents> =
        run(
            SourceMatrix.Api.CONSTITUENTS,
            listOf(httpLeg { http.constituentsEx(boardCode, limit) }),
            isEmpty = { it.rows.isEmpty() },
        )

    /**
     * 全量成分股（翻页）。**必须显式覆盖**，理由同 [constituentsEx]：
     * `MarketRepository` 的默认实现回 `Err("未接入")`，不覆盖不会编译报错，
     * 只会让同业中位数永远退回有偏样本（这个 P0 的原始形态）。
     */
    override suspend fun constituentsFull(
        boardCode: String,
        sortBy: com.ceres.data.ConstituentSort,
    ): Result<com.ceres.data.Constituents> = run(
        SourceMatrix.Api.CONSTITUENTS,
        listOf(httpLeg { http.constituentsFull(boardCode, sortBy) }),
        isEmpty = { it.rows.isEmpty() },
    )


    override suspend fun boardsOf(secid: String): Result<List<Board>> = run(
        SourceMatrix.Api.BOARDS,
        listOf(httpLeg { http.boardsOf(secid) }),
        // 空列表**不是失败**：指数确实没有板块归属（东财 rc=102），
        // 把它当失败会让 UI 显示"取不到/可重试"，而真相是"指数没有"。
        emptyIsFailure = false,
    )

    /**
     * 基金拟合（持仓重合 > 净值相关 > 名称主题）。
     *
     * 为什么在这里组装而不是放 `fund` 包：拟合要的两样东西（板块成分股、日 K）都是本类的腿，
     * 让 `FundMatcher` 去 new 一个 `HybridRepository` 会形成环、也会绕过调度与缓存。
     * `FundMatcher` 的三个 IO 都是注入的函数，所以 fund 包仍然不认识 `MarketRepository`。
     */
    private val fundRepo by lazy { com.ceres.data.fund.FundRepository(skeletonDir) }

    private val fundMatcher by lazy {
        com.ceres.data.fund.FundMatcher(
            funds = fundRepo,
            constituentsOf = { boardCode ->
                when (val r = constituents(boardCode, 200)) {
                    is Result.Ok -> r.value.map { it.code to it.name }
                    is Result.Err -> emptyList()
                }
            },
            barsOf = { secid, n ->
                when (val r = bars(secid, 101, n)) {
                    is Result.Ok -> r.value
                    is Result.Err -> emptyList()
                }
            },
        )
    }

    override suspend fun fundMatch(
        target: com.ceres.data.fund.FundTarget,
        limit: Int,
    ): Result<List<com.ceres.data.fund.FundMatch>> = try {
        fundMatcher.match(target, limit = limit)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        com.ceres.data.diag.RuntimeLog.warn("fund", "fit ${target.label} 失败：${t.message ?: t}")
        Result.Err("基金拟合失败（${t.message ?: t.javaClass.simpleName}）")
    }

    /**
     * 个股公告风险档：转发给 [EastmoneyRepository]（巨潮源与 `RepoCache` 都在那边）。
     *
     * 为什么不在本类里自己拼：本类没有 `RepoCache` 字段（缓存是 `http` 的私有成员），
     * 在数据层另开一份缓存实例会出现"同一只票两个缓存、TTL 各自算"的老问题。
     * 港美/期货由 `GlobalRepository` 覆盖成明确的"未接入"，不在这里判市场——
     * 判在 `MarketRouter` 层已经分流过了。
     */
    override suspend fun announceRisk(secid: String, days: Int): Result<com.ceres.data.risk.AnnounceRisk> =
        http.announceRisk(secid, days)

    override suspend fun news(secid: String?, limit: Int): Result<List<NewsItem>> = run(
        SourceMatrix.Api.NEWS,

        // 全市场快讯两条腿：东财 newsapi → 财联社 telegraph。
        if (secid == null) {
            listOf(httpLeg { http.news(null, limit) }, clsLeg(limit))
        } else {
            listOf(httpLeg { http.news(secid, limit) })
        },
    )


    override suspend fun newsPage(page: Int, limit: Int, secid: String?): Result<List<NewsItem>> =
        if (page <= 1) news(secid, limit) else http.newsPage(page, limit, secid)

    // ------------------------------------------------------------------ 多源快讯（AI 消息面分析）

    private val flashLock = Mutex()
    private var flashAt = 0L
    private var flashLimit = 0
    private var flashMemo: List<NewsItem> = emptyList()

    /**
     * 多源快讯合并（[MarketRepository.flashNews]）：每条腿**各自**走 `run(SourceMatrix.Api.NEWS, 单腿)`
     * —— 调度闸、`matrix.note` 台账、T2 冷却、`SourceGate` 停用全部沿用，不是裸 get；
     * 多条腿并发取，**单腿失败只丢那一腿的结果**（返回空不返回 Err：Err 是"一条都没取到"）。
     *
     * 3 分钟 memo（[FLASH_TTL_MS]）：发现页 90 分钟一份简报，后台静默更新与"重新生成"可能在同一分钟内连撞两次；
     * 快讯腿是 7×24 的公共接口，没必要为两次点击各打一次源。memo 只缓存**合并后的结果**，
     * 不按腿缓存（腿各自的调度台账/冷却已在 [run] 里）。
     */
    override suspend fun flashNews(limit: Int): Result<List<NewsItem>> {
        val n = limit.coerceIn(1, 60)
        val now = System.currentTimeMillis()
        flashLock.withLock {
            if (flashLimit == n && flashMemo.isNotEmpty() && now - flashAt in 0..FLASH_TTL_MS) {
                return Result.Ok(flashMemo)
            }
        }
        val collected = coroutineScope {
            listOf(
                async { run(SourceMatrix.Api.NEWS, listOf(wscnLeg(n))) },
                async { run(SourceMatrix.Api.NEWS, listOf(jin10Leg(n))) },
            ).map { it.await() }
        }
        val ok = collected.filterIsInstance<Result.Ok<List<NewsItem>>>().flatMap { it.value }
        val merged = dedupeFlash(ok, n)
        if (merged.isEmpty()) {
            // 全腿失败：把第一条腿的原因带回去（比"空列表"更有用；调用方只在 missing 里记一笔）
            // B-10：两条腿都失败时以前只带第一条的原因（另一条的原因被遮蔽，排障只能猜）。
            val why = collected.filterIsInstance<Result.Err>().mapNotNull { it.message }
                .takeIf { it.isNotEmpty() }?.joinToString("；")
            return Result.Err(why?.take(80) ?: "快讯：两条腿都没有返回条目")
        }
        flashLock.withLock {
            flashAt = now
            flashLimit = n
            flashMemo = merged
        }
        return Result.Ok(merged)
    }

    /**
     * 去重与归一：url（去掉 query 与末尾斜杠）优先，其次标题（去空白/全角空格/书名号后前 40 字）。
     *
     * 为什么不按 id 去重：四条腿的 id 空间互不相干（`wscn:123` 与东财 `code=abc`），
     * 同一条新闻换个源就有两个 id，"看起来更全"实际是重复。
     */
    private val SPACE_RE = Regex("\\s+")

    internal fun dedupeFlash(items: List<NewsItem>, limit: Int): List<NewsItem> {
        val out = ArrayList<NewsItem>(minOf(items.size, limit))
        val urls = HashSet<String>()
        val titles = HashSet<String>()
        for (it in items) {
            val u = it.url.substringBefore('?').substringBefore('#').trimEnd('/').lowercase()
            val t = it.title.replace(SPACE_RE, "").replace('　', ' ').trim().trim('【', '】', '「', '」').take(40)
            val dupUrl = u.isNotEmpty() && !urls.add(u)
            val dupTitle = t.length >= 8 && !titles.add(t)
            if (dupUrl || dupTitle) continue
            out.add(it)
            if (out.size >= limit) break
        }
        return out
    }

    override suspend fun breadth(): Result<Breadth> {
        if (skeletonGate(SK_BREADTH)) {
            val snap = skelRead(SK_BREADTH, com.ceres.data.local.Skeletons.breadth)
            // 骨架也要过同一道下限闸：早先被"clist 只回 100 行"的坏结果写进骨架，
            // 之后每次冷启都先拿到「100 涨 0 跌」，网络再对也没人看得到。
            if (snap != null && snap.value.up + snap.value.down + snap.value.flat >= 1000) {
                skeletonServed(SK_BREADTH, 1)
                PartsSink.Key.current()?.onSkeleton(
                    SourceMatrix.Api.BREADTH.name, "", skeletons.readAt(SK_BREADTH) ?: 0L,
                )
                return Result.Ok(snap.value)
            }
        }
        // 涨跌家数**分档降级，不竞速**（与 miniSeries 同理）：这两条腿给的不是"同一个答案的两种速度"，
        // 而是"精确家数"与"只有涨跌平"两种质量。竞速会让 HTTP 那条（push2ex 涨停池已 `data:null`、
        // 涨跌停只能给 -1）因为快一点而赢，界面就永远看不到 159/17 这种真数字。
        //
        // 通达信全市场快照（5584 只、4 连接并行 869ms、5s 自缓存）现在是**精确家数唯一的活来源**。
        // B-06（2026-12-23）：这条 TDX 直连以前只判 `fast != null` —— 设置页停用 tdx / matrix 禁用 /
        // 熔断开口时照样打全市场扫描（5000+ 只、4 连接、~900ms），而且成功失败都不记账
        // （腿表与散点图看不到 tdx 在 BREADTH 上的请求）。改成与 `tdxLeg` 同口径的三道闸，并补记账。
        val tdxAllowed = fast != null && tdxUp() && !matrix.isDisabled(LEG_TDX) &&
            !runCatching { com.ceres.data.gate.SourceGate.isDisabled(LEG_TDX) }.getOrDefault(false)
        val tdxT0 = System.nanoTime()
        val tdxB = if (tdxAllowed) {
            kotlinx.coroutines.withTimeoutOrNull(BREADTH_BUDGET_MS) {
                runCatching { fast.breadth() }.getOrNull()
            }
        } else null
        if (tdxAllowed) {
            val tdxMs = (System.nanoTime() - tdxT0) / 1_000_000
            val bTdx = (tdxB as? Result.Ok)?.value as? Breadth
            val ok = bTdx != null && bTdx.up + bTdx.down + bTdx.flat >= 1000
            com.ceres.data.gate.SourceScheduler.noteDatasetStats(
                LEG_TDX, SourceMatrix.Api.BREADTH.name, ok, tdxMs,
            )
            matrix.note(
                SourceMatrix.Api.BREADTH, LEG_TDX, ok = ok, ms = tdxMs,
                msg = if (ok) "" else "结果无效或超时",
            )
            if (tdxB != null) noteFast(ok, if (ok) null else "breadth 结果无效")
        }
        val tdxOk = tdxB as? Result.Ok
        // 判据是"家数够不够全市场"，**不是**"涨跌停知不知道"。原来要求 `limitUpKnown` 才认 TDX，
        // 而涨跌停是后台扫描补的、非交易时段永远补不齐 → 精确家数（5382/181/13）被丢掉，
        // 换成一条被服务端截断成 100 行的 HTTP 腿，界面写成「100 涨 0 跌 100 涨停」。
        // 涨跌停未知就让它是未知（`limitUp=-1` → 界面画「—」），别把家数一起丢了。
        val precise = tdxOk?.value?.takeIf { it.up + it.down + it.flat >= 1000 }
        val r = if (precise != null) {
            // **这条路径也必须记账**（2026-12-03 PageBundleProbe 抓到的真红）：
            // 精确家数走的是"TDX 直连"而不是 `run()` 的腿竞争，于是 `noteProvenance` 从未被调用，
            // 页面级整包里 BREADTH 段 `leg='' tier=null`——看起来是"这段没有来源"，
            // 而它其实是 TDX 赢了。`run()` 的 KDoc 说"腿执行业务的唯一收口"，
            // 但这条分档降级是刻意的例外（不是竞速），所以收口要在这里手动补一次。
            noteProvenance(SourceMatrix.Api.BREADTH, "tdx")
            Result.Ok(precise)
        } else {
            run(
                SourceMatrix.Api.BREADTH,
                listOf(httpLeg { http.breadth() }),
                isEmpty = { it.total == 0 && it.totalAmount == 0.0 },
                // 同样的下限闸：`>= 1000` 才像"全市场"。截断页、单页 100 行都在这里被挡掉。
                validate = { if (it.up + it.down + it.flat >= 1000) null else "家数不完整（${it.up + it.down + it.flat} 家）" },
            )
        }
        (r as? Result.Ok)?.value?.takeIf { it.up + it.down + it.flat >= 1000 }?.let { b ->
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching { skeletons.write(SK_BREADTH, com.ceres.data.local.Skeletons.breadth, b) }
            }
        }
        return r
    }


    override suspend fun miniSeries(secid: String): Result<MiniSeries> {
        if (!isCnLeg(secid)) {
            // 港美期货由 GlobalRepository 自己实现；这里只兜住 A 股
            return Result.Err(foreignSecid(secid))
        }
        // 迷你走势的 `at` 是「这份数据属于哪个场次日」：盘中前（<09:30）是上一交易日，
        // 不能拿 dataSourceDay（09:00 换日）——那会让盘前 09:20 把昨日的线标成今天。
        val today = runCatching {
            com.ceres.data.clock.MarketClock.sessionTradingDay(com.ceres.data.clock.MarketClock.ClockMarket.CN)
        }.getOrDefault("").replace("-", "")
        // ① 分时（今天的曲线，最新鲜）
        (trends(secid, 1) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let {
            return Result.Ok(MiniSeries(it, stale = false, at = today, source = "trends"))
        }
        // ①b 与分时页同一条路再取一次（`trendsLive` 绕过缓存/失败冷却直问源）；

        (trendsLive(secid, 1) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let {
            return Result.Ok(MiniSeries(it, stale = false, at = today, source = "trends"))
        }
        if (runCatching {
                com.ceres.data.clock.MarketClock.isTradingWindow(
                    com.ceres.data.clock.MarketClock.now(com.ceres.data.clock.MarketClock.ClockMarket.CN)
                )
            }.getOrDefault(false)
        ) {
            return Result.Err("盘中分时取不到：$secid（不拿 K 线冒充今日走势）")
        }
        // ② 60 分钟 K（当日/近几日，形状接近分时）
        (bars(secid, 60, 60) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let { bs ->
            return Result.Ok(barsToSeries(bs, "bars60", today))
        }
        // ③ 日 K（最后一道"一定画得出来"）
        (bars(secid, 101, 60) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let { bs ->
            return Result.Ok(barsToSeries(bs, "barsDay", today))
        }
        // ④ 指数专用：某些指数（境外/冷门）只有日 K 腿给得出
        (indices() as? Result.Ok)?.value?.firstOrNull { it.secid == secid }?.let { q ->
            val line = (bars(secid, 101, 20) as? Result.Ok)?.value.orEmpty()
            if (line.isNotEmpty()) return Result.Ok(barsToSeries(line, "indexDay", today))
            return Result.Ok(
                MiniSeries(
                    listOf(TrendPoint("", q.price, q.price, q.volume)),
                    stale = true,
                    at = today,
                    source = "indexQuote",
                )
            )
        }
        return Result.Err("没有可画的走势：$secid（分时/60分钟/日K/指数都拿不到）")
    }

    /** K 线 → 折线：收盘价成线，时间标签用日期（日K）或"MM-dd HH:mm"（60分钟）。 */
    private fun barsToSeries(bars: List<Bar>, source: String, today: String): MiniSeries {
        val points = bars.map { b ->
            TrendPoint(
                time = if (b.date.length >= 10) b.date.takeLast(5) else b.date,
                price = b.close,
                avg = b.close,
                volume = b.volume,
            )
        }
        val lastDay = bars.last().date.take(10)
        val stale = today.isNotEmpty() && lastDay != today
        return MiniSeries(points, stale = stale, at = lastDay, source = source)
    }

    /**
     * 条件选股：**TDX 优先**。
     *
     * 为什么不是"两条腿竞速"：HTTP 腿根本做不到"全市场满足条件的票"——它只能按一个字段
     * 取固定 N 行再本地过滤（新浪单页 100 行、东财 clist 在多数 IP 上被 WAF 拦），
     * 取样位置不对就是 0 命中。实测同一组预设（2026-11-23 收盘数据）：
     * TDX 全市场「市值下沉」324 只 / 「涨停回踩」198 只，HTTP 采样只有 5 只 / 63 只。
     * 竞速会让"更快的假答案"赢，所以这里必须按**能力**选腿，不是按延迟选腿。
     *
     * HTTP 只在 TDX 不可用时兜底，并且它自己会在 notes 里写明"取样"。
     */
    override suspend fun screen(filter: ScreenFilter): Result<List<Quote>> =
        when (val r = screenEx(filter)) {
            is Result.Ok -> Result.Ok(r.value.quotes)
            is Result.Err -> r
        }



    private data class ScreenMemo(val at: Long, val result: Result<ScreenResult>)

    private val screenMemo = java.util.concurrent.ConcurrentHashMap<String, ScreenMemo>()


    private val screenMemoHits = java.util.concurrent.atomic.AtomicLong()
    private val screenMemoMisses = java.util.concurrent.atomic.AtomicLong()

    /** 通达信筛选腿的**连续失败计数**与最后一次失败时刻（腿级冷却用，跨 filter 共享）。 */
    @Volatile private var screenTdxFailStreak = 0
    @Volatile private var screenTdxFailAt = 0L

    /** 条件选股记忆的自述行：命中率 + 条目数 + 当前 TTL。 */
    fun screenMemoState(): String {
        val h = screenMemoHits.get(); val m = screenMemoMisses.get()
        val rate = if (h + m == 0L) 0.0 else h * 100.0 / (h + m)
        return "条件选股记忆：命中 $h · 未命中 $m（命中率 %.1f%%）· 条目 %d · TTL %ds"
            .format(rate, screenMemo.size, screenMemoTtl() / 1000)
    }

    private fun screenMemoTtl(): Long {
        val trading = runCatching {
            com.ceres.data.clock.MarketClock.isTradingWindow(com.ceres.data.clock.MarketClock.now())
        }.getOrDefault(true)
        return if (trading) 60_000L else 600_000L
    }

    override suspend fun screenEx(filter: ScreenFilter): Result<ScreenResult> {
        val local = com.ceres.data.screen.LocalScreen
        val memoKey = filter.toString() + "|" + local.statusKey()
        val now = System.currentTimeMillis()
        screenMemo[memoKey]?.let {
            if (now - it.at <= screenMemoTtl()) {
                screenMemoHits.incrementAndGet()
                return it.result
            }
        }
        screenMemoMisses.incrementAndGet()


        // + 本地判据（`LocalScreen`）。同一份全市场行在 5 分钟窗口（盘中）/同一场收盘（非交易时段）
        // 内对**所有条件**复用（过期判定唯一实现：`SnapshotBank.isFresh`）。
        //

        //  · TDX 服务端筛选（沿轴翻 4~28 页、带财务条件时走取样；且没有财务会 0 命中）；
        //  · HTTP 东财 `http.screenEx`（只按成交额采样 1200 只，界面印「取样（非全市场）」）；
        //  · TDX 连续失败 2 次后 5 分钟直连 HTTP 的旁路。
        // 拿不到全市场就返回 Err（页面渲染失败态），**不拿任何样本冒充结论**。
        // 仍然走 `run(SourceMatrix.Api.SCREEN, …)`：只是为了让调度引擎记到这条腿的尝试/胜负
        // （`SchedulerCoverageProbe` 白名单「CN/SCREEN 经闸门但不进合并」的形态也依赖它）。
        val r = run(
            SourceMatrix.Api.SCREEN,


            listOf(tdxLeg(timeoutMs = SCREEN_TDX_TIMEOUT_MS, ignoreCircuit = true) { t -> t.quantSnapshot() }),
            emptyIsFailure = false,
        )
        val snap = when (r) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err("全市场快照暂不可用：" + r.message)
        }
        // 本地判据只有一份（`LocalScreen`）；命中集**不截断**：`applyRich` 要在全部旧轴命中行上
        // 判富条件（截断会让"命中数"只是一个下界）。
        // 复牌不追溯：旧场次内停牌留下的昨收，不能拿来充当复牌后的现价；
        // 反向也要拦住今天已停牌但旧盘有有效报价的票。
        val day = local.liveDay()
        val candidates = local.filter(snap.rows, filter, snap.sessionKey.ifBlank { day })
        val hits = if (snap.sessionKey == day) candidates else candidates.filter { q ->
            val today = com.ceres.data.status.SecurityStatusStore.lookup(q.secid, day)
            local.accepts(q, filter.suspended, day) &&
                !(today?.kind == com.ceres.data.status.SecurityKind.RESUMED && snap.sessionKey < today.fromDay)
        }
        val out = ScreenResult(
            quotes = hits,
            // 给人看的数据层交代（全市场 N 只 · HH:mm 落盘/内存/刚拉取 · 场次）
            //
            // R12 Phase 2：旧盘（origin=stale）必须**单独一套措辞**，可机读分支：
            //   「旧盘快照 · 场次 2026-12-18 · 15:03 落盘（后台刷新中）」
            // 不能沿用 fresh 的「NN 只 · HH:mm 落盘快照（场次 …）」——那句话会被读成"这就是现在的数"。
            note = if (snap.origin == "stale" || snap.sessionKey != day) staleNoteOf(snap) else snap.line(),
            scanned = snap.rows.size,
            scannedFull = true,
            // r8p-04：行数（5587）已经由 `note = snap.line()` 说过一次，抬头又印「已扫 N 只」——
            // 同一句话三遍。这里只留"判据是谁 + 粗筛命中多少"，把市场宽度让给 `note`/抬头。
            scanNote = "本地判据（LocalScreen）粗筛：命中 ${hits.size} 只",
        )
        val res = Result.Ok(out)

        if (snap.origin != "stale" && snap.sessionKey == day) screenMemo[memoKey] = ScreenMemo(now, res)
        return res
    }


    override suspend fun flowSnapshot(secid: String): Result<FlowSnapshot> {
        // 港美/期货不归这条腿：直接说清该找谁（与 quotes/book 同一套文案）
        if (!isCnLeg(secid)) return Result.Err(foreignSecid(secid))
        val r = run(
            SourceMatrix.Api.CAPITAL,
            listOf(tdxLeg(timeoutMs = FLOW_TIMEOUT_MS) { t -> t.flowSnapshot(secid) }),
            // 逐笔为空 = 今天没成交（停牌/新股未开盘），是 Err 不是 Ok(全 0)：
            // 全 0 会被短线档读成"没有主力动作"，而真相是"没有数据"。
            isEmpty = { false },
        )
        return when (r) {
            is Result.Ok -> r
            is Result.Err -> Result.Err("通达信逐笔不可用：${r.message}")
        }
    }

    /**
     * 财报只有 HTTP 源（通达信不提供财务数据），所以**不参与**竞速，
     * 也不能像 [capital] 那样降级到 TDX —— 宁可返回 Err 让 UI 显示"未提供"，不能编。
     */
    /**
     * 分红记录（A 股）。只有东财一条腿（`datacenter-web` 的 `RPT_SHAREBONUS_DET`），
     * 所以直接转发，不走 `run()` 腿矩阵——它没有第二条腿可竞速，套一层矩阵只会多一次注入点。
     */
    override suspend fun dividends(secid: String): Result<List<com.ceres.data.DividendRecord>> =
        http.dividends(secid)

    /** 分红记录（带空缺原因）：指数 / 无已实施记录 / 取不到 三态由东财层说清。 */
    override suspend fun dividendsEx(secid: String, limit: Int): Result<com.ceres.data.DividendList> =
        http.dividendsEx(secid, limit)

    override suspend fun financials(secid: String): Result<FinancialReport> = run(
        SourceMatrix.Api.FINANCIALS,
        listOf(httpLeg { http.financials(secid) }),
        isEmpty = { it.isEmpty },
    )

    /**
     * 批量财报摘要：只有东财一条腿（`datacenter` 按报告期整表翻页），没有第二条腿可竞速，
     * 但**仍然走 `run()`** —— 要让 SourceGate 的冷却/记录看得见它（否则它撞限流时谁都查不到）。
     */
    override suspend fun fundamentals(secids: List<String>): Result<Map<String, com.ceres.data.FundamentalBrief>> = run(
        SourceMatrix.Api.FINANCIALS,
        listOf(httpLeg { http.fundamentals(secids) }),
        isEmpty = { it.isEmpty() },
    )

    /** 资金流优先东财（交易所口径），拿不到再用 TDX 的逐笔分档近似，并把口径写进 [Capital.source]。 */

    override suspend fun capital(secid: String): Result<Capital> {
        // ① 东财（含它内部的新浪 r0..r3 兜底，origin 会自己标成 sina）
        // 东财腿偶发被 WAF 掐（同一分钟里第一次 RST、第二次就通），而"资金分档"是页面主证据，
        // 不该因为一次抖动就退到逐笔近似（两口径可能连符号都不一样）。所以这里显式重试一次。
        var em = run(
            SourceMatrix.Api.CAPITAL,
            listOf(httpLeg { http.capital(secid) }),
            isEmpty = { isBlankCapital(it) },
        )
        if (em is Result.Err) {
            em = run(
                SourceMatrix.Api.CAPITAL,
                listOf(httpLeg { http.capital(secid) }),
                isEmpty = { isBlankCapital(it) },
            )
        }
        if (em is Result.Ok) return em

        // ② 通达信逐笔近似
        val tdx = run(
            SourceMatrix.Api.CAPITAL,
            listOf(
                tdxLeg { t ->
                    when (val r = t.capital(secid)) {
                        is Result.Ok -> Result.Ok(
                            r.value.copy(source = "通达信逐笔近似", origin = "tdx"),
                        )
                        is Result.Err -> Result.Err(r.message)
                    }
                },
            ),
            isEmpty = { isBlankCapital(it) },
        )
        if (tdx is Result.Ok) return tdx

        val emWhy = (em as Result.Err).message
        val tdxWhy = (tdx as Result.Err).message
        return Result.Err("资金分档暂不可达（东财：$emWhy；通达信：$tdxWhy）")
    }

    /** 五档全 0 = 这条腿其实没给数（不是"今天没有主力动作"）。 */
    private fun isBlankCapital(c: Capital): Boolean =
        c.superNet == 0.0 && c.largeNet == 0.0 && c.mediumNet == 0.0 && c.smallNet == 0.0 &&
            c.mainNet == 0.0

    // ------------------------------------------------------------------ 同花顺「特色数据」三件
    //
    // 2026-11-29：这三个方法原先只有 `HithinkFund` 里的取值实现（`limitUpLadder` / `anomalyStock` /
    // `dragonTiger`），**契约侧是默认 `Result.Err("当前数据实现未接入…")`、全仓零调用方** —— 也就是
    // "写好了但没接线"。用真 Key 实测三者都能出数（连板天梯 30 天窗口 / 龙虎榜 77 条 / 异动空表），
    // 这里补上 override，让界面真的拿得到。
    //
    // 只走同花顺：这三样没有第二条腿（TDX 没有龙虎榜，东财 push2ex 的涨停池已回 `data:null`）。
    // 所以**没 Key 时直接 Err 并说清"要 Key"**，不进 `run()` 的腿竞争——那会把"没配 Key"
    // 伪装成"所有源都失败"。


    /** 连板天梯（A 股）。`date` 留空 = 源给最近 30 个交易日的窗口。 */
    override suspend fun limitUpLadder(
        date: String,
    ): Result<com.ceres.data.hithink.LimitUpLadder> {
        // 注意 `date` 是 `yyyy-MM-dd` 日期串，不是 secid —— 别拿它去判市场（这里只服务 A 股）。
        return keyLeg("RANK", "连板天梯") { k ->
            com.ceres.data.hithink.HithinkFund.limitUpLadder(HithinkClient, k)
        }
    }

    /**
     * 个股异动原因（批量）。非沪深北标的在取值层就被滤掉并在 `notCn` 里报数。
     *
     * 全不是 A 股时取值层返回带人话的 `Err`（"接口只认沪深北"），**不是** `Ok(empty)` ——
     * 空列表要留给"接口通了但今天确实没有异动"。
     */
    override suspend fun anomalies(
        secids: List<String>,
    ): Result<com.ceres.data.hithink.AnomalyList> {
        return keyLeg("RANK", "个股异动原因") { k ->
            com.ceres.data.hithink.HithinkFund.anomalyStock(HithinkClient, k, secids)
        }
    }

    /**
     * 龙虎榜（按交易日）。`date` 留空 = 由源决定最近可用交易日。
     *
     * **显式传非交易日源会报 `1002` 且不自动回退**（实测），所以界面要么留空、要么传
     * `MarketClock` 给的交易日。
     */
    override suspend fun dragonTiger(
        date: String,
    ): Result<com.ceres.data.hithink.DragonTigerList> {
        return keyLeg("RANK", "龙虎榜") { k ->
            com.ceres.data.hithink.HithinkFund.dragonTiger(HithinkClient, k, date)
        }
    }

    /**
     * Key 腿的统一包装（G-09）：补上数据集上下文 + 无 Key 时的显式状态。
     *
     * - 有 Key：在 `inDataset("RANK", …)` 里调请求，使 `HithinkLegStats.report`（Client 里已有）
     *   能写进 `(hithink, RANK)` 数据集桶与 wins（腿表才看得到这条腿）；
     * - 无 Key：**不发请求**，记一笔 `SourceScheduler.noteKeyMissing`，返回含「需要同花顺 Key」的 `Err`
     *   （腿表同时按 `KeyStore.usableReason` 显示「缺 Key」行，不再是"未使用/不支持"的含糊状态）。
     */
    private suspend fun <T> keyLeg(
        dataset: String,
        feature: String,
        keyId: String = "hithink",
        block: suspend (String) -> Result<T>,
    ): Result<T> {
        val k = HithinkClient.key()
        if (k.isNullOrBlank()) {
            val reason = runCatching { com.ceres.data.keys.KeyStore.usableReason(keyId) }.getOrNull()
                ?: "未配置 API Key（设置 → 数据源 → 同花顺官方 API）"
            com.ceres.data.gate.SourceScheduler.noteKeyMissing(keyId, dataset, feature)
            return Result.Err("${feature}需要同花顺 Key（$reason）")
        }
        return com.ceres.data.gate.SourceScheduler.inDataset(
            dataset,
            "同花顺官方 API",
            market = com.ceres.data.MarketMode.CN.tag,
        ) {
            block(k)
        }
    }

    // ------------------------------------------------------------------ 运维口

    /**
     * 各数据源延迟（设置页面板）。命中 [LatencyProbe] 的 30 秒缓存时 <1ms 返回。
     * 契约层 `MarketRepository.probeLatency()` 有默认空实现，这里覆盖成真实探测；
     * 需要强制刷新时用下面的 [probeLatency] 重载（不在接口上，避免带默认参数的接口方法给实现方添麻烦）。
     */
    override suspend fun probeLatency(): Map<String, LatencySample> = LatencyProbe.probe(force = false)

    /**
     * 在全市场派生矩阵上过谓词（量化粗筛）。详见契约层 [MarketRepository.derivedScan]。
     *
     * A 股有本地库（`tdxLocalDb`）才有这张矩阵；库没就绪、或矩阵这一版还没算过，
     * 一律 `Err` + 人话 —— **不返空 `Ok`**（空 Ok 会被读成"全市场都不满足"）。
     */
    override suspend fun derivedScan(
        predicate: (secid: String, row: com.ceres.data.localdb.DerivedMatrix.Row) -> Boolean,
    ): Result<com.ceres.data.localdb.DerivedMatrix.ScanResult> {
        val db = tdxLocalDb ?: return Result.Err("派生矩阵还没建（本地库未就绪）")
        val r = com.ceres.data.localdb.DerivedMatrix.scan(db, predicate)

        // 不是外部条件不满足。先在后台起一次 buildMatrix（它内部 ensureLoaded 会复用内存副本，
        // 重复触发只是空转一次文件 stat），同时如实返回"还没好，稍后再试"。
        // 2026-12-02：`buildMatrix` 原先没有任何生产调用点，派生轴恒不可用。
        if (r is Result.Err && com.ceres.data.localdb.DerivedMatrix.problem(db) != null) {
            kickMatrixBuild(db)
        }
        return r
    }

    override suspend fun derivedStatus(): Result<com.ceres.data.localdb.DerivedMatrix.Ready> {
        val db = tdxLocalDb ?: return Result.Err("本地库未就绪（没有 TDX 数据目录）")
        return Result.Ok(com.ceres.data.localdb.DerivedMatrix.readiness(db))
    }

    /**
     * B7：按 secid 读取派生矩阵行（`DerivedMatrix.readRows` / 既有常驻行表），
     * 不做全市场谓词扫描。量化粗筛与打分都走这里，避免每页两次整表 `scan`。
     */
    override suspend fun derivedRows(
        secids: List<String>,
    ): Result<com.ceres.data.localdb.DerivedMatrix.RowsResult> {
        val db = tdxLocalDb ?: return Result.Err("派生矩阵还没建（本地库未就绪）")
        val r = com.ceres.data.localdb.DerivedMatrix.readRows(db, secids)
        if (r is Result.Err && com.ceres.data.localdb.DerivedMatrix.problem(db) != null) {
            kickMatrixBuild(db)
        }
        return r
    }

    override suspend fun derivedRebuild(): Result<String> {
        val db = tdxLocalDb ?: return Result.Err("本地库未就绪（没有 TDX 数据目录）")

        matrixBuildOnce.set(false)
        kickMatrixBuild(db)
        return Result.Ok(if (matrixBuildOnce.get()) "已开始重建派生矩阵（后台运行，完成后这一页会自动刷新）"
        else "重建请求已提交")
    }

    /** 派生矩阵缺失时的自愈：一次后台构建（同一时刻只许一次，失败也不重试刷屏）。 */
    private val matrixBuildOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun kickMatrixBuild(db: com.ceres.data.localdb.LocalDb) {
        if (!matrixBuildOnce.compareAndSet(false, true)) return
        bg.launch {
            val once = runCatching {
                db.access.matrix.withLock {
                    val date = com.ceres.data.localdb.readLocalDbStats(db).lastDay
                        ?: return@withLock Result.Err("没有可用日线")
                    com.ceres.data.localdb.DerivedMatrix.buildMatrix(db, date)
                }
            }
            val r = once.getOrNull()
            when {
                r == null -> {
                    val e = once.exceptionOrNull()
                    com.ceres.data.diag.RuntimeLog.warn(
                        "derived-matrix",
                        "按需构建异常：" + (e?.let { it::class.simpleName + ": " + (it.message ?: "") } ?: "未知"),
                    )
                }
                else -> when (r) {
                    is Result.Ok -> com.ceres.data.diag.RuntimeLog.event(
                        kind = com.ceres.data.diag.RuntimeLog.Kind.CACHE, api = "derived-matrix",
                        detail = r.value.line(), ms = r.value.elapsedMs, ok = true,
                    )
                    is Result.Err -> com.ceres.data.diag.RuntimeLog.warn("derived-matrix", "按需构建失败：${r.message}")
                }
            }
            // 允许下一次再触发（构建完成会落文件，之后 scan 直接命中）
            matrixBuildOnce.set(false)
        }
    }

    /** 强制重新探测（忽略 30 秒缓存）。 */
    suspend fun probeLatency(force: Boolean): Map<String, LatencySample> = LatencyProbe.probe(force)

    // 本地库的同步读一律走 HTTP 仓库（通达信仓库存的是二进制缓存，不参与本地库索引）

    override fun cachedQuotes(secids: List<String>): List<Quote> = http.cachedQuotes(secids)

    override fun cachedDetail(secid: String): StockDetail? = http.cachedDetail(secid)


    override suspend fun refreshTrends(secid: String, days: Int): Result<List<TrendPoint>> {
        if (!isCnLeg(secid)) return Result.Err(foreignSecid(secid))
        val r = run(
            SourceMatrix.Api.TRENDS,
            listOf(
                tdxLeg { it.trends(secid, days).chronological(days) },
                Leg(LEG_THS, { days <= 1 && !matrix.isDisabled(LEG_THS) }) {
                    if (!isCnLeg(secid)) Result.Err("同花顺分时只覆盖 A 股（$secid）")
                    else com.ceres.data.ths.ThsTrends.trends(secid)
                },
                httpLeg { http.forceTrends(secid, days).chronological(days) },
            ),
            backupKey = "trends:" + secid,
            validate = if (days == 1) {
                { pts -> com.ceres.data.local.TrendsCompleteness.checkTrends(pts, com.ceres.data.clock.MarketClock.ClockMarket.CN, 1) }
            } else null,
        )
        if (r is Result.Ok && r.value.isNotEmpty()) {
            val pts = r.value
            bg.launch(com.ceres.data.perf.Pools.local) {
                runCatching { http.seedTrends(secid, days, pts) }
                trendsSeededAt[secid + ":" + days] = System.currentTimeMillis()
            }
        }
        return r
    }

    override fun cachedTrends(secid: String, days: Int): List<TrendPoint> = http.cachedTrends(secid, days)

    override fun cachedTrendsMemory(secid: String, days: Int): List<TrendPoint> =
        http.cachedTrendsMemory(secid, days)

    override fun cachedBars(secid: String, klt: Int): List<Bar> = http.cachedBars(secid, klt)

    override fun cachedBonds(): List<com.ceres.data.bond.ConvertibleBond> = http.cachedBonds()

    override fun residentQuote(secid: String): Quote? = http.residentQuote(secid)

    override fun residentReport(): String = http.residentReport()

    override fun memoryReport(): String = http.memoryReport()

    override fun enforceMemory(keep: List<String>): String = http.enforceMemory(keep)

    override fun threadReport(): String =
        com.ceres.data.perf.Pools.report() + " · " + http.threadReport().takeIf { it.isNotEmpty() }.orEmpty()

    /** 容量账本明细（设置页「存储」展开看每层；探针也用它出表）。 */
    fun capacityLedger(): com.ceres.data.perf.CapacityLedger.Snapshot =
        com.ceres.data.perf.CapacityLedger.total()

    /** 账本明细表（人读）。 */
    fun capacityTable(): String = com.ceres.data.perf.CapacityLedger.table()

    override fun cacheStats(): String {
        val stats = StringBuilder(http.cacheStats())
        val t = fast
        if (t != null) {
            val s = t.stats()
            stats.append(" · 通达信 ").append(s.connects).append(" 次连接/").append(s.requests).append(" 请求")
            if (s.failures > 0) stats.append("（失败 ").append(s.failures).append("）")
            if (TdxCircuit.isOpen()) stats.append(" · ").append(TdxCircuit.summary())
        }
        stats.append(" · ").append(matrix.summary())

        // 设置页「存储」卡直接读这一行（`cacheStats()` 本来就是它唯一的数据源）。
        stats.append(" · ").append(com.ceres.data.perf.CapacityLedger.summary())
        // 失败冷却必须单独成句：它的日志表现是"源一段时间零请求"，不加这行会被误读成"源被停用/判 DOWN"。
        stats.append(" · ").append(http.cooldownLine())
        // 反向通道自述：`投递 0` = 界面一次都没报过缺口（说明通道没接线，而不是"从来不缺数据"）。
        stats.append(" · 缺口 ").append(com.ceres.data.PageGapBus.stats())
            .append("（补取 ").append(gapFills.get()).append(" 次）")
        return stats.toString()
    }

    /**
     * 清缓存。除了内存/磁盘/骨架，**也清竞价状态**（增量基线、分时灌盘时刻、胜出腿粘性）：
     * 这些是"上一次请求留下的状态"，不清的话"清空后第一发"仍会走增量/仍会粘着旧腿，
     * 在探针里表现为"清完立刻又快了一下"，看着像缓存没清干净。
     */
    override fun cacheClear() { clearAll() }

    /** 真正的清空动作，返回 HTTP 腿释放的字节数（[cacheClear] 丢掉返回值，[cacheAdmin] 用得上）。 */
    private fun clearAll(): Long {
        lastWin.clear()
        http.cacheClear()
        skeletons.clear()
        skeletonServed.clear()
        // 增量刷新的基线也是缓存：不清掉的话"清空缓存"之后第一发仍然走增量，

        deltaCursor.clear()
        deltaAt.clear()
        lastQuoteById.clear()
        trendsSeededAt.clear()
        return http.cacheClearBytes()
    }

    /**
     * 缓存能力交给 HTTP 腿（`EastmoneyRepository` 才有磁盘缓存）。
     * **清空要清整套**，所以这里转发的是本类的 [cacheClear]（含增量基线与粘性），
     * 而不是 http 腿那个只清 cache 的实现 —— 否则 UI 拿到"释放了 X MB"却留下了旧基线。
     */
    override val cacheAdmin: com.ceres.data.CacheAdmin? get() = object : com.ceres.data.CacheAdmin {
        override fun clearCache(): Long = clearAll()
        override fun quotaBytes(): Long = http.cacheAdmin?.quotaBytes() ?: 0L
        override fun setQuotaBytes(bytes: Long) { http.cacheAdmin?.setQuotaBytes(bytes) }
        override fun quotaIsAuto(): Boolean? = http.cacheAdmin?.quotaIsAuto()
        override fun setQuotaAuto(on: Boolean) { http.cacheAdmin?.setQuotaAuto(on) }
        override fun memoryLine(): String = cacheAdminLine()
        override fun storageLine(): String = storageLine()

        /**
         * perf 四份报告拼成一段（每段自带标题行，空段跳过）。
         *
         * 只在这里拼一次：UI 侧以前是 `as? HybridRepository` 再逐个问 `memoryReport()`/
         * `residentReport()`/`patrolReport()`，既违反 R6，也把"哪些计数存在"的know-how搬进了 ui。
         */
        override fun perfReports(): String? {
            // RSS 的唯一入口是 memoryLine()（「内存 RSS X / 800MB（N%）· 缓存 · 预取队列」）。
            // 这里把任何带 RSS 的行剔掉：同一个数字出现在两张卡上，早晚会因为一处改了另一处没改

            fun noRss(text: String?): String? = text
                ?.lineSequence()
                ?.filterNot { it.contains("RSS", ignoreCase = true) }
                ?.joinToString("\n")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            val parts = listOf(
                runCatching { noRss(memoryReport()) }.getOrNull(),
                runCatching { noRss(residentReport()) }.getOrNull(),
                runCatching { noRss(patrolReport()) }.getOrNull(),
                // 失败冷却：与 cacheStats() 同源（都是 http.cooldownLine()）。
                // 放这里是因为诊断面板读的是 perfReports()，而"源零请求"最容易被误判成"源坏了"。
                runCatching { noRss("失败冷却：" + http.cooldownLine()) }.getOrNull(),
            ).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
            return if (parts.isEmpty()) null else parts.joinToString("\n\n")
        }
    }

    /**
     * 计数器读 HTTP 腿：实时腿（TDX）没有 RepoCache，命中率/网络次数都记在 HTTP 腿的 cache 上。
     * ui 侧只认这个契约方法，不再反射去私有字段里找 `cacheCounters()`。
     */
    override fun cacheCounters(): com.ceres.data.CacheCounters? = http.cacheCounters()

    // ------------------------------------------------------------ 页面级入口（pageBundle / warmFor）



    override suspend fun refreshPage(req: PageRequest): Result<PageBundle> {
        return refreshPage(req, com.ceres.data.gate.SourceScheduler.RefreshReason.USER)
    }

    /**
     * 强制刷新整页（带原因；G-04）：
     * - `USER`（默认接口/刷新按钮/下拉刷新）：额外调用 [grantUserRetry] —— 只清本次页面相关数据集的桶冷却、
     *   保留 failWeight，并给相关源发一次性 `SourceGate.allowProbe` 令牌（不清 tempDisable、同源 3s 限频）；
     * - `BACKGROUND`（自动轮询等）：**不**清冷却、**不**发令牌，行为与旧版一致。
     *
     * 原有语义不变：仍作废本页缓存 key（`RepoCache`）、保留骨架"刚顶过"时间戳、再走一次 `pageBundle`。
     */
    suspend fun refreshPage(
        req: PageRequest,
        reason: com.ceres.data.gate.SourceScheduler.RefreshReason,
    ): Result<PageBundle> {
        val parts = (PagePlan.required(req.caller) + PagePlan.prefetch(req.caller)).distinct()
        // 页面语义上还属于"这一页"的缓存（例如热力图/板块页的成分股）：见 [PagePlan.invalidatedExtra]。
        val prefixes = (parts.flatMap { cachePrefixesOf(it) } + PagePlan.invalidatedExtra(req.caller)).distinct()
        val dropped = runCatching { http.invalidateCache(prefixes) }.getOrDefault(0)
        val retryPlan = if (reason == com.ceres.data.gate.SourceScheduler.RefreshReason.USER) {
            grantUserRetry(datasetsOfParts(parts))
        } else null
        // 增量基线与骨架的"已给过"记录也要清：否则下一轮又会命中同类快路径，

        req.secids.forEach {
            deltaAt.remove(it)
            lastQuoteById.remove(it)
            deltaCursor.remove(it)
        }
        // **清空 ≠ 刷新**：`skeletonServed` 存的是"上次拿骨架顶人的时刻"，gate 判"距上次已过冷却"，
        // 所以清空等于**立刻恢复允许顶替** —— 强刷之后第一发又把上一屏旧数字原样顶回来，

        // 正确语义：刷完打时间戳 = "刚顶过，冷却期内别顶"，真值由下面的网络路径给。
        blockSkeletonsForRefresh(skeletonKeysOf(req))
        // 用 `event(ok=true)` 而不是 `warn`：`warn` 会记成 ok=false，
        // 诊断摘要里的"失败 N 条"就会把一次成功的强制刷新算成失败（2026-11-25 探针抓到过）。
        com.ceres.data.diag.RuntimeLog.event(
            kind = com.ceres.data.diag.RuntimeLog.Kind.REQ,
            api = "refresh",
            detail = "${req.caller.name.lowercase()} 强制刷新：作废 $dropped 条缓存（${prefixes.joinToString(",")}）" +
                (retryPlan?.let { "；${it.message}" } ?: ""),
            ms = 0,
        )
        return pageBundle(req)
    }


    private fun datasetsOfParts(parts: List<BundlePart>): List<String> = parts.map { p ->
        when (p) {
            BundlePart.QUOTES -> "QUOTES"
            BundlePart.INDICES -> "INDICES"
            BundlePart.TRENDS -> "TRENDS"
            BundlePart.BARS -> "BARS"
            BundlePart.NEWS -> "NEWS"
            BundlePart.BOARDS -> "BOARDS"
            BundlePart.RANK -> "RANK"
            BundlePart.BREADTH -> "BREADTH"
            BundlePart.CAPITAL -> "QUOTES"
            BundlePart.DETAIL -> "QUOTES"
            else -> p.name
        }
    }.distinct()

    /** 每个 `BundlePart` 对应的缓存 key 前缀（与各仓库里 `cache.get("…")` 的字面量同源）。 */
    /**
     * `BundlePart` → 数据集名（`SourceMatrix.Api.name`），用于 `DataPulse` 的作用域。
     *
     * 与 [cachePrefixesOf] 同一层语义（都回答"这一段属于哪个数据集"），所以放在一起维护；
     * 新增 `BundlePart` 时两处都要加，否则补取会悄悄退化成"不叫醒任何人"。
     */
    private fun bundlePartApi(part: BundlePart): String = when (part) {
        BundlePart.QUOTES -> SourceMatrix.Api.QUOTES.name
        BundlePart.INDICES -> SourceMatrix.Api.INDICES.name
        BundlePart.TRENDS -> SourceMatrix.Api.TRENDS.name
        BundlePart.BARS -> SourceMatrix.Api.BARS.name
        BundlePart.NEWS -> SourceMatrix.Api.NEWS.name
        BundlePart.BOARDS -> SourceMatrix.Api.BOARDS.name
        BundlePart.RANK -> SourceMatrix.Api.RANK.name
        // 盘口（BOOK）刻意**不在这里**：它在 `BundlePart` 里根本不存在，只随 `detail()` 取。

        BundlePart.CAPITAL -> SourceMatrix.Api.QUOTES.name   // 主力资金落在行情那一路（同一批 secid）
        // 必须映射到 **BREADTH 自己的键**，不能映射到 INDICES：
        // `fetchPart(BundlePart.BREADTH)` 调的是 `breadth()`，而 `breadth()` 里
        // `noteProvenance(SourceMatrix.Api.BREADTH, "tdx")` 记的是 `"breadth"` 这个键。
        // 这里若写 INDICES，整包算溯源时 `sink.of("indices")` 查不到 breadth 的记账，
        // 于是 BREADTH 段拿到 `leg='' tier=null` —— 看起来"这段没有来源"，其实 TDX 赢了。
        // 2026-12-08 `PageBundleProbe` 实红抓到（单跑绿、全量红，因为取决于 indices 段是否同批取过）。
        BundlePart.BREADTH -> SourceMatrix.Api.BREADTH.name
        BundlePart.DETAIL -> SourceMatrix.Api.QUOTES.name    // detail 段是 行情+盘口 的合体，按行情算
        else -> part.name
    }

    private fun cachePrefixesOf(part: BundlePart): List<String> = when (part) {
        BundlePart.QUOTES -> listOf("quotes:")
        BundlePart.INDICES -> listOf("indices")
        BundlePart.TRENDS -> listOf("trends:")
        BundlePart.BARS -> listOf("bars:")
        BundlePart.NEWS -> listOf("news:")
        BundlePart.DETAIL -> listOf("detail:")
        BundlePart.CAPITAL -> listOf("capital:")
        BundlePart.BREADTH -> listOf("breadth")
        BundlePart.BOARDS -> listOf("boards:")
        BundlePart.RANK -> listOf("rank:")
    }

    override suspend fun pageBundle(req: PageRequest): Result<PageBundle> {
        val started = System.currentTimeMillis()
        pageBundles.incrementAndGet()
        // 记下"这一页要过哪些票"：界面报"整段缺"（`PageGap.secids` 为空）时用它兜底，
        // 而不是退化成"补一遍整个自选"（见 [fillFromGap] 纪律 1 的注释）。
        if (req.secids.isNotEmpty()) lastRequestSecids[req.caller] = req.secids
        // [REQ] 一条 = 一次页面加载（不逐只票写：5 万条环形会被刷爆）。
        // api 用 caller 名，设置页「请求上下文」按页面筛；secids 只写条数，不写列表（隐私 + 长度）。
        com.ceres.data.diag.RuntimeLog.event(
            com.ceres.data.diag.RuntimeLog.Kind.REQ,
            api = req.caller.name.lowercase(),
            detail = reqDetail(req),
            ms = 0,
        )
        if (req.caller.readOnly) {
            // 诊断页：只读。回一句人话而不是空 bundle，UI 才知道"不是没数据，是这里不许抓"。
            return Result.Ok(
                PageBundle(
                    caller = req.caller,
                    problems = mapOf("*" to "诊断页只读：不发起抓数（统计请用 cacheStats()/capacityTable()）"),
                ),
            )
        }
        val planned = PagePlan.required(req.caller)
        val (parts, dropped) = PagePlan.feasible(planned, req.secids)
        if (parts.isEmpty()) {
            return Result.Ok(
                PageBundle(
                    caller = req.caller,
                    problems = mapOf("*" to (dropped ?: "该页面没有声明首屏需求（PagePlan.required）")),
                ),
            )
        }
        val problems = java.util.Collections.synchronizedMap(LinkedHashMap<String, String>())
        dropped?.let { problems["*"] = it }
        return withContext(io) {
            coroutineScope {
                // 每个数据集在**外部 scope** 里跑：这样它超时后我们可以"不再等它"，
                // 而不是被 `coroutineScope` 拖着一起等（阻塞式 HttpURLConnection 不响应取消，
                // 一次 8s 的连接超时会把整页拖到 4s+，实测 p90 就是这么来的）。
                // 溯源收集器：装进每个 part 的协程上下文，`cache.getT` 与 `run()` 的赢家分支
                // 都会往里写"这份数据是谁在什么时候给的"。**一个页面一个实例**，并发页面互不影响。
                val sink = PartsSink()
                val jobs = parts.map { part ->
                    val d = bg.async(io + sink) {
                        val t0 = System.currentTimeMillis()
                        val r = runCatching { fetchPart(part, req.secids) }
                        val ms = System.currentTimeMillis() - t0
                        val err = r.getOrNull()?.let { (it as? Result.Err)?.message }
                        if (err != null) problems[part.name] = err
                        Triple(part, r.getOrNull(), ms)
                    }
                    part to d
                }
                // 页面级的软截止：慢腿到点就放弃（写进 problems，下次进入自然重取），
                // 不让"一个数据集挂了"变成"整页白屏等 8 秒"。
                val got: List<Triple<BundlePart, Result<out Any>?, Long>> = jobs.map { (part, d) ->
                    val triple: Triple<BundlePart, Result<out Any>?, Long>? =
                        kotlinx.coroutines.withTimeoutOrNull(PART_TIMEOUT_MS) { d.await() }
                    if (triple == null) {
                        d.cancel()
                        problems[part.name] = "超过 " + PART_TIMEOUT_MS + "ms 未返回（已放弃，本页先渲染其余部分）"
                        Triple(part, null, PART_TIMEOUT_MS)
                    } else {
                        triple
                    }
                }
                var quotes: List<Quote>? = null
                var missingQuotes: List<MissingQuote> = emptyList()
                var indices: List<Quote>? = null
                var breadth: Breadth? = null
                var boards: List<Board>? = null
                var rank: List<Quote>? = null
                var news: List<NewsItem>? = null
                var detail: StockDetail? = null
                var capital: Capital? = null
                val trends = LinkedHashMap<String, List<TrendPoint>>()
                val bars = LinkedHashMap<String, List<Bar>>()
                val secid = req.secids.firstOrNull()
                for ((part, r, _) in got) {
                    if (r is Result.Err) continue
                    val v = (r as? Result.Ok)?.value
                    when (part) {
                        BundlePart.QUOTES -> {
                            val b = v as? QuoteBatch
                            quotes = b?.rows
                            missingQuotes = b?.missing.orEmpty()
                        }
                        BundlePart.INDICES -> indices = v as? List<Quote>
                        BundlePart.BREADTH -> breadth = v as? Breadth
                        BundlePart.BOARDS -> boards = v as? List<Board>
                        BundlePart.RANK -> rank = v as? List<Quote>
                        BundlePart.NEWS -> news = v as? List<NewsItem>
                        BundlePart.DETAIL -> detail = v as? StockDetail
                        BundlePart.CAPITAL -> capital = v as? Capital
                        BundlePart.TRENDS -> {
                            val id = secid ?: continue
                            (v as? List<TrendPoint>)?.let { trends[id] = it }
                        }
                        BundlePart.BARS -> {
                            val id = secid ?: continue
                            (v as? List<Bar>)?.let { bars[id] = it }
                        }
                    }
                }
                pageBundleLine = "[REQ] caller=" + req.caller.name.lowercase() +
                    " market=" + req.market.key +
                    " urgency=" + req.urgency.logTag +
                    " reason=" + req.reason.ifBlank { "未说明" } +
                    " parts=" + parts.joinToString(",") { it.name } +
                    " problems=" + problems.size +
                    " cost=" + (System.currentTimeMillis() - started) + "ms"
                // 首屏取完顺手把"下一步大概率要看的东西"排进预取队列。
                // 放在这里而不是等 UI 再调一次 warmFor（2026-11-24 真机事故）：
                // UI 侧从来没有调用过 warmFor，而页面级入口 `pageBundle` 又只在数据层里实现 ——
                // 结果预取器从第一个版本起就**一次都没被喂过任务**（诊断永远是"入队 0 跳过 0"）。


                // 以前只把失败写进 `problems` 就结束了：UI 不重取、数据层不重试，那块就一直空着。
                // 现在按数据集补两次（1.2s / 3.5s），补到了就 bump 脉冲让 UI 立刻重取（缓存已热）。
                // 溯源：把 sink 里记的（谁给的/是不是缓存/数据时刻）+ 各 part 自己的墙钟，拼成 `parts`。
                // **只收录真拿到值的 part**：`problems` 里已经写了为什么没拿到，这里再造一条空记录只会让人误读。
                val partsMeta = LinkedHashMap<String, PartMeta>()
                for ((part, r, ms) in got) {
                    val v = (r as? Result.Ok)?.value ?: continue
                    val ds = bundlePartApi(part).lowercase()
                    val served = sink.of(ds)
                    val nowAt = System.currentTimeMillis()
                    val fetched = served?.fetchedAt?.takeIf { it > 0L } ?: fetchedAtOf(part, v, req.market)
                    partsMeta[part.name] = PartMeta(
                        part = part.name,
                        // 腿名只认真实赢家：sink 没记就是空串（允许的未知），绝不拿数据集名兜底。
                        leg = served?.leg.orEmpty(),
                        tier = served?.tier,
                        fromCache = served?.fromCache ?: false,
                        fetchedAt = fetched,
                        servedAt = served?.at ?: nowAt,
                        ms = ms,
                        // 骨架顶的帧要能看出来：它不是"缓存里的新鲜值"，可能是上次一屏的旧数
                        // （条数甚至不够），UI 据此显示"更新中"而不是当成真值。
                        skeleton = served?.skeleton == true,
                    )
                }
                val missing = parts.filter { problems.containsKey(it.name) }
                if (missing.isNotEmpty() && req.urgency == Urgency.INTERACTIVE) scheduleFill(req, missing)
                runCatching { warmFor(req) }
                Result.Ok(
                    PageBundle(
                        caller = req.caller, quotes = quotes, missing = missingQuotes, indices = indices, trends = trends,
                        bars = bars, breadth = breadth, boards = boards, rank = rank, news = news,
                        detail = detail, capital = capital, problems = problems.toMap(),
                        // 整包自报参数：`fetchPart` 只能按一个固定榜/一个大类取，不声明的话

                        rankKind = if (BundlePart.RANK in parts) PART_RANK_KIND else null,
                        boardKind = if (BundlePart.BOARDS in parts) PART_BOARDS_KIND else null,
                        // K 线同样自报参数：周期/条数对不上时 UI 必须回落逐项调用
                        // （否则切周K/往前翻页会拿到日K 或短表，见 `PageBundle.barsFor`）。
                        barsKlt = if (BundlePart.BARS in parts) PART_BARS_KLT else null,
                        barsLimit = if (BundlePart.BARS in parts) PART_BARS_LIMIT else 0,
                        // 整包一次到位（`pageStream` 的末帧才是它唯一会置 true 的地方；
                        // 这里几个分支都是"该拿的已经拿完了"，包括超时放弃的那几个 —— 放弃也是结论）。
                        // B-FMT-01（2026-12-23）：原来写死 true，缺段/超时（problems 非空）也报齐全；
                        // 现在按 problems 计算：有问题就不是齐全包，UI 可据此显示"部分缺失"并重试单段。
                        parts = partsMeta,
                        complete = problems.isEmpty(),
                    ),
                )
            }
        }
    }


    private fun reqDetail(req: PageRequest): String =
        "market=" + req.market.key +
            " urgency=" + req.urgency.logTag +
            (if (req.secids.isEmpty()) "" else " secids=" + req.secids.size) +
            " reason=" + req.reason.ifBlank { "未说明" }


    private fun fetchedAtOf(part: BundlePart, v: Any?, market: MarketMode): Long = when (part) {
        BundlePart.QUOTES, BundlePart.INDICES, BundlePart.RANK -> {
            val list: List<Quote> = (v as? List<*>)?.mapNotNull { it as? Quote } ?: emptyList()
            list.map { it.quoteAt }.maxOrNull()?.coerceAtLeast(0L) ?: 0L
        }
        BundlePart.BARS -> {
            val bars: List<Bar> = (v as? List<*>)?.mapNotNull { it as? Bar } ?: emptyList()
            val last: Bar = bars.maxByOrNull { it.date } ?: return 0L
            barCloseEpoch(last.date, market)
        }
        BundlePart.TRENDS -> {
            val points: List<TrendPoint> = (v as? List<*>)?.mapNotNull { it as? TrendPoint } ?: emptyList()
            val last: TrendPoint = points.lastOrNull() ?: return 0L
            trendEpoch(last.time, market)
        }
        else -> 0L
    }

    /** 日 K 末根的收盘时刻；日期不合法返回 0（宁可空，也不编）。 */
    private fun barCloseEpoch(date: String, market: MarketMode): Long {
        if (date.length != 10) return 0L
        val minutes = when (market) {
            MarketMode.HK, MarketMode.US -> 16 * 60
            else -> 15 * 60
        }
        // 按**该市场的时区**算收盘时刻（旧写法钉死上海时区：港美收盘被算晚 8 小时）。
        val t = MarketClock.at(date, minutes, 0, market.toClockMarket()).epochMillis
        return if (t > System.currentTimeMillis()) 0L else t
    }

    /**
     * 分时末点 → 数据时刻：末点 HH:mm 挂在该市场**当前场次日**（`sessionTradingDay`，按市场时区、
     * 首段开盘换日）上，按该市场时区换算；换不出来、或算出在未来，一律 0。
     * 旧实现用 `dataSourceDay()`（写死上海、09:00 换日）——港美分时时刻会错 8 小时/错一天。
     */
    private fun trendEpoch(hhmm: String, market: MarketMode): Long {
        if (hhmm.length != 5 || hhmm[2] != ':') return 0L
        val clockMarket = market.toClockMarket()
        val date = runCatching { MarketClock.sessionTradingDay(clockMarket) }.getOrNull() ?: return 0L
        if (date.length != 10) return 0L
        val h = hhmm.substring(0, 2).toIntOrNull() ?: return 0L
        val m = hhmm.substring(3, 5).toIntOrNull() ?: return 0L
        if (h > 23 || m > 59) return 0L
        val t = MarketClock.at(date, h * 60 + m, 0, clockMarket).epochMillis
        // 末点比"现在"还晚 = 拿的是昨天的末点被挂到了今天（盘前），写 0。
        return if (t > System.currentTimeMillis()) 0L else t
    }

    /** 单个数据集怎么取（页面级与探针共用一份映射，避免两处漂移）。 */
    private suspend fun fetchPart(part: BundlePart, secids: List<String>): Result<out Any> {
        val secid = secids.firstOrNull()
        return when (part) {
            // 页面级取数用 `quotesBatch` 而不是 `quotes`：整包也要能回答"哪几只没拿到、为什么"，
            // 否则走整包的页面只能把缺的票当"没有那一行"（自选页正是这么丢行的）。
            BundlePart.QUOTES -> quotesBatch(secids)
            BundlePart.INDICES -> indices()
            BundlePart.BREADTH -> breadth()
            BundlePart.BOARDS -> boards(PART_BOARDS_KIND, 10)
            BundlePart.RANK -> rank(PART_RANK_KIND, 20)
            BundlePart.NEWS -> news(secid, 10)
            BundlePart.DETAIL -> if (secid == null) Result.Err("没有 secid") else detail(secid)
            BundlePart.CAPITAL -> if (secid == null) Result.Err("没有 secid") else capital(secid)
            BundlePart.TRENDS -> if (secid == null) Result.Err("没有 secid") else trends(secid, 1)
            // 周期/条数走常量：整包自报的 `barsKlt/barsLimit` 与这里必须同源，否则 UI 拿着
            // 「101」的标签去比对「102」的数据（切周K 会漂亮地显示日K）。
            BundlePart.BARS -> if (secid == null) Result.Err("没有 secid") else bars(secid, PART_BARS_KLT, PART_BARS_LIMIT)
        }
    }


    override fun warmFor(req: PageRequest) {
        if (req.caller.readOnly) return


        com.ceres.data.perf.PrefetchPlanner.focus(com.ceres.data.perf.PrefetchPlanner.MARKET_CN)
        // 预取那条单独写一次（urgency=prefetch 能与首屏那条区分）：一批一条，不逐票。
        com.ceres.data.diag.RuntimeLog.event(
            com.ceres.data.diag.RuntimeLog.Kind.REQ,
            api = req.caller.name.lowercase(),
            detail = reqDetail(req),
            ms = 0,
        )
        val parts = PagePlan.prefetch(req.caller)
        if (parts.isEmpty()) return


        val prio = pageNextStepPriority(req.caller)
        val ids = req.secids.filter { it.isNotBlank() }.distinct().take(WARM_FOR_MAX_SECIDS)
        for (part in parts) {
            if (part.needsSecid) {
                if (ids.isEmpty()) continue
                val kind = prefetchKindOf(part) ?: continue
                for (id in ids) {
                    // 交给统一调度器：它负责去重、首帧后 2s 启动、滚动时只放行高优先级、
                    // 抢不到预取令牌就放弃（预取永不抢交互令牌）。
                    com.ceres.data.perf.PrefetchPlanner.enqueue(kind, id, prio) {
                        fetchPart(part, listOf(id))
                    }
                }
            } else {
                // 不带标的的整块数据（指数/板块/榜单/家数）：用 QUOTE 槽位登记，
                // secid 留空 —— 它的 key 是 `QUOTE|`，同一页面重复进入只排一次。
                com.ceres.data.perf.PrefetchPlanner.enqueue(
                    com.ceres.data.perf.PrefetchPlanner.Kind.QUOTE, "", prio,
                ) { fetchPart(part, emptyList()) }
            }
        }
    }

    /** 页面数据集 → 预取槽位。返回 null 表示这类数据没有对应的预取槽（宁可不排，也不乱塞）。 */
    private fun prefetchKindOf(part: BundlePart): com.ceres.data.perf.PrefetchPlanner.Kind? =
        when (part) {
            BundlePart.TRENDS -> com.ceres.data.perf.PrefetchPlanner.Kind.TRENDS
            BundlePart.BARS -> com.ceres.data.perf.PrefetchPlanner.Kind.BARS
            BundlePart.DETAIL -> com.ceres.data.perf.PrefetchPlanner.Kind.DETAIL
            BundlePart.NEWS -> com.ceres.data.perf.PrefetchPlanner.Kind.NEWS
            BundlePart.QUOTES -> com.ceres.data.perf.PrefetchPlanner.Kind.QUOTE
            BundlePart.CAPITAL -> com.ceres.data.perf.PrefetchPlanner.Kind.VALUATION
            else -> null
        }


    private fun pageNextStepPriority(caller: Caller): Int = when (caller) {
        Caller.WATCHLIST -> 80
        Caller.MARKET -> 70
        Caller.HEATMAP, Caller.BOARD -> 60
        Caller.STOCK -> 50
        Caller.SEARCH -> 40
        Caller.QUANT, Caller.ALERTS -> 30
        Caller.STARTUP -> 20
        else -> 10
    }

    override suspend fun warmup(watchlist: List<String>) {
        warmupLight(watchlist)

        // 等开屏撤下再跑，不阻塞调用方 —— `warmup` 只等轻量部分（代码表/自选报价/HTTP），
        // 首屏取数完、开屏淡出后，后台再起 warmScreen()。
        val t = fast
        if (t != null && tdxUp()) {
            bg.launch {
                com.ceres.data.perf.StartupSignal.awaitSplashDone()
                warmHeavy()
            }
        }
    }

    /**
     * 冷启动轻量预热（2026-12-23，开屏缓冲）：代码表 + 自选前 40 只报价 + HTTP 预热。
     * **不含** `warmScreen()`（全市场 70 页扫描）——那个在 [warmup] 尾部排到开屏撤下后的后台。
     */
    private suspend fun warmupLight(watchlist: List<String>) {
        withContext(io) {
            coroutineScope {
                val jobs = buildList {
                    val t = fast
                    if (t != null && tdxUp()) {
                        add(async(io) { runCatching { t.codes() } })
                        if (watchlist.isNotEmpty()) add(async(io) { runCatching { t.quotes(watchlist.take(40)) } })
                    }
                    add(async(io) { runCatching { http.warmup(watchlist) } })
                }
                jobs.awaitAll()
            }
        }
        // 冷启首帧后 2s 由 planner 自己启动，这里只是把活排进队：

        enqueueWatchlistPrefetch(watchlist)
    }

    /**
     * 全市场扫描预热（2026-12-16）：冷启 13.7s，不预热就必然在首次筛选时超时降级。
     * 2026-12-23 起不占开屏窗口：由 [warmup] 排到开屏撤下后的后台执行。
     */
    private suspend fun warmHeavy() {
        val t = fast ?: return
        if (!tdxUp()) return
        withContext(io) { runCatching { t.warmScreen() } }
    }


    fun enqueueWatchlistPrefetch(secids: List<String>) {
        val ids = secids.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return
        val planner = com.ceres.data.perf.PrefetchPlanner
        val deadline = System.currentTimeMillis() + 10 * 60 * 1000L
        ids.take(WATCH_PREFETCH_MAX).forEach { id ->
            planner.enqueue(com.ceres.data.perf.PrefetchPlanner.Kind.TRENDS, id, priority = 0, deadlineMs = deadline) {
                trends(id, 1)
            }
            planner.enqueue(com.ceres.data.perf.PrefetchPlanner.Kind.BARS, id, priority = 0, deadlineMs = deadline) {
                bars(id, 101, CHART_BARS)
            }
        }
        ids.take(WATCH_PREFETCH_FIRST).forEach { id ->
            planner.enqueue(com.ceres.data.perf.PrefetchPlanner.Kind.DETAIL, id, priority = 50, deadlineMs = deadline) {
                detail(id)
            }
        }
    }

    /**
     * 设置页「导出诊断」用的一行（Lead 负责接线）：内存 RSS 与预取队列深度。
     * 字段名（照抄）：`cacheAdminLine()`。
     */
    fun cacheAdminLine(): String {
        val rss = com.ceres.data.perf.MemoryBudget.rssBytes()
        val target = com.ceres.data.perf.MemoryBudget.RSS_TARGET
        val c = http.cacheLimits().counters()
        val pct = if (target == 0L) 0 else rss * 100 / target
        return "内存 RSS ${com.ceres.data.perf.MemoryBudget.fmt(rss)} / " +
            com.ceres.data.perf.MemoryBudget.fmt(target) + "（" + pct + "%）" +
            " · 缓存 ${com.ceres.data.perf.MemoryBudget.fmt(c.memBytes)}" +
            " · 预取队列 ${com.ceres.data.perf.PrefetchPlanner.queueDepth()}" +
            " · " + com.ceres.data.perf.PrefetchPlanner.state()
    }


    fun gateReport(): String =
        "拒发：" + com.ceres.data.gate.Refusals.byDataset() + "\n" +
            "  " + com.ceres.data.gate.Refusals.line() + "\n" +
            "  闸门：" + com.ceres.data.axdata.NetGate.snapshot() + "\n" +
            "  三级：" + com.ceres.data.axdata.NetGate.tierStats() + "\n" +
            "  交互等待：" + com.ceres.data.axdata.NetGate.interactiveWaitHistogram() + "\n" +
            "  结果闸门拒收 " + rejections() + " 次 · 换腿 " + winnerSwitches() + " 次"

    /** 探针专用：拿缓存句柄演练内存闸门（生产代码不调它）。 */
    internal fun cacheLimitsForProbe(): com.ceres.data.RepoCache = http.cacheLimits()

    /** 设置页「缓存容量」那一行：已用 X / 上限 Y（可用空间 Z，自动）。字段名照抄：`storageLine()`。 */
    fun storageLine(): String = http.cacheLimits().storageLine()

    // ------------------------------------------------------------------ 预取（需求 C③）

    /**
     * 后台预取自选前 [limit] 只的详情（分时 + K 线 + 资讯）。
     *
     * 为什么在 Hybrid 而不是各 Source：预取必须和"当前源健康度"一起判断，
     * 而且叫停要一次性停掉（App 退后台），散在各源里就停不干净。
     * 幂等：同一只票 10 分钟内只预取一次；失败静默（成本已经花掉，别再去吵 UI）。
     */
    fun prefetchDetail(secids: List<String>, limit: Int = 20) {
        if (prefetchPaused) {
            prefetchSkip.addAndGet(secids.size)
            return
        }
        val now = System.currentTimeMillis()
        val targets = secids.asSequence()
            .filter { it.isNotBlank() }
            .distinct()
            .filter { (prefetched[it] ?: 0L) + PREFETCH_TTL_MS < now }
            .take(limit)
            .toList()
        for (id in targets) {
            if (prefetchPaused) {
                prefetchSkip.incrementAndGet()
                break
            }
            if (!prefetching.add(id)) continue
            prefetched[id] = now
            prefetchEnq.incrementAndGet()
            bg.launch {
                try {
                    if (!prefetchPaused) {
                        val r = detail(id)
                        if (r is Result.Ok) prefetchOk.incrementAndGet() else prefetchFail.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    prefetchFail.incrementAndGet()
                } finally {
                    prefetching.remove(id)
                }
            }
        }
    }

    // ------------------------------------------------------------------ 巡检（需求 D）


    fun startPatrol(
        intervalMs: Long = PATROL_INTERVAL_MS,
        watchlist: suspend () -> List<String>,
        focus: suspend () -> String? = { null },
    ) {
        stopPatrol()
        patrolIntervalMs = intervalMs.coerceIn(3_000L, 300_000L)
        patrolSource = watchlist
        patrolFocus = focus
        patrol = bg.launch {
            while (true) {
                kotlinx.coroutines.delay(patrolIntervalMs)
                if (prefetchPaused) continue

                // 而收盘后行情/指数/热榜都不会再变 —— 继续每 15 秒打一遍接口只会白烧流量和电，

                // 唯一例外：收盘后 30 分钟（15:00–15:30）收盘价偶尔被修正，这段时间仍巡检。
                if (!patrolWindowOpen()) {
                    patrolSkips.incrementAndGet()
                    continue
                }
                runCatching { patrolOnce() }
                    .onFailure { patrolErrors.incrementAndGet() }
            }
        }
    }

    /**
     * 现在该不该巡检。
     *
     * 只在交易和集合竞价阶段巡检。收盘后由首载和手动刷新按需补取。
     * 午休也算"不该巡检"——11:30–13:00 所有报价冻结，巡检只是把同一份静态数据重复取一遍。
     */
    private fun patrolWindowOpen(): Boolean {
        val clock = clockProvider()
        if (!clock.isTradeDay) return false
        return when (com.ceres.data.clock.MarketClock.sessionState(clock).session) {
            com.ceres.data.clock.MarketClock.Session.TRADING,
            com.ceres.data.clock.MarketClock.Session.CALL_AUCTION,
            com.ceres.data.clock.MarketClock.Session.AUCTION_GAP -> true
            else -> false
        }
    }

    /** 一次巡检（也可手动触发，bench 用它跑"挂 3 分钟"的实测）。 */
    suspend fun patrolOnce() {
        // 重活闸门：计费网络 + "仅 Wi-Fi 跑重活" 打开时，巡检不拉 detail（分时+K线+资讯是最大的一包），

        val heavySkipped = com.ceres.data.perf.NetPrefs.heavySkipped()
        val w = patrolSource?.invoke() ?: emptyList()
        val f = patrolFocus?.invoke()
        val top = w.take(20)
        coroutineScope {
            val jobs = ArrayList<kotlinx.coroutines.Deferred<*>>(5)
            if (top.isNotEmpty()) jobs.add(async(io) { runCatching { quotes(top) } })
            jobs.add(async(io) { runCatching { indices() } })
            jobs.add(async(io) { runCatching { hotSearch() } })
            if (f != null && !heavySkipped) jobs.add(async(io) { runCatching { detail(f) } })
            jobs.awaitAll()
        }
        patrolTicks.incrementAndGet()
        if (heavySkipped) patrolHeavySkips.incrementAndGet()
        lastPatrolMs = System.currentTimeMillis()
    }

    fun stopPatrol() {
        patrol?.cancel()
        patrol = null
    }

    /** 巡检状态（设置页一行）。 */
    fun patrolReport(): String {
        val last = if (lastPatrolMs == 0L) "未跑" else "${(System.currentTimeMillis() - lastPatrolMs) / 1000}s 前"
        return "巡检 " + (if (patrol == null) "未启动" else if (prefetchPaused) "已暂停" else "运行中 ${patrolIntervalMs / 1000}s") +
            " · 完成 ${patrolTicks.get()} 次 · 失败 ${patrolErrors.get()} · 非交易时段跳过 ${patrolSkips.get()} 次 · 上次 $last"
    }

    /** App 退到后台：停掉预取（在飞的那几只跑完就停，不再发新的）。 */

    fun onNetworkChanged(): Int {
        val cleared = runCatching { com.ceres.data.gate.SourceScheduler.onNetworkChanged() }.getOrDefault(0)

        // 否则 Wi-Fi↔5G 切完还要白等一整个冷却窗。
        TdxCircuit.reset()
        runCatching { fast?.resetConnections() }
        return cleared
    }

    fun pausePrefetch() {
        prefetchPaused = true
    }

    /** 回到前台：恢复预取。 */
    fun resumePrefetch() {
        prefetchPaused = false
    }


    fun prefetchState(): String {
        // 入队/跳过/成功/失败一律取 `PrefetchPlanner` 的账（**唯一真相**）：
        // 队列里每一个任务都是它跑的，本类自己的计数器只记"没进队列就放弃的那部分"，
        // 两套账并排显示时会出现"入队 0 而队列 8"这种自相矛盾的行（2026-11-24 探针实测）。
        val l = com.ceres.data.perf.PrefetchPlanner.ledger()
        return "预取 " + (if (prefetchPaused) "已暂停" else "运行中") +
            " · 入队 " + (l[0] + prefetchEnq.get()) +
            " · 跳过 " + (l[1] + prefetchSkip.get()) +
            " · 成功 " + (l[2] + prefetchOk.get()) +
            " · 失败 " + (l[3] + prefetchFail.get()) +
            " · 在飞 " + (com.ceres.data.perf.PrefetchPlanner.inflightCount() + prefetching.size) +
            " · 队列 " + com.ceres.data.perf.PrefetchPlanner.queueDepth()
    }

    /** 一次进个股页实际发出几条请求、峰值几条在飞（需求 D 的证据口）。 */
    fun concurrencyReport(): String =
        com.ceres.data.axdata.NetGate.snapshot() + " · " + com.ceres.data.axdata.NetGate.peakOverlap().let { "峰值重叠=$it" }

    override fun close() {
        stopPatrol()
        // 订阅通道先停：lane 的 alive 立刻为 false，下一轮给还在场的订阅者投一帧 FAILED 后自毁，
        // 不会在 fast.close() 之后还对着一支关掉的连接打网。
        feedClosed.set(true)
        runCatching { com.ceres.data.perf.QuoteFeed.stopLane(quoteLane.id) }
        runCatching { fast?.close() }
    }

    /** 探针/诊断：某个数据集上一次胜出的腿，以及窗口内换腿次数。 */
    fun lastWinner(api: SourceMatrix.Api): String? = lastWin[api]?.first
    fun winnerSwitches(): Long = winnerSwitches.get()
    fun rejections(): Long = rejections.get()

    companion object {
        internal fun preferQuoteSkeleton(now: Long = System.currentTimeMillis()): Boolean =
            MarketClock.isOpen(MarketClock.phase(MarketClock.at(now)))


        private const val QUOTES_DEADLINE_MS = 1_500L

        /**
         * 预算外补洞的额外预算（2026-12-03）。
         *
         * 与 [QUOTES_DEADLINE_MS] 分开的理由：1500ms 是**首屏**预算——那一批必须在人还没反应过来时给出；
         * 补洞是"主取数之后还缺几只" 的收尾，缺的往往正是慢源/异地源上的票，值这个额外的等待。
         * 实测这两只（`0.920002` 万达轴承 / `1.113050` 南银转债）走腾讯 ~300ms、走东财 ~1.2s。
         */
        private const val FILL_EXTRA_MS = 2_500L

        /**
         * 复合接口（`detail()`）里"这几段来自不同腿"时的标签。
         *
         * 为什么需要它：以前 `detail()` 末尾用 `if (trends.isNotEmpty()) LEG_TDX else LEG_HTTP` 猜腿名，
         * 而 tdx 恰恰是最容易失败的腿 —— 于是"DETAIL/tdx 成功"这条记录经常是假的，健康分与冷却跟着失真。
         * 宁可不给某条腿打分，也不能打错分，所以多出这个**不对应任何真实源**的标签：
         * `matrix.order()` 只会用到 DATASET 对应的真实腿名，`mixed` 永远不会被当成可选的腿。
         */
        const val LEG_MIXED = "mixed"
        /** 通达信便宜体检：只握手一只票，硬超时 300ms（真机日志里体检总预算 3s，不能让它一个人吃掉）。 */
        /** 胜出的腿粘多久：30 秒内不再换源，除非它失败/超时/被判 DOWN。 */
        const val STICKY_MS = 30_000L

        /** 粘住的那条腿第一次对冲的等待：比 250ms 宽（它今天稳定），但仍有上界，不能让一条慢腿拖死首屏。 */
        const val STICKY_HEDGE_MS = 900L

        /** 两条腿都在窗口内回来时，给后到的腿多等这么久再按时点比新旧。 */
        const val FRESHNESS_GRACE_MS = 120L

        const val HEDGE_AFTER_MS = 250L

        /** 同时在飞的腿上限。跨源才并行，超过 2 条只是把同一份带宽切得更碎。 */
        const val HEDGE_MAX_LEGS = 2

        /** 同一只票的预取冷却：10 分钟内重复预取只是浪费流量（分时 3s 一变的走的是轮询，不是预取）。 */
        const val PREFETCH_TTL_MS = 10 * 60 * 1000L

        /** 骨架数据集名（也是文件名，见 `SkeletonStore`）。 */
        const val SK_QUOTES = "quotes"


        const val SKEL_QUOTES_MAX = 200
        const val SK_INDICES = "indices"
        const val SK_BREADTH = "breadth"
        fun skRank(kind: RankKind): String = "rank-" + kind.name
        fun skBoards(kind: BoardKind): String = "boards-" + kind.name
        fun skDetail(secid: String): String = "detail-" + secid

        /** 骨架顶过一次之后，这么久之内必须去网络（防止一直吃旧值）。 */
        private const val SKELETON_COOLDOWN_MS = 10_000L

        /** [SKEL] 日志节流：同一数据集 2 秒内只记一条。 */
        const val SKEL_LOG_THROTTLE_MS = 2_000L

        /** 内存里 5 秒内的实时值优先，别拿骨架盖它。 */
        private const val SKELETON_FRESH_MS = 5_000L

        /**
         * 骨架可以被当作"这一帧的行情"的最长年龄（r7c-01）。
         *
         * 与 [com.ceres.data.CacheKind.QUOTES] 的磁盘界取同一个值（2h）：同一套数据在两个
         * 落盘层（repo cache / 骨架）上不该有两套"多旧算旧"，否则一层拒了另一层还在发。
         */
        private val SKELETON_MAX_AGE_MS = com.ceres.data.CacheKind.QUOTES.diskMaxAgeMs

        // ---- 图表预取预算（见 prefetchCharts 注释）----
        /** 与 StockScreen 的 KLINE_PAGE 一致：根数不同缓存键就不同，预取会白跑。 */
        const val CHART_BARS = 240

        /** 自选预取只排前 24 只（一屏 8 行 × 3 屏），再多会把队列和流量吃光。 */
        const val WATCH_PREFETCH_MAX = 24

        /** `warmFor()` 一次最多预热几只票：再多也只是把队列塞满、把交互挤到后面。 */
        const val WARM_FOR_MAX_SECIDS = 8


        const val PART_TIMEOUT_MS = 2_500L


        val PART_RANK_KIND: RankKind = RankKind.GAINERS
        val PART_BOARDS_KIND: BoardKind = BoardKind.INDUSTRY
        /** 页面级整包里 K 线的周期（101=日K）与条数，与 `fetchPart(BARS)` 同源。 */
        val PART_BARS_KLT: Int = 101
        val PART_BARS_LIMIT: Int = 240


        private val FILL_DELAYS_MS = longArrayOf(1_200L, 3_500L)


        private const val FILL_GUARD_MS = 3_000L


        private const val GAP_FILL_GUARD_MS = 8_000L

        /** `warmFor()` 在飞的预取任务上限：连点页面不该把队列/内存撑爆。 */
        const val WARM_FOR_MAX_JOBS = 8

        /** 自选里"最可能被点进去"的前 8 只，额外排队详情/估值/资讯。 */
        const val WATCH_PREFETCH_FIRST = 8

        private const val CHART_BUDGET_MS = 1_500L
        /** 相邻票预算（只热分时 + 日K）。 */
        private const val CHART_NEIGHBOUR_BUDGET_MS = 800L
        /** 相邻票最多两只（上下各一）。 */
        private const val CHART_NEIGHBOURS = 2
        /** 同一只票 10 分钟内不重复预热。 */
        private const val CHART_PREFETCH_TTL_MS = 10 * 60 * 1000L

        /** 巡检默认间隔 15 秒（理由见 [startPatrol]）。 */
        const val PATROL_INTERVAL_MS = 15_000L

        /** 增量刷新的窗口：超过这个时长就认为"上次的基线不可信"，回到全量。 */
        const val DELTA_WINDOW_MS = 30_000L

        /** 单轮增量的标的数上限（tdx 约定：批量上限 80，别对 200 只每秒刷）。 */
        const val DELTA_MAX_SECIDS = 80

        /** 增量本身的硬超时：正常 40–52ms，给到 1.5s 覆盖抖动。 */
        private const val DELTA_TIMEOUT_MS = 1_500L

        const val LEG_TDX = "tdx"
        const val LEG_HTTP = "http"
        /** 财联社快讯（[com.ceres.data.axdata.ClsSource]）：资讯的第二条腿。 */
        const val LEG_CLS = "cls"
        /** 华尔街见闻全球快讯（[com.ceres.data.news.WscnSource]）：宏观/海外补位腿。 */
        const val LEG_WSCN = "wscn"
        /** 金十数据最新快讯（[com.ceres.data.news.Jin10Source]）：宏观数据/政策原文补位腿。 */
        const val LEG_JIN10 = "jin10"
        const val LEG_BAIDU = "baidu"
        const val LEG_THS = "ths-trends"
        /** 开盘红：涨跌家数/情绪的第二条腿。 */
        const val LEG_KPH = "kph"

        /** 多源快讯的进程内 memo（3 分钟）：同一分钟内多次生成不应重复打公共快讯接口。 */
        const val FLASH_TTL_MS = 3 * 60_000L
    }
}


/**
 * 逐行身份校验：只留下"确实是我们请求的那只"的行。
 *
 * 判定用的是**行自己带的身份**（`secid` 的代码段 + 行内 `code`），不是顺序、不是数量：
 *  - `secid` 不在请求集合里 → 丢弃（源回了我们没要的票）；
 *  - 行内 `code` 与 `secid` 的代码段对不上 → 丢弃（源把别人的记录塞进了这只名下）。
 * 两者都算"身份错位"，交给 [onMismatch] 计数 + 记日志；**不计入 missing**（missing 是"源零行"，
 * 语义完全不同：一个是"没有"，一个是"给错了"）。
 *
 * 单独抽出来是为了让探针能直接断言这段逻辑（`SourceIdentityProbe` 用它模拟 TDX 那种"回别人记录"）。
 */
internal fun cleanQuoteIdentities(
    rows: List<com.ceres.data.Quote>,
    requested: List<String>,
    onMismatch: (com.ceres.data.Quote) -> Unit = {},
): List<com.ceres.data.Quote> {
    val want = requested.toHashSet()
    val out = ArrayList<com.ceres.data.Quote>(rows.size)
    for (q in rows) {
        val tail = q.secid.substringAfter('.', "")
        val codeOk = q.code.isEmpty() || q.code.substringBefore('.') == tail
        if (q.secid in want && codeOk) {
            out.add(q)
        } else {
            onMismatch(q)
        }
    }
    return out
}


/**
 * 骨架首帧后的强制网络刷新入口（UI 用；放 data 层避免页面直接调 detail() 扩大 PagePlan 绕过计数）：
 *  - 真实仓库 [HybridRepository] → 走 [HybridRepository.refreshDetail]（绕过 skeletonGate）；
 *  - 其它仓库（Mock 等无骨架概念）→ 退回普通 `detail(secid)`；
 *  - 外壳 [SwitchableRepository] 先拆到实际腿再判断。
 */
suspend fun forceDetailRefresh(repo: MarketRepository, secid: String): Result<StockDetail> {
    val target = if (repo is SwitchableRepository) repo.repoForSecid(secid) else repo
    return if (target is HybridRepository) target.refreshDetail(secid) else target.detail(secid)
}

/**
 * 同业比较的「所属行业板块」反查入口（UI 用；放 data 层避免页面直接调 boardsOf() 扩大
 * PagePlan 绕过计数——页面级 PagePlan 没有「按股票反查板块」这个数据集）。
 * 外壳仓库先拆到该标的实际腿再查。
 */
suspend fun boardsOfForUi(repo: MarketRepository, secid: String): Result<List<Board>> {
    val target = if (repo is SwitchableRepository) repo.repoForSecid(secid) ?: repo else repo
    return target.boardsOf(secid)
}
