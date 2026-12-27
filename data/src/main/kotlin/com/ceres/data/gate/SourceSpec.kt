package com.ceres.data.gate



enum class LegTier(val zh: String) {
    KEY("T0 有 Key"),
    PRIMARY("T1 主力"),
    BACKUP("T2 备用"),
}

data class SourceSpec(
    /** 源 id，用于日志/矩阵/探针（短、稳定、别带空格） */
    val id: String,
    /** 策略 v3 的层（见 [LegTier]）。**必填**：没有默认值，新增腿忘了标层会编译红。 */
    val tier: LegTier,
    /** 人类可读名字 */
    val label: String,
    /** 稳态 QPS 上限 */
    val maxQps: Double,
    /** 突发桶容量 */
    val burst: Int,
    /** 官方/参数层面一次能带多少标的（1 = 不支持批量） */
    val maxBatch: Int,
    /** 单次超时（毫秒） */
    val timeoutMs: Int,
    /** 请求失败后重试次数（不含第一次） */
    val retries: Int,
    /** 重试前退避（毫秒） */
    val retryBackoffMs: Long,
    /** 失败后整体冷却（毫秒）。0 = 冷却交给健康分，不在这里硬封 */
    val cooldownMs: Long,
    /** 是否需要 cookie/签名（true = 不能当主源，只能人工开关） */
    val needsCookie: Boolean = false,


    val needsKey: Boolean = false,


    val transport: String = if (needsKey) "key" else "http",
    /** 是否支持一次多标的 */
    val supportsBatch: Boolean = maxBatch > 1,
    /** 分页上限（0 = 不分页） */
    val pageLimit: Int = 0,
    /** 编码（GBK 的源必须显式声明，别用平台默认） */
    val charset: String = "UTF-8",
    /**
     * 这条源**实际能覆盖的市场**：`CN` / `HK` / `US` / `FUT`（期货）。
     *
     * 设置页要显示"这条源管哪些市场"，之前只能靠 UI 里硬编码 id→市场映射，
     * 数据侧一改能力 UI 就变成假的。这里填的是**实测过的覆盖范围**。
     */
    val markets: Set<String> = emptySet(),


    val serverMaxItems: Int = 0,


    val bandwidthItems: Int = 0,
    /**
     * **同一个源允许几个并发请求**（默认 1 = 串行）。
     *
     * 依据 `ParallelAuditProbe` 实测（20 只 A 股，2026-11-23）：
     * 逐只取数的路径并发到 x4 时总耗时降到 40%、失败率从 4.8% 升到 16.7%；
     * 再往上（x8）只快 3.7% 却把失败率推到 23%，而"12 路并发同时啃同一个源"直接把失败率打到 **57.1%**。
     * 所以**同源默认串行**，只有批量友好且有实测余量的源才放宽（腾讯 3 / 东财 CDN 2）。
     *
     * 注意：这是"同源"限制，**跨源仍然并行**——那才是真正的负载均衡。
     */
    val maxConcurrency: Int = 1,


    val minIntervalMs: Long = 0L,


    val freshConnection: Boolean = false,


    val failFastOnDisconnect: Boolean = false,

    /** 只对这些状态码重试（akshare `request_with_retry` 的白名单）。 */
    val retryStatuses: Set<Int> = setOf(429, 500, 502, 503, 504),

    /** 退避抖动比例（akshare：`base_delay * 2**attempt + uniform(0, base_delay)` → 0.5 量级）。 */
    val jitterRatio: Double = 0.5,

    /** 备注：实测依据，写清日期与数字，别写"大概" */
    val note: String = "",
) {
    /** 分片用：一次真正能发的标的数 = min(带宽预算, 服务端硬上限)，都没填就退回 [maxBatch]。 */
    val itemsPerRequest: Int
        get() {
            val bw = if (bandwidthItems > 0) bandwidthItems else 0
            val sv = if (serverMaxItems > 0) serverMaxItems else 0
            return when {
                bw > 0 && sv > 0 -> minOf(bw, sv)
                bw > 0 -> bw
                sv > 0 -> sv
                maxBatch > 0 -> maxBatch
                else -> 1
            }
        }
}

/**
 * 源注册表。**所有元数据都来自实测**，每条 note 带日期与数字，改值先重跑探针。
 */
object SourceRegistry {

    // ---------------------------------------------------------------- 东方财富

    /**
     * F10 / 财报 / 板块报表（`datacenter-web`）。CDN，压不坏。
     *
     * 实测（2026-11-21/22）：1 / 5 / 10 / 20 QPS 全 10/10，40 QPS 突发 15 连发 15/15（单次 5KB）；
     * `pageSize` 传 1000/2000/5000 **都回 500 行 / 38882B** → 500 是服务端硬上限。
     */
    val EASTMONEY_DATACENTER = SourceSpec(
        id = "em-dc",
        tier = LegTier.PRIMARY,
        label = "东方财富 datacenter-web（F10/财报/报表）",
        markets = setOf("CN", "HK", "US"),
        serverMaxItems = 500,
        bandwidthItems = 500,
        maxConcurrency = 2,   // CDN，实测 40 QPS 突发 15 连发全过；给 2 是为了不把首屏排在后面
        minIntervalMs = 150,
        maxQps = 8.0,
        burst = 8,
        maxBatch = 500,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 300,
        cooldownMs = 5_000,
        pageLimit = 100,
        note = "2026-11-22：CDN，1/5/20/40 QPS 全过；pageSize 硬上限 500 行（1000+ 返回字节数与 500 相同）",
    )


    val EASTMONEY_PUSH2 = SourceSpec(
        id = "em-push2",
        tier = LegTier.PRIMARY,
        label = "东方财富 push2 实时行情（ulist/clist/stock）",
        markets = setOf("CN", "HK", "US", "FUT"),
        bandwidthItems = 50,
        freshConnection = true,
        failFastOnDisconnect = true,
        minIntervalMs = 200,
        maxQps = 5.0,
        burst = 5,
        maxBatch = 50,
        timeoutMs = 6_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 300_000,
        note = "2026-11-22：本机 1–20 QPS 全 0/10（路径级 WAF），断连不重试；换出口 IP 可能完全不同",
    )

    /**
     * 历史 K 线 / 分时 `push2his`。
     *
     * 实测（2026-11-22）：1 QPS **8/10**、2 QPS 3/10、5 QPS **0/10**；静置 90s 后仍 0/3
     * → 恢复期 > 90s，保守给 120s 冷却。异常统一是 `SocketException: Unexpected end of file from server`。
     */
    val EASTMONEY_PUSH2HIS = SourceSpec(
        id = "em-his",
        tier = LegTier.PRIMARY,
        label = "东方财富 push2his 历史行情（kline/trends）",
        markets = setOf("CN", "HK", "US"),
        bandwidthItems = 1,
        freshConnection = true,
        failFastOnDisconnect = true,
        minIntervalMs = 500,
        maxQps = 2.0,
        burst = 3,
        maxBatch = 1,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 250,
        cooldownMs = 120_000,
        note = "2026-11-22：1 QPS 8/10、5 QPS 0/10；断连后 90s 不恢复 → 冷却 120s",
    )


    val EASTMONEY_NEWS = SourceSpec(
        id = "em-news",
        tier = LegTier.PRIMARY,
        label = "东方财富资讯（np-listapi / newsapi 快讯）",
        // 港美也认：`mTypeAndCode=116.00700` / `105.AAPL` 实测都回文章（2026-11-26），
        // 所以港美资讯不需要新源，只需要在 CANDIDATES_HK/US 的 NEWS 行里登记它。
        markets = setOf("CN", "HK", "US"),
        serverMaxItems = 10,
        bandwidthItems = 10,
        minIntervalMs = 100,
        maxQps = 3.0,
        burst = 3,
        maxBatch = 10,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 200,
        cooldownMs = 20_000,
        note = "2026-11-22：每页固定 10 条（page_size 无效）；翻页必须用 pageIndex（驼峰），page_index 静默无效",
    )

    // ---------------------------------------------------------------- 腾讯 / 新浪

    /** 腾讯 `qt.gtimg.cn`（GBK、`~` 分隔、港美=A 股同一套接口）。 */
    val TENCENT = SourceSpec(
        id = "tencent",
        tier = LegTier.PRIMARY,
        label = "腾讯行情（qt.gtimg.cn）",
        markets = setOf("CN", "HK", "US"),
        bandwidthItems = 60,
        minIntervalMs = 0,
        maxQps = 6.0,
        burst = 6,
        maxBatch = 60,
        // 实测：逐只 minute/query 并发 x3 时失败率仍在 10% 以内，x4 起明显掉；给 3。
        maxConcurrency = 3,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 150,
        cooldownMs = 30_000,
        charset = "GBK",
        note = "服务端上限：无（港/美各塞 300 全回，129KB/146ms；A 股 100 只 52.6KB/108ms）；本值 60 是**带宽预算**；量纲 A股/ETF=手、科创板=股、港美=股，金额 A股万元/港美元",
    )

    /** 新浪 `hq.sinajs.cn`（必须带 Referer，否则 403）+ `Market_Center` 榜单（一页最多 100 行）。 */
    val SINA = SourceSpec(
        id = "sina",
        tier = LegTier.PRIMARY,
        label = "新浪行情（hq.sinajs.cn / Market_Center）",
        markets = setOf("CN"),
        bandwidthItems = 200,
        maxQps = 4.0,
        burst = 4,
        maxBatch = 200,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 200,
        cooldownMs = 20_000,
        pageLimit = 100,
        charset = "GBK",
        note = "服务端上限：无（A 股塞 400 全回 110KB/471ms）；本值 200 是**带宽预算**；列表 Market_Center 一页硬上限 100 行；缺 Referer 直接 403",
    )

    /** 新浪外盘期货 `hf_*`：一次可带多个合约，22 个品种实测全有价。 */
    val SINA_GLOBAL_FUTURES = SourceSpec(
        id = "sina-hf",
        tier = LegTier.PRIMARY,
        label = "新浪外盘期货（hf_*，支持批量）",
        markets = setOf("FUT"),
        bandwidthItems = 22,
        maxQps = 4.0,
        burst = 4,
        maxBatch = 22,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 200,
        cooldownMs = 20_000,
        charset = "GBK",
        note = "2026-11-22：22/22 有价有昨结算；价格单位 USD 或**美分**（HG/C/W/S/BO/CT/KC/LE/GF/LHC 是美分）",
    )

    /**
     * 新浪美股批量（`hq.sinajs.cn/list=gb_...`）。
     *
     * 实测（2026-11-22）：塞 60/100/200 只**全部原样返回**（200 行 69KB/383ms）→ **没有服务端条数上限**，
     * 184–544ms；字段比腾讯多 **52 周高低 + 美股 PE**。所以它是"副源"，但**不是纯备份**。
     */
    val SINA_US = SourceSpec(
        id = "sina-us",
        tier = LegTier.PRIMARY,
        label = "新浪美股批量（gb_*）",
        markets = setOf("US"),
        bandwidthItems = 50,
        maxQps = 4.0,
        burst = 4,
        maxBatch = 50,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 200,
        cooldownMs = 20_000,
        charset = "GBK",
        note = "服务端上限：无（塞 200 全回，69KB/383ms）；本值 50 是**带宽预算**；184–544ms；独有 52 周高低 + PE；需 Referer",
    )

    /**
     * 新浪港股批量（`hq.sinajs.cn/list=rt_hk...`）。
     *
     * 实测（2026-11-22）：塞 60/100/200 只**全部原样返回**（48.6KB/415ms）→ 无服务端上限；331–509ms；
     * 含中英名、成交额（元）、成交量（股）、PE、52 周高低——PE 是腾讯不给的。指数写法 `rt_hkHSI` 也支持。
     */
    val SINA_HK = SourceSpec(
        id = "sina-hk",
        tier = LegTier.PRIMARY,
        label = "新浪港股批量（rt_hk*）",
        markets = setOf("HK"),
        bandwidthItems = 50,
        maxQps = 4.0,
        burst = 4,
        maxBatch = 50,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 200,
        cooldownMs = 20_000,
        charset = "GBK",
        note = "服务端上限：无（塞 200 全回，48.6KB/415ms）；本值 50 是**带宽预算**；331–509ms；含 PE / 52 周高低",
    )


    val TENCENT_HK_BAR = SourceSpec(
        id = "tencent-hk-bar",
        tier = LegTier.PRIMARY,
        label = "腾讯港股日K（hkfqkline，前复权）",
        markets = setOf("HK"),
        bandwidthItems = 1,
        minIntervalMs = 500,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 300,
        cooldownMs = 30_000,
        pageLimit = 640,
        note = "一次最多 640 根（本值）；列序 O/C/H/L（与 A 股同序但单位不同），vol 是股 → /100 手，额单位万 → ×1e4 元",
    )

    /** 新浪 A 股日 K（`CN_MarketDataService.getKLineData`）：volume 是**股**，**无成交额**。 */
    val SINA_CN_BAR = SourceSpec(
        id = "sina-cn-bar",
        tier = LegTier.BACKUP,
        label = "新浪A股日K（CN_MarketDataService，不复权）",
        markets = setOf("CN"),
        bandwidthItems = 1,
        minIntervalMs = 500,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 200,
        cooldownMs = 30_000,
        pageLimit = 500,
        charset = "UTF-8",
        note = "datalen 实测 1023 根即止，本值夹 500；volume 是股 → /100 手；**无 amount 字段**（Bar.amount=0，不拿量×价编）",
    )

    /**
     * 新浪美股日 K（`US_MinKService.getDailyK`）：**一次回全历史**，AAPL 943KB。
     *
     * 这条腿最容易把内存和磁盘吃爆，所以单列 1 QPS，并强制解析后 `takeLast(n)`、
     * 硬上限 5000 根（见 `SinaUsDailyBar`）。
     */
    val SINA_US_BAR = SourceSpec(
        id = "sina-us-bar",
        tier = LegTier.PRIMARY,
        label = "新浪美股日K（US_MinKService，一次回全历史）",
        markets = setOf("US"),
        bandwidthItems = 1,
        minIntervalMs = 1_000,
        maxQps = 1.0,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 15_000,
        retries = 0,
        retryBackoffMs = 500,
        cooldownMs = 60_000,
        pageLimit = 5000,
        charset = "UTF-8",
        note = "一次返回全历史（AAPL 943KB/约 1 万根）→ 必须截断到请求条数、上限 5000 根；volume 是股 → /100 手；amount 实测恒为 0",
    )

    /**
     * 新浪港股分时（`HK_MinlineService.getMinline`）——港股分时的**第二腿**。
     *
     * 单列的理由跟 K 线家族一样：它和 `hq.sinajs.cn` 那批批量快照不是一回事，
     * 混在 SINA（4 QPS）桶里会让"分时挂了"把报价一起封，腿表也分不清谁在拖后腿。
     *
     * 实测（2026-11-24 收盘后）：`{"result":{"data":[[{date,prevclose,m,price,volume,avg_p}, …], …]}}`，
     * 一天 300+ 点；`volume` 是**当分钟股数**（不是累计）、`avg_p` 是累计均价（腾讯那条腿要自己算）。
     */
    /**
     * 新浪美股**指数**日 K（T1，2026-11-27 Lead 分层表）。
     *
     * 为什么必须单独一条腿：美股指数在腾讯/东财全断（腾讯 `usINX`/`usDJI` 只回 1 根、无分时），
     * 新浪 `US_MinKService.getDailyK?symbol=.dji` 是**唯一**能拿全历史的来源。它原来挂在
     * `sina-us-bar`（T2）下面 → `SourceScheduler` 要求 T2 必须带 `withBackupKey` 顶替标记，
     * 直调一律静默拒发，于是 `105.DJI` 只回腾讯兜底的那 1 根。
     * 处理办法不是"给指数破例打标记"（那是把 T2 语义改坏），而是**承认它是主力腿**：T1 + 独立桶。
     *
     * 与 `sina-us-bar` 分桶的原因：两者同主机同路径，只靠 query 里的 `symbol=` 区分
     * （指数是 `.dji/.ixic/.inx`）；共用一个 `burst=1` 的桶会让"一次 943KB 的全历史"把指数挤掉。
     */
    val SINA_US_INDEX = SourceSpec(
        id = "sina-us-index",
        tier = LegTier.PRIMARY,
        label = "新浪美股指数日K（US_MinKService，symbol=.dji/.ixic/.inx）",
        markets = setOf("US"),
        bandwidthItems = 1,
        minIntervalMs = 1_000,
        maxQps = 1.0,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 15_000,
        retries = 0,
        retryBackoffMs = 500,
        cooldownMs = 60_000,
        pageLimit = 5000,
        charset = "UTF-8",
        note = "美股指数日K唯一腿（腾讯/东财对 usDJI/usINX 只回 1 根）；一次回全历史约 30KB，volume 是股",
    )

    val SINA_HK_TREND = SourceSpec(
        id = "sina-hk-trend",
        tier = LegTier.BACKUP,
        label = "新浪港股分时（HK_MinlineService）",
        markets = setOf("HK"),
        bandwidthItems = 1,
        minIntervalMs = 500,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 0,
        retryBackoffMs = 500,
        cooldownMs = 60_000,
        pageLimit = 600,
        charset = "UTF-8",
        note = "volume 是当分钟股数 → /100 手；avg_p 是源给的累计均价（不用自己反推）；首行额外带 date 与 prevclose",
    )

    // ---------------------------------------------------------------- 同花顺


    val THS = SourceSpec(
        id = "ths",
        tier = LegTier.BACKUP,
        label = "同花顺行情/K线/分时（d.10jqka.com.cn）",
        markets = setOf("CN"),
        bandwidthItems = 1,
        minIntervalMs = 340,
        maxQps = 3.0,
        burst = 3,
        maxBatch = 1,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 300,
        cooldownMs = 60_000,
        note = "2026-11-22：无 cookie 可读快照/K线/分时；不支持批量（404）；突发后 502/401 并短时全废",
    )

    /** 同花顺问财（`iwencai.com`）：需要 `hexin-v` 反爬 cookie，403，不能当源。 */
    val THS_WENCAI = SourceSpec(
        id = "ths-wencai",
        tier = LegTier.PRIMARY,
        label = "同花顺问财（需 hexin-v）",
        markets = setOf("CN"),
        bandwidthItems = 1,
        needsCookie = true,
        maxQps = 0.5,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 3_600_000,
        note = "2026-11-22：403（缺 hexin-v），按 needsCookie 永久排除",
    )

    /** 同花顺榜单（`q.10jqka.com.cn`）：一次 200 后来 401，**不可作为稳定源**。 */
    val THS_RANK = SourceSpec(
        id = "ths-rank",
        tier = LegTier.PRIMARY,
        label = "同花顺榜单（q.10jqka.com.cn）",
        markets = setOf("CN"),
        bandwidthItems = 50,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 50,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 300,
        cooldownMs = 60_000,
        pageLimit = 50,
        charset = "GBK",
        note = "2026-11-22：16:0x 曾 200（18772B GBK 表格），16:4x 起带不带 /ajax/1/ 都 401 → 需要会话 cookie 或会临时封",
    )

    // ---------------------------------------------------------------- 其它资讯/公告

    /** 财联社电报（自研 UA 会被拦，必须 okhttp UA）。 */
    val CLS = SourceSpec(
        id = "cls",
        tier = LegTier.PRIMARY,
        label = "财联社电报（cls.cn）",
        markets = setOf("CN"),
        bandwidthItems = 50,
        maxQps = 3.0,
        burst = 3,
        maxBatch = 50,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 300,
        cooldownMs = 30_000,
        note = "2026-11-22：必须 okhttp UA，浏览器 UA 返回 errno=10012",
    )

    /**
     * 华尔街见闻全球快讯（NEWS-BRIEF）。只用于"全市场快讯"合并（AI 消息面分析），个股资讯不挂。
     * 实测 2026-12-21：200 / 0.18s；回包是 JSON（`data.items[]`）。
     */
    val WSCN = SourceSpec(
        id = "wscn",
        tier = LegTier.PRIMARY,
        label = "华尔街见闻快讯（awtmt）",
        markets = setOf("CN"),
        bandwidthItems = 30,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 60,
        timeoutMs = 4_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 60_000,
        note = "2026-12-21：200/0.18s，`data.items[]`；解析后 <3 条判失败（防半残回包冒充成功）",
    )

    /**
     * 金十数据最新快讯（NEWS-BRIEF）。同样是"全市场快讯"合并腿。
     * 实测 2026-12-21：200 / 0.21s；回包是 JS 片段 `var newest=[...]`，取首 `[` 到末 `]` 按 JSON 解析。
     */
    val JIN10 = SourceSpec(
        id = "jin10",
        tier = LegTier.PRIMARY,
        label = "金十数据快讯（flash_newest）",
        markets = setOf("CN"),
        bandwidthItems = 30,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 60,
        timeoutMs = 4_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 60_000,
        note = "2026-12-21：200/0.21s；JS 片段不是 JSON，勿用正则抠字段；<3 条判失败",
    )

    /** 开盘红（`apphis.kaipanhong.com`）：情绪面/涨停池/板块排行。 */
    val KAIPANHONG = SourceSpec(
        id = "kph",
        tier = LegTier.PRIMARY,
        label = "开盘红（涨停池/情绪/板块）",
        markets = setOf("CN"),
        bandwidthItems = 50,
        maxQps = 2.0,
        burst = 2,
        maxBatch = 50,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 400,
        cooldownMs = 60_000,
        note = "2026-11-22：POST 表单 + 固定 App 参数；HisZhangFuDetail 的 ZT 含炸板、SJZT 是实封",
    )

    /** 巨潮公告（`POST` 表单，30 条/页）。 */
    val CNINFO = SourceSpec(
        id = "cninfo",
        tier = LegTier.PRIMARY,
        label = "巨潮公告",
        markets = setOf("CN"),
        serverMaxItems = 30,
        bandwidthItems = 30,
        maxQps = 1.5,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 300,
        cooldownMs = 60_000,
        note = "2026-11-22：POST 表单、30 条/页",
    )

    /** 深交所交易日历（按月取，一个月只请求一次）。 */
    val SZSE = SourceSpec(
        id = "szse",
        tier = LegTier.BACKUP,
        label = "深交所交易日历",
        markets = setOf("CN"),
        bandwidthItems = 1,
        maxQps = 0.5,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 500,
        cooldownMs = 3_600_000,
        note = "2026-11-22：按月取，月度缓存 12h",
    )

    /** 通达信 TCP：不是 HTTP，但同样需要"请求之间留缝"，否则服务端主动断。 */
    val TDX = SourceSpec(
        id = "tdx",
        tier = LegTier.PRIMARY,
        label = "通达信 TCP 行情",
        transport = "tcp",
        markets = setOf("CN"),
        bandwidthItems = 80,
        maxQps = 10.0,
        burst = 10,
        maxBatch = 80,
        timeoutMs = 4_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 300_000,
        note = "快但会掉线；连续失败 3 次熔断 60 秒（到期半开探测一次，换网即重置）；转债/ETF 的价格小数位不同（dec=2/3/4）",
    )

    // ---------------------------------------------------------------- 1.9.8 新增源


    val TUSHARE = SourceSpec(
        id = "tushare",
        tier = LegTier.KEY,
        label = "tushare pro（用户 token）",
        markets = setOf("CN", "HK", "US"),
        bandwidthItems = 1,
        maxQps = 1.0,
        burst = 2,
        // 2026-11-23 实测：daily 772ms、daily_basic 132ms 连发都正常，说明真实额度远松于 1 次/分钟；
        // 之前没配 minIntervalMs，令牌桶在 3 条之后给出"需等 58s"（= 1 QPS 桶被 burst 打空后按秒补），
        // 把能力体检里的 5 个接口误报成"限速中"。600ms 是"连发不炸、又不至于排队一分钟"的折中。
        minIntervalMs = 600,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 400,
        // 3 秒而不是 60 秒：`report(ok=false)` 会**整源**冷却，而 tushare 的限流是按接口的
        // （trade_cal 1 次/小时已由 TushareClient.apiBlocked 单独兜）。2026-11-23 实测踩过：
        // adj_factor 单条不可达 → 整源冷却 60s → 体检里后面 5 个接口全报"需等 58794ms"，

        cooldownMs = 3_000,
        note = "2026-11-22：40101 同时表示没填/填错/接口名错（靠 msg 区分）；配额错 -2001/-2002 未实测",
    )


    val YFINANCE = SourceSpec(
        id = "yfinance",
        tier = LegTier.BACKUP,
        label = "yfinance（Yahoo chart，默认关闭）",
        markets = setOf("US", "HK", "FUT"),
        bandwidthItems = 1,
        freshConnection = true,
        failFastOnDisconnect = true,
        maxQps = 0.4,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 0,
        retryBackoffMs = 1_000,
        cooldownMs = 300_000,
        note = "2026-11-22 本机 429（IP throttle，非端点故障）；默认关闭；真机待验；v7 quote 需 crumb 不可用",
    )

    /**
     * 同花顺官方 REST（`fuyao.aicubes.cn`，Header `X-api-key`）。
     *
     * 定位：**A 股**的快照/历史 K 线/交易日历/估值批量的候选腿。它没有分钟 K、tick、
     * Level-2，也没有港美行情（港股只有新股），所以永远进不了分时与港美的候选。
     *
     * **2026-11-29 已用真 Key 实测**（不再是推断）：137 个文档示例端点 110 通；延迟单票快照 0.23s、
     * 日历 0.23s；配额 40 次/16s 与 180 次/72s 全 code=0 无 4001。限流档位与
     * `HithinkBudget`（`hithink/HithinkClient.kt`）必须一致，改一处必改另一处。
     * 另有 11 条端点恒 `2004 端内专用`（分时/资金流/筹码），**不是缺 Key 的问题，别去试**。
     */
    val HITHINK = SourceSpec(
        id = "hithink",
        tier = LegTier.KEY,
        label = "同花顺 fuyao（官方 REST，需 API Key）",
        markets = setOf("CN"),
        // 快照最多 100 个 thscode/请求（文档 `prices.md` 的参数说明）；带宽预算按 100 记，
        // 但实际调用点仍按"一页自选 10~30 只"分批，别为了凑满把 URL 撑到 8KB。
        bandwidthItems = 100,
        // 2026-11-29 真 Key 实测定档：40 次/16s、180 次/72s（≈150/分）全部 code=0 无 4001
        // → 分钟上限 200（峰值留 33% 余量）、单请求最小间隔 120ms（fuyao_demo 实测 0.12s 安全）。
        // 换算 200/60 ≈ 3.33 QPS。**这两个数字必须与 `HithinkBudget` 的 MAX_PER_MINUTE /
        // MIN_INTERVAL_MS 保持一致**：调度层令牌桶与客户端内闸同时生效，两边不一致就是双重限流。
        maxQps = 3.3,
        burst = 3,
        minIntervalMs = 120,
        maxBatch = 100,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 500,

        cooldownMs = 10_000,
        // 需要 Key 才能用 → 可以人工开关，但**不能当默认主源**；没有 Key 时闸门直接拒发（不进冷却）
        needsCookie = true,
        needsKey = true,
        note = "2026-11-23：HTTP 恒 200、业务码在 body.code（2001/2003/2004/3001/3002/4001/5xxx）；" +
            "无 Key 实测 2003 Missing X-api-key（287/176ms）。延迟：单票快照 79ms、20 只批量 89ms、" +
            "日 K 650 根 208ms、交易日历 171ms、估值 142ms；与 TDX 同日收盘差 0.019%。" +
            "2026-11-29 真 Key 全扫 137 个文档示例：110 通、11 条 2004 端内专用（分时/资金流/筹码永不外放）、" +
            "13 条 3001 是样例代码过期。配额实测：40 次/16s、180 次/72s 全 code=0 无 4001 → " +
            "预算闸门定档 200 次/分 + 最小间隔 120ms（超限立刻失败不排队，见 HithinkBudget）",
    )



    /**
     * Finnhub：美股快照/公司新闻/基本面。
     *
     * 实测（2026-11-24 03:0x，无 Key）：`/quote?symbol=AAPL` 回 **401 `{"error":"Please use an API key."}`**（885ms），
     * 说明域名可达、鉴权边界清晰。免费档 60 次/分；**日 K（`/stock/candle`）在付费档**，别当免费能力。
     * 尚未接客户端 → `SourceAdmin.NOT_WIRED`。
     */
    val FINNHUB = SourceSpec(
        id = "finnhub",
        tier = LegTier.KEY,
        label = "Finnhub（需 API Key）",
        markets = setOf("US"),
        // 2026-11-29 真 Key 实测：60 次 quote 用时 73s、**20 次无间隔连打全部 HTTP 200、无一次 429**，
        // 单次响应 0.8–1.2s。旧值 1.0 QPS 是"没证据时的保守猜测"，实测支持下提到 3.0：
        // 仍是免费档 60 次/分的一半，但足以让美股报价/52 周高低/新闻三条腿同时跑。
        maxQps = 3.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 1,
        retryBackoffMs = 500,
        cooldownMs = 30_000,
        needsKey = true,
        note = "2026-11-24 无 Key 实测 401 Please use an API key（885ms）。" +
            "2026-11-29 真 Key 实测：/quote 无成交量无均价、20 次无间隔无 429（单次 0.8–1.2s）；" +
            "能用 profile2/metric/company-news/financials-reported/earnings/recommendation/insider/peers/calendar；" +
            "/stock/candle 与 price-target/split/dividend/etf/forex/indicator/index 全 403（免费档不给）→ 没有 K 线",
    )

    /**
     * Tiingo：美股日线（免费档）+ 新闻。
     *
     * 实测（2026-11-24，无 Key）：`daily/AAPL` 回 **403 `{"detail":"Please supply a token"}`**，域名可达。
     * 免费档有限标的、50 次/小时·每标的。尚未接客户端。
     */
    val TIINGO = SourceSpec(
        id = "tiingo",
        tier = LegTier.KEY,
        label = "Tiingo（需 API Token）",
        markets = setOf("US"),
        maxQps = 1.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 1,
        retryBackoffMs = 500,
        cooldownMs = 30_000,
        needsKey = true,
        note = "2026-11-24 无 Key 实测 403 Please supply a token（813ms）；免费档日线有限标的 + 50 次/小时·每标的",
    )

    /**
     * Twelve Data：美股/港股快照 + 分钟线 + 部分基本面。
     *
     * 实测（2026-11-24，无 Key）：`quote?symbol=AAPL` 回 **401 apikey 缺失/不正确**，域名可达。
     * 免费 8 次/分、800 次/天 —— 比 Finnhub 严，只能当补齐源。尚未接客户端。
     */
    val TWELVEDATA = SourceSpec(
        id = "twelvedata",
        tier = LegTier.KEY,
        label = "Twelve Data（需 API Key）",
        markets = setOf("US", "HK"),
        maxQps = 0.7,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 1,
        retryBackoffMs = 600,
        cooldownMs = 60_000,
        needsKey = true,
        note = "2026-11-24 无 Key 实测 401（826ms）；免费 8 次/分、800 次/天",
    )


    val FTSHARE = SourceSpec(
        id = "ftshare",
        tier = LegTier.KEY,
        label = "FTShare（可选 Key）",
        markets = setOf("CN", "HK", "US"),
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 1,
        retryBackoffMs = 500,
        cooldownMs = 30_000,
        // ⚠️ 免 Key 可用 → 不是 needsKey，避免"没填 Key 就被拦"
        needsKey = false,
        note = "2026-11-24：公共额度免 Key 可用；填 FTSHARE_API_KEY 后额度独立。未接客户端（NOT_WIRED）",
    )


    val DEFAULT_DISABLED: Set<String> = setOf(YFINANCE.id)

    /** 全部 spec（探针/文档/设置页都从这里读，避免第二份真相） */
    /** 百度行情（A 股五档 + 快照）。只进 BOOK 候选，不进 QUOTES（参数组合敏感，改了就 403）。 */
    val BAIDU = com.ceres.data.baidu.BaiduQuote.SPEC

    /** 同花顺分时（`d.10jqka.com.cn/v6/time/…/last.js`），免 key 免 cookie。 */
    val THS_TRENDS = com.ceres.data.ths.ThsTrends.SPEC

    /**
     * 东财港美 F10（公司资料 / 分红）：`datacenter.eastmoney.com/securities/api/data/v1/get`。
     *
     * 与 `em-dc`（`datacenter-web`）**不是同一个主机**，必须单独一条：否则会和 datacenter-web 挤同一个桶，
     * 分红查询把财报配额吃掉。实测 2026-11-25：有记录的标的 20 连发 100% 成功、211–254ms，
     * 2 QPS 留了很大余量；冷却 60s（F10 是静态档案，失败多半是网络）。
     */
    val EM_F10 = SourceSpec(
        id = "em-f10",
        tier = LegTier.PRIMARY,
        label = "东方财富港美 F10（公司资料/分红）",
        markets = setOf("HK", "US"),
        bandwidthItems = 1,
        minIntervalMs = 500,
        maxQps = 2.0,
        burst = 3,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 0,
        retryBackoffMs = 500,
        cooldownMs = 60_000,
        pageLimit = 50,
        charset = "UTF-8",
    )


    val EM_ARTICLE = SourceSpec(
        id = "em-article",

        // 它原来是 BACKUP，而 `NewsArticleFetcher.fetch` 是直调、不带顶替标记 →
        // 闸门按"T2 备用腿但没有顶替标记"拒绝发请求 → 每篇正文都抽不出来、界面写"正文这次没有取到"。
        // 频率低不等于"可以当备用"：备用腿的语义是"主腿失败时顶一次"，而这里根本没有主腿。
        tier = LegTier.PRIMARY,
        label = "东方财富财经正文页（静态 HTML）",
        markets = setOf("CN"),
        bandwidthItems = 1,
        minIntervalMs = 300,
        maxQps = 2.0,
        burst = 3,
        maxBatch = 1,
        timeoutMs = 8_000,
        retries = 1,
        retryBackoffMs = 400,
        cooldownMs = 60_000,
        pageLimit = 0,
        charset = "UTF-8",
        note = "2026-11-25 实测：20/20 200、单次 180–640ms、正文 40–120KB、无 429（QPS 上限为保守取值，未做压力测试）",
    )


    val JISILU = SourceSpec(
        id = "jisilu",
        tier = LegTier.PRIMARY,
        label = "集思录（可转债列表，游客前 30 条）",
        markets = setOf("CN"),
        bandwidthItems = 1,
        minIntervalMs = 5_000,
        maxQps = 0.2,
        burst = 1,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 0,
        retryBackoffMs = 2_000,
        cooldownMs = 60_000,
        pageLimit = 0,
        charset = "UTF-8",
        note = "2026-11-24 实测：20 次 8 成功（TCP 重置为主）、最小间隔 5s、游客 30 条、强赎天数为 null",
    )

    /**
     * 基金三条腿的**展示用** spec。
     *
     * 为什么要有它：基金走的是自有客户端（`fund/FundSource.kt` 的小倍养基 REST、
     * `fundf10.eastmoney.com` 静态页、`pingzhongdata` 大 JS），按那边的 KDoc 它们
     * **故意不进 `NetGate`**（不同服务商、量极低、混进行情限流只会互相拖累）。
     * 于是闸门桶里永远没有它们 —— 命中率仪表板的整个「基金」页签会是空的。
     *
     * 所以这里登记三条「只用于展示」的 spec：吃了 `SourceAdmin.legOf` 的层/传输字段，
     * 不进 [forHost]、不进 [ALL] 的候选语义（它们不在任何候选表里）。`maxQps` 写客户端里的
     * 真实值，`transport = "local-client"` 让人一眼看出"它不经闸门"。
     */
    val FUND_DIVIDEND_PAGE = SourceSpec(
        id = "fund-eastmoney",
        tier = LegTier.PRIMARY,
        label = "东财基金页（档案/分红）",
        markets = setOf("CN"),
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 10_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 0,
        transport = "local-client",
        note = "fundf10.eastmoney.com 静态页；自有客户端，不经闸门（见 fund/FundSource.kt 的 KDoc）",
    )

    val FUND_BENCHMARK = SourceSpec(
        id = "xiaobeiyangji",
        tier = LegTier.PRIMARY,
        label = "小倍养基（净值/估值/持仓）",
        markets = setOf("CN"),
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 12_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 0,
        transport = "local-client",
        note = "api.xiaobeiyangji.com 公开 REST；自有客户端，不经闸门（见 fund/FundSource.kt 的 KDoc）",
    )

    val FUND_HISTORY = SourceSpec(
        id = "pingzhong",
        tier = LegTier.BACKUP,
        label = "东财历史净值（pingzhongdata）",
        markets = setOf("CN"),
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 15_000,
        retries = 0,
        retryBackoffMs = 0,
        cooldownMs = 0,
        transport = "local-client",
        note = "fund.eastmoney.com/pingzhongdata/<code>.js；自有客户端，不经闸门",
    )

    val ALL: List<SourceSpec> = listOf(
        EASTMONEY_DATACENTER, EASTMONEY_PUSH2, EASTMONEY_PUSH2HIS, EASTMONEY_NEWS,
        TENCENT, SINA, SINA_GLOBAL_FUTURES,
        THS, THS_WENCAI, THS_RANK,
        CLS, WSCN, JIN10, KAIPANHONG, CNINFO, SZSE, TDX,
        SINA_US, SINA_HK, TUSHARE, YFINANCE, HITHINK,
        TENCENT_HK_BAR, SINA_CN_BAR, SINA_US_BAR, SINA_HK_TREND,
        // 2026-11-27 perf 新增：美股指数日 K（唯一腿，原挂在 sina-us-bar 下被 T2 闸门拒发）
        SINA_US_INDEX,
        FINNHUB, TIINGO, TWELVEDATA, FTSHARE,
        // 2026-11-24 perf 新增：五档与分时。spec 常量写在各自源文件里，这里只**登记**，
        // 不复制一份（两份定义一定会漂：改了 maxQps 忘了改另一处，腿表就说反话）。
        BAIDU, THS_TRENDS,
        // 2026-11-25 datascout 新增：东财港美 F10（公司资料 G21 / 分红 G19）
        EM_F10,
        // 2026-11-25 perf 新增：把自己 new HttpURLConnection 的两类出口收进闸门
        EM_ARTICLE, JISILU,
    )

    /**
     * 基金三条「只用于展示」的 spec：它们**不在 [ALL]**（不在任何候选表、不进 `forHost`），
     * 但腿表要拿它们的 tier/transport/label 去画行，所以 `byId` 也要认。
     *
     * 不加这一段会怎样：`SourceAdmin.legOf` 拿不到 spec → 整行标「该源未在 SourceRegistry 登记」
     * （截图上是三条腿全变灰点、层显示「未标层`），看着像我的登记写错了。
     */
    private val displayOnly: List<SourceSpec> = listOf(FUND_BENCHMARK, FUND_HISTORY, FUND_DIVIDEND_PAGE)

    private val byId = (ALL + displayOnly).associateBy { it.id }

    fun byId(id: String): SourceSpec? = byId[id]

    /**
     * 按 URL 主机名反推 spec（HTTP 层只有一个出口，别让调用点各自传 spec）。
     * 认不出来返回 null，调用方走"无 spec"的保守默认（不限速、不冷却）。
     */
    fun forHost(host: String): SourceSpec? {
        val h = host.lowercase()
        return when {
            // 港美 F10 与 datacenter-web 是**两个主机**：先认路径，否则 `datacenter.eastmoney.com` 会掉进
            // 兜底的 datacenter-web/other 分支，分红与财报共用一个配额桶。
            h.contains("datacenter.eastmoney.com") || (h.contains("datacenter") && h.contains("/securities/api/")) -> EM_F10
            h.contains("datacenter") -> EASTMONEY_DATACENTER
            h.contains("push2his") -> EASTMONEY_PUSH2HIS
            h.contains("push2") -> EASTMONEY_PUSH2
            h.contains("np-listapi") || h.contains("newsapi") -> EASTMONEY_NEWS
            // 正文页与 API 不同站（静态 HTML），单给一个桶：详情页一次抓 3 条不能挤占资讯列表的配额
            h.contains("finance.eastmoney.com") -> EM_ARTICLE
            h.contains("jisilu.cn") -> JISILU
            h.contains("finance.pae.baidu.com") -> BAIDU
            // 同花顺分时与同花顺其它接口同主机：只能按路径分（`/v6/time/`），否则
            // 分时请求会落进 THS 的桶里，两条腿共用一个 QPS，腿表也分不清谁在拖后腿。
            h.contains("/v6/time/") -> THS_TRENDS
            h.contains("d.10jqka.com.cn") -> THS
            h.contains("q.10jqka") -> THS_RANK
            h.contains("iwencai") -> THS_WENCAI
            // K 线家族先认路径再认主机：三条腿与各自的快照腿同 host，
            // 按主机名分只会全部落进 TENCENT/SINA 的 6 QPS、4 QPS 桶，把报价的配额吃掉。
            h.contains("hkfqkline") -> TENCENT_HK_BAR
            h.contains("getklinedata") -> SINA_CN_BAR
            // 国内/外盘期货日 K 与分时（`stock2.finance.sina.com.cn`，`GlobalFuturesService.getGlobalFuturesDailyKLine`
            // / `InnerFuturesNewService.getDailyKLine|getFewMinLine`）。
            //
            // **必须排在下一条 `getdailyk` 之前**（2026-12-09 修）：`getDailyKLine` 小写后**包含** `getdailyk`，
            // 于是期货日 K 一直掉进 `SINA_US_BAR`（美股个股日 K，1 QPS/`sina-us-bar`）——
            // 腿表明明写着 `sina-hf`，配额与战绩却记在美股那条腿名下：又一次"没用的被记成用了"。
            // 归到 `sina-hf` 是因为 `DayPolicy` 的 FUT 候选表（`CANDIDATES_FUT` 的 BARS/TRENDS）里
            // **就写着这条腿 id**，改映射是让"谁被调用了"与"谁被记账了"对上，不动候选表。
            h.contains("stock2.finance.sina") || h.contains("innerfuturesnewservice") ||
                h.contains("getglobalfuturesdailykline") -> SINA_GLOBAL_FUTURES
            // 美股指数与个股**同主机同路径**，只能按 query 里的 `symbol=` 分（指数是 `.dji/.ixic/.inx`）。
            // 不分桶的后果实测过：指数去挤个股那个 burst=1 的桶，个股又白吃指数那次 62 字节空包。
            h.contains("getdailyk") && h.contains("symbol=.") -> SINA_US_INDEX
            h.contains("getdailyk") -> SINA_US_BAR
            h.contains("hk_minlineservice") || h.contains("getminline") -> SINA_HK_TREND
            h == "qt.gtimg.cn" || h.contains("gtimg.cn") -> TENCENT
            // 新浪四种批量（`gb_`美股 / `rt_hk`港股 / `hf_`外盘期货 / `nf_`国内期货）**共用 hq.sinajs.cn**，
            // 主机名分不出市场，只能按 **query 里的代码前缀**分桶（2026-12-09 修，T-041）。
            //
            // 修之前：四种批量 + A 股报价全落进通用 `SINA`（markets=CN、4 QPS、`maxConcurrency=1`），
            // 于是"港美报价"与"A 股自选报价"抢**同一个并发名额**；`GlobalFutures.kt:46` 那句
            // `?: SINA_GLOBAL_FUTURES` 也就永远走不到（forHost 从不返回 null），外盘期货同样在挤这一个名额。
            // 现在四种批量各归各的桶（三条 spec 本来就有，只是从来没人让它生效），`nf_` 留通用 SINA（同为 CN 市场）。
            h.contains("hq.sinajs.cn") || h.contains("sinajs") -> when {
                h.contains("gb_") -> SINA_US
                h.contains("rt_hk") -> SINA_HK
                h.contains("hf_") -> SINA_GLOBAL_FUTURES
                else -> SINA
            }
            h.contains("sina.com.cn") || h.contains("sina.cn") -> SINA
            // 同花顺扶摇**故意不匹配这里**：它有自己的一套额度（`HithinkClient.HithinkBudget`
            // 200 次/分 + 120ms 最小间隔），与 `SourceSpec.HITHINK` 是同一组数字的两种实现。
            // 两边都各发一份令牌桶 = 同一组限速叠两层，而且 `HithinkLegStats` 与闸门的
            // `report()` 会为**同一次请求**各记一次数（分子分母都翻倍）。
            // 所以保持返回 null：限速归 `HithinkBudget`，记账归 `HithinkLegStats`，各一条路。
            h.contains("cls.cn") -> CLS
            h.contains("kaipanhong") -> KAIPANHONG
            h.contains("cninfo") -> CNINFO
            h.contains("szse.cn") -> SZSE
            h.contains("finance.yahoo.com") || h.contains("yahooapis") -> YFINANCE
            h.contains("tushare.pro") -> TUSHARE
            else -> null
        }
    }
}
