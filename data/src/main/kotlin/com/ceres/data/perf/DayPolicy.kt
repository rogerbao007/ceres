package com.ceres.data.perf
import com.ceres.data.units.FastDouble

import com.ceres.data.MarketMode
import com.ceres.data.clock.MarketClock
import com.ceres.data.gate.SourceRegistry
import com.ceres.data.gate.SourceSpec
import com.ceres.data.local.SkeletonStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL


object DayPolicy {

    /** 一个人能认知的数据集；策略按它下发，不按"接口"下发（接口是实现的细节）。 */
    enum class Dataset(val label: String) {
        QUOTES("自选/行情报价"),
        TRENDS("分时"),
        BARS("K 线"),
        RANK("榜单"),
        BOARDS("板块"),
        NEWS("资讯"),
        GLOBAL("外盘/港美股"),


        // 最后一格）。加档的代价（腿表 7→10 张，含条件选股 SCREEN；sources_check/cache_check 各一条规则、

        //
        // 两个档的**语义不同**，别看成都一样：
        //  - BOND 有真轮转（东财 datacenter → 新浪 hq.sinajs 两条腿，`BondRepository.sources`），
        //    所以它照常进候选表、照常建计划（intervalSec=0：按需刷新，不轮询）；
        //  - FUND **没有**候选表：基金走的是自有客户端（小倍养基 REST / fund.eastmoney.com
        //    静态页），按 `fund/FundSource.kt` 的 KDoc 它们**故意不进 NetGate**（不同服务商、
        //    量极低、混进行情限流只会互相拖累）。所以 FUND 的腿由 `SourceAdmin` 的
        //    「计划外腿」登记，只做**展示**，不参与轮转、也不造假计划。
        BOND("可转债"),
        FUND("基金"),

        SCREEN("条件选股"),
    }

    /** 源的健康度。`DEGRADED` = 能连上但慢/空（限流迹象），`DOWN` = 连不上或被拒。 */
    /**
     * 源健康度。
     *
     * [UNKNOWN] 是 v1.9.11 新增的：**"没测"不等于"挂了"**。
     * 真机日志里出现过 `tdx=挂(0ms) · 今日降级：tdx 没有探针定义` —— 体检没覆盖它，
     * 结果从启动第一秒就把一条本来能用的腿降级掉，等于自己砍掉一半的对冲能力。
     * 所以缺探针时一律记 UNKNOWN：不参与降级决策（照常排在候选里），只是不享受"健康"加成。
     */
    enum class Status { OK, DEGRADED, DOWN, UNKNOWN }

    data class SourceHealth(val source: String, val status: Status, val ms: Long, val msg: String = "")

    /**
     * 一个数据集当天的计划。
     *
     * @param primary 首选源（`tdx` / `em` / `tencent` / `sina` / `ths` / `local`）
     * @param secondary 备选源（primary 空跑时按它降级）
     * @param intervalSec 目标刷新间隔（秒），0 = 不做周期性刷新
     * @param maxConcurrent 该数据集允许的并发请求数
     * @param allowRealtime 是否允许"实时档"（≤1s）。只有首选源是 TDX 时才允许：
     *   HTTP 源在 1s 档会直接撞限流，实测腾讯/新浪 1s×N 只 30 秒就开始 403/空体。
     */
    data class Plan(
        val dataset: Dataset,

        val market: MarketMode = MarketMode.CN,
        val primary: String,
        val secondary: String?,
        val intervalSec: Int,
        /** 诊断口径（只进 `table()`/腿表，**没有任何代码按它限流**），见类 KDoc 末段。 */
        val maxConcurrent: Int,
        val allowRealtime: Boolean,
        val note: String,

        val rotation: List<String> = emptyList(),
        /** 诊断口径：一次全量要发几个请求（按 `SpecItems` 与候选源的单请求上限算）。不参与调度。 */
        val requestsPerFull: Int = 1,
        /**
         * 诊断口径：当前源组合下**最快**能做到几秒刷新（见 [computeFastestSec]）。
         * 只在 `table()`/腿表里展示；真正下发间隔的是 [intervalSec]，别拿这个当刷新率。
         */
        val fastestRefreshSec: Double = 0.0,
    )


    const val START_DELAY_MS = 2_000L

    /** 整轮体检硬超时。超时的源按"没测到"处理，不阻塞首屏。 */
    const val BUDGET_MS = 3_000L

    /** 体检没跑完时的补测间隔。 */
    const val RETRY_GAP_MS = 10_000L

    /** 体检并发。**不可能是 4**：体检要 4 个域名同时新连接，会和首屏抢出口带宽。 */
    const val PROBE_CONCURRENCY = 2


    const val REALTIME_MAX = 6

    /** 被预算挤下来的数据集改用的间隔。5s：比 3s 省 40% 请求，肉眼仍算"在动"。 */
    const val OVERFLOW_INTERVAL_SEC = 5
    private const val PER_REQUEST_TIMEOUT_MS = 1_200

    /** 体检候选源，顺序即"我们心里的优先级"（真正排序由体检结果决定）。 */
    private val SOURCES = listOf(
        "tdx", "em-push2", "em-his", "em-news", "tencent", "sina", "ths",
        // K 线家族（2026-11-24 接）：体检各发一个最小请求，否则它们永远是"未测"，
        // 腿表里显示"可用 未测"、降级链却把它们跳过（说反话的老毛病）。
        "tencent-hk-bar", "sina-cn-bar", "sina-us-bar",
        // 2026-11-24 接：分时腿要体检，否则腿表永远"未测"。
        // 百度（`baidu`）只在 BOOK 上用，而 BOOK 不在 DayPolicy 的 7 个数据集里，
        // 所以它**不进这张表**（不体检、不排期），只由 `HybridRepository` 的 BOOK 腿显式调用。
        "ths-trends",
        "sina-hk-trend",
        // 2026-11-25 接：东财港美 F10（公司资料/分红）。它不服务 7 个数据集里的任何一个，

        "em-f10",
    )

    /**
     * 每个数据集的候选源（源 id 与 `SourceRegistry.byId` 一致）。
     *
     * 顺序不是"谁最重要"，而是"谁**便宜**"：TDX 是二进制协议、无 HTTP 头开销、无 WAF，
     * 排第一；东财 push2 能给批量（一次 50 只）但会被 WAF 按路径封，排第二；
     * 腾讯/新浪单只最便宜但要逐个发，放后面。
     */
    /**
     * A 股各数据集的**闸门腿轮转顺序**（唯一路由口径）。腿表展示元数据（代码腿 / Key 腿 / 计划外腿 /
     * 未接线 UNWIRED）统一在 `com.ceres.data.LegRegistry` 维护，并直接读本表生成候选腿：
     * `DayPolicy.CANDIDATES` + `LegRegistry.OVERFLOW` = `SourceAdmin.legs()` 的完整清单，
     * 所以本表的每一条候选都会出现在腿表，反之腿表里不会多出路由里没有的"幽灵腿"。
     */
    private val CANDIDATES: Map<Dataset, List<String>> = linkedMapOf(
        // sina-us / sina-hk 排在腾讯之后、新浪 A 股腿之前：它们是"港美专用"的批量腿，
        // 塞在 sina 后面永远轮不到（sina 的 A 股 parser 对 25/38 列的港美行必然失败，等于白跑一次）。


        // 摆在 tdx 之后：tdx 是二进制传输（80 只/105ms、无配额），同花顺是 HTTP（20 只/89ms、配额未公开）。

        // 以前 `sina-us`/`sina-hk` 挂在 A 股 QUOTES 上，切到港股时 A 股的首选顺序被拿去用，
        // 表现就是"切过去先愣一下再降级"。现在港美各在 CANDIDATES_HK/CANDIDATES_US。

        // 应该非常稳」。所以实时行情的首腿固定 tdx、第二腿固定 tencent，KEY 腿（hithink）退到第三位
        // ——**T0 不再无条件压过 T1**：T0 只有"确有该数据集能力且 T1 全失败"时才顶上来

        // ①TDX 是本地 socket（80 只快照 105ms、增量 0x0547 38ms）；②它不受 IP 封禁约束
        // （我们没在任何一轮里见过它被 RST）；③HTTP 腿（em-push2/em-his）在真机上一直
        // `unexpected end of stream`。
        // 保险：`validate` 闸门不动（TDX 串码/全 0 已被 `requireKnown`/`requireSane` 拦），
        // 另加跨源对拍（`HybridRepository.crosscheckQuotes`）——TDX 与腾讯偏差 >1% 记一条 warn，不阻断。
        Dataset.QUOTES to listOf("tdx", "tencent", "hithink", "em-push2", "sina"),

        // 同花顺分时退到最后（免 key、240 点/10KB，但每秒 2 次的上限不如前两条能扛突发）：
        // 但只给当天且只覆盖 A 股，所以排在 tdx 之后、em-push2（能多日）之前。
        // 港股分时第二腿跟在同花顺后面：tdx/em-push2/ths-trends 都只覆盖 A 股，
        // `sina-hk-trend` 只认 116.*，所以它排在最后不影响 A 股那三腿（同 K 线家族"按市场隔离"的处理）。
        // 港股分时腿（sina-hk-trend）已移到 CANDIDATES_HK：它只认 116.*，留在 A 股链上
        // 只会让 A 股分时每轮多一次注定失败的分支（rank() 里它永远按"未测"排在后面，白占一位）。
        // 分时同 QUOTES：tdx 首腿、腾讯紧跟（腾讯 `minute/query` 给 A 股分时且与快照同一套解析），
        // 之后才是 em-push2（能多日）与同花顺分时（免 key、240 点/10KB、每秒 2 次）。
        Dataset.TRENDS to listOf("tdx", "tencent", "em-push2", "ths-trends"),

        // EastmoneyRepository/GlobalRepository 内做），所以放最后一位，绝不抢 tdx/em-his 的首腿。
        // A 股日/周/月线的 HTTP 首腿是同花顺（有 Key 时），tdx 仍是二进制首腿、em-his 兜底。

        // 三条新腿是**按市场**生效的（tencent-hk-bar 只认 116.*、sina-us-bar 只认 105/106/107.*、
        // sina-cn-bar 只认 0./1.），所以它们排在一起不会互相挡：港股的票到不了 sina-cn-bar。
        // 为什么放在 em-his 之后：em-his 一次能给 800 根（含成交额+换手），三条新腿只做"没有它时"的兜底；
        // 为什么放在 tushare 之前：tushare 有小时级额度，是校核腿，不能抢首腿。
        // 三条 HTTP K 线腿现在各自只出现在自己市场的表里（tencent-hk-bar→HK、sina-us-bar→US、
        // sina-cn-bar→CN）。以前混在一张表里靠"市场号不匹配自然会失败"兜着，那是拿失败换隔离。
        Dataset.BARS to listOf("hithink", "tdx", "em-his", "sina-cn-bar", "tushare"),
        Dataset.RANK to listOf("em-push2", "sina"),
        Dataset.BOARDS to listOf("em-push2", "sina"),
        Dataset.NEWS to listOf("em-news", "ths"),
        // 转债：真实腿就是这两条（`BondRepository.sources = listOf(EastmoneyBondSource, SinaBondSource)`），
        // 顺序与之一致。**不要**把集思录写进来 —— 它只在转债页显式触发（perf 硬拒预取），
        // 写进候选表等于让轮转去撞它 0.2 QPS 的限流；它走「计划外腿」展示。
        Dataset.BOND to listOf("em-dc", "sina"),
        // 条件选股：腿在 `HybridRepository.screenEx` 里显式写死（`SourceMatrix.Api.SCREEN`）——
        // 先 TDX（能扫全），TDX 拿不到才问东财。**顺序优先、不竞速**，理由见那里。
        // 这张表只用来把两条腿摆进腿表/仪表板与轮转起点，不驱动定时器（plan 的 intervalSec=0）。
        Dataset.SCREEN to listOf("tdx", "em-push2"),
        // 基金：**故意留空**（见枚举处的长注释）。空表 = 不建计划，腿由计划外登记补。
        // `GLOBAL`（外盘/港美股）**不在 CN 表里**：A 股没有这个数据集。留一行空表会让
        // `rebuildPlans` 建出一份 primary="-" 的计划，诊断里多一行假数据。
        // 港美的 GLOBAL 在 CANDIDATES_HK / CANDIDATES_US / CANDIDATES_FUT。
    )

    /**
     * 港/美/期货的候选表。**必须用 [ids] 而不是 `listOf`**：`tools/sources_check.py` 的
     * R4 是从第一个 `CANDIDATES` 出现处切到文件尾、再用 `Dataset\.X to listOf(...)` 抽顺序的，
     * 同文件里再加几张 `to listOf(...)` 会被它一起抽走（把 CN 的顺序算成港美的）。
     * 用 `ids(...)` 写市场表，R4 只认 CN 表；R2/R3/R5/R6 那边同步加了市场表解析。
     */
    private fun ids(vararg list: String): List<String> = list.toList()


    private val CANDIDATES_HK: Map<Dataset, List<String>> = linkedMapOf(
        // 腾讯 hk 是最便宜的（一次可拼多只），新浪港股是它的备份。
        // tushare 不在这两行：它在港美 QUOTES/GLOBAL **没有额度**（只有 `daily` 宽松，
        // 其余接口 1 次/小时；`hk_daily`/`us_daily` 也是低频）。挂在报价行上是"选了一条
        // 打不通的腿"，`caps_check.py` C6 会报。它只在 BARS 行当低频 KEY 腿（见下）。
        Dataset.QUOTES to ids("tencent", "sina-hk", "em-push2"),
        // 港股分时：新浪 hk 分时（tencent 的 minute/query 也认 hk00700，但只给累计量、无均价）。
        Dataset.TRENDS to ids("sina-hk-trend", "tencent"),
        Dataset.BARS to ids("tencent-hk-bar", "em-his", "tushare"),
        // 港股资讯：东财 `np-listapi` 认 `mTypeAndCode=116.00700`（2026-11-26 实测回文章），
        // 与 A 股同一个源、同一套 8 条/页限制，所以不新增源。
        Dataset.NEWS to ids("em-news"),
        Dataset.GLOBAL to ids("tencent", "sina-hk"),
    )

    /** 美股：腾讯 us / 新浪 gb_ 两条，东财 push2 对 105.* 也认但常被 WAF。 */
    private val CANDIDATES_US: Map<Dataset, List<String>> = linkedMapOf(
        // 同港股：tushare 无美股报价额度，别往上提（只有 BARS 行有 `us_daily`）。
        Dataset.QUOTES to ids("tencent", "sina-us", "em-push2"),
        Dataset.TRENDS to ids("sina-us", "tencent"),
        // `sina-us-index` 只认美股指数（`105.DJI/100.DJIA` 那一族，见 `UsIndexSource.SYMBOLS`），
        // 对个股 `supports()` 为假、直接被跳过，所以放在这里不会干扰个股链；
        // 排在 `tushare` 之后是因为它 1 QPS/burst 1：能走到它就说明前四条都没给指数（正常不该走到）。
        Dataset.BARS to ids("sina-us-bar", "tencent", "em-his", "tushare", "sina-us-index"),
        // 美股资讯：东财 np-listapi 认 `105.AAPL`；Finnhub 是"有 Key 时的英文原文"备胎（排在后面）。
        Dataset.NEWS to ids("em-news", "finnhub"),
        Dataset.GLOBAL to ids("tencent", "sina-us"),
    )


    private val CANDIDATES_FUT: Map<Dataset, List<String>> = linkedMapOf(
        Dataset.QUOTES to ids("sina-hf", "em-push2"),
        Dataset.TRENDS to ids("sina-hf"),
        Dataset.BARS to ids("sina-hf"),
        // 期货资讯：东财 `np-listapi` 的 `mTypeAndCode` **认合约码 113.rbm**（2026-11-26 实测回 220 条，
        // 首条是"45家钢企联署控产降库存"，内容确实与该合约相关）。这条不是新增源，与港股/美股同一套。
        //
        // 为什么必须补这一行（而不是把 `MarketMode.supports(NEWS)` 改成 false）：
        // `DayPolicy.rebuildPlans` 只给"候选表非空"的数据集建计划，而期货页的资讯块**已经在渲染**
        // （单个空块）。supports()=true 却无腿，等于代码自己前后矛盾；把它改 false 是用文档迎合代码，
        // 界面上那一块会从"有块"变成"空块"——那是退步。`tools/parity_check.py` 的 P2 就是钉这条。
        Dataset.NEWS to ids("em-news"),
        Dataset.GLOBAL to ids("sina-hf", "em-push2"),
    )

    /**
     * 某个市场、某个数据集的候选源（顺序 = 我们心里的优先级）。
     *
     * 这是**唯一**的"数据集 × 市场 → 源"入口：`rotationOf` 与所有诊断出口都走它，
     * 别再在别处写 `CANDIDATES[dataset]`（那样等于把隔离又打回全局一张表）。
     */
    fun candidatesFor(dataset: Dataset, market: MarketMode): List<String> = when (market) {
        MarketMode.CN -> CANDIDATES[dataset].orEmpty()
        MarketMode.HK -> CANDIDATES_HK[dataset].orEmpty()
        MarketMode.US -> CANDIDATES_US[dataset].orEmpty()
        MarketMode.FUT -> CANDIDATES_FUT[dataset].orEmpty()
    }

    /** 一份计划的身份：数据集 × 市场。落盘、诊断、UI 查询都用它当键。 */
    data class PlanKey(val dataset: Dataset, val market: MarketMode)

    /** 探针用的源 id → `SourceRegistry` 的 spec（拿超时/单请求上限/是否需要新连接）。 */
    private fun specOf(source: String): SourceSpec? = SourceRegistry.byId(source)

    /**
     * 一次全量刷新要发几个请求。
     *
     * 为什么按 [SpecItems] 而不是 `maxBatch`：`maxBatch` 是接口参数允许多少，`maxItemsPerRequest`
     * 是**实测塞多了会被静默截断**的那个数（新浪 `gb_` 塞 50 只只回 30 行）。用后者算才是真的。
     */
    /**
     * 每个数据集"一次全量"要处理多少标的。这决定了一件很实际的事：
     * 自选 20 只要拼批（东财 push2 一次 50 只 → 1 个请求；新浪单只 → 20 个请求），
     * 而个股分时/K 线永远只有 1 只。用错这个数会把"最快刷新间隔"算成假数。
     */
    private fun itemsOf(dataset: Dataset): Int = when (dataset) {
        Dataset.QUOTES, Dataset.GLOBAL -> 20
        else -> 1
    }

    private fun requestsFor(source: String, items: Int): Int {
        val per = specOf(source)?.itemsPerRequest ?: 1
        return if (per <= 0) items else (items + per - 1) / per
    }

    /**
     * 这个数据集最快能几秒刷一次。
     *
     * 算法：`requests / maxQps`（QPS 是稳态上限，不是突发桶），再加 0.1s 的调度余量；
     * 多源轮转时取**最慢的那个源**能撑住的间隔（不然轮转到它就掉链子）。
     * 这是下限推导，实测值可能更慢（WAF/网络），所以探针里会同时给实测。
     */
    private fun computeFastestSec(sources: List<String>, items: Int): Double {
        if (sources.isEmpty()) return 0.0
        var worst = 0.0
        for (src in sources) {
            val spec = specOf(src) ?: continue
            val reqs = requestsFor(src, items)
            val sec = reqs / spec.maxQps.coerceAtLeast(0.1) + 0.1
            if (sec > worst) worst = sec
        }
        return worst
    }

    /** 探针目标：每源一个最小请求。返回 null = 该源不适用（例如 TDX 由调用方注入）。 */
    private val PROBES: Map<String, String> = linkedMapOf(
        // 东财：单票行情，字段裁到最少（f2 现价、f12 代码），响应 < 200B
        "em-push2" to "https://push2.eastmoney.com/api/qt/stock/get?secid=1.600519&fields=f43,f57,f58&ut=fa5fd1943c7b386f172d6893dbfba10b",
        // 腾讯：单票行情（GBK 文本，几十字节）
        "tencent" to "http://qt.gtimg.cn/q=sh600519",
        // 新浪：单票行情（GBK，需要带尾斜杠的 Referer，否则 403）
        "sina" to "https://hq.sinajs.cn/list=sh600519",
        // 东财 K 线（体检它是因为 BARS 数据集的备选源就是它）
        "em-his" to "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=1.600519&klt=101&fqt=1&lmt=5&fields1=f1&fields2=f51,f53&ut=fa5fd1943c7b386f172d6893dbfba10b",
        // 东财资讯（NEWS 数据集首选）
        "em-news" to "https://np-listapi.eastmoney.com/comm/web/getListInfo?client=web&biz=web_news&column=347&limit=5&type=1",
        // 同花顺：单票分钟线（JSONP，实测不需要 hexin-v cookie）
        "ths" to "https://d.10jqka.com.cn/v6/time/hs_600519/last.js",
        "ths-trends" to "https://d.10jqka.com.cn/v6/time/hs_600519/last.js",
        "sina-hk-trend" to "https://quotes.sina.cn/hk/api/openapi.php/HK_MinlineService.getMinline?symbol=00700&type=1&day=1",
        // K 线家族：各取 5 根（响应 1–3KB；美股那条即使只取 5 根也会回全量，
        // 所以体检时用 5 根只是"能通就算 OK"，真正的截断在 SinaUsDailyBar 里做）
        "tencent-hk-bar" to "https://ifzq.gtimg.cn/appstock/app/hkfqkline/get?param=hk00700,day,,,5,qfq",
        "sina-cn-bar" to "https://quotes.sina.cn/cn/api/json_v2.php/CN_MarketDataService.getKLineData?symbol=sh600519&scale=240&ma=no&datalen=5",
        "sina-us-bar" to "https://stock.finance.sina.com.cn/usstock/api/jsonp.php/var%20t=/US_MinKService.getDailyK?symbol=AAPL&___qn=3",
        // 美股**指数**日K（唯一腿）：symbol 必须带点前缀 `.dji`，不带点的是个股（走 sina-us-bar）。
        // 体检用 `.dji` 而不是 AAPL —— 这条腿的存在理由就是"个股那条路对指数只回 62 字节空包"。
        "sina-us-index" to "https://stock.finance.sina.com.cn/usstock/api/jsonp.php/var%20t=/US_MinKService.getDailyK?symbol=.dji&___qn=3",
        // 港美 F10：取 1 行公司资料（响应 ~2.7KB），能通即算 OK
        "em-f10" to "https://datacenter.eastmoney.com/securities/api/data/v1/get?reportName=RPT_HKF10_INFO_ORGPROFILE&columns=SECUCODE,SECURITY_NAME_ABBR&pageNumber=1&pageSize=1&filter=(SECUCODE%3D%2200700.HK%22)",
    )


    @Volatile
    private var dirOverride: File? = null

    @Volatile
    private var skel: SkeletonStore? = null

    /** 由仓库注入缓存目录（`HybridRepository`/`AppState` 初始化时调一次）。 */
    fun bindDir(dir: File?) {
        dirOverride = dir
        skel = null
    }

    private fun store(): SkeletonStore {
        skel?.let { return it }
        synchronized(this) {
            skel?.let { return it }
            val base = dirOverride ?: run {
                val tmp = System.getProperty("java.io.tmpdir")
                if (tmp.isNullOrBlank()) File("ceres-day-policy") else File(tmp, "ceres-day-policy")
            }
            return SkeletonStore(File(base, "day-policy"), quotaBytes = 256 * 1024).also { skel = it }
        }
    }

    @Volatile
    private var cached: DayPolicyState? = null

    /** 由仓库注入的 TDX 可用性判断（TDX 是二进制协议，不在这里自己握手）。 */
    @Volatile
    private var tdxProbe: (suspend () -> Boolean)? = null

    fun bindTdxProbe(probe: suspend () -> Boolean) {
        tdxProbe = probe
    }

    /** 通达信探针的最近一次结论（体检报告里要写清"是超时还是压根没启用"）。 */
    @Volatile
    private var tdxProbeNote: String = ""

    fun noteTdxProbe(note: String, ms: Long) {
        tdxProbeNote = note
        if (ms >= 0) lastTdxProbeMs = ms
    }

    @Volatile
    var lastTdxProbeMs: Long = 0L
        private set

    // ------------------------------------------------------------------ 对外

    /** 当天策略（同日只读盘一次；跨日先返回"未体检"的保守策略，体检完成后自动替换）。 */
    fun current(): DayPolicyState {
        val c = cached
        val today = MarketClock.todayKey()
        if (c != null && c.day == today) return c
        // 真机日志驱动（v1.9.11）：以前这里**同步读盘**，`skel/daypolicy-*` 在这台 NAS 上要 33–56ms，
        // 而 `current()` 会在主线程被人调（`effectiveRefresh` 被 UI 直接问）。
        // 改成"先给保守默认、后台把盘上的读回来"：读盘只在 os-local 上发生，
        // 代价是进程启动后的前几毫秒里拿到的是默认策略（本来就是保守默认，不影响正确性）。
        val fallback = defaultsFor(today)
        cached = fallback
        val scope = loaderScope
        if (scope != null && loadingDay.compareAndSet(null, today)) {
            scope.launch(com.ceres.data.perf.Pools.local) {
                runCatching {
                    val loaded = loadFromDisk(today)
                    // 期间若已经真体检过，别用盘上的旧结果盖掉它
                    if (cached?.probedAt ?: 0L == 0L) cached = loaded
                }
                loadingDay.compareAndSet(today, null)
            }
        }
        return fallback
    }

    @Volatile
    private var loaderScope: kotlinx.coroutines.CoroutineScope? = null

    /** 每个交易日只安排一次后台读盘（多线程同时调 `current()` 时只有一个真的读）。 */
    private val loadingDay = java.util.concurrent.atomic.AtomicReference<String?>(null)

    private fun defaultsFor(day: String): DayPolicyState = DayPolicyState(
        day = day, probedAt = 0L, probeMs = 0L, health = emptyMap(),
        plans = rebuildPlans(DayPolicyState(day, 0, 0, emptyMap(), emptyMap(), emptyList())).plans,
        notes = listOf("未体检（健康判断已改由运行时 SourceMatrix 决定，见 install 的 KDoc）"),
    )

    /** 该数据集今天的刷新间隔（秒）。0 = 不刷新。 */
    fun effectiveRefresh(dataset: Dataset, market: MarketMode = MarketMode.CN): Int =
        current().plan(dataset, market)?.intervalSec ?: 15


    fun refreshSecondsFor(
        dataset: Dataset,
        userSeconds: Int,
        session: MarketClock.Session,
        minutes: Int,
        market: MarketMode = MarketMode.CN,
    ): Int {
        // 非交易时段：完全交给 PollPolicy 的时段表（这里不重复实现，避免两处口径漂移）。
        if (session != MarketClock.Session.TRADING && session != MarketClock.Session.CALL_AUCTION &&
            session != MarketClock.Session.AUCTION_GAP
        ) return userSeconds
        val plan = current().plan(dataset, market) ?: return userSeconds
        // intervalSec == 0 是「不轮询」（BARS 靠 BarsGate 判增量、SCREEN/BOND 按需），必须原样返回 0：
        // 旧实现走 `maxOf(intervalSec, 3)` + `coerceAtLeast(floor)` 把 0 抬成 2–3 秒，
        // 结果 K 线页/条件选股在盘中每 2–3 秒被 UI 轮询一次（2026-12-28 修）。
        if (plan.intervalSec <= 0) return 0
        val health = current().health[plan.primary]
        val degraded = health == null || health.status != Status.OK
        val floor = if (degraded) DEGRADED_FLOOR_SEC else 1
        val target = if (plan.allowRealtime) plan.intervalSec else maxOf(plan.intervalSec, 3)
        return minOf(userSeconds, target).coerceAtLeast(floor)
    }

    private const val DEGRADED_FLOOR_SEC = 3

    /** 体检并落盘。同日重复调用直接返回磁盘上的结果（`force = true` 才真跑）。 */
    suspend fun probeNow(force: Boolean = false): DayPolicyState {
        val today = MarketClock.todayKey()
        if (!force) {
            val existing = current()
            if (existing.probedAt > 0 && existing.day == today) return existing
        }
        val health = LinkedHashMap<String, SourceHealth>()
        val started = System.currentTimeMillis()
        // 超时不是"没有结果"，是"结果不全"：拿到的源照用，没回来的记 UNKNOWN 并允许补测。
        var timedOut = false
        withContext(Pools.prefetch) {
            val r = withTimeoutOrNull(BUDGET_MS) {
                coroutineScope {
                    val gate = Semaphore(PROBE_CONCURRENCY)
                    val jobs = SOURCES.map { src ->
                        async { gate.withPermit { probeOne(src) } }
                    }
                    jobs.awaitAll().forEach { h -> health[h.source] = h }
                }
            }
            if (r == null) timedOut = true
        }
        // TDX 是二进制协议，不在这里自己握手；由仓库注入判断（拿不到就当 DOWN）。
        val tdxMissing = health["tdx"]?.let { it.status == Status.UNKNOWN && it.msg.startsWith("没有探针定义") } ?: true
        if (tdxMissing) {
            val probe = tdxProbe
            if (probe == null) {
                // 没人绑定探针 = 这条路没启用，不是坏了 → UNKNOWN，不参与降级
                health["tdx"] = SourceHealth("tdx", Status.UNKNOWN, 0, "未绑定探针（未知，不参与降级）")
            } else {
                val ok = runCatching { probe() }.getOrDefault(false)
                health["tdx"] = SourceHealth(
                    "tdx",
                    if (ok) Status.OK else Status.DOWN,
                    lastTdxProbeMs,
                    if (ok) tdxProbeNote else tdxProbeNote.ifEmpty { "TDX 未就绪" },
                )
            }
        }
        var state = build(today, health, System.currentTimeMillis() - started)
        if (timedOut) {
            val missed = SOURCES.filterNot { health.containsKey(it) }
            state = state.copy(
                notes = state.notes + (
                    "体检 " + BUDGET_MS + "ms 内没跑完（没测到：" + missed.joinToString("、") +
                        "），这些源按「未测」处理，稍后自动补测一次"
                    ),
                partial = true,
            )
        }
        cached = state
        writeToDisk(state)
        return state
    }

    /** 运行时发现某源挂了：当日策略里标 degraded（设置页与 [summary] 立刻能看到）。 */
    fun markDegraded(source: String, msg: String) {
        val cur = current()
        val prev = cur.health[source]
        if (prev?.status == Status.DOWN) return
        val next = LinkedHashMap(cur.health)
        next[source] = SourceHealth(source, Status.DOWN, prev?.ms ?: 0, msg)
        val rebuilt = rebuildPlans(cur.copy(health = next))
        cached = rebuilt
        writeToDisk(rebuilt)
    }

    fun summary(): String = current().let { s ->
        val down = s.health.values.filter { it.status != Status.OK }
        buildString {
            append("当日策略 ").append(s.day)
            // 2026-12-05 起不再有启动体检：这句必须说清"是设计如此"，否则下一个人会去修它。
            if (s.probedAt == 0L) append("（未体检：腿序由运行时健康矩阵决定，见 DayPolicy.install）")
            else append(" · 体检 ").append(s.probeMs).append("ms")
            append(" · 源：")
            append(s.health.values.joinToString(" ") { h ->
                val flag = when (h.status) {
                    Status.OK -> "OK"
                    Status.DEGRADED -> "慢"
                    Status.DOWN -> "挂"
                    Status.UNKNOWN -> "未测"
                }
                "${h.source}=$flag(${h.ms}ms)"
            })
            if (down.isNotEmpty()) {
                append(" · 今日降级：")
                append(down.joinToString("；") { "${it.source} ${it.msg.ifEmpty { it.status.name }}" })
            }
        }
    }

    /** 每日体检的启动入口：首帧之后 2s 才动，失败静默（不影响首屏）。 */

    fun install(scope: CoroutineScope, delayMs: Long = START_DELAY_MS) {
        // R4 B-06：以前这里**忘了**把 scope 存进 `loaderScope`，于是 [current] 里那段
        // "后台把盘上的当日策略读回来"永远进不去（`if (scope != null && …)` 恒假），
        // 盘上文件写得再对也永不回读 —— 重启后腿序/并发/实时档全是保守默认。
        // 现在 install 就是那一次赋值；生命周期与 HybridRepository 的后台作用域一致。
        loaderScope = scope
        // 只建计划，不发请求。delayMs 保留在签名里是因为调用方（HybridRepository）仍在传它，
        // 而且将来若要"每天重建一次计划"这条路径也还是该让开首屏。
        scope.launch(Dispatchers.Default) {
            if (delayMs > 0) delay(delayMs)
            runCatching { current() }
        }
    }

    // ---------------------------------------------------------------- 测试钩子（R4 B-05/B-06）

    /** 存盘往返：探针用它证明"写进去的 12 列能原样读回来"（B-05 的判据）。 */
    internal fun encodeForTest(s: DayPolicyState): String = CODEC.encode(s)

    /** 解码入口（含 9 列旧文件兼容）。 */
    internal fun decodeForTest(text: String, at: Long = 0L): DayPolicyState = CODEC.decode(text, at)

    /** `loaderScope` 是否已被 `install` 赋值（B-06 的判据：它为 null 时盘上状态永不回读）。 */
    internal fun loaderScopeReadyForTest(): Boolean = loaderScope != null

    fun table(): String {
        val s = current()
        val sb = StringBuilder()
        sb.append("市场 | 数据集 | 间隔s | 最快s | 一次全量请求数 | 轮转顺序 | 并发 | 实时档 | 备注\n")
        // 按市场分组：同一个数据集在不同市场下是两份计划（源不同、间隔也可能不同）。
        MarketMode.entries.forEach { m ->
            Dataset.entries.forEach { d ->
                val p = s.plan(d, m) ?: return@forEach
                sb.append(m.tag).append(" | ").append(p.dataset.label).append(" | ")
                    .append(p.intervalSec).append(" | ")
                    .append(String.format(java.util.Locale.US, "%.1f", p.fastestRefreshSec)).append(" | ")
                    .append(p.requestsPerFull).append(" | ")
                    .append(p.rotation.joinToString("→")).append(" | ")
                    .append(p.maxConcurrent).append(" | ").append(if (p.allowRealtime) "是" else "否")
                    .append(" | ").append(p.note).append('\n')
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 构建策略

    private fun build(day: String, health: Map<String, SourceHealth>, probeMs: Long): DayPolicyState {
        val base = DayPolicyState(day, System.currentTimeMillis(), probeMs, health, emptyMap(), emptyList())
        return rebuildPlans(base)
    }

    private fun rebuildPlans(state: DayPolicyState): DayPolicyState {
        fun st(src: String) = state.health[src]?.status

        // 候选源按"健康 → 未测 → 降级 → 挂"排。未测的排第二档：今天还没试过的源值得给一次机会
        // （昨天挂了今天复活正是这套机制的意义），但不能排在确认健康的源前面。
        fun rank(src: String): Int = when (st(src)) {
            Status.OK -> 0
            null -> 1
            Status.DEGRADED -> 2
            Status.DOWN -> 3
            // 未知排在"健康"之后、"慢"之前：既不当成坏源，也不给它优先权。
            // UNKNOWN 排在 OK 之后、DEGRADED 之前：既不当坏源，也不给优先权。
            Status.UNKNOWN -> 1
        }

        fun rotationOf(dataset: Dataset, market: MarketMode): List<String> {

            val cand = candidatesFor(dataset, market)
            return cand.sortedWith(compareBy({ rank(it) }, { cand.indexOf(it) }))
        }

        // TDX 只有在确认健康时才允许实时档：二进制协议无 HTTP 头/限流，实测 1s×80 只不丢；
        // HTTP 源在 1s 档会被限流（腾讯 30s 内 403、新浪空体），所以只给 3s 起。
        val tdxOk = st("tdx") == Status.OK
        val plans = LinkedHashMap<PlanKey, Plan>()

        fun plan(
            dataset: Dataset,
            market: MarketMode,
            intervalSec: Int,
            maxConcurrent: Int,
            allowRealtime: Boolean,
            noteIfTdx: String,
            noteIfHttp: String,
        ): Plan {
            val rot = rotationOf(dataset, market)
            val primary = rot.firstOrNull() ?: "-"
            val secondary = rot.drop(1).firstOrNull()
            val tdxFirst = primary == "tdx"
            val items = itemsOf(dataset)
            val fastest = computeFastestSec(rot.take(2), items)   // 轮转主要在前两个之间，按它算下限
            val target = when {
                intervalSec == 0 -> 0                            // K 线不轮询：保持 0，别被下面的 3s 兜底改掉
                allowRealtime && tdxFirst -> intervalSec
                else -> maxOf(intervalSec, 3)
            }
            // 目标间隔不能比"物理下限"还小：否则等于自己给自己造超时。
            val floorSec = kotlin.math.ceil(fastest).toInt().coerceAtLeast(1)
            return Plan(
                dataset = dataset,
                market = market,
                primary = primary,
                secondary = secondary,
                // 恒等死逻辑（R4 B-18）：`maxOf(target, floorSec.coerceAtMost(target))` 在两种情况下都等于 target
                // （floorSec<=target 时取 target，floorSec>target 时 coerceAtMost 又把它压回 target）。
                // 本意是"不把节拍排得比源能承受的更快"，所以这里改成 target 与 fastest 的**较大**者：
                // 计划里最快这一跳限速 floorSec 秒，节拍不能小于它。
                intervalSec = if (target == 0) 0 else maxOf(target, floorSec),
                maxConcurrent = maxConcurrent,
                allowRealtime = allowRealtime && tdxFirst,
                note = if (tdxFirst) noteIfTdx else noteIfHttp,
                rotation = rot,
                requestsPerFull = requestsFor(primary, items),
                fastestRefreshSec = fastest,
            )
        }

        // 四个市场各建一份：同一个数据集在不同市场下可用源不同（[candidatesFor]）。
        // 没有候选的市场（例如 CN 的 GLOBAL、港美的 RANK/BOARDS/NEWS）**不建计划**——
        // 建一份 primary="-" 的空计划只会让诊断里多七行"未制定"，看不出真假。
        for (m in MarketMode.entries) {
            if (candidatesFor(Dataset.QUOTES, m).isNotEmpty()) {
                val realtime = m == MarketMode.CN && tdxOk
                plans[PlanKey(Dataset.QUOTES, m)] = plan(
                    Dataset.QUOTES, m, 1, if (realtime) 4 else 2, realtime,
                    "TDX 增量可 1s", "HTTP 源下限 3s（1s 会限流）",
                )
            }
            if (candidatesFor(Dataset.TRENDS, m).isNotEmpty()) {
                val fast = m == MarketMode.CN && tdxOk
                plans[PlanKey(Dataset.TRENDS, m)] = plan(
                    Dataset.TRENDS, m, 3, 2, fast, "TDX 分时可 1s", "分时 3s（HTTP 源上限）",
                )
            }
            if (candidatesFor(Dataset.BARS, m).isNotEmpty()) {
                // K 线不轮询：靠 BarsGate 判增量，缺的才补，所以 intervalSec = 0（不让 UI 定时拉）。
                plans[PlanKey(Dataset.BARS, m)] = plan(
                    Dataset.BARS, m, 0, 2, false, "K 线靠 BarsGate 判增量", "K 线靠 BarsGate 判增量",
                )
            }
            if (candidatesFor(Dataset.RANK, m).isNotEmpty()) {
                plans[PlanKey(Dataset.RANK, m)] = plan(
                    Dataset.RANK, m, 15, 1, false, "榜单 15s", "榜单 15s（东财 clist 限流松）",
                )
            }
            if (candidatesFor(Dataset.BOARDS, m).isNotEmpty()) {
                plans[PlanKey(Dataset.BOARDS, m)] = plan(
                    Dataset.BOARDS, m, 15, 1, false, "板块 15s", "板块 15s",
                )
            }
            if (candidatesFor(Dataset.NEWS, m).isNotEmpty()) {
                plans[PlanKey(Dataset.NEWS, m)] = plan(
                    Dataset.NEWS, m, 60, 1, false, "资讯 60s", "资讯 60s",
                )
            }
            // 转债：intervalSec = 0 与 K 线同理 —— 转债列表由 `BondRepository` 自己按"点进去才取"

            // 给非 0 间隔会让 `Scheduler` 去轮询它，而转债根本没有轮询入口。
            if (candidatesFor(Dataset.BOND, m).isNotEmpty()) {
                plans[PlanKey(Dataset.BOND, m)] = plan(
                    Dataset.BOND, m, 0, 1, false, "转债按需刷新", "转债按需刷新（集思录 0.2 QPS 不进轮转）",
                )
            }
            if (candidatesFor(Dataset.GLOBAL, m).isNotEmpty()) {
                plans[PlanKey(Dataset.GLOBAL, m)] = plan(
                    Dataset.GLOBAL, m, 3, 2, false, "港美股 3s", "港美股走腾讯/新浪，3s",
                )
            }
            if (candidatesFor(Dataset.SCREEN, m).isNotEmpty()) {
                // intervalSec = 0：条件选股**不轮询**（一次 5585 只 855ms + 财务 1.5s，
                // 定时扫等于自己打自己）。建计划只为把腿摆上腿表、给出轮转起点与降级地板。
                plans[PlanKey(Dataset.SCREEN, m)] = plan(
                    Dataset.SCREEN, m, 0, 1, false, "条件选股按需扫描", "条件选股按需扫描（只有换条件/点了才扫）",
                )
            }
        }

        // ② 实时预算：交易时段实时数据集最多 REALTIME_MAX 个，超出的降到 5s。
        //    只在 TRADING 生效：盘前/午休/收盘后本来就没有新数据，压着没有意义。
        if (MarketClock.sessionState().session == MarketClock.Session.TRADING) {
            // 预算**按市场**算：A 股 6 个实时档用满，不该把港股的 3s 也挤到 5s（它们走不同出口）。
            val demoted = MarketMode.entries.sumOf { m -> applyRealtimeBudget(plans, m) }
            if (demoted > 0) warnOverflowOnce(plans.values.count { it.allowRealtime } + demoted)
        }

        val notes = ArrayList<String>()
        state.health.values.filter { it.status == Status.DOWN }.forEach {
            notes += "今日 ${it.source} 不可用（${it.msg.ifEmpty { "探测失败" }}）→ 已从轮转里剔除"
        }
        state.health.values.filter { it.status == Status.DEGRADED }.forEach {
            notes += "今日 ${it.source} 偏慢（${it.ms}ms）→ 只做备选"
        }
        return state.copy(plans = plans, notes = notes)
    }

    /**
     * 实时预算：把超出 [REALTIME_MAX] 的实时数据集压到 [OVERFLOW_INTERVAL_SEC]。
     *
     * 抽成独立函数是为了**能在非交易时段验证**（探针用合成计划直接调它）——
     * 否则这条规则一年里的多数时间都无法被跑到，等于没测过。
     *
     * @return 被降级的个数
     */
    fun applyRealtimeBudget(plans: MutableMap<PlanKey, Plan>, market: MarketMode? = null): Int {
        val realtime = plans.values.filter { it.allowRealtime && (market == null || it.market == market) }
        if (realtime.size <= REALTIME_MAX) return 0
        realtime.drop(REALTIME_MAX).forEach { p ->
            plans[PlanKey(p.dataset, p.market)] = p.copy(
                intervalSec = OVERFLOW_INTERVAL_SEC,
                allowRealtime = false,
                note = p.note + "；实时数据集超 $REALTIME_MAX 个 → 降到 ${OVERFLOW_INTERVAL_SEC}s",
            )
        }
        return realtime.size - REALTIME_MAX
    }

    /** 每个交易日只记一次"实时预算超了"，否则每次重建计划都会刷日志。 */
    private val overflowWarnedDay = java.util.concurrent.atomic.AtomicReference("")

    private fun warnOverflowOnce(count: Int) {
        val day = MarketClock.todayKey()
        if (overflowWarnedDay.get() == day) return
        overflowWarnedDay.set(day)
        com.ceres.data.diag.RuntimeLog.warn(
            "day-policy",
            "实时数据集 $count 个超过上限 $REALTIME_MAX，超出的降到 ${OVERFLOW_INTERVAL_SEC}s（依据 refresh-ceiling：3s 档只撑 6 个）",
        )
    }

    // ------------------------------------------------------------------ 轮转

    /** 每个源最近一次被派发的时间（毫秒）。轮转的"最久未用"就靠它。 */
    private val lastUsedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 某数据集里各源连续失败次数；到 [DEMOTE_AFTER_FAILS] 就降为备选。 */
    private val streakFail = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private const val DEMOTE_AFTER_FAILS = 3


    fun nextSource(dataset: Dataset, market: MarketMode = MarketMode.CN): String {
        val plan = current().plan(dataset, market)
        val rot = plan?.rotation.orEmpty()
        if (rot.isEmpty()) return plan?.primary ?: "-"
        val now = System.currentTimeMillis()
        return rot.minWithOrNull(
            compareBy(
                { (streakFail[it] ?: 0) >= DEMOTE_AFTER_FAILS },   // 连续失败多的排后
                { lastUsedAt[it] ?: 0L },                          // 最久未用优先
                { rot.indexOf(it) },                               // 再按候选顺序
            )
        )?.also { lastUsedAt[it] = now } ?: rot.first()
    }

    /** 记录一次派发结果；连续失败到阈值就把该源当日标降级（写进 summary 与落盘）。 */
    fun noteResult(source: String, ok: Boolean) {
        if (ok) {
            streakFail.remove(source)

            // 只复活"因连续失败降级"的，体检判 DOWN（真封禁）的不在此列——那种要等次日复位。
            val cur = current()
            val h = cur.health[source]
            if (h != null && h.status == Status.DOWN && h.msg.contains("连续")) {
                val next = LinkedHashMap(cur.health)
                next[source] = SourceHealth(source, Status.DEGRADED, h.ms, "已恢复（连续失败清零）")
                val rebuilt = rebuildPlans(cur.copy(health = next))
                cached = rebuilt
                writeToDisk(rebuilt)
            }
            return
        }
        val n = (streakFail[source] ?: 0) + 1
        streakFail[source] = n
        if (n >= DEMOTE_AFTER_FAILS) markDegraded(source, "连续 $n 次请求失败（已降为备选）")
    }

    /** 源 id → 设置页要显示的短中文名（`SourceSpec.label` 太长，一行放不下）。 */
    private fun shortName(id: String): String = when (id) {
        "tdx" -> "通达信"
        "em-push2" -> "东财push2"
        "em-his" -> "东财K线"
        "em-news" -> "东财资讯"
        "em-dc" -> "东财数据"
        "tencent" -> "腾讯"
        "sina" -> "新浪"
        "sina-hk" -> "新浪港股"
        "tencent-hk-bar" -> "腾讯港K"
        "sina-cn-bar" -> "新浪A股K"
        "sina-us-bar" -> "新浪美K"
        "sina-us-index" -> "新浪美股指数K"
        "sina-us" -> "新浪美股"
        "sina-hf" -> "新浪外盘"
        "ths" -> "同花顺"
        "ths-trends" -> "同花顺分时"
        "sina-hk-trend" -> "新浪港股分时"
        "em-f10" -> "东财港美F10"
        "ths-rank" -> "同花顺榜"
        "cls" -> "财联社"
        "kph" -> "开盘红"
        "cninfo" -> "巨潮"
        "baostock" -> "baostock"
        "tushare" -> "tushare"
        "yfinance" -> "yfinance"
        else -> specOf(id)?.label?.substringBefore('（')?.trim() ?: id
    }


    fun rotationLine(dataset: Dataset, market: MarketMode = MarketMode.CN): String {
        val state = current()
        val p = state.plan(dataset, market)
            ?: return "${market.tag} ${dataset.label}：该市场没有这类数据（无候选源）"
        val sb = StringBuilder()
        sb.append(dataset.label).append("：首选 ").append(shortName(p.primary))
        val rest = p.rotation.drop(1).filter { it != p.primary }
        if (rest.isNotEmpty()) {
            sb.append(" · 备选 ").append(rest.map { shortName(it) }.joinToString("、"))
        }
        val bad = p.rotation.filter { src ->
            val h = state.health[src]
            (h?.status == Status.DOWN || (streakFail[src] ?: 0) >= DEMOTE_AFTER_FAILS)
        }
        if (bad.isNotEmpty()) {
            sb.append(" · 今日降级 ").append(bad.map { shortName(it) }.joinToString("、"))
        }
        if (p.intervalSec == 0) sb.append(" · 不轮询（靠 BarsGate 判增量）")
        else sb.append(" · ").append(p.intervalSec).append("s")
        return sb.toString()
    }

    /** 所有数据集的一句话摘要（设置页"诊断"整块显示用）。 */
    fun rotationLines(): String = buildString {
        MarketMode.entries.forEach { m ->
            val rows = Dataset.entries.mapNotNull { d -> planOf(d, m)?.let { rotationLine(d, m) } }
            if (rows.isEmpty()) return@forEach
            if (isNotEmpty()) append('\n')
            append("【").append(m.label).append("】\n")
            append(rows.joinToString("\n"))
        }
    }

    /**
     * 矩阵行 → 当日体检的轮转顺序（`null` = 这个接口没有对应数据集）。
     *
     * 2026-11-30：`Plan.rotation` 此前只喂腿表（`SourceAdmin`），`run()` 从不读它 ——
     * 「每天按体检结论定首选源」这句话实际上只兑现了一半。现在的分工是：
     * **冷启动第一阶段（矩阵对这个接口还没有任何样本）按 rotation 起步**，
     * 一旦采到样就交给 `SourceMatrix`（进程内 EWMA，秒级），体检结论不再跟它抢。
     */
    fun rotationFor(api: com.ceres.data.SourceMatrix.Api): List<String> = when (api) {
        com.ceres.data.SourceMatrix.Api.QUOTES -> rotationFor(Dataset.QUOTES, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.TRENDS -> rotationFor(Dataset.TRENDS, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.BARS -> rotationFor(Dataset.BARS, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.RANK -> rotationFor(Dataset.RANK, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.BOARDS -> rotationFor(Dataset.BOARDS, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.NEWS -> rotationFor(Dataset.NEWS, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.BONDS -> rotationFor(Dataset.BOND, MarketMode.CN)
        com.ceres.data.SourceMatrix.Api.SCREEN -> rotationFor(Dataset.SCREEN, MarketMode.CN)
        else -> emptyList()
    }

    private fun rotationFor(dataset: Dataset, market: MarketMode): List<String> =
        planOf(dataset, market)?.rotation.orEmpty()

    /** `current().plan(...)` 的转发，省得每处都写 `current()`。 */
    private fun planOf(dataset: Dataset, market: MarketMode): Plan? = current().plan(dataset, market)

    // ------------------------------------------------------------------ 体检实现

    /** 每个源上一次体检的时刻，用于守 `SourceSpec.minIntervalMs`（ths 是 340ms）。 */
    private val lastProbeAt = java.util.concurrent.ConcurrentHashMap<String, Long>()


    private fun probeOne(source: String): SourceHealth {
        val url = PROBES[source] ?: return SourceHealth(source, Status.UNKNOWN, 0, "没有探针定义（未知，不参与降级）")
        val spec = specOf(source)
        // minIntervalMs 守卫：同一源两次探测间隔不够就先睡（体检有 3s 总预算，睡得起）
        spec?.minIntervalMs?.let { gap ->
            if (gap > 0) {
                val last = lastProbeAt[source] ?: 0L
                val wait = gap - (System.currentTimeMillis() - last)
                if (wait > 0) Thread.sleep(wait)
            }
        }
        lastProbeAt[source] = System.currentTimeMillis()
        val t0 = System.nanoTime()
        var res = runCatching { httpProbe(url, source) }
        val retries = if (spec?.failFastOnDisconnect == true) 0 else (spec?.retries ?: 0)
        var attempt = 0
        while (res.isFailure && attempt < retries) {
            val status = res.exceptionOrNull()?.message?.substringAfter("HTTP ")?.trim()?.toIntOrNull()
            // 只有「拿到了 HTTP 状态码且在名单里」才重试。
            //
            // 以前写的是 `status == null || …contains(status)`：`status == null` 意味着
            // **根本没说上话**（DNS 解析失败、连接被拒、读超时）。这类失败重试一次只是
            // 把一个已经确定不通的源再烧一个预算，还把「今天这个源挂了」的结论往后拖。
            // 判断依据是异常文本：`httpProbe` 的连接类失败会被包成 "java.net.…Exception"
            // 或 "HTTP <code>"。有码 → 可能是限流/服务端瞬时故障（值得重试）；
            // 无码 → 是链路问题（不重试）。
            if (!isRetryable(status, spec?.retryStatuses)) break
            attempt++
            Thread.sleep(retryDelayMs((spec?.retryBackoffMs ?: 200L).toDouble(), spec?.jitterRatio ?: 0.5, attempt))
            res = runCatching { httpProbe(url, source) }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        res.exceptionOrNull()?.let { return SourceHealth(source, Status.DOWN, ms, it.message ?: "探测失败") }
        // 有响应但慢：> 800ms 记 DEGRADED（健康时典型 100–300ms，> 800 已是限流迹象）。
        return if (ms > SLOW_MS) {
            SourceHealth(source, Status.DEGRADED, ms, "响应 ${ms}ms 偏慢")
        } else {
            SourceHealth(source, Status.OK, ms, "")
        }
    }

    private const val SLOW_MS = 800L

    /** 单次退避上限：base=2s 的源第 3 次重试会算到 16s，体检没必要等这么久。 */
    private const val MAX_RETRY_BACKOFF_MS = 8_000L


    fun retryDelayMs(
        baseMs: Double,
        jitterRatio: Double,
        attempt: Int,
        rand: Double = Math.random() * 2 - 1,
    ): Long = (baseMs * Math.pow(2.0, attempt.toDouble()) * (1.0 + rand * jitterRatio))
        .toLong().coerceIn(0L, MAX_RETRY_BACKOFF_MS)

    /**
     * 这个失败值不值得再试一次。
     *
     * `status == null` ＝ 根本没拿到 HTTP 状态码（DNS 解析失败/连接被拒/读超时）——链路问题，
     * 重试只会把一个已确定不通的源再烧一个预算，并把「今天它挂了」的结论往后拖，所以返回 false。
     * 有码且在 [retryStatuses] 里（默认 429/500/502/503/504）才值得重试。
     */
    fun isRetryable(status: Int?, retryStatuses: Set<Int>?): Boolean =
        status != null && retryStatuses?.contains(status) == true

    /**
     * 最小 HTTP 请求。**故意不走 `Em.httpGet`**：那条路会进 `NetGate`，占用首屏报价的令牌桶
     * （Lead 明确要求体检不许抢首屏配额）。这里用裸 `HttpURLConnection` + 1.2s 超时。
     */
    private fun httpProbe(url: String, source: String): String {
        val spec = specOf(source)
        // 体检必须**每次新连接**：akshare 的 `fresh_session=True` 就是为这个。
        // 复用 keep-alive 连接时，服务端断连会被误判成"源挂了"，然后一整天降级——这是最坏的误判。
        val specTimeout = (spec?.timeoutMs ?: PER_REQUEST_TIMEOUT_MS).toLong()
        val timeout = minOf(PER_REQUEST_TIMEOUT_MS.toLong(), specTimeout).toInt()
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeout
            conn.readTimeout = timeout
            conn.useCaches = false
            // 新连接与否**以 spec 为准**（源级可配）。push2 两腿要求 freshConnection=true：

            // 是 IP 级封禁（新连接也 0/10 RemoteDisconnected），所以这条只解决真机上的误判。
            conn.setRequestProperty("Connection", if (spec?.freshConnection == false) "keep-alive" else "close")
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Referer", if (source == "sina") "https://finance.sina.com.cn/" else "https://quote.eastmoney.com/")
            spec?.let { conn.setRequestProperty("Accept", "*/*") }
            val code = conn.responseCode
            if (code != 200) error("HTTP $code")
            val bytes = conn.inputStream.use { it.readBytes() }
            val charset = if (source == "tencent" || source == "sina") java.nio.charset.Charset.forName("GBK") else Charsets.UTF_8
            val text = String(bytes, charset)
            // 空体/错误页算失败：源"能连上但给空"和"挂了"对我们的策略是同一种处理，
            // 只是 msg 不同（设置页要能区分"今天东财 push2 挂了"和"今天东财只回空"）。
            if (text.isBlank()) error("响应为空")
            if (text.startsWith("<")) error("返回了网页而不是数据（疑似被 WAF 拦）")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    // ------------------------------------------------------------------ 落盘

    private fun writeToDisk(state: DayPolicyState) {
        runCatching {
            store().write(NAME_PREFIX + state.day, CODEC, state, minIntervalMs = 0)
        }
    }

    private fun loadFromDisk(day: String): DayPolicyState {
        val snap = runCatching { store().read(NAME_PREFIX + day, CODEC) }.getOrNull()
        // 当天没有文件 = 还没体检：给一份**保守默认**（不假装健康，也不假装全挂）。
        return snap?.value ?: DayPolicyState(
            day = day, probedAt = 0L, probeMs = 0L, health = emptyMap(),
            plans = rebuildPlans(DayPolicyState(day, 0, 0, emptyMap(), emptyMap(), emptyList())).plans,
            notes = listOf("未体检（健康判断已改由运行时 SourceMatrix 决定，见 install 的 KDoc）"),
        )
    }

    private const val NAME_PREFIX = "daypolicy-"

    /** 存盘格式：一行 `源\t状态\tms\tmsg`，再一段 `数据集\t首选\t备选\t间隔\t并发\t实时\t备注`。 */
    private val CODEC = object : SkeletonStore.Codec<DayPolicyState> {
        override fun encode(value: DayPolicyState): String = buildString {
            value.health.values.forEach { h ->
                append("H\t").append(h.source).append('\t').append(h.status.name).append('\t')
                    .append(h.ms).append('\t').append(h.msg.replace('\t', ' ')).append('\n')
            }
            value.plans.values.forEach { p ->
                append("P\t").append(p.dataset.name).append('\t').append(p.primary).append('\t')
                    .append(p.secondary ?: "-").append('\t').append(p.intervalSec).append('\t')
                    .append(p.maxConcurrent).append('\t').append(if (p.allowRealtime) 1 else 0).append('\t')
                    .append(p.note.replace('\t', ' ')).append('\t')
                    // R4 B-05：encode 只写了 9 列，decode 却按 **12 列**读（market 在 c[11]、
                    // rotation 在 c[8]）—— 于是 `c[8]`="CN" 被当成轮转顺序、market 恒取不到而回落 CN，
                    // 港股/美股/期货的计划重启后全丢。现在两边对齐成 12 列，往返无损：
                    .append(p.rotation.joinToString(",").ifEmpty { "-" }).append('\t')
                    .append(p.requestsPerFull).append('\t')
                    .append(p.fastestRefreshSec).append('\t')
                    // 市场是**最后一列**：9 列的旧文件没有这一列，decode 会回落到 CN（见 decode）。
                    .append(p.market.name).append('\n')
            }
            append("M\t").append(value.probeMs).append('\t').append(value.notes.joinToString("；"))
        }

        override fun decode(text: String, at: Long): DayPolicyState {
            val health = LinkedHashMap<String, SourceHealth>()
            val plans = LinkedHashMap<PlanKey, Plan>()
            var probeMs = 0L
            var notes: List<String> = emptyList()
            text.lineSequence().forEach { row ->
                val c = row.split('\t')
                when (c.firstOrNull()) {
                    "H" -> if (c.size >= 4) health[c[1]] = SourceHealth(
                        c[1], runCatching { Status.valueOf(c[2]) }.getOrDefault(Status.DOWN),
                        c[3].toLongOrNull() ?: 0L, c.getOrElse(4) { "" },
                    )
                    // R4 B-05：encode 如今也写满 12 列（见 CODEC.encode），所以这里按"列数"分两种布局读：
                    // - ≥12 列：完整格式（rotation/requestsPerFull/fastest 都在，market 在 c[11]）；
                    // - 9 列：v2.6.15 及更早写下的半截格式（market 在 c[8]，其余三项没有，走默认）
                    //   —— 以前这里硬按 12 列读 9 列的行，`c[8]` 的 "CN" 会变成轮转顺序、market 恒 CN。
                    "P" -> if (c.size >= 6) {
                        val d = runCatching { Dataset.valueOf(c[1]) }.getOrNull() ?: return@forEach
                        val full = c.size >= 12
                        val marketRaw = if (full) c.getOrNull(11) else c.getOrNull(8)
                        val market = marketRaw
                            ?.let { mk -> runCatching { MarketMode.valueOf(mk) }.getOrNull() }
                            ?: MarketMode.CN
                        plans[PlanKey(d, market)] = Plan(
                            d, market, c[2], c[3].takeIf { it != "-" }, c[4].toIntOrNull() ?: 15,
                            c[5].toIntOrNull() ?: 1, c[6] == "1", c.getOrElse(7) { "" },
                            rotation = if (!full) emptyList()
                            else c.getOrNull(8)?.split(',')?.filter { it.isNotBlank() && it != "-" } ?: emptyList(),
                            requestsPerFull = if (full) c.getOrNull(9)?.toIntOrNull() ?: 1 else 1,
                            fastestRefreshSec = if (full) FastDouble.parse(c.getOrNull(10)) ?: 0.0 else 0.0,
                        )
                    }
                    "M" -> { probeMs = c.getOrNull(1)?.toLongOrNull() ?: 0L; notes = c.getOrNull(2)?.split("；")?.filter { it.isNotBlank() } ?: emptyList() }
                }
            }
            return DayPolicyState(MarketClock.todayKey(), at, probeMs, health, plans, notes)
        }
    }

    /** 当日策略的不可变快照（跨线程读，故全部 val）。 */
    data class DayPolicyState(
        val day: String,
        val probedAt: Long,
        val probeMs: Long,
        val health: Map<String, SourceHealth>,
        /**
         * 计划按 **数据集 × 市场** 存（键 [PlanKey]）。
         *
         * 用组合键而不是 `Map<Dataset, Map<MarketMode, Plan>>`：查询只有一处 [plan]，
         * 双层 Map 会让 9 个消费方各写一次 `[ds]?.get(market)`，漏一层就是空指针或串市场。
         */
        val plans: Map<PlanKey, Plan>,
        val notes: List<String>,

        val partial: Boolean = false,
    ) {
        fun healthOf(source: String): SourceHealth? = health[source]
        val probed: Boolean get() = probedAt > 0 && health.isNotEmpty()

        /** 某个市场、某个数据集的计划；没建（该市场没有这类数据）返回 null。 */
        fun plan(dataset: Dataset, market: MarketMode = MarketMode.CN): Plan? = plans[PlanKey(dataset, market)]

        /** 某个市场下所有已建计划（诊断按市场分组渲染）。 */
        fun plansFor(market: MarketMode): List<Plan> = plans.values.filter { it.market == market }
    }


    fun previewTable(health: Map<String, SourceHealth>): String {
        val day = MarketClock.todayKey()
        val state = rebuildPlans(DayPolicyState(day, 0L, 0L, health, emptyMap(), emptyList()))
        val sb = StringBuilder()
        sb.append("市场 | 数据集 | 间隔s | 最快s | 轮转顺序 | 实时档 | 备注\n")
        state.plans.values.forEach { p ->
            sb.append(p.market.tag).append(" | ").append(p.dataset.label).append(" | ").append(p.intervalSec).append(" | ")
                .append(String.format(java.util.Locale.US, "%.1f", p.fastestRefreshSec)).append(" | ")
                .append(p.rotation.joinToString("→")).append(" | ")
                .append(if (p.allowRealtime) "是" else "否")
                .append(" | ").append(p.note).append('\n')
        }
        if (state.notes.isNotEmpty()) {
            state.notes.forEach { sb.append("  · ").append(it).append('\n') }
        }
        return sb.toString()
    }

    /** 探针/设置页用：把策略渲染成中文多行。 */
    fun report(): String = buildString {
        val s = current()
        append(summary()).append('\n')
        if (s.notes.isNotEmpty()) s.notes.forEach { append("  · ").append(it).append('\n') }
        append(table())
    }
}
