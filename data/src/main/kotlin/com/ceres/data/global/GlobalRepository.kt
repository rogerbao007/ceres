package com.ceres.data.global

import com.ceres.data.Bar
import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.Breadth
import com.ceres.data.CacheCodecs
import com.ceres.data.CacheKind
import com.ceres.data.Capital
import com.ceres.data.LatencySample
import com.ceres.data.MarketMode
import com.ceres.data.toClockMarket
import com.ceres.data.MarketRepository
import com.ceres.data.NewsItem
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.QuoteBatch
import com.ceres.data.RankKind
import com.ceres.data.RepoCache
import com.ceres.data.Result
import com.ceres.data.ScreenFilter
import com.ceres.data.CacheCounters
import com.ceres.data.SearchHit
import com.ceres.data.StockDetail
import com.ceres.data.Trade
import com.ceres.data.TrendPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import com.ceres.data.SearchScope


/**
 * 港美行情的"残缺补齐"判据（T-011，2026-12-09）。
 *
 * 抽成独立的纯函数而不是留在 `quotes0` 里内联，是为了**能被探针钉住**：
 * 内联时"缺哪些标的"这一步没有任何断言，改错了（比如漏掉 `none{}` 反向判断）
 * 只是补齐永远不触发，而界面看上去仍然"有数据"——不可见。
 *
 * 这个对象只做判断，不发请求；发请求仍在 `GlobalRepository.quotes0` 出口。
 */
internal object GlobalQuoteFill {

    /**
     * 请求了 [want] 这些 secid，腿只回了 [got] 这些 → 还缺哪些。
     *
     * 判据按 **secid 精确匹配**，不做代码前缀/别名归一化：腿侧 `bindToRequested`
     * （`GlobalRepository._rebind`）已经做过归一化，到这里还匹配不上就真的没有。
     * 返回顺序沿用 [want]（页面按下标对行，补齐不许改变行序）。
     */
    fun missing(want: List<String>, got: List<com.ceres.data.Quote>): List<String> {
        if (want.isEmpty()) return emptyList()
        val have = HashSet<String>(got.size)
        got.forEach { have.add(it.secid) }
        return want.filter { it !in have }
    }

    /**
     * 这一组缺失标的是否**该去补**（冷却判定）。
     *
     * 为什么需要冷却：缺的那只通常是"源就没有"（停牌/退市/代码错/不属于本市场），
     * 补也补不到；不冷却的话每次页面刷新都多打一轮腿，把配额白烧掉
     * （`sina-us`/`sina-hk` 各 4 QPS，一轮补齐就能吃掉一半）。
     *
     * @param lastAttemptMs 上一次尝试时刻，null 表示从没试过
     * @param nowMs 当前时刻
     * @param cooldownMs 两次尝试的最小间隔
     */
    fun shouldAttempt(lastAttemptMs: Long?, nowMs: Long, cooldownMs: Long): Boolean {
        // 先判 null，再判间隔：null 时若走 `now - it` 会 NPE（Kotlin 拒绝，但语义要写清）
        if (lastAttemptMs == null) return true
        // 间隔为负（时钟回拨/NTP 校时往回调）**当作冷却已过**：直接比 `>=` 会让差值为负、

        // "这几只永远是 —"，而日志里连一次尝试都看不到）。放行一次之后下面的
        // `FILL_AT[fillKey] = t` 会把基准改成新的小值，之后照常按 30s 冷却。
        val delta = nowMs - lastAttemptMs
        return delta < 0L || delta >= cooldownMs
    }

    /**
     * 把补齐结果并回原结果，**顺序以 [want] 为准**。
     *
     * 为什么不能简单 `got + extra`：页面按下标对行（`OrderedQuotes`），
     * 补齐的那几只若排在末尾，界面上会错行（价格落到别人的名字上）。
     * 这里用 secid 建索引后按 [want] 重排，重复 secid 以后到的为准。
     */
    fun merge(want: List<String>, got: List<com.ceres.data.Quote>,
              extra: List<com.ceres.data.Quote>): List<com.ceres.data.Quote> {
        val byId = HashMap<String, com.ceres.data.Quote>(got.size + extra.size)
        got.forEach { byId[it.secid] = it }
        extra.forEach { byId[it.secid] = it }
        return want.mapNotNull { byId[it] }
    }
}

class GlobalRepository(
    val mode: MarketMode,
    cacheDir: File? = defaultCacheDir(mode),
    private val io: CoroutineDispatcher = com.ceres.data.perf.Pools.net,
) : MarketRepository, AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + io)
    private val ticks = MutableStateFlow(0L)

    /**
     * 最近一次拿到的逐只报价（只在本市场内有效）。
     *
     * 为什么需要它：`indices()` 实现是 `quotes(mode.indices)`，而 `quotes()` 的缓存键是
     * **整批 secid 排序后拼起来的串**，所以"指数 3 只"和"自选 10 只"是两个不同的键 →
     * 每 3 秒各发一次请求打同一个源。期货盘中的实测后果（2026-11-25 14:34 样张
     * `shots/live-fut-watchlist.png`）：列表 10 行全有数据，指数条却是空的，
     * 顶上还挂着「数据源在限流」——同一份数据被自己抢了一次额度。
     * 有了这张表，`indices()` 能直接用列表那一次的结果，不再额外发请求。
     */
    private val lastQuote = java.util.concurrent.ConcurrentHashMap<String, com.ceres.data.Quote>()

    /**
     * 最近一次"这个数据集是被哪条腿给的"（只记最后赢家，不记历史）。
     *
     * 存在的理由：港美有些数据段是**复用**出来的，自己不发起取数，于是 `_noteWin` 没人调、
     * `PageBundle.parts[].leg` 恒为空（2026-12-04 实测 `HK/WATCHLIST/INDICES leg=（空）`）。
     * 例如 `indices()` 发现列表轮询刚取过这几只就直接返回 —— 这段的腿其实是 `QUOTES` 的赢家。
     * 记成"那一次真正的赢家"而不是硬写 `tencent`：行情可能由新浪/twelvedata/finnhub 赢，
     * 写死就是把别人的功劳记到腾讯头上。
     */
    /**
     * **跨实例**记住"这个市场这个数据集上一次是谁给的"。
     *
     * 为什么不能是实例字段（2026-12-04 实测）：探针/切市场每次 `new` 一个仓库，实例表就空了；
     * 而这时缓存**已经命中**（`cache.get` 不再跑 `quotesUncached`，`_noteWin` 也就不执行），
     * 于是新实例既没有 `lastWin` 也没有 tag → `parts["QUOTES"].leg` 空。
     * 症状是"冷缓存一遍全绿、热缓存一遍全红"，连跑三次得分 34/59/54 —— 典型的按状态漂的判据。
     */
    private fun lastWinKey(dataset: String) = mode.tag + "|" + dataset.uppercase()

    /** 每有一条数据真正落进缓存就 +1，UI 的"最后更新"用它（和 A 股仓库同一个语义）。 */
    val refreshTicks: StateFlow<Long> = ticks

    private val cache = RepoCache(
        dir = cacheDir,
        // 账本层名带市场后缀：四个市场各自一份 RepoCache/LocalStore，名字一样会互相顶掉，
        // 账本上的总量就只剩最后一个市场（诊断面板"磁盘只用了 0.8%"正是这么来的）。
        ledgerTag = ":" + mode.tag,
        scope = scope,
        quotaBytes = RepoCache.DEFAULT_DISK_QUOTA_BYTES,
        onStored = { ticks.value = ticks.value + 1 },
        // 港股/美股/期货的"日 K"一天只出一个新点、分时也更慢：沿用 A 股那张表会让详情页
        // 每秒去重拉一份不会变的 K 线（多耗流量、还可能被源限流）。
        ttlOverrides = mapOf(
            CacheKind.TRENDS to 20_000L,
            CacheKind.BARS to 6 * 60 * 60 * 1000L,
            CacheKind.QUOTES to 3_000L,
            CacheKind.INDICES to 3_000L,
            CacheKind.HOT to 10 * 60 * 1000L,
        ),
    )

    /**
     * 骨架（港美期货 2026-11-26）。
     *
     * 以前骨架只有 A 股有（`HybridRepository` 是唯一消费者），港美期货切市场时是"全空屏等网络"：
     * 腾讯 107–439ms、新浪 235–298ms，而 A 股靠骨架 4ms 出行。
     *
     * 文件落在 `<cacheDir>/skel/<market>/<数据集>.sk`：cacheDir 本身已按市场分
     * （`<base>/global/hk|us|fut`），再加一层 market 是为了让"人肉看目录"时也不会把
     * 港股的 quotes.sk 误当 A 股的 —— 8MB 上限与 `CapacityLedger` 都是共用的。
     */
    private val skeletons = com.ceres.data.local.SkeletonStore(cacheDir, ledgerTag = ":" + mode.tag)

    /** 写骨架（走 `os-local`，tmp+rename、2 秒节流都在 [SkeletonStore.write] 里）。 */
    /** 骨架被"顶"过的批次 → 上次时刻（同批 10 秒内不再用骨架顶）。 */
    private val skeletonServed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 骨架命中计数（按数据集）：`quotes` / `trends` / `bars` 各一个。
     *
     * 为什么要数：`PrefetchPlanner.ledger()` 只说明"入队了几个、完成了几个"，
     * **完全不能证明热开那一次真的走了骨架**——预取跑得再勤，首帧也可能因为骨架没落盘/名字不对
     * 而整页走网络。命中率=命中次数÷热开次数，是这一刻唯一能反驳"预取白跑了"的数字。
     */
    private val skeletonHitByKind = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun countSkeletonHit(kind: String) {
        skeletonHitByKind.merge(kind, 1) { a, b -> a + b }
    }

    /**
     * "这只票这个周期**全历史本来就只有这么多根**"的进程内备忘（`secid|klt` → 根数）。
     *
     * 用途只有一个：让骨架的"条数不足不许顶替"对次新股/新 ETF 不误伤 —— 那些票要 240 根、
     * 源也只给得出 60 根，若严格按"骨架 < 请求数就走网络"，它们每次开页都会白打一次网络，
     * 而且永远修不好（网络也给不出更多）。所以拉到"少于请求数"的结果时记一笔，
     * 下次骨架只要达到这个上限就算够。**不落盘**：不同机器/不同时间的上市口径可能变，
     * 记错了最多让这一进程少顶一次，下个进程重新测。
     */
    private val shortHistory = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 骨架命中台账（`quotes`/`trends`/`bars` → 次数）。诊断与探针用。 */
    fun skeletonHits(): Map<String, Int> = skeletonHitByKind.toMap()

    /** 清命中台账（探针在"冷开→热开"之间清零，才能把两段分开算）。 */
    fun resetSkeletonHits() {
        skeletonHitByKind.clear()
    }

    /** 骨架文件名里的 secid 片段（`.` `:` 之类不能进文件名）。 */
    private fun safeCode(secid: String): String = secid.replace(Regex("[^A-Za-z0-9]"), "_")

    /**
     * 分时骨架的文件名：**带 secid 与日期**。
     *
     * 原来三类骨架都用"数据集名"当文件名（`trends.sk`），于是同一个市场里后写的会把先写的顶掉：
     * 页面上先看 00700 再看 09988，09988 拿到的是 00700 的曲线（值不校验的典型）。
     * 日期进文件名是第二道闸：昨天收盘落的那份今天压根匹配不上，不用依赖"末点时刻"去猜。
     */
    private fun skelTrends(secid: String, days: Int): String =
        "trends-" + safeCode(secid) + "-" + days + "-" + com.ceres.data.clock.MarketClock.todayKey()

    /** 日 K 骨架文件名：带 secid 与 klt（同理，原来 `bars.sk` 会让不同票/不同周期互相覆盖）。 */
    private fun skelBars(secid: String, klt: Int): String =
        "bars-" + safeCode(secid) + "-" + klt +
            // 单位版本：旧骨架可能含"手口径/缺列兜底 HANDS"的歧义行（见 `barsCacheKey()`），不读它。
            if (mode == com.ceres.data.MarketMode.HK || mode == com.ceres.data.MarketMode.US) "-u2s" else ""

    private fun skeletonCooled(key: String): Boolean =
        System.currentTimeMillis() - (skeletonServed[key] ?: 0L) > SKELETON_COOLDOWN_MS

    /**
     * 写行情骨架：**合并**而不是覆盖。
     *
     * 为什么（2026-11-26 实测）：`skel/hk/quotes.sk` 是自选/指数/榜单共用的**一个**文件。
     * 原来每次写都拿"本次请求的那几只"整份覆盖 → 冷开时写了自选 3 只 + 指数 3 只，
     * 热开时骨架分支的后台刷新只请求了自选 3 只，一写就把指数从文件里抹掉；
     * 下一次开页指数那条腿只能走网络（WATCHLIST 页稳定态热开 http=1 的真因，
     * 数字上就是"骨架命中 quotes=1 但仍有 1 个请求"）。
     * 合并规则：**新值覆盖旧值**（同一个 secid 以本次为准），旧文件里其它 secid 保留。
     */
    private fun writeQuotesSkeleton(fresh: List<Quote>) {
        if (fresh.isEmpty()) return
        val old = runCatching {
            skeletons.read("quotes", com.ceres.data.local.GlobalSkeletons.quotes, mode.tag)?.value
        }.getOrNull().orEmpty()
        val merged = LinkedHashMap<String, Quote>(old.size + fresh.size)
        old.forEach { merged[it.secid] = it }
        fresh.forEach { merged[it.secid] = it }
        writeSkeleton("quotes", merged.values.toList())
    }

    /**
     * 骨架**文件**这么久内落过盘 → 顶完就够，别为"新鲜"再打一次网络。
     *
     * 名字里的 FILE 不能省：`HybridRepository.SKELETON_FRESH_MS` 是另一个意思
     * （"内存里 5 秒内的实时值优先，别拿骨架盖它"）。两个同名常量搜出来像是同一个概念，
     * 实际差一个量级、判的对象也不同 —— 2026-11-27 审计时改的名。
     */
    private fun skeletonFileFresh(name: String): Boolean {
        val at = skeletons.readAt(name, mode.tag)
        return at > 0 && System.currentTimeMillis() - at < SKELETON_FILE_FRESH_MS
    }

    private fun writeSkeleton(name: String, value: Any) {
        // 这份骨架是谁给的：从 `LAST_WIN` 取（`_noteWin` 记的那一条）。不记的后果很具体
        // （2026-12-04 实测）：热跑时 `quotes0` 在 `skeletonFileFresh` 处直接返回、根本不进缓存，
        // 于是 `onSkeleton("quotes", snap.leg, ...)` 拿到的 `snap.leg` 是空串 —— 骨架里的腿名
        // 从头到尾没人写过，`parts["QUOTES"].leg` 在"骨架顶"的那一帧必然空。
        val leg = LAST_WIN[lastWinKey(name.uppercase())].orEmpty()
        scope.launch(com.ceres.data.perf.Pools.local) {
            runCatching {
                when (value) {
                    is List<*> -> when {
                        value.all { it is com.ceres.data.Quote } -> {
                            @Suppress("UNCHECKED_CAST")
                            skeletons.write(name, com.ceres.data.local.GlobalSkeletons.quotes,
                                value as List<com.ceres.data.Quote>,
                                market = mode.tag, leg = leg)
                        }
                        value.all { it is com.ceres.data.TrendPoint } -> {
                            @Suppress("UNCHECKED_CAST")
                            skeletons.write(name, com.ceres.data.local.GlobalSkeletons.trends,
                                value as List<com.ceres.data.TrendPoint>,
                                market = mode.tag)
                        }
                        value.all { it is com.ceres.data.Bar } -> {
                            @Suppress("UNCHECKED_CAST")
                            skeletons.write(name, com.ceres.data.local.GlobalSkeletons.bars,
                                value as List<com.ceres.data.Bar>,
                                market = mode.tag)
                        }
                    }
                }
            }.onFailure {
                com.ceres.data.diag.RuntimeLog.warn("skel", "港美骨架写入失败($name)：${it.message}")
            }
        }
    }

    // ------------------------------------------------------------------ 基础

    private fun k(name: String): String = mode.tag + ":" + name

    override suspend fun pageBundle(req: com.ceres.data.PageRequest): Result<com.ceres.data.PageBundle> =
        coroutineScope {
            // 溯源收集器（与 A 股 `HybridRepository.pageBundle` 同一套）：不装的话港美/期货的整包
            // `parts` 永远是空的 —— 实测 `GlobalPartsProbe` 报 `parts=0`，页面上"这一段是谁给的、
            // 是不是缓存、数据几点"全都查不到；而 `PageBundle.parts` 正是 UI 判断

            val sink = com.ceres.data.PartsSink()
            val started = System.currentTimeMillis()
            val parts = com.ceres.data.PagePlan.required(req.caller)
            val (feasible, why) = com.ceres.data.PagePlan.feasible(parts, req.secids)
            val problems = LinkedHashMap<String, String>()
            if (why != null) problems["*"] = why

            // 没有腿的数据集：照实填原因（不静默）
            val unsupportedParts = parts - feasible.toSet()
            for (p in com.ceres.data.BundlePart.entries) {
                if (p in unsupportedParts) problems[p.name] = unsupportedReason(p)
            }

            val secid = req.secids.firstOrNull()
            val t0 = System.currentTimeMillis()

            // 各段并行：这些调用自己会走 `Pools.net`/`io`，从页面视角看是"最慢那一段的耗时"
            val quotesD = if (com.ceres.data.BundlePart.QUOTES in feasible) async(io + sink) { quotes(req.secids) } else null
            val indicesD = if (com.ceres.data.BundlePart.INDICES in feasible) async(io + sink) { indices() } else null
            val trendsD = if (com.ceres.data.BundlePart.TRENDS in feasible && secid != null) {
                async(io + sink) { trends(secid, 1) }
            } else null
            val barsD = if (com.ceres.data.BundlePart.BARS in feasible && secid != null) {
                // 240 根：够全屏 + MA250 之外的一点点余量，和 A 股 pageBundle 的口径一致
                async(io + sink) { bars(secid, 101, 240) }
            } else null
            // 首帧刚用骨架顶过（10 秒内）就不拉 DETAIL：`detail()` 内部会把行情/分时/K 线/盘口/资讯
            // **再打一遍网络**，而那几段这一屏已经由骨架给了 —— 拉它等于把"0 请求首帧"变成 3–8 次请求。
            // 这里不静默跳过，`problems` 里写清"骨架值 + 后台正在刷新"。
            val skeletonFirst = secid != null && skeletons.readAt("quotes", mode.tag) > 0
            val detailD = if (com.ceres.data.BundlePart.DETAIL in feasible && secid != null && !skeletonFirst) {
                async(io + sink) { detail(secid) }
            } else {
                if (skeletonFirst) {
                    problems[com.ceres.data.BundlePart.DETAIL.name] =
                        "首帧显示的是骨架（陈旧值，带 stale 标记），详情正在后台刷新；下一次进入就是实时值"
                }
                null
            }
            val newsD = if (com.ceres.data.BundlePart.NEWS in feasible) async(io + sink) { news(secid, 20) } else null
            val capitalD = if (com.ceres.data.BundlePart.CAPITAL in feasible && secid != null) {
                async(io + sink) { capital(secid) }
            } else null

            // 不这样做的话 `feasible` 里仍有它们、`unsupportedParts` 是空的，最后**谁都没记**——
            // 页面看起来"没有这一项"，而真相是"这个市场没有这个数据集"（正是 Lead 不许的静默空着）。
            val breadthD = if (com.ceres.data.BundlePart.BREADTH in feasible) async(io + sink) { breadth() } else null
            // 港美/期货没有官方板块接口，这里出的是**代理**（见 `MarketBoards`）：
            // 以前整段是 unsupported，页面上"板块"永远空着，看着像这市场坏了。
            val boardsD = if (com.ceres.data.BundlePart.BOARDS in feasible) async(io + sink) { marketBoards() } else null
            val rankD = if (com.ceres.data.BundlePart.RANK in feasible) async(io + sink) { rank(RankKind.GAINERS, 20) } else null

            fun note(part: com.ceres.data.BundlePart, r: Result<*>) {
                if (r is Result.Err) problems[part.name] = r.message
            }

            val quotes = quotesD?.await()?.also { note(com.ceres.data.BundlePart.QUOTES, it) }
            val indices = indicesD?.await()?.also { note(com.ceres.data.BundlePart.INDICES, it) }
            val trendsR = trendsD?.await()?.also { note(com.ceres.data.BundlePart.TRENDS, it) }
            val barsR = barsD?.await()?.also { note(com.ceres.data.BundlePart.BARS, it) }
            val detailR = detailD?.await()?.also { note(com.ceres.data.BundlePart.DETAIL, it) }
            val newsR = newsD?.await()?.also { note(com.ceres.data.BundlePart.NEWS, it) }
            val capitalR = capitalD?.await()?.also { note(com.ceres.data.BundlePart.CAPITAL, it) }

            val breadthR = breadthD?.await()?.also { note(com.ceres.data.BundlePart.BREADTH, it) }
            val boardsR = boardsD?.await()?.also { note(com.ceres.data.BundlePart.BOARDS, it) }
            val rankR = rankD?.await()?.also { note(com.ceres.data.BundlePart.RANK, it) }

            val trends = (trendsR as? Result.Ok)?.value.orEmpty()
            // 分时窗口要说清：新浪 `US_MinKService` 只给最近一段（`type=1` 约 1000 根、`type=5` 跨更多天），

            // 多日分时退成日 K 的情况要先说清（2026-11-28）：腾讯不给港股多日分钟线，
            // 我们退到日 K 画折线（`trends()` 的多日分支）。这些点的刻度是**交易日**、时间是空的，
            // 不能按上面那句"源只给最近一段、左半边空是正常的"去解释 —— 那是另一回事，

            val dailyFallback = trends.isNotEmpty() && trends.all { it.time.contains('-') && it.time.substringAfter(' ').isBlank() }
            if (dailyFallback) {
                problems["TRENDS"] = "多日分时：${mode.label}的源只给单日分钟线，这里是按交易日收盘价连成的折线" +
                    "（${trends.size} 个交易日，不是今日分时）"
            } else if (trends.isNotEmpty() && secid != null && trends.size < MIN_TYPICAL_POINTS) {
                problems["TRENDS"] = "分时只有最近 ${trends.size} 点（${mode.label}的源只给最近一段，" +
                    "不是当天全量；左半边空是正常的）"
            }
            // 源本身有延迟时要**说出来**（2026-11-28）：港股分时的第二腿（新浪 `HK_MinlineService`）

            // 数字没错（就是源给的），错的是"什么都不说"，所以这里只加一句人话，不改数据。
            if (secid != null) trendsLagNote(trends)?.let { problems["TRENDS"] = it }

            // 溯源记录：只收录真拿到值的段（与 A 股 `HybridRepository.pageBundle` 同口径）。
            // 腿名只认 sink 记的真实赢家；没记就是空串（允许的未知），绝不拿数据集名兜底。
            val nowAt = System.currentTimeMillis()
            val partsMeta = LinkedHashMap<String, com.ceres.data.PartMeta>()
            for ((part, r) in listOf(
                com.ceres.data.BundlePart.QUOTES to quotes,
                com.ceres.data.BundlePart.INDICES to indices,
                com.ceres.data.BundlePart.TRENDS to trendsR,
                com.ceres.data.BundlePart.BARS to barsR,
                com.ceres.data.BundlePart.DETAIL to detailR,
                com.ceres.data.BundlePart.NEWS to newsR,
                com.ceres.data.BundlePart.CAPITAL to capitalR,
                com.ceres.data.BundlePart.BREADTH to breadthR,
                com.ceres.data.BundlePart.BOARDS to boardsR,
                com.ceres.data.BundlePart.RANK to rankR,
            )) {
                if (r == null || r !is Result.Ok) continue
                val served = sink.of(part.name.lowercase())
                partsMeta[part.name] = com.ceres.data.PartMeta(
                    part = part.name,
                    leg = served?.leg.orEmpty(),
                    tier = served?.tier,
                    fromCache = served?.fromCache ?: false,
                    fetchedAt = served?.fetchedAt?.takeIf { it > 0L } ?: nowAt,
                    servedAt = served?.at ?: nowAt,
                    ms = nowAt - started,
                    skeleton = served?.skeleton == true,
                )
            }

            Result.Ok(
                com.ceres.data.PageBundle(
                    caller = req.caller,
                    quotes = (quotes as? Result.Ok)?.value,
                    // 缺行必须进整包（P1-4，2026-12-27）：A 股侧一直填（`HybridRepository` 的
                    // `missing = missingQuotes`），港美这里漏了，而自选页的 absentRows 只读
                    // `bundle.missing` —— 缺票于是静默少行。只在真取了 QUOTES 段时算。
                    missing = if (com.ceres.data.BundlePart.QUOTES in feasible) {
                        missingQuotes(req.secids, (quotes as? Result.Ok)?.value.orEmpty())
                    } else {
                        emptyList()
                    },
                    indices = (indices as? Result.Ok)?.value,
                    trends = if (trends.isEmpty()) emptyMap() else mapOf(secid!! to trends),
                    bars = (barsR as? Result.Ok)?.value?.let { b ->
                        if (secid == null || b.isEmpty()) emptyMap() else mapOf(secid to b)
                    }.orEmpty(),
                    breadth = (breadthR as? Result.Ok)?.value,
                    boards = null,
                    marketBoards = (boardsR as? Result.Ok)?.value,
                    rank = (rankR as? Result.Ok)?.value,
                    detail = (detailR as? Result.Ok)?.value,
                    news = (newsR as? Result.Ok)?.value,
                    capital = (capitalR as? Result.Ok)?.value,
                    problems = problems,
                    // 只收录真拿到值的段（与 A 股同口径）：没拿到的原因已经在 problems 里，
                    // 再造一条空记录只会让人误读成"取到了但是空的"。
                    parts = partsMeta,
                    // B-FMT-01（2026-12-23）：以前恒 true，于是缺段（problems 非空）的整包与
                    // "全齐"无法区分。按实际支持面/问题表计算：有一处问题或未支持段就不是齐全包。
                    // 合入方案A 的按支持面口径 + 修正 `*`：整包计划被跳过（缺 secid / 板块代码跳过 QUOTES）
                    // 不算齐全；本市场不支持的面（不在 feasible）不算缺；支持面里的 Err/超时/说明性 note 才算缺。
                    complete = problems.keys.none { k -> k == "*" || feasible.any { it.name == k } },
                )
            ).also {
                if (problems.isNotEmpty()) {
                    com.ceres.data.diag.RuntimeLog.event(
                        kind = com.ceres.data.diag.RuntimeLog.Kind.REQ,
                        api = "page",
                        detail = "${mode.tag} ${req.caller.name.lowercase()} 缺 " + problems.keys.joinToString(","),
                        ms = System.currentTimeMillis() - t0,
                    )
                }
            }
        }


    override fun warmFor(req: com.ceres.data.PageRequest) {
        if (req.caller.readOnly) return
        val planner = com.ceres.data.perf.PrefetchPlanner
        // 切到本市场：清掉别的市场还排着的预取（A 股 24 只×2 个任务占满 4 个 worker 时，

        planner.focus(mode.tag)
        // 港美以前**从未绑过**跳过探针（单槽位时代绑了也会互相覆盖），于是同一个页面进来两次
        // 就把同样的 TRENDS/BARS/DETAIL 再排一遍：队列被自己灌满、账本上却只看到"入队 N"。
        // 这里按市场分仓绑，`null` 表示这类 key 算不出来（交给 planner 的时间窗兜底）。
        planner.bindSkipProbe(mode.tag) { key -> prefetchKeyPresent(key) }
        val parts = com.ceres.data.PagePlan.prefetch(req.caller)
        if (parts.isEmpty()) return
        val ids = req.secids.filter { it.isNotBlank() }.distinct().take(WARM_MAX_SECIDS)
        if (ids.isEmpty()) return
        // 与 CN 侧同一张"下一步概率"表：自选 80 / 行情 70 / 个股 50 …（见 HybridRepository.pageNextStepPriority）
        val prio = when (req.caller) {
            com.ceres.data.Caller.WATCHLIST -> 80
            com.ceres.data.Caller.MARKET -> 70
            com.ceres.data.Caller.HEATMAP,
            com.ceres.data.Caller.BOARD -> 60
            com.ceres.data.Caller.STOCK -> 50
            com.ceres.data.Caller.SEARCH -> 40
            com.ceres.data.Caller.QUANT,
            com.ceres.data.Caller.ALERTS -> 30
            else -> 20
        }
        for (part in parts) {
            when (part) {
                com.ceres.data.BundlePart.TRENDS -> for (id in ids) {
                    com.ceres.data.perf.PrefetchPlanner.enqueue(
                        com.ceres.data.perf.PrefetchPlanner.Kind.TRENDS, id, prio,
                    ) { trends(id, 1) }
                }
                com.ceres.data.BundlePart.BARS -> for (id in ids) {
                    com.ceres.data.perf.PrefetchPlanner.enqueue(
                        com.ceres.data.perf.PrefetchPlanner.Kind.BARS, id, prio,
                    ) { bars(id, 101, 240) }
                }
                com.ceres.data.BundlePart.DETAIL -> for (id in ids) {
                    com.ceres.data.perf.PrefetchPlanner.enqueue(
                        com.ceres.data.perf.PrefetchPlanner.Kind.DETAIL, id, prio,
                    ) { detail(id) }
                }
                else -> Unit // 港美没有 NEWS/五档/榜单等，排了也是白发请求
            }
        }
    }


    /**
     * 预取 key 是否已经有货（三态：`true` 有、`false` 确认没有、`null` 算不出来）。
     *
     * 港美的 key 都带市场前缀（[k]），所以这里必须用同一个 [k] 拼 —— 用 A 股仓库的
     * `bars:secid:klt` 去查港股缓存永远查不到（那正是"港美预取永不去重"的另一半原因）。
     */
    private fun prefetchKeyPresent(key: String): Boolean? {
        val sep = key.indexOf('|')
        if (sep <= 0) return null
        val kind = key.substring(0, sep)
        val secid = key.substring(sep + 1)
        if (secid.isBlank()) return null
        return when (kind) {
            "TRENDS" -> cache.containsKey(
                k(com.ceres.data.local.TrendsKey.of(secid, 1)), CacheKind.TRENDS,
            )
            "BARS" -> cache.containsKey(barsCacheKey(secid, 101), CacheKind.BARS)
            // DETAIL 在港美是"整包"（pageBundle 里现拼、不单独落键），QUOTE 是整批 key → 算不出来。
            else -> null
        }
    }


    /**
     * 派生量矩阵（量化三档共用的 1140 列本地派生表）只由 **A 股本地日线库**构建，
     * 港/美仓库没有库句柄，所以这里显式说"不参与判定"，而不是悄悄落到契约默认体
     * （默认体会被 `arch-check` 判成"港美又一条 EN-ERR 缺口"）。
     */
    override suspend fun derivedStatus(): Result<com.ceres.data.localdb.DerivedMatrix.Ready> =
        Result.Err(mode.unsupported("派生量矩阵"))

    override suspend fun derivedRebuild(): Result<String> =
        Result.Err(mode.unsupported("派生量矩阵重建"))

    /** B7：派生量矩阵按 secid 读行同样只由 A 股本地日线库提供（与 derivedStatus 同一口径）。 */
    override suspend fun derivedRows(
        secids: List<String>,
    ): Result<com.ceres.data.localdb.DerivedMatrix.RowsResult> =
        Result.Err(mode.unsupported("派生量矩阵"))

    private fun unsupportedReason(part: com.ceres.data.BundlePart): String = when (part) {
        com.ceres.data.BundlePart.BREADTH -> mode.unsupported("涨跌家数")
        com.ceres.data.BundlePart.BOARDS -> mode.unsupported("板块")
        com.ceres.data.BundlePart.RANK -> mode.unsupported("排行榜")
        else -> mode.unsupported(part.name.lowercase())
    }


    override suspend fun refreshPage(req: com.ceres.data.PageRequest): Result<com.ceres.data.PageBundle> {
        return refreshPage(req, com.ceres.data.gate.SourceScheduler.RefreshReason.USER)
    }


    suspend fun refreshPage(
        req: com.ceres.data.PageRequest,
        reason: com.ceres.data.gate.SourceScheduler.RefreshReason,
    ): Result<com.ceres.data.PageBundle> {
        val parts = (com.ceres.data.PagePlan.required(req.caller) +
            com.ceres.data.PagePlan.prefetch(req.caller)).distinct()
        val suffixes = parts.flatMap { p ->
            when (p) {
                com.ceres.data.BundlePart.QUOTES -> listOf("quotes:")
                com.ceres.data.BundlePart.INDICES -> listOf("quotes:")
                com.ceres.data.BundlePart.TRENDS -> listOf("trends:")
                com.ceres.data.BundlePart.BARS -> listOf("bars:")
                com.ceres.data.BundlePart.NEWS -> listOf("news:")
                com.ceres.data.BundlePart.DETAIL -> listOf("detail:")
                com.ceres.data.BundlePart.CAPITAL -> listOf("capital:")
                com.ceres.data.BundlePart.BREADTH -> listOf("breadth")
                com.ceres.data.BundlePart.BOARDS -> listOf("boards")
                com.ceres.data.BundlePart.RANK -> listOf("rank")
            }
        }.distinct()
        val prefixes = suffixes.map { k(it) }
        val dropped = runCatching { cache.invalidatePrefix(prefixes) }.getOrDefault(0)
        val retryPlan = if (reason == com.ceres.data.gate.SourceScheduler.RefreshReason.USER) {
            val ds = parts.map { p ->
                when (p) {
                    com.ceres.data.BundlePart.QUOTES, com.ceres.data.BundlePart.INDICES -> "QUOTES"
                    com.ceres.data.BundlePart.TRENDS -> "TRENDS"
                    com.ceres.data.BundlePart.BARS -> "BARS"
                    com.ceres.data.BundlePart.NEWS -> "NEWS"
                    com.ceres.data.BundlePart.BOARDS -> "BOARDS"
                    com.ceres.data.BundlePart.RANK -> "RANK"
                    com.ceres.data.BundlePart.CAPITAL -> "QUOTES"
                    com.ceres.data.BundlePart.DETAIL -> "QUOTES"
                    com.ceres.data.BundlePart.BREADTH -> "BREADTH"
                }
            }.distinct()
            grantGlobalUserRetry(ds)
        } else null

        lastQuote.clear()
        // `warn` 会记成 ok=false，把一次成功的刷新算进"失败 N 条"（2026-11-25 探针抓到过）→ 用 event(ok=true)
        com.ceres.data.diag.RuntimeLog.event(
            kind = com.ceres.data.diag.RuntimeLog.Kind.REQ,
            api = "refresh",
            detail = "${mode.tag} ${req.caller.name.lowercase()} 强制刷新：作废 $dropped 条缓存（${prefixes.joinToString(",")}）" +
                (retryPlan?.let { "；${it.message}" } ?: ""),
            ms = 0,
        )
        return pageBundle(req)
    }


    private fun grantGlobalUserRetry(datasets: List<String>): com.ceres.data.gate.SourceScheduler.RetryPlan {
        val plan = com.ceres.data.gate.SourceScheduler.requestUserRetry(datasets, mode)
        plan.allowedLegs.forEach { src ->
            runCatching { com.ceres.data.gate.SourceGate.allowProbe(src) }
        }
        runCatching {
            com.ceres.data.diag.RuntimeLog.event(
                kind = com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                api = "refresh.probe",
                detail = "${mode.tag} ${plan.message}",
                ms = 0L,
            )
        }
        return plan
    }



    private fun secidsOf(mode: MarketMode = this.mode) = mode.defaultWatchlist.map { it.secid }

    override suspend fun indices(): Result<List<Quote>> {
        val ids = mode.indices.map { it.secid }
        // 列表轮询刚取过这几只 → 直接复用，不重复请求（见 lastQuote 注释）
        val have = ids.mapNotNull { lastQuote[it] }
        if (have.size == ids.size) return Result.Ok(have).also {
            // 复用列表轮询刚取到的值：这段的"腿"就是**当初那只票的腿**，不是没有腿。
            // 不记账的后果很具体（2026-12-04 实测）：`GlobalPartsProbe` 报
            // `HK/WATCHLIST/INDICES leg=（空）`，页面上"指数这一行是谁给的"永远查不到，
            // 而它明明是从 `quotes()` 的赢家那儿来的。
            // 为什么用 `lastQuoteLeg` 而不是硬写 "tencent"：行情可能由新浪/twelvedata/finnhub 赢，
            // 写死就是把别人的功劳记到腾讯头上（`_noteWin` 那一套存在的就是为了不这么干）。
            val leg = LAST_WIN[lastWinKey("QUOTES")].orEmpty()
            if (leg.isNotEmpty()) _noteReuse(com.ceres.data.SourceMatrix.Api.INDICES, leg, "INDICES")
        }
        // 走网络那条路：`quotes()` 内部会把赢家记到 QUOTES，但 INDEX 这一段没人记。
        // 拿 QUOTES 的赢家用在这里是**如实**的（这份指数就是它给的），不是猜。
        return quotes(ids).also {
            val leg = LAST_WIN[lastWinKey("QUOTES")].orEmpty()
            if (leg.isNotEmpty()) _noteReuse(com.ceres.data.SourceMatrix.Api.INDICES, leg, "INDICES")
        }
    }


    private fun marketNoOf(secid: String): Int? = secid.substringBefore('.').toIntOrNull()

    private fun owns(secid: String): Boolean {
        val m = marketNoOf(secid) ?: return true // 裸代码（AAPL/00700）按本市场解释，兼容老调用
        return when (mode) {
            MarketMode.HK -> m == 116
            MarketMode.US -> m in 105..107
            // 期货在东财散落五个市场号（113/114/115/142/225），只认 113 会让
            // `114.im` / `115.TAM` / `142.scm` 这些**合法的期货 secid** 被判成"不归期货仓管"

            MarketMode.FUT -> m in MarketMode.FUT_MARKET_NOS || m == 8
            MarketMode.CN -> m < 100
        }
    }

    private fun foreignErr(secid: String): Result.Err {
        val m = marketNoOf(secid)
        return Result.Err("${mode.label}仓库不提供 ${secid}（市场编号 $m 不属于${mode.label}；跨市场请用 SwitchableRepository 或对应市场仓库）")
    }


    override suspend fun marketBoards(): Result<com.ceres.data.MarketBoards> {
        if (mode == MarketMode.CN) return Result.Err("A 股请用 boards()：真实行业板块")
        val proxies = com.ceres.data.boards.BoardProxies.FUT_CATEGORIES.takeIf { mode == MarketMode.FUT }
            ?: com.ceres.data.boards.BoardProxies.of(mode.name)
        if (proxies.isEmpty()) return Result.Err("${mode.label}没有板块代理表")
        val all = proxies.flatMap { it.members }.distinct()
        // 一次请求取全部成员（2026-11-28 回滚分批）：
        //  · **为什么不再分批**：分批实测把不同批次交给了不同腿 —— 6 只一批时 Twelve Data
        //    能整批覆盖（美股上限 8 个符号），11 只一次时它覆盖不了、整批落到腾讯。于是同一个
        //    面板里一半行是 Twelve Data（延迟口径）、一半是腾讯（实时口径），`BoardProxyProbe`
        //    立刻抓到「科技 0.75% vs 腾讯原始 2.80%」「贵金属 6.62% vs 逐合约等权 2.295%」。
        //    这不是限流，是**口径混用**：整块面板必须来自同一时刻的同一套字段。
        //  · 真要降令牌成本，正确做法是"先整批，缺的那几只再逐个补"，不是预先切块。
        val r = quotes(all)
        // 溯源：这一段的腿就是给成员行情的那条腿（`marketBoards` 自己不取数，只做等权计算）。
        // 不记的话 `PageBundle.parts["BOARDS"].leg` 永远空（2026-12-04 实测
        // `HK/MARKET/BOARDS leg=（空）`），页面上"板块是谁给的"查不到。
        // 矩阵也要记：BOARDS 行原来一条样本都没有，于是 `LegOrder` 对这条 (接口, 源)
        // 永远只能按候选表顺序、学不到"这只腿最近给不给得出板块成员"。
        // 这里按**同一具腿**同时记两套账（命中率 + 健康分），口径与 `QUOTES` 一致。
        if (r is Result.Ok) {
            val leg = LAST_WIN[lastWinKey("QUOTES")].orEmpty()
            if (leg.isNotEmpty()) _noteReuse(com.ceres.data.SourceMatrix.Api.BOARDS, leg, "BOARDS")
        }
        val byId = when (r) {
            is Result.Ok -> r.value.associateBy { it.secid }
            is Result.Err -> return Result.Err("${mode.label}板块代理取不到行情：${r.message}")
        }
        val rows = proxies.mapNotNull { p ->
            val qs = p.members.mapNotNull { byId[it] }.filter { it.price > 0.0 }
            if (qs.isEmpty()) return@mapNotNull null
            // 等权：拿不到权重就不要假装加权（市值加权会让一只巨无霸决定整类涨跌）
            val pct = qs.sumOf { it.pct } / qs.size
            val leader = qs.maxByOrNull { it.pct }
            com.ceres.data.BoardQuote(
                label = p.label,
                code = p.code,
                pct = pct,
                leaderName = leader?.name.orEmpty(),
                leaderPct = leader?.pct ?: 0.0,
                proxy = p.kind,
                members = qs.size,
            )
        }
        if (rows.isEmpty()) {
            return Result.Ok(com.ceres.data.MarketBoards(emptyList(), "${mode.label}板块代理取不到行情（${all.size} 只成员全空）", false))
        }
        val note = when (mode) {
            MarketMode.US -> "SPDR 行业 ETF 代理（11 个 GICS 板块），不是官方行业指数"
            MarketMode.HK -> "行业代表股等权组合（恒生行业指数取不到），不是官方行业指数"
            else -> "同品种合约等权平均（分类来自本地品种表），不是官方板块指数"
        } + if (rows.size < proxies.size) "；${proxies.size - rows.size} 个分类没取到行情" else ""
        // 整批取：缺的成员只影响对应那几行，说明里要写清楚缺了几只（不是"没有板块"）
        val missing = all.size - byId.size
        val note2 = if (missing > 0) "$note；有 $missing 只成员这一轮没取到行情" else note
        return Result.Ok(com.ceres.data.MarketBoards(rows, note2, true))
    }

    override suspend fun quotes(secids: List<String>): Result<List<Quote>> =
        com.ceres.data.gate.SourceScheduler.inDataset("QUOTES", market = mode.tag) {
            // 统一需求入口（调度引擎第 ①步）：港美的自选/指数/板块代理共用一个 QUOTE 令牌桶，
            // 合并 + in-flight 去重在这里生效；`Scheduler.enabled=false` 时它就是 `quotes0(secids)`。
            com.ceres.data.perf.Scheduler.quotes(
                com.ceres.data.perf.Scheduler.Demand(
                    dataset = com.ceres.data.perf.DayPolicy.Dataset.GLOBAL,
                    secids = secids,
                    market = mode,
                    priority = com.ceres.data.perf.Scheduler.Pri.INTERACTIVE,
                    deadlineMs = GLOBAL_QUOTES_DEADLINE_MS,
                    owner = "global.quotes",
                ),
            ) { batch -> quotes0(batch) }
        }

    /**
     * 分时末点比"现在"落后多少 —— 超过 [TRENDS_LAG_WARN_MIN] 分钟就返回一句人话。
     *
     * 只在**开市中**判：收盘后末点本来就停在 16:08，那不是延迟。非交易日不判。
     * 返回 null = 不落后（或判不了），此时不要往 `problems` 里写东西 ——
     * "没问题"和"没数据"是两件事，前者不该在页面上留痕。
     */
    private fun trendsLagNote(points: List<TrendPoint>): String? {
        if (points.size < 2) return null
        val cm = when (mode) {
            MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
            MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
            MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
            else -> com.ceres.data.clock.MarketClock.ClockMarket.CN
        }
        val now = com.ceres.data.clock.MarketClock.now(cm)
        if (!com.ceres.data.clock.MarketClock.sessionState(now, cm).isOpen) return null
        val last = points.last().time
        if (last.length < 5 || last[2] != ':') return null
        val lastMin = (last.substring(0, 2).toIntOrNull() ?: return null) * 60 +
            (last.substring(3, 5).toIntOrNull() ?: return null)
        val lag = now.minutes - lastMin
        if (lag <= TRENDS_LAG_WARN_MIN) return null
        return "分时最后一笔是 $last（现在 ${now.hhmm}，落后 $lag 分钟）：这条腿本身有延迟，不是界面卡住"
    }


    private suspend fun quotes0(secids: List<String>): Result<List<Quote>> {
        if (secids.isEmpty()) return Result.Ok(emptyList())
        // 去掉别的市场的 secid：宁可少一只，也不要把"Dow Inc"当道琼斯指数显示
        val own = secids.filter { owns(it) }
        if (own.isEmpty()) return foreignErr(secids.first())
        val secids = own
        // 骨架优先（2026-11-26）：冷启/切市场首帧不该等网络。三个前提与 A 股那条同源：
        //  ① 骨架整批命中（少一只就说明这份骨架是别的自选写的，混着用会缺行）
        //  ② 本次会话还没有拿到这只票的真值（`lastQuote` 里没有 → 现在显示的是"上次的"，
        //     不是"刚拿到的旧值"）；有真值时不拿骨架覆盖，否则会把 3 秒一次的真数据顶掉
        //  ③ 同一批 10 秒内只顶一次（否则每次调用都回骨架 = 永远不刷新）
        // 命中后立刻返回，同时后台打一次真网络：下一次进入缓存里就是新值（stale-while-revalidate）。
        val skelKey = "quotes:" + secids.sorted().joinToString(",")
        if (secids.none { lastQuote.containsKey(it) } && skeletonCooled(skelKey)) {
            val snap = skeletons.read("quotes", com.ceres.data.local.GlobalSkeletons.quotes, mode.tag)
            val byId = snap?.value?.associateBy { it.secid }
            if (snap != null && byId != null && secids.all { byId.containsKey(it) }) {
                skeletonServed[skelKey] = System.currentTimeMillis()
                countSkeletonHit("quotes")
                com.ceres.data.PartsSink.Key.current()?.onSkeleton("quotes", snap.leg, snap.at)
                // 骨架也要把"谁给的"记进 `LAST_WIN`：`indices()` / `marketBoards()` 这类
                // **复用型数据段**靠它回填腿名。骨架路径不调 `_noteWin`，不记的话
                // 复用段永远查不到（2026-12-04 实测 `HK/WATCHLIST/INDICES leg=（空）`，
                // 而同一批的 `QUOTES` 是骨架顶的、本身有腿名）。
                if (snap.leg.isNotBlank()) LAST_WIN[lastWinKey("QUOTES")] = snap.leg
                val out = secids.mapNotNull { byId[it] }
                if (skeletonFileFresh("quotes")) {
                    if (snap.leg.isNotBlank()) LAST_WIN[lastWinKey("QUOTES")] = snap.leg
                    return Result.Ok(out) // 20s 内的骨架就是准实时，不必刷
                }
                scope.launch(io) {
                    runCatching { quotesUncached(secids) }.onSuccess { r ->
                        if (r is Result.Ok) {
                            r.value.forEach { lastQuote[it.secid] = it }
                            writeQuotesSkeleton(r.value)
                        }
                    }
                }
                return Result.Ok(out)
            }
        }
        // 港股 100 只一次也能过，但分批能让第一批先回来、UI 早 100ms 出东西
        val chunks = secids.chunked(QUOTE_BATCH).map { it.sorted().joinToString(",") }
        // 缓存 tag：把"这一批是谁给的"写进缓存条目（内存 + 磁盘 meta 行）。
        // 不传 tag 的后果（2026-12-04 实测）：首次走网络时 `onWinner` 记了 `tencent`，
        // 但条目本身腿名是空串，于是**第二次之后全命中缓存**的页面 `parts["QUOTES"].leg` 恒空
        // —— 同一个页面第一次进有腿名、再进一次就没了。
        val tag = com.ceres.data.RepoCache.CacheTag()
        val (res, hit) = cache.getT(k("quotes:" + chunks.joinToString("|")), CacheKind.QUOTES, CacheCodecs.quotes, tag) {
            // 回填 tag 必须在 **fetch 闭包内部**做：`Cache.getT` 是"fetch() → store() → 返回"，
            // 在外面 `.also{}` 补已经太晚（`store` 早把空腿名写进内存与磁盘 meta 了）。
            // 2026-12-04 实测证据：盘上 meta 行 `hk:quotes:116.00700` 的腿名列是空的，
            // 于是这份缓存从诞生起就不知道自己是谁给的，之后每次命中都在丢腿名。
            val fetched = if (secids.size <= QUOTE_BATCH) quotesUncached(secids)
            else coroutineScope {
                val parts = secids.chunked(QUOTE_BATCH).map { batch ->
                    async(io) { quotesUncached(batch) }
                }.awaitAll()
                val merged = LinkedHashMap<String, Quote>()
                var err: String? = null
                for (r in parts) when (r) {
                    is Result.Ok -> r.value.forEach { merged[it.secid] = it }
                    is Result.Err -> err = r.message
                }
                if (merged.isEmpty()) Result.Err(err ?: "行情获取失败")
                else Result.Ok(secids.mapNotNull { merged[it] })
            }
            if (tag.leg.isBlank()) LAST_WIN[lastWinKey("QUOTES")]?.let { lg -> tag.leg = lg }
            fetched
        }
        if (res is Result.Ok) {
            res.value.forEach { lastQuote[it.secid] = it }
            writeQuotesSkeleton(res.value)
            // 命中路径不会重跑 `quotesUncached`（`_noteWin` 也就没人调），所以这里统一从
            // `lastWin` 补报一次：缓存层报上来的 `leg` 可能是空串（老条目），页面级溯源不能因此断。
            // 腿名来源优先级：本次缓存条目的 tag（真赢家写进去的）→ 磁盘 meta 带回的 hit.leg
            // → 本进程记住的 LAST_WIN。三者都空才算"未知"（允许，但会让判据红）。
            val leg = tag.leg.ifBlank { hit.leg }.ifBlank { LAST_WIN[lastWinKey("QUOTES")].orEmpty() }
            if (leg.isNotEmpty()) {
                tag.leg = leg
                LAST_WIN[lastWinKey("QUOTES")] = leg
                com.ceres.data.PartsSink.Key.current()?.onWinner("quotes", leg, hit.tier ?: tag.tier)
            }
            // ── 残缺补齐（T-011，2026-12-09）────────────────────────────────────────
            // 上面那段（写 `lastQuote` / 骨架 / 腿名）全都是"腿回了什么就信什么"。
            // 问题在于**腿可以只回一半**：`quotesUncached` 只在**整批失败**时才二分，
            // 一旦返回 Ok，缺失的标的不报错、不重试，而这份"带洞的 Ok"还会被
            // `chunks` 拼成的键整批缓存下来 —— 之后每次命中都原样发回同一份残缺，

            // A 股侧有 `HybridRepository.quotesBatch` 的"预算外补洞"（`missIds` →
            // `withTimeoutOrNull(FILL_EXTRA_MS)`），港美侧一直没有对等物。
            //
            // 放在**出口**而不是 fetch 闭包里，是为了让老缓存条目也能被修好：
            // 命中路径同样会走到这里，缺的那几只当场补上。补洞结果不写回缓存
            // （写回要动 `RepoCache` 的私有锁，且这份缓存本来就该由下一次真取覆盖），
            // 只回给本次调用方 —— 与 A 股侧口径一致。
            val got = res.value
            val missing = GlobalQuoteFill.missing(secids, got)
            if (missing.isNotEmpty()) {
                // 同一组缺失标的 30s 内只补一次：否则每次页面刷新都多打一轮腿，
                // 而缺的那只通常是"源就没有"（停牌/退市/代码错），补也补不到。
                val fillKey = "quotes:" + missing.sorted().joinToString(",")
                val t = System.currentTimeMillis()
                if (GlobalQuoteFill.shouldAttempt(FILL_AT[fillKey], t, FILL_EXTRA_COOLDOWN_MS)) {
                    FILL_AT[fillKey] = t
                    val extra = kotlinx.coroutines.withTimeoutOrNull(GLOBAL_FILL_EXTRA_MS) {
                        quotesUncached(missing)
                    }
                    if (extra is Result.Ok && extra.value.isNotEmpty()) {
                        if (com.ceres.data.diag.RuntimeLog.enabled) {
                            com.ceres.data.diag.RuntimeLog.warn(
                                "quotes",
                                "港美残缺补齐：缺 ${missing.size} 只，补到 ${extra.value.size} 只" +
                                    "（${missing.take(3).joinToString()}）",
                            )
                        }
                        extra.value.forEach { lastQuote[it.secid] = it }
                        // 顺序仍以请求的 secids 为准（页面按下标对行，不能因为补齐改变行序）
                        return Result.Ok(GlobalQuoteFill.merge(secids, got, extra.value))
                    }
                }
            }
        }
        return res
    }

    /**
     * 批量行情 + 缺项清单（P1-4，2026-12-27）。
     *
     * 港美腿一直没有覆盖 `quotesBatch`，包装层（`SwitchableRepository.quotesBatch`）以前也只问
     * 当前模式的腿，于是 `PageBundle.missing` 在港美恒空 —— 而自选页的 `absentRows` **只读**
     * 这个字段（`WatchlistScreen.kt:445`），"源少回几只"就表现为静默少行（有 `GapReport` 的
     * 条数，没有 secid，补位无从下手）。
     *
     * 口径与 A 股 `HybridRepository.quotesBatch` 对齐：
     *  - 请求为空 → `Ok(空包)`（空进空出，不是失败）；
     *  - 腿一条都没回 → `Err`（不许把"没取到"伪装成"取到了但是空"——空≠失败）；
     *  - 回了一部分 → `Ok(rows + missing)`，缺项写明人话原因，顺序沿用请求顺序。
     */
    override suspend fun quotesBatch(secids: List<String>): Result<QuoteBatch> {
        if (secids.isEmpty()) return Result.Ok(QuoteBatch(emptyList(), emptyList()))
        return when (val r = quotes(secids)) {
            // `quotes()` 内部已做过 30s 残缺补齐（`GlobalQuoteFill`），这里只负责把"仍缺的"说出来。
            is Result.Err -> r
            is Result.Ok -> if (r.value.isEmpty()) {
                Result.Err("行情暂不可达：这批票源一条都没回（${mode.label}）")
            } else {
                Result.Ok(QuoteBatch(r.value, missingQuotes(secids, r.value)))
            }
        }
    }

    /**
     * "请求了这些、只回了这些" → 缺项清单（自选页占位行 + 整包 `missing` 共用）。
     *
     * 判据在 [GlobalQuoteFill.missing]（纯函数、探针已钉）；这里只补展示字段。
     * 顺序**严格沿用 `want`**（页面按下标对行，缺项表也必须与请求同序）。
     */
    internal fun missingQuotes(
        want: List<String>,
        rows: List<com.ceres.data.Quote>,
    ): List<com.ceres.data.MissingQuote> =
        GlobalQuoteFill.missing(want, rows).map { id ->
            com.ceres.data.MissingQuote(
                secid = id,
                // 不写"没有找到"：那是搜索口径；行情缺行是"这条源这次没回"。
                reason = "港美行情源这次没回这只（可能停牌/代码错/该源不覆盖）",
                name = lastQuote[id]?.name?.takeIf { it.isNotBlank() },
                code = MarketMode.bareCode(id).ifBlank { null },
            )
        }



    /** 归一化（转债张→手 / 指数量纲 / PE 口径）：海外市场同样适用。 */
    private fun List<Quote>.norm(): List<Quote> {

        val now = System.currentTimeMillis()
        val market = clockMarketOf()
        return map { com.ceres.data.units.Units.normalizeQuote(it, "tencent", now, market) }
    }

    private fun rebind(hits: List<Quote>, ids: List<String>): List<Quote> {
        val byCode = HashMap<String, String>(ids.size * 2)
        for (id in ids) {
            val bare = MarketMode.bareCode(id)
            byCode[bare.uppercase()] = id
            // 期货：把新浪的 RB0 也登记到同一个 secid 上
            if (mode == MarketMode.FUT) Gs.FUT_SINA[bare.lowercase()]?.let { byCode[it.uppercase()] = id }
        }
        val unmatched = ArrayList<String>(2)
        val bound = hits.mapNotNull { q ->
            val raw = q.code.ifBlank { MarketMode.bareCode(q.secid) }
            val noSuffix = raw.substringBefore('.')
            val want = byCode[noSuffix.uppercase()]
                ?: byCode[raw.uppercase()]
                ?: Gs.futSinaToEm(noSuffix)?.let { byCode[it.uppercase()] }
            // 认不出的行**丢弃**，不保留原 secid：留着它就等于把别人的行情挂在"我们没请求的代码"上，
            // 上层按 secid 取数时会发生"某个自选莫名变成另一只票"（串号 P0）。
            if (want == null) {
                if (unmatched.size < 4) unmatched.add(raw)
                null
            } else {
                q.copy(secid = want, code = MarketMode.bareCode(want))
            }
        }
        if (unmatched.isNotEmpty()) {
            com.ceres.data.diag.RuntimeLog.warn(
                "IDENT",
                "全球行情的前缀对不上（模式=$mode）：源回了 " + unmatched.joinToString(",") +
                    "，请求的是 " + ids.joinToString(",") + "；这些行已丢弃",
            )
        }
        return bound
    }

    /**
     * 港美行情：**先整批试，失败就二分再试一次**。
     *
     * 为什么（2026-11-27 美股盘中实测）：行情页一次要 3 条指数 + 11 只 SPDR 板块代理，
     * 整批某一只被源拒（或两条腿同时抖动）就会把整批判失败 → `us:quotes` 进冷却 60s →
     * 页面整屏「数据源在限流」，而单独探针跑同样的 11 只却全通。
     * 二分之后，"一只坏"只丢一只（上层按「—」显示），不再让整页空白。
     */
    private suspend fun quotesUncached(ids: List<String>): Result<List<Quote>> {
        val first = quotesUncachedOnce(ids)
        if (first is Result.Ok || ids.size < 4) return first
        // 只分一次（两半各自仍会走一次整批逻辑），不做递归下钻，避免把限流放大成请求风暴。
        val mid = ids.size / 2
        val a = quotesUncachedOnce(ids.subList(0, mid))
        val b = quotesUncachedOnce(ids.subList(mid, ids.size))
        val got = ArrayList<Quote>(ids.size)
        (a as? Result.Ok)?.value?.let { got.addAll(it) }
        (b as? Result.Ok)?.value?.let { got.addAll(it) }
        if (got.isEmpty()) return first
        // 按请求顺序回填；缺的那几只由上层显示「—」
        val byId = got.associateBy { it.secid }
        return Result.Ok(ids.mapNotNull { byId[it] }.norm())
    }


    private suspend fun quotesUncachedOnce(ids: List<String>): Result<List<Quote>> = coroutineScope {
        val notes = java.util.Collections.synchronizedList(ArrayList<String>())
        val matrix = com.ceres.data.perf.Scheduler.matrixOrShared()
        for (src in quoteLegs()) {
            val t0 = System.nanoTime()
            when (val r = runQuoteLeg(src, ids)) {
                is LegOutcome.Skip -> Unit
                is LegOutcome.Ok -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.QUOTES, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000)
                    _noteWin(src, "QUOTES")
                    return@coroutineScope Result.Ok(r.value.norm())
                }
                is LegOutcome.Partial -> {
                    // 这条腿给了一部分：记成功（它确实给了数据），缺的那几只交给后面的腿。
                    // 不记 empty —— 部分命中不是"空结果"，记成空会把它打下一次首腿位。
                    matrix.note(com.ceres.data.SourceMatrix.Api.QUOTES, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000)
                    _noteWin(src, "QUOTES")
                    val rest = quotesUncached(r.missed)
                    val tail = (rest as? Result.Ok)?.value ?: emptyList()
                    return@coroutineScope Result.Ok((r.value + tail).norm())
                }
                is LegOutcome.Empty -> {
                    // 「请求成功了但结果为空」按失败计分（`SourceMatrix` 的口径），
                    // 这正是本次改造要让它学会的那一类：腾讯对某只票/某批标的给空。
                    matrix.note(com.ceres.data.SourceMatrix.Api.QUOTES, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000, empty = true, msg = "空结果")
                    notes.add("$src 空结果")
                }
                is LegOutcome.Fail -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.QUOTES, src, ok = false,
                        ms = (System.nanoTime() - t0) / 1_000_000, msg = r.msg)
                    notes.add("$src ${r.msg}")
                }
            }
        }
        Result.Err("行情获取失败（${mode.label}）：" + notes.joinToString("；"))
    }


    private fun quoteLegs(): List<String> {
        val base = com.ceres.data.perf.DayPolicy
            .candidatesFor(com.ceres.data.perf.DayPolicy.Dataset.QUOTES, mode)
        val extra = ArrayList<String>(2)
        if (mode == MarketMode.US) {
            if (com.ceres.data.us.TwelveDataClient.configured()) extra.add("twelvedata")
            if (com.ceres.data.us.FinnhubClient.configured()) extra.add("finnhub")
        }
        return com.ceres.data.LegOrder.order(
            com.ceres.data.SourceMatrix.Api.QUOTES, base + extra,
            com.ceres.data.perf.Scheduler.matrixOrShared(),
        )
    }

    /** 单条报价腿：解析口径与原来逐行一致，只把"成败"显式化成 [LegOutcome]，好统一记账。 */
    private suspend fun runQuoteLeg(src: String, ids: List<String>): LegOutcome = coroutineScope {
        when (src) {
            // ── KEY 腿 ①：Twelve Data（免费档 8 符号/次、8 次/分） ─────────────────
            // 字段里有 name/volume/previous_close，是唯一能独立撑起 Quote 的美股源，
            // 但指数（DJI/IXIC/INX）不在免费档内 —— 缺的那几只交给后面的 T1 腿。
            "twelvedata" -> {
                if (mode != MarketMode.US) return@coroutineScope LegOutcome.Skip
                val personal = ids.filter { com.ceres.data.us.TwelveDataClient.symbolOf(it) != null }
                if (personal.isEmpty() || !com.ceres.data.us.TwelveDataClient.configured()) {
                    return@coroutineScope LegOutcome.Skip
                }
                when (val td = runCatching { com.ceres.data.us.TwelveDataClient.quotes(personal) }.getOrNull()) {
                    is Result.Ok -> if (td.value.isEmpty()) {
                        LegOutcome.Empty
                    } else {
                        val ordered = ids.mapNotNull { id -> td.value.firstOrNull { it.secid == id } }
                        if (ordered.size == ids.size) {
                            LegOutcome.Ok(ordered)
                        } else {
                            LegOutcome.Partial(ordered, ids.filter { id -> ordered.none { it.secid == id } })
                        }
                    }
                    is Result.Err -> LegOutcome.Fail(td.message)
                    null -> LegOutcome.Fail("异常（runCatching 里抛出）")
                }
            }

            // ── T1 ①：腾讯（一次可拼多只；港股 `hk`、美股 `us`） ──────────────────
            "tencent" -> {
                val tencentCodes = ids.mapNotNull { Gs.tencentCode(mode, MarketMode.bareCode(it)) }
                if (tencentCodes.isEmpty()) return@coroutineScope LegOutcome.Skip
                val url = Gs.tencentQuoteUrl(tencentCodes)
                val body = async(io) { com.ceres.data.eastmoney.Em.httpGet(url, referer = Gs.TENCENT_REFERER, charset = Gs.GBK) }
                val parsed = async(io) { Gs.parseTencentQuotes(body.await(), mode) }
                val hits = parsed.await()
                if (hits.isEmpty()) {
                    LegOutcome.Empty
                } else {
                    val fixed = rebind(hits, ids)
                    // 按请求顺序回填：源少给一只时，缺的那只**不静默丢**，留给上层按 "—" 显示。
                    val ordered = ids.mapNotNull { id -> fixed.firstOrNull { it.secid == id } }
                    if (ordered.size == ids.size) {
                        LegOutcome.Ok(ordered)
                    } else {
                        // P1（2026-11-28，调度引擎合并暴露）：以前"腾讯给了任意几只就直接返回"，
                        // 于是**混合批里指数会整批消失** —— 腾讯的 `usDJI` 是道琼斯公司（$21）不是指数，
                        // `Gs.tencentCode` 对三只指数直接给 null，`ordered` 只含个股时就不该收工。
                        // 实测：一次要 3 指数 + 11 SPDR（不开调度），只回 11 只，三只指数全丢。
                        LegOutcome.Partial(ordered, ids.filter { id -> ordered.none { it.secid == id } })
                    }
                }
            }

            // ── T1 ②：新浪（港股 `hk00700`、美股 `gb_aapl`、期货 `nf_`） ──────────────
            // 腿名按市场取候选表里的 id（`sina-hk`/`sina-us`/`sina-hf`），不再是
            // `"sina-" + mode.tag.lowercase()` 拼出来的 `sina-hk`/`sina-us`/`sina-fut` ——
            // 期货那个拼法在 `SourceRegistry` 里查不到（拼成 `sina-fut`），
            // `SourceTiers.of` 于是静默按"主力腿"算，T2 顶替窗口与分层全失效。
            "sina-hk", "sina-us", "sina-hf" -> {
                val sinaCodes = ids.mapNotNull { Gs.sinaCode(mode, MarketMode.bareCode(it)) }
                if (sinaCodes.isEmpty()) return@coroutineScope LegOutcome.Skip
                val url = Gs.sinaQuoteUrl(sinaCodes)
                val body = async(io) { com.ceres.data.eastmoney.Em.httpGet(url, referer = Gs.SINA_REFERER, charset = Gs.GBK) }
                val hits = rebind(Gs.parseSinaQuotes(body.await(), mode), ids)   // 新浪也给裸代码，同样要回绑
                if (hits.isEmpty()) {
                    LegOutcome.Empty
                } else {
                    LegOutcome.Ok(ids.mapNotNull { id -> hits.firstOrNull { it.secid == id } }.ifEmpty { hits })
                }
            }

            // ── KEY 腿 ②：Finnhub（每只票一次 HTTP、没有量/额） ────────────────────
            // 放在候选集合里而不是写死在中间：它只在"T1 两条都不给"时兜底（盘前腾讯偶尔整批空）。
            // 量/额它确实没有 → 按 `Quote.volume` 约定留 0（界面显示「—」），不能编。
            "finnhub" -> {
                if (mode != MarketMode.US || !com.ceres.data.us.FinnhubClient.configured()) {
                    return@coroutineScope LegOutcome.Skip
                }
                val personal = ids.filter { com.ceres.data.us.FinnhubClient.symbolOf(it) != null }
                if (personal.isEmpty()) return@coroutineScope LegOutcome.Skip
                when (val fh = runCatching { com.ceres.data.us.FinnhubClient.quotes(personal) }.getOrNull()) {
                    is Result.Ok -> {
                        val ordered = ids.mapNotNull { id -> fh.value.firstOrNull { it.secid == id } }
                        if (ordered.isEmpty()) LegOutcome.Empty else LegOutcome.Ok(ordered)
                    }
                    is Result.Err -> LegOutcome.Fail(fh.message)
                    null -> LegOutcome.Fail("异常（runCatching 里抛出）")
                }
            }



            "em-push2" -> LegOutcome.Skip

            else -> LegOutcome.Skip
        }
    }

    override suspend fun search(keyword: String, scope: SearchScope): Result<List<SearchHit>> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return Result.Ok(emptyList())
        // scope 进 key（理由同 EastmoneyRepository），过滤在缓存之后做
        val cacheKey = k("search:" + scope.name + ":" + kw.lowercase())
        val r = cache.get(cacheKey, CacheKind.SEARCH, CacheCodecs.hits) {
            // 主线程 IO 防线（v1.9.11）：searchUncached 里是阻塞的 HttpURLConnection，
            // 不切线程的话 UI 在 LaunchedEffect（Main）里调它 → 主线程打网络。
            withContext(io) { searchUncached(kw) }
        }
        return when (r) {
            is Result.Ok -> Result.Ok(scope.filter(r.value))
            is Result.Err -> r
        }
    }

    private suspend fun searchUncached(kw: String): Result<List<SearchHit>> {
        if (mode == MarketMode.FUT) {
            // 期货没有可用的搜索接口（腾讯 smartbox 只索引 A 股/港股/美股），本地品种表足够：
            // 16 个主力连续，按代码或中文名子串匹配。
            val hits = Gs.FUT_CONTRACTS.filter { (code, name) ->
                code.lowercase().contains(kw.lowercase()) || name.contains(kw)
            }.map { (code, name) ->
                SearchHit(secid = MarketMode.secidOf(mode, code), code = code, name = name, market = mode.label, pinyin = "")
            }
            // 本地品种表没有匹配 = **真的没有这个品种**（不是网络失败）→ 空表，
            // 与下面网络分支的 `Err` 分开（P2-5 的口径：空≠失败）。
            return Result.Ok(hits)
        }

        val body = com.ceres.data.eastmoney.Em.httpGet(Gs.smartboxUrl(kw), referer = Gs.TENCENT_REFERER)
        // P2-5（2026-12-27）：`Body == null` 是"请求没发出去"（闸门/并发/超时/非 2xx），

        // 而 UI 的 `classifyProblem` 还会把它判成 EMPTY（空态），失败被显示成"确实没有"。
        return searchOutcome(body, kw) { b -> Gs.parseSmartbox(b, mode) }
    }

    /**
     * 搜索结果的两种"没结果"必须分开（P2-5，2026-12-27）。
     *
     * - `body == null`：请求没发到源（`Em.httpGet` 在闸门拒发/并发满/超时/非 2xx/空体时都返 null）
     *   → `Err`，文案说清是网络或限流，**不写"没有找到"**；
     * - `body` 非空但解析无命中 → `Ok(emptyList())`：这才是"真的没有匹配"，UI 的空态分支才可达。
     *
     * 抽成函数而不是留在 `searchUncached` 里的理由：这是判据，必须能被探针直接钉
     * （`RouteWiringProbe` 用假回包喂它，不打网络）。
     */
    internal fun searchOutcome(
        body: String?,
        kw: String,
        parse: (String) -> List<SearchHit>,
    ): Result<List<SearchHit>> =
        if (body == null) {
            Result.Err("搜索暂时没成功：请求没发到行情源（网络或限流），稍后再试（${mode.label}）")
        } else {
            val hits = parse(body)
            // known：有响应但没匹配到这只＝真空（"这只不存在"）；请求没发出去/超时在上面已 Err，
            // 两件事别混——空是因为查了没有，不是因为没查成。
            if (hits.isEmpty()) Result.Ok(emptyList()) else Result.Ok(hits)
        }

    /** 探针入口（`RouteWiringProbe`）：判据走上面的真函数，不另写一份。 */
    internal fun forProbeSearchOutcome(body: String?, kw: String): Result<List<SearchHit>> =
        searchOutcome(body, kw) { b -> Gs.parseSmartbox(b, mode) }

    /**
     * 热门搜索：本市场默认自选的涨跌幅绝对值前 12——没有"热搜接口"时最诚实的近似。
     *
     * 为什么是 12 而不是 6（2026-12-07）：发现页热搜是一行**横向滚动**的 chip，每项前面印序号。
     * 序号在 `DiscoverScreen` 里用 `widthIn(min = 14.dp)` 兜两位数，那条修复的**唯一**用例就是
     * 「第 10–12 名」这种两位数序号 —— 只给 6 条时这个排版缺陷永远不可能在样张上现形
     * （`RefusalFallbackProbe` 的判据「热榜样张至少 12 只」正是钉这件事，本轮把它撞红了）。
     * 条数本身就是测试用例，不是"多给几条显得热闹"。
     */
    override suspend fun hotSearch(): Result<List<SearchHit>> =
        cache.get(k("hot"), CacheKind.HOT, CacheCodecs.hits) {
            val r = quotes(secidsOf())
            val list = (r as? Result.Ok)?.value.orEmpty()
            if (list.isEmpty()) Result.Err((r as? Result.Err)?.message ?: "热门搜索获取失败")
            else Result.Ok(
                list.sortedByDescending { kotlin.math.abs(it.pct) }.take(12).map {
                    SearchHit(secid = it.secid, code = it.code, name = it.name, market = mode.label, pinyin = "")
                }
            )
        }

    // ------------------------------------------------------------------ 分时

    override suspend fun trends(secid: String, days: Int): Result<List<TrendPoint>> =
        com.ceres.data.gate.SourceScheduler.inDataset("TRENDS", market = mode.tag) { trends0(secid, days) }

    /**
     * 实时分时（盯盘轮询用）——与 A 股 `HybridRepository.trendsLive` 同一语义。
     *
     * 港美原先没覆写这个方法，`StockScreen`/`ChartFullScreen` 调 `trendsLive()` 落到契约默认体
     * `trends(secid, days)`：盘中会先吐骨架（`skeletonCooled` 命中时直接返回旧快照、后台再刷），
     * 或吃 RepoCache —— 盘中分时图因此可能比 A 股晚一档。这里在**本市场盘中**绕开骨架/缓存直取，
     * 成功结果回填缓存与骨架；非盘中（没有实时可言）仍退回 `trends` 的本地优先 + 完整性闸。
     */
    override suspend fun trendsLive(secid: String, days: Int): Result<List<TrendPoint>> {
        if (!owns(secid)) return foreignErr(secid)
        val open = runCatching {
            com.ceres.data.clock.MarketClock.sessionState(clockMarketOf()).isOpen
        }.getOrDefault(false)
        if (!open) return trends(secid, days)
        val d = days.coerceIn(1, 5)
        return com.ceres.data.gate.SourceScheduler.inDataset("TRENDS", market = mode.tag) {
            val r = withContext(io) { trendsUncached(secid, d) }
            if (r is Result.Ok && r.value.isNotEmpty()) {
                val tkey = com.ceres.data.local.TrendsKey.of(secid, d)
                runCatching { cache.seed(k(tkey), CacheKind.TRENDS, CacheCodecs.trends, r.value) }
                runCatching { writeSkeleton(skelTrends(secid, d), r.value) }
            }
            r
        }
    }

    private suspend fun trends0(secid: String, days: Int): Result<List<TrendPoint>> {
        if (!owns(secid)) return foreignErr(secid)
        val d = days.coerceIn(1, 5)
        // 键带日期（见 `data/local/TrendsKey.kt`）：港美分时同样跨天保留，不带日期就会把昨天的整天当今天。
        val tkey = com.ceres.data.local.TrendsKey.of(secid, d)
        // 骨架优先（同 quotes 那三个前提的简化版）：分时不进内存时先给一屏旧的，后台再刷。
        // 骨架只存"当日分时"一份（每个市场一个文件），多日视图走日 K 那条腿（有日期刻度、且本身走缓存）。
        // 不这么分，`trends(secid, 5)` 会拿到骨架里那份**昨日的当日分时**——2026-11-26 探针就是这么红的。
        if (d == 1 && skeletonCooled("t:" + tkey)) {
            val snap = skeletons.read(skelTrends(secid, d), com.ceres.data.local.GlobalSkeletons.trends, mode.tag)
            // 骨架可能来自**上一个交易日**（昨天收盘后落的整段）：盘中直接给会把"10:23 的图"画到 16:08；
            // 收盘后/盘前则本来就是"该看到的那一场"（2026-12-04 口径），所以放行并由 `trendsUsable` 把关。
            if (snap != null && snap.value.isNotEmpty() && trendsUsable(snap.value, d) &&
                (marketOpenNow() || trendsReachSessionClose(snap.value, d))
            ) {
                skeletonServed["t:" + tkey] = System.currentTimeMillis()
                countSkeletonHit("trends")
                com.ceres.data.PartsSink.Key.current()?.onSkeleton("trends", snap.leg, snap.at)
                if (skeletonFileFresh(skelTrends(secid, d))) return Result.Ok(snap.value)
                scope.launch(io) {
                    runCatching { trendsUncached(secid, d) }.onSuccess { r ->
                        if (r is Result.Ok) {
                            cache.seed(k(tkey), CacheKind.TRENDS, CacheCodecs.trends, r.value)
                            writeSkeleton(skelTrends(secid, d), r.value)
                        }
                    }
                }
                return Result.Ok(snap.value)
            }
        }
        val r = cache.get(k(tkey), CacheKind.TRENDS, CacheCodecs.trends) {
            // 同上：hkfqkline / 新浪分钟线都是阻塞读，必须在 os-net 上跑。
            withContext(io) { trendsUncached(secid, d) }
        }
        if (r is Result.Ok && r.value.isNotEmpty() && !trendsUsable(r.value, d)) {
            // 缓存键是按**今天**的日期写的，但值可能是上一交易日的整段——开盘头几分钟抓到的就是这种
            // （腾讯在当天第一笔成交前把昨收盘整段放在 `minute/query` 里，我们照单落盘，且磁盘档留 4 天）。
            // 只靠"校验后再决定要不要存"挡不住已经躺在盘上的旧值，所以命中之后还要再验一次：
            // 作废这条键，绕过缓存直取（同一次调用里不再读盘）。
            cache.invalidatePrefix(listOf(k(tkey)))
            val fresh = withContext(io) { trendsUncached(secid, d) }
            if (fresh is Result.Ok) writeSkeleton(skelTrends(secid, d), fresh.value)
            return fresh
        }
        if (r is Result.Ok) writeSkeleton(skelTrends(secid, d), r.value)
        return r
    }


    /** 现在是不是"本市场正在盘中"。它是"上一场数据能不能出图"的唯一判据（见 [trendsUsable]）。 */
    private fun marketOpenNow(): Boolean =
        com.ceres.data.clock.MarketClock.sessionState(clockMarketOf()).isOpen


    private fun trendsUsable(pts: List<TrendPoint>, days: Int): Boolean {
        if (pts.size < 2) return false
        // ⓪ 无条件先过"末点不许晚于此刻"：盘前/开盘头几分钟源给的是**上一场整段**
        //    （腾讯在当天第一笔成交前把昨收盘整段放在 `minute/query` 里），照单落盘后键却是今天的日期。

        //    这条判据不需要知道"它是哪一天"——现在 11:55，落在 11:55 之后的末点只能是别的场次。
        //    多日也一样：末点同样不可能在未来。
        val lastMin = pts.maxOf { com.ceres.data.local.TrendsCompleteness.minuteOfDay(it.time) }
        val now = runCatching { com.ceres.data.clock.MarketClock.now(clockMarketOf()) }.getOrNull()
        // 上限只在"今天已经开盘过"时成立：美股 03:47（美东）时今天的盘还没开，源给的上一场末点 16:00
        // 属于上一场而不是未来。第一版直接比 `last > now` 就把 NVDA/MSFT 的上一场判成未来丢掉了
        // （2026-12-10 实测：AAPL 因缓存恰有当日值而通过、这两只走网络必红）。见 `maxAllowedLastMinute`。
        if (now != null && now.isTradeDay && lastMin >= 0) {
            val sessionsNow = runCatching {
                com.ceres.data.clock.MarketClock.profile(clockMarketOf()).sessions
            }.getOrNull().orEmpty()
            val cap = com.ceres.data.local.TrendsCompleteness.maxAllowedLastMinute(sessionsNow, now.minutes)
            if (cap != null && lastMin > cap + com.ceres.data.local.TrendsCompleteness.FUTURE_TOLERANCE_MIN) {
                return false
            }
        }
        if (days > 1) return true
        if (!marketOpenNow()) {
            // 非盘中：只接受"上一交易日那一段"。仅凭时刻不够 —— 盘前任何时刻上"昨天收盘整段"
            // 都合法，于是"标着今天日期的昨收数据"会被无条件放行（criterion-same 审计第一条）。
            // 有 `day` 就比日期（`sessionTradingDay` 在盘前恰好退回上一交易日），老缓存没日期才退回时刻。
            val day = pts.firstOrNull { it.day.isNotBlank() }?.day
            if (!day.isNullOrBlank()) {
                return day == com.ceres.data.clock.MarketClock.sessionTradingDay(clockMarketOf())
            }
            return true
        }
        val day = pts.firstOrNull { it.day.isNotBlank() }?.day.orEmpty()
        if (day.isNotBlank()) {
            return day == com.ceres.data.clock.MarketClock.sessionTradingDay(clockMarketOf())
        }
        return trendsLookLikeToday(pts, days)
    }


    private fun trendsLookLikeToday(pts: List<TrendPoint>, days: Int): Boolean {
        if (days != 1) return true
        val last = pts.lastOrNull()?.time ?: return false
        // 日内分时的时刻一定是 `HH:mm`。出现 `11-26` 这种说明拿到的其实是**日 K 折线**
        // （多日分支的坐标带日期），它不能被当成"今天的分时"用 —— 2026-11-26 缓存里就躺着一份这样的值。
        if (last.length < 5 || last[2] != ':') return false
        val lastMin = (last.substring(0, 2).toIntOrNull() ?: return true) * 60 +
            (last.substring(3, 5).toIntOrNull() ?: return true)
        val cm = when (mode) {
            MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
            MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
            MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
            else -> com.ceres.data.clock.MarketClock.ClockMarket.CN
        }
        val closeMin = com.ceres.data.clock.MarketClock.profile(cm).sessions.lastOrNull()?.last
            ?: return true
        if (lastMin < closeMin) return true
        val now = com.ceres.data.clock.MarketClock.now(cm)
        return !now.isTradeDay || now.minutes >= closeMin
    }

    /**
     * 收盘后：这份分时是不是画到了本市场收盘（否则它是"早上一段的快照"）。
     *
     * 为什么需要它：`trendsLookLikeToday` 只挡"昨天的整段"，挡不住**今天的半段**。
     * 2026-11-26 16:10 港股轮值实测：缓存里躺着 10:42 那份（n=73），而源此刻已给到 16:08 整场；
     * 收盘后按小时档刷新，于是整个晚上打开都只看到上午那条半截曲线（探针 3 条 FAIL 就是这么来的）。
     *
     * 判据：只在**本市场已收盘**时要求；末点 >= 该市场最后一段收盘分钟（容 1 分钟）。
     * 交易中/午休/非交易日一律放行——交易中本来就该在长，不能拿"没画到收盘"当错。
     */
    private fun trendsReachSessionClose(pts: List<TrendPoint>, days: Int): Boolean {
        if (days != 1) return true
        val last = pts.lastOrNull()?.time ?: return false
        if (last.length < 5 || last[2] != ':') return true
        val lastMin = (last.substring(0, 2).toIntOrNull() ?: return true) * 60 +
            (last.substring(3, 5).toIntOrNull() ?: return true)
        val cm = when (mode) {
            MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
            MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
            MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
            else -> com.ceres.data.clock.MarketClock.ClockMarket.CN
        }
        val now = com.ceres.data.clock.MarketClock.now(cm)
        if (!now.isTradeDay) return true
        val closeMin = com.ceres.data.clock.MarketClock.profile(cm).sessions.lastOrNull()?.last
            ?: return true
        if (now.minutes < closeMin) return true
        return lastMin >= closeMin - 1
    }

    /**
     * 末根 K 线所属交易日 == [com.ceres.data.clock.MarketClock.dataSourceDay]（本市场时钟）
     * 才算"当前这一场"。
     *
     * 为什么要有：`barsToTrends(days<=1)` 只取"最后一天"，但那一天可能是**上一场**——
     * 美股盘前（北京 17:00–22:30）、期货夜盘、A 股 09:30 之前，源里都只有上一场整段。
     * 直接接成"今天的分时"，就会把昨天的走势画到今天的卡上（2026-11-26 lead 定的口径：
     * 判定只许用 `MarketClock.dataSourceDay`，**这里不许自己再定一套规则**）。
     *
     * 盘前的语义：美股只有常规时段数据，美东 04:00–09:30 抓到的整段属于上一场，
     * `dataSourceDay` 会给出上一交易日 → 与末根日期不等 → 不合格 → 上层显示「暂无分时」。
     */

    private fun clockMarketOf(): com.ceres.data.clock.MarketClock.ClockMarket = when (mode) {
        MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
        MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
        MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
        else -> com.ceres.data.clock.MarketClock.ClockMarket.CN
    }

    private fun isCurrentSessionBar(lastDate: String?): Boolean {
        val d = lastDate?.take(10) ?: return false
        if (d.length < 10) return false
        val cm = clockMarketOf()
        // 2026-12-04 P0：这里曾经用 `dataSourceDay()`——它写死 `Asia/Shanghai` 且"09:00 前退一天"
        // 是 A 股规矩。北京时间 09:07（纽约周四 20:07 收盘后）拿它比美股 K 线日期**永远不等**，

        // 修法：改用 `sessionTradingDay(market)`——同一张规则表，但"今天"按**市场时区**算。
        val expect = com.ceres.data.clock.MarketClock.sessionTradingDay(cm)

        // 而这里 `d` 是**带横线**的 `yyyy-MM-dd`（`2026-11-27`）——字符串永不相等，
        // 于是美股个股分时与期货分时**恒判"只给到上一场"**，进而 Err → `us:trends` 冷却 60s
        // → 整页写「数据源在限流」，而同一时刻新浪原始行明明是今天（末根 10:05）。
        // 修法：两边都归一成 yyyyMMdd 再比。
        val expect8 = expect.filter { it.isDigit() }.take(8)
        val bar8 = d.filter { it.isDigit() }.take(8)
        if (expect8.length != 8 || bar8.length != 8) return false
        return bar8 == expect8
    }


    private suspend fun trendsUncached(secid: String, days: Int): Result<List<TrendPoint>> {
        val code = MarketMode.bareCode(secid)
        if (mode == MarketMode.CN) return Result.Err(mode.unsupported("分时"))
        val matrix = com.ceres.data.perf.Scheduler.matrixOrShared()
        val notes = ArrayList<String>()
        for (src in trendLegs()) {
            val t0 = System.nanoTime()
            when (val r = runTrendLeg(src, secid, days, code)) {
                is TrendOutcome.Skip -> Unit
                is TrendOutcome.Ok -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.TRENDS, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000)
                    _noteWin(src, "TRENDS")
                    return Result.Ok(r.value)
                }
                is TrendOutcome.Empty -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.TRENDS, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000, empty = true, msg = "空结果")
                    notes.add(src + " 空结果（" + r.why + "）")
                }
                is TrendOutcome.Fail -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.TRENDS, src, ok = false,
                        ms = (System.nanoTime() - t0) / 1_000_000, msg = r.msg)
                    notes.add(src + " " + r.msg)
                }
            }
        }
        return Result.Err("分时获取失败（" + mode.label + "）：" + notes.joinToString("；"))
    }


    private fun trendLegs(): List<String> {
        val base = com.ceres.data.perf.DayPolicy
            .candidatesFor(com.ceres.data.perf.DayPolicy.Dataset.TRENDS, mode)
        val extra = if (mode == MarketMode.US) listOf("sina-us-bar") else emptyList()
        return com.ceres.data.LegOrder.order(
            com.ceres.data.SourceMatrix.Api.TRENDS, base + extra,
            com.ceres.data.perf.Scheduler.matrixOrShared(),
        )
    }

    /** 一条分时腿。解析口径与改造前逐行一致，只把结果形态显式化以便统一记账。 */
    private suspend fun runTrendLeg(src: String, secid: String, days: Int, code: String): TrendOutcome =
        when (src) {
            "tencent" -> tencentTrends(days, code)
            "sina-hk-trend" -> sinaHkTrends(secid, days, code)
            "sina-us" -> sinaUsTrends(days, code)
            "sina-us-bar" -> sinaUsBarTrends(days, code)
            "sina-hf" -> sinaFutTrends(days, code)
            else -> TrendOutcome.Skip
        }

    /**
     * 腾讯分时：港股 `minute/query`（交易日 09:30–16:08，含收盘竞价）、美股指数 `appstock/app/usMinute`、
     * 港股多日退日 K。
     *
     * 美股**个股**不走这条腿（新浪分钟线更全、含成交额）→ `Skip`，不记账。
     */
    private suspend fun tencentTrends(days: Int, code: String): TrendOutcome {
        if (mode == MarketMode.HK) {
            val tc = Gs.tencentCode(mode, code) ?: return TrendOutcome.Skip
            if (days <= 1) {
                val body = Gs.ifzq(Gs.ifzqMinuteUrl(tc))
                // 港股这条腿的 `volume` 列**已经是股**，不是手：实测 116.00700（2026-12-18 收盘）
                // 分时量之和 19,393,266 与 quote.volume 19,393,266 **逐位相等**；而原来按默认
                // `lotDiv = 100` 又除了一遍，于是图上量轴只有日量的 1/100（9,998 股 vs 1939.33 万股，

                // 单位声明也跟着走：`Quote.volumeUnit` 对港股是 SHARES，分时不能偷偷按手。
                val pts = Gs.parseIfzqMinute(body?.let { com.ceres.data.Json.tryParse(it) }, tc, lotDiv = 1.0)
                // 开盘头几分钟（甚至整个早盘，取决于该票有没有成交）腾讯会把**上一交易日的整段**
                // 放在 `minute/query` 里返回。2026-11-26 10:27 实测：原始行只有 58 行（09:30–10:27），
                // 而缓存里躺着 332 行（末点 16:08）——就是 09:2x 那次抓到的昨收盘整段，按今天的日期键落盘了。
                // 所以「非空」不等于「是今天」：过一次 trendsUsable，不合格就如实报出来交给下一条腿。
                if (pts.isNotEmpty() && trendsUsable(pts, days)) return TrendOutcome.Ok(pts)
                if (pts.isNotEmpty()) {
                    return TrendOutcome.Empty("腾讯分时给的是上一交易日整段（末点 " + pts.last().time + "）")
                }
                return TrendOutcome.Empty("腾讯分时无数据：" + Gs.ifzqMinuteUrl(tc))
            }
            // 多日：腾讯不给港股多日分钟线，退到日 K 画折线（有真实日期刻度，比空图有用）
            val kBody = Gs.ifzq(Gs.ifzqKlineUrl(tc, "day", days.coerceAtLeast(5) * 2))
            val bars = Gs.parseIfzqBars(kBody?.let { com.ceres.data.Json.tryParse(it) }, tc, "day")
            // 腾讯日 K 的量是**手**，均价分母 ×100（默认值）
            val pts = Gs.barsToTrends(bars, days, dated = true, lotDiv = 100.0)
            return if (pts.isNotEmpty()) TrendOutcome.Ok(pts)
            else TrendOutcome.Fail("腾讯日 K 无数据：" + Gs.ifzqKlineUrl(tc, "day", days))
        }
        if (mode == MarketMode.US) {
            // 美股**指数**分时：腾讯 `appstock/app/usMinute/query` 实测有整场 391 点
            // （usINX/usDJI/usIXIC 都能取，0930 起每分钟价+累计量），
            // 而新浪的 `US_MinKService.getMinK` 对这些指数符号返回空 → 原来只剩 1 点。
            val idxTicker = usIndexTicker(code) ?: return TrendOutcome.Skip
            val tc = "us$idxTicker"
            val body = com.ceres.data.eastmoney.Em.httpGet(
                com.ceres.data.eastmoney.Tencent.usMinuteUrl(tc),
                referer = "https://gu.qq.com/",
            )
            val root = com.ceres.data.Json.tryParse(body ?: "")
            val pts = com.ceres.data.eastmoney.Tencent.parseUsMinute(root, tc)
            // 盘前（美东 09:30 之前）腾讯 usMinute 给的是**上一场**整段，而个股那条腿已经用
            // isCurrentSessionBar 挡掉了同一件事。两条腿口径必须一致：否则同一天里

            // （2026-11-26 17:08 北京=04:08 美东，样张 live-us-market-3 的台阶即此）。
            // 2026-12-04：非盘中（盘前/收盘后/非交易日）**放行**上一场（所有行情终端都这么画），
            // 由 `trendsUsable` 统一把关、由 `problems["TRENDS"]` 标「这是上一场」。
            if (pts.isNotEmpty() && trendsUsable(pts, days)) return TrendOutcome.Ok(pts)
            return TrendOutcome.Empty("腾讯指数分时此刻不可用（" + tc + "，" + pts.size + " 点）")
        }
        return TrendOutcome.Skip
    }

    /**
     * 新浪港股分时（T2 备用腿）。**必须带顶替标记**：没有标记时 `tryAcquire` 会静默拒发，
     * 表现成「新浪港股分时不可达」——2026-11-27 datascout 的 C8 扫到的正是这一类。
     * 窗口按标的：同一只港股 5 分钟内最多顶替一次。
     */
    private suspend fun sinaHkTrends(secid: String, days: Int, code: String): TrendOutcome {
        if (mode != MarketMode.HK || days > 1) return TrendOutcome.Skip
        val sinaUrl = Gs.ifzqSinaHkMinuteUrl(code)
        val sinaBody = com.ceres.data.gate.SourceScheduler.withBackupKey("trends:" + secid) {
            com.ceres.data.eastmoney.Em.httpGet(sinaUrl, timeoutMs = 10_000)
        }
        // 逐日核对再解析（2026-11-26 自查）：`day=` 的响应是**按天分组的数组**，
        // 只有每组首行带 date。原来把各组拍平直接用，`day=5` 会拼成「一天 1660 点」，
        // 昨收/昨日整段混进今天。这里把「今天」按香港时区算出来传下去，对不上的整天丢掉。
        val hkToday = com.ceres.data.clock.MarketClock
            .now(com.ceres.data.clock.MarketClock.ClockMarket.HK).date
        val sinaPts = Gs.parseSinaHkMinute(
            sinaBody?.let { com.ceres.data.Json.tryParse(it) }, days,
            // 港股的量是**股**，与腾讯腿同一口径（那边 `parseIfzqMinute(lotDiv = 1.0)`）。
            // 这里以前吃默认值 100，于是同一条腿换成新浪时量轴差 100 倍（R4 D-12）。
            lotDiv = 1.0,
            expectDate = hkToday,
        )
        if (sinaPts.isNotEmpty() && trendsUsable(sinaPts, days)) {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                api = "hk-trends",
                detail = "腾讯分时无数据，改用新浪（" + code + "，" + sinaPts.size + " 点）",
                ms = 0,
            )
            return TrendOutcome.Ok(sinaPts)
        }
        return TrendOutcome.Empty("新浪分时也没有今天（" + hkToday + "）的数据：" + sinaUrl)
    }


    private suspend fun sinaUsTrends(days: Int, code: String): TrendOutcome {
        if (mode != MarketMode.US || usIndexTicker(code) != null) return TrendOutcome.Skip
        var lastErr = ""
        for (type in intArrayOf(1, 5)) {
            val url = Gs.sinaUsMinKUrl(code, type)
            val body = com.ceres.data.eastmoney.Em.httpGet(url, referer = Gs.SINA_REFERER)
            val rows = Gs.parseSinaRows(body)
            // 美股分钟线的 `v` 是股：不再 ÷100 折成手，单位随结果声明为 SHARES（与日 K 腿一致）
            val bars = Gs.sinaRowsToBars(rows, lotDiv = 1.0, hasAmount = true, volumeUnit = com.ceres.data.VolumeUnit.SHARES)
            if (bars.isEmpty()) {
                lastErr = if (body.isNullOrBlank()) "新浪美股 $type 分钟线无回包（WAF/超时）：$url"
                else "新浪美股 $type 分钟线回包无法解析（${body.length} 字节，可能是 `IO.XSRV2.CallbackList` 外壳变了）：$url"
                continue
            }
            // 同一判据：非盘中放行上一场（图要有东西可画），盘中才要求「末根属于本场」。
            if (days <= 1 && marketOpenNow() && !isCurrentSessionBar(bars.lastOrNull()?.date)) {
                lastErr = "新浪美股 $type 分钟线只给到上一场（末根 ${bars.last().date.take(10)}），不作为今天"
                continue
            }
            // 新浪美股的量是**股**，均价分母不能按"手"×100（R4 D-10）
            val pts = Gs.barsToTrends(bars, days, dated = days > 1, lotDiv = 1.0)
            if (pts.isNotEmpty()) {
                noteSessionSpan(code, bars, pts)
                return TrendOutcome.Ok(pts)
            }
            lastErr = "新浪美股 $type 分钟线解析出 0 点（回包 ${body?.length ?: 0} 字节）"
        }
        return TrendOutcome.Fail(lastErr.ifBlank { "新浪美股分钟线没有可用数据" })
    }

    /**
     * 美股日 K 兜底（`sina-us-bar` 那一段）。**绝不把 1 个点当「分时」返回**：
     * 以前这里 `if (line.isNotEmpty()) Ok(line)`，于是一根日 K 也当分时交出去，
     * 详情页拿到 n=1 只能显示「暂无分时数据」，而日志里一个字都没有（Lead UsTrendProbe 就是这样）。
     */
    private suspend fun sinaUsBarTrends(days: Int, code: String): TrendOutcome {
        if (mode != MarketMode.US) return TrendOutcome.Skip
        val daily = usBars(code, "day", days.coerceAtLeast(5) * 3)
        val line = Gs.barsToTrends(daily, days, dated = true, lotDiv = 1.0)
        if (line.size >= 2) {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                api = "us-trends",
                detail = "分钟线两档都取不到，退到日 K 折线（$code，${line.size} 根）",
                ms = 0,
            )
            return TrendOutcome.Ok(line)
        }
        return TrendOutcome.Fail(
            if (line.size == 1) "日 K 兜底也只有 1 根（一根日线不是分时），已丢弃" else "日 K 兜底无数据",
        )
    }

    /**
     * 新浪期货分时 + 日 K 兜底（`sina-hf`，期货唯一提供者）。
     *
     * 期货分时按「场次」取，不按日历日期：跨午夜的夜盘会被日期劈开，
     * 且新浪会把周五夜盘尾巴标成下周一（只剩 1 根 → 界面空图，见 futuresSessionTrends KDoc）。
     */
    private suspend fun sinaFutTrends(days: Int, code: String): TrendOutcome {
        if (mode != MarketMode.FUT) return TrendOutcome.Skip
        val body = com.ceres.data.eastmoney.Em.httpGet(Gs.sinaFutMinuteUrl(code), referer = Gs.SINA_REFERER)
        val rows = Gs.parseSinaRows(body)
        val bars = Gs.sinaRowsToBars(rows, lotDiv = 1.0, hasAmount = false, volumeUnit = com.ceres.data.VolumeUnit.HANDS)
        val pts = Gs.futuresSessionTrends(bars, days)
        // 期货夜盘（21:00–02:30）归属由 `MarketClock` 算（夜盘归下一个交易日），这里只比对。
        //
        // 比对基准必须是**已经过场次切分后的最后一点**，不是原始 bars 的末根：
        // 新浪会把周五夜盘尾巴标成下周一 00:00（那根是「未来点」，已被 futuresSessionTrends 丢掉），
        // 拿它去比「本场」必然不等 → 判成「只给到上一场」→ 退回日 K，界面又只剩 1 根。
        // 2026-12-05 实测：沪铜/沪金就是这样从 239/278 点掉回 1 点的。
        var lastErr = ""
        if (pts.isNotEmpty()) {
            val inSession = days > 1 || !marketOpenNow() ||
                // `day` 只在每个交易日**首点**填（语义是「整段属于哪一场」），
                // 取 last() 拿到的是空串 —— 我第一次就是这么改的，三只票全退到日 K。
                isCurrentSessionBar(pts.firstOrNull { it.day.isNotBlank() }?.day)
            if (inSession) return TrendOutcome.Ok(pts)
            lastErr = "新浪期货分时只给到上一场（末点属于 ${pts.lastOrNull()?.day ?: "未知场次"}），不作为今天"
        } else {
            lastErr = "新浪期货分时无数据：" + Gs.sinaFutMinuteUrl(code)
        }
        val daily = futDaily(code)
        val line = Gs.barsToTrends(daily, days, dated = true, lotDiv = 1.0)
        return if (line.isNotEmpty()) TrendOutcome.Ok(line) else TrendOutcome.Fail(lastErr)
    }


    private fun noteSessionSpan(code: String, bars: List<Bar>, pts: List<TrendPoint>) {
        val lastDay = bars.maxOfOrNull { it.date.take(10) } ?: return
        val etToday = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")).toString()
        val outOfSession = pts.count { p ->
            val hm = p.time.takeLast(5)
            hm < "09:30" || hm > "16:00"
        }
        if (lastDay != etToday || outOfSession > 0) {
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                api = "us-trends",
                detail = "美股分时会话自检：$code 最新一场 $lastDay（美东今天 $etToday）· " +
                    "越界点数 $outOfSession/${pts.size}",
                ms = 0,
            )
        }
    }

    // ------------------------------------------------------------------ K 线

    override suspend fun bars(secid: String, klt: Int, limit: Int): Result<List<Bar>> =
        com.ceres.data.gate.SourceScheduler.inDataset("BARS", market = mode.tag) { bars0(secid, klt, limit) }

    private suspend fun bars0(secid: String, klt: Int, limit: Int): Result<List<Bar>> {
        if (!owns(secid)) return foreignErr(secid)
        // 单位口径见 `barsCacheKey()`：旧键（可能含手口径歧义行）不读，新键只放股口径。
        // 下限给 1 而不是 10：调用方要 5 根就是 5 根（四市场对照 P2）。给 10 根是因为
        // "太少了画不出来"，但那是 UI 的判断，数据层越权替它加量，会让"要 5 根拿到 10 根"
        // 这种差异在对照表里看起来像另一个 bug。
        val n = limit.coerceIn(1, 500)
        // 骨架优先（2026-11-26）：港美日 K 冷启时先给上次那一屏，后台补新（同 quotes 的套路）。
        if (skeletonCooled("b:$secid:$klt")) {
            val snap = skeletons.read(skelBars(secid, klt), com.ceres.data.local.GlobalSkeletons.bars, mode.tag)
            val old = snap?.value

            // 骨架里存的是"上次那次要的那一段"，这次要 240 根、骨架只有 120 根时，
            // 老写法照样 `Ok(old)` → 图表悄悄少一半历史，而 `parts` 里看不出任何异常。
            // 例外是"这只票全历史就没有 n 根"（次新股/新上市 ETF）：那种情况网络也给不出更多，
            // 于是记在 `shortHistory` 里，下次按它自己的上限服务，不会每次都白打网络。
            val enough = old != null &&
                (old.size >= n || old.size >= (shortHistory["$secid|$klt"] ?: Int.MAX_VALUE))
            if (enough && old != null) {
                skeletonServed["b:$secid:$klt"] = System.currentTimeMillis()
                countSkeletonHit("bars")
                com.ceres.data.PartsSink.Key.current()?.onSkeleton("bars", snap.leg, snap.at)
                if (skeletonFileFresh(skelBars(secid, klt))) return Result.Ok(old)
                scope.launch(io) {
                    runCatching { barsUncached(secid, klt, BARS_FETCH_LIMIT) }.onSuccess { r ->
                        if (r is Result.Ok) {
                            if (r.value.size < n) shortHistory["$secid|$klt"] = r.value.size
                            writeSkeleton(skelBars(secid, klt), r.value)
                        }
                    }
                }
                return Result.Ok(ageBars(secid, klt, old.takeLast(n)))
            }
        }
        // **缓存键不带 `n`**：港美日 K 的源（新浪 `US_MinKService.getDailyK`）一次回**全历史**
        // （~943KB），我们只画最后一两百根。键里带 n 的话，图表要 120 根、指标要 250 根、
        // 全屏要 500 根就会各算一次，等于同一天同一只票被反复拉全历史——1.9.32 真机日志里
        // `US_MinKService.getDailyK` 4 分钟内出现 15 次、单次 300–650ms 就是这么来的。
        // 现在固定按 `BARS_FETCH_LIMIT` 取一份、按需切片，键固定为 `secid:klt`。
        val key = barsCacheKey(secid, klt)
        val full = cache.get(key, CacheKind.BARS, CacheCodecs.bars) {
            // 同上：日 K 也是阻塞读。
            withContext(io) { barsUncached(secid, klt, BARS_FETCH_LIMIT) }
        }
        return when (full) {
            is Result.Ok -> {
                val rows = full.value
                // 源本身就不够 n 根（次新股/新 ETF）：记下来，下次允许骨架按这个上限顶替，
                // 否则"骨架 60 根 < 要 240 根"会让这只票每次开页都白打一次网络。
                if (rows.size < n) shortHistory["$secid|$klt"] = rows.size
                // 取到就顺手更新骨架（2026-11-26 骨架分市场）——原代码把这两行残留在了 `when` 之前，
                // 引用了不存在的 `r`，整棵树编译红；位置上移进"真的拿到数据"分支才是原意。
                writeSkeleton(skelBars(secid, klt), rows)
                val out = if (rows.size <= n) rows else rows.takeLast(n)
                Result.Ok(ageBars(secid, klt, out))
            }
            is Result.Err -> full
        }
    }


    private fun ageBars(secid: String, klt: Int, rows: List<com.ceres.data.Bar>): List<com.ceres.data.Bar> {
        if (rows.isEmpty()) return rows
        val lastDate = rows.last().date.take(10)
        if (lastDate.length < 10) return rows
        if (isCurrentSessionBar(lastDate)) return rows
        val tag = "barsAge:" + secid + ":" + klt
        val now = System.currentTimeMillis()
        if (now - (skeletonServed[tag] ?: 0L) > SKELETON_COOLDOWN_MS) {
            skeletonServed[tag] = now
            scope.launch(io) {
                runCatching { barsUncached(secid, klt, BARS_FETCH_LIMIT) }.onSuccess { r ->
                    if (r is Result.Ok) {
                        // 新的一份已经写进骨架（下一次读先命中它）；再把主路径那份旧缓存作废，
                        // 否则 `CacheKind.BARS` 6 小时 TTL 会让旧序列继续被读出来。
                        cache.invalidatePrefix(listOf(barsCacheKey(secid, klt)))
                        writeSkeleton(skelBars(secid, klt), r.value)
                    }
                }
            }
            com.ceres.data.diag.RuntimeLog.event(
                com.ceres.data.diag.RuntimeLog.Kind.FALLBACK,
                api = "bars-stale",
                detail = mode.tag + " " + secid + " klt=" + klt + " 末根 " + lastDate +
                    " 不是本交易日（已后台补，本次仍给 " + rows.size + " 根）",
                ms = 0,
            )
        }
        return rows.map { if (it.stale) it else it.copy(stale = true) }
    }

    /**
     * 港美 K 线的**缓存键带单位版本**（`u2s` = 2026-12-27 起"数是股、标签是股"的写入口径）。
     *
     * 为什么用换键而不是"读出来纠正"（lead 2026-12-27 明确否掉那种写法）：
     * 旧缓存里的行有两种可能，**无法从数据本身分辨** ——
     *  - B11 之前 `parseIfzqBars` 在这里 ÷100 折手（`GlobalEndpoints.kt` 的旧 KDoc 还写在）；
     *  - `CacheCodecs.bars.decode` 对缺第 8 列的旧行按 `HANDS` 兜底。
     * 也就是说旧行可能是"23.59 万股被写成 23.59 万手"，也可能是"数就是手"。
     * 盲改标签会把后者放大 100×、盲清零会把前者抹掉 —— 两种都是无声撒谎。
     *
     * 所以：老键**不删、也不再读**（自然过期），新键只容纳新口径写入的行；
     * 骨架文件名同样带版本（`skelBars()`），避免旧骨架的歧义行被读回来。
     */
    internal fun barsCacheKey(secid: String, klt: Int): String =
        if (mode == com.ceres.data.MarketMode.HK || mode == com.ceres.data.MarketMode.US) {
            k("bars:" + secid + ":" + klt + ":u2s")
        } else {
            k("bars:" + secid + ":" + klt)
        }

    /** 港美 K 线一次取多少根：够全屏 + 指标用，又不必按调用方 limit 反复取。 */
    private val BARS_FETCH_LIMIT = 500



    /** 分时末点落后多久就该提示（分钟）。港股新浪腿实测晚 10–15 分钟，取 10 做阈值。 */
    private val TRENDS_LAG_WARN_MIN = 10   // 同上


    /** 港美日线能力：`hk_daily`（116 段）/ `us_daily`（105-107 段）分别体检过才用。 */
    private fun tushareOverseasOk(): Boolean {
        val token = com.ceres.data.tushare.TradeCalCache.token() ?: return false
        val api = if (mode == MarketMode.HK) "hk_daily" else "us_daily"
        if (com.ceres.data.tushare.TushareBudget.of(api).permanentlyBlocked) return false
        val st = com.ceres.data.tushare.TushareCapabilities.cached(token)
            ?.caps?.firstOrNull { it.api == api }?.state
        // 同 EastmoneyRepository.tushareOk：未测/无报告允许首次真实调用并写回结论，已知坏状态才拦
        return st == null ||
            st == com.ceres.data.tushare.TushareCapabilities.State.OK ||
            st == com.ceres.data.tushare.TushareCapabilities.State.UNTESTED
    }


    private suspend fun barsUncached(secid: String, klt: Int, limit: Int): Result<List<Bar>> {
        val code = MarketMode.bareCode(secid)
        val matrix = com.ceres.data.perf.Scheduler.matrixOrShared()
        val notes = ArrayList<String>()
        for (src in barLegs()) {
            val t0 = System.nanoTime()
            when (val r = runBarLeg(src, secid, code, klt, limit)) {
                is BarOutcome.Skip -> Unit
                is BarOutcome.Ok -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.BARS, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000)
                    _noteWin(src, "BARS")
                    return Result.Ok(r.value)
                }
                is BarOutcome.Thin -> {
                    // 「该源不提供这个周期」：一根 K 线画不出图，**不是**「K 线很短」。
                    // 记 empty（`SourceMatrix` 的 empty 口径正是「源活着但给不出这个接口的数据」）。
                    matrix.note(com.ceres.data.SourceMatrix.Api.BARS, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000, empty = true,
                        msg = "只有 " + r.n + " 根（该源不提供这个周期）")
                    notes.add(src + " 只有 " + r.n + " 根（该源不提供这个周期）")
                }
                is BarOutcome.Fail -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.BARS, src, ok = false,
                        ms = (System.nanoTime() - t0) / 1_000_000, msg = r.msg)
                    notes.add(src + " " + r.msg)
                }
            }
        }
        return Result.Err("K 线获取失败（" + mode.label + "）：" + notes.joinToString("；"))
    }

    /**
     * K 线的候选腿集合 → 矩阵排序。
     *
     * `twelvedata` 是补进来的 KEY 腿：`DayPolicy` 的 BARS 表里没有它（港美 BARS 行只登记
     * `sina-us-bar/tencent/em-his/tushare/sina-us-index`），但原代码真的会在
     * 「配了 Key + 是美股个股」时先问它（`/time_series` 的 `exchange_timezone` 明确是纽约，
     * 比腾讯的后缀规则稳）。它既然在跑，就必须能被记账 —— 否则"这条腿到底有没有被用过"查不到。
     */
    private fun barLegs(): List<String> {
        val base = com.ceres.data.perf.DayPolicy
            .candidatesFor(com.ceres.data.perf.DayPolicy.Dataset.BARS, mode)
        val extra = if (mode == MarketMode.US && com.ceres.data.us.TwelveDataClient.configured()) {
            listOf("twelvedata")
        } else {
            emptyList()
        }
        return com.ceres.data.LegOrder.order(
            com.ceres.data.SourceMatrix.Api.BARS, base + extra,
            com.ceres.data.perf.Scheduler.matrixOrShared(),
        )
    }

    /** 一条 K 线腿。解析口径与改造前一致（含 `takeLast(limit)`、聚合周月、≥2 根判据）。 */
    private suspend fun runBarLeg(
        src: String, secid: String, code: String, klt: Int, limit: Int,
    ): BarOutcome = when (src) {
        // 美股指数日线：腾讯这条腿只回 1 根（`usIXIC`/`usDJI`/`usINX` 都没有指数历史，
        // 带后缀也救不回来，2026-11-23 复测），所以先问新浪的 `US_MinKService.getDailyK`。
        "sina-us-index" -> {
            if (klt != 101 || !com.ceres.data.sina.UsIndexSource.supports(secid)) {
                BarOutcome.Skip
            } else {
                when (val r = runCatching { com.ceres.data.sina.UsIndexSource.bars(secid, limit) }.getOrNull()) {
                    null -> BarOutcome.Fail("异常")
                    is Result.Ok -> if (r.value.isEmpty()) BarOutcome.Thin(0) else BarOutcome.Ok(r.value)
                    is Result.Err -> BarOutcome.Fail(r.message)
                }
            }
        }

        // 港美日线：tushare `hk_daily`/`us_daily`（KEY 腿，只在能力体检 OK 时启用）。
        // 量额先做自洽检查（成交额 ÷(量 × 价) 落在 0.2~5 才采信），否则只留 OHLC——
        // 港美的 vol 到底是「股」还是「手」我们还没与腾讯逐只对过，宁可少两列也不写错单位。
        "tushare" -> {
            if (klt != 101 || (mode != MarketMode.HK && mode != MarketMode.US) || !tushareOverseasOk()) {
                BarOutcome.Skip
            } else {
                when (val ts = runCatching { com.ceres.data.tushare.TushareEnrich.overseasDailyBars(secid, limit) }.getOrNull()) {
                    null -> BarOutcome.Fail("异常")
                    is Result.Ok -> if (ts.value.isEmpty()) BarOutcome.Thin(0) else BarOutcome.Ok(ts.value)
                    is Result.Err -> BarOutcome.Fail(ts.message)
                }
            }
        }

        // 美股个股 KEY 腿：`/time_series` 给 OHLCV（volume 是股）。
        "twelvedata" -> {
            if (mode != MarketMode.US || com.ceres.data.us.TwelveDataClient.symbolOf(secid) == null ||
                !com.ceres.data.us.TwelveDataClient.configured()
            ) {
                BarOutcome.Skip
            } else {
                when (val td = runCatching { com.ceres.data.us.TwelveDataClient.bars(secid, klt, limit) }.getOrNull()) {
                    null -> BarOutcome.Fail("异常")
                    is Result.Ok -> if (td.value.size >= 2) BarOutcome.Ok(td.value) else BarOutcome.Thin(td.value.size)
                    is Result.Err -> BarOutcome.Fail(td.message)
                }
            }
        }

        // 期货（新浪 nf_，唯一提供者）：日 K 全历史，周/月由日 K 聚合。
        "sina-hf" -> {
            if (mode != MarketMode.FUT) BarOutcome.Skip
            else {
                val daily = futDaily(code)
                if (daily.isEmpty()) {
                    BarOutcome.Fail("新浪期货日K无数据：" + Gs.sinaFutDailyUrl(code))
                } else {
                    val out = when (klt) {
                        102 -> aggregate(daily, 5)
                        103 -> aggregate(daily, 20)
                        else -> daily
                    }
                    BarOutcome.Ok(out.takeLast(limit))
                }
            }
        }

        // 腾讯港美 K 线：港股 `hkfqkline`、美股 `usXXX.OQ`（后缀靠 `usBars` 猜并记忆）。
        "tencent", "tencent-hk-bar" -> {
            if (mode == MarketMode.FUT) BarOutcome.Skip
            else {
                val period = when (klt) {
                    102 -> "week"
                    103 -> "month"
                    else -> "day"
                }
                val out = if (mode == MarketMode.US) {
                    usBars(code, period, limit)
                } else if (mode == MarketMode.HK) {
                    val tc = Gs.tencentCode(mode, code) ?: return BarOutcome.Skip
                    Gs.parseIfzqBars(
                        Gs.ifzq(Gs.ifzqKlineUrl(tc, period, limit))?.let { com.ceres.data.Json.tryParse(it) },
                        tc, period,
                    )
                } else {
                    return BarOutcome.Skip
                }
                // 一根 K 线画不出图（美股指数在腾讯只有日线，`klt=60` 会回 1 根；
                // 2026-11-24 ContractFuzz 抓到 `105.DJI klt=60` 回 1 根，UI 画成一条空白带）。
                if (out.size < 2) BarOutcome.Thin(out.size) else BarOutcome.Ok(out)
            }
        }

        // 新浪美股日 K（`SinaUsDailyBar`，一次回全历史 943KB、burst=1）。
        // 只覆盖 105/106/107 段个股；指数与其它段由 `supports()` 判掉 → Skip（不喂假失败）。
        "sina-us-bar" -> {
            if (mode != MarketMode.US || klt != 101 || !com.ceres.data.sina.SinaUsDailyBar.supports(secid)) {
                BarOutcome.Skip
            } else {
                when (val r = runCatching { com.ceres.data.sina.SinaUsDailyBar.bars(secid, limit) }.getOrNull()) {
                    null -> BarOutcome.Fail("异常")
                    is Result.Ok -> if (r.value.size >= 2) BarOutcome.Ok(r.value.takeLast(limit)) else BarOutcome.Thin(r.value.size)
                    is Result.Err -> BarOutcome.Fail(r.message)
                }
            }
        }



        "em-his" -> BarOutcome.Skip

        else -> BarOutcome.Skip
    }

    /**
     * 美股指数 secid 的裸代码 → 腾讯 usMinute 的符号后半段。
     *
     * 两套写法都要认：`105.DJI/IXIC/INX`（东财美股指数市场号）与 `100.DJIA/NDX/SPX`（大盘卡那套）。
     * 注意 `100.NDX` 在东财等价于**纳斯达克综合**（腾讯 usIXIC），不是纳斯达克 100。
     */
    private fun usIndexTicker(code: String): String? = when (code.uppercase()) {
        "DJI", "DJIA" -> "DJI"
        "IXIC", "NDX" -> "IXIC"
        "INX", "SPX" -> "INX"
        else -> null
    }

    /**
     * 美股代码的交易所后缀。腾讯的美股 K 线**必须**带后缀（`usAAPL.OQ` 才有 20 根历史，
     * `usAAPL` 只回 2 根垃圾行），而行情接口不带后缀。后缀从行情返回里抄：
     * `v_usAAPL="200~苹果~AAPL.OQ~…"` 第 3 段就是完整代码。解析一次就记住（[usSuffix]）。
     */
    private val usSuffix = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 脏行判据：`yyyy-MM-dd` 里 400 天以前的直接不要（只用于极短列表，正常历史不受影响）。 */
    private val recentCutoff: String = java.time.LocalDate.now().minusDays(400).toString()

    private suspend fun usBars(code: String, period: String, limit: Int): List<Bar> {
        // 腾讯美股的符号是 `us` + 代码 + 交易所后缀（.OQ 纳斯达克 / .N 纽交所），
        // 少了 `us` 前缀它直接当港股处理、返回空；少了后缀只有 2 根垃圾行（实测）。
        val bare = "us" + code.uppercase()
        val candidates = ArrayList<String>(3)
        usSuffix[code.uppercase()]?.let { candidates.add(it) }
        candidates.add("$bare.OQ")
        candidates.add("$bare.N")
        candidates.add(bare)

        var best: List<Bar> = emptyList()
        for (tc in candidates) {
            val body = Gs.ifzq(Gs.ifzqKlineUrl(tc, period, limit)) ?: continue
            val bars = Gs.parseIfzqBars(com.ceres.data.Json.tryParse(body), tc, period)
            if (bars.size > best.size) best = bars
            // 后缀猜对了：记住它，后面同一只票不再多打两次
            if (bars.size >= limit / 2 + 1) {
                usSuffix[code.uppercase()] = tc
                break
            }
        }
        // 脏行清理：不带后缀时腾讯会回一条 2011 年的历史行 + 一条今天的行（实测 2 根），
        // 画在图上就是"从 2011 拉到今天"的假长线。行数极少时丢掉 400 天以前的行。
        return if (best.size in 1..3) best.filter { it.date >= recentCutoff } else best
    }

    /** 期货主力连续日 K（新浪，2009 年起全历史）。 */
    private suspend fun futDaily(code: String): List<Bar> {
        val body = com.ceres.data.eastmoney.Em.httpGet(Gs.sinaFutDailyUrl(code), referer = Gs.SINA_REFERER)
        val rows = Gs.parseSinaRows(body)
        return Gs.sinaRowsToBars(rows, lotDiv = 1.0, hasAmount = false, volumeUnit = com.ceres.data.VolumeUnit.HANDS)
    }

    /** 日 K 聚合成周/月 K：开盘取首、收盘取尾、高低取极值、量额累加。 */
    private fun aggregate(daily: List<Bar>, group: Int): List<Bar> =
        daily.chunked(group).map { g ->
            Bar(
                date = g.first().date,
                open = g.first().open,
                close = g.last().close,
                high = g.maxOf { it.high },
                low = g.minOf { it.low },
                volume = g.sumOf { it.volume },
                amount = g.sumOf { it.amount },
                // 聚合不能丢单位（周/月 K 从日 K 来，单位跟着日 K 走）
                volumeUnit = g.first().volumeUnit,
            )
        }

    // ------------------------------------------------------------------ 详情

    /**
     * 详情页四块并行拉：行情（1s 快照级）/分时/日 K。
     *
     * 资讯（2026-11-27 更正）：以前这里写"港美资讯接口都要专有 token、拿不到"，所以 `news = emptyList()`。
     * datascout 实测东财 `np-listapi` 对 `116.00700` / `105.AAPL` 都回 8 条（`totle_hits:5000`），
     * 于是那句话变成"没人去取，UI 只好印『近期没有相关资讯』"——把能力差异写成了事实。
     * 现在详情里并行取一次（失败只吞掉，不影响行情/分时/K 线那三块），UI 才有东西可显示。
     */
    override suspend fun detail(secid: String): Result<StockDetail> =
        if (!owns(secid)) foreignErr(secid) else coroutineScope {
        val quoteD = async(io) { quotes(listOf(secid)) }
        val trendD = async(io) { trends(secid, 1) }
        // 拉 260 根：52 周高低要"近 252 根日 K"，只要 120 根会算成半年的高低点。
        val barD = async(io) { bars(secid, 101, com.ceres.data.stat.RangeStats.WINDOW_252D + 8) }
        // 资讯与上面三块并行；失败不阻塞详情（pageBundle 那条路另有 `problems["NEWS"]` 记原因）
        val newsD = async(io) { news(secid, 20) }
        val q0 = (quoteD.await() as? Result.Ok)?.value?.firstOrNull()
        val trends = (trendD.await() as? Result.Ok)?.value.orEmpty()
        val bars = (barD.await() as? Result.Ok)?.value.orEmpty()
        val newsRows = (newsD.await() as? Result.Ok)?.value.orEmpty()
        // 美股补估值：腾讯腿只给 PE 与总市值（f39/f44），**PB 谁都不给**，指标页那一格恒为「—」。
        // Finnhub 的 `metric.pbAnnual` / `profile2.marketCapitalization` 是唯一现成来源。
        // 只补空、不覆盖：腾讯的 PE 是我们一直在用的口径，别因为"有 Key 了"就换一套数。
        val q = if (mode == MarketMode.US && q0 != null) enrichUsQuote(q0) else q0
        // 公司资料（G21）：东财港美 F10。**空 = 该标的没有资料（ETF）** → profile 留 null，UI 整块不渲染。
        // 刻意**不**往 StockDetail 里塞分红：港美每股股息是 HKD/USD，而 `dividendPerShare` 的契约是"元/股"，
        // 塞进去就是"5.3 港元记成 5.3 元"的隐性错误；分红走 `dividends()`，币种随记录一起给。
        val profRes = runCatching { com.ceres.data.emf10.EmF10Source.profile(secid) }.getOrNull()
        val profile = (profRes as? Result.Ok)?.value?.takeIf { p -> p.fullName.isNotBlank() }
        // 52 周高低：两套口径各存各的（见 StockDetail.high252d 的 KDoc）。
        val hl = com.ceres.data.stat.RangeStats.highLow(bars)
        val src52 = if (mode == MarketMode.US && com.ceres.data.us.FinnhubClient.configured()) {
            (runCatching { com.ceres.data.us.FinnhubClient.valuation(secid) }.getOrNull() as? Result.Ok)?.value
        } else null
        if (q == null && trends.isEmpty() && bars.isEmpty()) {
            Result.Err("该标的暂时取不到数据（${mode.label} $secid）")
        } else {
            Result.Ok(
                StockDetail(
                    quote = q ?: Quote(
                        secid = secid, code = MarketMode.bareCode(secid),
                        name = NameFallback.resolve(secid, q?.name, MarketMode.nameHint(secid)),
                        price = bars.lastOrNull()?.close ?: 0.0, prevClose = 0.0,
                    ),
                    trends = trends,
                    bars = bars,
                    // 港美期货没有五档：`book()` 是 Err，这里必须是 **null** 而不是空壳。
                    // 以前塞 `OrderBook(emptyList(), emptyList())`，UI 按 `book != null` 判会画出一个
                    // 空盘口（四市场对照 P1 抓到的就是这个）。能力差异就该是 null。
                    book = null,
                    news = newsRows,
                    profile = profile,
                    high252d = hl?.first ?: 0.0,
                    low252d = hl?.second ?: 0.0,
                    offHighPct = if (hl != null) {
                        com.ceres.data.stat.RangeStats.offHighPct(q?.price ?: 0.0, hl.first)
                    } else 0.0,
                    srcHigh52w = src52?.high52w ?: 0.0,
                    srcLow52w = src52?.low52w ?: 0.0,
                    // 分红：A 股那条腿（`CompanySource`）本来只覆盖 A 股，港美走的是
                    // `em-f10` 的 `RPT_HKF10_INFO_DIVIDEND` / `RPT_USF10_INFO_DIVIDEND`，
                    // 数据是有的（腾讯 27 条、苹果 40 条），但 `dividendKnown` 一直没人赋值
                    // → 详情页永远显示「—」。这里按"拿到记录就是 known"打开，拿不到保持 false。
                    dividendKnown = runCatching { dividends(secid) }
                        .getOrNull()?.let { it is Result.Ok && it.value.isNotEmpty() } ?: false,
                )
            )
        }
    }

    /**
     * 美股估值补位（**只补空**）。
     *
     * 现状（2026-11-25 实测腾讯 `usAAPL`）：`f39`=PE 39.04、`f43`=振幅 2.30、`f44`=总市值 50910.77 亿，
     * 而 `f40`（PB）恒为空 —— 所以指标页"市净率"这一格对所有美股都是「—」。
     *
     * 口径提醒（写在这里免得以后混用）：Finnhub 的 `peTTM` 与腾讯的 `f39` 都是滚动市盈率，
     * 但 `pbAnnual` 是**年化** PB，和东财 A 股的 PB(MRQ) 不是一个口径；港股没有这条腿。
     *
     * 失败静默（[Result.Err] 或异常都返回原值）：这是"补字段"，补不到就让 UI 显示「—」，
     * 绝不能因此把整张详情页判成错误。
     */
    private suspend fun enrichUsQuote(q: Quote): Quote {
        if (!com.ceres.data.us.FinnhubClient.configured()) return q
        val v = runCatching { com.ceres.data.us.FinnhubClient.valuation(q.secid) }
            .getOrNull() as? Result.Ok ?: return q
        val val0 = v.value
        return q.copy(
            pe = if (q.pe > 0.0) q.pe else val0.peTtm,
            pb = if (q.pb > 0.0) q.pb else val0.pb,
            marketCap = if (q.marketCap > 0.0) q.marketCap else val0.marketCap,
        )
    }

    /**
     * 分红记录（G19）：港美走东财 F10（`emf10/EmF10Source`）。
     *
     * **空列表不是失败**：ETF（SPY/02800）与从不分红的标的（小米 03690）返回 `Ok(emptyList())`；
     * 只有网络/接口/解析错才 `Err`。
     */
    override suspend fun dividends(secid: String): Result<List<com.ceres.data.DividendRecord>> {
        if (!owns(secid)) return foreignErr(secid)
        return runCatching { com.ceres.data.emf10.EmF10Source.dividends(secid) }
            .getOrElse { Result.Err("分红记录暂时取不到（${mode.label}）") }
    }

    /**
     * 分红记录（带空缺原因）。港美的"空"有两种，必须分开：
     *  - ETF（SPY/02800）与从不分红的标的（小米 03690）：`known=false` + 人话原因；
     *  - 源取不到：`Err`（UI 说"可重试"）。
     * 不再多说一句"没有分红记录"，因为我们只知道**源里没有已实施记录**。
     */
    override suspend fun dividendsEx(secid: String, limit: Int): Result<com.ceres.data.DividendList> {
        if (!owns(secid)) return foreignErr(secid)
        val rows = when (val r = dividends(secid)) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val cut = if (limit <= 0) rows else rows.take(limit)
        return Result.Ok(
            com.ceres.data.DividendList(
                rows = cut,
                known = cut.isNotEmpty(),
                note = if (cut.isEmpty()) "东财 F10 没有这只标的的已实施分红记录（ETF/从不分红/刚上市）" else "",
            )
        )
    }

    /**
     * 财报（2026-11-29 跨市场对照 P0 修）。
     *
     * 原先这里**没有 override**，`MarketRouter.financials` 落到契约默认体
     * `Result.Err("financials() not supported")`，界面上被 `MetricsScreen` 翻成
     * "该数据源暂未提供财报数据"——把"我们没接"说成了"源没有"。实际上
     * `FinancialSource.load()` 早按 secid 市场号分三支：`116.` 走 `RPT_HKF10_FN_MAININDICATOR`、
     * `105.` 走 `RPT_USF10_FN_INCOME`，与 A 股 `RPT_LICO_FN_CPD` 同一台 datacenter-web。
     *
     * 缓存键与 A 股共用 `fin:<secid>`（`CacheKind.FINANCIALS` 6h 内存 / 1d 磁盘）：
     * 同一只票只有一份财报，加市场前缀反而让"按前缀清缓存"与 A 股各自为政。
     */

    override suspend fun fundamentals(secids: List<String>): Result<Map<String, com.ceres.data.FundamentalBrief>> =
        withContext(io) {
            // G-09：港/美/期货的基础面榜单**没有接**，必须显式 Err（由上层翻成"该市场不支持"），
            // 不能交 `Ok(emptyMap())` —— 空 map 会被上层读成"查过了，这些票没有基本面"。
            if (mode != MarketMode.CN) {
                return@withContext Result.Err(mode.unsupported("基本面"))
            }
            val mine = secids.filter { owns(it) }
            if (mine.isEmpty()) return@withContext Result.Ok(emptyMap())
            val snap = when (val r = com.ceres.data.eastmoney.FinancialSnapshot.loadCached()) {
                is com.ceres.data.Result.Ok -> r.value
                is com.ceres.data.Result.Err -> return@withContext Result.Err(r.message)
            }
            val out = HashMap<String, com.ceres.data.FundamentalBrief>(mine.size)
            for (id in mine) {
                val code = id.substringAfter('.', "")
                val b = snap.byCode[code] ?: continue
                out[id] = com.ceres.data.FundamentalBrief(snap.reportDate, b.roe, b.ocfToProfit, b.netProfit)
            }
            Result.Ok(out)
        }

    override suspend fun financials(secid: String): Result<com.ceres.data.FinancialReport> {
        if (!owns(secid)) return foreignErr(secid)
        return cache.get("fin:$secid", CacheKind.FINANCIALS, CacheCodecs.financials) {
            withContext(io) { com.ceres.data.eastmoney.FinancialSource.load(secid) }
        }
    }


    override suspend fun manualRefresh(secids: List<String>) {
        manualRefresh(secids, com.ceres.data.gate.SourceScheduler.RefreshReason.USER)
    }

    /**
     * 手动刷新报价（带原因；G-04）：`USER` 额外做一次单次探测（清相关桶冷却 + 一次性 allowProbe），
     * `BACKGROUND` 不触发。
     */
    suspend fun manualRefresh(
        secids: List<String>,
        reason: com.ceres.data.gate.SourceScheduler.RefreshReason,
    ) {
        val own = secids.map { it.trim() }.filter { it.isNotEmpty() && owns(it) }
        if (own.isEmpty()) return
        if (reason == com.ceres.data.gate.SourceScheduler.RefreshReason.USER) {
            grantGlobalUserRetry(listOf("QUOTES"))
        }
        runCatching { cache.invalidatePrefix(listOf(k("quotes:"))) }
        own.chunked(QUOTE_BATCH).forEach { chunk ->
            runCatching { quotes(chunk.sorted()) }
        }
    }

    /**
     * 手动刷新 K 线（2026-11-29 跨市场对照 P0 修）。
     *
     * 契约默认体同为 `= Unit`。个股页 K 线「重试」的调用顺序是
     * `manualRefreshBars(...)` 然后 `bars(...)`（`StockScreen.kt:1692`）：
     * 前者空转、后者命中 6h 内存档或骨架 → **屏幕一个字不变**，看起来就是按钮坏了。
     */
    override suspend fun manualRefreshBars(secid: String, klt: Int, limit: Int) {
        manualRefreshBars(secid, klt, limit, com.ceres.data.gate.SourceScheduler.RefreshReason.USER)
    }

    suspend fun manualRefreshBars(
        secid: String,
        klt: Int,
        limit: Int,
        reason: com.ceres.data.gate.SourceScheduler.RefreshReason,
    ) {
        val id = secid.trim()
        if (id.isEmpty() || !owns(id)) return
        if (reason == com.ceres.data.gate.SourceScheduler.RefreshReason.USER) {
            grantGlobalUserRetry(listOf("BARS"))
        }
        // 按键不带条数（见 `bars0` 注释）：作废 `bars:<secid>:<klt>` 一条即可
        runCatching { cache.invalidatePrefix(listOf(k("bars:$id:$klt"))) }
        // 骨架"已给过"记录清零 = 下一次 `bars()` 允许再走网络，而不是又被旧骨架顶回来
        skeletonServed["b:$id:$klt"] = 0L
        runCatching { barsUncached(id, klt, limit.coerceIn(1, 500)) }
    }

    /**
     * 手动刷新分时（2026-11-29 跨市场对照 P0 修）。
     *
     * 个股页分时「重试」调 `refreshTrends(...)`（`StockScreen.kt:1452`）。港美原先没 override →
     * 默认体退化成 `trends()`（普通取数，命中缓存），同样是"点了没反应"。
     * 分时键带当日日期（`TrendsKey.of`），作废后直取，并顺手把骨架更新成新的一份。
     */
    override suspend fun refreshTrends(secid: String, days: Int): Result<List<TrendPoint>> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("refreshTrends(): empty secid")
        if (owns(id)) runCatching { grantGlobalUserRetry(listOf("TRENDS")) }
        if (!owns(id)) return foreignErr(id)
        val d = days.coerceIn(1, 5)
        val tkey = k(com.ceres.data.local.TrendsKey.of(id, d))
        runCatching { cache.invalidatePrefix(listOf(tkey)) }
        skeletonServed["t:$tkey"] = 0L
        val r = withContext(io) { trendsUncached(id, d) }
        if (r is Result.Ok && r.value.isNotEmpty()) {
            runCatching { writeSkeleton(skelTrends(id, d), r.value) }
        }
        return r
    }

    /**
     * 迷你走势（2026-11-29 跨市场对照 P0 修）。
     *
     * `miniSeries()` 在 `HybridRepository` 里只兜 A 股（非 A 股直接 `foreignSecid`），
     * 而港美/期货**原先没有 override** → 落到契约默认体 `Err("miniSeries() not supported")`。
     * 港美列表页的迷你走势正是靠它（`quotes.sk` 骨架 + `miniSeries` 四档降级）。
     *
     * 降级链与 A 股同序（分时 → 60 分 K → 日 K → 指数报价），但每一档都走本市场自己的腿：
     * 港美分时（腾讯/新浪分钟）、港美日 K（腾讯/新浪全历史），都是已有能力，不新增源。
     */
    override suspend fun miniSeries(secid: String): Result<com.ceres.data.MiniSeries> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("miniSeries(): empty secid")
        if (!owns(id)) return foreignErr(id)
        // 场次日按该 secid 自己的市场算（旧写法用 A 股 dataSourceDay：港美迷你走势的 at 会标错日）。
        val today = runCatching {
            com.ceres.data.clock.MarketClock.sessionTradingDay(MarketMode.of(id).toClockMarket())
        }.getOrDefault("").replace("-", "")
        // ① 当日分时（最新鲜；港美港股有真分时、美股新浪分钟、期货新浪 1 分钟）
        (trends(id, 1) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let {
            return Result.Ok(com.ceres.data.MiniSeries(it, stale = false, at = today, source = "trends"))
        }
        // ①b 与分时页同一条路再取一次：`trendsLive` 绕过缓存/骨架/失败冷却直问源。

        // 降到日K 等分铺满（看起来像走完一天），而点进详情页（走 trendsLive）一切正常。
        (trendsLive(id, 1) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let {
            return Result.Ok(com.ceres.data.MiniSeries(it, stale = false, at = today, source = "trends"))
        }
        // 盘中分时拿不到就如实说没有（Sparkline 画占位虚线，与分时页同口径）：
        // 不许拿日K 等分铺满去冒充"今天的走势"。
        if (runCatching {
                com.ceres.data.clock.MarketClock.isTradingWindow(com.ceres.data.clock.MarketClock.now(clockMarketOf()))
            }.getOrDefault(false)
        ) {
            return Result.Err("盘中分时取不到：$id（不拿日K 冒充今日走势）")
        }
        // ② 日 K（港美日 K 一次回全历史，取尾部即可）
        (bars(id, 101, 60) as? Result.Ok)?.value?.takeIf { it.isNotEmpty() }?.let { bs ->
            return Result.Ok(barsToMini(bs, "barsDay", today))
        }
        // ③ 指数/合约只给得出快照时，退成单点（标 stale，界面据此知道连不成线）
        (quotes(listOf(id)) as? Result.Ok)?.value?.firstOrNull()?.let { q ->
            return Result.Ok(
                com.ceres.data.MiniSeries(
                    listOf(TrendPoint("", q.price, q.price, q.volume)),
                    stale = true,
                    at = today,
                    source = "quote",
                )
            )
        }
        return Result.Err("没有可画的走势：$id（分时/日K/快照都拿不到，${mode.label}）")
    }

    /** K 线 → 折线（与 A 股 `barsToSeries` 同一口径：收盘价成线，时间标签取日期尾段）。 */
    private fun barsToMini(bars: List<Bar>, source: String, today: String): com.ceres.data.MiniSeries {
        val points = bars.map { b ->
            TrendPoint(
                time = if (b.date.length >= 10) b.date.takeLast(5) else b.date,
                price = b.close,
                avg = b.close,
                volume = b.volume,
            )
        }
        return com.ceres.data.MiniSeries(points, stale = false, at = today, source = source)
    }

    /**
     * 板块分页 / 搜索（2026-11-29 跨市场对照 P0 修）。
     *
     * 这两个在 `HybridRepository` 里有真实现（从 `fullBoards(kind)` 切页 / 名称匹配），
     * 而港美原先没 override → 落到契约默认体 `Err("boardPage() not supported")`。
     * 后果是 AI 分析页的板块选择器（`BoardPicker.kt` 对市场**没有任何分支**）
     * 在港美模式下给出「能力不支持」的空面板，而板块页对同市场给的是完整的能力说明——
     * 同一个问题两条路径两种口径。
     *
     * 港美的"板块"不是东财 BK 码，而是我在 `boards()` 里明确拒绝的那一套，
     * 所以这里**照样拒绝**，但用 `mode.unsupported(...)` 的中文人话（带市场名），
     * 而不是让英文契约默认体上屏。
     */
    override suspend fun boardPage(
        kind: BoardKind,
        group: String?,
        offset: Int,
        limit: Int,
    ): Result<List<Board>> = Result.Err(mode.unsupported("板块分页"))

    override suspend fun boardSearch(keyword: String, kind: BoardKind?): Result<List<Board>> =
        Result.Err(mode.unsupported("板块搜索"))

    override suspend fun boardGroups(kind: BoardKind): Result<List<com.ceres.data.BoardGroup>> =
        Result.Err(mode.unsupported("板块大类"))


    override suspend fun flowSnapshot(secid: String): Result<com.ceres.data.FlowSnapshot> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("flowSnapshot(): empty secid")
        if (!owns(id)) return foreignErr(id)
        return Result.Err(mode.unsupported("逐笔资金流向"))
    }

    /**
     * 图表预取（2026-11-29 跨市场对照 P0 修）。
     *
     * 契约默认体是 `{}`（空实现）。港美原先没有 override，于是**打开个股详情页时
     * 一张图都不预热**，进图表页要等一次网络（A 股那边是 3 只 × 多周期的链条）。
     * 这里补一条最小可用的预取：详情页进来先并行拉该票的常用周期，
     * 走 `MinuteVault`/缓存已有的路径，不新增源。
     */
    override fun prefetchCharts(secid: String, klt: Int, neighbours: List<String>) {
        val id = secid.trim()
        if (id.isEmpty() || !owns(id)) return
        val chain = (listOf(id) + neighbours.filter { it.isNotBlank() && it != id }).distinct().take(3)
        scope.launch(io) {
            chain.forEach { sid ->
                runCatching { bars(sid, klt, BARS_FETCH_LIMIT) }
                runCatching { trends(sid, 1) }
            }
        }
    }

    /**
     * 全市场派生矩阵粗筛（2026-11-29 跨市场对照 P0 修）。
     *
     * `derivedScan` 扫的是 **A 股本地库的派生矩阵**（`localdb/DerivedMatrix`），
     * 港美没有本地 K 线库，这条腿结构上不存在。原先没 override → 契约默认体英文
     * `Err("derivedScan() not supported")`，`MarketRouter.kt:678` 按账户市场转发到港美，
     * 量化页在港美模式会拿到英文机翻。
     */
    override suspend fun derivedScan(
        predicate: (secid: String, row: com.ceres.data.localdb.DerivedMatrix.Row) -> Boolean,
    ): Result<com.ceres.data.localdb.DerivedMatrix.ScanResult> =
        Result.Err(mode.unsupported("全市场派生矩阵粗筛（只有 A 股有本地 K 线库）"))

    // ------------------------------------------------- 本市场不提供的能力（明确报错，不造假）

    override suspend fun book(secid: String): Result<OrderBook> = Result.Err(mode.unsupported("五档盘口"))

    override suspend fun boards(kind: BoardKind, limit: Int): Result<List<Board>> = Result.Err(mode.unsupported("板块"))

    override suspend fun rank(kind: RankKind, limit: Int): Result<List<Quote>> = Result.Err(mode.unsupported("排行榜"))

    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> =
        Result.Err(mode.unsupported("板块成分股"))

    /**
     * 港美**有真板块归属**（东财 `qt/slist?spt=3`，实测 `116.00700` total=53 / `105.AAPL` total=22，
     * `f13=201` HK / `202` US）。所以这里不报"不支持"——报不支持会让我们把已有的数据说成没有。
     *
     * 但必须记住一条（Lead 2026-11-28 裁决）：**港美板块是交易所/数据源自己的行业分类，
     * 与 A 股东财行业不一一对应**。所以：
     *  - 可以回答"这只票属于哪些板块"（就是这个函数）；
     *  - **不许**拿 `HK28 软件服务` 和 `BK0438 食品饮料` 同列排行、更不许混在一起算中位数。
     *
     * 指数（`100.HSI`）回 `rc=102 / data:null` → `Ok(emptyList())`，那是"指数没有板块归属"，
     * 不是失败。
     */
    override suspend fun boardsOf(secid: String): Result<List<Board>> {
        val id = secid.trim()
        if (id.isEmpty()) return Result.Err("boardsOf(): empty secid")
        if (!owns(id)) return Result.Err("${mode.tag} 数据层不处理 $id")
        return cache.get("boardsOf:$id", CacheKind.BOARDS_OF, CacheCodecs.boards) {
            withContext(io) {
                val r = com.ceres.data.eastmoney.Em.getFromHosts(
                    com.ceres.data.eastmoney.Em.QUOTE_HOSTS,
                    com.ceres.data.eastmoney.Em.slistBoardsPath(id, 1, com.ceres.data.eastmoney.Em.PAGE_MAX),
                ) ?: return@withContext Result.Err("板块反查没响应（$id）")
                Result.Ok(
                    com.ceres.data.eastmoney.Em.slistBoards(
                        com.ceres.data.Json.tryParse(r.second),
                    ),
                )
            }
        }
    }

    /**
     * 港美的"全量成分股"**没有腿**：`GlobalRepository` 的 `boards()`/`constituents()` 恒 Err
     * （东财 push2 的板块成分股接口只认 A 股 BK 码）。如实报 Err，不退回有偏样本。
     */
    override suspend fun constituentsFull(
        boardCode: String,
        sortBy: com.ceres.data.ConstituentSort,
    ): Result<com.ceres.data.Constituents> = Result.Err(mode.unsupported("板块成分股"))

    /**
     * 港美资讯。**只有美股有腿**（Finnhub `/company-news`，实测免费档可用，含标题/摘要/来源/链接）；
     * 港股没有——东财港金的公告接口与 Finnhub 都不覆盖港股个股新闻，这里如实 Err，不做"看起来接了"。
     */
    /**
     * 港美个股资讯（B3）。
     *
     * 两条腿，**东财 `np-listapi` 在前**：
     *  1. `np-listapi`：与 A 股同一个源（`mTypeAndCode=116.00700` / `105.AAPL` 实测都回文章，2026-11-26），
     *     中文、带摘要与时间，`page_size` 固定 8–10 条（一次要更多要翻页）；
     *  2. 美股 Finnhub `/company-news`：只有配了 Key 才走，英文原文，作为东财挂掉时的备胎。
     *
     * **空列表不是失败**：真的没新闻（次新股/小票）返回 `Ok(emptyList())`，让 `pageBundle` 的 `problems`
     * 去写"这只票今天没有资讯"；只有两条腿都 `Err` 才 `Err`（此时 UI 该说"可重试"）。
     */
    override suspend fun news(secid: String?, limit: Int): Result<List<NewsItem>> =
        com.ceres.data.gate.SourceScheduler.inDataset("NEWS", market = mode.tag) { news0(secid, limit) }


    private suspend fun news0(secid: String?, limit: Int): Result<List<NewsItem>> {
        val asked = limit.coerceIn(1, 20)
        val id = secid?.trim().orEmpty()
        if (id.isEmpty()) return marketNews(asked)
        if (!owns(id)) return Result.Err(mode.unsupported("资讯"))
        val matrix = com.ceres.data.perf.Scheduler.matrixOrShared()
        val notes = ArrayList<String>()
        for (src in newsLegs()) {
            val t0 = System.nanoTime()
            when (val r = runNewsLeg(src, id, asked)) {
                is NewsOutcome.Skip -> Unit
                is NewsOutcome.Ok -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.NEWS, src, ok = true,
                        ms = (System.nanoTime() - t0) / 1_000_000)
                    _noteWin(src, "NEWS")
                    return Result.Ok(r.value)
                }
                is NewsOutcome.Fail -> {
                    matrix.note(com.ceres.data.SourceMatrix.Api.NEWS, src, ok = false,
                        ms = (System.nanoTime() - t0) / 1_000_000, msg = r.msg)
                    notes.add(src + " " + r.msg)
                }
            }
        }
        return Result.Err(notes.joinToString("；").ifBlank { mode.unsupported("资讯") })
    }

    /** 资讯候选腿（带 secid）：`DayPolicy` 表 + US 已配置的 Finnhub（KEY 腿）→ 矩阵排序。 */
    private fun newsLegs(): List<String> {
        val base = com.ceres.data.perf.DayPolicy
            .candidatesFor(com.ceres.data.perf.DayPolicy.Dataset.NEWS, mode)
        val extra = if (mode == MarketMode.US && com.ceres.data.us.FinnhubClient.configured()) {
            listOf("finnhub")
        } else {
            emptyList()
        }
        return com.ceres.data.LegOrder.order(
            com.ceres.data.SourceMatrix.Api.NEWS, base + extra,
            com.ceres.data.perf.Scheduler.matrixOrShared(),
        )
    }

    /** 一条资讯腿。空列表按「合法答案」返回 [NewsOutcome.Ok]（不是 Fail，也不是 Empty）。 */
    private suspend fun runNewsLeg(src: String, id: String, asked: Int): NewsOutcome = when (src) {
        "em-news" -> {
            val url = com.ceres.data.eastmoney.Em.HOST_NEWS_LIST +
                com.ceres.data.eastmoney.Em.stockNewsPath(id, asked.coerceAtMost(10))
            val body = runCatching { com.ceres.data.eastmoney.Em.httpGet(url) }.getOrNull()
            if (body.isNullOrBlank()) {
                NewsOutcome.Fail("东财资讯没响应")
            } else {
                val root = runCatching { com.ceres.data.Json.parse(body) }.getOrNull()
                NewsOutcome.Ok(com.ceres.data.eastmoney.Em.stockNews(root).take(asked))
            }
        }
        "finnhub" -> {
            if (mode != MarketMode.US || !com.ceres.data.us.FinnhubClient.configured()) {
                NewsOutcome.Skip
            } else {
                when (val r = runCatching { com.ceres.data.us.FinnhubClient.news(id, asked) }.getOrNull()) {
                    null -> NewsOutcome.Skip
                    is Result.Ok -> NewsOutcome.Ok(r.value)
                    is Result.Err -> NewsOutcome.Fail(r.message)
                }
            }
        }
        else -> NewsOutcome.Skip
    }

    /**
     * 本市场「发现页资讯」（不带 secid 时）。
     *
     * 2026-12-06 补：以前这里直接 `Err("港美资讯需要指定标的（港股暂无全市场快讯源）")`，
     * 于是港美/期货模式的发现页「市场资讯」整块印错误、也**没有翻页**——
     * 而东财 `np-listapi` 对这两个市场其实是有腿的，实测（2026-12-06 21:50）：
     *   · `mTypeAndCode=116` / `105` / `113`（只给市场号）→ `totalHits=5000` 但 list 为空，
     *     说明"整市场"这个粒度东财不认；
     *   · `mTypeAndCode=116.00700`（具体标的）→ 正常回 10 条中文资讯。
     *
     * 所以做法是**用本市场自选当采样池**逐只取，再按下标把各票的条目交错合并：
     * 不是"挑一只最热的当市场资讯"（那会把一屏变成腾讯的专题），也不是"全市场快讯"（没有那个源）。
     *
     * 为什么交错而不是按时间排序：各只票的 `showTime` 只到分钟，同分钟内的顺序无法自证；
     * 按时间排会得到"看起来有时间序、实际是按字符串比较"的假秩序。交错合并在页面上看到的
     * 是"这一轮从每只票各取几条"，读起来是采样而不是榜单，与事实相符。
     *
     * **一只都取不到就如实 Err**（而不是返回空列表）：空列表的语义是"真的没新闻"，
     * 会把"源全挂了"伪装成"今天很平静"。
     */
    private suspend fun marketNews(limit: Int): Result<List<NewsItem>> {
        // 采样池：自选前 6 只。只要 6 只的原因是可算的——每只 3 条、合并后 18 条足够一屏，
        // 而 6 只 × 1 请求 = 6 次，在 NEWS 数据集的令牌桶里完全放得下（比 A 股单次 columns 还便宜）。
        val seed = mode.defaultWatchlist.take(6).map { it.secid }
        if (seed.isEmpty()) return Result.Err("${mode.label}没有可用于取资讯的标的表")
        val notes = ArrayList<String>()
        val per = limit.coerceIn(1, 20).let { (it / seed.size + 1).coerceIn(2, 10) }
        val lists = seed.map { id ->
            val url = com.ceres.data.eastmoney.Em.HOST_NEWS_LIST +
                com.ceres.data.eastmoney.Em.stockNewsPath(id, per)
            val body = runCatching { com.ceres.data.eastmoney.Em.httpGet(url) }.getOrNull()
            if (body.isNullOrBlank()) {
                notes.add("$id 无响应")
                return@map emptyList<NewsItem>()
            }
            val items = com.ceres.data.eastmoney.Em.stockNews(
                runCatching { com.ceres.data.Json.parse(body) }.getOrNull(),
            )
            if (items.isEmpty()) notes.add("$id 空")
            items
        }
        if (lists.all { it.isEmpty() }) {
            return Result.Err("${mode.label}资讯取不到：" + notes.joinToString("; ").take(180))
        }
        _noteWin("em-news", "NEWS")
        // 交错合并 + 去重（同一篇稿会被多只票挂到自己的资讯下）。
        val out = LinkedHashMap<String, NewsItem>(limit * 2)
        var round = 0
        while (out.size < limit && lists.any { round < it.size }) {
            for (l in lists) l.getOrNull(round)?.let { out.putIfAbsent(it.id.ifBlank { it.title }, it) }
            round++
        }
        return Result.Ok(out.values.take(limit).toList())
    }

    override suspend fun breadth(): Result<Breadth> = Result.Err(mode.unsupported("涨跌家数"))


    override suspend fun capital(secid: String): Result<Capital> {
        if (mode != MarketMode.HK && mode != MarketMode.US) return Result.Err(mode.unsupported("主力资金"))
        // **一次网络都不打**（2026-11-26 改）。以前的实现会真发一次东财 `stock/get`
        // （f62/f66/f72/f78/f84 那套），港美实测**空回包**，于是解析出全 0 后再判"未提供"：
        // 效果是每个港美个股页首帧白付一次请求（实测 +124ms），而且正好是"热开 http=0"
        // 这只红灯笼里最后亮着的那盏。港美资金流在公开通道里确实没有

        // 所以这里直接给原因，让 `PageBundle.problems["CAPITAL"]` 立刻有话说。
        return Result.Err("$secid 的分档资金：港美无公开资金流通道（东财 fflow 对港美空回包，实测见 docs/api.md §12）")
    }

    override suspend fun trades(secid: String, count: Int): Result<List<Trade>> = Result.Err(mode.unsupported("逐笔成交"))

    override suspend fun screen(filter: ScreenFilter): Result<List<Quote>> = Result.Err(mode.unsupported("条件筛选"))

    /** 冷启动预热：指数 + 自选 + 分时（都走缓存，重复调用幂等且失败静默）。 */
    override suspend fun warmup(watchlist: List<String>) {
        val ids = (mode.indices.map { it.secid } + watchlist.filter { MarketMode.of(it) == mode } + secidsOf())
            .distinct()
        coroutineScope {
            val jobs = ArrayList<kotlinx.coroutines.Deferred<*>>(ids.size + 2)
            jobs.add(async(io) { runCatching { indices() } })
            jobs.add(async(io) { runCatching { hotSearch() } })
            for (id in ids) {
                jobs.add(async(io) { runCatching { quotes(listOf(id)) } })
                jobs.add(async(io) { runCatching { trends(id, 1) } })
            }
            jobs.awaitAll()
        }
    }

    /** 两条主链各打一次，给设置页的"源延迟"卡片用；失败也要计入 failRate。 */
    override suspend fun probeLatency(): Map<String, LatencySample> {
        val out = LinkedHashMap<String, LatencySample>()
        val first = secidsOf().first()
        val tc = Gs.tencentCode(mode, MarketMode.bareCode(first))
        if (tc != null) out["tencent"] = sample(Gs.ifzqKlineUrl(tc, "day", 20), "tencent", "腾讯K线", null)
        val sc = Gs.sinaCode(mode, MarketMode.bareCode(first))
        if (sc != null) out["sina"] = sample(Gs.sinaQuoteUrl(listOf(sc)), "sina", "新浪行情", Gs.GBK)
        return out
    }

    private fun sample(url: String, id: String, name: String, charset: java.nio.charset.Charset?): LatencySample {
        val t0 = System.nanoTime()
        val body = if (charset != null) {
            com.ceres.data.eastmoney.Em.httpGet(url, referer = Gs.SINA_REFERER, charset = charset)
        } else {
            com.ceres.data.eastmoney.Em.httpGet(url, referer = Gs.TENCENT_REFERER)
        }
        val ms = ((System.nanoTime() - t0) / 1_000_000).toInt()
        val ok = !body.isNullOrBlank()
        return LatencySample(
            id = id, name = name,
            lastMs = if (ok) ms else 0,
            avgMs = if (ok) ms else 0,
            p50Ms = if (ok) ms else 0,
            failRate = if (ok) 0.0 else 1.0,
            lastSuccessAt = if (ok) System.currentTimeMillis() else 0L,
            ok = ok,
            samples = 1,
            note = if (ok) "" else "本次探测无响应（$url）",
        )
    }

    // ------------------------------------------------------------------ 缓存出口

    override fun cacheStats(): String = mode.label + "：" + cache.stats()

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

    override fun cacheClear() {
        cache.clear()
    }

    fun cacheClearBytes(): Long = cache.clear()

    /**
     * 一条腿这次给出的结果形态。
     *
     * 为什么不直接返回 `Result`：`Result.Err` 把"没能力跑"（Skip：本市场不认这条腿、
     * 没配 Key、这只票不在该源的符号表里）和"跑了但对方不给"（Fail）挤成同一个类型，
     * 于是矩阵会把"这腿本来就不适用"记成失败 —— 一条不适合的腿被打成 0 分，
     * 下次排序把它沉底，从此这条腿永远不试（假如它是唯一提供者就变成静默拒发）。
     * 分开之后：[Skip] 不记账，[Empty]/[Fail] 才记账。
     */
    /** 一条分时腿的结果形态（与 [LegOutcome] 同一套口径：`Skip` 不记账）。 */
    private sealed class TrendOutcome {
        /** 本市场/本时段不认这条腿（例如美股个股不走腾讯指数分时），没发请求。 */
        object Skip : TrendOutcome()
        data class Ok(val value: List<TrendPoint>) : TrendOutcome()
        /** 跑了但没给出可用的点（含"给的是上一场"）：分时是单标的逐腿，空就是空。 */
        data class Empty(val why: String) : TrendOutcome()
        data class Fail(val msg: String) : TrendOutcome()
    }

    /** 一条 K 线腿的结果形态（口径同 [LegOutcome]：`Skip` 不记账，`Thin` 按 empty 记账）。 */
    private sealed class BarOutcome {
        object Skip : BarOutcome()
        data class Ok(val value: List<Bar>) : BarOutcome()
        /** 给了但不足 2 根：这不是「K 线很短」，是「该源不提供这个周期」。 */
        data class Thin(val n: Int) : BarOutcome()
        data class Fail(val msg: String) : BarOutcome()
    }

    /** 一条资讯腿的结果形态。资讯的「空列表」是合法答案 → 走 [Ok]，不走 Empty。 */
    private sealed class NewsOutcome {
        object Skip : NewsOutcome()
        data class Ok(val value: List<NewsItem>) : NewsOutcome()
        data class Fail(val msg: String) : NewsOutcome()
    }

    private sealed class LegOutcome {
        /** 这条腿对本市场/本批标的没有能力，**没发请求**。不记账。 */
        object Skip : LegOutcome()
        /** 完整覆盖请求的那批标的。 */
        data class Ok(val value: List<Quote>) : LegOutcome()
        /** 只给了一部分：`value` 已按请求顺序回填，`missed` 交给后面的腿。 */
        data class Partial(val value: List<Quote>, val missed: List<String>) : LegOutcome()
        /** 请求成功但一只都没给（`SourceMatrix` 里按失败计分、单独计 emptyCount）。 */
        object Empty : LegOutcome()
        /** 跑失败（网络/解析/异常）。 */
        data class Fail(val msg: String) : LegOutcome()
    }

    override fun cacheCounters(): CacheCounters = cache.counters()

    override fun close() {
        scope.cancel()
    }

    companion object {

        /**
         * 跨实例的"上次谁赢"表：key = `市场tag|数据集`。
         *
         * 只在**同一个进程**内有效 —— 这正是需要的粒度：一次冷启后第一个网络赢家就该被记住，
         * 之后即使缓存命中、仓库实例被新建，也能把腿名补回去。
         */
        val LAST_WIN = java.util.concurrent.ConcurrentHashMap<String, String>()
        /** 港美一次行情需求的硬上限；到点返回已到的，没到的进 `MissingQuote.reason`。 */
        private const val GLOBAL_QUOTES_DEADLINE_MS = 2_200L

        /**
         * 港美"残缺补齐"的等待上限（T-011，2026-12-09）。
         * 口径与 A 股 `HybridRepository.FILL_EXTRA_MS = 2_500L` 一致：补洞发生在**主取数之后**，
         * 不在首屏预算（[GLOBAL_QUOTES_DEADLINE_MS] = 2200ms）里，所以可以多花一点；
         * 超时就发原值 —— 少几只报价比整页迟到更可接受。
         */
        private const val GLOBAL_FILL_EXTRA_MS = 2_500L

        /**
         * 同一组缺失标的两次补齐的最小间隔（30 秒）。
         * 缺的那只通常是"源就没有"（停牌/退市/代码错/非本市场），补也补不到；
         * 不加冷却的话每次页面刷新都会多打一轮腿，把上表中的配额白烧掉。
         */
        private const val FILL_EXTRA_COOLDOWN_MS = 30_000L

        /** 残缺补齐的冷却表：键 = 缺失标的排序拼串，值 = 上次尝试时刻（ms）。 */
        private val FILL_AT = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** 骨架顶过一次后多久才允许再顶（10 秒 = 够 UI 画完首帧并让后台刷新落地）。 */
        private const val SKELETON_COOLDOWN_MS = 10_000L


        private const val SKELETON_FILE_FRESH_MS = 20_000L

        /** 分时点数低于这个值就认为"源只给了最近一段"（A 股一天 240 点、港美 390/330 点）。 */
        private const val MIN_TYPICAL_POINTS = 120

        /** 一次预热最多几只票：与 CN 侧的 `WARM_FOR_MAX_SECIDS` 取同一个量级。 */
        private const val WARM_MAX_SECIDS = 8

        /** 一批多少只：腾讯一次 50 只 URL 约 1.1 KB，仍远低于它的长度上限。 */
        const val QUOTE_BATCH = 50

        /**
         * 缓存目录按市场分开（`cache/global/hk`）：港股 00700 与 A 股 000700 是两只票，
         * 放同一个目录就得靠 key 前缀兜住，一旦哪天有人手写 key 就会串数据。
         */
        fun defaultCacheDir(mode: MarketMode): File {
            val base = System.getenv("CERES_CACHE_DIR")?.let { File(it) }
                ?: File(System.getProperty("java.io.tmpdir") ?: ".", "ceres-cache")
            // **必须和市场隔离 + 版本作用域两道都要**（2026-12-02 数据池摸底发现的不对等）：
            // `.oc` 条目与各市场自己缓存的目录结构，与 A 股仓库（`EastmoneyRepository` 用
            // `DiskScope.scoped(cacheDir)`）是同一套；这里以前只做了市场隔离、没过版本作用域，
            // 于是升级后 A 股旧目录被 `DiskScope.prune` 清掉、港美永远留着 ——
            // 同一份数据两套寿命规则，排查时会被误读成"港美缓存没在淘汰"。
            return com.ceres.data.local.DiskScope.scoped(File(File(base, "global"), mode.tag))
        }
    }

    /**
     * 记"这条腿赢了"。
     *
     * **两处都要记**：`SourceScheduler`（健康分/命中率）与 `PartsSink`（页面级溯源）。
     * 早期只记前者，于是港美/期货整包的 `PageBundle.parts[].leg` 永远是空串 ——
     * `GlobalPartsProbe` 实测 `parts=2 · leg=（空）`：页面上"这一段是谁给的"查不到，
     * 诊断时只能猜（2026-12-04）。A 股那边是 `HybridRepository.run()` 里的 `noteProvenance`
     * 两个都记，港美这条路径自己写了一遍，漏了后者。
     */
    /**
     * 记「复用型数据段」的一次赢（`INDICES` / `BOARDS` 这类**自己不取数**、只是把
     * `QUOTES` 的同一批行情再算一遍的段）。
     *
     * 为什么要单独一个入口：这两段没有自己的腿，但它们的**健康分也该有人记** ——
     * 原来只 `_noteWin` 记了命中率与溯源，矩阵那一行永远是空的，于是
     * 「板块这一段最近是哪条腿在供货」在排序里查不到（`LegOrder` 只能退回候选表顺序）。
     * 记的是**同一个源**，不是"猜一个"，所以两套账口径一致（都记赢、都记成功）。
     */
    private suspend fun _noteReuse(api: com.ceres.data.SourceMatrix.Api, leg: String, dataset: String) {
        runCatching {
            com.ceres.data.perf.Scheduler.matrixOrShared().note(api, leg, ok = true, ms = 0L)
        }
        _noteWin(leg, dataset)
    }

    private suspend fun _noteWin(src: String, dataset: String, tag: com.ceres.data.RepoCache.CacheTag? = null) {
        LAST_WIN[lastWinKey(dataset)] = src
        // 顺手把腿名写进缓存 tag：`store()` 在 fetch 返回之后才落库，用的就是这里的 tag
        // （`Cache.kt:794` 附近 `Entry(..., leg = tag.leg, ...)`）。不写的话，
        // 这条缓存从诞生起就"不知道自己是谁给的"，之后每次命中都在丢腿名。
        if (tag != null && tag.leg.isBlank()) tag.leg = src
        com.ceres.data.gate.SourceScheduler.noteLegWin(src, dataset)
        // 页面级溯源也要记（`PageBundle.parts[].leg`）。A 股走 `HybridRepository.run()`
        // 里的 `noteProvenance`，港美这条路径自己写了一遍却漏了这一半 —— 实测
        // `GlobalPartsProbe` 报 `parts=2 · leg=（空）`，页面上"这段是谁给的"查不到。
        val tier = runCatching { com.ceres.data.gate.SourceTiers.of(src) }.getOrNull()
        com.ceres.data.PartsSink.Key.current()?.onWinner(dataset.lowercase(), src, tier)
    }



    override suspend fun announceRisk(secid: String, days: Int): Result<com.ceres.data.risk.AnnounceRisk> =
        Result.Ok(
            com.ceres.data.risk.AnnouncePolicy.unavailable(
                "${mode.label}公告未接入（巨潮只覆盖 A 股；港美披露在 HKEXnews / SEC EDGAR）"
            )
        )
}
