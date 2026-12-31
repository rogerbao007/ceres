package com.ceres.data.tdx

import com.ceres.data.units.Units

import com.ceres.data.Bar
import com.ceres.data.Board
import com.ceres.data.BoardCodeKind
import com.ceres.data.BoardKind
import com.ceres.data.Breadth
import com.ceres.data.RankKind
import com.ceres.data.clock.MarketClock
import com.ceres.data.local.BarsGate
import com.ceres.data.localdb.AdjFactors
import com.ceres.data.localdb.AdjFit
import com.ceres.data.localdb.BarsFreshness
import com.ceres.data.localdb.LocalDb
import com.ceres.data.localdb.LocalDbFormat
import com.ceres.data.localdb.validRawDay
import com.ceres.data.localdb.settledDate
import com.ceres.data.axdata.ExchangeCalendar
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.BookLevel
import com.ceres.data.Capital
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.ScreenFilter
import com.ceres.data.ScreenResult
import com.ceres.data.StockDetail
import com.ceres.data.TrendPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.ceres.data.VolumeUnit
import java.io.IOException
import java.util.Calendar


/** 统计指数 `880005`：`price=涨、open=跌、low=平、high=总、amount=两市成交额`（值即家数）。 */
internal const val STAT_BREADTH_CODE = "880005"

/** 涨跌停家数的刷新间隔：扫描一次 869ms，不能每屏都扫。 */
internal const val LIMITS_REFRESH_MS = 10 * 60_000L


private const val SCAN_SNAPSHOT_TRADING_MS = 20_000L

/** 非交易时段：价格不再变，放宽到 10 分钟（量额在收盘结算后会补全，所以也不能无限期）。 */
private const val SCAN_SNAPSHOT_IDLE_MS = 10 * 60_000L

/**
 * 带财务条件的档，允许"先在快照上粗筛、再批量补财务"的最大候选数。
 *
 * 财务是 80 只一批的 `0x0010`，[FIN_COARSE_MAX] 只 = 32 批 ≈ 1.5s（实测单批 ~45ms）。
 * 超过它**不再退回沿轴取样**（T-025）：改为"全市场快照 + 本地财务快照"在内存里判
 * （[TdxRepository.localFinanceHits]，零网络请求）。只有本地财务拿不到/过期时才退回沿轴。
 * 3000 这个数字的来历：A 股 5585 只里价格类条件最松的组合（只限 PE）实测约 2400 只。
 */
private const val FIN_COARSE_MAX = 3000

/**
 * 本地财务快照（`quant/finance.tsv`）能拿来判估值类条件的最大年龄：48 小时。
 *
 * 与 [com.ceres.data.screen.QuantFinanceStore.isReusable] 的 48h 同一个数、同一个理由：
 * 报告期不变时财务确实不变，但**跨过长假**再用就是拿节前股本算今天的市值。
 * 超过它就退回沿轴取样 —— 宁可"取样并写明"，也不拿旧财务冒充"全市场精确命中"。
 */
private const val FIN_LOCAL_MAX_AGE_MS = 48L * 60L * 60L * 1000L

/** 家数对拍结果（[TdxRepository.breadthCrossCheck]）。 */
data class BreadthCrossCheck(
    val stat: Breadth?,
    val scan: Breadth?,
    val statMs: Long,
    val scanMs: Long,
    /** 主路径这一次往返实际发了几个请求（期望 1）。 */
    val statRequests: Long,
)

class TdxRepository(
    // 共享 client 是**唯一**显式开并发的实例（4 路）：它是行情/榜单/资金/财务/刷新十几条协程路径的
    // 落脚点，改前这些路径在实例锁上互相排队。其余 TdxClient()（screenPool/codePool/flowPool/扫描 worker）
    // 一律默认 maxConcurrency = 1 —— 与改前逐字一致，也避免"每个池元素 4 条"把连接预算放大 4 倍。
    private val client: TdxClient = TdxClient(maxConcurrency = SHARED_CLIENT_CONCURRENCY),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /**
     * 代码表本地库目录（null = 不落盘）。
     * 传 Android 的 filesDir 就能把 5.2 万条代码表持久化，冷启动从 2s 降到几十毫秒；
     * 不传也不影响正确性，只是每次冷启动都要重新拉 33 页。
     */
    codeCacheDir: java.io.File? = null,
    /**
     * 本地 K 线库（null = 不用本地库，每次直接问服务器）。
     *
     * 为什么要接进来：`bars()` 是最常被调的接口（个股页打开就一次），而"本地已经有 120 根、
     * 最近交易日也没变"时**一次网络都不该发**。判据统一走 `BarsGate`（三个腿共用一套），
     * 这里只负责"照它说的要多少根"。
     */
    private val localDb: LocalDb? = null,
) : AutoCloseable {

    /** 代码表缓存：一次加载后常驻（进程内），因为 decimal/name 每次报价都要用。 */
    private val codeCache = java.util.concurrent.ConcurrentHashMap<Int, List<TdxCode>>()
    private val codeIndex = java.util.concurrent.ConcurrentHashMap<String, TdxCode>()

    /** "代码表还没就绪"一天只记一次日志的日期戳（跨天重置）。 */
    @Volatile
    private var tableLoadingDay: String = ""

    /** 财务快照缓存（key=market.code，value=写入时间 to 快照）；见 [fetchFinance]。 */
    private val financeCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, TdxFinance>>()



    private var screenWorkers = SCAN_WORKERS


    private val WARMUP_WORKERS = 4


    private val CODE_WORKERS = 8

    /**
     * 筛选取样专用的连接池（4 条）。
     *
     * 为什么：`TdxClient` 的 `request()` 是 `synchronized` 的单连接复用（对报价/分时这类小请求是优点，
     * 省掉每次握手）。但取样要翻 10~40 页，每页 2 个请求全部串在一个连接上 → 实测「高换手」15 页 5.2s、
     * 「市值下沉」27 页 9.8s，而 `breadth()` 用 4 条连接扫 70 页只要 869ms。同一条路复用：4 条连接并发翻页。
     */
    private val screenPool = ArrayList<TdxClient>(screenWorkers)

    /** 取第 i 条取样连接（首次使用时建立，之后复用；连接内握手由 [TdxClient] 自己保证）。 */
    private fun screenLink(i: Int): TdxClient = synchronized(screenPool) {
        while (screenPool.size <= i) screenPool.add(TdxClient())
        screenPool[i]
    }


    private val codePool = ArrayList<TdxClient>(CODE_WORKERS)

    private fun codeLink(i: Int): TdxClient = synchronized(codePool) {
        while (codePool.size <= i) codePool.add(TdxClient())
        codePool[i]
    }

    /**
     * 资金确认专用连接池（4 条，2026-12-20 夜补）。
     *
     * 量化打分/富条件要对几十只命中逐只拉全天逐笔（每只 1~6 页）。单连接 `client` 的
     * `request()` 是 synchronized 的，并发调用会排队退化成串行（实测 3 秒只补 6 只）。
     * 这里按调用轮转取一条连接，让并发资金确认真的并行；`flowSnapshot` 以外的调用方
     * （`capital`、`tradesFullDay` 默认）仍走原 `client`，不受影响。
     */
    private val FLOW_POOL_SIZE = 4
    private val flowNext = java.util.concurrent.atomic.AtomicInteger(0)
    private val flowPool = ArrayList<TdxClient>(FLOW_POOL_SIZE)

    private fun flowLink(): TdxClient = synchronized(flowPool) {
        val i = Math.floorMod(flowNext.getAndIncrement(), FLOW_POOL_SIZE)
        while (flowPool.size <= i) flowPool.add(TdxClient())
        flowPool[i]
    }


    @Volatile
    var lastScreenNote: String? = null
        private set

    /** 涨跌家数的短期缓存（时间戳 → 结果）：全市场扫描 869ms，5 秒内重复调用直接给上一次的。 */
    private var cachedBreadth: Pair<Long, Breadth>? = null

    /**
     * 涨跌停家数的最近一次扫描结果 `(扫描时刻, limitUp to limitDown)`。
     *
     * 为什么单独缓存：主路径（`880005` 一次往返）只给涨/跌/平/总与成交额，**不给涨跌停**；
     * 涨跌停要全市场扫描（70 页 / 869ms）才有。所以扫描降级成"每 10 分钟一次"的后台对拍，
     * 结果留在这里给主路径拼装；一次扫描还没跑完时显式给 -1（UI 写「—」），**绝不填 0**。
     */
    private var cachedLimits: Pair<Long, Pair<Int, Int>>? = null

    /** 后台补涨跌停的单飞开关（同一时刻只允许一次扫描）。 */
    private val limitsRefreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    private val bgScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + io,
    )

    /** 已记过"这只票不在 TDX 表里"的 secid 集合，避免自选每 3 秒刷一次就刷一行日志。 */
    private val notInTableLogged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 代码表本地库（见 [TdxCodeStore]）。 */
    private val codeStore: TdxCodeStore? = codeCacheDir?.let { TdxCodeStore(it) }

    /**
     * 全市场快照落盘（见 [ScanSnapshotStore] KDoc）。与代码表、骨架同目录，不额外占位。
     * 只在非交易时段读盘 —— 盘中数据在变，读昨天的收盘快照会当作今天的数显示。
     */
    private val scanStore: ScanSnapshotStore? = codeCacheDir?.let { ScanSnapshotStore(it) }

    /**
     * 量化用全市场快照的**落盘**（`QuantSnapshotStore`，`Quote` 全列：带换手/PE/市值）。
     *
     * 与 [scanStore] 的分工：scanStore 是 11 列行情（给 `fullMarketRows` 复用，不含财务）；
     * 这一份才是量化本地筛选读的数据（缺财务的行在本地判据里 PE/市值条件恒 0 命中）。
     * 过期判定统一走 `SnapshotBank.isFresh`（盘中 5 分钟 / 非交易时段最近一场收盘）。
     */
    private val quantStore: com.ceres.data.screen.QuantSnapshotStore? =
        codeCacheDir?.let { com.ceres.data.screen.QuantSnapshotStore(it) }

    /**
     * 财务那份（R12 Phase 3 拆盘的第二份）：报告期不变就不重拉，见 [QuantFinanceStore.isReusable]。
     * 与 [quantStore] 同目录，各自原子替换。
     */
    private val quantFinStore: com.ceres.data.screen.QuantFinanceStore? =
        codeCacheDir?.let { com.ceres.data.screen.QuantFinanceStore(it) }

    /** 本地库的"新鲜度"上限：代码表一天最多变几次（新股/更名），12h 足够，过期就后台重拉。 */
    private val codeStoreTtlMs = 12 * 60 * 60 * 1000L

    /** 报价单批上限，服务端限制 80，超过会返回错误或截断。 */
    private val quoteBatch = 80


    private val SCREEN_MAX_PAGES = 70

    /**
     * 算"扫全了全市场"的行数门槛。
     *
     * A 股 category=6 实测 5584 只（含 ST/退市整理），按 80/页 = 70 页。
     * 门槛取 5000：留 10% 余量给"服务端偶尔少给一两页"，但只要明显少给就算没扫全。
     * 为什么不用页数判：少给一整页和少给 3 行，页数上都是"翻到短页就停"，看不出差别。
     */
    private val ALL_A_MIN_ROWS = 5000


    private val COLD_WAIT_MS = 20_000L

    companion object {
        /**
         * 前台/按需扫描的并行度（8 = 主线口径，且冷扫 8 路 16.2s 才在 [COLD_WAIT_MS] 20s 预算内）。
         * 别为了省 CPU 直接调到 4：那是让冷扫超预算、页面报"筛选暂不可达"的直接原因。
         */
        const val SCAN_WORKERS = 8

        /** 共享 client 的协议层并发度（这个仓库里唯一开并发的实例）。 */
        const val SHARED_CLIENT_CONCURRENCY = 4

        /**
         * "当前这轮全市场扫描是不是后台预热在驱动"。
         *
         * 由 `QuantWarmup` 在自己的 job 里置 true/置 false（try/finally），
         * `fullMarketRows()` 据此选并发（预热 4 / 前台 8）。放在 companion 是因为
         * `QuantWarmup` 在另一个包里、也没有仓库实例的句柄。
         */
        @Volatile
        var backgroundScanHint: Boolean = false
    }


    private val KLINES_PAGE_MAX = 800

    /** 只补因子时取多少根（60 根日线 ≈ 3 个月，足够覆盖最近一次除权）。 */
    private val FACTOR_WINDOW_BARS = 60

    /** 逐笔单页硬上限：实测要 3000 也只回 1800 笔，服务端静默截断。 */
    private val TRADE_PAGE_MAX = 1800

    /**
     * K 线增量写回的"热包"分片参数。
     *
     * 为什么不用建库器那套「顺序装满 100 只/包」（`LocalDbBuilder.nextPackNo`）：
     * `writePack` 是**整包重写**，一百只 × 1250 根 × 26B ≈ 3.2MB，每打开一只票就重写 3MB
     * 在手机上就是几十毫秒的写放大，而且会把建库器正在填的包搅乱。
     * 这里按股票代码哈希固定分到 64 个"热包"（packNo 1000..1063）：
     * - 每包只装同余的少数几只票，重写量 = 那几只票的字节（几十 KB）；
     * - packNo 固定 ⇒ 不会无限增长，也不用维护"下一包在哪"；
     * - 与建库器的包（0..N，实测全 A 最多 57 包）不重叠。
     */
    private val HOT_PACK_BASE = 1000
    private val HOT_PACK_SHARDS = 64

    /** 单个热包里最多留几只票：超了就只返回不发写回（宁可少存，也不要让一次开页重写几百 KB）。 */
    private val HOT_PACK_MAX_CODES = 48


    private val HOT_STORE_BARS = 1250

    /**
     * 资金流相关两条腿的翻页上限（见 [dayTrades]）。
     * 资金流卡片 3 页 = 5400 笔，够覆盖 A 股最活跃的票（600519 一天 4459 笔）；
     * 短线档 6 页，因为 flow5m 要拿到尾盘连续几笔，页数不够时锚点会落在更早的时间上。
     */
    private val TRADE_PAGES_CAPITAL = 3
    private val TRADE_PAGES_FLOW = 6

    /**
     * K 线最多翻几页（8 页 = 6400 根）。1 分钟线一天 240 根 → 26 个交易日；
     * 5 分钟线一天 48 根 → 133 个交易日。再多就该走 localdb 建库，不该让一次请求打 8 页。
     */
    private val KLINES_MAX_PAGES = 8

    /** 什么界都没有时的兜底页数（3 页 = 240 只，按成交额降序）。 */
    private val SCREEN_FALLBACK_PAGES = 3

    /**
     * 命中返回上限（只防内存与 IPC 体积，不是"取前 N"）。
     *
     * 与 HTTP 腿的 `SCREEN_RETURN_MAX=300` 不同：那 300 是"只能扫到 300 行"的副作用，
     * 这边候选是实打实扫出来的，命中多少就返回多少，排序与 take 由 UI 的 `sortByKey` 负责。
     */
    private val SCREEN_HITS_MAX = 4000

    /**
     * 财务快照缓存有效期：财报季度级更新，5 分钟足够。
     *
     * 口径必须说死：**估值/财务缓存 5 分钟，价格与量永不缓存** —— 缓存只作用于 `0x0010`
     * （股本/每股收益/净资产），`quotes()` 的价格、成交量、成交额每次都真的去问服务器。
     * 别看到这里有个 CACHE 就以为整条行情被缓存了。
     */
    private val FINANCE_CACHE_MS = 5 * 60 * 1000L

    // ---------------------------------------------------------------- 对外能力

    /** 指数（上证/深成/创业板/科创50）。指数也走报价通道，decimal=2。 */
    suspend fun indices(): Result<List<Quote>> =
        quotes(listOf("1.000001", "0.399001", "0.399006", "1.000688"))

    /** 批量快照：1..N 只，内部按 80 分批。 */
    suspend fun quotes(secids: List<String>): Result<List<Quote>> = ioCall("quotes") {
        val t0 = System.nanoTime()
        val orders = secids.mapNotNull { TdxOrder.parse(it) }
        // 港美/期货（116./105./113. 等）根本不在 TDX 的市场号里，`TdxOrder.parse` 会返回 null。
        //
        // **批量入口的策略是"过滤 + 计数"，不是整批拒绝**（2026-11-24 lead 提醒后改）：

        // 会把 `116.00700` 和 24 只 A 股一起传进来 —— 整批抛 Err 会让那 24 只也拿不到，
        // 真机表现是"自选整屏没数据"，比原来的静默更糟。所以：
        //   ① 不支持的丢掉并计数；② 剩下的照常取数、照常返回 Ok(rows)；

        //   ④ 丢过票时落一条 warn，让诊断日志能看见"这轮少了几只、少了谁"。
        // 单标的入口（trends/book/trades/bars/detail）保持 Err —— 那里只有一只票，报错才是对的。
        val dropped = secids.size - orders.size
        if (orders.isEmpty()) {
            // 空入参照旧返回空（上层会用"空列表"表示没有自选，不该报错）
            if (secids.isEmpty()) return@ioCall emptyList()
            throw TdxUnavailableException(
                "tdx 不支持该市场：${secids.first()}（只支持 0=深/1=沪/2=北交所）",
                TdxUnavailableReason.MARKET_UNSUPPORTED,
            )
        }
        if (dropped > 0) {
            val unsupported = secids.filter { TdxOrder.parse(it) == null }
            RuntimeLog.warn("tdx", "跳过 $dropped 只不支持该市场的标的：${unsupported.take(3).joinToString()}")
        }
        // 顺序很重要：代码表给出 decimal，报价解析必须先用它，否则转债(dec=4)/ETF(dec=3)价格会差 10~100 倍
        namesFor(orders)
        // 批量入口用 knownOnly：一只票不在代码表里只剔它，不连坐整批（2026-12-03 自选页事故）
        val usable = knownOnly(orders, "quotes")
        val snapshots = fetchQuotes(usable, levels = 5)
        val financeMap = fetchFinance(usable).associateBy { "${it.market}.${it.code}" }
        val out = snapshots.map { q -> toQuote(q, financeMap["${q.market}.${q.code}"]) }
        // 批量快照在**这一层**再记一条聚合：80 只票只 1 条（报价 1 条 + 财务 1 条网络请求），
        // 否则自选页每 3 秒刷一次就会在日志里刷出几十条，反而看不出问题。
        // 每只票的明细在 TdxClient 那条 event 里（含 resp 字节数），这里只回答"这一批花了多久"。
        if (RuntimeLog.enabled) {
            RuntimeLog.event(
                kind = RuntimeLog.Kind.TDX,
                api = "quotes-batch",
                detail = "n=${out.size} chunks=${(usable.size + quoteBatch - 1) / quoteBatch} levels=5 skips=${orders.size - usable.size}",
                ms = (System.nanoTime() - t0) / 1_000_000,
                bytes = 0,
                ok = out.isNotEmpty(),
            )
        }
        out
    }

    /** 当日分时；days>1 时用 0x0FB4 把前几个交易日也拼在前面（UI 语义：days=5 就是近 5 日）。 */
    suspend fun trends(secid: String, days: Int = 1): Result<List<TrendPoint>> = ioCall("trends") {
        val order = requireOrder(secid)
        namesFor(listOf(order))
        requireKnown(listOf(order))
        val decimal = decimalFor(order)
        val today = client.request(
            TdxCommand.TODAY_INTRADAY,
            TdxBodies.todayIntraday(order.market, order.code),
        ) { TdxParsers.parseTodayIntraday(it, decimal) }
        // 诊断（**只 warn 不抛**，lead 2026-11-26 拍板）：`0x0537` 没有 market/code 回显，
        // 盘前/集合竞价前服务端可能给 count>0 但价格全 0 的合法形态，抛错会误杀；
        // 但"整段全 0"也可能是解析错位，所以留一条带 secid 与点数的日志，排查时看得见、不阻断。
        if (today.isNotEmpty() && today.all { it.price <= 0.0 }) {
            RuntimeLog.warn("TDX", "分时价格全 0：$secid 点数=${today.size}（盘前合法，或解析错位，见 docs/modules/tdx.md §8.1 #7）")
        }
        // 「这一场属于哪个交易日」：0x0537 的响应里**没有日期**（首字节是条数，第二字段是昨收），
        // 但这件事是可证的、不是猜的：
        //  · 交易日且已过开盘（盘中 / 午休 / 收盘后）→ 今天；
        //  · 交易日但未开盘（这时 0x0537 给的是**上一场**）→ 上一个交易日；
        //  · 非交易日（周末 / 节假日）→ 上一个交易日。
        // 以前这里从不填 `TrendPoint.day`，于是 A 股分时恒显示「上一场（日期不可知）」，
        // 而同一个页面的港股却能写「上一场（2026-12-18）」（港腿自带 day）——"不可知"是假的（r7s-01 / r7c-03）。
        val sessionDay: String = runCatching {
            val t = MarketClock.todayKey()
            val beforeOpen = MarketClock.sessionState().session == MarketClock.Session.PRE_OPEN
            if (!MarketClock.isTradeDay(t) || beforeOpen) previousTradingDateFrom(t, 1) else t
        }.getOrElse { "" }
        val out = ArrayList<TrendPoint>(480)
        // 多日分时的每个点必须带「日期」——TDX 的分时只有 "09:31"，两天拼在一起后

        // 实际上轴退回了单日的 09:30/10:30…；数据侧本来就按天逐段取，日期我们知道）。
        // 日期口径统一走 MarketClock（固定 Asia/Shanghai + 深交所月历）。
        // 休市日时 0x0537 给的是**上一个交易日**，所以 todayKey 要换成那一天：
        // 它既用于给今段贴日期标签，也用于下面"别和历史段重复拼同一天"。
        // 记下"请求了但没拿到"的日期，收尾时要么告警要么直接 Err（见函数末尾）
        val failedDays = ArrayList<String>(maxOf(days, 1))
        val todayKey: String? = if (days > 1) runCatching {
            // 与上面 `sessionDay` 同一口径：**盘前（PRE_OPEN）也算"今天还没有当日分时"**。
            // 只在 `isTradeDay` 上分支时，09:15–09:25 这段 todayKey 仍是今天，
            // 而 0x0537 给的其实是**上一交易日**的分时 → 今段既贴着今天的日期标签，
            // 又和"补的第一天（上一交易日）"没被去重挡住，同一交易日在图上走两趟且错标为今天（R4 D-01）。
            val t = MarketClock.todayKey()
            val beforeOpen = MarketClock.sessionState().session == MarketClock.Session.PRE_OPEN
            if (!MarketClock.isTradeDay(t) || beforeOpen) previousTradingDateFrom(t, 1) else t
        }.getOrNull() else null
        if (days > 1) {
            // 补几天历史，**只看今段有没有数据**（不再看"今天是不是交易日"）：
            //  · 今段有 240 点（交易日盘中/收盘后，或休市日的上一交易日）→ 补 days-1 天，
            //    总天数正好 days，且不会和今段重复；
            //  · 今段为空（09:15 前 / 服务端还没出当日分时）→ 补 days 天，否则总数会少一天。
            // 原实现用 `todayIsTradeDay` 决定补几天，休市日补 days 天，于是
            // "0x0537 给的上一交易日" 与 "0x0FB4 补的第一天" 是**同一天**，
            // 只有去重能挡住；而去重那行写的是 `key == todayKey.takeLast(5)`
            // （"2026-11-20" vs "11-20"），永远不相等 → 周末拉五日会得到 1440 点、
            // 同一交易日连画两遍（图上表现为一天走两趟、日期刻度少一个）。
            val histCount = if (today.isEmpty()) days else days - 1
            val added = HashSet<String>(histCount * 2)
            // 比较前一律过 dayKey()：今段与历史段的日期写法不一定相同（"2026-11-20" vs "11-20"），
            // 直接比字符串会得到"永远不等"，于是休市日把同一交易日拼两遍。
            val todayDay = todayKey?.let { dayKey(it, it.take(4).toIntOrNull() ?: 0) }.orEmpty()
            // 历史分时要按日期逐个取，取不到就跳过（停牌/无数据），不能让整天分时整体失败
            for (d in histCount downTo 1) {
                val date = previousTradingDate(d)
                val key = ymdDash(date)
                // B-05（2026-12-23）：`key` 是 `ymdDash(date)` = **"MM-dd"**（没有年），以前
                // `key.take(4).toIntOrNull()` 得到 "12-1".toIntOrNull() = null → fallbackYear=0 →
                // day="0000-12-17"：既让下面的 `day == todayDay` 去重永不命中（休市日同一交易日
                // 拼两遍），又把 `TrendPoint.day` 写成假日期。年份来自 `date`（yyyyMMdd）。
                val day = historyDayKey(key, date)
                // 今段代表的那一天已经算进来了，跳过（两边都归一成 yyyy-MM-dd 后再比）
                if (todayDay.isNotEmpty() && day.isNotEmpty() && day == todayDay) continue
                // 兜底：同一日期只拼一次（历史接口跨月/跨假期的边界偶尔会重复给同一天）
                if (day.isEmpty()) continue
                if (!added.add(day)) continue
                // 单日失败不让整体失败（停牌/无数据/网络抖动都可能），但**必须留痕**：
                // 2026-11-26 自查发现这里原来是 runCatching{}.getOrElse{ emptyList() } —— 超时
                // 与"这天真的没数据"返回的东西一模一样（都是空列表），上层只看到"5 日图只有 3 段"，
                // 却没有任何地方能回答"是没数据还是没拿到"。这就是"静默降级"的典型形状。
                val points = runCatching {
                    client.request(
                        TdxCommand.HISTORICAL_INTRADAY,
                        TdxBodies.historicalIntraday(date, order.market, order.code),
                    ) { TdxParsers.parseHistoricalIntraday(it, decimal) }
                }.getOrElse { e ->
                    if (e !is TdxProtocolException && e !is IOException) throw e
                    failedDays += "$key(${e.message?.take(40) ?: e::class.simpleName})"
                    emptyList()
                }
                // 每段（每个交易日）的**首点**带 `day`（契约见 TrendPoint.day）：标签里只有 "11-20"，
                // 界面要的是能证明的完整日期，所以这里顺手补上（r7s-01）。
                var firstOfDay = true
                points.forEach {
                    out.add(
                        TrendPoint(
                            "$key ${it.time}", it.price, it.avg, it.volume.toDouble(),
                            day = if (firstOfDay) day else "",
                        )
                    )
                    firstOfDay = false
                }
            }
        }
        // 今段（休市日时它就是上一个交易日）：标签用**和上面完全同一种写法** "yyyy-MM-dd HH:mm"。
        // 曾经这里用 "MM-dd HH:mm"（11 个字符），历史段是 16 个字符，同一张图里两种格式，
        // UI 的 parseStamp() 对 11 字符那种直接返回 null（它只认 "yyyy-MM-dd" / 8 位数字 / "MM-dd"），
        // 换天判断和日期标签都靠 fallback 猜。
        // 今段标签必须与历史段**同一种写法**（`MM-dd HH:mm`）：
        // 历史段用 `ymdDash()` 出来的是 "11-24"，而 todayKey 是 "2026-11-30"，

        // 更要紧的是 `HybridRepository.chronological()` 按字典序判新旧——混格式时
        // "11-24" < "2026-11-30" 只是碰巧成立，一旦跨月/跨年就会翻成镜像图。
        val todayLabel = todayKey?.let { key ->
            val k = dayKey(key, key.take(4).toIntOrNull() ?: 0)
            if (k.length >= 10) k.substring(5, 10) else key
        }
        // 今段：休市日时它**就是最近的那个交易日**（最该看的一段）必须保留；
        // 与历史段的重复已经在上面的 key 比较里跳过了。
        var firstOfToday = true
        today.forEach {
            out.add(
                TrendPoint(
                    if (todayLabel == null) it.time else "$todayLabel ${it.time}",
                    it.price,
                    it.avg,
                    it.volume.toDouble(),
                    // 首点带完整交易日（见上面 sessionDay 的推导）；其余点留空，符合契约"只首点填"
                    day = if (firstOfToday) sessionDay else "",
                )
            )
            firstOfToday = false
        }
        // 收尾：一个点都没有时**不能回 Ok(空列表)** —— UI 把它读成"这只票今天没成交/没数据"，
        // 而真实原因可能是网络。宁可 Err 让 Hybrid 回落 HTTP 腿。
        if (out.isEmpty()) {
            throw TdxUnavailableException(
                "tdx 分时无数据：$secid（今段空" +
                    (if (failedDays.isEmpty()) "" else "，历史段失败 ${failedDays.size} 天：${failedDays.take(3).joinToString()}") +
                    "）",
                TdxUnavailableReason.NO_SESSION_DATA,
            )
        }

        if (failedDays.isNotEmpty()) {
            RuntimeLog.warn(
                "TDX",
                "分时部分失败：$secid days=$days 拿到 ${out.size} 点，失败 ${failedDays.size} 天（${failedDays.take(5).joinToString()}）",
            )
        }
        out
    }

    /** K 线。klt 沿用东财口径：1/5/15/30/60 分钟、101 日、102 周、103 月。 */
    suspend fun bars(
        secid: String,
        klt: Int = 101,
        limit: Int = 120,
        adjust: Int = TdxPeriod.ADJUST_NONE,
    ): Result<List<Bar>> =
        ioCall("bars") {
            val order = requireOrder(secid)
            // K 线/分时回包**不带** code 回显（只有 u16 count + 定长记录），没法像快照那样逐条核对；
            // 所以这里靠"白名单 + 单连接串行"保证不串：不在代码表里的票一个请求都不发，
            // 同一连接上 request() 是 synchronized + 严格一请求一响应，不存在复用错位。
            // 代码表**按需**加载：本地命中时一次网络都不发（见下面 3) 提前返回），
            // 只有真要跟服务器说话时才需要它（网关白名单 + 解析回包要 decimal）。
            // 之前这里无条件 `namesFor`，本地命中也要发 1 次 0x044E，把"零网络"判据打掉。
            val (period, param) = TdxPeriod.fromKlt(klt)
            val indexMode = TdxKind.classify(order.market, order.code) == TdxKind.INDEX
            val sharesPerHand = if (TdxKind.classify(order.market, order.code) == TdxKind.BOND) 10 else 100

            // 1) 本地库有没有这只票的这一套（周期 × 口径）
            //
            // ## 存 raw、读时折算（lead 2026-11-26 拍板：复权与行情分离）
            // 一次除权，**整份历史的前复权价全变**；若盘上存的是复权价，`BarsFreshness` 只能判
            // FULL_RELOAD（5 年 × 全市场 183MB 重拉）。改成盘上存**原始价** + 独立因子表后，
            // 除权只改几十字节因子行，K 线一根都不用动 —— 这就是本段三个变量的由来。
            //
            // · `market` 有因子表且请求的是前复权 → 我们向服务器要 **adjust=0**，自己折算；
            // · 请求不复权 → 本来就要 raw，直接存 raw；
            // · 请求后复权 / 没有因子表 → 退回老路径（要什么存什么，别拿错口径硬编）。
            val factorTable = localDb?.readFactors(order.market)
            val factors = factorTable?.of(order.code)?.let { AdjFactors.Series(it.events) }
            // 因子"是否落后"用**逐票**水位：`lastCheckedDay` = 该票事件日最大值（含"已检查过"的哑事件，
            // 它的 day 记的是"检查到哪一根"）。**不用市场级 `syncedThrough`** —— 那是任一票推进就更新，
            // 一只从没检查过的票会显得很新（2026-11-27 perf 审计结论）。
            val factorSynced = factorTable?.lastCheckedDay(order.code) ?: -1
            val storeRaw = adjust == TdxPeriod.ADJUST_NONE || factors != null
            val fetchAdjust = if (storeRaw) TdxPeriod.ADJUST_NONE else adjust
            val rawDs = rawDatasetIdOf(order.market, period)
            val legacyDs = datasetIdOf(order.market, period, adjust)
            val localRead = if (storeRaw) readLocal(rawDs, order.code, secid) else readLocal(legacyDs, order.code, secid)

            val localRaw = localRead?.takeIf { it.raw }?.bars
            val localLegacy = localRead?.takeIf { !it.raw }?.bars
                ?: if (storeRaw && localDb != null) readLocal(legacyDs, order.code, secid)?.bars else null
            // 2026-12-29 修复：兼容路径（tdx-evidence §10.1「老 -qfq pack 仍可读」）——
            //  · adjust != NONE 且盘上只有老 `-qfq` pack 时，它本来就是请求口径的复权价，允许作为
            //    **只读候选**参与 BarsGate 判定与早退原样返回（fromRaw=false，不折第二次）；
            //  · adjust == NONE（不复权）时绝不能拿老 pack（复权价）冒充原始价；
            //  · 它绝不进入下面与 fresh raw 的 merge/写回（`local` 仍只取 localRaw）：混两种口径
            //    会把 raw 包写脏。需要出网时落整份拉，顺带把老 pack 迁移成 `-raw`。
            val legacyForRead = if (storeRaw && adjust != TdxPeriod.ADJUST_NONE) localLegacy else null
            /**
             * 盘上拿到的价格 → 请求口径（前复权时按因子表折算；其它口径原样）。
             *
             * **`fromRaw` 必须如实传**：老盘那批 `-qfq` pack 里存的是**已经折过的价**，
             * 再折一次就是"同一份数据被折两遍"（实测 600519 全序列差 28.02 元 = 一次分红额，
             * `tools/smoke/.../DblAdjustCheck.kt` 可复现）。所以这里不是防御性参数，
             * 而是这条兼容路径的**正确性前提**：只有来源是原始价才允许乘加。
             */
            fun toWanted(bars: List<Bar>, fromRaw: Boolean = true): List<Bar> {
                if (!storeRaw || !fromRaw || adjust == TdxPeriod.ADJUST_NONE) return bars
                val series = factors ?: return bars
                // 一块牌子：没有因子就当"没事件"，折算等于原样（不会造出错的价，只是不复权）
                if (series.events.isEmpty()) return bars
                return bars.map { b ->
                    val d = LocalDbFormat.dayOf(b.date)
                    if (d < 0) b else {
                        val k = series.composeAfter(d)
                        b.copy(open = b.open * k[0] + k[1], close = b.close * k[0] + k[1],
                            high = b.high * k[0] + k[1], low = b.low * k[0] + k[1])
                    }
                }
            }
            // 禁止把复权历史与这次取回的原始价拼到一个 raw 包。
            val local = (if (storeRaw) localRaw else localLegacy).orEmpty()
            val localCandidate = if (local.isNotEmpty()) local else legacyForRead.orEmpty()
            val datasetId = if (storeRaw) rawDs else legacyDs

            // 2) 判据统一走 BarsGate（与东财腿、localdb 建库同一套）。
            //    period 用 TDX 的周期码（4 日 / 5 周 / 6 月 …），BarsGate 内部就是喂给 BarsFreshness 的。
            //    overlapMismatchPct 这里传 null：**这一次请求还没拿到服务器数据，没法比价**；
            //    比价在拿到数据后由 BarsFreshness.merge() 做，发现 rebase 就直接整份覆盖本地。
            val decision = if (localDb != null) {
                BarsGate.judgeFromLastBar(
                    period = period,
                    lastBarDate = localCandidate.lastOrNull()?.date,
                    adjust = fetchAdjust,
                    clock = MarketClock.now(),
                    localAdjust = fetchAdjust,
                    // 让体检日志能打出 FETCH_FACTORS（原来看不到这一条，属可见性缺口）。
                    // 传的是**同步水位**（syncedThrough），不是最后一个事件日 —— 后者永远早于今天。
                    // 只有"要复权口径"时因子才是必要条件；不复权请求传 rawStore=false，
                    // 否则 judge 会判 FETCH_FACTORS（factorLastDay 为空 = 落后），把零网络判据打掉。
                    rawStore = adjust != TdxPeriod.ADJUST_NONE && localRaw != null,
                    factorLastDay = if (factorSynced >= 0) BarsGate.dateOf(factorSynced) else null,
                )
            } else {
                null // 没有本地库就没什么可判的，退化成"直接问服务器"
            }
            // 原始价口径下"K 线已最新、因子落后"的仓库层判据：
            // `BarsGate.judgeFromLastBar` 现在也能算这条（上面已传 rawStore/factorLastDay，日志可见），
            // 但它要求"K 线已到定稿日"才判；K 线本身就落后（APPEND）时同样需要补因子，
            // 所以这里再用**同步水位 vs 本地最后一根**校验一遍 —— 两条判据取并集，宁可多补一次因子。
            val settledDay = BarsFreshness.expectedSettledDay(MarketClock.now()).day
            val localLastDay = localCandidate.lastOrNull()?.let { BarsGate.dayOf(it.date) } ?: settledDay
            // 只要请求的是**不复权**就不需要因子：此时"因子落后"不该触发任何补因子请求，
            // 否则每次读不复权 K 线都会白打两条（实测第二次调用 +3 请求）。
            // 「本地复权基准日 ≠ 今天」→ 必须重算：只要这张票的因子水位早于本地末根，
            // 本地那批价格的复权基准就过期（**老 pack 存的是 qfq，同样会过期**）。
            //   · 原始价口径（localRaw != null）→ 只补因子、K 线 0 请求（下面 3.5 分支）；
            //   · 老 pack（复权价）→ 没法在本地改基准，落到整份重拉。
            // 要求 factorSynced >= 0：因子表里没有这只票时不判"落后"（否则每只没除过权的票都要白跑）。
            val factorStale = adjust != TdxPeriod.ADJUST_NONE && localCandidate.isNotEmpty() &&
                factorSynced >= 0 && factorSynced < localLastDay
            if (RuntimeLog.enabled) {
                RuntimeLog.event(
                    kind = RuntimeLog.Kind.TDX,
                    api = "bars-gate",
                    detail = "$secid period=$period local=${localCandidate.size}根/${localCandidate.lastOrNull()?.date ?: "-"} " +
                        (decision?.let { BarsGate.line(it) } ?: "无本地库") +
                        (lastBarsProblem?.let { " 读不出原因=$it" } ?: ""),
                    ms = 0,
                    ok = true,
                )
            }

            // 3) 本地已经是最新且够用 → 直接返回，零网络（连代码表都不拉）
            if (decision != null && decision.action == BarsFreshness.Action.UP_TO_DATE &&
                !factorStale && localCandidate.size >= limit
            ) {
                // `fromRaw = localRaw != null`：老 pack 是复权价语义，原样返回（不折第二次）
                return@ioCall toWanted(localCandidate, fromRaw = localRaw != null).takeLast(limit)
            }

            // 从这里开始要跟服务器说话：白名单 + 代码表（decimal 靠它）现在才需要。
            namesFor(listOf(order))
            requireKnown(listOf(order))

            // 3.5) 除权后**只补因子**：K 线一根都不拉（lead 判据：FULL_RELOAD 计数必须 0）。
            //      A 档（巡检已把因子补到最新）时连这里都不会进来；走到这里就是 B 档 ——
            //      只发两条**小**请求（各 5 根 raw/qfq）反解新事件，然后把本地原始价折算出去。
            if (decision != null &&
                (decision.action == BarsFreshness.Action.FETCH_FACTORS ||
                    (factorStale && decision.action == BarsFreshness.Action.UP_TO_DATE))
            ) {
                val refreshed = refreshFactors(order, factors)
                if (refreshed != null && localRaw != null && localRaw.isNotEmpty()) {
                    val converted = toWantedWith(localRaw, refreshed, adjust)
                    if (RuntimeLog.enabled) {
                        RuntimeLog.event(
                            kind = RuntimeLog.Kind.TDX, api = "bars-factors-only",
                            detail = "$secid 只补因子（事件 ${refreshed.events.size} 个），K 线 0 请求",
                            ms = 0, ok = true,
                        )
                    }
                    return@ioCall converted.takeLast(limit)
                }
                // 因子补不上（拟合失败/请求失败）→ 落到下面整份拉，宁可多一次网络也不出错价
            }

            // 4) 要多少根：APPEND 时至少补到缺口（fetchBars），其余情况按显示需要（limit）
            val want = when (decision?.action) {
                BarsFreshness.Action.APPEND -> maxOf(limit, decision.fetchBars)
                else -> limit
            }
            val count = want.coerceIn(1, 6400)
            // 单页上限 800（实测 count=3000 也只回 800 根）。要更多就按 start 翻页：
            // 实测 start 是从**最新往回数**的绝对偏移，页与页不重叠（start=0 给最近 300 根，
            // start=300 给紧接着更早的 300 根，两段重叠 0 根）。每页内部都是「旧→新」，
            // 所以整体顺序 = 把"后面的页"倒过来拼（翻到第 2 页时它整体比第 1 页更早）。
            val pages = ArrayList<List<TdxBar>>()
            var offset = 0
            while (pages.size < KLINES_MAX_PAGES) {
                val fetched = pages.sumOf { it.size }
                if (fetched >= count) break
                val ask = minOf(KLINES_PAGE_MAX, count - fetched)
                val page = client.request(
                    TdxCommand.KLINES,
                    // 用 fetchAdjust：raw 存储模式下永远是 0（原始价），折算在本地做
                    TdxBodies.klines(order.market, order.code, period, param, offset, ask, fetchAdjust),
                ) {
                    TdxParsers.parseKlines(it, period, indexMode, sharesPerHand)
                }
                if (page.isEmpty()) break
                pages += page
                offset += page.size
                // 这一页没给满，说明服务端已经没有更早的数据了，再翻也是空
                if (page.size < ask) break
            }
            if (pages.size > 1 && RuntimeLog.enabled) {
                RuntimeLog.event(
                    kind = RuntimeLog.Kind.TDX,
                    api = "klines-pages",
                    detail = "$secid period=$period 要 $count 根，翻了 ${pages.size} 页",
                    ms = 0,
                    ok = true,
                )
            }
            val fresh = pages.asReversed().flatten()
            // 服务端原始顺序就是「旧→新」（实测 10 根：2026-11-09 … 2026-11-20），
            // 与东财 klines 数组口径一致，**不要再 reversed()**：那样会变降序，
            // 界面 K 线从左到右画反、末根变成本月最早的一天（实测末根成了 2026-10-12）。
            val freshBars = fresh
                .filter { it.date.isNotBlank() }
                // 单位声明（B11）：这里的分歧最多，`TdxParsers.klineVolumeLots` 已把三种口径统一成**手**：
                // 分钟/日线 wire 是股（÷100）、周/月/季/年线 wire 本来就是手、转债 1 手=10 张。
                // 所以对外一律 HANDS；若哪天接港美，那个源给的是股，必须标 SHARES 且不 ÷100。
                .map {
                    Bar(
                        it.date, it.open, it.close, it.high, it.low,
                        it.volume.toDouble(), it.amount,
                        volumeUnit = VolumeUnit.HANDS,
                    )
                }

            // 4.5) 服务端回 0 根 + 本地也没有 → 这不是"这只票没成交"，是"这只票没有 K 线数据"。
            //      实测（P1-3 探针）：`0x052D` 对"代码表里没有的标的"回 **`00 00`（count=0）**，
            //      不像 `0x053E` 那样回别人的一行 —— 所以不存在串号，但**必须回 Err**，

            if (freshBars.isEmpty() && local.isEmpty()) {
                val localWhy = lastBarsProblem?.let { "；本地库也读不出：$it" } ?: ""
                throw TdxUnavailableException(
                    "tdx 无该标的K线：$secid（服务端回 0 根$localWhy）",
                    TdxUnavailableReason.NOT_IN_TABLE,
                )
            }
            // 5) 和本地拼起来（顺带做复权口径自检：重叠区价差 > 0.5% 判 rebase → 整份用服务器数据）
            if (local.isEmpty() || decision?.action == BarsFreshness.Action.FULL_RELOAD) {
                // 写回放在 return 之前：第一次打开某只票时本地是空的，这一份就是"唯一一份"，
                // 不落盘的话下次打开还得再发一次请求（磁盘利用率低的最后一环就在这里）。
                writeBackBars(order, period, fetchAdjust, freshBars)
                return@ioCall toWanted(freshBars).takeLast(limit)
            }
            // 传周期：周/月/季/年线合并必须按日历桶做键，否则同一根线隔天就多一份（见 merge 的 KDoc）
            val merged = BarsFreshness.merge(local, freshBars, period)
            if (merged.rebase) {
                // 复权基准变了（或本地那份已经不可信）：本地历史的**价格口径整体不对**，
                // 只能整份用服务器这份。这里必须显式返回 freshBars —— 实测踩过：
                // 本地被塞了 30 天前的旧数据（模拟脏库）时，重叠区价差触发 rebase，

                if (RuntimeLog.enabled) {
                    RuntimeLog.warn(
                        "TDX",
                        "bars 复权口径变化 $secid：重叠 ${merged.overlap} 天 最大偏移 " +
                            "%.4f → 丢弃本地，用服务器整份".format(merged.maxShift),
                    )
                }
                // 复权基准变了 ⇒ 本地那份价格口径整体作废，落盘也要整份覆盖（否则下次又用脏数据打底）
                writeBackBars(order, period, fetchAdjust, freshBars)
                return@ioCall toWanted(freshBars).takeLast(limit)
            }
            writeBackBars(order, period, fetchAdjust, merged.bars)
            // merged 的第一段来自 fresh（raw），重叠区若是 legacy 会被 rebase 判据整份覆盖，
            // 所以这里按"合并结果的基座"取来源标记
            toWanted(merged.bars, fromRaw = true).takeLast(limit)
        }


    private suspend fun writeBackBars(
        order: TdxOrder,
        period: Int,
        adjust: Int,
        bars: List<Bar>,
    ): Boolean {
        val db = localDb ?: return false
        if (bars.isEmpty()) return false
        // raw 模式：写进 `-raw` 数据集并打 FLAG_ADJ_RAW（读侧据此决定折不折）；否则走老路径
        val storeRaw = adjust == TdxPeriod.ADJUST_NONE
        val datasetId = if (storeRaw) rawDatasetIdOf(order.market, period) else datasetIdOf(order.market, period, adjust)
        val writeAdjust = if (storeRaw) LocalDbFormat.ADJUST_NONE else adjust
        val shard = hotPackNo(order.code)
        // 浏览写回是附带收益：让给正在建库/导入/清空的长事务，绝不让前台等几分钟。
        if (!db.access.writer.tryLock()) return false
        return try {
            val current = db.entryOf(datasetId, order.code)
            if (current != null && current.packNo != shard) return false // 不搬移/截短建库器的长历史
            val safe = if (storeRaw && period == TdxPeriod.DAY) {
                val target = settledDate()
                bars.filter { it.validRawDay(target) }
            } else bars
            if (safe.isEmpty()) return false
            if (current != null && storeRaw && (current.barCount > safe.size ||
                    current.lastDay > LocalDbFormat.dayOf(safe.last().date))) return false
            val existing = db.itemsInPack(datasetId, shard)
            if (existing.size >= HOT_PACK_MAX_CODES && existing.none { it.code == order.code }) {
                if (RuntimeLog.enabled) {
                    RuntimeLog.warn("TDX", "localdb 热包已满，跳过写回 $datasetId#$shard：${order.code}")
                }
                return false
            }
            // 整包重写：包内别的票必须原样带上，自己这只用新的整份替换
            val items = ArrayList<LocalDb.BarItem>(existing.size + 1)
            for (it in existing) if (it.code != order.code) items += it
            items += LocalDb.BarItem(order.code, decimalOf("${order.market}.${order.code}"), safe.takeLast(HOT_STORE_BARS))
            db.writePack(datasetId, kindOfPeriod(order), order.market, shard, writeAdjust, items, raw = storeRaw)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 代表性异常：磁盘满（IOException）、被其它进程锁住、数据集目录只读。
            // 写回失败不影响本次返回，但必须留痕 —— 否则"为什么每次都要联网"永远查不出来。
            if (RuntimeLog.enabled) {
                RuntimeLog.warn("TDX", "localdb 写回失败 $datasetId ${order.code}：${e.javaClass.simpleName} ${e.message}")
            }
            false
        } finally { db.access.writer.unlock() }
    }

    /**
     * `LocalDb.writePack` 要的 kind 常量。
     *
     * 建库器现在一律写 `KIND_BARS`（它只建股票库），而 `bars()` 会顺带写指数/ETF/转债，
     * 所以这里按 [TdxKind] 分：指数与股票如果混成同一个 kind，将来做"只读指数库"就没法区分了。
     * kind 只是**标注**用途，读侧 `readBars` 不以它为判据（数据集 id 才是）。
     */
    private fun kindOfPeriod(order: TdxOrder): Int = when (TdxKind.classify(order.market, order.code)) {
        TdxKind.INDEX -> LocalDbFormat.KIND_INDEX_BARS
        TdxKind.ETF, TdxKind.LOF -> LocalDbFormat.KIND_ETF_BARS
        TdxKind.BOND -> LocalDbFormat.KIND_BOND_BARS
        else -> LocalDbFormat.KIND_BARS
    }

    /** 数据集 id 与 `LocalDbBuilder.datasetOf()` 同一规则（同库同 id，不能各写一套）。 */
    /**
     * 原始价数据集的 id：`bars-day-1-raw`。
     *
     * 与 `-qfq`/`-hfq` 并存但**互不影响**：老 pack 是复权价语义，这里存原始价，
     * 两种语义靠包头 `flags` 第 3 位区分（见 `LocalDbFormat.FLAG_ADJ_RAW`），混用会被 [LocalDb.readBarsEx] 拦下。
     */
    /**
     * 「K 线读不出」的原因（最近一次），给 `bars-gate` 日志与 `bars()` 的 Err 文案用。
     *
     * 为什么需要：`LocalDb.readBarsEx()` 返回 `null` 时，"没建过库"「没这只票」「包坏了被隔离」
     * 「记录 crc 不符」「读盘失败」五件事长得一模一样，全都静默回网络 —— 2026-11-27 perf 审计
     * 指出这就是"文件在、索引好、就是读不出，还零日志"的根因。现在改成走
     * `LocalDb.readBarsOutcome()` 并把原因留在 [lastBarsProblem]（损坏时还发一条 warn）。
     */
    @Volatile
    var lastBarsProblem: String? = null
        private set

    /** 走带原因的读取；只有 `Ok` 才算读到（`Corrupt`/`Io` 会记日志并留痕）。 */
    private fun readLocal(datasetId: String, code: String, secid: String): LocalDb.ReadResult? {
        val db = localDb ?: return null
        return when (val r = db.readBarsOutcome(datasetId, code)) {
            is LocalDb.BarsRead.Ok -> r.data
            is LocalDb.BarsRead.Corrupt -> {
                lastBarsProblem = "${r.datasetId}/${r.code}: ${r.reason}"
                // 损坏是**要人管**的事（可能是坏盘/断电写坏），不能像"没有这只票"一样静默
                RuntimeLog.warn("TDX", "本地库 K 线读不出（$secid）：${r.reason}（已隔离，文件在索引也在）")
                null
            }
            is LocalDb.BarsRead.Io -> {
                lastBarsProblem = "${r.datasetId}/${r.code}: IO ${r.reason}"
                RuntimeLog.warn("TDX", "本地库 K 线读盘失败（$secid）：${r.reason}")
                null
            }
            is LocalDb.BarsRead.NoCode, is LocalDb.BarsRead.NoDataset, LocalDb.BarsRead.Disabled -> null
        }
    }

    private fun rawDatasetIdOf(market: Int, period: Int): String {
        val kind = when (period) {
            4 -> "bars-day"
            5 -> "bars-week"
            6 -> "bars-month"
            else -> "bars-p$period"
        }
        return "$kind-$market-raw"
    }

    /**
     * 用**给定**的因子序列把原始价折算到 [adjust] 口径。
     *
     * 与 `toWanted` 的区别：那个用的是本次调用开头读到的因子（可能已过期），
     * 这个用在"刚补完因子"的路径上（B 档）。
     */
    private fun toWantedWith(
        raw: List<Bar>,
        series: AdjFactors.Series,
        adjust: Int,
    ): List<Bar> {
        if (adjust == TdxPeriod.ADJUST_NONE || series.events.isEmpty()) return raw
        return raw.map { b ->
            val d = LocalDbFormat.dayOf(b.date)
            if (d < 0) b else {
                val kb = series.composeAfter(d)
                b.copy(
                    open = b.open * kb[0] + kb[1], close = b.close * kb[0] + kb[1],
                    high = b.high * kb[0] + kb[1], low = b.low * kb[0] + kb[1],
                )
            }
        }
    }


    private suspend fun refreshFactors(order: TdxOrder, current: AdjFactors.Series?): AdjFactors.Series? {
        val db = localDb ?: return null
        return try {
            fun fetch(adj: Int): List<Bar> {
                val page = client.request(
                    TdxCommand.KLINES,
                    TdxBodies.klines(order.market, order.code, 4, 1, 0, FACTOR_WINDOW_BARS, adj),
                ) { TdxParsers.parseKlines(it, 4, false, 100) }
                return page.map {
            Bar(
                it.date, it.open, it.close, it.high, it.low, it.volume.toDouble(), it.amount,
                volumeUnit = com.ceres.data.VolumeUnit.HANDS, // 通达信给的是手（B11：单位随数据走，不靠 UI 猜）
            )
        }
            }
            // 2026-12-29 修复：与 ensureFactorsUpTo 同因 —— 盘中当日那根未定稿，raw/qfq 是两次
            // 独立请求，之间价格一跳 close 就对不上 → AdjFit 判不收敛 → 因子补不上（退回整份拉）。
            // 因子只对定稿日负责：按定稿日过滤后再校验/拟合/记水位。
            val settled = settledDate()
            val raw = fetch(TdxPeriod.ADJUST_NONE).filter { it.date <= settled }
            val qfq = fetch(TdxPeriod.ADJUST_QFQ).filter { it.date <= settled }
            if (raw.size < 3 || raw.size != qfq.size) return null
            val fit = AdjFit.fit(raw, qfq, AdjFit.detectEvents(raw, qfq))
            if (!fit.ok) {
                RuntimeLog.warn("TDX", "只补因子失败 ${order.code}：${fit.reason}（退回整份拉）")
                return null
            }
            val table = db.readFactors(order.market) ?: AdjFactors.Table(order.market)
            for (e in fit.events) table.upsert(order.code, e.day, e.k, e.b)
            // 记下"对齐到哪根 K 线"：下次判 stale 用这个水位，而不是拿事件日跟今天比
            val lastDay = BarsGate.dayOf(raw.lastOrNull()?.date)
            // 2026-12-29 修复：逐票水位（tdx-evidence §13.1）—— 有除权的票也要留一行恒等哑事件，
            // 否则 `lastCheckedDay(code)` 停在除权日 < 本地末根 → factorStale 恒真、每次读都白补因子。
            if (lastDay > 0 && fit.events.none { it.day == lastDay }) table.upsert(order.code, lastDay, 1.0, 0.0)
            if (lastDay > table.syncedThrough) table.syncedThrough = lastDay
            // 合并"新解出的"与"原有但这段窗口外的"事件：直接以表为准（upsert 已按 code+day 去重）
            db.writeFactors(table)
            table.of(order.code)?.let { AdjFactors.Series(it.events) } ?: current
        } catch (e: IOException) {
            RuntimeLog.warn("TDX", "只补因子失败 ${order.code}：${e.message}（退回整份拉）")
            null
        } catch (e: TdxProtocolException) {
            RuntimeLog.warn("TDX", "只补因子失败 ${order.code}：${e.message}（退回整份拉）")
            null
        }
    }

    private fun datasetIdOf(market: Int, period: Int, adjust: Int): String {
        val suffix = when (adjust) {
            LocalDbFormat.ADJUST_NONE -> ""
            LocalDbFormat.ADJUST_QFQ -> "-qfq"
            LocalDbFormat.ADJUST_HFQ -> "-hfq"
            else -> "-a$adjust"
        }
        val kind = when (period) {
            4 -> "bars-day"
            5 -> "bars-week"
            6 -> "bars-month"
            else -> "bars-p$period"
        }
        return "$kind-$market$suffix"
    }

    /**
     * 诊断用：某只票的 K 线会落到本地库的哪个数据集、哪个热包。
     *
     * 为什么需要它：探针要验证"第二次 `bars()` 零网络"「坏包能自愈」这类行为，
     * 必须能定位到具体文件（改一个字节、看 mtime）。让探针自己抄一份命名规则
     * 就会出现"改了实现忘了改探针、探针永远绿"的假验证。
     *
     * @return null = 该 secid 解析不出来，或这个仓库没接本地库
     */

    fun localSlotOf(
        secid: String,
        klt: Int = 101,
        adjust: Int = TdxPeriod.ADJUST_NONE,
        raw: Boolean = true,
    ): LocalSlot? {
        if (localDb == null) return null
        val order = TdxOrder.parse(secid) ?: return null
        val (period, _) = TdxPeriod.fromKlt(klt)
        val ds = if (raw) rawDatasetIdOf(order.market, period) else datasetIdOf(order.market, period, adjust)
        return LocalSlot(ds, hotPackNo(order.code))
    }

    /**
     * 这只票的价格小数位（A 股 2 / ETF·LOF 3 / 转债 4），来自代码表；查不到返回 2。
     *
     * 为什么要把这个暴露出来：`localdb` 的 pack 里价格是**定标整数**（`price × 10^decimal`），
     * 传小一位就把价格截成 0.01 网格 —— 转债 111.0140 落盘成 111.01，读回来差 0.005 元，
     * 而 0.005 恰好是"前复权对拍 ≤0.005"的判据边界，看起来像复权算错，实际是量纲错
     * （2026-11-27 实测：113052/510300 各差 0.0050）。建库/写回都必须用这个，别写死 2。
     */
    fun decimalOf(secid: String): Int {
        val order = TdxOrder.parse(secid) ?: return 2
        return codeIndex["${order.market}.${order.code}"]?.decimal ?: guessDecimal(order.code)
    }

    /** 热包号：与 [writeBackBars] 同一个算式。 */
    private fun hotPackNo(code: String): Int = HOT_PACK_BASE + (kotlin.math.abs(code.hashCode()) % HOT_PACK_SHARDS)

    /** 五档盘口。 */
    suspend fun book(secid: String): Result<OrderBook> = ioCall("book") {
        val order = requireOrder(secid)
        namesFor(listOf(order))
        requireKnown(listOf(order))
        val q = fetchQuotes(listOf(order), levels = 5).firstOrNull()
            ?: throw TdxProtocolException("盘口为空: $secid")
        OrderBook(
            bids = q.bids.map { BookLevel(it.price, it.volume.toDouble()) },
            asks = q.asks.map { BookLevel(it.price, it.volume.toDouble()) },
        )
    }

    /** 个股页聚合：快照 + 当日分时 + 日线 + 五档。news 空缺（TDX 无资讯通道，保持空列表）。 */
    suspend fun detail(secid: String): Result<StockDetail> {
        val quoteRes = quotes(listOf(secid))
        val quote = when (quoteRes) {
            is Result.Ok -> quoteRes.value.firstOrNull()
            is Result.Err -> return Result.Err(quoteRes.message)
        } ?: return Result.Err("行情为空: $secid")
        // 分时/K线/五档任一失败都只能降级成"空"，因为 StockDetail 的字段不是 Result。
        // 但**不能静默**：原来是 `(x as? Result.Ok)?.value ?: emptyList()`，
        // 强转失败时界面就是"K 线不见了/盘口空白"而日志里一个字都没有，事后无从查起。
        // 这里改成 when 分支 + warn：行为不变（仍然是空），但原因留在日志里。
        val trends = when (val r = trends(secid)) {
            is Result.Ok -> r.value
            is Result.Err -> {
                if (RuntimeLog.enabled) RuntimeLog.warn("TDX", "detail 分时缺失 $secid：${r.message}")
                emptyList()
            }
        }
        val bars = when (val r = bars(secid, 101, 120)) {
            is Result.Ok -> r.value
            is Result.Err -> {
                if (RuntimeLog.enabled) RuntimeLog.warn("TDX", "detail 日线缺失 $secid：${r.message}")
                emptyList()
            }
        }
        val book = when (val r = book(secid)) {
            is Result.Ok -> r.value
            is Result.Err -> {
                if (RuntimeLog.enabled) RuntimeLog.warn("TDX", "detail 盘口缺失 $secid：${r.message}")
                null
            }
        }
        return Result.Ok(StockDetail(quote = quote, trends = trends, bars = bars, book = book, news = emptyList()))
    }

    /**
     * 资金流（近似口径）：取最近 N 笔逐笔，按单笔成交额分四档，主动买为流入、主动卖为流出。
     * 为什么这么做：TDX 没有"资金流"命令（0x000F 是股本变动表），逐笔是唯一能拿到方向的原始数据。
     *
     * 单位提醒：每笔金额 = 价 × 量 × **每手股数**。A 股/ETF 每手 100 股，
     * **可转债每手 10 张**，所以 `TdxTrade.amount` 不能写死 ×100（转债会被放大 10 倍，
     * 且 `mainPct` 分子分母同乘 10 仍正确，静态看不出来）。详见 [dayTrades]。
     *
     * **必须翻页**：`0x0FC5` 单页硬上限 1800 笔，600519 一个交易日 4459 笔，
     * 只取一页时四档净额之和与"主买−主卖"依然自洽、`mainPct` 也落在合理区间，
     * 静态完全看不出问题，但**成交额只覆盖 29%**，主力净额能被低估到 1/3。
     * 所以这里走 [tradesFullDay]（≤3 页 = 5400 笔，覆盖 A 股最活跃的票），
     * 而不是自己发一条 `count=1200` 的单页请求。
     */
    suspend fun capital(secid: String, maxPages: Int = TRADE_PAGES_CAPITAL): Result<Capital> = ioCall("capital") {
        // 分档口径只有一份实现：dayTrades() → TdxFlow.buckets()。
        // 曾经这里自己写了一遍 if/else 分档（阈值 100 万/20 万/4 万硬编码），
        // 与 flowSnapshot 用的 TdxFlow.buckets() 是两套代码 —— 只要有人改了一边的阈值，
        // 同一个页面上的"资金流卡片"和"短线档"就会给出不同的主力净额，而且两边都自洽。
        val day = dayTrades(secid, maxPages)
        // 空逐笔 ≠ "主力净流入 0"。盘前 09:15 之前、或停牌日，服务端就是 0 笔；
        // 这时返回 Capital(0,0,0,0,0) 会让界面显示"主力净流入 0.00 亿"（看着像真实结论），
        // 而"今天还没成交"和"资金打平"是两件事 → 必须 Err，让上层回落 HTTP 或显示"暂无数据"。
        if (day.trades.isEmpty()) {
            throw TdxUnavailableException(
                "今天还没有成交（TDX 逐笔 0 笔，09:15 集合竞价后再来）",
                TdxUnavailableReason.NO_SESSION_DATA,
            )
        }
        val b = day.buckets
        Capital(
            secid = secid,
            mainNet = b.mainNet,
            superNet = b.superNet,
            largeNet = b.largeNet,
            mediumNet = b.midNet,
            smallNet = b.smallNet,
        )
    }

    /** 代码表：market=null 表示沪深全量（A 股/指数/ETF/LOF/转债都在里面，用 kind 过滤）。 */
    suspend fun codes(market: Int? = null): Result<List<TdxCode>> = ioCall("codes") {
        // 含北交所（market=2，实测 395 条）：北交所个股若不在代码表里，TdxKind 只能靠
        // 代码段猜、decimal 全按 2 算，涨跌停 30% 的判据也就没法验证。
        val markets = market?.let { listOf(it) } ?: listOf(TdxMarket.SZ, TdxMarket.SH, TdxMarket.BJ)
        markets.flatMap { loadCodes(it) }
    }


    suspend fun rank(kind: RankKind, limit: Int = 20): Result<List<Quote>> = ioCall("rank") {
        val n = if (limit <= 0) 20 else limit.coerceAtMost(400)
        val (sortType, ascending) = when (kind) {
            RankKind.GAINERS -> TdxCategory.SORT_CHANGE_PCT to false
            RankKind.LOSERS -> TdxCategory.SORT_CHANGE_PCT to true
            RankKind.AMOUNT -> TdxCategory.SORT_AMOUNT to false
            RankKind.TURNOVER -> TdxCategory.SORT_TURNOVER to false
            // 资金流榜：0x054B 里没有可用的净流入排序键，硬凑一个"涨跌幅榜"会变成假数据。


            RankKind.NET_INFLOW -> {
                RuntimeLog.warn("TDX", "rank(NET_INFLOW) 走 HTTP：0x054B 无净流入排序键，不编近似值")
                throw TdxUnavailableException(
                    "不支持该市场：资金流榜",
                    TdxUnavailableReason.MARKET_UNSUPPORTED,
                )
            }
        }
        val rows = catPage(TdxCategory.ALL_A, sortType, 0, n.coerceAtMost(TdxCategory.PAGE_SIZE), ascending)
        if (rows.isEmpty()) return@ioCall emptyList()
        // 名称与 decimal 来自代码表；顺带拿 finance 算换手/PE/市值（榜单页要显示换手）
        namesFor(rows.map { TdxOrder(it.market, it.code) })
        val financeMap = runCatching { fetchFinance(rows.map { TdxOrder(it.market, it.code) }) }
            .onFailure { RuntimeLog.warn("TDX", "榜单 finance 失败，换手/市值为 0：${it.message}") }
            .getOrDefault(emptyList())
            .associateBy { "${it.market}.${it.code}" }
        if (n <= TdxCategory.PAGE_SIZE) {
            rows.map { toQuote(it, financeMap["${it.market}.${it.code}"]) }
        } else {
            // 超过一页：继续往后翻（榜单页一般只要 20~50，这里只是别让调用方踩坑）
            val all = ArrayList(rows)
            while (all.size < n) {
                val more = catPage(TdxCategory.ALL_A, sortType, all.size, TdxCategory.PAGE_SIZE, ascending)
                if (more.isEmpty()) break
                all += more
                if (more.size < TdxCategory.PAGE_SIZE) break
            }
            all.take(n).map { toQuote(it, null) }
        }
    }


    suspend fun breadth(workers: Int = 4, cacheMs: Long = 5_000): Result<Breadth> = ioCall("breadth") {
        val now = System.currentTimeMillis()
        cachedBreadth?.let { if (now - it.first < cacheMs) return@ioCall it.second }

        val fromStat = runCatching { statBreadth() }.getOrNull()
        if (fromStat != null) {
            val limits = cachedLimits?.takeIf { now - it.first <= LIMITS_REFRESH_MS }?.second
            val b = fromStat.copy(limitUp = limits?.first ?: -1, limitDown = limits?.second ?: -1)
            cachedBreadth = now to b
            if (limits == null) refreshLimitsInBackground(workers)
            return@ioCall b
        }

        // 主路径不可用（服务端没给 880005 / 解析失败）：退回全量扫描，行为与改造前一致。
        val b = scanBreadth(workers)
        cachedBreadth = now to b
        b
    }

    /**
     * `880005` 主路径：一次 `0x053E` 往返把家数与两市成交额都拿到。
     *
     * 盘前（09:15 之前）这三只统计指数的价格字段全是 0 —— 这时"全是 0"不是"今天没有涨跌"，
     * 而是**这一腿此刻没有数据**，直接抛 `NO_SESSION_DATA` 让上层回落，别交出 `Breadth(0,0,0,0,0)`。
     */
    private suspend fun statBreadth(): Breadth {
        val order = TdxOrder(TdxMarket.SH, STAT_BREADTH_CODE)
        namesFor(listOf(order))
        requireKnown(listOf(order))
        val q = fetchQuotes(listOf(order), levels = 1).firstOrNull()
            ?: throw TdxUnavailableException(
                "统计指数 $STAT_BREADTH_CODE 没回数据",
                TdxUnavailableReason.NO_SESSION_DATA,
            )
        val up = Math.round(q.price).toInt()
        val down = Math.round(q.open).toInt()
        val flat = Math.round(q.low).toInt()
        if (up <= 0 && down <= 0 && flat <= 0) {
            throw TdxUnavailableException(
                "盘前暂无成交数据（880005 家数全为 0，等 09:15 集合竞价）",
                TdxUnavailableReason.NO_SESSION_DATA,
            )
        }
        return Breadth(
            limitDown = -1,
            down = down,
            flat = flat,
            up = up,
            limitUp = -1,
            // 两市成交额用 880005 的 amount：实测与"上证指数+深证成指"合计差 0.65%（约 86 亿，疑北交所），
            // 比逐只累加（多算约 10%，见 §10.4，**已废弃**）靠谱得多。
            totalAmount = q.amount,
            at = System.currentTimeMillis(),
        )
    }

    /** 后台补一次涨跌停（单飞 + 节流），失败只 warn 不影响主路径。 */
    private fun refreshLimitsInBackground(workers: Int) {
        if (!limitsRefreshing.compareAndSet(false, true)) return
        bgScope.launch {
            try {
                val b = scanBreadth(workers)
                cachedLimits = System.currentTimeMillis() to (b.limitUp to b.limitDown)
            } catch (e: Throwable) {
                RuntimeLog.warn("TDX", "后台补涨跌停失败：${e.message}")
            } finally {
                limitsRefreshing.set(false)
            }
        }
    }

    /** 全市场扫描（对拍 + 补涨跌停用）。[breadth] 主路径不可用时也走这里。 */
    private suspend fun scanBreadth(workers: Int): Breadth = withContext(io) {
        // A 股的 decimal 恒为 2（category=6 只含 A 股，没有 ETF/转债），所以这里不需要代码表就能定标；
        // 但涨跌停要用到 ST 名称（ST 是 5%），所以尽量等代码表就绪，拿不到就按非 ST 处理并留痕。
        if (codeIndex.isEmpty() && codeTableSize() == 0) {
            runCatching { loadCodes(TdxMarket.SZ); loadCodes(TdxMarket.SH); loadCodes(TdxMarket.BJ) }
                .onFailure { RuntimeLog.warn("TDX", "家数统计前加载代码表失败（ST 判据会缺）：${it.message}") }
        }
        val rows = scanAllA(workers)

        var limitUp = 0
        var limitDown = 0
        var up = 0
        var down = 0
        var flat = 0
        var amount = 0.0
        var priced = 0
        for (r in rows) {
            if (r.price <= 0.0 || r.prevClose <= 0.0) continue // 停牌/未开盘：不参与涨跌统计
            priced++
            amount += r.amount
            val name = codeIndex[r.secid]?.name ?: ""
            val kind = codeIndex[r.secid]?.kind ?: TdxKind.classify(r.market, r.code)
            val limitPct = limitPercent(kind, r.market, r.code, name) * 100.0
            if (limitPct > 0.0) {
                val (upPx, downPx) = Units.limitPrices(r.prevClose, limitPct)
                if (r.price >= upPx - 0.005) { limitUp++; up++; continue }
                if (r.price <= downPx + 0.005) { limitDown++; down++; continue }
            }
            when {
                r.price > r.prevClose -> up++
                r.price < r.prevClose -> down++
                else -> flat++
            }
        }
        if (priced == 0) {
            throw TdxUnavailableException(
                "盘前暂无成交数据（TDX 快照全为 0，等 09:15 集合竞价）",
                TdxUnavailableReason.NO_SESSION_DATA,
            )
        }

        // 这条口径**已废弃**，两市成交额一律取 [Breadth.totalAmount]（880005 的 amount）。
        val b = Breadth(limitDown = limitDown, down = down, flat = flat, up = up, limitUp = limitUp)
        cachedLimits = System.currentTimeMillis() to (limitUp to limitDown)
        b
    }

    /**
     * 对拍：主路径（`880005`）与全市场扫描各跑一次，返回两份结果与耗时，供探针/诊断用。
     *
     * 生产路径**不调用**这个（会多花一次 869ms 扫描）；它是"每 10 分钟对一次"和 `BreadthPathProbe` 的入口。
     */
    suspend fun breadthCrossCheck(workers: Int = 4): Result<BreadthCrossCheck> = ioCall("breadthCross") {
        val t0 = System.currentTimeMillis()
        val r0 = client.stats.requests
        val stat = runCatching { statBreadth() }.getOrElse { null }
        val t1 = System.currentTimeMillis()
        val r1 = client.stats.requests
        val scan = runCatching { scanBreadth(workers) }.getOrElse { null }
        val t2 = System.currentTimeMillis()
        BreadthCrossCheck(
            stat = stat,
            scan = scan,
            statMs = t1 - t0,
            scanMs = t2 - t1,
            statRequests = r1 - r0,
        )
    }


    suspend fun boards(kind: BoardKind, limit: Int = 400): Result<List<Board>> = ioCall("boards") {
        val category = when (kind) {
            BoardKind.INDUSTRY -> TdxCategory.INDUSTRY_L1
            BoardKind.CONCEPT -> TdxCategory.CONCEPT
            BoardKind.REGION -> TdxCategory.REGION
        }
        val cap = if (limit <= 0) 400 else limit
        val out = ArrayList<Board>(cap)
        while (out.size < cap) {

            val page = catPage(category, TdxCategory.SORT_AMOUNT, out.size, TdxCategory.PAGE_SIZE, false)
            if (page.isEmpty()) break
            // 板块名称直接从代码表拿（881376=数字媒体），拿不到就留空让上层补
            page.forEach { r ->
                out += Board(
                    code = r.code,
                    name = codeIndex[r.secid]?.name ?: "",
                    pct = r.pct,
                    amount = r.amount,
                    // B-04：板块行 0x054B 给的是通达信板块码（881376/880675…），不是东财 BK 码。
                    codeKind = BoardCodeKind.TDX,
                )
            }
            if (page.size < TdxCategory.PAGE_SIZE) break
        }
        out.take(cap)
    }


    suspend fun screenCandidates(f: ScreenFilter): Result<List<Quote>> = ioCall("screen") {
        // 分叉的依据是"这个条件能不能靠服务端排序轴切干净"，不是"哪种实现更省事"：
        //
        // · **纯价格条件**（涨跌幅 / 开盘缺口 / 现价 / 成交额）：服务端没有能直接切的轴
        //   （涨幅轴切不了开盘缺口，成交额轴切不了跌幅），所以只能全市场扫描。855ms 换"扫全"，值。
        // · **带财务条件**（PE / 市值 / 换手）：这些字段必须逐只取 `0x0010`，全市场要 63 批请求
        //   （实测必超 3s 预算，反而掉到 HTTP 腿去取样）。而市值/换手恰好**有服务端排序轴**，
        //   贴着硬边界翻几页就停，且"越过边界"意味着更远的票确定不满足 —— 那是**精确结果**，
        //   比"扫到足够候选就停"诚实得多。
        val needFin = f.needsFinance
        if (needFin) {

            // 以前只要带财务条件就一律走沿轴取样 —— 那是"财务只能逐只取 0x0010"逼出来的结论，
            // 但它让三档**永远共用不到同一份扫描**：每档各沿各的轴翻 20~40 页。
            // 现在反过来：先在全市场快照上过**价格类条件**把候选砍到可控规模，
            // 再只对这批补财务。快照是跨档共享的（[fullMarketRows]），所以第二次切档
            // 的 0x054B 那部分是免费的；财务那边有 5 分钟缓存，相近条件也能复用。
            //
            // 砍不下来的才退回沿轴：沿轴的杀手锏是"服务端排序键 + 硬边界"，
            // 例如 `minMarketCap=100亿` 沿「总市值降序」翻到跌破 100 亿就确定停，
            // 那是**精确结果**，比"快照里先按成交额取前 N 只"诚实。
            val rows = runCatching { fullMarketRows() }.getOrElse { emptyList() }
            if (rows.isNotEmpty()) {
                val coarse = priceCoarse(rows, f)
                if (coarse.size in 1..FIN_COARSE_MAX) {
                    return@ioCall finishFullScan(coarse, f)
                }
                // T-025（2026-12-22）：粗筛超上限时**不再自动退回沿轴取样**。
                //
                // 沿轴的杀手锏是"服务端排序 + 硬边界"，但它只能翻 [SCREEN_MAX_PAGES] 页，
                // 而 `screenCandidatesByAxis` 自己的注释就记着实测四种错法：按涨幅降序取 500 行时
                // 「超跌反弹（−9.5~−3%）」命中 0、「放量突破」从 36 掉到 0、「涨停回踩」够不着 ——

                // "取样（非全市场）"，看不出"命中集已经变了形状"。
                //
                // 现在：全市场快照（已经在手，零额外请求）+ 本地财务快照（`quant/finance.tsv`，
                // 摊薄到每轮只补缺项）在**内存里**判估值类条件，一次网络都不打。
                // 本地财务真拿不到（首次冷启、盘上只读失败）才退回沿轴 —— 且 note 里会写明"取样"。
                localFinanceHits(coarse, f)?.let { return@ioCall finishLocalFinanceScan(it, coarse.size) }
                RuntimeLog.event(
                    kind = RuntimeLog.Kind.TDX,
                    api = "screen",
                    detail = "价格类粗筛候选 ${coarse.size} 只超出补财务上限 $FIN_COARSE_MAX，且本地财务快照不可用 → 退回沿轴取样（非全市场）",
                    ms = 0,
                )
            }
            return@ioCall screenCandidatesByAxis(f)
        }
        val full = scanAllQuotes(f)
        if (full.isNotEmpty()) return@ioCall finishFullScan(full, f)
        // 全扫一只都没拿到（服务端异常/连接不可用）：退回沿轴取样，diag 里带 fallbackAxis= 以示区别。
        RuntimeLog.warn("TDX", "全市场扫描无结果，退回沿轴取样")
        lastScreenFull = false
        lastScreenScanned = 0
        screenCandidatesByAxis(f)
    }

    /** 这三类条件必须逐只财务才算得出来（`0x054B` 的 56 字节尾部不带市值/换手/PE）。 */
    private val ScreenFilter.needsFinance: Boolean
        get() = minPe != null || maxPe != null || minMarketCap != null ||
            maxMarketCap != null || minTurnover != null || maxTurnover != null

    /**
     * 全市场扫描 → 价格类条件先筛一遍 → 返回**候选**（财务字段尚未填）。
     *
     * 只判不需要财务的字段；PE/市值/换手留给 [fillFinanceForCandidates]。
     * 返回空 = 这次扫描本身没拿到数据（不是"没有符合条件的票"），由调用方区分。
     */
    private suspend fun scanAllQuotes(f: ScreenFilter): List<Quote> {
        // 扫描只做一次（快照），条件过滤每次现算 —— 三档共用同一份全市场行情。
        val rows = fullMarketRows()
        return priceCoarse(rows, f)
    }

    /**
     * 在全市场快照上过**价格类条件**（只用到 `0x054B` 行自带的字段）。
     *
     * 为什么单独抽出来：带财务条件的档（长线 ROE/股息、中线派生轴）也要先用它把
     * 候选砍到可控规模，才谈得上"补财务"；不带财务条件的档直接用它。
     * **两条路径共用这一份实现**，否则"同一条件在两条路上筛出的票不一样"会变成新的坑。
     */
    private fun priceCoarse(rows: List<TdxCatRow>, f: ScreenFilter): List<Quote> {
        if (rows.isEmpty()) return emptyList()
        val out = ArrayList<Quote>(rows.size)
        for (r in rows) {
            // 与 [screenApply] 同一套"可交易 A 股"口径（只沪深、六位、排除指数/ETF/LOF）
            val head = if (r.market == TdxMarket.SH) "1" else "0"
            if (r.market != TdxMarket.SZ && r.market != TdxMarket.SH) continue
            if (r.code.length != 6) continue
            if (r.code.startsWith("39")) continue
            if (r.code.startsWith("5") || r.code.startsWith("15") || r.code.startsWith("16")) continue
            if (com.ceres.data.units.Units.isCnIndex("$head.${r.code}")) continue
            if (r.price <= 0.0) continue
            if (f.minPct != null && r.pct < f.minPct) continue
            if (f.maxPct != null && r.pct > f.maxPct) continue
            if (f.minAmount != null && r.amount < f.minAmount) continue
            // 开盘缺口：open 与 prevClose 都在 0x054B 里
            if (f.openGap != null) {
                val gap = if (r.prevClose > 0.0 && r.open > 0.0) (r.open / r.prevClose - 1.0) * 100.0 else null
                if (gap == null || f.openGap.matches(gap) != true) continue
            }
            // 现价：榜单行自带 price
            if (f.price != null && f.price.matches(r.price) != true) continue
            val quote = toQuote(r, null)
            if (com.ceres.data.screen.LocalScreen.accepts(quote, f.suspended)) out += quote
        }
        return out
    }


    private suspend fun finishFullScan(candidates: List<Quote>, f: ScreenFilter): List<Quote> {
        val out = fillFinanceForCandidates(candidates, f)
        val scanned = allAScanned
        lastScreenScanned = scanned
        lastScreenFull = scanned >= ALL_A_MIN_ROWS
        val snap = fullScanSnapshot
        lastScreenDiag = "mode=fullMarket scanned=" + scanned + " candidates=" + candidates.size +
            " hits=" + out.size + " full=" + lastScreenFull +
            " snapshot=" + if (snap == null) "-" else "age${(System.currentTimeMillis() - snap.at) / 1000}s/w${snap.workers}"
        lastScreenNote = when {
            !lastScreenFull -> "这次只扫到 " + scanned + " 只（全 A 约 5584 只），命中可能不全"
            else -> null
        }
        if (RuntimeLog.enabled) {
            RuntimeLog.event(kind = RuntimeLog.Kind.TDX, api = "screen", detail = lastScreenDiag, ms = 0)
        }
        return if (out.size > SCREEN_HITS_MAX) out.take(SCREEN_HITS_MAX) else out
    }

    /** 最近一次 [scanAllA] 拿到的行数（全扫路径用它判"扫完没扫完"）。 */
    @Volatile
    private var allAScanned: Int = 0

    // ---------------------------------------------------------------- T-025：本地财务判估值类条件

    /**
     * 本地财务快照在内存里判估值类条件的结果。
     *
     * @property hits 命中（已按 `LocalScreen` 的主字段排序）
     * @property missingFinance 本地没有财务的候选只数（**估值类条件按不满足处理**，不是"不符合"）
     * @property finAgeMs 这份财务快照距今多久（诊断/交代用；0 = 未知）
     * @property finSession 财务快照的场次键（给人看"财务是哪一场的"）
     */
    private class LocalFinanceHits(
        val hits: List<Quote>,
        val missingFinance: Int,
        val finAgeMs: Long,
        val finSession: String,
    )

    /**
     * 用**本地财务快照**（`quant/finance.tsv`）给候选补估值字段，再交给唯一的本地判据
     * [com.ceres.data.screen.LocalScreen] 过滤 —— 零网络请求。
     *
     * 为什么要它（T-025）：粗筛候选超过 [FIN_COARSE_MAX] 时，逐只 `0x0010` 补财务要
     * 32~70 批（1.5~3.5s），于是旧实现退回"沿轴取样"。但财务本来就有落盘的一份
     * （[quantFinStore]，摊薄刷新、只补缺项），用它在内存里判，既保持"全市场"又不花请求。
     *
     * 口径（与 [fillFinanceForCandidates] **必须同源**，否则同一条件两条路筛出的票不一样）：
     *  - 换手/PE/PB/市值一律用快照价 + 本地财务重算（`Units.turnoverPct`、`TdxFinance.pe/pb/totalCap`）；
     *  - 本地没有财务的票 → **不满足**估值类条件（缺依据不等于符合）；
     *  - 财务快照太旧（> [FIN_LOCAL_MAX_AGE_MS]）→ 不用它判，退回取样并如实交代。
     *
     * @return null = 本地财务不可用（没盘 / 空表 / 过期）→ 调用方退回沿轴取样
     */
    private fun localFinanceHits(candidates: List<Quote>, f: ScreenFilter): LocalFinanceHits? {
        if (!f.needsFinance) return LocalFinanceHits(candidates, 0, 0L, "")
        val snap = runCatching { quantFinStore?.read() }.getOrNull() ?: return null
        if (snap.bySecid.isEmpty()) return null
        val now = System.currentTimeMillis()
        val age = if (snap.at > 0 && snap.at <= now) now - snap.at else Long.MAX_VALUE
        if (age > FIN_LOCAL_MAX_AGE_MS) return null
        val overlaid = ArrayList<Quote>(candidates.size)
        var missing = 0
        for (q in candidates) {
            val fin = snap.bySecid[q.secid]
            if (fin == null || q.price <= 0.0) {
                missing++
                continue
            }
            val price = q.price
            overlaid += q.copy(
                turnover = Units.turnoverPct(q.volume, fin.floatShare.toDouble()),
                pe = fin.pe(price),
                pb = fin.pb(price),
                marketCap = fin.totalCap(price),
                floatCap = fin.floatCap(price),
            )
        }
        val hits = com.ceres.data.screen.LocalScreen.filter(overlaid, f)
        return LocalFinanceHits(hits, missing, if (age == Long.MAX_VALUE) 0L else age, snap.sessionKey)
    }

    /**
     * T-025 的出口：全市场快照 + 本地财务判出来的命中，按与 [finishFullScan] **同一套口径**写
     * `lastScreenScanned/Full/Diag/Note`（扫描面照样是"全市场"，不是"取样"）。
     */
    private fun finishLocalFinanceScan(l: LocalFinanceHits, coarseSize: Int): List<Quote> {
        val out = if (l.hits.size > SCREEN_HITS_MAX) l.hits.take(SCREEN_HITS_MAX) else l.hits
        val scanned = allAScanned
        lastScreenScanned = scanned
        lastScreenFull = scanned >= ALL_A_MIN_ROWS
        val snap = fullScanSnapshot
        val finTxt = if (l.finAgeMs <= 0) "fin=?" else "fin=" + (l.finAgeMs / 1000) + "s"
        lastScreenDiag = "mode=fullMarket+localFinance scanned=" + scanned + " candidates=" + coarseSize +
            " hits=" + l.hits.size + " missFin=" + l.missingFinance + " full=" + lastScreenFull +
            " " + finTxt + (if (l.finSession.isBlank()) "" else "/s" + l.finSession) +
            " snapshot=" + if (snap == null) "-" else "age" + (System.currentTimeMillis() - snap.at) / 1000 + "s/w" + snap.workers
        lastScreenNote = buildList {
            if (!lastScreenFull) add("这次只扫到 " + scanned + " 只（全 A 约 5584 只），命中可能不全")
            if (l.missingFinance > 0) {
                add("估值类条件用本地财务判：" + l.missingFinance + " 只本地没有财务，按不满足处理（不是「不符合」）")
            }
        }.takeIf { it.isNotEmpty() }?.joinToString("；")
        if (RuntimeLog.enabled) {
            RuntimeLog.event(kind = RuntimeLog.Kind.TDX, api = "screen", detail = lastScreenDiag, ms = 0)
        }
        return out
    }

    // ---------------------------------------------------------------- 全市场快照（三档共用）


    private data class FullScanSnapshot(
        val rows: List<TdxCatRow>,
        val at: Long,
        val day: String,
        /** 扫描连接数，探针用它证明"这一份是几条连接扫出来的"。 */
        val workers: Int,
    )

    @Volatile
    private var fullScanSnapshot: FullScanSnapshot? = null

    /** 快照命中/未命中计数（诊断面板与探针读它，证明"三档真的共用了"）。 */
    private val scanSnapshotHits = java.util.concurrent.atomic.AtomicInteger()
    private val scanSnapshotDiskHits = java.util.concurrent.atomic.AtomicInteger()
    private val scanSnapshotMisses = java.util.concurrent.atomic.AtomicInteger()


    private val scanFlight = Mutex()

    /** 最近一次全市场扫描耗时（毫秒），用来把 TTL 撑到"扫得完"的量级。 */
    @Volatile
    private var lastScanMs: Long = 0L

    /** 快照自述（诊断面板用）：`命中 N · 未命中 M · 年龄 Xs · 扫了 Y 只 · W 条连接`。 */
    fun scanSnapshotStats(): String {
        val s = fullScanSnapshot
        val age = if (s == null) -1L else (System.currentTimeMillis() - s.at) / 1000L
        return "内存命中 ${scanSnapshotHits.get()} · 磁盘命中 ${scanSnapshotDiskHits.get()} · " +
            "未命中 ${scanSnapshotMisses.get()} · " +
            "年龄 ${if (age < 0) "—" else "${age}s"} · 扫了 ${s?.rows?.size ?: 0} 只 · ${s?.workers ?: 0} 条连接"
    }

    /** 探针钩子：丢掉快照，让下一次扫描必然重来（并发/新鲜度对比必须同起点）。 */
    internal fun clearScanSnapshotForProbe() {
        fullScanSnapshot = null
        scanSnapshotHits.set(0)
        scanSnapshotDiskHits.set(0)
        scanSnapshotMisses.set(0)
        runCatching { scanStore?.clear() }
    }

    /** 探头钩子：只丢内存快照、保留磁盘档（用来量"重启后读盘能省多少"）。 */
    internal fun clearMemorySnapshotForProbe() {
        fullScanSnapshot = null
        scanSnapshotHits.set(0)
        scanSnapshotDiskHits.set(0)
        scanSnapshotMisses.set(0)
    }

    /** 盘中快照有效期。行情 3 秒一变，但重扫要 4.5 秒 —— 太短等于每次切档都重扫，太长就是旧数。 */
    private val scanSnapshotTtlMs: Long
        get() = if (MarketClock.isTradingWindow(MarketClock.now())) {

            // 于是盘中几乎每次都过期重扫 → 每次筛选都付一遍全量扫描。改成
            // max(20s, 1.5×上次扫描耗时 + 5s)：扫得慢就把有效期跟着放宽，扫得快仍保持 20s 新鲜度。
            if (lastScanMs > 0) maxOf(SCAN_SNAPSHOT_TRADING_MS, lastScanMs * 3 / 2 + 5_000L)
            else SCAN_SNAPSHOT_TRADING_MS
        } else {
            SCAN_SNAPSHOT_IDLE_MS
        }

    /**
     * 拿到全市场行情快照（必要时才扫）。
     *
     * 与 [scanAllQuotes] 的区别：那个是"扫完顺手按条件滤"，每换一档条件就得重扫；
     * 这个是"只扫不滤"，条件由调用方在结果上自己过。**扫描本身不做任何条件判断**。
     */
    private suspend fun fullMarketRows(progressOwner: String = "tdx.scan"): List<TdxCatRow> {
        // R10-B r10-02（评审后 + Lead 补）：后台预热且**没人在等**才用 4（省 CPU）；
        // 只要 `QuantWarmup.awaitRefreshDetailed` 有前台等待者（进量化页/点筛选/探针），就按前台 8（保 20s 预算）。
        val bgOnly = backgroundScanHint && !com.ceres.data.screen.QuantWarmup.foregroundWaiting()
        val workers = if (bgOnly) WARMUP_WORKERS else screenWorkers
        val day = runCatching { MarketClock.todayKey() }.getOrElse { "" }
        val cached = fullScanSnapshot
        if (cached != null && cached.day == day && System.currentTimeMillis() - cached.at <= scanSnapshotTtlMs) {
            scanSnapshotHits.incrementAndGet()
            allAScanned = cached.rows.size
            return cached.rows
        }
        // ② 磁盘档：只在**这一场的数已经定型**时读（盘中读盘会把上一场的收盘价当现价）
        val sessionKey = runCatching { MarketClock.sessionTradingDay(MarketClock.ClockMarket.CN) }.getOrNull()
        if (sessionKey != null && scanStore != null) {
            val acceptable = scanDiskUsableAt(sessionKey)
            if (acceptable != null) {
                val tRead = System.currentTimeMillis()
                val snap = scanStore.read { at -> acceptable(at) }
                val readMs = System.currentTimeMillis() - tRead
                // 05:00–09:15 的场次归属是「上一场」：凌晨写盘用的 sessionKey 可能已是新的一天，
                // 严格相等会把自己刚写的收盘快照判成"不是这一场"（2026-12-18 05:12 实测：
                // 02:xx 写盘、05:12 起渲染，快照读不回来 → hub 退化成 16 只榜单样本）。
                // 早盘前只认「近 3 天且写于收盘后」的那份，跨日仍由 `scanDiskUsableAt` 把关。
                val earlyMorning = runCatching {
                    val c = MarketClock.now()
                    c.isTradeDay && c.minutes < 9 * 60 + 15
                }.getOrDefault(false)
                val usableSession = snap != null && (snap.sessionKey == sessionKey ||
                    (earlyMorning && snap.at >= System.currentTimeMillis() - 3L * 24 * 3600_000))
                if (snap != null && usableSession) {
                    scanSnapshotDiskHits.incrementAndGet()
                    allAScanned = snap.rows.size
                    // 补名字：新进程的 codeIndex 还是空的，`toQuote` 会整批 name 为空
                    val tName = System.currentTimeMillis()
                    runCatching { namesFor(snap.rows.map { TdxOrder(it.market, it.code) }) }
                    val nameMs = System.currentTimeMillis() - tName
                    if (RuntimeLog.enabled) {
                        RuntimeLog.event(
                            kind = RuntimeLog.Kind.CACHE, api = "scan-disk",
                            detail = "读盘 ${readMs}ms · 补名 ${nameMs}ms · ${snap.rows.size} 只",
                            ms = readMs + nameMs, ok = true,
                        )
                    }
                    val s = FullScanSnapshot(snap.rows, snap.at, day, 0)
                    fullScanSnapshot = s
                    return snap.rows
                }
            }
        }
        scanSnapshotMisses.incrementAndGet()
        // 单飞：进锁后再查一次快照——等锁期间前一 Flight 可能已经把快照放好了。
        val rows = scanFlight.withLock {
            val again = fullScanSnapshot
            if (again != null && again.day == day && System.currentTimeMillis() - again.at <= scanSnapshotTtlMs) {
                scanSnapshotHits.incrementAndGet()
                allAScanned = again.rows.size
                return@withLock again.rows
            }
            val t0 = System.currentTimeMillis()
            val got = runCatching { scanAllA(workers, progressOwner) }.getOrElse { emptyList() }
            lastScanMs = System.currentTimeMillis() - t0
            got
        }
        allAScanned = rows.size
        if (rows.isEmpty()) return emptyList()
        // 名字必须在扫描后就补齐：`toQuote` 从 `codeIndex` 取名字，不补就会整批 name 为空
        // （界面退化成"0.300760"这种内部编号）。补齐是幂等的，快照命中时不再重复。
        runCatching { namesFor(rows.map { TdxOrder(it.market, it.code) }) }
        val nowAt = System.currentTimeMillis()
        fullScanSnapshot = FullScanSnapshot(rows, nowAt, day, workers.coerceIn(1, 8))
        if (sessionKey != null) runCatching { scanStore?.write(rows, nowAt, sessionKey) }
        return rows
    }


    suspend fun allMarketQuotes(): Result<List<Quote>> {
        val rows = runCatching { fullMarketRows() }.getOrElse {
            return Result.Err("全市场行取数失败：" + (it.message ?: it.javaClass.simpleName))
        }
        if (rows.size < ALL_A_MIN_ROWS) {
            return Result.Err("全市场行不足（${rows.size} < $ALL_A_MIN_ROWS），无法据此做本地筛选")
        }
        // `toQuote(r, f)` 的 f 为 null：财务是第二层（`fundamentals` 快照）补的，不在这一层伪装成有
        val quotes = rows.map { toQuote(it, null) }
        com.ceres.data.perf.ScanProgress.step(rows.size.coerceAtMost(70))
        return Result.Ok(quotes)
    }


    suspend fun quantSnapshot(): Result<FullQuantSnapshot> = withContext(io) {
        val now = System.currentTimeMillis()
        val bank = com.ceres.data.screen.SnapshotBank
        // ① 内存里的行：按三态判（R12 Phase 2）。以前只有 `peek()`（fresh 才算数），
        // 于是"同一场但已过 5 分钟"的旧盘被当成不存在 → 又去读盘/去拉网。
        bank.peekUsable(now)?.let { (s, v) ->
            when (v) {
                com.ceres.data.screen.SnapshotBank.Verdict.FRESH -> return@withContext Result.Ok(
                    FullQuantSnapshot(s.rows, s.at, s.dayKey, "mem", s.coverage, s.pages),
                )
                // ② 旧盘可用：**立刻返回**（不受 25s 影响），同时触发后台刷新（单飞）。

                com.ceres.data.screen.SnapshotBank.Verdict.USABLE_STALE -> {
                    com.ceres.data.screen.QuantWarmup.kickRefresh()
                    return@withContext Result.Ok(
                        FullQuantSnapshot(s.rows, s.at, s.dayKey, "stale", s.coverage, s.pages),
                    )
                }
                com.ceres.data.screen.SnapshotBank.Verdict.DEAD -> Unit
            }
        }
        // ③ 盘上没有内存：读盘，同样按三态判
        val disk = runCatching { quantStore?.read() }.getOrNull()
        if (disk != null) {
            when (bank.verdict(disk.at, disk.sessionKey, now)) {
                com.ceres.data.screen.SnapshotBank.Verdict.FRESH -> {
                    // R4 B-10：盘上恢复时必须把 `coverage`/`pages` 一起带回来。以前 `put` 只传
                    // 三参、`FullQuantSnapshot` 也不传，于是"重启后从盘上读回一份部分覆盖的盘"
                    // 会显示成完整盘（`pages=0`、note 里没有「部分覆盖 N/M」）。
                    bank.put(disk.rows, disk.at, disk.sessionKey, disk.coverage, disk.pages)
                    return@withContext Result.Ok(
                        FullQuantSnapshot(
                            disk.rows, disk.at, disk.sessionKey, "disk",
                            coverage = disk.coverage, pages = disk.pages,
                        ),
                    )
                }
                com.ceres.data.screen.SnapshotBank.Verdict.USABLE_STALE -> {
                    bank.put(disk.rows, disk.at, disk.sessionKey, disk.coverage, disk.pages)
                    com.ceres.data.screen.QuantWarmup.kickRefresh()
                    return@withContext Result.Ok(
                        FullQuantSnapshot(
                            disk.rows, disk.at, disk.sessionKey, "stale",
                            coverage = disk.coverage, pages = disk.pages,
                        ),
                    )
                }
                com.ceres.data.screen.SnapshotBank.Verdict.DEAD -> Unit
            }
        }
        // ④ 无任何可用快照 = 首扫：前台最多等 COLD_WAIT_MS（外层那条腿 25s 只是上限的一部分）。
        //    用 `awaitRefreshDetailed` 把「还在扫」(Pending) 与「真失败」(Failed) 分开：
        //    Pending 的 Err 文案带 `QuantWarmup.PENDING_TAG`，**不取消后台 job**（QuantWarmup 独立作用域），
        //    上层（QuantData.loadQuantSafe）据 PENDING_TAG / QuantWarmup.state 折成 WARMING 结果。
        val wait = com.ceres.data.screen.QuantWarmup.awaitRefreshDetailed(COLD_WAIT_MS)
        return@withContext when (wait) {
            is com.ceres.data.screen.QuantWarmupWait.Done -> Result.Ok(wait.snapshot)
            is com.ceres.data.screen.QuantWarmupWait.Pending ->
                Result.Err(com.ceres.data.screen.QuantWarmup.pendingMessage(wait.state))
            is com.ceres.data.screen.QuantWarmupWait.Failed -> Result.Err("首扫失败：" + wait.message)
            com.ceres.data.screen.QuantWarmupWait.Unavailable -> {
                val st = com.ceres.data.screen.QuantWarmup.state.value
                if (st is com.ceres.data.screen.QuantWarmupState.Scanning) {
                    Result.Err(com.ceres.data.screen.QuantWarmup.pendingMessage(st))
                } else Result.Err("首次全市场快照还没准备好")
            }
        }
    }

    /**
     * **真正去网络建全市场快照**（R12 Phase 2 拆出来）：旧盘后台刷新与首扫共用这一条路径。
     *
     * 单飞由 `QuantWarmup` 持有（同一次刷新只会有一个 job）；这里再套 `scanFlight`
     * （与 `fullMarketRows` 的扫描单飞是同一把锁），保证"任何路径都不会同时拉两遍全市场财务"。
     */
    suspend fun quantSnapshotNetwork(): Result<FullQuantSnapshot> = withContext(io) {
        // **不要**在这里套 `scanFlight`：`fullMarketRows()` 内部已经持有它，而 `Mutex` 不可重入
        // （P2 踩过：外面再锁一层 = 自锁，首扫 20s 一动不动）。
        com.ceres.data.screen.SnapshotBank.peek()?.let { s ->
            return@withContext Result.Ok(FullQuantSnapshot(s.rows, s.at, s.dayKey, "mem"))
        }
        val startedAt = System.currentTimeMillis()
        // ① quotes：价格/量/换手必须每轮重扫（70 页）。owner 用 `quant.rows`，
        //    这样量化页只看自己的作业，别的扫描不会覆盖它的进度（Phase 3）。
        val rows = runCatching { fullMarketRows("quant.rows") }.getOrElse {
            return@withContext Result.Err("全市场行取数失败：" + (it.message ?: it.javaClass.simpleName))
        }
        // 水位记录：这一轮实际翻了多少页。用"行数 ÷ 每页 80"反推（扫描结束会把 `ScanJobs` 的槽清掉，
        // 读不到 done；反推是忠实值：短页提前结束时反推出来的页数正好是最后一页的序号）。
        val pagesSeen = (rows.size + TdxCategory.PAGE_SIZE - 1) / TdxCategory.PAGE_SIZE
        if (rows.size < ALL_A_MIN_ROWS) {
            return@withContext Result.Err("全市场行不足（${rows.size} < $ALL_A_MIN_ROWS），无法据此做全市场筛选")
        }
        val orders = rows.filter { isStockRow(it) }.map { TdxOrder(it.market, it.code) }
        val now = System.currentTimeMillis()
        val keyNow = com.ceres.data.screen.SnapshotBank.sessionKeyFor(now)
        // ② finance：先看盘上那份还能不能用（报告期不变 → 不重拉，这是 Phase 3 的主要收益）
        val finDisk = runCatching { quantFinStore?.read() }.getOrNull()
        val reusable = finDisk?.takeIf {
            com.ceres.data.screen.QuantFinanceStore.isReusable(it.at, it.sessionKey, now)
        }
        val knownBysid = reusable?.bySecid ?: emptyMap()
        val knownHits = orders.count { "${it.market}.${it.code}" in knownBysid }
        val missing = orders.filter { "${it.market}.${it.code}" !in knownBysid }
        if (RuntimeLog.enabled) {
            RuntimeLog.event(
                kind = RuntimeLog.Kind.CACHE, api = "quant-finance",
                detail = "复用 ${knownHits} 只 · 补拉 ${missing.size} 只" +
                    (reusable?.let { "（盘上财务 ${it.sessionKey}）" } ?: "（无可用盘上财务）"),
                ms = 0, ok = true,
            )
        }
        // ②b 财务解耦（G-03）：行情已经完整到手（上面 ALL_A_MIN_ROWS 已过），财务这轮失败**不许**
        //     把整次量化判成失败（否则界面就是"行情成功但财务失败 → 整次失败/0 命中"）。
        //     分三种情况如实交代：
        //       · 盘上有可用旧财务 → 优先复用（标 stale），只补缺失；补拉失败也不丢旧盘
        //       · 无旧财务且补拉失败 → quote-only 快照（origin=net-partial, financeCoverage=0），
        //         不伪造 0、不整体 Err；界面据 coverage/financeNote 显示「财务未备齐」
        //       · 部分批次失败 → 保留已取到的，coverage n/m 如实写，同样 net-partial
        var financeFailed: String? = null
        val fresh: Map<String, TdxFinance> = if (missing.isEmpty()) {
            emptyMap()
        } else {
            val gotAndErr = runCatching { fetchFinanceAllResilient(missing, "quant.finance") }.getOrElse { e ->
                emptyMap<String, TdxFinance>() to ("全市场财务取数失败：" + (e.message ?: e.javaClass.simpleName))
            }
            financeFailed = gotAndErr.second
            gotAndErr.first
        }
        // 合并：**旧盘里已有的也并进来**，否则"只补缺项"的一轮会把完整盘缩成半份
        val fin: Map<String, TdxFinance> = if (knownBysid.isEmpty()) fresh else knownBysid + fresh
        val covered = orders.count { "${it.market}.${it.code}" in fin }
        val coverageStr = "$covered/${orders.size}"
        // 有旧盘财务被复用时：财务陈旧不是"整盘失败"，但必须标出来（stale）
        val financeStale = financeFailed != null && knownBysid.isNotEmpty()
        val partial = covered < orders.size || financeFailed != null
        val financeNote: String? = when {
            financeFailed == null -> null
            financeStale -> {
                val old = reusable
                (old?.let { "（场次 ${it.sessionKey} · " +
                    com.ceres.data.clock.MarketClock.hhmmOf(it.at) + "）" } ?: "") +
                    "本轮补拉失败：" + financeFailed
            }
            else -> "本轮财务取数失败：" + financeFailed
        }

        val quotes = rows.map { toQuote(it, fin["${it.market}.${it.code}"]) }
        val at = System.currentTimeMillis()
        val sessionKey = com.ceres.data.screen.SnapshotBank.sessionKeyFor(at)
        // ③ 落盘：quotes 每次覆盖（它必须是完整的全市场，否则上面已经 Err）；
        //    finance 只在"有内容"时写，且写的是**合并后**的集合（不许缩水）。
        //    半份/中途失败不覆盖完整盘：partial 时仍写，但把 coverage 标进 quotes 头，
        //    界面 note 会显示「部分覆盖 N/M」，旧盘的完整 coverage 不会因此丢（union 只增不减）。
        runCatching { quantStore?.write(quotes, at, sessionKey, coverageStr, pagesSeen) }
            .onFailure { RuntimeLog.warn("TDX", "量化快照写盘失败：${it.message}") }
        val finAt = reusable?.at ?: at
        val finKey = reusable?.sessionKey ?: sessionKey
        if (fin.isNotEmpty()) {
            runCatching { quantFinStore?.write(fin, finAt, finKey) }
                .onFailure { RuntimeLog.warn("TDX", "量化财务写盘失败：${it.message}") }
            // 流通股本同步到本地库轻表（派生矩阵 TURNOVER5 唯一来源；矩阵侧只认 LocalDb）。
            // 只写正股本；没拿到/为 0 的票不写 → 矩阵换手保持 null（不伪造 0）。
            runCatching {
                val fs = HashMap<String, Long>(fin.size)
                for ((secid, f) in fin) if (f.floatShare > 0L) fs[secid] = f.floatShare
                if (fs.isNotEmpty()) localDb?.writeFloatShares(fs)
            }.onFailure { RuntimeLog.warn("TDX", "流通股本落本地库失败：${it.message}") }
        }
        com.ceres.data.screen.SnapshotBank.put(quotes, at, sessionKey, coverageStr, pagesSeen)
        Result.Ok(
            FullQuantSnapshot(
                quotes, at, sessionKey,
                origin = if (partial) "net-partial" else "net",
                coverage = coverageStr,
                pages = pagesSeen,
                startedAt = startedAt,
                financeCoverage = covered,
                financeNote = financeNote,
                financeStale = financeStale,
            ),
        )
    }

    /** 这一行是不是 A 股个股（只有个股才配财务；ETF/指数/转债的 0x0010 不是"财务"）。 */
    private fun isStockRow(r: TdxCatRow): Boolean =
        (codeIndex[r.secid]?.kind ?: TdxKind.classify(r.market, r.code)) == TdxKind.STOCK

    /**
     * 全市场财务：按 `quoteBatch` 分批走 [fetchFinance]（5 分钟缓存命中则直接复用，不出网），
     * 每批把进度写进 `ScanProgress`（阶段名「全市场财务」，单位「批」）——量化页进度条读的是它
     * （`QuantProgressStrip` 在无 `QuantLive` 阶段时回落 `ScanProgress`，所以这里一开跑界面就有进度）。
     */
    private suspend fun fetchFinanceAll(
        orders: List<TdxOrder>,
        progressOwner: String = "quant.finance",
    ): Map<String, TdxFinance> {
        val (got, err) = fetchFinanceAllResilient(orders, progressOwner)
        if (err != null && got.isEmpty()) throw IllegalStateException(err)
        return got
    }

    /**
     * 全市场财务的**容错版**（G-03）：单批失败不再把已取到的批次全部丢掉，
     * 返回 `(已取到的财务, 失败说明?)`。
     *
     * 为什么：以前某批 `link.request` 抛一次，整轮 `fetchFinanceAll` 抛出去 → `quantSnapshotNetwork`
     * 整体 Err → 行情已经成功也一起判失败。现在保留已取到的票，缺口的票进入 coverage n/m 与
     * `financeNote`，由界面说「财务未备齐/部分覆盖」而不是把整次量化失败或伪装成 0 命中。
     */
    private suspend fun fetchFinanceAllResilient(
        orders: List<TdxOrder>,
        progressOwner: String = "quant.finance",
    ): Pair<Map<String, TdxFinance>, String?> {
        if (orders.isEmpty()) return emptyMap<String, TdxFinance>() to null
        val out = HashMap<String, TdxFinance>(orders.size * 2)
        val batches = (orders.size + quoteBatch - 1) / quoteBatch
        var failedBatches = 0
        var firstErr: String? = null
        com.ceres.data.perf.ScanProgress.start(progressOwner, "全市场财务", batches, "批")
        try {
            var done = 0
            for (chunk in orders.chunked(quoteBatch)) {
                runCatching { fetchFinance(chunk) }
                    .onSuccess { list -> for (f in list) out["${f.market}.${f.code}"] = f }
                    .onFailure { e ->
                        failedBatches++
                        if (firstErr == null) firstErr = e.message ?: e.javaClass.simpleName
                    }
                com.ceres.data.perf.ScanProgress.step(progressOwner, ++done)
            }
        } finally {
            com.ceres.data.perf.ScanProgress.clear(progressOwner)
        }
        val err = if (failedBatches > 0) {
            "财务有 $failedBatches/$batches 批失败：" + (firstErr ?: "未知原因")
        } else null
        return out to err
    }

    /**
     * 这一场的数据什么时候"定型"，返回 `at -> 可用否` 的判据；返回 null = 现在不该读盘。
     *
     * 三段的界线与 A 股的实际作息对齐：
     * · 低于 09:15（还没竞价）→ 数据是上一场收盘，只要 sessionKey 对就行；
     * · 09:15–15:00（竞价/连续竞价/午休）→ 只有上午收盘与午休之间那份能复用，
     *   但午休很短、且午休时快照还热（内存 TTL 就够），所以这段**不读盘**；
     * · ≥15:05（收盘结算基本定）→ 只认 `at >= 15:00` 写的那份，盘中 14:00 扫的那份缺一小时，不认。
     */
    private fun scanDiskUsableAt(sessionKey: String): ((Long) -> Boolean)? {
        val c = runCatching { MarketClock.now() }.getOrNull() ?: return null
        // 该场末次收盘时刻（A 股 15:00）在本场次交易日那天
        val closeMinute = 15 * 60
        return when {
            !c.isTradeDay -> { _ -> true }
            c.minutes < 9 * 60 + 15 -> { _ -> true }
            c.minutes >= 15 * 60 + 5 -> { at ->
                // 用"当日 15:00"的毫秒边界比较，避免把 14:59 的快照当收盘数
                val closeAt = runCatching {
                    MarketClock.at(c.date, closeMinute).epochMillis
                }.getOrNull()
                closeAt == null || at >= closeAt
            }
            else -> null
        }
    }

    /**
     * 给候选补财务（换手/PE/PB/市值），再判**必须财务**的三类条件。
     *
     * 财务按 [quoteBatch] 一批、带 [FINANCE_CACHE_MS] 缓存；只对候选取，不碰全市场。
     * 取不到财务的票：估值字段保持 0（界面显示「—」），市值/PE/换手条件按**不满足**处理
     * —— 这三类条件必须财务才算得出来，缺了就当不成立比悄悄放行诚实。
     */
    private suspend fun fillFinanceForCandidates(candidates: List<Quote>, f: ScreenFilter): List<Quote> {
        if (!f.needsFinance) return candidates
        val orders = candidates.mapNotNull { q ->
            val m = q.secid.substringBefore('.').toIntOrNull() ?: return@mapNotNull null
            TdxOrder(m, q.code)
        }
        val fin = runCatching { fetchFinance(orders) }
            .onFailure { RuntimeLog.warn("TDX", "筛选补财务失败，估值类条件按不满足处理：${it.message}") }
            .getOrDefault(emptyList())
            .associateBy { "${it.market}.${it.code}" }
        val bySecid = candidates.associateBy { it.secid }
        val out = ArrayList<Quote>(candidates.size)
        for (o in orders) {
            val q = bySecid["${if (o.market == TdxMarket.SH) 1 else 0}.${o.code}"] ?: continue
            val f2 = fin["${o.market}.${o.code}"]
            // 用快照价 + 财务重算 PE/PB/市值/换手（与 toQuote 同一实现，不另写一套）
            val price = q.price
            val stock = true
            val turnover = if (stock && f2 != null) Units.turnoverPct(q.volume, f2.floatShare.toDouble()) else 0.0
            val pe = f2?.pe(price) ?: 0.0
            val pb = f2?.pb(price) ?: 0.0
            val mcap = f2?.totalCap(price) ?: 0.0
            val fcap = f2?.floatCap(price) ?: 0.0
            val q2 = q.copy(turnover = turnover, pe = pe, pb = pb, marketCap = mcap, floatCap = fcap)
            var ok = true
            if (f.minTurnover != null && turnover < f.minTurnover) ok = false
            if (f.maxTurnover != null && turnover > f.maxTurnover) ok = false
            if (f.minPe != null && (pe <= 0.0 || pe < f.minPe)) ok = false
            if (f.maxPe != null && (pe <= 0.0 || pe > f.maxPe)) ok = false
            if (f.minMarketCap != null && mcap < f.minMarketCap) ok = false
            if (f.maxMarketCap != null && mcap > f.maxMarketCap) ok = false
            if (ok) out += q2
        }
        return out
    }

    /**
     * 旧实现：沿一个"硬边界"翻页把候选缩到几百只（现在只作全扫失败时的兜底）。
     *
     * 为什么不是"取固定 N 行 + 客户端过滤"（2026-11-23 实测四种错法）：
     *  · 按涨幅降序取 500 行 → 「超跌反弹（−9.5%~−3%）」命中 **0**（跌幅股一只都进不来）；
     *  · 每轴只取 125 行 → 「放量突破（+3~+9.5%）」从 36 掉到 **0**（目标行落在第 126~250 行）；
     *  · 一律按成交额取 → 「低估值蓝筹」全来自高成交股，PE 更低的冷门股没进样本；
     *  · 「涨停回踩（+0.5~+6%）」夹在涨停与微涨之间，谁取前 N 行都够不着。
     *
     * 轴的选择顺序（见 [screenAxis]）；翻页上限 [SCREEN_MAX_PAGES]。到顶就在 [lastScreenDiag]
     * 与日志里写明"取样被截断（非全市场）"，**不假装扫了全市场**。
     */
    private suspend fun screenCandidatesByAxis(f: ScreenFilter): List<Quote> {
        val axis = screenAxis(f)
        val acc = LinkedHashMap<String, Quote>(1024)
        // 页数预算：兜底轴只取 3 页；其余按 [SCREEN_MAX_PAGES]
        val pageBudget = if (axis.pageOverride > 0) minOf(axis.pageOverride, SCREEN_MAX_PAGES) else SCREEN_MAX_PAGES
        // 早停只在**没有硬边界**的兜底轴上生效。
        //
        // 2026-12-02 修：原来无条件早停（命中 ≥5×limit 就停），实测 `small-cap`
        // （市值 20~150 亿 + 换手>3%）翻到手头刚够 300 只就停，界面写「已扫到足够候选后停止（非全市场）」
        // —— 而它所沿的"总市值升序"轴本来有个硬边界（越过 150 亿就确定没票了），再翻几页就能
        // 给出**精确结果**。硬边界轴翻页是"翻到界就停"，代价本来就有限；把早停强加给它，

        //
        // 只有兜底轴（无任何界，只能按成交额一路翻）才需要早停：那种轴翻满 40 页也到不了任何边界。
        val earlyStopHits = if (axis.bound.isNaN()) (f.limit.coerceAtLeast(20)) * 5 else Int.MAX_VALUE
        // 代码表先装好：并行翻页时 4 条连接都要用它换算 decimal，冷启下并发触发 loadCodes 会各自拉 33 页
        namesFor(emptyList())
        for (m in listOf(TdxMarket.SZ, TdxMarket.SH)) loadCodes(m)

        var page = 0
        var stop = "未翻页"
        var truncated = false
        while (page < pageBudget) {
            // 一批 4 页并发（每页一条连接、各发各的 0x054B + 0x0010）
            val batch = (page until minOf(page + screenWorkers, pageBudget)).toList()
            val pages = coroutineScope {
                batch.mapIndexed { i, p -> async(io) { p to screenPage(screenLink(i), axis, p) } }.awaitAll()
            }
            var broke = false
            for ((p, quotes) in pages) {
                if (quotes.isEmpty()) { stop = "服务端回空页"; page = maxOf(page, p + 1); broke = true; break }
                // 翻页期间排序基准会变（盘中成交额/涨幅都在动），同一只票可能在两页里都出现 → 用 secid 去重
                quotes.forEach { acc.putIfAbsent(it.secid, it) }
                val last = quotes.lastOrNull()
                if (last != null && axis.crossed(axis.read(last))) {
                    stop = axis.label + " 第 " + (p + 1) + " 页越过边界（" + axis.read(last).fmtEdges() + "）"
                    page = p + 1
                    broke = true
                    break
                }
                if (quotes.size < TdxCategory.PAGE_SIZE) { stop = "最后一页不足 80 只"; page = p + 1; broke = true; break }
                page = p + 1
            }
            if (broke) break
            if (screenApply(acc.values.toList(), f).size >= earlyStopHits) {
                stop = "命中已达 5×limit=" + earlyStopHits + "，提前停止取样"
                break
            }
        }
        if (page >= pageBudget && stop == "未翻页") stop = "到翻页上限 " + pageBudget + " 页"
        if (page >= pageBudget && !stop.contains("越过边界") && !stop.contains("不足") && !stop.contains("提前停止")) truncated = true
        if (truncated) {
            stop += "，取样被截断（非全市场）"
            RuntimeLog.warn("TDX", "screen 取样截断：轴=" + axis.label + " 到 " + pageBudget + " 页上限，样本 " + acc.size + " 只")
        }
        val hits = screenApply(acc.values.toList(), f)
        // `scannedFull` 的语义是「**结果有没有被截断**」，不是「扫了多少只」：
        //  · 沿轴翻到"越过边界"⇒ 排序轴之外的票确定不满足这个条件 ⇒ **结果完整**（full=true），
        //    但它不是"扫过全市场"，所以 `lastScreenScanned` 如实写样本行数；
        //  · 翻到页数上限 / 早停 / 最后一页不足 ⇒ 后面还有没看过的票 ⇒ full=false。
        // 2026-12-02 修：原来这条路径**从不写** `lastScreenFull`，于是沿用上一次全扫留下的 true，
        // 实测出现 `n=470 full=true note=已扫到足够候选后停止（非全市场）` 这种自相矛盾的组合。
        lastScreenFull = !truncated && stop.contains("越过边界")
        lastScreenScanned = acc.size
        lastScreenDiag = "mode=axis axis=" + axis.label + " pages=" + page + " sample=" + acc.size +
            " hits=" + hits.size + " truncated=" + truncated + " full=" + lastScreenFull
        lastScreenNote = when {
            truncated -> "取样被截断（非全市场），命中可能不全"
            stop.contains("提前停止") -> "已扫到足够候选后停止（非全市场）"
            // 越过边界 = 结果完整，但确实没扫全市场，要说清是怎么做到的
            lastScreenFull -> "按「" + axis.label + "」翻到边界后停止（该条件下结果完整）"
            else -> "这次只扫到 " + acc.size + " 只，命中可能不全"
        }
        if (RuntimeLog.enabled) {
            RuntimeLog.event(
                kind = RuntimeLog.Kind.TDX,
                api = "screen",
                detail = lastScreenDiag + " · " + stop,
                ms = 0,
            )
        }
        // **不在这里 take(limit)**：UI 是 `sortByKey(rows, sort).take(limit)`，排序权在它手里。
        // 若这里按取样轴切 300 只，而策略的 SortKey 方向恰好相反（如「市值下沉」按市值升序取小票，
        // 取样轴却是市值升序 —— 方向一致没事；但「涨停回踩」按成交额降序、取样轴是涨幅降序就相反），
        // 切掉的那 300 只里可能正好包含 UI 想要的极端值。候选全是内存对象，多留几百只不花钱。
        return if (hits.size > SCREEN_HITS_MAX) {
            RuntimeLog.warn("TDX", "screen 命中 " + hits.size + " 只超过 " + SCREEN_HITS_MAX + " 只，已截断")
            hits.take(SCREEN_HITS_MAX)
        } else {
            hits
        }
    }


    @Volatile
    var lastScreenDiag: String = ""
        private set

    /**
     * 这一次 [screenCandidates] 到底扫了多少只（0 = 没扫）。
     *
     * 与 `scannedFull` 配对：全扫路径写 `scannedFull = lastScreenScanned >= 全市场家数门槛`。
     * 门槛用 [ALL_A_MIN_ROWS]，不是"页数"——服务端少给几页时页数看不出来，行数看得出来。
     */
    @Volatile
    var lastScreenScanned: Int = 0
        private set

    /**
     * 上次 [screenCandidates] 是否扫全了全市场。
     *
     * 判据：**真的走全扫路径** 且 扫到的行数 ≥ [ALL_A_MIN_ROWS]。
     * 沿轴取样的兜底路径恒为 false（它的样本永远只有几百只）。
     */
    @Volatile
    var lastScreenFull: Boolean = false
        private set

    /**
     * 选取样轴。每根轴自带"越界判据"，`crossed()` 为真就停止翻页。
     *
     * 注意 `0x054B` 的行里**没有市值与换手**（56 字节尾部只有涨速/量比/委比等，逐字段核过
     * AxData 的 `_parse_category_quote_tail`：`<Hhhfh10sff24sH`），所以按市值/换手切的时候
     * 边界值要靠这一页刚取的财务算 —— 因此这些轴的每页成本是 2 次请求（与成交额轴一样，反正
     * 候选最终都要财务去过滤）。服务端排序本身仍然可靠，只是"翻到什么时候停"由本地判。
     */
    /**
     * 带口径说明的条件筛选（见 [com.ceres.data.ScreenResult]）。
     *
     * 复用 [screenCandidates]：候选怎么取、命中怎么过滤只有一份实现，
     * 这里只负责把"这次扫到哪儿"翻成一句人话（[lastScreenNote]），术语留在 [lastScreenDiag]。
     */
    suspend fun screenEx(f: ScreenFilter): Result<ScreenResult> =
        when (val r = screenCandidates(f)) {
            // `scannedFull` 的判据是**这次真的扫完了全市场**，由 `screenCandidates` 写进 `lastScreenFull`。
            // 不再拿 `lastScreenNote == null` 反推（2026-11-28 那次教训）：note 是给人看的话，
            // 它的 null 同时可能是"扫全了"和"没什么要说的"；而 `screenCandidates` 走的是全扫路径时
            // 也可能有话要说（如"财务没取到，估值条件未参与"），反推会把它误判成取样。
            is Result.Ok -> Result.Ok(
                ScreenResult(
                    // 出口兜底补名（2026-12-16）：`toQuote` 的名字来自 `codeIndex`，而 `codeIndex` 只在
                    // `namesFor` → `loadCodes(market)` 之后才有值；代码表读盘失败 / 首次拉表失败时，
                    // 整批行会退化成裸代码（出图实测 300461、300652 没有名字，同页 603080 有）。
                    // 名字是**展示必需品**，不是可选字段：在结果离开仓库前统一补一次，补不到就记账（不猜）。
                    quotes = ensureNames(r.value),
                    note = lastScreenNote,
                    // 2026-12-04 补：`scanned` 一直没赋值，界面拿不到扫描面，
                    // 只能靠 `scannedFull` 一个布尔猜"全不全"。（`unscanned` 2026-12-19 已删：

                    scanned = lastScreenScanned,
                    scannedFull = lastScreenFull,
                    scanNote = lastScreenDiag.takeIf { it.isNotBlank() },
                ),
            )
            is Result.Err -> r
        }

    /**
     * 取样的一页 = 一次 `0x054B` + 一次 `0x0010`（只取这一页 80 只的财务）。
     *
     * 0x054B 的行里**没有**市值/换手/PE（56 字节尾部是涨速、2 分钟金额、委托比之类），
     * 所以按市值/换手切边界时必须本页现取财务；不取就永远判不出边界，只能傻翻到页数上限。
     */
    private suspend fun screenPage(link: TdxClient, axis: ScreenAxis, page: Int): List<Quote> {
        val rows = catPage(TdxCategory.ALL_A, axis.sort, page * TdxCategory.PAGE_SIZE, TdxCategory.PAGE_SIZE, axis.ascending, link)
        if (rows.isEmpty()) return emptyList()
        val orders = rows.map { TdxOrder(it.market, it.code) }
        namesFor(orders)
        val fin = runCatching { fetchFinance(orders, link) }
            .onFailure { RuntimeLog.warn("TDX", "筛选取财务失败，换手/PE/市值按 0 处理（UI 显示 —）：${it.message}") }
            .getOrDefault(emptyList())
            .associateBy { "${it.market}.${it.code}" }
        return rows.map { toQuote(it, fin["${it.market}.${it.code}"]) }
    }

    private fun screenAxis(f: ScreenFilter): ScreenAxis {
        // 市值是**双边区间**（如 20~150 亿）时，先从最小市值那头往上翻，翻过 150 亿就停 ——
        // 这是切得最干净的一种：实测「市值下沉小盘」按成交额翻 35 页/10.6s，按市值升序只要 4 页/1.2s
        // （成交额 1 亿的下界太软，全市场 2800 只都过；市值 150 亿的上界很硬，一只大票就到底）。
        // **先挑"最稀有"的那个界**，不是"第一个出现的条件"。
        //
        // 翻页成本由"还要翻多少页才越过界"决定，而越界页数由这个界在市场上的**稀有度**决定：
        //  · 换手>3% 的票在全市场只占一成多，按换手降序翻 10 页就到底 —— 便宜；
        //  · 市值≤150 亿 的票占七成（A 股 3800+ 只低于 150 亿），按市值升序要翻近 50 页 —— 贵。
        // 2026-12-02 实测正是这个差别：`small-cap`（换手>3% + 市值 20~150 亿 + 成交额>1亿）
        // 按市值轴翻满 40 页仍未越界被截断，而它的换手界其实几页就能切完。
        // 所以阈值型的高换手（≥2%）优先用换手轴；其余再按市值/涨幅/成交额。
        if (f.minTurnover != null && f.minTurnover >= 2.0) {
            return ScreenAxis("换手降序", TdxCategory.SORT_TURNOVER, false) { it.turnover }
                .bound(f.minTurnover, false)
        }
        // 市值双边区间先切（上界硬）：实测「市值 20~150 亿 + 换手>3% + 成交额>1亿」
        // 按成交额翻 40 页仍大量落在 150 亿以下（A 股 3800+ 只市值低于 150 亿），
        // 而按市值升序翻到 150 亿就停 —— 前者是"翻到上限仍没越过"，后者是"翻到边界即精确"。
        // 2026-12-02 修：这两条的顺序原来是"成交额在前"，于是 `small-cap` 永远走成交额轴、
        // 永远截断，界面写「取样被截断（非全市场）」。成交额只是软下界，不该抢在硬上界前面。
        if (f.minMarketCap != null && f.maxMarketCap != null) {
            return ScreenAxis("总市值升序", TdxCategory.SORT_TOTAL_CAP, true) { it.marketCap }
                .bound(f.maxMarketCap, true)
        }
        // 只有上界市值（只要小盘）：同样按市值升序切上界
        if (f.maxMarketCap != null && f.minMarketCap == null) {
            return ScreenAxis("总市值升序", TdxCategory.SORT_TOTAL_CAP, true) { it.marketCap }
                .bound(f.maxMarketCap, true)
        }
        f.minAmount?.let { lo ->
            return ScreenAxis("成交额降序", TdxCategory.SORT_AMOUNT, false) { it.amount }.bound(lo, false)
        }
        val lo = f.minPct
        val hi = f.maxPct
        // 只要上界是"跌着"的（<=0），就从最跌的开始往上翻 —— 不必要求同时给了下界。
        // 之前写成 `lo != null && hi != null && hi <= 0`，于是「超跌反弹」这种只给 maxPct 的预设
        // 直接掉进兜底轴（成交额降序扫 3 页 240 只），盘中实测只捞到 17 只且 truncated=true，
        // 而真实命中远多于 17（涨幅升序翻到 > -3% 就停，一般 2~3 页）。2026-11-24 live 对拍发现。
        if (hi != null && hi <= 0.0) {
            return ScreenAxis("涨幅升序", TdxCategory.SORT_CHANGE_PCT, true) { it.pct }.bound(hi, true)
        }
        if (lo != null && lo >= 0.0) {
            return ScreenAxis("涨幅降序", TdxCategory.SORT_CHANGE_PCT, false) { it.pct }.bound(lo, false)
        }
        f.minMarketCap?.let { c ->
            return ScreenAxis("总市值降序", TdxCategory.SORT_TOTAL_CAP, false) { it.marketCap }.bound(c, false)
        }
        f.maxMarketCap?.let { c ->
            return ScreenAxis("总市值升序", TdxCategory.SORT_TOTAL_CAP, true) { it.marketCap }.bound(c, true)
        }
        f.minTurnover?.let { t ->
            return ScreenAxis("换手降序", TdxCategory.SORT_TURNOVER, false) { it.turnover }.bound(t, false)
        }
        // 什么界都没有（"自定义"全不勾）：只能按成交额取几页兜底，并在 diag 里说清这是抽样
        return ScreenAxis("成交额降序(兜底)", TdxCategory.SORT_AMOUNT, false) { it.amount }
            .also { it.pageOverride = SCREEN_FALLBACK_PAGES }
    }

    /** 一根取样轴：怎么排、读哪一列、翻到什么时候停。`bound = NaN` 表示不靠边界切（兜底轴）。 */
    private class ScreenAxis(
        val label: String,
        val sort: Int,
        val ascending: Boolean,
        val read: (Quote) -> Double,
    ) {
        var bound: Double = Double.NaN
        var boundUp: Boolean = false
        var pageOverride: Int = 0

        fun bound(v: Double, up: Boolean): ScreenAxis = also { bound = v; boundUp = up }

        /** 升序轴翻到 > 上界即越界；降序轴翻到 < 下界即越界。 */
        fun crossed(last: Double): Boolean = when {
            last.isNaN() || bound.isNaN() -> false
            boundUp -> last > bound
            else -> last < bound
        }
    }

    private fun Double.fmtEdges(): String = if (isNaN()) "-" else "%.2f".format(this)

    /**
     * 本地套条件 + 排序（口径与 `EastmoneyRepository.applyFilter` 完全一致，避免两条腿筛出不同的票）。
     *
     * 排序跟着**筛选主字段**走，不能一律按成交额：`take()` 发生在调用方，若这里按成交额排，
     * 「PE 最低的 60 只」就变成了「成交额最大的 60 只里 PE 达标的几只」。
     */
    private fun screenApply(source: List<Quote>, f: ScreenFilter): List<Quote> {
        val out = ArrayList<Quote>(source.size)
        for (q in source) {
            if (!com.ceres.data.screen.LocalScreen.accepts(q, f.suspended)) continue
            // 只留沪深（market 0/1）：`QuantFilter.isTradableStock()` 就是这么判的，
            // 北交所（market 2）在 UI 口径里不是"可交易 A 股"。这里同口径收口，否则候选里会混进

            val head = q.secid.substringBefore('.')
            if (head != "0" && head != "1") continue
            if (q.code.length != 6) continue
            if (q.code.startsWith("39")) continue                        // 深证成指/创业板指
            if (q.code.startsWith("5") || q.code.startsWith("15") || q.code.startsWith("16")) continue // ETF/LOF
            if (com.ceres.data.units.Units.isCnIndex(q.secid)) continue   // 全部 A 股指数（原只排 1.000001）
            if (f.minPct != null && q.pct < f.minPct) continue
            if (f.maxPct != null && q.pct > f.maxPct) continue
            if (f.minTurnover != null && q.turnover < f.minTurnover) continue
            if (f.maxTurnover != null && q.turnover > f.maxTurnover) continue
            // PE 条件存在时排除亏损股（pe<=0）：A 股软件里「PE 0~15」从不含亏损股
            if (f.minPe != null && (q.pe <= 0.0 || q.pe < f.minPe)) continue
            if (f.maxPe != null && (q.pe <= 0.0 || q.pe > f.maxPe)) continue
            if (f.minMarketCap != null && q.marketCap < f.minMarketCap) continue
            if (f.maxMarketCap != null && q.marketCap > f.maxMarketCap) continue
            if (f.minAmount != null && q.amount < f.minAmount) continue
            out += q
        }
        return when {
            f.minPe != null || f.maxPe != null -> out.sortedWith(compareBy({ it.pe <= 0.0 }, { it.pe }))
            f.maxPct != null && f.maxPct <= 0.0 -> out.sortedBy { it.pct }
            f.minPct != null && f.minPct >= 0.0 -> out.sortedByDescending { it.pct }
            f.minTurnover != null -> out.sortedByDescending { it.turnover }
            f.maxMarketCap != null && f.minMarketCap == null -> out.sortedBy { it.marketCap }
            f.minMarketCap != null -> out.sortedByDescending { it.marketCap }
            else -> out.sortedByDescending { it.amount }
        }
    }

    /** 发一次 0x054B 并解析。decimal 走代码表（板块/ETF 是 3 位，A 股 2 位）。 */
    private suspend fun catPage(
        category: Int,
        sortType: Int,
        start: Int,
        count: Int,
        ascending: Boolean,
        link: TdxClient = client,
    ): List<TdxCatRow> {
        val payload = link.request(
            TdxCommand.CATEGORY_QUOTES,
            TdxCategory.body(category, sortType, start, count, ascending),
        ) { it }
        return TdxCategory.parse(payload) { code -> decimalOfCode(code) }
    }

    /** 全市场 A 股扫描（多连接并行）。返回顺序无保证，调用方只做统计或自己排。 */
    private suspend fun scanAllA(
        workers: Int,
        progressOwner: String = "tdx.scan",
    ): List<TdxCatRow> = withContext(io) {
        val w = workers.coerceIn(1, 8)
        val pages = (0 until 70).toList() // 5584 只 / 80 ≈ 70 页；扫到短页会提前 break

        // 而这里恰好知道计划 70 页、每拿一页就是 1/70。用完必须 clear，否则界面会一直显示"扫描中"。
        val donePages = java.util.concurrent.atomic.AtomicInteger(0)
        com.ceres.data.perf.ScanProgress.start(progressOwner, "全市场快照", pages.size)
        try {
        if (w == 1) {
            val acc = ArrayList<TdxCatRow>(6000)
            for (i in pages) {
                val page = catPage(TdxCategory.ALL_A, TdxCategory.SORT_CODE, i * TdxCategory.PAGE_SIZE, TdxCategory.PAGE_SIZE, true)
                acc += page
                com.ceres.data.perf.ScanProgress.step(progressOwner, donePages.incrementAndGet())
                if (page.size < TdxCategory.PAGE_SIZE) break
            }
            return@withContext acc
        }
        // 每条连接扫一个子序列（第 w 条扫 w, w+4, w+8…），互不重叠
        val pool = java.util.concurrent.Executors.newFixedThreadPool(w)
        try {
            val futures = (0 until w).map { k ->
                pool.submit(java.util.concurrent.Callable {
                    val worker = TdxClient(TdxServers.DEFAULT, timeoutMs = 3000)
                    val acc = ArrayList<TdxCatRow>(1600)
                    try {
                        var i = k
                        while (i < 70) {
                            val payload = worker.request(
                                TdxCommand.CATEGORY_QUOTES,
                                TdxCategory.body(
                                    TdxCategory.ALL_A, TdxCategory.SORT_CODE,
                                    i * TdxCategory.PAGE_SIZE, TdxCategory.PAGE_SIZE, true,
                                ),
                            ) { it }
                            val page = TdxCategory.parse(payload) { _ -> 2 } // A 股 decimal=2，省掉查表
                            acc += page
                            com.ceres.data.perf.ScanProgress.step(progressOwner, donePages.incrementAndGet())
                            if (page.size < TdxCategory.PAGE_SIZE) break
                            i += w
                        }
                    } finally {
                        worker.close()
                    }
                    acc
                })
            }
            val out = ArrayList<TdxCatRow>(6000)
            futures.forEach { out += it.get() }
            out
        } finally {
            pool.shutdown()
        }
        } finally {
            // 只清自己那一槽：别人的扫描（财务批次/榜单取样）还在跑时必须留着（Phase 3）
            com.ceres.data.perf.ScanProgress.clear(progressOwner)
        }
    }

    /** 可转债清单（沪深两市，按前缀识别）。 */
    suspend fun bonds(): Result<List<TdxCode>> = ioCall("bonds") {
        listOf(TdxMarket.SZ, TdxMarket.SH).flatMap { loadCodes(it) }.filter { it.kind == TdxKind.BOND }
    }

    /** 逐笔成交（当日）。 */
    suspend fun trades(secid: String, count: Int = 60): Result<List<TdxTrade>> = ioCall("trades") {
        val order = requireOrder(secid)
        namesFor(listOf(order))
        requireKnown(listOf(order))
        client.request(
            TdxCommand.TODAY_TRADES,
            TdxBodies.todayTrades(order.market, order.code, 0, count.coerceIn(1, 1800)),
        ) { TdxParsers.parseTrades(it, 2, decimalFor(order)) }
    }

    /**
     * 当日**全天**逐笔（`0x0FC5` 翻页版）：一次调用把 09:25~15:00 的全部成交拿回来。
     *
     * 为什么不能只用 [trades]：服务端单页硬上限 **1800 笔**（要 3000 也只回 1800），
     * 实测 600519 一个交易日 4459 笔 → 只取一页会漏掉 60% 的成交，
     * 算出来的资金流虽然看着像样（分档比值自洽）但**成交额只有快照的 29%**，
     * 用它对账会得出"主力净流出 2 亿"而真实是"净流出 8 亿"这种量级错误。
     *
     * 翻页语义（实测）：`start` 是从**最新往回数**的绝对偏移，页与页不重叠；
     * 页内是「旧→新」。所以拼装时把后面的页放前面。
     *
     * 成本（24 只 × 3 页，4 连接）：约 0.9~1.0 秒；单只 3 页约 160~370ms。
     *
     * @param maxPages 翻页上限，默认 6（6×1800=10800 笔），够覆盖 A 股最活跃的票。
     */
    suspend fun tradesFullDay(secid: String, maxPages: Int = 6, link: TdxClient = client): Result<List<TdxTrade>> =
        ioCall("trades-day") {
            val order = requireOrder(secid)
            namesFor(listOf(order))
            requireKnown(listOf(order))
            val decimal = decimalFor(order)
            val pages = ArrayList<List<TdxTrade>>()
            var offset = 0
            while (pages.size < maxPages) {
                val page = link.request(
                    TdxCommand.TODAY_TRADES,
                    TdxBodies.todayTrades(order.market, order.code, offset, TRADE_PAGE_MAX),
                ) { TdxParsers.parseTrades(it, 2, decimal) }
                if (page.isEmpty()) break
                pages += page
                offset += page.size
                // 没给满就说明更早的没有了（开盘那一段）
                if (page.size < TRADE_PAGE_MAX) break
            }
            if (RuntimeLog.enabled && pages.size > 1) {
                RuntimeLog.event(
                    kind = RuntimeLog.Kind.TDX,
                    api = "trades-day",
                    detail = "$secid ${pages.size} 页 ${pages.sumOf { it.size }} 笔",
                    ms = 0,
                    ok = true,
                )
            }
            pages.asReversed().flatten()
        }

    /**
     * 全天逐笔 + 四档汇总 —— **资金流口径的唯一实现**，[capital] 与 [flowSnapshot] 都只走这里。
     *
     * 为什么必须合成一个函数：两处各写一遍时，"逐笔合计怎么算"会悄悄分叉。
     * 实测过的分叉代价：`capital()` 只取一页 1800 笔（覆盖 29% 成交额）而 `flowSnapshot()` 翻页，
     * 同一个票同一时刻，资金流卡片说净流出 2 亿、短线档说 8 亿，两个数都"自洽"。
     *
     * 单位的坑写在这里，改的人只要看这一个地方：
     * - **每笔金额 = 价 × 量 × 每手股数**。A 股/ETF 每手 100 股，**可转债每手 10 张**，
     *   所以 [TdxTrade.amount] 不能写死 `×100`（写死会让转债金额放大 10 倍，
     *   而 `mainPct` 分子分母同乘 10 仍然正确，静态检查完全看不出来）；
     * - 分档阈值见 [TdxFlow.SUPER_AMOUNT] / [TdxFlow.LARGE_AMOUNT] / [TdxFlow.MID_AMOUNT]，单位元；
     * - 中性单（status=2，含收盘竞价）与盘后单（status=5）**不计入任何一个档位**，
     *   否则收盘那一笔（常是全天最大单）会决定净流入的正负。
     *
     * @param maxPages 翻页上限。资金流卡片用 3 页（5400 笔）够覆盖 A 股最活跃的票；
     *   短线档用 6 页，因为 [TdxFlow.flow5m] 需要拿到尾盘连续几笔。
     */
    private suspend fun dayTrades(secid: String, maxPages: Int, link: TdxClient = client): DayTrades {
        val trades = when (val r = tradesFullDay(secid, maxPages, link)) {
            is Result.Ok -> r.value
            // 不用 `as?`：Result 以后新增分支会静默变成 null，且强转会丢掉
            // "代码表无此标的" 这类**可操作**的原因，只剩一句"逐笔为空"。
            is Result.Err -> throw IllegalStateException(r.message)
        }
        return DayTrades(trades, TdxFlow.buckets(trades))
    }

    /** [dayTrades] 的返回：逐笔原文 + 四档汇总（flow5m 那类"按分钟窗口"的另算，见 [TdxFlow.snapshot]）。 */
    private class DayTrades(val trades: List<TdxTrade>, val buckets: TdxFlow.Buckets)

    /**
     * 资金快照（短线档六个数）：内部就是"全天逐笔 + [TdxFlow.snapshot]"。
     *
     * 单独给一个方法而不是让 datascout 自己拼：翻页、小数位、白名单三条闸门都在这一层，
     * 上层拿到的就是纯数字，不需要知道 TDX 的坑。
     */
    suspend fun flowSnapshot(secid: String): Result<com.ceres.data.FlowSnapshot> = ioCall("flow") {
        // datascout 为解锁编译临时写过 `(… as? Result.Ok)?.value`；这里收回正常写法，
        // 强转会在 Result 增加分支（如 Cancelled）时静默变成 null，报错文案也会退化成"逐笔为空"。
        // 与 capital() 走**同一个**取数+汇总入口（dayTrades），保证两条腿的"逐笔合计"永远一致。
        val trades = dayTrades(secid, TRADE_PAGES_FLOW, flowLink()).trades
        // 同 capital()：0 笔逐笔算出来的 mainPct=0 / flow5m=0 是"没有数据"，不是"资金打平"。
        // 短线档拿它去判断"主力在不在"会直接判错（0 会被读成"没动作"）。
        if (trades.isEmpty()) {
            throw TdxUnavailableException(
                "今天还没有成交（TDX 逐笔 0 笔，09:15 集合竞价后再来）",
                TdxUnavailableReason.NO_SESSION_DATA,
            )
        }
        val s = TdxFlow.snapshot(trades)
        // 日内一致性自检：硬约束被违反说明翻页/锚点错了，**宁可 Err 也不给可疑数字**
        // （少翻几页时四档净额之和仍然自洽、mainPct 也在合理区间，静态完全看不出来）。
        TdxFlow.violation(s)?.let { throw IllegalStateException("逐笔自检失败：$it") }
        if (kotlin.math.abs(s.flow5m) > kotlin.math.abs(s.mainNet) + 1.0 &&
            !TdxFlow.STRICT_WEAK_FLOW_VS_MAIN && RuntimeLog.enabled
        ) {
            // 弱约束（口径观察，不是物理约束）：早盘流出 10 亿、尾盘流入 9 亿时全天净额只剩 −1 亿，

            RuntimeLog.warn(
                "TDX",
                "flow5m 绝对值大于全天主力净额（${s.flow5m} vs ${s.mainNet}），" +
                    "符合口径但值得留意：${TdxFlow.WEAK_FLOW_VS_MAIN}",
            )
        }
        // 映射成契约类型（`Model.kt` 的 FlowSnapshot）：ui 不许引 `data/tdx/**`，
        // 表示差异（分钟数 Int → 契约要的 "HHmm"）就在这一层吃掉。
        com.ceres.data.FlowSnapshot(
            secid = secid,
            mainPct = s.mainPct,
            superNet = s.superNet,
            mainNet = s.mainNet,
            flow5m = s.flow5m,
            buyRatio = s.buyRatio,
            superRatio = s.superRatio,
            buyRatioByLots = s.buyRatioByLots,
            trades = s.trades,
            // 契约要"给 UI 标注数据到几点"。取**当日正常时段**的最后一笔（含收盘竞价的中性单、
            // 不含盘后固定价格交易）：实测 600519 若按"有方向"取是 14:56（收盘竞价那笔是中性），

            lastMinute = if (s.lastSessionMinute >= 0) {
                "%02d%02d".format(s.lastSessionMinute / 60, s.lastSessionMinute % 60)
            } else "",
            tradedAmount = s.tradedAmount,
            // 这份逐笔属于哪个场次日：按 `quoteSessionDate`（集合竞价 09:15 才换场）。
            // 旧写法用 `dataSourceDay`（09:00 换日）→ 09:00–09:15 会把昨天的逐笔标成今天
            // （2026-12-28 1-2 / D21 修）。真拿不到就不填（空 = 不知道，不许拿"今天"兜底）。
            tradeDate = runCatching {
                // `quoteSessionDate` 给的是 `yyyyMMdd`，契约要 `yyyy-MM-dd`：只插连字符，不做兜底。
                val ymd = com.ceres.data.clock.MarketClock.quoteSessionDate(
                    com.ceres.data.clock.MarketClock.at(System.currentTimeMillis()),
                )
                if (ymd.length == 8) ymd.substring(0, 4) + "-" + ymd.substring(4, 6) + "-" + ymd.substring(6) else ""
            }.getOrDefault(""),
            source = "通达信逐笔分档",
        )
    }

    /** 财务/股本（算 PE、市值、换手的原料）。 */
    suspend fun finance(secids: List<String>): Result<List<TdxFinance>> = ioCall("finance") {
        val orders = secids.mapNotNull { TdxOrder.parse(it) }
        namesFor(orders)
        fetchFinance(knownOnly(orders, "finance"))
    }

    /** 集合竞价过程（9:15-9:25 的撮合快照）。 */
    suspend fun auction(secid: String, count: Int = 200): Result<List<TdxAuctionTick>> = ioCall("auction") {
        val order = requireOrder(secid)
        namesFor(listOf(order))
        requireKnown(listOf(order))
        val ticks = client.request(
            TdxCommand.AUCTION_PROCESS,
            TdxBodies.auctionProcess(order.market, order.code, 0, count),
        ) { TdxParsers.parseAuction(it) }
        // 同 trends：`0x056A` 无回显，盘前"有笔数但价格全 0"是合法形态 → 只 warn 不抛
        if (ticks.isNotEmpty() && ticks.all { it.price <= 0.0 }) {
            RuntimeLog.warn("TDX", "竞价价格全 0：$secid 条数=${ticks.size}（盘前合法，或解析错位，见 docs/modules/tdx.md §8.1 #8）")
        }
        ticks
    }

    /**
     * 增量刷新：个股页首屏用 [quotes] 拿全量，之后每次只发 cursor（上次的 update_time_raw），
     * 服务器只回变化，单次往返通常 100~300 字节 —— 这是"接近逐笔"的关键路径。
     */
    suspend fun refresh(secids: List<String>, cursors: Map<String, Long>): Result<List<TdxQuoteDelta>> = ioCall("refresh") {
        val items = secids.mapNotNull { s ->
            val o = TdxOrder.parse(s) ?: return@mapNotNull null
            o to (cursors[s] ?: cursors[o.code] ?: 0L)
        }
        if (items.isEmpty()) return@ioCall emptyList()
        namesFor(items.map { it.first })
        val usableIds = knownOnly(items.map { it.first }, "refresh").map { "${it.market}.${it.code}" }.toSet()
        // 增量刷新同样逐只剔除：不认识的票只不刷它，不能让整轮增量作废
        val usableItems = items.filter { "${it.first.market}.${it.first.code}" in usableIds }
        if (usableItems.isEmpty()) return@ioCall emptyList()
        val out = ArrayList<TdxQuoteDelta>(usableItems.size)
        for (chunk in usableItems.chunked(quoteBatch)) {
            val orders = chunk.map { it.first }
            val body = TdxBodies.refreshQuotes(chunk)
            out.addAll(client.request(TdxCommand.REFRESH_QUOTES, body) { TdxParsers.parseRefresh(it, orders, decimals(orders)) })
        }
        out
    }

    fun stats(): TdxStats = client.stats

    /**
     * 代码表是否已经在内存里（探针/`DayPolicy` 用）。
     *
     * 为什么要有这个：探针的超时预算是 300ms，**不可能等 33 页代码表**。
     * 探针只能回答"链路通不通 + 表在不在"，把这两件事分开报，`DayPolicy` 才不会把
     * "表还没下完"误判成"源挂了"（1.9.10 真机就是这么错的）。
     */

    internal suspend fun screenExWithWorkers(f: ScreenFilter, workers: Int): Result<ScreenResult> {
        screenWorkers = workers
        return screenEx(f)
    }

    /** 探针钩子：清空财务快照缓存，让下一轮筛选是"冷财务"状态（并发对比必须同起点）。 */
    internal fun clearFinanceCacheForProbe() {
        financeCache.clear()
    }

    /**
     * 启动预热：把全市场扫描快照先跑一遍（2026-12-16）。
     *
     * 为什么需要：冷启动的 `screenEx` 实测 **13.7s**（`TdxScreenDiag`：pass0=13688ms、pass1=24ms），
     * 而首屏筛选等不起那么久 —— 等不到就掉到 HTTP 取样，界面写「降级」。
     * 预热之后同一场的筛选走内存快照只要 24ms。
     *
     * 只做"扫一遍并留住快照"，**不落库、不改矩阵**；拿不到数据就静默返回 false，
     * 由真正那一次筛选去报错（预热不是判据，不许吞掉错误表达）。
     */
    suspend fun warmScreen(): Boolean = runCatching {
        val rows = fullMarketRows()
        rows.isNotEmpty()
    }.getOrElse { false }

    fun hasCodeTable(): Boolean = codeIndex.isNotEmpty()

    /** 当前代码表规模（诊断用）：内存里的条数。 */
    fun codeTableSize(): Int = codeIndex.size

    /**
     * 按 secid 查名字（**只查本地代码表，绝不发请求**）。
     *
     * 为什么需要：批量行情里某只票源零行时，界面上仍要能说出"这是哪只票"——
     * UI 手里只有 secid，直接印 `0.300760` 等于把内部编号当名字（多市场审计 M2）。
     * 代码表 53002 条已在内存，这里 O(1)，失败返回 null 让上层退到"去前缀代码"。
     */
    fun nameOf(secid: String): String? =
        codeIndex[secid]?.name?.takeIf { it.isNotBlank() }

    override fun close() {
        client.close()
        synchronized(screenPool) {
            for (c in screenPool) runCatching { c.close() }
            screenPool.clear()
        }
        synchronized(codePool) {
            for (c in codePool) runCatching { c.close() }
            codePool.clear()
        }
        synchronized(flowPool) {
            for (c in flowPool) runCatching { c.close() }
            flowPool.clear()
        }
    }

    /**
     * 网络切换/恢复时由上层调用：关掉所有连接（socket 失效时下一发请求会自动重连+握手，
     * 不必清尸服务器列表）。不丢代码表/财务缓存（它们是数据，不是连接）。
     */
    fun resetConnections() {
        runCatching { client.close() }
        synchronized(screenPool) { screenPool.forEach { runCatching { it.close() } } }
        synchronized(codePool) { codePool.forEach { runCatching { it.close() } } }
        synchronized(flowPool) { flowPool.forEach { runCatching { it.close() } } }
    }

    // ---------------------------------------------------------------- 内部实现

    private fun fetchQuotes(orders: List<TdxOrder>, levels: Int): List<TdxQuote> {
        val out = ArrayList<TdxQuote>(orders.size)
        for (chunk in orders.chunked(quoteBatch)) {
            val decimals = decimals(chunk)
            val got = client.request(TdxCommand.LEGACY_QUOTES, TdxBodies.quotes(chunk)) {
                TdxParsers.parseQuotes(it, chunk, decimals, levels, explicit = false)
            }
            requireSane(got, chunk)
            out.addAll(got)
        }
        return out
    }

    private fun fetchQuotesExplicit(orders: List<TdxOrder>): List<TdxQuote> {
        val out = ArrayList<TdxQuote>(orders.size)
        for (chunk in orders.chunked(quoteBatch)) {
            val decimals = decimals(chunk)
            val got = client.request(TdxCommand.EXPLICIT_QUOTES, TdxBodies.quotes(chunk)) {
                TdxParsers.parseQuotes(it, chunk, decimals, levels = 1, explicit = true)
            }
            requireSane(got, chunk)
            out.addAll(got)
        }
        return out
    }

    /** explicit 通道单独暴露：它只有一档，但多带涨速/委托比，做"异动"类功能时用。 */
    suspend fun quotesExplicit(secids: List<String>): Result<List<TdxQuote>> = ioCall("quotesExplicit") {
        val orders = secids.mapNotNull { TdxOrder.parse(it) }
        namesFor(orders)
        fetchQuotesExplicit(knownOnly(orders, "quotesExplicit"))
    }

    /**
     * 财务快照（股本/每股收益），带**5 分钟内存缓存**。
     *
     * 为什么可以缓存：`0x0010` 的 `updatedDate` 是财报披露日（季度级），股本变化也只有送转/增发，
     * 一分钟内重复问同一个值是纯浪费 —— 而 `rank()` 每刷一次都要 50 只的换手率，不缓存就等于
     * 每次榜单都多打一次网络（实测热路径 329ms 里有 ~250ms 是这次额外请求）。
     *
     * **只缓存估值/财务，价格与量永不缓存**：换手率是"手 ÷ 流通股本"，股本 5 分钟不变，
     * 但 `volume` 每次都从最新快照来，所以换手率本身仍然是实时的。
     */
    private fun fetchFinance(orders: List<TdxOrder>, link: TdxClient = client): List<TdxFinance> {
        if (orders.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val out = ArrayList<TdxFinance>(orders.size)
        val miss = ArrayList<TdxOrder>(orders.size)
        for (o in orders) {
            val hit = financeCache["${o.market}.${o.code}"]
            if (hit != null && now - hit.first < FINANCE_CACHE_MS) out += hit.second else miss += o
        }
        if (miss.isEmpty()) return out
        for (chunk in miss.chunked(quoteBatch)) {
            val got = link.request(TdxCommand.FINANCE_INFO, TdxBodies.financeInfo(chunk)) {
                TdxParsers.parseFinance(it)
            }
            // 回显校验（2026-11-26 自查补）：`0x0010` 的记录里**带 market+code**，
            // 但此前只 parse 不比对 —— 一旦服务端把 A 的财务挂到 B 名下（`0x053E` 已实测会回别人的记录），
            // 后果是"B 的 PE/总市值/流通股全是 A 的"，而且**不抛异常**：数字看着合理，没人会发现。
            // 财务只影响估值倍数、不参与成交，所以这里不做"整批失败"而是**只信身份对得上的记录**，
            // 对不上的记 warn 并丢弃（该票就没有财务 → 估值字段保持 0，UI 显示"—"）。
            val want = chunk.mapTo(HashSet<String>(chunk.size)) { "${it.market}.${it.code}" }
            val keep = TdxParsers.filterFinanceByIdentity(got, want) { bad ->
                RuntimeLog.warn(
                    "TDX",
                    "财务回包身份不符：请求 ${chunk.joinToString { "${it.market}.${it.code}" }}，收到 $bad（已丢弃）",
                )
            }
            for (f in keep) financeCache["${f.market}.${f.code}"] = now to f
            out += keep
        }
        return out
    }

    /**
     * 代码表闸门：**不在 TDX 证券列表里的标的，连请求都不要发**。
     *
     * 为什么：服务端对未知标的不报错，而是回一条**别人的**记录（实测请求 1.113050 南银转债
     * → 回 1.600839 四川长虹、字段全 0）。这类标的 HTTP 腿是有的，所以正确做法是整批回落 HTTP。
     *
     * 三种原因必须分开（见 [TdxUnavailableReason]）：冷启那 2 秒是 [TdxUnavailableReason.TABLE_LOADING]，
     * 而南银转债那种是 [TdxUnavailableReason.NOT_IN_TABLE] —— 前者下次请求就走 TDX，后者永远走 HTTP，
     * 日志混成一句"tdx 不可用"就再也查不清了。
     *
     * 查找是 `ConcurrentHashMap` 的 O(1)（[codeIndex]），不是线性扫 53002 条。
     *
     * **只给单标的入口用**。批量入口必须用 [knownOnly]：那里一只票不认识就整批作废，
     * 等于把"这只票没有"放大成"这批票都没有"（见 [knownOnly] 的 KDoc）。
     */
    private fun requireKnown(orders: List<TdxOrder>) {
        if (orders.isEmpty()) return
        var loading = false
        var unsupported = false
        val missing = ArrayList<TdxOrder>(2)
        for (o in orders) {
            if (o.market != TdxMarket.SH && o.market != TdxMarket.SZ && o.market != TdxMarket.BJ) {
                unsupported = true
                missing.add(o)
                continue
            }
            if (codeIndex["${o.market}.${o.code}"] != null) continue
            // 该市场的表没装进内存（或装成空表）→ 是"还没就绪"，不是"这只票没有"
            if (codeCache[o.market].isNullOrEmpty()) loading = true
            missing.add(o)
        }
        if (missing.isEmpty()) return

        val reason = when {
            unsupported -> TdxUnavailableReason.MARKET_UNSUPPORTED
            loading -> TdxUnavailableReason.TABLE_LOADING
            else -> TdxUnavailableReason.NOT_IN_TABLE
        }
        val desc = missing.joinToString("、") { "${it.market}.${it.code}" }
        when (reason) {
            // 一天只记一次：冷启那 2 秒自选会连续打几十次，每次都记等于把日志淹了
            TdxUnavailableReason.TABLE_LOADING -> if (markTableLoadingLogged()) {
                RuntimeLog.warn("TDX", "代码表还没就绪（$desc），本次回落 HTTP；表到位后自动走 TDX")
            }
            TdxUnavailableReason.NOT_IN_TABLE -> {
                // 按 secid 去重：同一只票每 3 秒刷一次也只记一次，但换一只新票会再记
                if (notInTableLogged.add(desc)) {
                    RuntimeLog.warn("TDX", "代码表里没有 $desc（永久走 HTTP），不是网络问题")
                }
            }
            TdxUnavailableReason.MARKET_UNSUPPORTED -> if (notInTableLogged.add("mkt:$desc")) {
                RuntimeLog.warn("TDX", "市场号不归 TDX 管：$desc（调用方应先用 TdxOrder.parse 归一）")
            }
            // 走不到这里（上面的 reason 只可能取前三种），但枚举新增时必须显式表态：
            // 留 else 会把"以后忘了处理"变成静默放过。
            TdxUnavailableReason.NO_SESSION_DATA -> Unit
        }
        // 文案统一由 TdxCircuit.messageFor 生成：熔断判据是按文案分类的（countsAsFailure），
        // 两处各写一份迟早会漂移，漂移的后果是"该忽略的失败把 TDX 熔断了"。
        throw TdxUnavailableException(TdxCircuit.messageFor(reason, desc), reason)
    }


    private fun knownOnly(orders: List<TdxOrder>, entry: String): List<TdxOrder> {
        if (orders.isEmpty()) return orders
        var loading = false
        var unsupported = false
        val drop = ArrayList<TdxOrder>(2)
        val keep = ArrayList<TdxOrder>(orders.size)
        for (o in orders) {
            val supported = o.market == TdxMarket.SH || o.market == TdxMarket.SZ || o.market == TdxMarket.BJ
            if (!supported) {
                unsupported = true
                drop.add(o)
                continue
            }
            if (codeIndex["${o.market}.${o.code}"] != null) {
                keep.add(o)
                continue
            }
            // 该市场的表没装进内存（或装成空表）→ 是"还没就绪"，不是"这只票没有"
            if (codeCache[o.market].isNullOrEmpty()) loading = true
            drop.add(o)
        }
        // 表没就绪时**不做剔除判断**：谁都不会被当成"永久没有"，整批让给 HTTP
        if (!loading && drop.isEmpty()) return orders
        if (loading) {
            val desc = drop.joinToString("、") { "${it.market}.${it.code}" }
            if (markTableLoadingLogged()) {
                RuntimeLog.warn("TDX", "代码表还没就绪（$entry $desc），本次回落 HTTP；表到位后自动走 TDX")
            }
            throw TdxUnavailableException(
                TdxCircuit.messageFor(TdxUnavailableReason.TABLE_LOADING, desc),
                TdxUnavailableReason.TABLE_LOADING,
            )
        }
        if (keep.isEmpty()) {
            val reason = if (unsupported) {
                TdxUnavailableReason.MARKET_UNSUPPORTED
            } else {
                TdxUnavailableReason.NOT_IN_TABLE
            }
            val desc = drop.joinToString("、") { "${it.market}.${it.code}" }
            throw TdxUnavailableException(TdxCircuit.messageFor(reason, desc), reason)
        }
        val desc = drop.joinToString("、") { "${it.market}.${it.code}" }
        if (notInTableLogged.add("$entry:$desc")) {
            RuntimeLog.warn(
                "TDX",
                "$entry 跳过代码表里没有的 ${drop.size} 只（其余 ${keep.size} 只照常取数，缺的由 HTTP 补）：$desc",
            )
        }
        return keep
    }

    /** 当天是否已经为"代码表加载中"记过日志（跨天后重置）。 */
    private fun markTableLoadingLogged(): Boolean {
        val today = MarketClock.todayKey()
        if (tableLoadingDay == today) return false
        tableLoadingDay = today
        return true
    }


    private fun requireSane(quotes: List<TdxQuote>, orders: List<TdxOrder>) {
        val bad = quotes.withIndex().filter { (_, q) -> q.price <= 0.0 || q.prevClose <= 0.0 }
        if (bad.isEmpty()) return
        val desc = bad.joinToString("、") { (i, q) ->
            val o = orders.getOrElse(i) { orders.first() }
            "${o.market}.${o.code}(price=${q.price}, prev=${q.prevClose})"
        }
        // 归到 NOT_IN_TABLE 一档：对调用方而言语义相同（"这条腿没这只票的数据 → 走 HTTP"），
        // 但日志文案不同，能一眼看出是"回包是空壳"而不是"表里没有"。
        if (notInTableLogged.add("sane:$desc")) {
            RuntimeLog.warn("TDX", "快照数据不合理（price/prevClose<=0），整批回落 HTTP：$desc")
        }
        throw TdxUnavailableException("tdx 快照无有效数据：$desc", TdxUnavailableReason.NOT_IN_TABLE)
    }

    private fun decimals(orders: List<TdxOrder>): IntArray = IntArray(orders.size) { decimalFor(orders[it]) }


    private fun requireOrder(secid: String): TdxOrder {
        return TdxOrder.parse(secid) ?: throw TdxUnavailableException(
            "tdx 不支持该市场：$secid（只支持 0=深/1=沪/2=北交所）",
            TdxUnavailableReason.MARKET_UNSUPPORTED,
        )
    }

    /**
     * 价格小数位。优先查代码表（唯一可信来源），拿不到就按前缀猜：
     * ETF/LOF 的原始价是 ÷1000，猜错会让价格差 10 倍（510300 会显示成 0.4 元），所以宁可慢一点也要把表拉下来。
     */
    private fun decimalFor(order: TdxOrder): Int =
        codeIndex["${order.market}.${order.code}"]?.decimal ?: guessDecimal(order.code)

    private fun guessDecimal(code: String): Int = when {

        code.startsWith("11") || code.startsWith("12") || code.startsWith("13") -> 4
        code.startsWith("51") || code.startsWith("56") || code.startsWith("58") -> 3
        code.startsWith("15") || code.startsWith("16") || code.startsWith("18") -> 3
        else -> 2
    }

    /**
     * 出口兜底补名（2026-12-16，见 `screenEx` 的调用点注释）。
     *
     * 与 `fullMarketRows` 里的 `namesFor` 不同：那条是"扫完顺手补"，只在扫描路径上生效；
     * 这里在**结果离开仓库之前**再查一次，覆盖沿轴取样、磁盘快照命中、竞速换腿等所有路径。
     * 补不到就原样返回——缺名是源侧缺口，界面已有"裸代码"兜底，**不许伪造名字**。
     */
    private suspend fun ensureNames(rows: List<Quote>): List<Quote> {
        if (rows.isEmpty() || rows.none { it.name.isBlank() }) return rows
        val orders = rows.filter { it.name.isBlank() }.mapNotNull { TdxOrder.parse(it.secid) }
        if (orders.isEmpty()) return rows
        runCatching { namesFor(orders) }
        if (rows.none { it.name.isBlank() }) return rows
        // 代码表可能有、但 `toQuote` 走的是批量行（0x054B 不带名字）→ 这里按 codeIndex 逐行补。
        return rows.map { q ->
            if (q.name.isNotBlank()) q else {
                val o = TdxOrder.parse(q.secid)
                val n = if (o == null) "" else codeIndex["${o.market}.${o.code}"]?.name.orEmpty()
                if (n.isBlank()) q else q.copy(name = n)
            }
        }
    }

    /** 名字/小数位都从代码表来；第一次调用会把该市场的表拉全（一次性成本，之后常驻）。 */
    private suspend fun namesFor(orders: List<TdxOrder>) {        for (market in orders.map { it.market }.distinct()) {
            if (codeCache[market] == null) loadCodes(market)
        }
    }

    private suspend fun loadCodes(market: Int): List<TdxCode> {
        codeCache[market]?.let { return it }

        // ① 先看本地库：命中且未过期就直接用，冷启动不必等 33 页网络往返。
        //    注意这里必须 include 到 codeIndex——报价解析要靠它拿 decimal，少一步就会全按 2 位算。
        val cached = codeStore?.load(market)
        if (cached != null && System.currentTimeMillis() - cached.savedAt < codeStoreTtlMs) {
            val list = cached.codes
            codeCache[market] = list
            list.forEach { codeIndex["$market.${it.code}"] = it }
            return list
        }

        val all = ArrayList<TdxCode>(8192)
        val total = runCatching {
            client.request(
                TdxCommand.SECURITY_COUNT,
                TdxBodies.securityCount(market, 0),
            ) { TdxParsers.parseSecurityCount(it) }
        }.getOrElse { e ->
            if (e !is IOException && e !is TdxProtocolException) throw e
            // 总数拿不到不影响分页：退化成"翻到空页为止"
            -1
        }
        // ② 翻页把整张表拉下来。分两种走法：
        //    - 拿到总数 → 页数已知 → **4 条连接并行**（沪 18 页串行 2.4s、并行 ~650ms）；
        //    - 没拿到总数（0x044E 失败）→ 退化成"翻到空页为止"的串行，不并行猜页数。
        val pageSize = TdxCategory.CODE_PAGE_SIZE
        if (total > 0) {
            val pageCount = (total + pageSize - 1) / pageSize
            var waveStart = 0
            while (waveStart < pageCount) {
                val wave = (waveStart until minOf(waveStart + CODE_WORKERS, pageCount)).toList()
                val got = coroutineScope {
                    wave.mapIndexed { slot, pageIndex ->
                        async(io) {
                            val page = try {
                                codeLink(slot).request(
                                    TdxCommand.SECURITY_LIST,
                                    TdxBodies.securityList(market, pageIndex * pageSize, pageSize),
                                ) { TdxParsers.parseSecurityList(it, market) }
                            } catch (e: Exception) {
                                // 池里某条连接抖了不该让整张表作废：退到主连接重试一次；
                                // 主连接也失败就原样抛出（上层据此判"代码表加载失败"而不是"表是空的"）。
                                if (e !is IOException && e !is TdxProtocolException) throw e
                                if (RuntimeLog.enabled) {
                                    RuntimeLog.warn("TDX", "代码表第 $pageIndex 页在池连接上失败（${e.message}），改用主连接重试")
                                }
                                client.request(
                                    TdxCommand.SECURITY_LIST,
                                    TdxBodies.securityList(market, pageIndex * pageSize, pageSize),
                                ) { TdxParsers.parseSecurityList(it, market) }
                            }
                            pageIndex to page
                        }
                    }.awaitAll()
                }
                // 按页号拼回来：`codeIndex` 的顺序不影响查询，但"最后一页不满就停"的判据要用真实页号
                var shortPage = false
                for ((pageIndex, page) in got.sortedBy { it.first }) {
                    all.addAll(page)
                    if (page.size < pageSize) shortPage = true
                    if (RuntimeLog.enabled && page.size < pageSize) {
                        RuntimeLog.event(
                            kind = RuntimeLog.Kind.TDX,
                            api = "security-list-short",
                            detail = "market=$market 第 $pageIndex 页只回 ${page.size} 条（< $pageSize），已提前收尾",
                            ms = 0,
                            ok = true,
                        )
                    }
                }
                waveStart += wave.size
                if (shortPage) break
            }
        } else {
            var start = 0
            while (true) {
                val page = client.request(
                    TdxCommand.SECURITY_LIST,
                    TdxBodies.securityList(market, start, pageSize),
                ) { TdxParsers.parseSecurityList(it, market) }
                all.addAll(page)
                start += page.size
                if (page.isEmpty() || page.size < pageSize) break
            }
        }
        codeCache[market] = all
        all.forEach { codeIndex["$market.${it.code}"] = it }
        // ② 拉完就落盘：下次冷启动走本地库（写盘是纯 IO，失败只留痕，不影响本次结果）
        if (all.isNotEmpty()) codeStore?.save(market, all)
        return all
    }

    /** 清掉本地代码表库（改名/退市刷新不及时、或本地库被写坏时用）。 */
    fun clearCodeStore() {
        codeStore?.clear()
    }

    /** 按代码查 decimal（板块/ETF 是 3 位，A 股 2 位）。查不到就按代码段猜。 */
    /**
     * 六位代码 → 小数位。
     *
     * **必须走 O(1) 查表，不许线性扫**（2026-12-04 盘中实测量到的真凶）：
     * 原来是 `codeIndex.entries.firstOrNull { it.key.endsWith(".$code") }` —— 代码表 53333 条，
     * 每解析一行 `0x054B` 就扫一遍整张表。一页 80 行 = 4.3 万次字符串比较，36 页 = **153 万次**。
     * 实测代价：换手轴筛选 16665ms / 36 页 = **1852ms 每页**，而同一页的行情请求只要 61ms ——
     * 也就是说 97% 的时间花在"查它自己那张表的某个字段"上，不是网络。
     *
     * 现在的做法：`codeIndex` 的 key 是 `market.code`，而市号只有 0/1/2 三种，
     * 所以直接试三个 key（3 次哈希查找 ≈ 微秒级），语义与"扫到哪个算哪个"等价
     * （同一六位代码在不同市场同时存在的概率极低，真出现时用 0/1/2 顺序取到的结果
     *  与原来 `firstOrNull` 取的顺序一致，因为 `firstOrNull` 也在遍历同一张表）。
     */
    private fun decimalOfCode(code: String): Int {
        val m0 = codeIndex["0.$code"]
        if (m0 != null) return m0.decimal
        val m1 = codeIndex["1.$code"]
        if (m1 != null) return m1.decimal
        val m2 = codeIndex["2.$code"]
        if (m2 != null) return m2.decimal
        return guessDecimal(code)
    }

    /**
     * 类别行情一行 → 业务 [Quote]。
     *
     * 与 [toQuote] 的差别：0x054B **没有五档**（只有一档买卖，本版没用），所以 bids/asks 留空；
     * 换手/PE/市值同样来自 `0x0010`（[f] 为 null 时全部给 0，不要瞎算）。
     */
    private fun toQuote(r: TdxCatRow, f: TdxFinance?): Quote {
        val entry = codeIndex[r.secid]
        val kind = entry?.kind ?: TdxKind.classify(r.market, r.code)
        val name = entry?.name ?: ""
        val limitPct = limitPercent(kind, r.market, r.code, name) * 100.0
        val limitPrices = if (limitPct <= 0.0) 0.0 to 0.0 else Units.limitPrices(r.prevClose, limitPct)
        val stock = kind == TdxKind.STOCK
        return Quote(
            secid = r.secid,
            code = r.code,
            name = name,
            price = r.price,
            prevClose = r.prevClose,
            open = r.open,
            high = r.high,
            low = r.low,
            volume = r.volumeLots.toDouble(),
            // 单位声明（B11）：0x054B 的 totalHand 是**手**（A 股/ETF/转债都一样，转债 1 手=10 张）。
            // 实测 2026-11-25：榜单行量与 0x053E 快照、0x052D 日 K 末根逐只相等（600519=46674 手）。
            volumeUnit = VolumeUnit.HANDS,
            amount = r.amount,
            turnover = if (stock && f != null) Units.turnoverPct(r.volumeLots.toDouble(), f.floatShare.toDouble()) else 0.0,
            pe = if (stock) f?.pe(r.price) ?: 0.0 else 0.0,
            pb = if (stock) f?.pb(r.price) ?: 0.0 else 0.0,
            marketCap = if (stock) f?.totalCap(r.price) ?: 0.0 else 0.0,
            floatCap = if (stock) f?.floatCap(r.price) ?: 0.0 else 0.0,
            amplitude = Units.amplitudePct(r.high, r.low, r.prevClose),
            limitUp = limitPrices.first,
            limitDown = limitPrices.second,
            suspended = r.price <= 0.0,
            // 同上：榜单行（0x054B）也不带可解的时间戳，恒给 0（详见 toQuote(TdxQuote) 的注释）。
            quoteAt = 0L,
        )
    }

    private fun toQuote(q: TdxQuote, f: TdxFinance?): Quote {
        val price = q.price
        val prev = q.prevClose
        val entry = codeIndex["${q.market}.${q.code}"]
        val volumeLots = q.volumeLots.toDouble()
        // 换手率=成交股数/流通股数：ETF/转债的 0x0010 floatShare 不是"流通股"，算出来会荒谬（实测 ETF 换手 13%），
        // 所以只给 A 股算，其它保持 0，避免 UI 上出现假数据。
        val turnover = if (entry?.kind == TdxKind.STOCK && f != null && f.floatShare > 0) {
            Units.turnoverPct(q.volumeLots.toDouble(), f.floatShare.toDouble())
        } else {
            0.0
        }
        // limitPercent() 返回**小数**（0.10 = 10%），而 Units.limitPrices 的参数是百分数，
        // 传错会得到 1461.67 这种"涨 0.1%"的假涨停价（实测踩过，凡是有涨停价的断言都会红）
        val limitPct = limitPercent(
            entry?.kind ?: TdxKind.classify(q.market, q.code),
            q.market, q.code, entry?.name ?: "",
        ) * 100.0
        // limitPct<=0 表示"该标的不设涨跌停"（转债/指数）。此时**必须给 0**，
        // 不能把 0 喂给 limitPrices —— 那会算出 up=down=昨收（实测上证指数
        // 得到 3577.62/3577.62，Model.limitState 于是把现价 3533.79 判成 DOWN）。
        val limitPrices = if (limitPct <= 0.0) 0.0 to 0.0 else Units.limitPrices(prev, limitPct)
        return Quote(
            secid = "${if (q.market == TdxMarket.SH) 1 else if (q.market == TdxMarket.SZ) 0 else 2}.${q.code}",
            code = q.code,
            name = entry?.name ?: "",
            price = price,
            prevClose = prev,
            open = q.open,
            high = q.high,
            low = q.low,
            volume = volumeLots,
            // 单位声明（B11）：0x053E 的 total_hand 是**手**。实测 2026-11-25 三只对账：


            volumeUnit = VolumeUnit.HANDS,
            amount = q.amount,
            turnover = turnover,
            pe = if (entry?.kind == TdxKind.STOCK) f?.pe(price) ?: 0.0 else 0.0,
            pb = if (entry?.kind == TdxKind.STOCK) f?.pb(price) ?: 0.0 else 0.0,
            marketCap = if (entry?.kind == TdxKind.STOCK) f?.totalCap(price) ?: 0.0 else 0.0,
            floatCap = if (entry?.kind == TdxKind.STOCK) f?.floatCap(price) ?: 0.0 else 0.0,
            amplitude = Units.amplitudePct(q.high, q.low, prev),
            limitUp = limitPrices.first,
            limitDown = limitPrices.second,
            suspended = price <= 0.0,
            // **内外盘**（2026-12-08 空值普查抓出：`TdxQuote.insideLots/outsideLots` 解析出来了，
            // 但 `toQuote()` 从来没写进 `Quote`，全仓零写入点 —— 于是 AI 资金面分析的
            // 「内外盘」那一段永远走 `inV+outV > 0` 的 false 分支，静默跳过）。
            // 单位换算：`insideLots` 是**手**，而 `Quote.insideVolume` 的契约是"股"吗？
            // 看`AnalystsCapital.kt:198-211` 用 `hands(outV, sh)` 显示，且与 `q.volume`（手）同量纲 ——
            // 所以这里传**手**，并在下方注释里写明（与 `volume`/`volumeUnit=HANDS` 一致）。
            insideVolume = q.insideLots.toDouble(),
            outsideVolume = q.outsideLots.toDouble(),
            // **行情时刻恒为 0：这条腿不提供可信时间**（不是漏赋值）。
            // 快照响应里确有"时间"字段（TdxQuote.timeRaw），但编码未解开：同一批量里各票

            // 既不等于 HHMMSS 也无法用任何已知标度还原，上游 AxData 同样只存原始值不用它。
            // 按 lead 准则"宁可没有时间，也不许填当前时间"——这里给 0，UI 显示「时间未知」。
            quoteAt = 0L,
        )
    }

    /** 涨跌停幅度推算：科创板/创业板 20%、北交所 30%、ST 5%、其余 10%。TDX 另有 0x0452 涨跌停表，本轮未实现。 */
    /**
     * 涨跌停幅度（小数）。**0 = 该标的不设涨跌停**（转债/指数），此时 Quote.limitUp/limitDown 必须是 0，
     * 不能拿 10% 硬算——转债和指数按 10% 算会算出根本不存在的"涨停价"，UI 的高亮和
     * 拦截提示都会跟着错。
     *
     * 顺序有讲究：
     * 1) 先判"不设限"：转债（沪 110/111/113/118、深 12x/13x）、指数（沪 1.000xxx、深 399xxx、板块 880xxx、899xxx）；
     * 2) 再判板块：创业板/科创板（含其 ST，注册制下仍 20%）→ 20%；北交所 920/43/83/87 → 30%；
     * 3) 主板：ST 5%，其余 10%；ETF/LOF 也是 10%（510300 实测当日振幅未触板，规则同主板）。
     * 已知限制：新股上市首日无涨跌停（主板首日 ±44% 后无限制），这里无法从行情字段判断上市日，
     * 只能靠交易所口径或源的 limitUp/limitDown，属于"已知不覆盖"。
     */
    private fun limitPercent(kind: TdxKind, market: Int, code: String, name: String): Double = when {
        kind == TdxKind.BOND || kind == TdxKind.INDEX -> 0.0
        code.startsWith("899") || code.startsWith("880") -> 0.0
        code.startsWith("300") || code.startsWith("301") || code.startsWith("302") ||
            code.startsWith("688") || code.startsWith("689") -> 0.20
        code.startsWith("920") || code.startsWith("43") ||
            code.startsWith("83") || code.startsWith("87") -> 0.30
        name.contains("ST", ignoreCase = true) -> 0.05
        else -> 0.10
    }


    private suspend fun previousTradingDate(n: Int): Int = ymdToInt(previousTradingDateFrom(todayDash(), n))

    /**
     * 从 [from]（yyyy-MM-dd）往前数第 [n] 个交易日，返回 yyyy-MM-dd。
     * 公开出来是给验证脚本做断言用的（"长假前后与交易所日历一致"这件事必须能被复现）。
     */
    suspend fun previousTradingDateFrom(from: String, n: Int = 1): String {
        var d = from
        repeat(n.coerceAtLeast(1)) { d = ExchangeCalendar.prevTradeDate(d) ?: d }
        return d
    }

    /** 上海时区的今天（`yyyy-MM-dd`）；口径在 [MarketClock]，这里不再自己格式化。 */
    private fun todayDash(): String = MarketClock.todayKey()


    private fun ymdDash(ymd: Int): String {
        val s = ymd.toString().padStart(8, '0')
        return s.substring(4, 6) + "-" + s.substring(6, 8)
    }

    private fun ymdToInt(dash: String): Int =
        dash.replace("-", "").toIntOrNull() ?: 0

    /** 统一错误出口：不吞异常，消息里带异常类型，并且交给调用方决定怎么展示。 */
    private suspend fun <T> ioCall(what: String, block: suspend () -> T): Result<T> = withContext(io) {
        try {
            Result.Ok(block())
        } catch (e: TdxUnavailableException) {
            // 文案已经是最终说法（"代码表里没有 1.113050"），不再套"失败:"，上层据此回落 HTTP。
            //
            // **但 NO_SESSION_DATA 必须带统一前缀**（2026-12-03 真机事故）：熔断判据
            // `TdxCircuit.countsAsFailure` 是按中文文案分类的，而 `capital()` / `flowSnapshot()` /
            // `trends()` 各自写了自己的文案（「今天还没有成交…」「分时无数据…」），没经过
            // [TdxCircuit.messageFor]，于是被当成源侧失败 → 盘前连打 3 次就熔断 5 分钟，
            // 连带 `deltaTry` 退回全量（日志里 608 次全量 / 0 次增量）。
            // 这里按 **reason** 补前缀，而不是指望每个抛点记得写：新加一个 NO_SESSION_DATA 抛点
            // 只要忘写文案，就会落进这条兜底，不会再漏判成源故障。
            val msg = e.message ?: "$what 数据不可用"
            val tagged = if (e.reason == TdxUnavailableReason.NO_SESSION_DATA &&
                !msg.startsWith(TdxCircuit.NO_SESSION_PREFIX)
            ) {
                TdxCircuit.messageFor(TdxUnavailableReason.NO_SESSION_DATA, msg)
            } else {
                msg
            }
            Result.Err(tagged)
        } catch (e: IOException) {
            Result.Err("$what 网络错误: ${e.message}")
        } catch (e: TdxProtocolException) {
            Result.Err("$what 协议错误: ${e.message}")
        } catch (e: IllegalArgumentException) {
            Result.Err("$what 参数错误: ${e.message}")
        } catch (e: Exception) {
            Result.Err("$what 失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}

/**
 * 本地库里"某只票的 K 线存在哪儿"（诊断/探针用，见 [TdxRepository.localSlotOf]）。
 *
 * @param datasetId 形如 `bars-day-1`（市场 1=沪；前复权加 `-qfq`）
 * @param packNo 热包号（1000..1063，按代码哈希固定分片）
 */
data class LocalSlot(val datasetId: String, val packNo: Int)

/**
 * 量化用全市场快照（`TdxRepository.quantSnapshot` 的产物）：`Quote` 全列（含估值）+ 写盘时刻 + 场次键。
 *
 * @property origin 这份数据从哪来：`mem` 内存快照 / `disk` 落盘（未过期）/ `net` 刚落盘的
 */
data class FullQuantSnapshot(
    val rows: List<Quote>,
    val at: Long,
    val sessionKey: String,
    /**
     * 来源标记：`mem`（内存命中）/ `disk`（盘上新鲜）/ `net`（刚拉全量）/
     * `net-partial`（刚拉但财务没覆盖全，见 [coverage]）/ `stale`（旧盘立返）。
     */
    val origin: String,
    /** 财务覆盖口径 `n/m`（`5587/5587` 完整；`5200/5587` 部分覆盖）。null = 老盘没这项信息。 */
    val coverage: String? = null,
    /** 本次扫描实际翻了多少页（水位记录；0 = 命中缓存没翻页 / 老盘没记）。 */
    val pages: Int = 0,
    /** 这一轮刷新开始时刻（诊断用；0 = 命中缓存没有"这一轮"）。 */
    val startedAt: Long = 0,
    /**
     * 财务/估值覆盖的个股只数（= [coverage] 分子）：`0` = 本轮财务未备齐（quote-only，仅行情轴可用），
     * `null` = 老盘没这项信息。G-03：quote-only 快照不是失败，但界面必须能看见"财务未备齐"。
     */
    val financeCoverage: Int? = null,
    /** 本轮财务降级说明（取数失败原因 / 旧财务沿用交代）；null = 本轮财务没出问题。 */
    val financeNote: String? = null,
    /** 财务是否沿用旧盘（本轮补拉失败，复用盘上可用财务）。 */
    val financeStale: Boolean = false,
) {
    /** 面向界面的交代："全市场 5585 只 · 00:12 落盘（内存/落盘/刚拉取）"。 */
    fun line(): String {
        // R9-TZ：真机（系统时区 GMT）上这里印「03:25 内存快照」，而实际是北京 11:25。
        // 落盘时刻属于交易所墙上时间 → 走 MarketClock（唯一出口）。
        val hhmm = com.ceres.data.clock.MarketClock.hhmmOf(at)
        val from = when (origin) {
            "mem" -> "内存快照"
            "disk" -> "落盘快照"
            else -> "刚拉取"
        }
        // 部分覆盖必须说出口（Phase 3）：否则这份盘被当"完整全市场"，PE/市值判据会静默缺项。
        // 判据是**分子<分母**（覆盖口径的分子分母都是"个股数"）。不能拿它跟 rows.size 比：
        // rows 里含 ETF/指数行（实测 5587 只行 vs 5586 只个股），一比就会把完整盘误报成部分覆盖。
        val covN = coverage?.substringBefore('/')?.trim()?.toIntOrNull()
        val covM = coverage?.substringAfter('/', "")?.trim()?.toIntOrNull()
        val partial = covN != null && covM != null && covN < covM
        // 行情达成但财务一只都没拿到（quote-only）：不是失败，但估值/财务轴没参与 —— 必须说出口，
        // 否则 0 命中会被读成"市场没有符合条件的票"，或整次量化被当成失败（G-03）。
        val financeMissing = financeCoverage == 0 || (covN == 0 && covM != null && covM > 0)
        val tail = buildString {
            if (partial) append(" · 部分覆盖 $coverage")
            if (financeMissing) append(" · 财务未备齐（估值/财务轴未参与，仅行情轴可用）")
            if (financeStale) append(" · 财务沿用旧盘")
            financeNote?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
        }
        return "全市场 ${rows.size} 只 · $hhmm $from（场次 $sessionKey）$tail"
    }
}
