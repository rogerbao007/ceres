package com.ceres.data.eastmoney

import com.ceres.data.tushare.TushareEnrich
import com.ceres.data.JsonValue
import com.ceres.data.Bar
import com.ceres.data.Board
import com.ceres.data.BoardCodeKind
import com.ceres.data.BoardKind
import com.ceres.data.Breadth
import com.ceres.data.CacheCodecs
import com.ceres.data.CacheCounters
import com.ceres.data.CacheKind
import kotlinx.coroutines.withContext
import com.ceres.data.Capital
import com.ceres.data.ConstituentSort
import com.ceres.data.Constituents
import com.ceres.data.clock.MarketClock
import com.ceres.data.local.BarsGate
import com.ceres.data.markets.SinaUsHkBatch
import com.ceres.data.localdb.BarsFreshness
import com.ceres.data.FinancialReport
import com.ceres.data.Json
import com.ceres.data.MarketRepository
import com.ceres.data.NewsItem
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.hithink.HithinkClient
import com.ceres.data.RankKind
import com.ceres.data.RepoCache
import com.ceres.data.Result
import com.ceres.data.ScreenFilter
import com.ceres.data.ScreenResult
import com.ceres.data.SearchHit
import com.ceres.data.news.NewsArticleFetcher
import com.ceres.data.StockDetail
import com.ceres.data.TrendPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import com.ceres.data.Markets
import com.ceres.data.SearchScope


class EastmoneyRepository(
    cacheDir: File? = defaultCacheDir(),
    // 默认走 os-net 池（上限 8）而不是 Dispatchers.IO（64 线程）：见 data/perf/Pools.kt 的理由
    private val ioDispatcher: CoroutineDispatcher = com.ceres.data.perf.Pools.net,
    /** 磁盘缓存配额，默认 1 GiB；设置页可运行期再调 [setCacheQuotaBytes]。 */
    cacheQuotaBytes: Long = RepoCache.DEFAULT_DISK_QUOTA_BYTES,
) : MarketRepository {

    /** 常驻镜像（需求 B）：自选/指数/当前个股永远在内存里，刷新只换值不重建。 */
    val resident = com.ceres.data.perf.ResidentMirror()

    /** 数据层的"这一只票当前值"：先镜像（0 分配），再退回本地库/缓存。 */
    override fun residentQuote(secid: String): Quote? = resident.quote(secid)

    override fun residentReport(): String = resident.report()

    override fun memoryReport(): String = com.ceres.data.perf.MemoryBudget.report(cache)

    /** 超预算回收（返回中文说明；没超就空串）。 */
    override fun enforceMemory(keep: List<String>): String =
        com.ceres.data.perf.MemoryBudget.enforce(cache, keep)

    override fun threadReport(): String = com.ceres.data.perf.Pools.report()

    companion object {

        /** 同花顺板块/标准指数代码：`886042.TI`、`000300.SH`、`399300.SZ`（东财 BK 码不是这个形状）。 */
        private val THS_INDEX_CODE = Regex("^\\d{6}\\.(TI|SH|SZ)$")
        /** 上证指数 / 深证成指 / 创业板指 / 科创50 / 恒生 / 纳斯达克(综合) / 标普500 / 道琼斯 */
        val INDEX_SECIDS = listOf(
            "1.000001", "0.399001", "0.399006", "1.000688",
            "100.HSI", "100.NDX", "100.SPX", "100.DJIA"
        )

        /** Display order used by the home screen. */
        val INDEX_LABELS = listOf(
            "上证指数", "深证成指", "创业板指", "科创50", "恒生指数", "纳斯达克", "标普500", "道琼斯"
        )

        /** 老接口的 5 秒 TTL，保留常量以免外部引用断掉；真正的 TTL 按类型在 [CacheKind] 里。 */
        const val CACHE_TTL_MS = 5000L

        /**
         * 收盘期薄记忆的 TTL（60s）。为什么 60s 而不是 5s：收盘后价格不再变化，唯一在动的是
         * 盘后固定价交易的成交量；60 秒既能省掉切页重复请求，又能让盘后成交在 1 分钟内体现。
         */
        const val CLOSED_MEMO_TTL_MS = 60_000L

        /** 一次批量行情最多几只（东财/腾讯/新浪的单请求长度都在这个量级上很稳）。 */
        const val QUOTE_CHUNK = 50

        /**
         * "像不像一个完整市场"的行数下限（涨跌家数专用，**不要拿去判报价**）。
         *
         * 由来：clist 的 `pz=6000` 会被服务端夹到 100 行，拿这 100 行数涨跌就是「100 涨 0 跌」。
         * 与 `HybridRepository.breadth()` 里那道 `it.up + it.down + it.flat >= 1000` 同一个口径
         * ——两边必须相等，否则"这条腿给的到底算不算全市场"会因调用路径而异。
         *
         * 为什么不能共用到报价路径（2026-11-28 的事故）：报价一次只问 [QUOTE_CHUNK]=50 只，
         * 用 1000/3000 判"截断"是恒真，东财报价腿会每次自判不可用，白让给腾讯/新浪。
         */
        const val MIN_MARKET_ROWS = 1000


        const val QUOTE_SOURCE_TIMEOUT_MS = 3_000

        /** screen() 的取样行数：东财一次 clist / 新浪 5 页，够出 40~200 行结果。 */
        const val SCAN_ROWS = 500

        /** 取样翻页上限：12 页 ×100 = 1200 行。到顶就收手并说明被截断，不假装扫了全市场。 */
        const val SCREEN_MAX_PAGES = 12


        const val CONSTITUENT_MAX_PAGES = 12

        /** 资讯单次上限：`np-listapi` 单页 10 条、`page_size` 无效，最多翻 2 页。 */
        const val NEWS_MAX_ITEMS = 20

        /** 多日分时上限：东财 `trends2` 的 `ndays>5` 回 `data:null`（实测）。 */
        const val TRENDS_MAX_DAYS = 5


        // R4 D-09 合并口径：请求端仍以 EM_RANK_MAX=500 为上界，但服务端 pz 实测可能被夹到 100
        // （11-28 实测 pz=400 与 pz=100 同字节；11-22 实测 5000 回 500 行 —— 两份记录矛盾）。
        // 所以 rank/constituents 走 `clistRows()` 按 PAGE_MAX=100 逐页取满，不足再 warn 留痕。
        const val EM_RANK_MAX = 500
        const val SINA_RANK_MAX = 100
        const val TDX_RANK_MAX = 400
        const val THS_RANK_MAX = 100

        /** 数据层返回的候选上限：只保证「符合条件 + 已按筛选主字段排序」，最终取前 N 由调用方决定。 */
        const val SCREEN_RETURN_MAX = 300

        /**
         * 板块的东财 secid：`90.` + code。code 自身**已带 BK 前缀**（如 `BK0475` → `90.BK0475`），
         * 不要再拼一次 "BK"。新浪兜底板块（`new_blhy` / `gn_hwqc`）没有东财 secid，返回 null。
         */
        fun boardSecid(code: String): String? = if (code.startsWith("BK")) "90.$code" else null

        /**
         * 默认磁盘缓存目录。Android 上 `java.io.tmpdir` 就是应用自己的 cacheDir，桌面 JVM 上是 /tmp，
         * 所以不用（也不能）从 data 层去碰 Context。不可写时自动退化成纯内存缓存。
         */
        fun defaultCacheDir(): File? = try {
            val tmp = System.getProperty("java.io.tmpdir")
            if (tmp.isNullOrBlank()) File("ceres-cache") else File(tmp, "ceres-cache")
        } catch (t: Throwable) {
            null
        }


        fun versionedCacheDir(): File? = defaultCacheDir()?.let { com.ceres.data.local.DiskScope.scoped(it) }
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** 每次缓存写入（含后台刷新完成）自增。UI 可 `collectAsState` 它来把"旧值先出"换成新值。 */
    private val ticks = MutableStateFlow(0L)
    val refreshTicks: StateFlow<Long> = ticks.asStateFlow()

    private val cache = RepoCache(
        cacheDir?.let { com.ceres.data.local.DiskScope.scoped(it) }, scope, quotaBytes = cacheQuotaBytes, onStored = { ticks.value = ticks.value + 1 })


    private class ClosedSessionMemo {
        private val map = HashMap<String, Pair<Long, Result<List<Quote>>>>()

        fun get(key: String, now: Long, ttlMs: Long): Result<List<Quote>>? = synchronized(map) {
            val e = map[key] ?: return null
            if (now - e.first < ttlMs) e.second else null.also { map.remove(key) }
        }

        fun clearAll() = synchronized(map) { map.clear() }

        fun put(key: String, at: Long, v: Result<List<Quote>>) = synchronized(map) {
            if (map.size >= 128) map.clear()   // 只用来省重复请求，容量上限可以粗暴
            map[key] = at to v
        }
    }

    private val closedMemo = ClosedSessionMemo()


    private object BoardTotalMemo {
        private val map = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
        /**
         * 15 分钟。**不是**对齐 `CacheKind.CONSTITUENTS`：那个 kind 是内存 15s / 磁盘 1d，
         * 中间没有 15 分钟这一档。这里选 15 分钟的理由是"成分股名单按季度调整"——总数在
         * 一次会话内几乎不会变，而 15s 会让热力图每轮都重算一遍（那正是这条旁路要避免的事）。
         * 与磁盘档 1d 相比取中间值，兼顾"换板块后立刻能看到新数"和"不重复买同一个响应里的字段"。
         */
        private const val TTL_MS = 15 * 60 * 1000L
        fun get(code: String, now: Long): Int? {
            val e = map[code] ?: return null
            if (now - e.first > TTL_MS) { map.remove(code); return null }
            return e.second
        }
        fun put(code: String, at: Long, total: Int) = synchronized(map) {
            if (map.size >= 128) map.clear()
            map[code] = at to total
        }
        fun clearAll() = synchronized(map) { map.clear() }
    }

    /**
     * 清掉收盘期薄记忆。
     *
     * 为什么需要它：`cacheClear()` 清的是 [cache]，而这层 60s 记忆**不在** [cache] 里
     * （它是 1.9.6 为"收盘期来回切页"加的旁路）。探针要测"真冷调用"时被它挡住过一次——
     * 看着 1ms 就返回了 10 条，其实一次网络都没走。设置页「清空缓存」也该顺手清它。
     */
    fun clearClosedMemo() {
        closedMemo.clearAll()
        // 总数旁路也是"旁路"，清缓存时必须一起清：否则「清空缓存」之后 still 拿着 15 分钟前的总数，

        BoardTotalMemo.clearAll()
    }

    init {
        // 内存预算按设备堆上限自动定（见 MemoryBudget 类注释），不写死 64MB
        com.ceres.data.perf.MemoryBudget.apply(cache)
    }


    /**
     * 把阻塞网络调用挪到 io 池（`os-net-*`）。
     *
     * 为什么必须在入口处切：`Em.httpGet` 是**阻塞**函数（HttpURLConnection），如果调用方
     * 恰好在主线程（Compose 的组合/测量阶段、或者 bench 在 runBlocking 里直接调），
     * 就会在主线程上等 100–500ms → 掉帧。1.6.0 的自检里就是这样抓到 `main` 在打网络的。
     *
     * 为什么用 withContext(ioDispatcher) 而不是每个私有函数都改：入口只有十几个，
     * 而私有函数有几十个；在入口切一次，内部所有阻塞调用就都在同一个 io 线程上串行完成，
     * 语义不变（同一请求链不该跨线程）。
     */
    private suspend fun <T> onIo(block: suspend () -> T): T =
        if (com.ceres.data.perf.Pools.on("net") || Thread.currentThread().name == "main") {
            kotlinx.coroutines.withContext(ioDispatcher) { block() }
        } else {
            kotlinx.coroutines.withContext(ioDispatcher) { block() }
        }

    // ------------------------------------------------------------------- cache

    /** 命中/未命中/命中率统计，给设置页（`命中 42 · 未命中 7 · 条目 31（…）`）、smoke 和日志看。 */
    /** 数据层内部：内存闸门/预取跳过判定需要缓存句柄（不进 `MarketRepository` 接口）。 */
    internal fun cacheLimits(): RepoCache = cache

    /** 数据层内部：key 是否已在缓存里（只读、不计命中）。 */
    internal fun cacheHas(key: String, kind: CacheKind): Boolean = cache.containsKey(key, kind)
    /** 作废一批 key 前缀（`refreshPage` 用）：返回作废条数（内存 + 磁盘）。 */
    internal fun invalidateCache(prefixes: List<String>): Int = cache.invalidatePrefix(prefixes)


    override fun cacheStats(): String = cache.stats()

    /** 失败冷却一行（诊断面板直读；见 [RepoCache.cooldownLine]）。 */
    fun cooldownLine(): String = cache.cooldownLine()

    // ---------------------------------------------------------------- 本地库（同步读，冷启动首帧）

    /** 本地库句柄：上层（HybridRepository）在详情成功后往里落盘，界面首帧从这里同步取。 */
    val localStore: com.ceres.data.local.LocalStore? get() = cache.local

    override fun cachedQuotes(secids: List<String>): List<Quote> = cache.local?.cachedQuotes(secids) ?: emptyList()

    override fun cachedDetail(secid: String): StockDetail? = cache.local?.cachedDetail(secid)

    override fun cachedTrends(secid: String, days: Int): List<TrendPoint> =
        cache.local?.cachedTrends(secid, days) ?: emptyList()

    override fun cachedTrendsMemory(secid: String, days: Int): List<TrendPoint> =
        cache.local?.cachedTrendsMemory(secid, days) ?: emptyList()

    override fun cachedBars(secid: String, klt: Int): List<Bar> = cache.local?.cachedBars(secid, klt) ?: emptyList()

    override fun cachedBonds(): List<com.ceres.data.bond.ConvertibleBond> =
        cache.local?.cachedBonds() ?: emptyList()

    /**
     * 清空内存 + 磁盘缓存（设置页"清空缓存"）。接口签名是 Unit，释放的字节数用 [cacheClearBytes] 拿。
     * 为什么不把接口改成返回 Long：那是 Lead 维护的契约，UI 已经在调 `cacheClear()`，改签名会波及别人的文件。
     */
    override fun cacheClear() {
        cache.clear()
    }

    /** 清空缓存并返回释放的磁盘字节数（设置页用来提示"已释放 1.2 GB"）。 */

    suspend fun seedBars(secid: String, klt: Int, limit: Int, bars: List<Bar>) {
        if (bars.isEmpty()) return
        runCatching { cache.seed("bars:$secid:$klt:$limit", CacheKind.BARS, CacheCodecs.bars, bars) }
    }

    /** 同上，分时：键与 `trends()` 一致，`cachedTrends(secid, days)` 立刻能读到。 */
    suspend fun seedTrends(secid: String, days: Int, points: List<TrendPoint>) {
        if (points.isEmpty()) return
        runCatching {
            cache.seed(
                com.ceres.data.local.TrendsKey.of(secid, days), CacheKind.TRENDS, CacheCodecs.trends, points,
            )
        }
    }

    fun cacheClearBytes(): Long = cache.clear()

    /** 运行期调整磁盘配额（设置页给档位：256 MB / 512 MB / 1 GB / 2 GB）。 */
    fun setCacheQuotaBytes(bytes: Long) = cache.setQuotaBytes(bytes)

    fun cacheQuotaBytes(): Long = cache.quotaBytes()

    /**
     * 契约化出口：UI 只认 [com.ceres.data.CacheAdmin]，不再 `as? EastmoneyRepository`。
     * 三个方法就是上面三个具体方法的转发，行为一字未改。
     */
    override val cacheAdmin: com.ceres.data.CacheAdmin? get() = object : com.ceres.data.CacheAdmin {
        override fun clearCache(): Long = cacheClearBytes()
        override fun quotaBytes(): Long = cacheQuotaBytes()
        override fun setQuotaBytes(bytes: Long) = setCacheQuotaBytes(bytes)
        override fun quotaIsAuto(): Boolean = cache.isQuotaAuto()
        override fun setQuotaAuto(on: Boolean) = cache.setQuotaAuto(on)
        // 这两行是设置页的只读读数。东财腿没有自己的预取队列（预取统一在 HybridRepository 的
        // PrefetchPlanner 里），所以这里如实写"—"，不拿 0 冒充。
        override fun memoryLine(): String {
            val c = cache.counters()
            val rss = com.ceres.data.perf.MemoryBudget.rssBytes()
            val target = com.ceres.data.perf.MemoryBudget.RSS_TARGET
            val pct = if (target == 0L) 0 else rss * 100 / target
            return "内存 RSS ${com.ceres.data.perf.MemoryBudget.fmt(rss)} / " +
                com.ceres.data.perf.MemoryBudget.fmt(target) + "（" + pct + "%）" +
                " · 缓存 ${com.ceres.data.perf.MemoryBudget.fmt(c.memBytes)}" +
                " · 预取队列 —（本腿无预取，见行情腿）"
        }
        override fun storageLine(): String = cache.storageLine()
    }

    /** 已用磁盘字节数（不含内存条目）。 */
    fun cacheDiskBytes(): Long = cache.diskUsageBytes()

    /**
     * 计数器快照：命中（内存/陈旧/磁盘）、未命中、single-flight 合并、网络次数与失败。
     * 通过 `MarketRepository.cacheCounters()` 契约暴露（ui 不再反射翻私有字段）。
     */
    override fun cacheCounters(): CacheCounters = cache.counters()

    override fun cacheSummaryLine(): String = cacheCounters().summary()

    override fun cacheDetailLine(): String {
        val c = cacheCounters()
        return c.summary() + " · 条目 " + c.entries +
            " · 已用 " + humanBytes(c.diskBytes) + " / 上限 " + humanBytes(c.quotaBytes) +
            " · 文件 " + c.diskFiles
    }

    private fun humanBytes(bytes: Long): String {
        val mb = bytes / 1048576.0
        return if (mb >= 1024) String.format(java.util.Locale.US, "%.2f GB", mb / 1024) else
            String.format(java.util.Locale.US, "%.1f MB", mb)
    }

    /** 缓存 + 数据源电路状态的诊断串。 */
    fun diagnostics(): String = cache.stats() + " " + EmCircuit.stats()

    // -------------------------------------------------------------- eastmoney

    /**
     * 东财 push2 家族的请求入口：熔断打开时直接返回 null，让调用方立刻走腾讯/新浪，
     * 不再为 4 个 host × 2 次重试空转（实测被 WAF 掐断时每一次都白等 0.5-1.5s）。
     */
    /**
     * [timeoutMs] 传 3000 的是行情路径：单个源最多等 3 秒，超时/失败立刻换下一个源。
     * 榜单/资讯这类可以慢慢来的路径保持默认（8s 连接 / 12s 读取）。
     */
    private fun emGet(hosts: List<String>, path: String, timeoutMs: Int = 0): Pair<String, String>? {
        if (EmCircuit.isOpen()) return null
        val r = Em.getFromHosts(hosts, path, timeoutMs = timeoutMs)
        if (r == null) EmCircuit.trip() else EmCircuit.noteSuccess()
        return r
    }

    // ------------------------------------------------------------------ quotes

    override suspend fun indices(): Result<List<Quote>> {
        val r = cache.get("indices", CacheKind.INDICES, CacheCodecs.quotes) { quotesUncached(INDEX_SECIDS) }
        // B-03：与 quotes() 同口径，归一化放在缓存外（老缓存里的指数量纲脏值也会被修正）。
        val out = r.normalized()
        (out as? Result.Ok)?.value?.let { resident.putQuotes(it, isIndex = true) }
        return out
    }

    /**
     * 批量行情。>50 只时按 50 一批**并行**取，每批独立缓存——自选列表里加减一只只重取那一批。
     * 输出顺序按调用方给的顺序。
     */
    @Suppress("UNCHECKED_CAST")
    override suspend fun quotes(secids: List<String>): Result<List<Quote>> {
        val ids = secids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) return Result.Err("quotes(): empty secid list")
        // 收盘期：先看 60s 薄记忆（见 closedMemo 注释），省掉"来回切页"的重复请求。
        val memoKey = "quotes:" + ids.joinToString(",")
        val memoNow = System.currentTimeMillis()
        val openNow = MarketClock.sessionState().isOpen
        if (!openNow) closedMemo.get(memoKey, memoNow, CLOSED_MEMO_TTL_MS)?.let { return it }
        if (ids.size <= QUOTE_CHUNK) {
            val r = cache.quoteRows(memoKey, CacheKind.QUOTES, !openNow) {
                quotesUncached(ids)
            }
            // 归一化放在缓存**外面**：这样老缓存里的脏口径（转债张/手、指数量纲）也会被修正，

            val out = r.normalized()
            (out as? Result.Ok)?.value?.let { resident.putQuotes(it) }
            if (!openNow && out is Result.Ok && out.value.none { it.stale }) closedMemo.put(memoKey, memoNow, out)
            return out
        }
        val chunks = ids.sorted().chunked(QUOTE_CHUNK)
        // 批量聚合（v1.9）：自选 30 只会切成多块并发，逐块打日志会把环形缓冲挤满，
        // 这里只记一条"块数/总耗时/失败块数"，明细仍在每次 HTTP 上（Em.httpGet 会记）。
        val batchStart = System.nanoTime()
        val parts = coroutineScope {
            chunks.map { c ->
                async(ioDispatcher) {
                    cache.quoteRows("quotes:" + c.joinToString(","), CacheKind.QUOTES, !openNow) {
                        quotesUncached(c)
                    }
                }
            }.awaitAll()
        }
        val bySecid = HashMap<String, Quote>(ids.size * 2)
        val errs = ArrayList<String>()
        for (r in parts) {
            val ok = (r as? Result.Ok<List<Quote>>)?.value
            if (ok != null) {
                for (q in ok) bySecid[q.secid] = q
            } else {
                errs.add((r as? Result.Err)?.message ?: "unknown")
            }
        }
        val ordered = ids.mapNotNull { bySecid[it] }
        if (com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.batch(
                com.ceres.data.diag.RuntimeLog.Kind.NET,
                "quotes(x${chunks.size}块)",
                chunks.size,
                (System.nanoTime() - batchStart) / 1_000_000,
                errs.size,
            )
        }
        if (ordered.isNotEmpty()) {
            val ok = Result.Ok(ordered)
            if (!openNow && ordered.none { it.stale }) closedMemo.put(memoKey, memoNow, ok)
            return ok
        }
        return Result.Err("quotes failed: " + errs.joinToString("; "))
    }

    /**
     * `quotes()` 是"尽力而为"的批量接口：源认不出的 secid 会被剔除而不是报错。
     * 但静默剔除会让自选里"少一只"变成玄学（2026-11-22 核对时北交所/港股/美股就是这么消失的），
     * 所以每个返回点都记一条日志；对外契约不变（仍只返回拿到的那些）。
     */
    private fun logMissingQuotes(ids: List<String>, got: List<Quote>) {
        if (!com.ceres.data.diag.RuntimeLog.enabled) return
        if (got.size >= ids.size) return
        val have = got.mapTo(HashSet(got.size)) { it.secid }
        val miss = ids.filter { it !in have }
        if (miss.isNotEmpty()) {
            com.ceres.data.diag.RuntimeLog.warn("quotes", "无法映射/未返回 secid=" + miss.joinToString(","))
        }
    }

    /**
     * 一个源符号对应多个 secid 时，把一行行情**摊开**成多行。
     *
     * 为什么需要：腾讯/新浪的符号空间比东财 secid 空间小 —— `100.NDX` 与 `105.IXIC` 都是
     * `usIXIC`，`100.SPX` 与 `105.INX` 都是 `usINX`（东财 `100.*` 是大盘卡写法，`105.*` 是市场号）。
     * 而所有腿内部都是 `Map<符号, secid>`，**一个符号只能绑一个 secid**，于是同批里另一只手
     * 要么静默消失（腾讯腿旧写法），要么被挤成一条脏行（2026-11-23 实测：6 只混批只回 1 条、
     * 且 `price=0.0 pct=-100.0`）。与其在每条腿里各写一套"别名展开"，不如在这里按
     * `codeOf`（secid → 源符号）反查：一行回来了，所有映射到同一符号的 secid 都该拿到它。
     *
     * 只在**同一个符号**内摊开，不跨符号乱配：`codeOf` 里查不到的行原样丢弃（那是本腿不该管的标的）。
     */
    private fun fanOut(rows: List<Quote>, ids: List<String>, codeOf: Map<String, String>): Map<String, Quote> {
        if (rows.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Quote>(rows.size)
        for (r in rows) {
            val code = codeOf[r.secid] ?: continue
            for (id in ids) {
                if (codeOf[id] != code) continue
                out[id] = if (id == r.secid) r else r.copy(secid = id, code = id.substringAfter('.'))
            }
        }
        return out
    }


    suspend fun forceQuotes(ids: List<String>): Result<List<Quote>> = quotesUncached(ids)

    /** 手动刷新用：跳过缓存取 K 线（配合 [forceQuotes]）。 */
    suspend fun forceBars(secid: String, klt: Int, n: Int): Result<List<Bar>> = barsUncached(secid, klt, n)


    suspend fun forceTrends(secid: String, days: Int): Result<List<TrendPoint>> =
        trendsUncached(secid, days.coerceIn(1, 5))

    private suspend fun quotesUncached(ids: List<String>): Result<List<Quote>> {

        val notes = ArrayList<String>()
        // 混市场批次里"已拿到一部分"的暂存（A 股腿与港美腿不会互相覆盖）
        val partial = LinkedHashMap<String, Quote>()


        //    实测 20 只 89ms、按入参顺序（lead 2026-11-23 真 Key）；TDX 是另一条传输（80 只/105ms 无配额），
        //    所以这里只抢"HTTP 腿的第一位"，不改 TDX 的地位。

        if (HithinkClient.usable()) {
            val stockIds = ids.filter { isPlainAShare(it) }
            val indexIds = ids.filter { isShanghaiShenzhenIndex(it) }
            val got = LinkedHashMap<String, Quote>()
            if (stockIds.isNotEmpty()) {
                when (val r = HithinkClient.snapshot(HithinkClient.key(), stockIds)) {
                    is Result.Ok -> {
                        var noName = 0
                        for (q in r.value) {
                            val filled = withHithinkName(q)
                            if (filled == null) noName++ else got[filled.secid] = filled
                        }
                        // 名字补不上就**丢掉这一行**：竞速闸门 validate() 把 name 空判脏，
                        // 硬塞进去只会白耗配额（见 HithinkNames 的 KDoc）。
                        if (noName > 0) notes.add("hithink 有 $noName 只补不到中文名（本地代码表未命中），已丢弃")
                    }
                    is Result.Err -> notes.add("hithink snapshot: " + r.message)
                }
            }
            if (indexIds.isNotEmpty()) {
                when (val r = HithinkClient.indexSnapshot(HithinkClient.key(), indexIds)) {
                    is Result.Ok -> {
                        // B-11（2026-12-23）：指数分支以前直接 `got[q.secid] = q`，没走 `withHithinkName`，
                        // 于是 `1.000001` 带着 `name=""` 走出函数（`Quote.name` 是必填字段，UI 会渲染成空行，
                        // 且 `complete` 对指数放行会让它早退成最终结果）。个股分支的处理照抄：
                        // 名字补不上就丢掉这一行并留痕，绝不把空名行交给上层。
                        var noName = 0
                        for (q0 in r.value) {
                            val q = withHithinkName(q0)
                            if (q == null || q.name.isBlank()) noName++ else got[q.secid] = q
                        }
                        if (noName > 0) notes.add("hithink 指数有 $noName 只补不到中文名，已丢弃")
                    }
                    is Result.Err -> notes.add("hithink indexSnapshot: " + r.message)
                }
            }
            if (got.isNotEmpty()) {
                partial.putAll(got)
                // 早退的条件不是"每只都有行"，而是"每只的行带得住关键指标"。
                //
                // 同花顺快照只给 价格/成交量/成交额/开高低/昨收（文档 `prices.md` 的字段表就这么多），
                // `quoteOf()` 里 换手率/PE/PB/总市值/流通市值 全写死 0，涨跌停与振幅压根没有。
                // 于是"每只都有行"照样会让个股页「关键指标」卡只剩「股息率」一格

                // 「很多时候关键指标只显示了股息率」，就是这条早退造成的：
                // 配了 Key 之后同花顺永远赢，东财 `ulist.np`（带 f9/f23/f20/f21/f8/f7）那条腿**从没被调用**。
                //
                // 指数不受影响（它们不显示这几格），所以指数行只要求"有行"。
                val complete = ids.all { id ->
                    val q = got[id] ?: return@all false
                    // B-11：名字是必填字段 —— 空名行不许拿"指数不看估值列"的豁免早退出去。
                    q.name.isNotBlank() && (q.marketCap > 0.0 || !isPlainAShare(id))
                }
                if (complete) return Result.Ok(ids.mapNotNull { got[it] })
                notes.add("hithink 快照缺估值列（市值/换手/涨跌停），继续问更全的腿")
            }
        }

        // 1) eastmoney batch
        val em = emGet(Em.QUOTE_HOSTS, Em.quotesPath(ids), QUOTE_SOURCE_TIMEOUT_MS)
        if (em != null) {
            val rows = Em.diffRows(Json.tryParse(em.second))
            // **这里没有"行数够不够"的闸**（2026-11-28 移走，见下）。
            //
            // 原来的写法是 `if (rows.size in 1 until 3000) notes.add("疑似被截断，按不可用处理")`，
            // 但那道闸是为**涨跌家数**（clist `pz=6000` 会被服务端夹到 100 行 → 「100 涨 0 跌」）设的，
            // 被误装在报价路径上：`quotesUncached` 一次最多问 [QUOTE_CHUNK]=50 只（实测 50 只回 43 行），
            // 阈值 3000 **恒真** → 东财报价腿每次都自判不可用，白让给腾讯/新浪；`indices()`（8 只）同样误伤。
            //
            // 报价路径的正确判据是"**回的行能不能对上我问的票**"，不是"行数够不够一个市场"：
            // 缺几只走下面 `partial`/后续腿补齐（部分 ≠ 全部，但 43/50 也不是"这条腿坏了"）。
            if (rows.isNotEmpty()) {
                val bySecid = HashMap<String, Quote>(rows.size)
                for (r in rows) {
                    val q = Em.rowToQuote(r)
                    bySecid[q.secid] = q
                }
                // keep the caller's order, drop rows we did not ask for
                val ordered = ids.mapNotNull { bySecid[it] }
                if (ordered.isNotEmpty()) {
                    // 少给几只就在日志里写明是哪几只（`logMissingQuotes`），**不**因此放弃这条腿：
                    // 放弃的代价是整批改走腾讯/新浪（多一次往返），而"少 7 只"本来就该由缺项机制说清。
                    logMissingQuotes(ids, ordered)
                    return Result.Ok(ordered)
                }
                // eastmoney answered but with different secids (shouldn't happen) -> fall through
                notes.add("eastmoney rows did not match requested secids")
            } else {
                notes.add("eastmoney ulist.np returned no rows")
            }
        } else {
            notes.add(if (EmCircuit.isOpen()) "eastmoney push2 unreachable (circuit open)" else noteOf("eastmoney push2"))
        }

        // 2) tencent (GBK)
        val codeToSecid = LinkedHashMap<String, String>()
        // 代码冲突只能留一个 secid：`100.NDX` 与 `105.IXIC` 都映射到腾讯 `usIXIC`、
        // `100.SPX` 与 `105.INX` 都映射到 `usINX`（东财 100.* 是"大盘卡"写法，105.* 是它自己的市场号）。
        // 以前这里是 `codeToSecid[it] = id` 无条件覆盖，于是同批里另一只手被**静默丢掉**
        // （2026-11-23 实测：quotes([100.NDX,105.IXIC,…]) 只回 8 只里的 7 只，缺的正是 100.NDX）。
        // 现在先到先得，被挤掉的交给后面新浪腿——宁多一次请求，不要"少一只还不说"。
        val tencentCodeOf = LinkedHashMap<String, String>(ids.size)
        for (id in ids) {
            val code = Em.toTencentCode(id) ?: continue
            tencentCodeOf[id] = code
            val prev = codeToSecid.putIfAbsent(code, id)
            if (prev != null && prev != id && com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.warn("quotes", "腾讯代码冲突：$prev 与 $id 都是 $code，本腿只认 $prev，$id 留给新浪腿")
            }
        }
        if (codeToSecid.isNotEmpty()) {
            val body = Em.httpGet(
                Tencent.quoteUrl(codeToSecid.keys.toList()), "http://gu.qq.com/", Tencent.GBK,
                QUOTE_SOURCE_TIMEOUT_MS,
                // 令牌按符号数记账（腾讯这条一次可塞几十个代码）
                cost = codeToSecid.size,
            )
            if (body != null) {
                val list = Tencent.parseQuotes(body, codeToSecid)
                if (list.isNotEmpty()) {
                    // 一个符号 → 多个 secid 的摊开（见 fanOut 的 KDoc）
                    val bySecid = fanOut(list, ids, tencentCodeOf)
                    val ordered = ids.mapNotNull { bySecid[it] }
                    // 只有**全中**才提前收工；只拿到一部分就先存进 partial，让港美批量/新浪腿补齐，
                    // 否则"8 只里的 7 只"会被当成成功返回（审计 §十"取样当全量"的同一类病）。
                    if (ordered.size == ids.size) {
                        logMissingQuotes(ids, ordered)
                        return Result.Ok(ordered)
                    }
                    partial.putAll(bySecid)
                    notes.add("tencent covered " + ordered.size + "/" + ids.size)
                } else {
                    notes.add("tencent returned no rows")
                }
            } else {
                notes.add(noteOf("tencent"))
            }
        } else {
            notes.add("no tencent mapping for ${ids.joinToString(",")}")
        }

        // 2.5) 港股/美股：新浪批量（港 25 列、美 38 列，与 A 股布局完全不同，必须走自己的解析器）
        // 放在腾讯之后：腾讯 80–96ms 更快；但腾讯对港美不给 PE/52 周，且被限流时这里是唯一可用腿。
        val usHk = ids.filter { SinaUsHkBatch.supports(it) }
        if (usHk.isNotEmpty()) {
            when (val r = SinaUsHkBatch.quotes(usHk)) {
                is Result.Ok -> {
                    val sinaUsCodeOf = LinkedHashMap<String, String>(usHk.size)
                    for (id in usHk) SinaUsHkBatch.symbolOf(id)?.let { sinaUsCodeOf[id] = it }
                    val bySecid = fanOut(r.value, ids, sinaUsCodeOf)
                    val covered = ids.mapNotNull { bySecid[it] }
                    if (covered.size == ids.size) {
                        logMissingQuotes(ids, covered)
                        return Result.Ok(covered)
                    }
                    // 混市场批次（A 股 + 港美）只拿到一部分：先记住，交给后面几条腿补齐
                    notes.add("sina-us-hk covered " + covered.size + "/" + ids.size)
                    partial.putAll(bySecid)
                }
                is Result.Err -> notes.add("sina-us-hk: " + r.message.take(80))
            }
        }

        // 3) sina (GBK, needs Referer)
        val sinaMap = LinkedHashMap<String, String>()
        for (id in ids) Em.toSinaCode(id)?.let { sinaMap[it] = id }
        if (sinaMap.isNotEmpty()) {
            val body = Em.httpGet(
                Sina.quoteUrl(sinaMap.keys.toList()), Sina.REFERER, Sina.GBK, QUOTE_SOURCE_TIMEOUT_MS,
                cost = sinaMap.size,
            )
            if (body != null) {
                val list = Sina.parseQuotes(body, sinaMap)
                if (list.isNotEmpty()) {
                    val bySecid = list.associateBy { it.secid }
                    val ordered = ids.mapNotNull { bySecid[it] }
                    logMissingQuotes(ids, ordered)
                    return Result.Ok(ordered)
                }
                notes.add("sina returned no rows")
            } else {
                notes.add(noteOf("sina"))
            }
        }

        // 4) 同花顺 realhead：一只一个请求，只在少量代码时值得试
        if (ids.size <= 3) {
            val got = ArrayList<Quote>(ids.size)
            for (id in ids) {
                val code = Ths.code(id) ?: continue
                val q = Ths.parseHead(Em.httpGet(Ths.headUrl(code), Ths.REFERER), id)
                if (q != null) got.add(q)
            }
            if (got.isNotEmpty()) {
                val bySecid = got.associateBy { it.secid }
                return Result.Ok(ids.mapNotNull { bySecid[it] })
            }
            notes.add("10jqka realhead gave nothing")
        }

        if (partial.isNotEmpty()) {
            val ordered = ids.mapNotNull { partial[it] }
            if (ordered.isNotEmpty()) {
                logMissingQuotes(ids, ordered)
                return Result.Ok(ordered)
            }
        }

        return Result.Err(noSourceReached("quotes", notes))
    }

    /** One symbol with the extra fields ulist.np does not carry (涨停/跌停, 总股本). */
    private fun snapshot(secid: String): Quote? {
        val em = emGet(Em.QUOTE_HOSTS, Em.snapshotPath(secid))
        if (em != null) {
            val d = Json.tryParse(em.second)?.child("data")
            if (d != null && d.str("f57").isNotEmpty()) {
                val q = Em.snapshotToQuote(d)
                if (q.price > 0.0) return q
            }
        }
        // fallback: batch endpoint (no limit prices) or tencent (which does carry 涨停/跌停)
        val code = Em.toTencentCode(secid)
        if (code != null) {
            val body = Em.httpGet(Tencent.quoteUrl(listOf(code)), "http://gu.qq.com/", Tencent.GBK)
            if (body != null) {
                val list = Tencent.parseQuotes(body, mapOf(code to secid))
                if (list.isNotEmpty()) return list[0]
            }
        }
        val sinaCode = Em.toSinaCode(secid)
        if (sinaCode != null) {
            val body = Em.httpGet(Sina.quoteUrl(listOf(sinaCode)), Sina.REFERER, Sina.GBK)
            if (body != null) {
                val list = Sina.parseQuotes(body, mapOf(sinaCode to secid))
                if (list.isNotEmpty()) return list[0]
            }
        }
        val thsCode = Ths.code(secid)
        if (thsCode != null) {
            return Ths.parseHead(Em.httpGet(Ths.headUrl(thsCode), Ths.REFERER), secid)
        }
        return null
    }

    // ------------------------------------------------------------------ search

    override suspend fun search(keyword: String, scope: SearchScope): Result<List<SearchHit>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return Result.Ok(emptyList())

        // 这样 single-flight 与缓存才能真正合并掉重复网络请求。
        // scope 也是 key 的一部分：否则先在"全部"下搜一次，切到 A 股模式会直接命中那份跨市场的缓存。
        val key = "search:" + scope.name + ":" + kw.lowercase().filterNot { it.isWhitespace() }
        val r = cache.get(key, CacheKind.SEARCH, CacheCodecs.hits) { searchUncached(kw) }
        // 过滤放在缓存**之后**：同一份源结果可以被不同 scope 复用，没必要为每个 scope 各打一次网络。
        return when (r) {
            is Result.Ok -> Result.Ok(scope.filter(r.value))
            is Result.Err -> r
        }
    }


    private suspend fun searchUncached(kw: String): Result<List<SearchHit>> = coroutineScope {
        val notes = java.util.Collections.synchronizedList(ArrayList<String>())

        val emJob = async(ioDispatcher) {
            val body = Em.httpGet(Em.HOST_SEARCH + Em.searchPath(kw, 20))
            if (body == null) {
                notes.add(noteOf("eastmoney suggest"))
                emptyList()
            } else {
                val hits = Em.suggestToHits(Json.tryParse(body))
                if (hits.isEmpty()) notes.add("eastmoney suggest empty")
                hits
            }
        }
        val txJob = async(ioDispatcher) {
            val body = Em.httpGet(Tencent.searchUrl(kw), "https://gu.qq.com/", Tencent.GBK)
            if (body == null) {
                notes.add(noteOf("tencent smartbox"))
                emptyList()
            } else {
                val hits = Tencent.parseSearch(body)
                if (hits.isEmpty()) notes.add("tencent smartbox empty")
                hits
            }
        }

        val em = emJob.await()
        val tx = txJob.await()
        // 按 secid 去重：两个源返回同一只票是常态，东财那条的 market/pinyin 更准，放前面胜出
        val merged = LinkedHashMap<String, SearchHit>()
        // 完整标的输入（`113050`、`105.AAPL`）**建议接口根本不认**：东财 suggest 只做名称/简称匹配，


        for (h in exactHits(kw)) merged.putIfAbsent(h.secid, h)
        for (h in em) merged.putIfAbsent(h.secid, h)
        for (h in tx) merged.putIfAbsent(h.secid, h)
        if (merged.isEmpty()) Result.Err("search failed: " + notes.joinToString("; "))
        else Result.Ok(merged.values.toList())
    }


    private suspend fun exactHits(kw: String): List<SearchHit> {
        if (!SearchScope.looksExact(kw)) return emptyList()
        val ids = if (kw.contains('.')) listOf(kw.trim()) else listOf("1.$kw", "0.$kw")
        val r = quotes(ids)
        val list = (r as? Result.Ok)?.value.orEmpty()
        return list.filter { it.name.isNotBlank() && it.price > 0.0 }
            .map { SearchHit(secid = it.secid, code = it.code, name = it.name, market = Markets.marketOf(it.secid).label) }
    }

    /**
     * 个股公告风险档：巨潮法定披露 + [RepoCache] 落盘。
     *
     * ## 为什么只有一条腿
     * 公告只有巨潮一个法定披露渠道。东财公告对科创板/北交所常缺条且没有类型过滤，
     * 拿它当第二腿会引入"同一只票两套公告集"的不一致 —— 所以这里不套 `run()` 腿矩阵。
     *
     * ## 为什么失败也返回 `Ok`
     * 调用方（短线档否决、`ScreenFilter.risk`）要按同一套三态判据处理"没查到"，
     * 如果这里 `Err`，每个调用点都要各写一遍 catch 再自己决定算不算否决 ——
     * 那正是 1.9.34"短线档与池子各写一套刻度"的翻版。所以取不到公告 → `Ok(UNKNOWN + note)`。
     *
     * ## 缓存
     * 内存 15 分钟（公告一天出几条，一屏最多查 24 只）、磁盘 1 天（公告是历史事实）。
     * 键带 `code` 而不是 `secid`：巨潮只认 6 位代码，`1.600519` 与 `0.000001` 前缀进不了 key。
     */
    override suspend fun announceRisk(secid: String, days: Int): Result<com.ceres.data.risk.AnnounceRisk> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Ok(com.ceres.data.risk.AnnouncePolicy.unavailable("公告风险：secid 为空"))
        if (com.ceres.data.Markets.kindOf(id) == com.ceres.data.SecurityKind.INDEX) {
            return Result.Ok(com.ceres.data.risk.AnnouncePolicy.unavailable("价格指数没有公告"))
        }
        if (com.ceres.data.MarketMode.of(id) != com.ceres.data.MarketMode.CN) {
            return Result.Ok(
                com.ceres.data.risk.AnnouncePolicy.unavailable("公告风险只覆盖 A 股（$id 由港美数据层回答）")
            )
        }
        val code = id.substringAfter('.').take(6)
        if (code.length != 6) {
            return Result.Ok(com.ceres.data.risk.AnnouncePolicy.unavailable("公告风险：代码不合法 $id"))
        }
        val span = days.coerceIn(1, 30)
        // 注意 `RepoCache.get<T>` 的 `T` 是"值"，它的 `fetch` 要返回 `Result<T>`——
        // 写成 `Result<AnnounceRisk>` 会让 T 推成 Result 自己（Result 与 Result.Ok 嵌套）。
        return cache.get("ar:$code:$span", CacheKind.ANNOUNCE_RISK, CacheCodecs.announceRisk) {
            withContext(ioDispatcher) {
                // 用 MarketClock 而不是另写一份 SimpleDateFormat：时区与格式只许有一处
                val to = com.ceres.data.clock.MarketClock.todayKey()
                val from = com.ceres.data.clock.MarketClock.daysAgoKey(span)
                when (val r = com.ceres.data.axdata.CninfoSource.announcements(code, from, to, pageSize = 30)) {
                    // 查到 0 条 = 这几日确实没发公告（正常事实）→ classify 给 CLEAN
                    is Result.Ok -> {
                        val risk = com.ceres.data.risk.AnnouncePolicy.classify(r.value.map { it.title })
                        Result.Ok(
                            if (r.value.isEmpty()) {
                                // 空列表时 classify 会判 UNKNOWN（它的口径是"没有材料就不下结论"），
                                // 但这里**已经查成功**了，所以要改写成"查过、干净、附查询窗口"
                                risk.copy(
                                    level = com.ceres.data.RiskLevel.CLEAN,
                                    note = "近 $span 日（$from~$to）没有公告",
                                    scanned = 0,
                                )
                            } else {
                                risk
                            }
                        )
                    }
                    // 没查成功 ≠ 没有风险：fail-closed，标 UNKNOWN 并把原因带出去
                    is Result.Err -> Result.Ok(
                        com.ceres.data.risk.AnnouncePolicy.unavailable("公告取不到（${r.message}），按未核验处理")
                    )
                }
            }
        }
    }

    /** 股吧人气榜 (no key): emappdata returns ranks only, so names come from a follow-up batch quote. */
    override suspend fun hotSearch(): Result<List<SearchHit>> =
        cache.get("hot", CacheKind.HOT, CacheCodecs.hits) { hotSearchUncached() }

    private suspend fun hotSearchUncached(): Result<List<SearchHit>> {
        val body = Em.httpPostJson(
            Em.HOST_RANK_HOT + "/stockrank/getAllCurrentList",
            "{\"appId\":\"appId01\",\"globalId\":\"786e4c21-70dc-435a-93bb-38\",\"marketType\":\"\",\"pageNo\":1,\"pageSize\":20}",
            "https://guba.eastmoney.com/"
        )
        var secids = emptyList<String>()
        if (body != null) {
            val rows = Json.tryParse(body)?.child("data")?.asArray() ?: emptyList()
            secids = rows.mapNotNull { r ->
                val sc = r.str("sc")            // "SH601398" / "SZ002579"
                if (sc.length < 8) null
                else (if (sc.startsWith("SH")) "1." else "0.") + sc.substring(2)
            }
        }
        if (secids.isEmpty()) {
            // fallback: today's most active A-shares are a decent "hot" proxy
            val r = rank(RankKind.AMOUNT, 20)
            val rows = r.orNull() ?: return Result.Err("hotSearch failed: " + r.reason())
            return Result.Ok(
                rows.map { SearchHit(it.secid, it.code, it.name, if (it.secid.startsWith("1.")) "沪A" else "深A") }
            )
        }
        val resolved = quotes(secids).orNull()
        if (resolved != null && resolved.isNotEmpty()) {
            return Result.Ok(
                resolved.map {
                    SearchHit(
                        secid = it.secid, code = it.code, name = it.name,
                        market = if (it.secid.startsWith("1.")) "沪A" else "深A"
                    )
                }
            )
        }
        // names unavailable (quotes blocked): still return the ranking so the screen can show codes
        return Result.Ok(secids.map { SearchHit(it, it.substringAfter('.'), "", "人气榜") })
    }

    // ------------------------------------------------------------------ trends

    override suspend fun trends(secid: String, days: Int): Result<List<TrendPoint>> {
        // 多日分时最多 5 天：东财 `trends2` 的 `ndays>5` 直接回 `data:null`（实测 1/5 正常，6 就空）。
        // 夹到 5 而不是让调用方拿着 7 天去撞空响应——那样界面只会说"分时不可用"，看不出是"要多了"。
        val asked = if (days <= 0) 1 else days
        val d = asked.coerceAtMost(TRENDS_MAX_DAYS)
        if (asked > TRENDS_MAX_DAYS) {
            com.ceres.data.diag.RuntimeLog.warn(
                "trends", "$secid 请求 $asked 天，已夹到 $TRENDS_MAX_DAYS 天（接口上限）"
            )
        }
        // 数据集级并发闸（v1.9.9）：逐只取数的路径最多 4 路（实测 x4 是甜点，x8 只快 3.7% 但失败率翻倍）。
        return com.ceres.data.gate.ConcurrencyGate.withDataset("trends") {
            // 键带日期：分时缓存跨天保留，不标日期就会把昨天的整日当成今天（见 TrendsKey 的 KDoc）
            cache.get(com.ceres.data.local.TrendsKey.of(secid, d), CacheKind.TRENDS, CacheCodecs.trends) {
                trendsUncached(secid, d)
            }
        }
    }


    override suspend fun trendsLive(secid: String, days: Int): Result<List<TrendPoint>> {
        val d = (if (days <= 0) 1 else days).coerceAtMost(TRENDS_MAX_DAYS)
        return com.ceres.data.gate.ConcurrencyGate.withDataset("trends") {
            cache.getStrict(com.ceres.data.local.TrendsKey.of(secid, d), CacheKind.TRENDS, CacheCodecs.trends) {
                trendsUncached(secid, d)
            }
        }
    }

    private fun trendsUncached(secid: String, d: Int): Result<List<TrendPoint>> {
        val notes = ArrayList<String>()

        // 2026-12-31：A 股分时闸门（只 days==1；港美不接闸，记 P2）。
        // 过闸 → 首点 day 空则补「该场交易日」（缓存入库有日期身份）；不过闸 → 记 notes 继续下一腿。
        fun gate(points: List<TrendPoint>): List<TrendPoint>? {
            if (d != 1) return points
            val head = secid.substringBefore('.')
            if (head != "0" && head != "1") return points
            val why = com.ceres.data.local.TrendsCompleteness.checkTrends(
                points, com.ceres.data.clock.MarketClock.ClockMarket.CN, 1,
            )
            if (why != null) {
                notes.add("gate: $why")
                return null
            }
            if (points.first().day.isBlank()) {
                val day = com.ceres.data.clock.MarketClock.sessionTradingDay(com.ceres.data.clock.MarketClock.ClockMarket.CN)
                return points.mapIndexed { i, p -> if (i == 0) p.copy(day = day) else p }
            }
            return points
        }

        val em = emGet(Em.QUOTE_HOSTS, Em.trendsPath(secid, d))
        if (em != null) {
            val points = Em.trendsToPoints(Json.tryParse(em.second), d)

            // `push2` 那台前端的 `trends2` 对 `ndays=5` 照收、但只回**当天**（实测 A 股 186 点、
            // 全在同一日期；`push2his` 同一 URL 回 1147 点 / 5 个日期）。以前这里只判"非空"，
            // 于是 600519 的五日图永远只有今天一天，而图上还标「多日」——
            // 更糟的是它被写进了 `CacheKind.TRENDS`，热路径上一直吐同一份。
            // 判据：多日档里出现的日期数必须 >= 2，否则当这条腿没拿到（继续往下走腾讯）。
            val daysSeen = if (d > 1) points.map { it.time.take(5) }.distinct().size else 1
            if (multiDayAccept(d, points)) {
                if (d != 1) return Result.Ok(points)
                val gated = gate(points)
                if (gated != null) return Result.Ok(gated)
            } else if (points.isNotEmpty()) {
                notes.add("eastmoney trends2 只给了 $daysSeen 天（ndays=$d）")
                // 单日结果在**多日档**里是残缺品：不写缓存，直接丢，别让它盖住腾讯的 5 天，
                // 也别让下一次同一个请求命中这份"看起来成功"的错值。
            } else {
                notes.add("eastmoney trends2 empty")
            }
        } else {
            notes.add(noteOf("eastmoney trends2"))
        }

        if (d == 1) {
            val code = Em.toTencentCode(secid)
            if (code != null) {
                // 港/美的分时行格式与 A 股不同（量是**股**、美股还缺成交额），必须分开解析，
                // 套 A 股 parser 会把均价算成 1/100（港股 341 → 3.41）。见各 parser 的 KDoc。
                val isHk = code.startsWith("hk")
                val isUs = code.startsWith("us")
                val url = if (isUs) Tencent.usMinuteUrl(code) else Tencent.minuteUrl(code)
                val body = Tencent.ifzqGet(url)
                if (body != null) {
                    val root = Json.tryParse(body)
                    val points = when {
                        isUs -> Tencent.parseUsMinute(root, code)
                        isHk -> Tencent.parseHkMinute(root, code)
                        else -> Tencent.parseMinute(root, code)
                    }
                    if (points.isNotEmpty()) {
                        val gated = gate(points)
                        if (gated != null) return Result.Ok(gated)
                    } else {
                        notes.add(
                            when {
                                isUs -> "tencent usMinute empty"
                                isHk -> "tencent hk minute empty"
                                else -> "tencent minute empty"
                            },
                        )
                    }
                } else {
                    notes.add(noteOf("tencent minute"))
                }
            }
            val thsCode = Ths.code(secid)
            if (thsCode != null) {
                val points = Ths.parseMinute(Em.httpGet(Ths.timeUrl(thsCode), Ths.REFERER))
                if (points.isNotEmpty()) {
                    val gated = gate(points)
                    if (gated != null) return Result.Ok(gated)
                } else {
                    notes.add("10jqka time empty")
                }
            }
        } else {

            // `appstock/app/day/query?code=sh600519&days=5`——实测 200、每 1 分钟一个点、
            // 每天一个 {date, data[]} 对象，正好拼成"多日分时"。这就是"切换周期不用等"的关键：
            // 5 日分时一次请求 ≈ 200 ms，比逐日打 5 次 1 日分时省 4 次往返。
            val code = Em.toTencentCode(secid)
            if (code != null) {
                val body = Tencent.ifzqGet(Tencent.dayQueryUrl(code, d))
                if (body != null) {
                    val points = Tencent.parseDayMinutes(body.let { Json.tryParse(it) }, code, d)
                    if (points.isNotEmpty()) return Result.Ok(points)
                    notes.add("tencent day/query empty")
                } else {
                    notes.add("tencent day/query unreachable")
                }
            }
        }
        return Result.Err(noSourceReached("trends($secid)", notes))
    }


    internal fun multiDayAccept(days: Int, points: List<TrendPoint>): Boolean {
        if (points.isEmpty()) return false
        if (days <= 1) return true
        return points.map { it.time.take(5) }.distinct().size >= 2
    }

    // -------------------------------------------------------------------- bars

    override suspend fun bars(secid: String, klt: Int, limit: Int): Result<List<Bar>> {
        val n = if (limit <= 0) 120 else limit
        val kind = if (klt >= 101) CacheKind.BARS else CacheKind.BARS_MIN
        val key = "bars:$secid:$klt:$n"
        // 日线类走「末根够新就直接用本地、缺的只补尾巴」：历史日 K 是追加式数据，

        return com.ceres.data.gate.ConcurrencyGate.withDataset("bars") {
            // 只对 **A 股** 走日线增量。港美/期货的 K 线由 `GlobalRepository`/`UsIndexSource` 提供，
            // 它们不认 `BarsFreshness` 那套"结算日 + 复权基准"判据（美股按美东结算、港股半日市、
            // 期货按夜盘），照 A 股判据判出来永远是 `APPEND`/`FULL_RELOAD` → 每次都补一次
            // `barsUncached`，于是"第二次起应该命中缓存"实测却是 `[2,2,2]`（Lead UsIndexBarsProbe 6 项红）。
            // 这里直接跳过增量，交给 `cache.get` 的 `CacheKind.BARS`（内存 1h）：第二次起零网络。
            val cnSecid = secid.substringBefore('.').toIntOrNull()?.let { it < 100 } ?: true
            if (klt >= 101 && cnSecid) barsIncremental(secid, klt, n, key, kind)?.let { return@withDataset it }
            cache.get(key, kind, CacheCodecs.bars) { barsUncached(secid, klt, n) }
        }
    }


    private suspend fun barsIncremental(
        secid: String,
        klt: Int,
        n: Int,
        key: String,
        kind: CacheKind,
    ): Result<List<Bar>>? {
        val cached = cache.peek(key, kind, CacheCodecs.bars)
        if (cached.isNullOrEmpty()) return null
        // 东财 kline 取的是 fqt=1（前复权），BarsFreshness 的 adjust 只用于"口径是否一致"的判断。

        // 数学上确定，不靠 0.5% 阈值猜。但因子查询是 socket（1.2s、1 req/s），绝不能在这里等：
        // 有缓存就用，没有就先传 null 走重叠比价，同时丢一次后台补水——**下一轮判定**才用得上。
        val lastDash = com.ceres.data.local.BarsGate.dayOf(cached.last().date)
            .takeIf { it > 0 }?.let { com.ceres.data.local.BarsGate.dateOf(it) }
        val rebaseSignal = com.ceres.data.local.FactorSignal.signalOrNull(secid, lastDash)
        if (rebaseSignal == null) com.ceres.data.local.FactorSignal.prefetchAsync(secid)
        val decision = BarsGate.judgeFromLastBar(
            period = klt,
            lastBarDate = cached.last().date,
            adjust = BarsGate.ADJUST_QFQ,
            clock = MarketClock.now(),
            overlapMismatchPct = rebaseSignal,
        )
        when (decision.action) {
            BarsFreshness.Action.UP_TO_DATE, BarsFreshness.Action.NOT_APPLICABLE ->
                if (decision.upToDateOrNA) return Result.Ok(cached)
            BarsFreshness.Action.FULL_RELOAD -> return null
            // HTTP 腿不用本地库因子表（它没有 raw pack），FETCH_FACTORS 对它是"已最新"：
            // 分支必须显式写出，否则新增枚举时 here 会编译不过 —— 这是故意的，不写 else。
            BarsFreshness.Action.FETCH_FACTORS, BarsFreshness.Action.APPEND -> Unit
        }
        val tail = decision.fetchBars.coerceIn(5, n)
        val fresh = barsUncached(secid, klt, tail)
        val got = (fresh as? Result.Ok)?.value
        if (got.isNullOrEmpty()) return Result.Ok(cached)
        val firstNew = normalizeDay(got.first().date) ?: return Result.Ok(cached)
        val merged = ArrayList<Bar>(cached.size + got.size)
        for (b in cached) {
            val d = normalizeDay(b.date) ?: continue
            if (d < firstNew) merged.add(b)
        }
        merged.addAll(got)
        val trimmed = if (merged.size > n) ArrayList(merged.subList(merged.size - n, merged.size)) else merged
        runCatching { cache.seed(key, kind, CacheCodecs.bars, trimmed) }
        return Result.Ok(trimmed)
    }


    /** 沪深指数（`1.000xxx` 上证系列、`0.399xxx` 深证系列）：同花顺指数接口只覆盖这些。 */
    private fun isShanghaiShenzhenIndex(secid: String): Boolean {
        val id = secid.substringAfter('.', secid)
        if (id.length != 6 || !id.all { it.isDigit() }) return false
        return (secid.startsWith("1.000")) || (secid.startsWith("0.399"))
    }

    /**
     * 同花顺快照不返回中文名（`prices.md` 的字段表里没有 name），从**本地通达信代码表**补
     * （[com.ceres.data.hithink.HithinkNames]，5.2 万条官方简称，纯磁盘读）。
     * 补不到返回 null —— 调用方据此丢行，**绝不用代码/拼音凑假名字**。
     */
    private fun withHithinkName(q: Quote): Quote? {
        if (q.name.isNotEmpty()) return q
        // 本地代码表（通达信代码缓存）只有个股 → 指数行补不到名。指数名称用我们自己的固定清单
        // （[INDEX_SECIDS]/[INDEX_LABELS] 一一对应）补齐（合入自方案A B-11）。
        val nm = com.ceres.data.hithink.HithinkNames.lookup(q.secid)
            ?: INDEX_SECIDS.indexOf(q.secid).takeIf { it >= 0 }?.let { INDEX_LABELS[it] }
            ?: return null
        return q.copy(name = nm)
    }

    private fun isPlainAShare(secid: String): Boolean {
        val mkt = secid.substringBefore('.')
        if (mkt != "0" && mkt != "1") return false
        val code = secid.substringAfter('.')
        if (code.length != 6) return false
        if (code.startsWith("000") && mkt == "1") return false      // 1.000001 上证指数
        if (code.startsWith("399") && mkt == "0") return false      // 0.399001 深证成指
        if (com.ceres.data.markets.BondSecids.isBond(secid)) return false
        return true
    }

    /** 能力体检说 `api` 可用吗？（没体检过 = 不可用：不猜、也不在取数路径上顺手探一次） */
    private fun tushareOk(api: String): Boolean {
        val token = com.ceres.data.tushare.TradeCalCache.token() ?: return false
        if (com.ceres.data.tushare.TushareBudget.of(api).permanentlyBlocked) return false
        val st = com.ceres.data.tushare.TushareCapabilities.cached(token)
            ?.caps?.firstOrNull { it.api == api }?.state
        // OK 或"未测/无报告"都允许试一次（首次真实调用由 lazyNote 写回能力表）；
        // 只有已知坏状态（限流/无权限/token 无效/不可达）才拦。否则 UNTESTED 的接口永远得不到首次调用，
        // 能力表永远停在 UNTESTED → 永假门。
        return st == null ||
            st == com.ceres.data.tushare.TushareCapabilities.State.OK ||
            st == com.ceres.data.tushare.TushareCapabilities.State.UNTESTED
    }


    private fun normalizeDay(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length >= 8) digits.substring(0, 8) else null
    }

    /** 两个 yyyyMMdd 之间的自然日差（解析不了就当 1 天）。 */
    private fun daysBetween(a: String, b: String): Int = try {
        val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")
        val da = java.time.LocalDate.parse(a, fmt)
        val db = java.time.LocalDate.parse(b, fmt)
        java.time.temporal.ChronoUnit.DAYS.between(da, db).toInt()
    } catch (t: Throwable) {
        1
    }

    private suspend fun barsUncached(secid: String, klt: Int, n: Int): Result<List<Bar>> {
        val notes = ArrayList<String>()

        // 0) 同花顺官方 REST（配了 Key 才走）：A 股/沪深指数日、周、月线的第一腿。
        //    文档：单标的 `/prices/historical` 只支持 `1d`，周/月走 `/prices/historical-batch`
        //    （`HithinkClient.historical` 内部已按 period 分流）。分钟线它没有 → 落到下面 TDX/腾讯。
        if (HithinkClient.usable() && (klt == 101 || klt == 102 || klt == 103)) {
            if (isShanghaiShenzhenIndex(secid)) {
                when (val r = HithinkClient.indexBars(HithinkClient.key(), secid, n)) {
                    is Result.Ok -> if (r.value.isNotEmpty()) return r
                    is Result.Err -> notes.add("hithink indexBars: " + r.message)
                }
            } else if (isPlainAShare(secid)) {
                val period = when (klt) {
                    102 -> "1w"
                    103 -> "1mo"
                    else -> "1d"
                }
                when (val r = HithinkClient.historical(HithinkClient.key(), secid, n, period)) {
                    is Result.Ok -> if (r.value.isNotEmpty()) return r
                    is Result.Err -> notes.add("hithink historical: " + r.message)
                }
            }
        }

        val em = emGet(Em.HIS_HOSTS, Em.klinePath(secid, klt, 1, n))
        if (em != null) {
            val root = Json.tryParse(em.second)
            val bars = Em.klinesToBars(root)
            if (bars.isNotEmpty()) return Result.Ok(bars)
            // push2his silently answers {"data":null} for a wrong secid — distinguish that from a transport failure
            notes.add("eastmoney kline returned no bars (data=" + (root?.child("data")?.toString() ?: "null") + ")")
        } else {
            notes.add("eastmoney kline unreachable")
        }

        // 1) 港股前复权日K（腾讯 hkfqkline，单列 2 QPS 的源）：**只认 116.***，别的市场一律跳过。
        //    放在腾讯 A 股那条腿之前，因为 `Em.toTencentCode` 对港股也会给出 `hk00700`，
        //    而 A 股那套 `fqkline` 的参数对港股回的是不带复权因子的另一份数据（口径不同，混用会串价）。
        if (klt == 101 && com.ceres.data.tencent.TencentHkBar.supports(secid)) {
            when (val hk = com.ceres.data.tencent.TencentHkBar.bars(secid, n)) {
                is Result.Ok -> if (hk.value.isNotEmpty()) return hk
                is Result.Err -> notes.add(hk.message)
            }
        }

        // 2) 美股日K（新浪 US_MinKService，一次回全历史 → 源内部已截断到 n、上限 5000）。
        //    只认 105/106/107.*，所以与上面那条港腿互不干扰。
        if (klt == 101 && com.ceres.data.sina.SinaUsDailyBar.supports(secid)) {
            when (val us = com.ceres.data.sina.SinaUsDailyBar.bars(secid, n)) {
                is Result.Ok -> if (us.value.isNotEmpty()) return us
                is Result.Err -> notes.add(us.message)
            }
        }

        // 美股指数（100.DJIA/100.NDX/100.SPX 与 105.DJI/105.IXIC/105.INX）：腾讯只回 1 根、
        // 东财这条腿常被封、美股指数又没有分时，所以单独接新浪的日线源。
        // 放在腾讯之前是**故意的**：对这三个 secid 走腾讯 100% 拿到 1 根然后继续往下掉，
        // 白费一次请求（还会让 UI 先看到一根缩短的线）。
        if (klt == 101 && com.ceres.data.sina.UsIndexSource.supports(secid)) {
            when (val us = com.ceres.data.sina.UsIndexSource.bars(secid, n)) {
                is Result.Ok -> if (us.value.isNotEmpty()) return us
                is Result.Err -> notes.add(us.message)
            }
        }

        val code = Em.toTencentCode(secid)
        if (code == null) {
            // 同花顺对指数也能取日线，所以没有腾讯映射时不要提前返回
            val thsCode = Ths.code(secid)
            if (thsCode != null && klt == 101) {
                val bars = Ths.parseLine(Em.httpGet(Ths.lineUrl(thsCode), Ths.REFERER))
                if (bars.isNotEmpty()) return Result.Ok(bars.takeLast(n))
            }
            return Result.Err(noSourceReached("bars($secid,klt=$klt)", notes) + "; 该代码没有腾讯/同花顺映射")
        }
        when (klt) {
            101, 102, 103 -> {
                val period = when (klt) {
                    102 -> "week"
                    103 -> "month"
                    else -> "day"
                }
                val body = Em.httpGet(Tencent.klineUrl(code, period, n), "https://gu.qq.com/")
                if (body != null) {
                    val bars = Tencent.parseBars(Json.tryParse(body), code, period)
                    // **根数闸**（T-072，2026-12-12）：腾讯对北交所（`bj920002`）的
                    // `fqkline/kline` 只回 1 根（当日），而请求 n 是几十上百根 ——
                    // 只要"非空"就 return 会把一根当整段历史交出去，K 线画成一条竖线。
                    // 判据：请求 ≥10 根时至少要回来 3 根，否则继续走后面的腿（新浪 cn-bar / tushare）。
                    val enough = bars.size >= if (n >= 10) 3 else 1
                    if (enough) return Result.Ok(bars)
                    if (bars.isEmpty()) {
                        notes.add("tencent $period empty")
                    } else {
                        notes.add("tencent $period 只回 ${bars.size} 根（请求 $n 根，判为不可用）")
                    }
                } else {
                    notes.add("tencent $period unreachable")
                }
            }
            else -> {
                val period = "m$klt"
                val body = Em.httpGet(Tencent.minklineUrl(code, period, n), "https://gu.qq.com/")
                if (body != null) {
                    val bars = Tencent.parseMinuteBars(Json.tryParse(body), code, period)
                    if (bars.isNotEmpty()) return Result.Ok(bars)
                    notes.add("tencent $period empty")
                } else {
                    notes.add("tencent $period unreachable")
                }
            }
        }
        // 同花顺只有日线（01 = 前复权）
        if (klt == 101) {
            val thsCode = Ths.code(secid)
            if (thsCode != null) {
                val bars = Ths.parseLine(Em.httpGet(Ths.lineUrl(thsCode), Ths.REFERER))
                if (bars.isNotEmpty()) return Result.Ok(bars.takeLast(n))
                notes.add("10jqka line empty")
            }
        }
        // 3) A 股日K（新浪 CN_MarketDataService）：纯 HTTP、免 Key 的最后一条电商腿。
        //    量纲坑：新浪 `volume` 是**股** → /100 转手；**没有成交额字段**，Bar.amount 如实留 0
        //    （绝不拿 量×价 编，那种"看起来完整"的柱子每一根都是估算）。
        if (klt == 101 && com.ceres.data.sina.SinaCnBar.supports(secid)) {
            // T2 备用腿必须带顶替标记（`sina-cn-bar` 是 A 股日 K 第三腿，真备用）：
            // 门在 `SourceScheduler.tryAcquire` —— 没有标记一律静默拒发，返回 null/Err 看着像"源不可达"。
            val cnR = com.ceres.data.gate.SourceScheduler.withBackupKey("bars:" + secid + ":" + klt) {
                com.ceres.data.sina.SinaCnBar.bars(secid, n)
            }
            when (cnR) {
                is Result.Ok -> if (cnR.value.isNotEmpty()) return cnR
                is Result.Err -> notes.add(cnR.message)
            }
        }

        // tushare 日线**放在最末**（2026-11-23 改）：多数接口 1 次/小时（实测），它的定位是
        // "别的源都拿不到时兜一手" + "建库/回补"，绝不能抢 tdx/东财/腾讯的首腿——


        if (klt == 101 && isPlainAShare(secid) && tushareOk("daily")) {
            val ts = try {
                TushareEnrich.dailyBars(secid, n)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                notes.add("tushare daily threw: " + t.javaClass.simpleName)
                null
            }
            when (ts) {
                null -> Unit
                is Result.Ok -> if (ts.value.isNotEmpty()) return ts
                is Result.Err -> notes.add(ts.message)
            }
        }

        return Result.Err(noSourceReached("bars($secid,klt=$klt)", notes))
    }

    // -------------------------------------------------------------------- book

    /** eastmoney's snapshot API carries no 五档, so tencent is the primary source here. */
    override suspend fun book(secid: String): Result<OrderBook> =
        com.ceres.data.gate.ConcurrencyGate.withDataset("book") {
            cache.get("book:$secid", CacheKind.BOOK, CacheCodecs.book) { bookUncached(secid) }
        }

    private fun bookUncached(secid: String): Result<OrderBook> {
        val notes = ArrayList<String>()
        val code = Em.toTencentCode(secid)
        if (code != null) {
            val body = Em.httpGet(Tencent.quoteUrl(listOf(code)), "http://gu.qq.com/", Tencent.GBK)
            if (body != null) {
                val book = Tencent.parseBook(body)
                if (book != null) return Result.Ok(book)
                notes.add("tencent book empty (index or suspended?)")
            } else {
                notes.add(noteOf("tencent"))
            }
        } else {
            notes.add("no tencent mapping")
        }
        val sinaCode = Em.toSinaCode(secid)
        if (sinaCode != null) {
            val body = Em.httpGet(Sina.quoteUrl(listOf(sinaCode)), Sina.REFERER, Sina.GBK)
            if (body != null) {
                val book = Sina.parseBook(body)
                if (book != null) return Result.Ok(book)
                notes.add("sina book empty")
            } else {
                notes.add(noteOf("sina"))
            }
        }
        return Result.Err("book($secid) failed: " + notes.joinToString("; "))
    }

    // ------------------------------------------------------------------ boards

    override suspend fun boards(kind: BoardKind, limit: Int): Result<List<Board>> =
        com.ceres.data.gate.SourceScheduler.inDataset("BOARDS", market = com.ceres.data.MarketMode.CN.tag) { boards0(kind, limit) }


    private suspend fun boards0(kind: BoardKind, limit: Int): Result<List<Board>> {
        val n = if (limit <= 0) 12 else limit
        val key = "boards:$kind"
        val r = cache.get(key, CacheKind.BOARDS, CacheCodecs.boards, minSize = n) {
            // 取数条数 = max(本次要的, 内存里已有的)：小请求（行情页 10 条）触发的后台刷新
            // 不能把缓存里已有的 500 条缩成 10 条。必须在闭包内**现读** peekCount：
            // 磁盘命中分支会先 putLocked 再 scheduleRefresh，闭包执行时已能看到盘上那份的条数。
            boardsUncached(kind, maxOf(n, cache.peekCount(key)))
        }
        // 命中大缓存（例如热力图先种下的 500 个）时**必须按本次请求截断**：
        // 缓存里存的是"已经取到的最多条数"，不是"这一次该给多少条"。
        return capList(r, n)
    }

    /** 列表结果按调用方要的条数截断（只影响交付，不改缓存里的那份）。 */
    private fun <T> capList(r: Result<List<T>>, n: Int): Result<List<T>> = when (r) {
        is Result.Ok -> if (r.value.size > n) Result.Ok(r.value.take(n)) else r
        is Result.Err -> r
    }

    private suspend fun boardsUncached(kind: BoardKind, n: Int): Result<List<Board>> {
        val notes = ArrayList<String>()


        // 原来用 f3（涨幅）降序，首屏 10 个是当日涨幅最大的小板块，不是资金最活跃的热门板块。
        //
        // **按页取满**（2026-12-24，与 `rank`/`constituents` 同一条口径）：clist 的 `pz` 被服务端
        // 夹在 [Em.PAGE_MAX]=100，以前这里单发一次 `pz=n` 就把回包当全部 —— 热力图 `boards(500)` 实际
        // 只拿到 100 个（行业 495/概念 562 里 80% 看不到），`boardGroups.count` 又把 100 当"共 N 个"。
        // 现在走 `clistRows`（内部按 PAGE_MAX 翻页、见 `data.total` 早停），并在拿不满时留痕。
        val emRows = clistRows(Em.boardFs(kind), "f6", 1, n)
        if (emRows != null) {
            val boards = Em.rowsToBoards(emRows.first).take(n)
            if (boards.isNotEmpty()) {
                if (boards.size < n) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "boards",
                        "clist 只给到 ${boards.size}/$n 个板块（kind=$kind）：按已取到的渲染，不把这份当全部",
                    )
                }
                return Result.Ok(boards)
            }
            notes.add("eastmoney clist boards empty")
        } else {
            notes.add("eastmoney clist unreachable")
        }

        // 新浪只有两套目录（行业 / 概念），**没有地区**。旧写法是 `else -> INDUSTRY_URL`，
        // 于是东财腿被 WAF 掐掉时，地区板块会安静地变成 49 个行业板块（实测：`boards(REGION)`
        // 的头几条是"有色金属/煤炭行业/造纸行业"，与 INDUSTRY 逐条相同）——界面照常渲染，

        val sinaUrl = when (kind) {
            BoardKind.CONCEPT -> Sina.CONCEPT_URL
            BoardKind.INDUSTRY -> Sina.INDUSTRY_URL
            BoardKind.REGION -> null
        }
        val body = if (sinaUrl == null) {
            notes.add("地区板块没有备用目录（新浪只给行业/概念），不拿行业表冒充")
            null
        } else {
            Em.httpGet(sinaUrl, Sina.REFERER, Sina.GBK)
        }
        if (body != null) {
            val boards = Sina.parseBoards(body).take(n)
            if (boards.isNotEmpty()) return Result.Ok(boards)
            notes.add("sina boards empty")
        } else if (sinaUrl != null) {
            notes.add("sina boards unreachable")
        }
        // 最后一条腿：同花顺板块目录（配了 Key 才走）。它只给 code+name，没有涨幅，
        // 所以再补一次指数快照拿 pct——两条请求换"有板块可点"，比整页空白好。
        if (HithinkClient.usable()) {
            val tag = when (kind) {
                BoardKind.CONCEPT -> "cn_concept"
                BoardKind.INDUSTRY -> "industry"
                BoardKind.REGION -> "region"
            }
            val cat = runCatching { HithinkClient.catalog(HithinkClient.key(), tag) }.getOrNull()
            if (cat is Result.Ok) {
                val rows = cat.value.take(n)
                val pcts = runCatching {
                    HithinkClient.indexSnapshot(HithinkClient.key(), rows.map { it.thsCode })
                }.getOrNull()?.let { if (it is Result.Ok) it.value.associateBy { q -> q.secid } else emptyMap() }
                    ?: emptyMap()
                if (rows.isNotEmpty()) {
                    return Result.Ok(rows.map { r ->
                        val q = pcts[r.thsCode]
                        Board(
                            code = r.thsCode,            // 没有 BK 码可用时，用同花顺代码当主键（aliases 见下）
                            name = r.name,
                            pct = q?.pct ?: 0.0,
                            // 目录里没有成分股涨跌家数，留给 UI 显示「—」而不是 0
                            upCount = 0,
                            downCount = 0,
                            aliases = listOfNotNull(q?.secid),
                            // B-04：886042.TI 不是 BK 码，成分股查询要按 THS 码走 hithink（见 constituentsUncached）。
                            codeKind = BoardCodeKind.THS,
                        )
                    })
                }
                notes.add("hithink 板块目录为空（tag=$tag）")
            } else {
                notes.add("hithink 板块目录不可用")
            }
        }
        return Result.Err("boards($kind) failed: " + notes.joinToString("; "))
    }

    // -------------------------------------------------------------------- rank

    override suspend fun rank(kind: RankKind, limit: Int): Result<List<Quote>> =
        com.ceres.data.gate.SourceScheduler.inDataset("RANK", market = com.ceres.data.MarketMode.CN.tag) { rank0(kind, limit) }

    private suspend fun rank0(kind: RankKind, limit: Int): Result<List<Quote>> {
        val n = if (limit <= 0) 20 else limit
        // 资金流榜**不走磁盘缓存**：`CacheCodecs.quotes` 的行格式里没有 netInflow 这一列
        // （它是 2026-11-22 才加进 Quote 的），命中缓存会把净流入读回 0.0，看起来就是"读不到数据"。
        // 代价是每次一次新浪请求（实测 ~200ms），榜单页 30s 刷新一次完全可接受。
        // 真要省这次请求，得让 `Cache.kt` 的 quote 编解码多吃一个字段 —— 那是 perf 的文件，留给 lead 指派。
        if (kind == RankKind.NET_INFLOW) return rankUncached(kind, n)
        return cache.quoteRows("rank:$kind:$n", CacheKind.RANK, !MarketClock.sessionState().isOpen) { rankUncached(kind, n) }
    }

    private fun rankUncached(kind: RankKind, n: Int): Result<List<Quote>> {
        val notes = ArrayList<String>()
        // 按源上限夹取：榜单是"排序后的前 N"，各源单次能给的条数不一样（东财 500 / 新浪 100 /
        // TDX 400 / 同花顺 100）。夹取之后**必须留痕**，否则 `rank(kind, 600)` 会拿到 500 条 Ok，
        // 调用方无从知道"这不是 600"——契约继续骗人。
        val emN = n.coerceAtMost(EM_RANK_MAX)
        val sinaN = n.coerceAtMost(SINA_RANK_MAX)
        if (emN < n || sinaN < n) {
            com.ceres.data.diag.RuntimeLog.warn(
                "rank",
                "rank(${kind},$n) → 东财最多 $emN（cap $EM_RANK_MAX）、新浪最多 $sinaN（cap $SINA_RANK_MAX）",
            )
        }

        val emRows = clistRows(Em.A_SHARE_FS, Em.rankFid(kind), Em.rankPo(kind), emN)
        if (emRows != null) {
            val rows = emRows.first
            if (rows.isNotEmpty()) {
                val quotes = rows.map { Em.rowToQuote(it) }
                val sorted = sortRank(quotes, kind).take(n)
                // 条数不足必须留痕（R4 D-09；即使有 clistRows 翻页，仍可能因服务端上限/少页拿不满）：
                // 否则"Rank(n) 只给一半"在界面与日志里都看不出来。
                if (sorted.size < n) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "rank",
                        "rank(${kind},$n) 只拿到 ${sorted.size} 条（东财 clist 单页上限 ${Em.PAGE_MAX}，已按页翻取）",
                    )
                }

                // 标题却叫"主力净流入"。宁可 Err 让 UI 说"该字段不可用"，也不给假榜。
                if (kind == RankKind.NET_INFLOW && sorted.isNotEmpty() && sorted.all { it.netInflow == 0.0 }) {
                    notes.add("eastmoney clist 净流入列全为 0")
                } else {
                    return Result.Ok(sorted)
                }
            } else {
                notes.add("eastmoney clist rank empty")
            }
        } else {
            notes.add("eastmoney clist unreachable")
        }

        val sort = when (kind) {
            RankKind.GAINERS, RankKind.LOSERS -> "changepercent"
            RankKind.TURNOVER -> "turnoverratio"
            RankKind.AMOUNT, RankKind.NET_INFLOW -> "amount"
        }
        val asc = if (kind == RankKind.LOSERS) 1 else 0
        val body = Em.httpGet(Sina.rankUrl("hs_a", sort, asc, 1, sinaN), Sina.REFERER)
        if (body != null) {
            val rows = Json.tryParse(body)?.asArray() ?: emptyList()
            if (rows.isNotEmpty()) {
                val quotes = Sina.rowsToQuotes(rows)
                if (kind != RankKind.NET_INFLOW) return Result.Ok(quotes)
                notes.add("sina Market_Center rank has no 主力净流入 column")
            } else {
                notes.add("sina rank empty")
            }
        } else {
            notes.add("sina rank unreachable")
        }
        // 4) 资金流榜专用兜底：新浪 MoneyFlow 排行（不需要 cookie，实测可用）。

        if (kind == RankKind.NET_INFLOW) {
            val quotes = sinaNetInflowRank(n)
            if (quotes.isNotEmpty()) return Result.Ok(quotes)
            notes.add("sina MoneyFlow rank empty")
        }

        return Result.Err("rank($kind) failed: " + notes.joinToString("; "))
    }

    /**
     * 新浪资金流排行 → 个股榜。接口把 ETF/LOF/债券混排（510050 上证50ETF、511010 国债ETF 常年在前），
     * 所以要多取几倍再按代码前缀过滤出真正的个股：沪 60/68、深 00/30、北 43/83/87/92。
     * 过滤后不足 [n] 条时按实际条数返回（不补假数据）。
     */
    private fun sinaNetInflowRank(n: Int): List<Quote> {
        val want = n.coerceIn(1, 100)
        val body = Em.httpGet(Sina.netInflowRankUrl(1, want * 4), Sina.REFERER) ?: return emptyList()
        val rows = Json.tryParse(body)?.asArray() ?: return emptyList()
        val stocks = Sina.rowsToNetInflowQuotes(rows).filter { q ->
            val c = q.code
            c.startsWith("60") || c.startsWith("68") || c.startsWith("00") ||
                c.startsWith("30") || c.startsWith("43") || c.startsWith("83") ||
                c.startsWith("87") || c.startsWith("92")
        }
        return stocks.sortedByDescending { it.netInflow }.take(want)
    }

    /** clist already sorts, but a mixed page (net inflow on some rows only) reads better re-sorted. */
    /**
     * clist 取行（必要时翻页）。
     *
     * 东财 clist 的 `pz` **被服务端硬夹在 [Em.PAGE_MAX]=100**：请求 `pz=500` 实测只回 100 行、
     * 响应里也没有任何"被截断"的标记。于是 `rank(kind, 300)` / `constituentsEx(code, 300)`
     * 早先会拿到 100 条却当成功返回，调用方无从分辨（R4 D-09）。
     * 这里按 `ceil(want/PAGE_MAX)` 页取满；返回第一页的 root（`data.total` 在它里面）。
     */
    private fun clistRows(fs: String, fid: String, po: Int, want: Int): Pair<List<JsonValue>, JsonValue?>? {
        val pages = maxOf(1, (want + Em.PAGE_MAX - 1) / Em.PAGE_MAX)
        val rows = ArrayList<JsonValue>(minOf(want, pages * Em.PAGE_MAX))
        var firstRoot: JsonValue? = null
        for (pn in 1..pages) {
            val em = emGet(Em.QUOTE_HOSTS, Em.clistPath(fs, fid, pn, Em.PAGE_MAX, po)) ?: break
            val root = Json.tryParse(em.second)
            if (pn == 1) firstRoot = root
            val page = Em.diffRows(root)
            if (page.isEmpty()) break
            rows += page
            if (rows.size >= want) break
            val total = root?.path("data", "total")?.asIntOr(-1) ?: -1
            if (total > 0 && rows.size >= total) break
        }
        if (rows.isEmpty()) return null
        return rows to firstRoot
    }

    private fun sortRank(quotes: List<Quote>, kind: RankKind): List<Quote> = when (kind) {
        RankKind.GAINERS -> quotes.sortedByDescending { it.pct }
        RankKind.LOSERS -> quotes.sortedBy { it.pct }
        RankKind.TURNOVER -> quotes.sortedByDescending { it.turnover }
        RankKind.AMOUNT -> quotes.sortedByDescending { it.amount }
        RankKind.NET_INFLOW -> quotes.sortedByDescending { it.netInflow }
    }

    // ------------------------------------------------------------ constituents

    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> {
        val n = if (limit <= 0) 20 else limit
        val code = boardCode.trim()
        if (code.isEmpty()) return Result.Err("constituents(): empty board code")
        // 键里**不带条数**（理由同 [boards0]）：同一个板块的 24/40/200/400/500 只成分股是同一份
        // 列表的前 N 行，旧键让「热力图(24) → 点板块(40) → 量化页(500)」对同一个 code 打 7 次、落 3 个文件。
        val key = "constituents:$code"
        val r = cache.get(key, CacheKind.CONSTITUENTS, CacheCodecs.quotes, minSize = n) {
            // 同 boards0：闭包内现读已缓存条数，避免小请求的后台刷新把大的那份缩容。
            constituentsUncached(code, maxOf(n, cache.peekCount(key)))
        }
        return capList(r, n)
    }

    /**
     * 成分股 + 真实总数（lead 要求：抬头「共 86 只 · 取前 12 只」）。
     *
     * `total` 从东财 clist 的 `data.total` 拿：为此单独发一个 `pz=1` 的请求（只读总数，1 行数据），
     * 结果按板块码缓存 15 分钟 —— 比"为了 total 把 500 行都拉一遍"便宜，也不会让行数与总数互相污染。
     * 拿不到（东财 WAF/网络/新浪腿/同花顺腿）就回 **-1**，绝不用 `rows.size` 冒充总数。
     */
    override suspend fun constituentsEx(boardCode: String, limit: Int): Result<Constituents> {
        val n = if (limit <= 0) 60 else limit
        val code = boardCode.trim()
        if (code.isEmpty()) return Result.Err("constituentsEx(): empty board code")
        val rows = when (val r = constituents(code, n)) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val total = if (rows.isEmpty()) -1 else totalOf(code)
        // 同花顺/新浪腿：如果这一批就是"全部成分股"（回条数 == 期望条数且不是被上限夹过），total 就是行数；
        // 但夹过的（n == 上限）一律 -1，宁可不说总数也不说错。
        return Result.Ok(Constituents(rows, total))
    }

    // ---------------------------------------------------------------- 全量成分股 / 板块反查


    override suspend fun constituentsFull(boardCode: String, sortBy: ConstituentSort): Result<Constituents> {
        val code = boardCode.trim()
        if (code.isEmpty()) return Result.Err("constituentsFull(): empty board code")
        // 新浪拼音码（new_/gn_）与同花顺指数码不是东财 BK 码，翻页逻辑对它们无意义 → 退回单页语义。
        if (code.startsWith("new_") || code.startsWith("gn_") || THS_INDEX_CODE.matches(code)) {
            val one = constituentsEx(code, Em.PAGE_MAX)
            return when (one) {
                is Result.Ok -> Result.Ok(one.value.copy(note = "该代码不是东财板块码，只取一页"))
                is Result.Err -> one
            }
        }
        return cache.get(
            "constituentsFull:$code:${sortBy.name}",
            CacheKind.CONSTITUENTS,
            CacheCodecs.constituents,
        ) { constituentsFullUncached(code, sortBy) }
    }

    private suspend fun constituentsFullUncached(code: String, sortBy: ConstituentSort): Result<Constituents> =
        withContext(ioDispatcher) {
            // 第一页顺带拿 total：省掉"为了总数单独发一个 pz=1 请求"。
            val first = emGet(Em.QUOTE_HOSTS, Em.clistPath(Em.constituentsFs(code), sortBy.fid, 1, Em.PAGE_MAX, 1))
                ?: return@withContext Result.Err("eastmoney constituents unreachable")
            val firstRoot = Json.tryParse(first.second)
            val total = firstRoot?.path("data", "total")?.asIntOr(-1) ?: -1
            val firstRows = Em.diffRows(firstRoot)
            if (firstRows.isEmpty()) return@withContext Result.Err("eastmoney constituents empty")

            val pages = if (total > 0) (total + Em.PAGE_MAX - 1) / Em.PAGE_MAX else 1
            val capped = pages > CONSTITUENT_MAX_PAGES
            val want = if (capped) CONSTITUENT_MAX_PAGES else pages
            val all = ArrayList<com.ceres.data.JsonValue>(firstRows.size * minOf(want, 4))
            all.addAll(firstRows)
            // 并发翻页：单页 ~0.5s，7 页串行就是 3.5s；并行后 wall 取决于最慢一页。
            if (want > 1) {
                val rest = (2..want).map { pn ->
                    async(ioDispatcher) {
                        emGet(Em.QUOTE_HOSTS, Em.clistPath(Em.constituentsFs(code), sortBy.fid, pn, Em.PAGE_MAX, 1))
                            ?.let { Em.diffRows(Json.tryParse(it.second)) }
                            ?: emptyList()
                    }
                }.awaitAll()
                rest.forEach { all.addAll(it) }
            }
            // 去重：翻页期间榜单会变（涨幅序尤其），同一只票可能出现在两页里。
            val seen = HashSet<String>(all.size * 2)
            val quotes = ArrayList<Quote>(all.size)
            for (r in all) {
                val q = Em.rowToQuote(r)
                if (q.secid.isNotEmpty() && seen.add(q.secid)) quotes.add(q)
            }
            if (quotes.isEmpty()) return@withContext Result.Err("eastmoney constituents empty")
            val note = when {
                capped -> "只取到 ${Em.PAGE_MAX}×$CONSTITUENT_MAX_PAGES / 共 $total"
                quotes.size < total -> "回包去重后 ${quotes.size} 只 < 总数 $total（翻页期间榜单在变）"
                else -> ""
            }
            Result.Ok(Constituents(quotes, total, note))
        }

    /**
     * 个股 → 所属板块（东财 `qt/slist?spt=3` 反查）。
     *
     * 指数回 `rc=102 / data:null` —— 那是"指数没有所属板块"，**不是**"取不到"，所以回 `Ok(emptyList())`
     * 并在 note 里说清，而不是 Err（UI 的文案完全不同：一个说「指数没有板块归属」，一个说「可重试」）。
     *
     * 港美也有真板块（`f13=201` HK / `f13=202` US，实测 `116.00700` total=53、`105.AAPL` total=22），
     * 但那是交易所/数据源自己的分类口径，**与 A 股东财行业不一一对应**，不许跨市场同列排行。
     */
    override suspend fun boardsOf(secid: String): Result<List<Board>> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("boardsOf(): empty secid")
        // 旧版 slist 缓存未请求 f19，无法区分行业、地区和概念。升级后只重取反查。
        return cache.get("boardsOf:$id:v2", CacheKind.BOARDS_OF, CacheCodecs.boards) {
            withContext(ioDispatcher) {
                val r = emGet(Em.QUOTE_HOSTS, Em.slistBoardsPath(id, 1, Em.PAGE_MAX))
                    ?: return@withContext Result.Err("板块反查没响应（$id）")
                val root = Json.tryParse(r.second) ?: return@withContext Result.Err("板块反查响应不可读")
                val rc = root.get("rc")?.asIntOr(-1)
                if (rc == 102 && root.get("data")?.isNullOrMissing() == true) {
                    return@withContext Result.Ok(emptyList<Board>())
                }
                val total = root.path("data", "total")?.asIntOr(-1) ?: -1
                if (rc != 0 || total < 0) return@withContext Result.Err("板块反查响应不完整")
                val boards = Em.slistBoards(root)
                if (boards.size != minOf(total, Em.PAGE_MAX)) return@withContext Result.Err("板块反查行数异常")
                Result.Ok(boards)
            }
        }
    }

    // ---------------------------------------------------------------- 分红记录（A 股）

    /**
     * 分红记录清单（A 股）。走 `CompanySource.dividendRecords`（东财 `RPT_SHAREBONUS_DET`）。
     *
     * **空列表不是失败**：中芯国际这类"披露过但没分过现金"的票回 `Ok(emptyList())`，
     * 只有网络/解析错才 `Err`。要区分"没分红"与"没取到"请用 [dividendsEx]。
     */
    override suspend fun dividends(secid: String): Result<List<com.ceres.data.DividendRecord>> =
        when (val r = dividendsEx(secid)) {
            is Result.Ok -> Result.Ok(r.value.rows)
            is Result.Err -> r
        }

    /**
     * 分红记录（带空缺原因）。
     *
     * 三种"空"必须分开，UI 的文案完全不同：
     *  1. **指数**（`1.000001`）：价格指数没有分红主体 → `known=false`，不打网络；
     *  2. **无已实施记录**（688981 中芯国际、次新股）：`known=false` + "没有已实施的分红记录"；
     *  3. **取不到**：`Err`（UI 显示"可重试"，不能显示成"没有分红"）。
     */
    override suspend fun dividendsEx(secid: String, limit: Int): Result<com.ceres.data.DividendList> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("dividendsEx(): empty secid")
        // 指数没有分红主体：直接说不适用，不为一个不可能有的东西去打网络
        if (com.ceres.data.Markets.kindOf(id) == com.ceres.data.SecurityKind.INDEX) {
            return Result.Ok(
                com.ceres.data.DividendList(
                    known = false,
                    note = "该标的是价格指数，没有分红记录",
                )
            )
        }
        if (com.ceres.data.MarketMode.of(id) != com.ceres.data.MarketMode.CN) {
            return Result.Err("A 股数据层不处理该市场的分红（$id 由港美数据层提供）")
        }
        val rows = when (val r = CompanySource.dividendRecords(id, limit)) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        return Result.Ok(
            com.ceres.data.DividendList(
                rows = rows,
                known = rows.isNotEmpty(),
                note = if (rows.isEmpty()) "没有已实施的分红记录" else "",
            )
        )
    }

    /**
     * 板块成分股总数（东财 clist `data.total`；拿不到 -1）。新浪拼音码东财不认，直接 -1。
     *
     * **先查旁路**：取成分股那次 clist 已经把 `total` 带回来了（见 [BoardTotalMemo]），
     * 命中就不再多发一次 `pz=1` 请求。只有旁路没有（比如缓存命中了成分股行、
     * 但旁路在两小时前被清过）才真的补一次。
     */
    private suspend fun totalOf(code: String): Int {
        if (code.startsWith("new_") || code.startsWith("gn_")) return -1
        BoardTotalMemo.get(code, System.currentTimeMillis())?.let { return it }
        return withContext(ioDispatcher) {
            val t = pendingTotal(code)
            if (t != null) BoardTotalMemo.put(code, System.currentTimeMillis(), t)
            t ?: -1
        }
    }

    private fun pendingTotal(code: String): Int? {
        val em = emGet(Em.QUOTE_HOSTS, Em.clistPath(Em.constituentsFs(code), "f3", 1, 1, 1)) ?: return null
        val root = Json.tryParse(em.second) ?: return null
        val t = root.path("data", "total")?.asIntOr(-1) ?: -1
        return if (t > 0) t else null
    }

    private suspend fun constituentsUncached(code: String, n: Int): Result<List<Quote>> {
        val notes = ArrayList<String>()
        // 成分股条数上限同样是"要么给足、要么说清"：东财 clist 500 / 同花顺单指数全量（沪深300=300）/
        // 新浪 getHQNodeData **硬顶 100**。沪深 300 走新浪腿只回 100 只，界面看起来就是"沪深300 只有
        // 100 只成分股"——所以 >100 的场景必须优先东财/同花顺，真的只能落新浪时留痕。
        val emN = n.coerceAtMost(EM_RANK_MAX)
        val sinaN = n.coerceAtMost(SINA_RANK_MAX)

        // 同花顺板块指数（886042.TI）与标准指数（000300.SH）：东财 BK 码体系里没有它们的对应物，
        // 直接问同花顺；它只回 code+name，价格再补一次快照。
        if (HithinkClient.usable() && THS_INDEX_CODE.matches(code)) {
            val mem = runCatching { HithinkClient.indexConstituents(HithinkClient.key(), code) }.getOrNull()
            if (mem is Result.Ok) {
                val secids = mem.value.map { it.first }.take(n)
                val q = runCatching { HithinkClient.snapshot(HithinkClient.key(), secids) }.getOrNull()
                if (q is Result.Ok && q.value.isNotEmpty()) {
                    // 快照不带名称，用成分股表里的名字补齐（两处都在同一次调用里，不额外请求）
                    val names = mem.value.toMap()
                    return Result.Ok(q.value.map { qt ->
                        if (qt.name.isNotEmpty()) qt else qt.copy(name = names[qt.secid] ?: "")
                    })
                }
                notes.add("hithink 成分股有 ${mem.value.size} 只但快照为空")
            } else {
                notes.add("hithink 成分股不可用：$code")
            }
        }

        // 同花顺指数代码（886042.TI / 000300.SH）**只有同花顺能取**：东财 clist 认 BK 码、
        // 新浪认拼音码，拿 TI 码去问它们必然空。没配 Key 时直接给"需要 Key"的结论，

        if (THS_INDEX_CODE.matches(code) && !HithinkClient.hasKey()) {

            com.ceres.data.diag.RuntimeLog.warn(
                "constituents",
                "$code 是同花顺指数代码（^\\d{6}\\.(TI|SH|SZ)\$），东财 clist 只认 BK 码、新浪只认 new_/gn_ 拼音码，" +
                    "无 Key 时没有任何源能解析；hithink key 未配置",
            )
            return Result.Err(
                "该指数代码只有同花顺源支持（需在设置里填写 API Key）；从板块列表进入可看到成分股"
            )
        }

        // 东财板块代码形如 BK0475（clist fs=b:BK0475）；新浪板块代码形如 new_blhy / gn_hwqc（node=new_blhy）。
        // 两边的代码体系没有可靠映射（东财只有 BK 数字码，新浪只有拼音码），所以按前缀决定先问谁。
        // B-04（2026-12-23）：通达信板块码（0x054B 的 880xxx/881xxx，6 位纯数字）既不是 BK、
        // 也不是新浪拼音码，拿 `b:881376` 问 clist 必然空。别盲试，直接给出能懂的结论。
        if (code.length == 6 && code.all { it.isDigit() } && code.startsWith("88")) {
            return Result.Err(
                "这是通达信板块代码（$code），成分股只支持东财 BK 码与新浪板块码（new_/gn_）；" +
                    "请从板块列表重新进入（或换回东财/新浪源）"
            )
        }
        val isSinaCode = code.startsWith("new_") || code.startsWith("gn_")

        if (!isSinaCode) {
            val emRows = clistRows(Em.constituentsFs(code), "f3", 1, emN)
            if (emRows != null) {
                val root = emRows.second
                val rows = emRows.first
                if (rows.isNotEmpty()) {
                    // 同一个响应体里的 `data.total` 顺手存进旁路：`constituentsEx` 要的就是这个数，
                    // 再单独发一次 `pz=1` 的请求等于把已经拿到的答案又买了一遍（见 [BoardTotalMemo]）。
                    root?.path("data", "total")?.asIntOr(-1)?.let { t ->
                        if (t > 0) BoardTotalMemo.put(code, System.currentTimeMillis(), t)
                    }
                    return Result.Ok(rows.map { Em.rowToQuote(it) }.take(n))
                }
                notes.add("eastmoney constituents empty")
            } else {
                notes.add("eastmoney constituents unreachable")
            }
        }

        // sina board codes come straight out of Sina.parseBoards() (new_blhy / gn_hwqc)
        if (n > SINA_RANK_MAX) {
            // 走到这里说明东财/同花顺都没给（BK 码东财挂了，或新浪拼音码东财不认），
            // 新浪只能给前 100 只 —— 必须让调用方知道"这不是全部"。
            com.ceres.data.diag.RuntimeLog.warn(
                "constituents",
                "$code 要 $n 只，新浪腿只回前 $SINA_RANK_MAX 只（东财/同花顺本次不可用）",
            )
            notes.add("sina 只回前 $SINA_RANK_MAX 只")
        }
        val body = Em.httpGet(Sina.rankUrl(code, "changepercent", 0, 1, sinaN), Sina.REFERER)
        if (body != null) {
            val rows = Json.tryParse(body)?.asArray() ?: emptyList()
            if (rows.isNotEmpty()) return Result.Ok(Sina.rowsToQuotes(rows).take(n))
            // 新浪对不认识的 node 返回空数组（BK0475 就是这种），别当成功
            notes.add(if (isSinaCode) "sina constituents empty" else "sina does not know board code $code (it only accepts new_/gn_ codes)")
        } else {
            notes.add("sina constituents unreachable")
        }

        // 不返回空列表冒充成功：UI 会显示"无数据"，那是错的（板块其实是有的，只是源被拦）
        val hint = if (isSinaCode) {
            ""
        } else {
            "；成分股暂不可用：东财被 WAF 拦截时无法用 BK 代码取成分，" +
                "请改用 boards() 返回的新浪板块代码（new_/gn_）回查"
        }
        return Result.Err("constituents($code) failed: " + notes.joinToString("; ") + hint)
    }

    // -------------------------------------------------------------------- news

    /**
     * 资讯翻页：secid 为空时走发现页专栏（np-listapi column=345，支持 `page_index` 真翻页）；
     * 个股走 `getListInfo` 的 `pageIndex`（注意驼峰）。两个都实测能翻到第 2/3 页。
     */
    override suspend fun newsPage(page: Int, limit: Int, secid: String?): Result<List<NewsItem>> {
        val p = page.coerceAtLeast(1)
        val n = limit.coerceIn(1, NEWS_MAX_ITEMS)
        if (p == 1 && secid.isNullOrBlank()) {
            // 第 1 页仍复用老路径（含正文预取等行为），只是它内部已经把 kuaixun 换成了 columns
            return news(null, n)
        }
        val key = "news:page:" + (if (secid.isNullOrBlank()) "col345" else secid) + ":$p:$n"
        return com.ceres.data.gate.SourceScheduler.inDataset("NEWS", market = com.ceres.data.MarketMode.CN.tag) {
            cache.get(key, CacheKind.NEWS, CacheCodecs.news) { newsPageUncached(secid, n, p) }
        }
    }

    private fun newsPageUncached(secid: String?, n: Int, page: Int): Result<List<NewsItem>> {
        if (secid.isNullOrBlank()) {
            val path = Em.HOST_NEWS_LIST + Em.columnsNewsPath(n, page)
            // referer 形参是非空 String：专栏页显式给 finance.eastmoney.com，给 null 编译不过。
            val body = Em.httpGet(path, referer = "https://finance.eastmoney.com/")
                ?: return Result.Err("np-listapi 第 $page 页不可达")
            return Result.Ok(Em.columnsNews(Json.tryParse(body)).take(n))
        }

        // ── 个股：**界面页码 ≠ 接口 pageIndex**（2026-12-11 实测抓到的翻页假象）───────────
        // 个股接口的 `page_size` 硬上限是 10，而 `news()` 那一路为了凑够 20 条，内部就已经把
        // pageIndex 1、2 两个接口页合并成"第 1 页"（见 `newsUncached`）。这里若还是把界面第 2 页
        // 直接当 pageIndex=2 交出去，拿回的正是第 1 页已经合并过的那 10 条 —— `NewsPagingProbe`

        // 所以起始接口页 = (界面页-1) × 每页要几个接口页 + 1。
        val perPage = 10
        val k = (n + perPage - 1) / perPage
        val startIdx = (page - 1) * k + 1
        val merged = ArrayList<NewsItem>(n)
        var reachable = true
        for (i in 0 until k) {
            val idx = startIdx + i
            val body = Em.httpGet(Em.HOST_NEWS_LIST + Em.stockNewsPath(secid, perPage, idx))
            if (body == null) { reachable = false; continue }
            val items = Em.stockNews(Json.tryParse(body))
            if (items.isEmpty()) continue
            // 东财偶尔把同一条挂两页，按 url 去重（与 `newsUncached` 同一口径）
            for (it in items) if (merged.none { m -> m.url == it.url }) merged.add(it)
        }
        // 一条都没拿到且请求不可达 → 那是网络/接口问题，必须报 Err（否则界面会写"已到最新"说谎）。
        if (!reachable && merged.isEmpty()) return Result.Err("np-listapi 第 $page 页不可达")
        // 空列表是"没有更多"，不是失败：UI 据此停止加载并如实写"已到最新"。
        // 合并了 k 个接口页，条数可能超过调用方要的 n：必须夹回，否则"要 20 条给 30 条"（R4 D-16）。
        return Result.Ok(merged.take(n))
    }

    override suspend fun news(secid: String?, limit: Int): Result<List<NewsItem>> =
        com.ceres.data.gate.SourceScheduler.inDataset("NEWS", market = com.ceres.data.MarketMode.CN.tag) { news0(secid, limit) }

    private suspend fun news0(secid: String?, limit: Int): Result<List<NewsItem>> {
        // 资讯源单次最多 20 条（`np-listapi` 单页 10 条、`page_size` 参数无效，只能翻 2 页）。
        // 要 50 条就给 20 条却仍回 Ok，是最典型的"把取样当全量"，所以夹取 + 留痕。
        val asked = if (limit <= 0) 20 else limit
        val n = asked.coerceAtMost(NEWS_MAX_ITEMS)
        if (asked > NEWS_MAX_ITEMS) {
            com.ceres.data.diag.RuntimeLog.warn(
                "news", "请求 $asked 条，已夹到 $NEWS_MAX_ITEMS 条（资讯源单次最多 $NEWS_MAX_ITEMS 条）"
            )
        }
        val key = "news:" + (if (secid.isNullOrBlank()) "flash" else secid) + ":$n"
        val r = com.ceres.data.gate.ConcurrencyGate.withDataset("news") {
            cache.get(key, CacheKind.NEWS, CacheCodecs.news) { newsUncached(secid, n) }
        }


        if (r is Result.Ok) NewsArticleFetcher.prefetchInBackground(r.value.map { it.url }, 3)
        return r
    }

    private fun newsUncached(secid: String?, n: Int): Result<List<NewsItem>> {
        val notes = ArrayList<String>()

        if (secid != null && secid.isNotBlank()) {
            // `page_size` 硬上限 10（Em.stockNewsPath 注释有实测依据）：要 12 条就得翻到第 2 页。

            // 不该在一次成败绑定里连发 5 个请求（第一页失败整块就都没了，体验更差）。
            val perPage = 10
            val pages = if (n <= perPage) 1 else minOf(2, (n + perPage - 1) / perPage)
            val merged = ArrayList<NewsItem>(n)
            var firstOk = false
            for (page in 1..pages) {
                val body = Em.httpGet(Em.HOST_NEWS_LIST + Em.stockNewsPath(secid, perPage, page))
                if (body == null) {
                    notes.add("np-listapi p$page unreachable")
                    continue
                }
                val items = Em.stockNews(Json.tryParse(body))
                if (items.isEmpty()) {
                    notes.add("np-listapi p$page empty")
                    continue
                }
                firstOk = true
                // 翻页可能重复（东财有时把同一条挂两页），按 url 去重，保持时间序。
                for (it in items) if (merged.none { m -> m.url == it.url }) merged.add(it)
                if (merged.size >= n) break
            }
            if (firstOk) {
                // 第 2 页失败不影响第 1 页：仍回 Ok（宁可少几条，也不要整块变"资讯加载失败"），

                if (notes.isNotEmpty()) {
                    com.ceres.data.diag.RuntimeLog.warn("news", "$secid 分页部分失败：" + notes.joinToString("; ") + "（已回 ${minOf(merged.size, n)} 条）")
                }
                return Result.Ok(merged.take(n))
            }
        }

        // 2026-11-27：kuaixun 的 `getlist_102_ajaxResult_*` 全系 404（返回"页面不存在"HTML），
        // 发现页资讯因此整块取不到。改走 np-listapi 的「财经导读」栏目（column=345，免 Key、支持翻页）；
        // kuaixun 保留为最后兜底——它若哪天复活，也只是多一条来源，不影响主路径。
        val cols = Em.httpGet(Em.HOST_NEWS_LIST + Em.columnsNewsPath(n, 1), "https://finance.eastmoney.com/")
        if (cols != null) {
            val items = Em.columnsNews(Json.tryParse(cols))
            if (items.isNotEmpty()) return Result.Ok(items.take(n))
            notes.add("np-listapi col345 empty")
        } else {
            notes.add("np-listapi col345 unreachable")
        }
        val flash = Em.httpGet(Em.HOST_NEWS_FLASH + Em.flashNewsPath(n), "https://kuaixun.eastmoney.com/")
        if (flash != null) {
            val items = Em.flashNews(Json.parseLoose(flash))
            if (items.isNotEmpty()) return Result.Ok(items.take(n))
            notes.add("kuaixun empty")
        } else {
            notes.add("kuaixun unreachable（已知 404，仅兜底）")
        }
        return Result.Err("news failed: " + notes.joinToString("; "))
    }

    // ----------------------------------------------------------------- breadth

    override suspend fun breadth(): Result<Breadth> =
        cache.get("breadth", CacheKind.BREADTH, CacheCodecs.breadth) { breadthUncached() }

    private suspend fun breadthUncached(): Result<Breadth> {
        val notes = ArrayList<String>()

        // 涨跌停池是独立主机（push2ex，没被掐），和 clist 那一路并行发
        val date = tradingDate()
        val pools = coroutineScope {
            val zt = async(ioDispatcher) { Em.httpGet(Em.HOST_ZT + Em.ztPoolPath(date, 1)) }
            val dt = async(ioDispatcher) { Em.httpGet(Em.HOST_ZT + Em.dtPoolPath(date, 1)) }
            Pair(zt.await(), dt.await())
        }

        // one request, ~5400 rows, only the columns we count
        val path = "/api/qt/clist/get?pn=1&pz=6000&po=1&np=1&fltt=2&invt=2&ut=${Em.UT}" +
            "&fid=f3&fs=${Em.encode(Em.A_SHARE_FS)}&fields=f2,f3,f6,f12,f14"
        val em = emGet(Em.QUOTE_HOSTS, path)
        var up = -1
        var down = -1
        var flat = -1
        var amount = 0.0
        var limitUpFromRows = -1
        var limitDownFromRows = -1

        if (em != null) {
            val rows = Em.diffRows(Json.tryParse(em.second))
            // **这道"行数够不够一个市场"的闸属于这里，不属于报价路径**（2026-11-28 从 `quotesUncached` 移回）。
            //
            // 为什么必须是家数量级：clist 的 `pz=6000` 会被服务端夹到 100 行，拿这 100 行去数
            // 就是「100 涨 0 跌 0 平」——看起来像行情软件坏了，其实只数了一页。
            // 阈值取 [MIN_MARKET_ROWS]=1000（与 `HybridRepository.breadth()` 的 `>= 1000` 同一口径）：
            // 不足就**不认这一路**，往下走新浪二分（它按涨幅排序翻页，能给精确家数）。
            //
            // 报价路径（`quotesUncached`）一次只问 50 只，用同一个阈值是"恒真"的误判，那条腿因此
            // 每次都被自己判死——两者判据不同，闸不能共用（这就是"闸装错函数"的形状）。
            if (rows.size in 1 until MIN_MARKET_ROWS) {
                notes.add("eastmoney clist 只回了 ${rows.size} 行（不足一个市场，按截断处理）")
            } else if (rows.isNotEmpty()) {
                up = 0
                down = 0
                flat = 0
                for (r in rows) {
                    val pct = r.num("f3", 0.0)
                    val price = r.num("f2", 0.0)
                    amount += r.num("f6", 0.0)
                    val suspended = price <= 0.0 || r.get("f2")?.asStringOrNull() == "-"
                    when {
                        suspended || pct == 0.0 -> flat++
                        pct > 0.0 -> up++
                        else -> down++
                    }
                }
                limitUpFromRows = rows.count { it.num("f3", 0.0) >= 9.8 }
                limitDownFromRows = rows.count { it.num("f3", 0.0) <= -9.8 }
            } else {
                notes.add("eastmoney clist returned no rows")
            }
        } else {
            notes.add("eastmoney clist unreachable")
        }

        // fallback: sina serves the same market sorted by pct, so two binary searches over its pages
        // give the exact 涨/跌/平 split without downloading all ~5.6k rows.
        if (up < 0) {
            val split = sinaBreadth()
            if (split != null) {
                up = split.first
                flat = split.second
                down = split.third
                notes.add("counts from sina binary search")
            } else {
                notes.add("sina breadth fallback failed")
            }
        }
        if (up < 0) return Result.Err("breadth failed: " + notes.joinToString("; "))

        // exact limit counts only come from the pools; the clist page cannot tell 20% boards from 10% ones
        var limitUp = -1
        var limitDown = -1
        val zt = pools.first
        if (zt != null) {
            val tc = Json.tryParse(zt)?.path("data", "tc")?.asIntOr(-1) ?: -1
            if (tc >= 0) limitUp = tc else notes.add("zt pool no tc")
        } else {
            notes.add("zt pool unreachable")
        }
        val dt = pools.second
        if (dt != null) {
            val tc = Json.tryParse(dt)?.path("data", "tc")?.asIntOr(-1) ?: -1
            if (tc >= 0) limitDown = tc else notes.add("dt pool no tc")
        } else {
            notes.add("dt pool unreachable")
        }


        // 它给的是服务端 `total`（不是本页条数），参数 date_ms 用当日 0 点毫秒戳。
        if (HithinkClient.usable() && (limitUp < 0 || limitDown < 0)) {
            // `date_ms` 必须是**交易日**的 0 点：周末/节假日传自然日，服务端当天没有涨停池，
            // `total` 回 0 —— 而 0 在这里会被当"今天真的 0 只涨停"（R4 D-14）。休市就退上一个交易日。
            val day = runCatching {
                val t = MarketClock.todayKey()
                if (MarketClock.isTradeDay(t)) t else MarketClock.prevTradeDay(t)
            }.getOrNull()
            val dateMs = runCatching {
                java.time.LocalDate.parse(day ?: MarketClock.prevTradeDay())
                    .atStartOfDay(MarketClock.ZONE.toZoneId()).toInstant().toEpochMilli()
            }.getOrNull()
            if (limitUp < 0) {
                when (val r = HithinkClient.pool(HithinkClient.key(), "up", dateMs, 1)) {
                    // B-02：`total < 0` = 服务端没给总数（未知）；保持 -1，**绝不**拿本页条数（size=1 → 1）顶上。
                    is Result.Ok -> if (r.value.totalKnown) limitUp = r.value.total else notes.add("hithink zt pool 未给 total（保持未知）")
                    is Result.Err -> notes.add("hithink zt pool: " + r.message)
                }
            }
            if (limitDown < 0) {
                when (val r = HithinkClient.pool(HithinkClient.key(), "down", dateMs, 1)) {
                    is Result.Ok -> if (r.value.totalKnown) limitDown = r.value.total else notes.add("hithink dt pool 未给 total（保持未知）")
                    is Result.Err -> notes.add("hithink dt pool: " + r.message)
                }
            }
        }

        // if the pools said nothing, fall back to a pct threshold (10% boards; documented approximation).
        // 池子与阈值都拿不到时**保持 -1**（未知）——回退成 0 会让界面写成「涨停 0 家」，
        // 那是编数据；`Breadth.limitUpKnown=false` 让 UI 渲染「—」。
        if (limitUp < 0) limitUp = limitUpFromRows
        if (limitDown < 0) limitDown = limitDownFromRows

        return Result.Ok(Breadth(limitDown = limitDown, down = down, flat = flat, up = up, limitUp = limitUp, totalAmount = amount))
    }

    // --------------------------------------------------- breadth fallback (sina)

    /** changepercent column of one sina page (100 rows, sorted 涨幅降序), null on transport failure. */
    private fun sinaPagePcts(page: Int): List<Double>? {
        val body = Em.httpGet(Sina.rankUrl("hs_a", "changepercent", 0, page, Sina.PAGE_SIZE), Sina.REFERER)
            ?: return null
        val rows = Json.tryParse(body)?.asArray() ?: return emptyList()
        return rows.map { it.num("changepercent") }
    }

    /**
     * Index of the first row (0-based, over the whole descending-sorted market) that fails [pred].
     * `totalRows` is used when every row matches.
     */
    private fun sinaFirstViolation(totalRows: Int, pred: (Double) -> Boolean): Int? {
        val pages = (totalRows + Sina.PAGE_SIZE - 1) / Sina.PAGE_SIZE
        var lo = 1
        var hi = pages
        var page = pages + 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val pcts = sinaPagePcts(mid) ?: return null
            if (pcts.isEmpty()) {
                hi = mid - 1
                page = mid
                continue
            }
            if (pred(pcts[pcts.size - 1])) lo = mid + 1 else {
                page = mid
                hi = mid - 1
            }
        }
        if (page > pages) return totalRows
        val pcts = sinaPagePcts(page) ?: return null
        var i = 0
        while (i < pcts.size && pred(pcts[i])) i++
        return (page - 1) * Sina.PAGE_SIZE + i
    }

    /** (up, flat, down) from sina, or null when it cannot be established. */
    private fun sinaBreadth(): Triple<Int, Int, Int>? {
        val countBody = Em.httpGet(Sina.stockCountUrl("hs_a"), Sina.REFERER) ?: return null
        val total = (Json.tryParse(countBody)?.asStringOrNull() ?: countBody.trim().trim('"'))
            .toIntOrNull() ?: return null
        if (total <= 0) return null
        val nonPositiveStart = sinaFirstViolation(total) { it > 0.0 } ?: return null
        val negativeStart = sinaFirstViolation(total) { it >= 0.0 } ?: return null
        val up = nonPositiveStart
        val flat = negativeStart - nonPositiveStart
        val down = total - negativeStart
        if (up < 0 || flat < 0 || down < 0) return null
        return Triple(up, flat, down)
    }

    /**
     * 当前应该看哪一天的交易数据（yyyyMMdd）。
     *
     * 全项目只有 [com.ceres.data.clock.MarketClock] 有资格回答"今天是哪个交易日"：
     * 它固定 Asia/Shanghai（不吃设备时区）、优先用深交所月历（含调休）、
     * 节假日表只保留**已公告**年份且不可用时会把来源标成"未确认"。
     *
     * 这里原本有一份自己的 `Calendar.getInstance()` + `HOLIDAYS` 实现——重复表必然各自腐坏
     * （2027 年的安排没人会记得同时更新两处），已在 1.9.6 收敛为一次调用。
     */
    fun currentTradingDate(): String = tradingDate()

    /** push2ex 只认真实交易日；09:00 前它里面还是上一个交易日的池子。 */
    private fun tradingDate(): String = com.ceres.data.clock.MarketClock.dataSourceDay()

    // ----------------------------------------------------------------- capital

    /** 资金流：主力/超大/大/中/小单净额（元）。东财 stock/get f62/f66/f72/f78/f84 → 新浪 flzjtj。 */
    override suspend fun capital(secid: String): Result<Capital> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("capital(): empty secid")
        // 键里带 v2：2026-11-27 之前用 `stock/get` 解析出的那批数（主力 +3 元、小单 12.5 亿）已经写进
        // 过磁盘缓存，不换键的话修好之后仍会先读到旧值。旧键留在盘上自然过期，不主动删。
        return cache.get("capital:v2:$id", CacheKind.CAPITAL, null) { capitalUncached(id) }
    }

    private fun capitalUncached(id: String): Result<Capital> {
        val notes = ArrayList<String>()

        // 主路径：fflow/daykline 的当日最后一根（f52 主力 / f56 超大 / f55 大 / f54 中 / f53 小）。
        // 旧的 `stock/get` 只作兜底 —— 它对这批字段几乎不回值，解析出来是「+3 元主力」那种假数。
        val em = emGet(Em.QUOTE_HOSTS, Em.fflowPath(id))
        if (em != null) {
            val root = Json.tryParse(em.second)?.child("data")
            val c = Em.parseCapitalDayKline(id, root) ?: Em.parseCapital(id, root)
            if (c != null) return Result.Ok(c)
            notes.add("eastmoney fflow daykline has no rows")
        } else {
            notes.add("eastmoney fflow unreachable")
        }

        val code = Em.toSinaCode(id)
        if (code != null) {
            val body = Em.httpGet(Sina.moneyFlowUrl(code), Sina.REFERER)
            if (body != null) {
                val c = Sina.parseCapital(id, body)
                if (c != null) return Result.Ok(c)
                notes.add("sina MoneyFlow has no r0..r3")
            } else {
                notes.add("sina MoneyFlow unreachable")
            }
        } else {
            notes.add("no sina mapping for $id (港股/美股无资金流)")
        }

        return Result.Err("capital($id) failed: " + notes.joinToString("; "))
    }

    // ------------------------------------------------------------------ screen

    /**
     * 批量财报摘要：走 [FinancialSnapshot] 整批（13+13 请求拿全市场），不逐票打三表。
     *
     * 为什么不做成"逐票 fallback"：调用方（量化打分）要的是**同批可比**；逐票补漏会让同一批里
     * 一半用季度快照、一半用临时请求，既慢又不一致。快照里没有的票就如实缺席。
     */
    override suspend fun fundamentals(secids: List<String>): Result<Map<String, com.ceres.data.FundamentalBrief>> =
        withContext(Dispatchers.IO) {
            val ids = secids.map { it.trim() }.filter { it.isNotEmpty() }
            if (ids.isEmpty()) return@withContext Result.Ok(emptyMap())
            val snap = when (val r = com.ceres.data.eastmoney.FinancialSnapshot.loadCached()) {
                is com.ceres.data.Result.Ok -> r.value
                is com.ceres.data.Result.Err -> return@withContext Result.Err(
                    "财报快照不可用（datacenter 未返回报告期或整表为空）：${r.message}"
                )
            }
            val out = HashMap<String, com.ceres.data.FundamentalBrief>(ids.size)
            for (id in ids) {
                // secid → 6 位代码（只支持 A 股：0./1./2. 开头）
                val dot = id.indexOf('.')
                if (dot <= 0) continue
                val market = id.substring(0, dot)
                if (market != "0" && market != "1" && market != "2") continue
                val code = id.substring(dot + 1)
                // `1.000001`（上证指数）与 `0.000001`（平安银行）的 6 位代码相同：
                // 只按 6 位匹配会让"上证指数的 ROE"变成平安银行的 ROE（R4 D-15）。
                // 指数没有财报，直接跳过（如实缺席，不冒充）。
                if (Em.looksLikeIndex(id)) continue
                val b = snap.byCode[code] ?: continue
                out[id] = com.ceres.data.FundamentalBrief(snap.reportDate, b.roe, b.ocfToProfit, b.netProfit)
            }
            Result.Ok(out)
        }

    override suspend fun financials(secid: String): Result<FinancialReport> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("financials(): empty secid")
        return cache.get("fin:$id", CacheKind.FINANCIALS, CacheCodecs.financials) {
            val em = FinancialSource.load(id)
            // 同花顺三表只**补位**：em-dc 已给的字段一个都不覆盖（两家口径不同，覆盖会让同一张表出现两套数）。
            // 无 Key / 非 A 股 / 三表读不到时，直接把东财结果原样返回。
            if (!HithinkClient.usable() || !isPlainAShare(id)) return@get em
            val hk = runCatching { HithinkClient.financialReport(HithinkClient.key(), id, 8) }.getOrNull()
            if (hk !is Result.Ok) return@get em
            when (em) {
                is Result.Ok -> Result.Ok(mergeFinancials(em.value, hk.value))
                is Result.Err -> hk      // 东财整页失败时才整份换用它
            }
        }
    }

    /**
     * 把两份财报合并：按报告期对齐，**已非空的一律保留**，只填 null。
     *
     * 为什么不能"用新的覆盖旧的"：东财的毛利率是 `XSMLL`（按营收/成本口径算），同花顺是我们自己算的
     * `(营收-成本)/营收`，两者差 0.1~0.2pp 是常态；覆盖会让同一只票在两次刷新里数字跳变。
     */
    private fun mergeFinancials(a: FinancialReport, b: FinancialReport): FinancialReport {
        val byPeriod = LinkedHashMap<String, com.ceres.data.FinancialRow>()
        for (r in a.rows) byPeriod[r.period] = r
        for (r in b.rows) {
            val old = byPeriod[r.period]
            byPeriod[r.period] = if (old == null) r else old.copy(
                revenue = old.revenue ?: r.revenue,
                netProfit = old.netProfit ?: r.netProfit,
                grossMargin = old.grossMargin ?: r.grossMargin,
                roe = old.roe ?: r.roe,
                debtRatio = old.debtRatio ?: r.debtRatio,
                eps = old.eps ?: r.eps,
                ocf = old.ocf ?: r.ocf,
            )
        }
        val merged = byPeriod.values.sortedByDescending { it.period }.take(8)
        return FinancialReport(merged, if (a.rows.size >= b.rows.size) a.source else "${a.source}+hithink")
    }



    override suspend fun screen(filter: ScreenFilter): Result<List<Quote>> {
        return when (val r = screenResult(filter)) {
            is Result.Ok -> Result.Ok(r.value.quotes)
            is Result.Err -> r
        }
    }


    override suspend fun screenEx(filter: ScreenFilter): Result<ScreenResult> = screenResult(filter)

    /**
     * `screen()` 与 `screenEx()` 的**共同实现**（同一缓存键、同一份口径）。
     *
     * 为什么必须共用：两个入口若各算一次口径，`screen()`（只要行情）和 `screenEx()`（要 note）
     * 就会各自往同一个 key 里写不同 payload —— 谁后写谁生效，于是 `scannedFull` 会随调用顺序抖动。
     */
    private suspend fun screenResult(filter: ScreenFilter): Result<ScreenResult> {
        val key = "screen:" + filter + "|" + com.ceres.data.screen.LocalScreen.statusKey()
        // 显式写类型：这里缓存的**不是行情**而是"行情 + 这次取数的口径"（note/scannedFull），
        // 换回 `CacheCodecs.quotes` 就会让 scannedFull 在命中缓存时退化成"从空 notes 推出 true"。
        val codec: com.ceres.data.CacheCodec<ScreenResult> = CacheCodecs.screen
        return cache.get(key, CacheKind.SCREEN, codec) {
            val notes = ArrayList<String>()
            when (val r = screenUncached(filter, notes)) {
                is Result.Err -> r
                is Result.Ok -> Result.Ok(screenResultOf(r.value, notes))
            }
        }
    }

    /**
     * 把"行情 + 这次取数的 notes"折成带口径的 [ScreenResult]。
     *
     * 判据（**只在 fetch 闭包里跑**，所以 `notes` 一定是这次取数写的）：
     *  · 出现 `sample=` → 走了取样轴，**一定不是全市场**，note 说清按哪个轴取了多少只；
     *  · 出现 `取样被截断` → 翻页到上限，命中可能不全（`scannedFull` 仍是 false）；
     *  · 都没有 → 东财是"按板块/全表取一遍再本地过滤"，此时 note 为 null **且** `scannedFull = true`。
     *    （板块过滤成分股是完整的，所以 note 留空是对的；`note == null` 与"扫全"是两件事，
     *    这里是唯一能同时给出两者的地方。）
     */
    private fun screenResultOf(quotes: List<Quote>, notes: List<String>): ScreenResult {
        val sample = notes.firstOrNull { it.startsWith("sample=") }
        val truncated = notes.any { it.contains("取样被截断") }
        val note = when {
            sample == null -> null
            else -> {
                val label = humanAxisLabel(sample.substringAfter(" via ", "").trim())
                val n = sample.removePrefix("sample=").substringBefore(' ').trim()
                "按「" + label + "」取样的 " + n + " 只（非全市场）" +
                    if (truncated) "，取样被截断，命中可能不全" else ""
            }
        }
        return ScreenResult(quotes = quotes, note = note, scannedFull = sample == null)
    }

    /** 把取样轴名翻成人话：`成交额降序` → `成交额从大到小`；认不出的原样返回。 */
    private fun humanAxisLabel(label: String): String = when {
        label.isEmpty() -> "成交额"
        label.endsWith("降序") -> label.removeSuffix("降序") + "从大到小"
        label.endsWith("升序") -> label.removeSuffix("升序") + "从小到大"
        else -> label
    }

    private suspend fun screenUncached(f: ScreenFilter, notesOut: MutableList<String>? = null): Result<List<Quote>> {
        val limit = f.limit.coerceIn(1, 200)

        // 板块过滤：候选集先收缩到板块成分（新浪 getHQNodeData 不支持多条件，只能 join）
        // as of 2026-12-12 复测：`BoardConstituentsProbe`（full）能跑通即说明这条 join 路径仍有效。
        if (f.boards.isNotEmpty()) {
            val uni = boardUniverse(f.boards)
                ?: return Result.Err("screen() 板块过滤失败：没有匹配到板块 " + f.boards.joinToString(",") +
                    "（boards() 返回的 code/name 才是可用的）")
            val hits = applyFilter(uni, f).take(SCREEN_RETURN_MAX)
            return Result.Ok(hits)
        }

        val notes = ArrayList<String>()
        val sample = sampleUniverse(f, SCAN_ROWS, notes)
        notesOut?.addAll(notes)
        if (sample.isEmpty()) return Result.Err("screen() failed: " + notes.joinToString("; "))
        // 这一层不做最终截断：take(limit) 若按本层排序来切，就和 UI 的
        // sortByKey(...).take(limit) 不是同一批股票（例如「涨停回踩」按成交额排，这里却按涨幅排）。
        // 数据层只负责「符合条件 + 已按筛选主字段排序」的候选，取前 N 交给调用方（体积由 SCREEN_RETURN_MAX 兜住）。
        return Result.Ok(applyFilter(sample, f).take(SCREEN_RETURN_MAX))
    }

    /**
     * 抓样本：按最"能切干净"的那个条件选排序轴，并一直翻页到该字段越过边界为止。
     *
     * 为什么固定 N 行 + 单向排序会错（2026-11-23 实测四种错法）：
     *  · 按涨幅降序取 500 行 → 「超跌反弹（-9.5%~-3%）」命中 0（跌幅股一只都进不来）；
     *  · 每轴只取 125 行 → 「放量突破（+3~+9.5%）」从 36 掉到 0（目标行落在第 126~250 行）；
     *  · 一律按成交额取 → 「低估值蓝筹」的 23 只全来自高成交股，PE 更低的冷门股没进样本；
     *  · 「涨停回踩（+0.5~+6%）」夹在涨停与微涨之间，谁取前 N 行都够不着。
     *
     * 改成沿硬边界翻页，区间条件就能取全：
     *  · 有 minAmount → 按成交额降序，翻到成交额 < 下界为止（命中必然在榜里）；
     *  · maxPct <= 0 → 按涨幅升序翻到 > 上界；纯正向区间按涨幅降序翻到 < 下界；
     *  · 有 minTurnover → 按换手降序翻到 < 下界；有市值下界 → 按市值降序翻到 < 下界。
     * 翻页有上限（[SCREEN_MAX_PAGES]），到顶就收手并在 notes 写明"取样被截断"，绝不假装扫过全市场。
     */
    private suspend fun sampleUniverse(f: ScreenFilter, rows: Int, notes: MutableList<String>): List<Quote> {
        val axis = pickAxis(f)
        val acc = ArrayList<Quote>(rows * 2)
        var page = 1
        var lastValue = Double.NaN

        // 真机上 TDX 不可用/超时时筛选走这条新浪榜单取样路径，而它此前全无进度上报 —— 界面只能退成不定长条。
        com.ceres.data.perf.ScanProgress.start("榜单取样", SCREEN_MAX_PAGES)
        try {
        while (page <= SCREEN_MAX_PAGES) {
            com.ceres.data.perf.ScanProgress.step(page)
            val body = Em.httpGet(Sina.rankUrl("hs_a", axis.sort, axis.asc, page, Sina.PAGE_SIZE), Sina.REFERER)
            if (body == null) {
                notes.add("sina " + axis.sort + "/" + axis.asc + " p" + page + " unreachable")
                break
            }
            val list = Sina.rowsToQuotes(Json.tryParse(body)?.asArray() ?: emptyList())
            if (list.isEmpty()) break
            acc.addAll(list)
            val v = axis.read(list.last())
            if (!v.isNaN()) lastValue = v
            if (axis.crossed(lastValue)) {
                notes.add(axis.label + " 翻到 p" + page + " 越过边界（" + axis.sort + " " + fmtAxis(lastValue) + "）")
                break
            }
            page++
        }
        } finally {
            com.ceres.data.perf.ScanProgress.clear()
        }
        if (acc.isEmpty()) {
            notes.add("eastmoney+sina 全部不可达")
            return emptyList()
        }
        if (page > SCREEN_MAX_PAGES) {
            notes.add(axis.label + " 到翻页上限 " + SCREEN_MAX_PAGES + " 页，取样被截断（非全市场）")
        }
        val merged = LinkedHashMap<String, Quote>(acc.size * 2)
        acc.forEach { merged[it.secid] = it }
        notes.add("sample=" + merged.size + " rows via " + axis.label)
        return merged.values.toList()
    }

    private fun fmtAxis(v: Double): String = if (v.isNaN()) "-" else "%.2f".format(v)

    /**
     * 选排序轴。每个轴自带"越界判据"。
     * 优先级按切得干净的程度：成交额下界（命中必有成交额）> 涨跌幅区间 > 换手下界 > 市值下界 > 成交额兜底。
     */
    private fun pickAxis(f: ScreenFilter): Axis {
        f.minAmount?.let { lo -> return Axis("amount", 0, "成交额降序", "minAmount") { q -> q.amount }.withBound(lo, false) }
        val lo = f.minPct
        val hi = f.maxPct
        if (lo != null && hi != null && hi <= 0.0) {
            return Axis("changepercent", 1, "涨幅升序", "maxPct") { q -> q.pct }.withBound(hi, true)
        }
        if (lo != null && lo >= 0.0) {
            return Axis("changepercent", 0, "涨幅降序", "minPct") { q -> q.pct }.withBound(lo, false)
        }
        f.minTurnover?.let { t -> return Axis("turnoverratio", 0, "换手降序", "minTurnover") { q -> q.turnover }.withBound(t, false) }
        f.minMarketCap?.let { c -> return Axis("mktcap", 0, "市值降序", "minMarketCap") { q -> q.marketCap }.withBound(c, false) }
        f.maxMarketCap?.let { c -> return Axis("mktcap", 1, "市值升序", "maxMarketCap") { q -> q.marketCap }.withBound(c, true) }
        return Axis("amount", 0, "成交额降序", "none") { q -> q.amount }
    }

    /**
     * 一个取样轴：怎么排（[sort]/[asc]）、读哪一列（[read]）、翻页的停止判据。
     * `bound` 为 NaN 表示不靠这个轴切，只取一页兜底。
     */
    private class Axis(
        val sort: String,
        val asc: Int,
        val label: String,
        val reason: String,
        val read: (Quote) -> Double,
    ) {
        var bound: Double = Double.NaN
        var boundUp: Boolean = false

        fun withBound(v: Double, up: Boolean): Axis = also { bound = v; boundUp = up }

        /** 越界判据：升序轴翻到 > 上界即越界，降序轴翻到 < 下界即越界。 */
        fun crossed(last: Double): Boolean = when {
            last.isNaN() || bound.isNaN() -> false
            boundUp -> last > bound
            else -> last < bound
        }
    }

    private fun screenFid(f: ScreenFilter): String = when {
        f.minPct != null || f.maxPct != null -> "f3"
        f.minTurnover != null || f.maxTurnover != null -> "f8"
        else -> "f6"
    }

    private fun screenSort(f: ScreenFilter): String = when {
        f.minPct != null || f.maxPct != null -> "changepercent"
        f.minTurnover != null || f.maxTurnover != null -> "turnoverratio"
        else -> "amount"
    }

    /** 板块名/代码 → 成分股（最多 3 个板块、每个 100 只）。 */
    private suspend fun boardUniverse(boards: List<String>): List<Quote>? {
        val wanted = boards.map { it.trim() }.filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return null
        val catalog = ArrayList<Board>()
        for (kind in BoardKind.values()) {
            catalog.addAll(boards(kind, 200).orNull() ?: emptyList())
        }
        val matched = catalog.filter { b -> wanted.any { w -> b.code == w || b.name == w || b.name.contains(w) } }
            .distinctBy { it.code }
            .take(3)
        if (matched.isEmpty()) return null
        val out = LinkedHashMap<String, Quote>()
        for (b in matched) {
            val members = constituents(b.code, 100).orNull() ?: continue
            for (q in members) out[q.secid] = q
        }
        return if (out.isEmpty()) null else out.values.toList()
    }

    /** 判据只有一份：见 [com.ceres.data.screen.LocalScreen]（2026-12-17 提取，避免两份实现漂移）。 */
    private fun applyFilter(source: List<Quote>, f: ScreenFilter): List<Quote> =
        com.ceres.data.screen.LocalScreen.filter(source, f)

    // ----------------------------------------------------------------- warmup

    /**
     * 启动预热：并行拉一次首页/自选/板块/榜单/热搜，把内存和磁盘缓存先填上，之后进页面就是命中。
     * 幂等（全部走缓存，重复调用只是命中）、失败静默（每个任务自己 catch 掉）。
     */
    override suspend fun warmup(watchlist: List<String>) {
        val ids = watchlist.map { it.trim() }.filter { it.isNotEmpty() }
        val tasks = ArrayList<suspend () -> Unit>(6)
        tasks.add { indices() }
        if (ids.isNotEmpty()) tasks.add { quotes(ids) }
        tasks.add { boards(BoardKind.INDUSTRY, 12) }
        tasks.add { boards(BoardKind.CONCEPT, 12) }
        tasks.add { rank(RankKind.GAINERS, 20) }
        tasks.add { hotSearch() }
        coroutineScope {
            for (t in tasks) {
                launch(ioDispatcher) {
                    try {
                        t()
                    } catch (ignored: Throwable) {
                        // 预热失败不影响任何界面，安静退出
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ detail

    /**
     * 详情页聚合：quote / trends / bars / book / news 五段**并行**（原来是一段一段串行 await）。
     * 每段自己走缓存，所以二次进入时基本全是命中。
     */
    override suspend fun detail(secid: String): Result<StockDetail> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("detail(): empty secid")
        return cache.get("detail:$id", CacheKind.DETAIL, null) { detailUncached(id) }
    }

    /**
     * 个股快照层（quote + 涨停价等）：TTL 1s、不落盘。单独暴露出来，让 UI 可以把"每秒变化的价格/盘口"
     * 和"偶尔才变的 K 线/资讯"分开轮询，不必每秒重算整个 StockDetail。
     */
    suspend fun quoteSnapshot(secid: String): Result<Quote> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("quoteSnapshot(): empty secid")
        val r = cache.get("snap:$id", CacheKind.SNAPSHOT, CacheCodecs.quotes) {
            val q = snapshot(id) ?: quotes(listOf(id)).orNull()?.firstOrNull()
            if (q != null) Result.Ok(listOf(q)) else Result.Err("snapshot($id) failed: no quote from eastmoney/tencent/sina/ths")
        }
        val one = r.orNull()?.firstOrNull()
        return if (one != null) Result.Ok(one) else Result.Err((r as? Result.Err)?.message ?: "snapshot($id) failed")
    }

    private suspend fun snapshotCached(id: String): Quote? = quoteSnapshot(id).orNull()


    suspend fun fillValuation(secid: String, q: Quote): Quote {
        if (!isPlainAShare(secid)) return q
        if (q.pe > 0.0 && q.pb > 0.0) return q
        var out = q
        // ① 同花顺估值（有 Key 才走）
        if (HithinkClient.usable()) {
            val v = runCatching {
                val r = cache.get("val:$secid", CacheKind.VALUATION, com.ceres.data.hithink.HithinkCodecs.valuations) {
                    HithinkClient.valuations(HithinkClient.key(), listOf(secid))
                }
                when (r) {
                    is Result.Ok -> r.value[secid]
                    is Result.Err -> null
                }
            }.getOrNull()
            out = HithinkClient.fillFromValuation(out, v)
        }
        // ② 东财批量报价（免 Key；带 f9/f23/f20/f21/f8/f7）
        if (out.pe <= 0.0 || out.pb <= 0.0 || out.marketCap <= 0.0) {
            val em = runCatching { quotes(listOf(secid)).orNull()?.firstOrNull() }.getOrNull()
            if (em != null && em.pe > 0.0) {
                out = out.copy(
                    pe = if (out.pe > 0.0) out.pe else em.pe,
                    pb = if (out.pb > 0.0) out.pb else em.pb,
                    marketCap = if (out.marketCap > 0.0) out.marketCap else em.marketCap,
                    floatCap = if (out.floatCap > 0.0) out.floatCap else em.floatCap,
                    turnover = if (out.turnover > 0.0) out.turnover else em.turnover,
                )
            }
        }
        return out
    }


    private suspend fun detailUncached(id: String): Result<StockDetail> = coroutineScope {
        val quoteD = async(ioDispatcher) { snapshotCached(id) }
        val trendD = async(ioDispatcher) { trends(id, 1).orNull() ?: emptyList<TrendPoint>() }
        val barD = async(ioDispatcher) { bars(id, 101, 60).orNull() ?: emptyList<Bar>() }
        val bookD = async(ioDispatcher) { book(id).orNull() }
        val newsD = async(ioDispatcher) { news(id, 10).orNull() ?: emptyList<NewsItem>() }
        // 分红/公司简介：一天变不了一次，[CompanySource] 自己带 24h 内存缓存，
        // 所以这里可以跟着 detail 一起并行取，不会让 1 秒轮询变成 6 个请求。
        val companyD = async(ioDispatcher) { CompanySource.load(id) }

        // 它自己按接口 TTL 落盘（daily_basic 1h），所以 1 秒轮询不会变成 1 秒一次请求；
        // 无 token 时 [TushareEnrich] 直接返回 null，连"未配置"的日志都不会刷。
        val enrichD = async(ioDispatcher) { runCatching { TushareEnrich.quoteExtras(id) }.getOrNull() }
        // 同花顺估值腿（配了 Key 才走）：A 股 PE(TTM)/PE(MRQ)/PB。它**没有**市值/股息率
        // （文档 `valuations/snapshot.md` 只有 pe_ttm/pe_mrq/pb_mrq/ps_ttm/pcf_ttm），所以只补 pe/pb。
        // 顺序上 tushare 是"慢速补字段"，hithink 是 HTTP 即时；两者都只填空位，不覆盖主源。
        val hkValuationD = if (HithinkClient.usable() && isPlainAShare(id)) {
            async(ioDispatcher) {
                runCatching {
                    // 走统一的 CacheKind.VALUATION（6h 内存/24h 磁盘），**不写私有 TTL**：
                    // 同一只票一天里被打开十次也只打一次接口，配额留给真正的刷新。
                    val r = cache.get("val:$id", CacheKind.VALUATION, com.ceres.data.hithink.HithinkCodecs.valuations) {
                        HithinkClient.valuations(HithinkClient.key(), listOf(id))
                    }
                    when (r) {
                        is Result.Ok -> r.value[id]
                        is Result.Err -> null
                    }
                }.getOrNull()
            }
        } else {
            null
        }

        val quote = quoteD.await()
        if (quote == null) {
            return@coroutineScope Result.Err("detail($id) failed: no quote from eastmoney/tencent/sina")
        }
        val company = companyD.await()
        val extras = enrichD.await()
        val hkV = hkValuationD?.await()
        // 补字段只填空位：主源（通达信/腾讯）给的 PE/市值保持原样，第三方只补 0。
        var enrichedQuote = if (extras == null) quote else quote.copy(
            pe = if (quote.pe > 0.0) quote.pe else extras.peTtm ?: 0.0,
            pb = if (quote.pb > 0.0) quote.pb else extras.pb ?: 0.0,
            marketCap = if (quote.marketCap > 0.0) quote.marketCap else extras.totalMvYuan ?: 0.0,
            floatCap = if (quote.floatCap > 0.0) quote.floatCap else extras.circMvYuan ?: 0.0,
        )
        enrichedQuote = HithinkClient.fillFromValuation(enrichedQuote, hkV)
        Result.Ok(
            StockDetail(
                quote = enrichedQuote,
                dividendPctTtm = extras?.dividendPctTtm ?: 0.0,
                dividendPctKnown = extras?.dividendPctTtm != null,
                trends = trendD.await(),
                bars = barD.await(),
                book = bookD.await(),
                news = newsD.await(),
                dividendPerShare = company.dividendPerShare,
                dividendYear = company.dividendYear,
                dividendKnown = company.dividendKnown,
                profile = company.profile,
            )
        )
    }

    // ------------------------------------------------------------------ helpers


    private fun noSourceReached(op: String, notes: List<String>): String {
        val tries = "行情源暂不可达（已尝试 东方财富/腾讯财经/新浪财经/同花顺）"
        val detail = if (notes.isEmpty()) "" else "： " + notes.take(3).joinToString("； ")
        return "$op $tries$detail"
    }

    /** Result.Ok value, or null for Result.Err — keeps the fallback code readable. */
    @Suppress("UNCHECKED_CAST")
    /**
 * 行情口径归一（v1.7.0 B2/B4/B5）：转债张→手、指数成交量按 amount 反推、tdx 静态 PE 置 0。
 * 每条腿的返回值都过这里，保证 UI 与回归看到的是同一个口径。
 */
private fun Result<List<Quote>>.normalized(): Result<List<Quote>> = when (this) {
    is Result.Ok -> Result.Ok(value.map { com.ceres.data.units.Units.normalizeQuote(it, "eastmoney") })
    is Result.Err -> this
}

private fun <T> Result<T>.orNull(): T? = (this as? Result.Ok<T>)?.value

    private fun <T> Result<T>.reason(): String = (this as? Result.Err)?.message ?: "unknown error"


    private fun noteOf(base: String): String {
        val why = com.ceres.data.eastmoney.Em.blockedReason()
        return if (why.isNullOrBlank()) "$base unreachable" else "$base 未发出（$why）"
    }

}
