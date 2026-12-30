package com.ceres.data

import com.ceres.data.eastmoney.EastmoneyRepository
import com.ceres.data.global.GlobalRepository
import java.util.concurrent.ConcurrentHashMap

/**
 * 一只标的的展示名 + secid。给「没联网也要能画出默认自选」用：
 * 冷启动时 watchlist 里的 secid 先配这些名字显示，行情回来再覆盖。
 */
data class MarketPick(val secid: String, val name: String)

/**
 * 市场模式。
 *
 * **secid 一律用「数字市场号.代码」**，因为 `WatchlistStorage.normalize` 只认这个形状
 * （正则 `\d+\.[0-9A-Za-z]+`），`hk.00700` 那种字母前缀会被当成脏数据丢掉，自选股会莫名消失。
 * 各市场号沿用东财口径：
 * - A 股 `1.600519`（沪）/ `0.000001`（深）/ `1.000001`（指数）/ `100.HSI`（境外指数，A 股页在用）
 * - 港股 `116.00700`
 * - 美股 `105.AAPL`（选一个交易所号后固定不变，不允许同一只票在 105/106/107 之间漂）
 * - 期货 `113.rbm`（东财外盘期货市场号 113，`rbm` = 螺纹钢主力；`8.RB0` 是通达信风格，
 *   东财不认，且腾讯不服务期货——所以期货统一用 113 口径）
 *
 * 每家源自己的符号（腾讯 `hk00700` / `usAAPL`、新浪 `nf_RB0`）由 [GlobalRepository] 翻译，
 * 不往上漏——否则自选、缓存 key、页面路由会被源格式污染。
 */
/** 时钟市场 → 数据市场（`ClockMarket` 管时段/时区，`MarketMode` 管源与缓存）。 */
fun com.ceres.data.clock.MarketClock.ClockMarket.toMarketMode(): MarketMode = when (this) {
    com.ceres.data.clock.MarketClock.ClockMarket.CN -> MarketMode.CN
    com.ceres.data.clock.MarketClock.ClockMarket.HK -> MarketMode.HK
    com.ceres.data.clock.MarketClock.ClockMarket.US -> MarketMode.US
    com.ceres.data.clock.MarketClock.ClockMarket.FUT -> MarketMode.FUT
}

/** 数据市场 → 时钟市场（[toMarketMode] 的逆）。 */
fun MarketMode.toClockMarket(): com.ceres.data.clock.MarketClock.ClockMarket =
    when (this) {
        MarketMode.CN -> com.ceres.data.clock.MarketClock.ClockMarket.CN
        MarketMode.HK -> com.ceres.data.clock.MarketClock.ClockMarket.HK
        MarketMode.US -> com.ceres.data.clock.MarketClock.ClockMarket.US
        MarketMode.FUT -> com.ceres.data.clock.MarketClock.ClockMarket.FUT
    }

enum class MarketMode(
    val label: String,
    /** 缓存 key 前缀，避免跨市场串数据（港股 00700 与 A 股 000700 是两个东西）。 */
    val tag: String,
    /** 东财市场号（secid 的小数点前那段）。 */
    val marketNo: Int,
    val defaultWatchlist: List<MarketPick>,
    val indices: List<MarketPick>,
) {
    CN(
        label = "A股",
        tag = "cn",
        marketNo = 1,
        defaultWatchlist = listOf(
            MarketPick("1.600519", "贵州茅台"),
            MarketPick("0.000001", "平安银行"),
            MarketPick("0.300750", "宁德时代"),
            MarketPick("1.601318", "中国平安"),
            MarketPick("0.002594", "比亚迪"),
            MarketPick("1.600036", "招商银行"),
            MarketPick("0.000858", "五粮液"),
            MarketPick("1.601899", "紫金矿业"),
            MarketPick("0.300059", "东方财富"),
            MarketPick("1.688981", "中芯国际"),

            // 10 只是最省事的数字，恰好绕开了整类边界：北交所代码、ETF、转债（含已退市）、科创板高价股、
            // 低价银行股（涨跌幅 0.xx% 的舍入）、以及"一屏放不下"的滚动/骨架/预算分配。
            // 这批名字都用腾讯行情逐个对过（2026-11-23），不是为了凑数：
            MarketPick("1.601398", "工商银行"),   // 低价 + 高股息，涨跌幅常年在 ±1% 内，测舍入与"平盘不带 +"
            MarketPick("1.600030", "中信证券"),   // 券商，放量时换手率能到两位数
            MarketPick("1.600887", "伊利股份"),
            MarketPick("1.601012", "隆基绿能"),   // 深跌股，日线长期向下
            MarketPick("0.000651", "格力电器"),
            MarketPick("0.000333", "美的集团"),
            MarketPick("0.002415", "海康威视"),
            MarketPick("0.300760", "迈瑞医疗"),   // 创业板高价股
            MarketPick("0.300124", "汇川技术"),
            MarketPick("1.688111", "金山办公"),   // 科创板，量额与主板量纲不同
            MarketPick("0.920002", "万达轴承"),   // 北交所：secid 归一化（bj920002）与成交量口径的边界
            MarketPick("1.510300", "沪深300ETF"), // ETF：价格 3 位小数、涨跌停按 10%
            MarketPick("0.159915", "创业板ETF"),
            MarketPick("1.113050", "南银转债"),   // 转债：已退市（末个交易日 2025-07-14），正好覆盖"陈旧 vs 取不到"
        ),
        indices = listOf(
            MarketPick("1.000001", "上证指数"),
            MarketPick("0.399001", "深证成指"),
            MarketPick("0.399006", "创业板指"),
            MarketPick("1.000688", "科创50"),
        ),
    ),
    HK(
        label = "港股",
        tag = "hk",
        marketNo = 116,
        defaultWatchlist = listOf(
            MarketPick("116.00700", "腾讯控股"),
            MarketPick("116.09988", "阿里巴巴-W"),
            MarketPick("116.03690", "美团-W"),
            MarketPick("116.00941", "中国移动"),
            MarketPick("116.01810", "小米集团-W"),
            MarketPick("116.00005", "汇丰控股"),
            MarketPick("116.01299", "友邦保险"),
            MarketPick("116.02318", "中国平安"),
            MarketPick("116.09618", "京东集团-SW"),
            MarketPick("116.00388", "香港交易所"),
        ),
        indices = listOf(
            MarketPick("116.HSI", "恒生指数"),
            MarketPick("116.HSCEI", "国企指数"),
            MarketPick("116.HSTECH", "恒生科技"),
        ),
    ),
    US(
        label = "美股",
        tag = "us",
        marketNo = 105,
        defaultWatchlist = listOf(
            MarketPick("105.AAPL", "苹果"),
            MarketPick("105.MSFT", "微软"),
            MarketPick("105.NVDA", "英伟达"),
            MarketPick("105.TSLA", "特斯拉"),
            MarketPick("105.AMZN", "亚马逊"),
            MarketPick("105.GOOGL", "谷歌-A"),
            MarketPick("105.META", "Meta"),
            MarketPick("105.AVGO", "博通"),
        ),
        indices = listOf(
            MarketPick("105.DJI", "道琼斯"),
            MarketPick("105.IXIC", "纳斯达克"),
            MarketPick("105.INX", "标普500"),
        ),
    ),
    FUT(
        label = "期货",
        tag = "fut",
        // 默认市场号只用于 `secidOf(FUT, code)` 这种"给裸代码补前缀"的场合。**它不是期货的唯一号码**：
        // 东财把期货分散在 113/114/115/142/225 五个市场号里（见 `FUT_MARKET_NOS`），
        // 每个品种只在自己那个号下取得到数据 —— 所以自选/指数里每条 secid 都写全了自己的号。
        marketNo = 113,
        // 只放实测拿得到价格的品种：动力煤 `ZC0` 新浪返回空串，直接不放——
        // 自选页出现一整行"—"比少一行更糟（Lead 的硬要求）。
        //
        // 市场号不是随便填的（2026-11-28 逐个实测 `push2/qt/stock/get`，同一 secid 换号即 `rc:100 data:null`）：
        // | 品种 | 正确 secid | 旧写法 |
        // |---|---|---|
        // | 原油 | `142.scm` | ~~`113.scm`~~ |
        // | 铁矿石 / 豆粕 | `114.im` / `114.mm` | ~~`113.im` / `113.mm`~~ |
        // | PTA / 甲醇 / 玻璃 | `115.TAM` / `115.MAM` / `115.FGM` | ~~`113.tam` …~~ |
        // 而螺纹钢/沪铜/沪金/沪银/沪铝确实在 113。旧写法"报价能查到"是因为报价走
        // `GlobalEndpoints.FUT_SINA` 映射到新浪 `nf_*`（按品种名、不看市场号），
        // 于是**东财那一腿一直是空的而没人发现**；资讯（`mTypeAndCode` 直接吃 secid）会立刻暴露。
        defaultWatchlist = listOf(
            MarketPick("113.rbm", "螺纹钢主力"),
            MarketPick("113.cum", "沪铜主力"),
            MarketPick("113.aum", "沪金主力"),
            MarketPick("113.agm", "沪银主力"),
            MarketPick("142.scm", "原油主力"),
            MarketPick("114.im", "铁矿石主力"),
            MarketPick("114.mm", "豆粕主力"),
            MarketPick("115.TAM", "PTA主力"),
            MarketPick("115.MAM", "甲醇主力"),
            MarketPick("115.FGM", "玻璃主力"),
        ),
        indices = listOf(
            MarketPick("113.rbm", "螺纹钢主力"),
            MarketPick("113.cum", "沪铜主力"),
            MarketPick("113.aum", "沪金主力"),
            MarketPick("142.scm", "原油主力"),
        ),
    );

    /** prefs 里存的就是这个：`DisplayPrefs.marketMode` 是 String，只写枚举名。 */
    val key: String get() = name


    fun supports(feature: MarketFeature): Boolean = when (feature) {
        MarketFeature.TRENDS, MarketFeature.BARS, MarketFeature.SEARCH, MarketFeature.HOT_SEARCH -> true
        // 四个市场都有资讯：东财 np-listapi 的 `mTypeAndCode` 认 116.00700 / 105.AAPL / **113.rbm**
        // （2026-11-26 实测螺纹钢主力回 220 条、首条是"45家钢企联署控产降库存"，内容确实与该合约相关）。
        // 之前写成 `this != FUT` 是我按"期货没有个股"想当然了——`MarketSwitchProbe` 当场抓到。
        MarketFeature.NEWS -> true
        // 港美期货只能拼代理（SPDR ETF / 代表股等权 / 同品种等权），A 股走真实 boards()。
        MarketFeature.PROXY_BOARDS -> this != CN
        else -> this == CN
    }

    /** 不支持时给 UI 的统一文案（UI 按 Result.Err 隐藏整块）。 */
    fun unsupported(feature: String): String = "该市场暂不支持$feature（$label 目前只开放行情/分时/日K/搜索）"

    companion object {
        /** `fromKey(DisplayPrefs.marketMode)`：认不出来（旧 prefs 存了怪字符串）就退回 A 股。 */
        fun fromKey(raw: String?): MarketMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CN

        /** 按 secid 的市场号反查；不认识的市场号一律当 A 股（保持既有行为）。 */
        fun of(secid: String): MarketMode {
            val s = secid.trim()
            val head = s.substringBefore('.', "")
            val n = head.toIntOrNull() ?: return CN
            return when (n) {
                116 -> HK
                105, 106, 107 -> US
                // 期货分散在东财的五个市场号里（见 [FUT_MARKET_NOS]）。只认 113 会把
                // `114.im`（铁矿石）、`115.TAM`（PTA）、`142.scm`（原油）全判成 A 股，
                // 落到 TDX 腿去查一个不存在的 6 位代码 —— 症状是"这只票没有行情"，
                // 和"期货本来就没接"一模一样，极难查。8 是早期写进去的通达信风格号，只做兼容。
                in FUT_MARKET_NOS, 8 -> FUT
                else -> CN
            }
        }

        /**
         * 东财期货的市场号集合：`113` 上期/大商/郑商主力、`114` 大商所、`115` 郑商所、
         * `142` 上期能源（原油/低硫燃油/欧线集运）、`225` 广期所（碳酸锂/工业硅/钯）。
         *
         * 实测（2026-11-28，`push2/api/qt/clist/get?fs=m:<n>` 的 `total`）：
         * 113=278、114=302、115=301、142=73、225=66。**同一品种只在它自己的号下有效**：
         * `142.scm` 回"原油主连"，`113.scm` 回 `rc:100 data:null`。
         */
        val FUT_MARKET_NOS: Set<Int> = setOf(113, 114, 115, 142, 225)

        /** 去掉市场号，拿到源侧代码：`116.00700` → `00700`、`8.RB0` → `RB0`。 */
        fun bareCode(secid: String): String = secid.trim().substringAfter('.', secid.trim())

        /** 把裸代码按当前市场重新拼成 secid（期货/港股要补前导零时由调用方给全）。 */
        fun secidOf(mode: MarketMode, code: String): String = mode.marketNo.toString() + "." + code

        /** 给自选页批量分组用：同一市场的 secid 聚在一起、且保持原顺序。 */
        fun groupBy(secids: List<String>): Map<MarketMode, List<String>> = secids.groupBy { of(it) }

        /** 默认自选的 secid 列表（新建/重置自选时用）。 */
        fun defaults(mode: MarketMode): List<String> = mode.defaultWatchlist.map { it.secid }

        /** secid → 展示名（默认自选里有就先用它，避免冷启动看着是空白）。 */
        fun nameHint(secid: String): String? =
            entries.asSequence().flatMap { it.defaultWatchlist.asSequence() }
                .firstOrNull { it.secid == secid }?.name
    }
}

/** 各市场的差异化能力，`supports()` 用它回答问题。 */
enum class MarketFeature {
    TRENDS, BARS, SEARCH, HOT_SEARCH, BOOK, CAPITAL, TRADES,
    /** 真实行业/概念板块（只有 A 股有）。 */
    BOARDS,
    /** 代理板块（港美期货：SPDR ETF / 代表股等权 / 同品种等权）。 */
    PROXY_BOARDS,
    RANK, CONSTITUENTS, BREADTH, NEWS, SCREEN,
}

/**
 * 按当前模式把请求路由到对应仓库。
 *
 * 为什么外面还要包一层而不是让 UI 直接拿 [GlobalRepository]：UI 已经写死
 * `state.repo.detail(secid)` 这一套（自选页、个股页、搜索页都在用），换 repo 实例
 * 会让每个页面的状态键失效（`remember(key)` 里存的是 repo 的返回）。包一层之后
 * repo 身份不变、模式变了自动换腿，页面的 key 仍然是 secid。
 *
 * **按 secid 路由**：`trends/bars/book/detail/capital/trades` 看 secid 的市场号决定腿，
 * 因为详情页可能从搜索结果直接跳到别的市场；`indices/boards/rank/news/breadth/screen`
 * 没有 secid，按当前模式走。
 *
 * 缓存隔离：A 股走 [cn] 自己的 RepoCache，其余市场走各自 [GlobalRepository] 的
 * RepoCache（目录按市场分开、key 也带 tag 前缀），任何一路都不会把另一路的数据读走。
 */
class SwitchableRepository(
    private val modeProvider: () -> MarketMode = { MarketMode.CN },
    private val cn: MarketRepository = runCatching { HybridRepository() }.getOrElse { EastmoneyRepository() },
    private val globalFactory: (MarketMode) -> MarketRepository = { GlobalRepository(it) },
) : MarketRepository, AutoCloseable {

    private val repos = ConcurrentHashMap<MarketMode, MarketRepository>()

    /**
     * 上一次 [quotes] 的缺项说明（UI 可以显示"3 只暂未取到"）。
     * 为什么要暴露成属性而不是塞进 Result：`Result.Ok` 不该携带告警（调用方普遍只判 Ok/Err），
     * 但"少了几只"又必须能被设置页/日志看到，所以单独放一个 @Volatile 字段。
     */
    @Volatile
    var lastQuotesWarning: String? = null
        private set

    init {
        repos[MarketMode.CN] = cn
    }

    /** 当前模式（每次都问 provider，UI 切下拉框后无需重建仓库）。 */
    fun mode(): MarketMode = modeProvider()

    /** 当前模式下真正干活的仓库。 */
    fun active(): MarketRepository {
        val m = mode()
        return repos[m] ?: repos.computeIfAbsent(m) { if (it == MarketMode.CN) cn else globalFactory(it) }
    }

    fun repoFor(mode: MarketMode): MarketRepository =
        repos[mode] ?: repos.computeIfAbsent(mode) { if (it == MarketMode.CN) cn else globalFactory(it) }

    /** 指定 secid 该由谁处理（详情页/搜索跳转用）。 */
    fun repoForSecid(secid: String): MarketRepository = repoFor(MarketMode.of(secid))

    // ---------------------------------------------------------------- MarketRepository

    /**
     * 板块：A 股用真实行业板块（`HybridRepository`），港美期货用**代理**（`GlobalRepository`）。
     *
     * 路由按"当前市场"而不是按 secid —— 板块是**市场的属性**，不是某只票的属性；
     * 这也让 `pageBundle` 的 BOARDS 段在港美期货能落地（以前整段 unsupported）。
     */
    override suspend fun marketBoards(): com.ceres.data.Result<com.ceres.data.MarketBoards> =
        active().marketBoards()

    override suspend fun fundMatch(
        target: com.ceres.data.fund.FundTarget,
        limit: Int,
    ): Result<List<com.ceres.data.fund.FundMatch>> = active().fundMatch(target, limit)

    override suspend fun indices(): Result<List<Quote>> = active().indices()

    /**
     * 外盘期货恒定走 CN 腿（[HybridRepository]），**不随市场模式切换**。
     *
     * 理由：只有 CN 腿实现了新浪 `hf_*` 这条链路；`GlobalRepository(FUT)` 覆的是国内期货
     * （`113.*`），对外盘只能返回默认空实现。期货页的「外盘」这一档看的本来就是外盘，
     * 与当前市场模式无关 —— 让代理固定到 CN 腿，调用方不必（也不该）知道这件事。
     */
    override suspend fun globalFutures(symbols: List<String>): Result<List<com.ceres.data.markets.FuturesQuote>> =
        repoFor(MarketMode.CN).globalFutures(symbols)

    /**
     * 手动刷新：按 secid 分组、各走各的腿（P1-2，2026-12-27）。
     *
     * 旧实现 `active()`：批次里混着港股/美股时，非 A 股的 id 落到 `HybridRepository.manualRefresh`，
     * 那里 `filter { isCnLeg(it) }` 先把它们滤掉 —— 界面上"刷新"按钮点过之后那几只的成交额/量
     * 永远是旧值，且没有任何提示（`docs` 里"按钮必须反应"那条）。
     */
    override suspend fun manualRefresh(secids: List<String>) {
        if (secids.isEmpty()) return
        for ((m, ids) in MarketMode.groupBy(secids)) repoFor(m).manualRefresh(ids)
    }

    /**
     * K 线刷新：**按 secid**，不按当前模式（P1-2）。
     *
     * 旧实现 `active()`：A 股模式下从搜索直接点开一只美股（`105.AAPL` 属"确定标的"，
     * 允许跨市场跳转且不切模式），K 线刷新落到 `HybridRepository.manualRefreshBars`，
     * 它的 `if (!isCnLeg(secid)) return` 是静默 no-op —— 按钮点了没反应，K 线还停在旧值。
     */
    override suspend fun manualRefreshBars(secid: String, klt: Int, limit: Int) =
        repoForSecid(secid).manualRefreshBars(secid, klt, limit)

    /**
     * 分时刷新：同样按 secid（旧实现 `active()` 时跨市场点"重试"会拿到 `Err(foreignSecid)`，
     * 分时图下方那句"该标的不属于 A 股市场的数据源"就是这么来的）。
     */
    override suspend fun refreshTrends(secid: String, days: Int) =
        repoForSecid(secid).refreshTrends(secid, days)

    override suspend fun quotes(secids: List<String>): Result<List<Quote>> =
        // 自选里可能同时有 A 股和港股：按市场分组各走各的腿，再按原顺序拼回去
        // known：调用方没给 secid，空进空出（不是"取不到"）。
        if (secids.isEmpty()) Result.Ok(emptyList()) else {
            val byMode = MarketMode.groupBy(secids)
            if (byMode.size == 1) {
                val (m, ids) = byMode.entries.first()
                repoFor(m).quotes(ids)
            } else {
                val merged = LinkedHashMap<String, Quote>()
                var lastErr: String? = null
                for ((m, ids) in byMode) {
                    val r = repoFor(m).quotes(ids)
                    when (r) {
                        is Result.Ok -> r.value.forEach { merged[it.secid] = it }
                        is Result.Err -> lastErr = r.message
                    }
                }
                // 缺项必须留下痕迹（v1.7.0 B1）：老代码直接 mapNotNull 丢掉，

                val missing = secids.filter { it !in merged }
                if (missing.isNotEmpty()) {
                    lastQuotesWarning = "行情缺 ${missing.size} 只：" + missing.take(5).joinToString("、") +
                        (lastErr?.let { "（$it）" } ?: "")
                } else {
                    lastQuotesWarning = null
                }
                if (merged.isEmpty()) Result.Err(lastErr ?: "行情获取失败")
                else Result.Ok(secids.mapNotNull { merged[it] })
            }
        }

    /**
     * 带估值的报价：**必须覆盖**（P1-1，2026-12-27）。
     *
     * 漏覆盖时包装层继承 `MarketRepository` 的默认体 `= quotes(secids)` —— A 股热路径
     * **设计上不补估值**，于是 AI 分析的 PE 分档拿到 `pe = 0`。
     * （lead 2026-12-27 更正：`QuantOnePage` 不走这条自选估值入口，受影响的是 AI 分析链。）
     * 2026-12-08 那起 P0（"20 只拿到行情、PE 仍是 0/20"）就是从这条默认实现回来的：
     * 真实现 `HybridRepository.quotesWithValuation` 会 `fillValuations(force = true)`，
     * 而当时所有探针都直接 `new HybridRepository()`，照不到"没接线"。
     *
     * 口径与 [quotes] 一致：按市场分组（港美腿没有估值链，走它的默认实现即可）、
     * 按请求顺序拼回；全组失败才 `Err`，部分成功给 `Ok`（缺的几只由调用方按行判断）。
     */
    override suspend fun quotesWithValuation(secids: List<String>): Result<List<Quote>> =
        // known：空入参＝没有查询目标，空出是"没什么可查"，不是取不到行情、也不是字段读错。
        if (secids.isEmpty()) Result.Ok(emptyList()) else {
            val merged = LinkedHashMap<String, Quote>()
            var lastErr: String? = null
            for ((m, ids) in MarketMode.groupBy(secids)) {
                when (val r = repoFor(m).quotesWithValuation(ids)) {
                    is Result.Ok -> r.value.forEach { merged[it.secid] = it }
                    is Result.Err -> lastErr = r.message
                }
            }
            if (merged.isEmpty()) Result.Err(lastErr ?: "行情获取失败")
            else Result.Ok(secids.mapNotNull { merged[it] })
        }

    /**
     * 批量行情 + 缺项：按市场分组、保序、缺项合并（P1-4，2026-12-27）。
     *
     * 旧实现 `active().quotesBatch(secids)` 有两个洞：
     * 1) 只问当前模式的腿 —— 批次里混着别的市场时，那些 id **整段消失**（`quotesBatch` 的
     *    缺项清单由腿自己算，港美腿以前根本没有 `quotesBatch` 覆盖，包装层也不补）；
     * 2) 港美腿的 `PageBundle.missing` 恒空，而自选页的 `absentRows` **只读** `bundle.missing`，
     *    于是"源少回几只"表现为静默少行。
     *
     * 现在的口径：每组的腿各回自己的 `rows/missing`；`rows` 按请求顺序拼回；`missing` 按请求
     * 顺序合并（腿没报的 id 也补一条"该市场腿没返回"，不许静默丢）；全组失败才 `Err`。
     */
    override suspend fun quotesBatch(secids: List<String>): Result<QuoteBatch> {
        if (secids.isEmpty()) return Result.Ok(QuoteBatch(emptyList(), emptyList()))
        val rows = LinkedHashMap<String, Quote>()
        val missing = LinkedHashMap<String, MissingQuote>()
        // 错误必须**按市场**记（counter 2026-12-27 指出的串源缺陷）：早先只留"最后一次失败"，
        // 多腿同时失败时，美股那几只的缺项原因会写成"港股源超时"（`MissingPill` 按 reason 分组

        val errs = LinkedHashMap<MarketMode, String>()
        for ((m, ids) in MarketMode.groupBy(secids)) {
            when (val r = repoFor(m).quotesBatch(ids)) {
                is Result.Ok -> {
                    r.value.rows.forEach { rows[it.secid] = it }
                    r.value.missing.forEach { missing[it.secid] = it }
                }
                is Result.Err -> errs[m] = r.message
            }
        }
        // 所有分组都失败（一条行都没回）：必须是 Err，不能返回"Ok + 一堆缺项"——
        // 那会让调用方把"这批票全没取到"当成"取到了但都缺"，也就是把失败伪装成成功。
        if (rows.isEmpty()) {
            // 全挂时要说清"哪几个腿挂了"，不能只报第一条（counter 2026-12-27：只报"国内源超时"

            val why = if (errs.size <= 1) {
                errs.values.firstOrNull() ?: "行情暂不可达：各市场腿都没有回数据"
            } else {
                "多市场腿都失败（" + errs.entries.joinToString("；") { it.key.label + "：" + it.value } + "）"
            }
            return Result.Err(why)
        }
        // 腿既没回行、也没报缺的 id：补一条，别让它们从两份清单里都消失。
        // reason 取**该 id 所属市场腿自己的**错误，腿没报错才退回通用文案。
        val unreported = secids.filter { it !in rows && it !in missing }.map { id ->
            val m = MarketMode.of(id)
            MissingQuote(
                secid = id,
                reason = errs[m] ?: "该市场腿没返回这只（${m.label}）",
                code = MarketMode.bareCode(id).ifBlank { null },
            )
        }
        return Result.Ok(
            QuoteBatch(
                rows = secids.mapNotNull { rows[it] },
                missing = secids.mapNotNull { missing[it] } + unreported,
            ),
        )
    }


    override suspend fun search(keyword: String, scope: SearchScope): Result<List<SearchHit>> {
        val eff = when {
            scope != SearchScope.ALL -> scope
            SearchScope.looksExact(keyword) -> SearchScope.ALL
            else -> SearchScope.of(mode())
        }
        return active().search(keyword, eff)
    }

    override suspend fun hotSearch(): Result<List<SearchHit>> = active().hotSearch()

    override suspend fun trends(secid: String, days: Int): Result<List<TrendPoint>> =
        repoForSecid(secid).trends(secid, days)

    override suspend fun trendsLive(secid: String, days: Int): Result<List<TrendPoint>> =
        repoForSecid(secid).trendsLive(secid, days)

    /**
     * 日 K 的例外：**美股指数**（`105.DJI/IXIC/INX`）先问 CN 腿。
     *
     * 为什么：`105.*` 默认被路由到 [GlobalRepository]（腾讯），而腾讯对这三只只回 **1 根**
     * （实测 `usfqkline` 一只一行），于是自选页 sparkline 是空的。真正有全历史的是新浪
     * `US_MinKService.getDailyK`（`UsIndexSource`，实测 32 根、末根与 `quotes()` 差 0.00%），
     * 它挂在 [EastmoneyRepository.bars] 的 `klt==101` 分支上——但那条分支在 Global 腿上永远走不到。
     *
     * 三条约束：
     * 1. **只对 `klt == 101`** 生效，其它周期（周/月/分钟）照旧走原路由，避免把腾讯能给的短周期也抢过来；
     * 2. 失败**回落到原路由**，不能因为新浪抽风就让美股指数彻底没有 K 线；
     * 3. 走 CN 腿意味着顺带吃到 [EastmoneyRepository] 的缓存与新浪限速，UI 侧不需要裸调数据源。
     */
    override suspend fun bars(secid: String, klt: Int, limit: Int): Result<List<Bar>> {
        if (klt == 101 && com.ceres.data.sina.UsIndexSource.supports(secid)) {
            val viaCn = repoFor(MarketMode.CN).bars(secid, klt, limit)
            if (viaCn is Result.Ok && viaCn.value.isNotEmpty()) return viaCn
        }
        return repoForSecid(secid).bars(secid, klt, limit)
    }

    override suspend fun book(secid: String): Result<OrderBook> = repoForSecid(secid).book(secid)

    override suspend fun boards(kind: BoardKind, limit: Int): Result<List<Board>> = active().boards(kind, limit)
    override suspend fun boardGroups(kind: BoardKind): Result<List<BoardGroup>> = active().boardGroups(kind)
    override suspend fun boardPage(kind: BoardKind, group: String?, offset: Int, limit: Int): Result<List<Board>> =
        active().boardPage(kind, group, offset, limit)
    override suspend fun boardSearch(keyword: String, kind: BoardKind?): Result<List<Board>> =
        active().boardSearch(keyword, kind)

    /**
     * 资金快照（短线档六个数）：按 secid 市场号路由到具体仓库（那条腿只在 `HybridRepository` 里）。
     *
     * 为什么必须在这里显式写一行：契约默认实现是 `Err("flowSnapshot() not supported")`，
     * 漏掉覆盖时 UI 读到的不是"通达信逐笔不可用"，而是"数据层不支持这个功能" —— 于是短线档
     * 任何票都进不了 ENTRY_ELIGIBLE、池子的 fund/fresh 恒 0，而探针直接 new HybridRepository
     * 时又是 27/27 全过（2026-11-24 盘中就是这么被 quant 发现的）。同类事故见 [financials] 的 KDoc。
     */
    override suspend fun flowSnapshot(secid: String): Result<FlowSnapshot> =
        repoForSecid(secid).flowSnapshot(secid)

    /**
     * 网络切换/恢复：转发给各市场的活仓库（CN 的 HybridRepository 清冷却+重置通达信连接；
     * 港美/期货没有这条腿，返回 0）。
     */
    fun onNetworkChanged(): Int {
        var cleared = 0
        for (r in repos.values) {
            cleared += when (r) {
                is com.ceres.data.HybridRepository -> r.onNetworkChanged()
                else -> 0
            }
        }
        return cleared
    }


    fun pausePrefetch() {
        repos.values.forEach { if (it is com.ceres.data.HybridRepository) it.pausePrefetch() }
    }

    /** 回前台：恢复预取/巡检（与 [pausePrefetch] 成对）。 */
    fun resumePrefetch() {
        repos.values.forEach { if (it is com.ceres.data.HybridRepository) it.resumePrefetch() }
    }

    /**
     * 页面级首屏取数：按 caller 的市场路由（`MARKET` 页要按当前模式走港美源，其余按 secid）。
     *
     * 必须显式覆盖的两个理由（2026-11-24 真机事故）：
     *  1. 默认实现回 `PageBundle.unimplemented`，UI 的 `loadPage` 会**静默回落到逐项调用** ——
     *     页面照常有数据，所以从界面上看不出这里没接（只有 `[REQ]` 诊断行缺失能看出来）；
     *  2. 预取只由 `HybridRepository.pageBundle` 尾部的 `warmFor` 喂任务，回落路径一次都不经过，
     *     于是预取器从上线起没干过活。
     */
    override suspend fun pageBundle(req: com.ceres.data.PageRequest): Result<com.ceres.data.PageBundle> {
        val repo = when (req.caller) {
            // 市场页/榜单/板块这类"整屏"没有具体 secid，按当前模式选仓库
            Caller.MARKET, Caller.QUANT, Caller.HEATMAP -> active()
            else -> req.secids.firstOrNull()?.let { repoForSecid(it) } ?: active()
        }
        return repo.pageBundle(req)
    }

    /**
     * 强制刷新整页：转发到与 [pageBundle] **同一个**仓库（否则会出现"作废了 A 仓的缓存、
     * 又去 B 仓取数"的错配，表现为刷新按钮仍然拿到旧值）。
     */
    override suspend fun refreshPage(req: com.ceres.data.PageRequest): Result<com.ceres.data.PageBundle> {
        val repo = when (req.caller) {
            Caller.MARKET, Caller.QUANT, Caller.HEATMAP -> active()
            else -> req.secids.firstOrNull()?.let { repoForSecid(it) } ?: active()
        }
        return repo.refreshPage(req)
    }

    override fun warmFor(req: com.ceres.data.PageRequest) {
        val repo = req.secids.firstOrNull()?.let { repoForSecid(it) } ?: active()
        repo.warmFor(req)
    }

    override suspend fun rank(kind: RankKind, limit: Int): Result<List<Quote>> = active().rank(kind, limit)

    override suspend fun constituents(boardCode: String, limit: Int): Result<List<Quote>> =
        active().constituents(boardCode, limit)

    override suspend fun constituentsEx(boardCode: String, limit: Int): Result<com.ceres.data.Constituents> =
        active().constituentsEx(boardCode, limit)

    /**
     * 全量成分股（翻页）：**必须显式转发**。
     *
     * 默认实现回 `Err("未接入")`，不转发的话 A 股这条腿永远拿不到全量 →
     * 同业中位数只能退回有偏样本，而"P0 已修"就成了一句空话（默认实现不会编译报错，
     * 只会安静地让 UI 显示"算不出来"）。
     */
    override suspend fun constituentsFull(
        boardCode: String,
        sortBy: com.ceres.data.ConstituentSort,
    ): Result<com.ceres.data.Constituents> = active().constituentsFull(boardCode, sortBy)


    override suspend fun boardsOf(secid: String): Result<List<com.ceres.data.Board>> =
        repoForSecid(secid).boardsOf(secid)


    override suspend fun news(secid: String?, limit: Int): Result<List<NewsItem>> = active().news(secid, limit)

    /**
     * 公告风险：港美/期货没有巨潮这一套法定披露渠道，**路由要给出明确拒绝**而不是转给
     * 一个接不住的实现（`SwitchableRepository` 只转发，漏了这行就会出现"跨市场能力矩阵门"
     * 里记的那类 EN-ERR：界面说"该数据源暂未提供"其实就是没人接）。
     */
    override suspend fun announceRisk(secid: String, days: Int): Result<com.ceres.data.risk.AnnounceRisk> =
        active().announceRisk(secid, days)


    override suspend fun newsPage(page: Int, limit: Int, secid: String?): Result<List<NewsItem>> =
        active().newsPage(page, limit, secid)


    override suspend fun flashNews(limit: Int): Result<List<NewsItem>> =
        when (val m = mode()) {
            // 快讯（见闻/金十）只有 A 股口径这条链，CN 腿才真有实现。
            MarketMode.CN -> repoFor(MarketMode.CN).flashNews(limit)
            // 海外**不许**混入国内快讯（lead 2026-12-27 复核要求）：港美自己的资讯走 `news()`，
            // 快讯没有对应腿 —— 与其静默给空、或塞一堆 A 股快讯，不如显式 Err：
            // `NewsBrief` 会把它记进 `missing`（"快讯(见闻/金十)"），界面上能看见"这一块没取到"。
            else -> Result.Err("${m.label}没有快讯源：见闻/金十只覆盖 A 股口径，不混用国内快讯")
        }


    override suspend fun dividends(secid: String): Result<List<com.ceres.data.DividendRecord>> =
        repoForSecid(secid).dividends(secid)

    /** 分红记录（带空缺原因）：同样按 secid 所属市场路由，指数/无记录由实现方说清。 */
    override suspend fun dividendsEx(secid: String, limit: Int): Result<com.ceres.data.DividendList> =
        repoForSecid(secid).dividendsEx(secid, limit)

    override suspend fun breadth(): Result<Breadth> = active().breadth()

    override suspend fun detail(secid: String): Result<StockDetail> = repoForSecid(secid).detail(secid)

    override suspend fun trades(secid: String, count: Int): Result<List<Trade>> =
        repoForSecid(secid).trades(secid, count)

    override suspend fun capital(secid: String): Result<Capital> = repoForSecid(secid).capital(secid)

    /**
     * 财报按 secid 的市场号路由：A 股走东财 F10，港美股走 [GlobalRepository]。
     * 默认实现是 `Result.Err`，**忘了覆盖就会静默显示"该市场暂不提供财报"** —— 这正是
     * 第一版 metrics 页整段空白的原因（UI 端拿不到数据却以为是数据源没有）。
     */
    override suspend fun financials(secid: String): Result<FinancialReport> =
        repoForSecid(secid).financials(secid)

    /** 批量财报摘要：按当前活跃仓库转发（多市场的批量语义暂未定义，先只给单仓库）。 */
    override suspend fun fundamentals(secids: List<String>): Result<Map<String, com.ceres.data.FundamentalBrief>> =
        active().fundamentals(secids)

    override suspend fun screen(filter: ScreenFilter): Result<List<Quote>> = active().screen(filter)

    override fun instanceLabel(): String {
        val leg = runCatching { active().instanceLabel() }.getOrDefault("?")
        return javaClass.simpleName + "→" + leg
    }

    override fun cacheStats(): String {
        val head = "模式=" + mode().label + " · " + active().cacheStats()
        // 只把"有内容"的其他市场也带上，否则设置页会被四行一样的空统计塞满
        val others = MarketMode.entries.filter { it != mode() }
            .mapNotNull { m -> repos[m]?.let { m to it.cacheStats() } }
            .filter { (_, s) -> !s.contains("条目 0") && !s.contains("未命中 0") }
        if (others.isEmpty()) return head
        return head + others.joinToString("") { (m, s) -> "\n" + m.label + "：" + s }
    }

    override fun cacheClear() {
        repos.values.forEach { it.cacheClear() }
        cn.cacheClear()
    }

    /**
     * 缓存能力：CACHE 是全市场共享的一份磁盘缓存（各腿都指同一个 cacheDir），
     * 所以清空要清所有腿；配额读/写走 CN 腿即可（它们配额也共享同一个 [RepoCache]）。
     * 拿 CN 腿的能力而不是自己造一个，避免出现"UI 赋值一份分母不同的配额"。
     */
    override val cacheAdmin: com.ceres.data.CacheAdmin? get() {
        val base = cn.cacheAdmin ?: return null
        return object : com.ceres.data.CacheAdmin {
            override fun clearCache(): Long {
                var freed = 0L
                (repos.values.mapNotNull { it.cacheAdmin } + base).forEach { freed += it.clearCache() }
                return freed
            }
            override fun quotaBytes(): Long = base.quotaBytes()
            override fun setQuotaBytes(bytes: Long) = base.setQuotaBytes(bytes)
            override fun quotaIsAuto(): Boolean? = base.quotaIsAuto()
            override fun setQuotaAuto(on: Boolean) = base.setQuotaAuto(on)

            override fun memoryLine(): String? = active().cacheAdmin?.memoryLine()
            override fun storageLine(): String? = active().cacheAdmin?.storageLine()

            /**
             * perf 报告同样只报当前激活市场（与 [memoryLine] 一个口径）。
             *
             * 少了这一行转发，设置页「性能报告」卡在真机上永远是空的 —— 因为 UI 只认
             * `CacheAdmin.perfReports()`（不许 `as? HybridRepository`），而外面这层
             * 包装类不转发就等于接口默认实现 null。
             */
            override fun perfReports(): String? = active().cacheAdmin?.perfReports()
        }
    }

    /** 计数器只报当前激活市场的账（与 [cacheAdmin] 同一口径：跨市场相加没有意义）。 */
    override fun cacheCounters(): CacheCounters? = active().cacheCounters()

    override fun quoteDiagnostics(): com.ceres.data.QuoteDiagnostics = active().quoteDiagnostics()
    override fun cacheSummaryLine(): String? = active().cacheSummaryLine()
    override fun cacheDetailLine(): String? = active().cacheDetailLine()

    // ── 同步访问器 / 直读本地快照：**必须逐条转发** ───────────────────────────────
    // 背景（2026-11-28 审计）：这些方法在 `MarketRepository` 里的默认实现是"空/无操作"
    // （`cachedQuotes` 返回 `emptyList()`、`prefetchCharts` 是空函数、`miniSeries` 是
    // `Err("miniSeries() not supported")`）。包装类不转发时，**症状不是报错而是"没数据"**：
    // 冷启动首帧拿不到本地快照（页面先白一下）、图上不再预取邻近窗口、详情页的
    // "最近一次成功值"永远空 —— 这些都被当成"慢"而不是"没接线"，所以藏了很久。
    //
    // 原则：按 secid 读的走 `repoForSecid`（港美 secid 必须落到港美仓的缓存），
    // 与市场整体相关的（债券池、内存报告、筛选）走 `active()`，与既有 `cacheCounters`
    // "只报当前激活市场"的口径保持一致。

    override fun cachedQuotes(secids: List<String>): List<Quote> {
        if (secids.isEmpty()) return emptyList()
        // 一次查询可能跨市场（自选里 A 股 + 港股），所以按仓分组各取各的，再按请求顺序还原。
        val bySecid = LinkedHashMap<String, Quote>()
        for ((repo, ids) in secids.groupBy { repoForSecid(it) }) {
            for (q in runCatching { repo.cachedQuotes(ids) }.getOrDefault(emptyList())) bySecid[q.secid] = q
        }
        return secids.mapNotNull { bySecid[it] }
    }

    override fun cachedDetail(secid: String): StockDetail? =
        runCatching { repoForSecid(secid).cachedDetail(secid) }.getOrNull()

    override fun cachedTrends(secid: String, days: Int): List<TrendPoint> =
        runCatching { repoForSecid(secid).cachedTrends(secid, days) }.getOrDefault(emptyList())

    override fun cachedTrendsMemory(secid: String, days: Int): List<TrendPoint> =
        runCatching { repoForSecid(secid).cachedTrendsMemory(secid, days) }.getOrDefault(emptyList())

    override fun cachedBars(secid: String, klt: Int): List<Bar> =
        runCatching { repoForSecid(secid).cachedBars(secid, klt) }.getOrDefault(emptyList())

    override fun cachedBonds(): List<com.ceres.data.bond.ConvertibleBond> =
        runCatching { active().cachedBonds() }.getOrDefault(emptyList())

    override fun residentQuote(secid: String): Quote? =
        runCatching { repoForSecid(secid).residentQuote(secid) }.getOrNull()

    override fun residentReport(): String = runCatching { active().residentReport() }.getOrDefault("")

    override fun memoryReport(): String = runCatching { active().memoryReport() }.getOrDefault("")

    override fun threadReport(): String = runCatching { active().threadReport() }.getOrDefault("")

    override fun enforceMemory(keep: List<String>): String =
        runCatching { active().enforceMemory(keep) }.getOrDefault("")

    override fun prefetchCharts(secid: String, klt: Int, neighbours: List<String>) {
        if (secid.isBlank()) return
        runCatching { repoForSecid(secid).prefetchCharts(secid, klt, neighbours) }
    }

    override suspend fun miniSeries(secid: String): Result<MiniSeries> =
        repoForSecid(secid).miniSeries(secid)

    /**
     * 筛选：透传到当前市场那一仓。
     *
     * 不转发也能跑（默认实现会回落 `screen()`），但会**丢掉 `ScreenResult.note` 与
     * `diskSkipped`** —— 而 `note` 正是"只取了前 N 只候选、剩下没扫"的唯一告知渠道。
     */
    override suspend fun screenEx(filter: ScreenFilter): Result<ScreenResult> = active().screenEx(filter)

    override suspend fun warmup(watchlist: List<String>) {

        active().warmup(watchlist.filter { MarketMode.of(it) == mode() })
    }

    override suspend fun probeLatency(): Map<String, LatencySample> = active().probeLatency()

    // ---- 同花顺「特色数据」三件：只有 A 股有，港美/期货诚实拒绝 ----
    //
    // 2026-11-29：契约里这三个方法此前**没有任何实现方转发**，切到港美时调用会落到契约默认体

    // 现在明确分开：A 股转发给 `HybridRepository`，非 A 股用 `mode.unsupported()` 说人话。

    override suspend fun limitUpLadder(
        date: String,
    ): Result<com.ceres.data.hithink.LimitUpLadder> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("连板天梯"))
        return repoFor(mode).limitUpLadder(date)
    }

    override suspend fun anomalies(
        secids: List<String>,
    ): Result<com.ceres.data.hithink.AnomalyList> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("个股异动原因"))
        return repoFor(mode).anomalies(secids)
    }

    override suspend fun dragonTiger(
        date: String,
    ): Result<com.ceres.data.hithink.DragonTigerList> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("龙虎榜"))
        return repoFor(mode).dragonTiger(date)
    }

    /**
     * 派生矩阵只有 A 股本地库有（港美/期货是别人的腿，没有这张表）。
     * 非 CN 一律 `Err`，理由同契约层：空 `Ok` 会被读成"筛过了，全都不满足"。
     */
    override suspend fun derivedScan(
        predicate: (secid: String, row: com.ceres.data.localdb.DerivedMatrix.Row) -> Boolean,
    ): Result<com.ceres.data.localdb.DerivedMatrix.ScanResult> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("派生量"))
        return repoFor(mode).derivedScan(predicate)
    }

    override suspend fun derivedRows(
        secids: List<String>,
    ): Result<com.ceres.data.localdb.DerivedMatrix.RowsResult> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("派生量"))
        return repoFor(mode).derivedRows(secids)
    }

    /**
     * 派生矩阵的就绪度/重建：**必须透传**（2026-12-22 实机踩到）。
     * `state.repo` 是 SwitchableRepository，而它只覆盖了 derivedScan；另外两个走接口默认实现
     * → 真实画廊返回 `derivedStatus() not supported` / `derivedRebuild() not supported`：
     * 量化页永远拿不到 derivedReady、设置页「重建派生矩阵（GPU 自检）」按钮直接失败。
     */
    override suspend fun derivedStatus(): Result<com.ceres.data.localdb.DerivedMatrix.Ready> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("派生量"))
        return repoFor(mode).derivedStatus()
    }

    override suspend fun derivedRebuild(): Result<String> {
        val mode = modeProvider()
        if (mode != MarketMode.CN) return Result.Err(mode.unsupported("派生量"))
        return repoFor(mode).derivedRebuild()
    }

    override fun close() {
        (cn as? AutoCloseable)?.runCatching { close() }
        repos.values.forEach { (it as? AutoCloseable)?.runCatching { close() } }
        repos.clear()
    }
}
