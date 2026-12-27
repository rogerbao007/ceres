package com.ceres.data.boards

import com.ceres.data.global.Gs


data class BoardProxy(
    /** 展示名（"科技""黑色"…）。 */
    val label: String,
    /** 内部代码：美股是 secid、港股是自造码（`hk.basket.tech`）、期货 `fut.ferrous`。 */
    val code: String,
    /** 参与计算的 secid 列表。单成员 = 直接取那只（ETF），多成员 = 等权平均。 */
    val members: List<String>,
    /** `etf` / `basket` / `category`。 */
    val kind: String,
)

object BoardProxies {

    // ------------------------------------------------------------------ 美股：SPDR 行业 ETF

    /**
     * 11 只 SPDR Select Sector ETF（实测 2026-11-26 05:15 腾讯 `usXLK…usXLC` 全部有价：
     * XLK 155.82 −0.81%、XLE 60.88 +0.71%、XLF 56.50 +0.70%、XLV 183.62 −0.60%、
     * XLI 162.92 +0.81%、XLP 92.28 +0.44%、XLY 117.48 −0.20%、XLU 43.61 +0.48%、
     * XLB 51.20 +2.05%、XLRE 43.86 +0.92%、XLC 105.38 +0.89%）。
     *
     * 顺序按 GICS 板块大小排（科技最大），让页面上"最大的板块在最上面"。
     */
    val US_ETF: List<BoardProxy> = listOf(
        BoardProxy("科技", "105.XLK", listOf("105.XLK"), "etf"),
        BoardProxy("金融", "105.XLF", listOf("105.XLF"), "etf"),
        BoardProxy("医疗保健", "105.XLV", listOf("105.XLV"), "etf"),
        BoardProxy("可选消费", "105.XLY", listOf("105.XLY"), "etf"),
        BoardProxy("通信服务", "105.XLC", listOf("105.XLC"), "etf"),
        BoardProxy("工业", "105.XLI", listOf("105.XLI"), "etf"),
        BoardProxy("必需消费", "105.XLP", listOf("105.XLP"), "etf"),
        BoardProxy("能源", "105.XLE", listOf("105.XLE"), "etf"),
        BoardProxy("公用事业", "105.XLU", listOf("105.XLU"), "etf"),
        BoardProxy("房地产", "105.XLRE", listOf("105.XLRE"), "etf"),
        BoardProxy("材料", "105.XLB", listOf("105.XLB"), "etf"),
    )

    // ------------------------------------------------------------------ 港股：代表股等权组合

    /**
     * 恒生行业指数实测取不到（`hkHSNF`/`hkHSPC`/`hkHSHCI` 全 `pv_none_match`，
     * `rt_hkHSNF` 回空串），所以用**行业代表股等权**。
     *
     * 选股标准：该行业市值最大、流动性最好的 3–5 只港股通标的；不追求完整覆盖，
     * 追求"页面上一眼看得出今天哪个行业在涨"。
     */
    val HK_BASKET: List<BoardProxy> = listOf(
        BoardProxy(
            "科技/互联网", "hk.basket.tech",
            listOf("116.00700", "116.09988", "116.03690", "116.01810", "116.09618"), "basket",
        ),
        BoardProxy(
            "金融", "hk.basket.fin",
            listOf("116.00005", "116.02318", "116.03988", "116.00939", "116.01398"), "basket",
        ),
        BoardProxy(
            "地产", "hk.basket.realestate",
            listOf("116.01109", "116.00016", "116.00001", "116.01209"), "basket",
        ),
        BoardProxy(
            "能源", "hk.basket.energy",
            listOf("116.00883", "116.00386", "116.00857"), "basket",
        ),
        BoardProxy(
            "医药", "hk.basket.health",
            listOf("116.01177", "116.01093", "116.06160"), "basket",
        ),
        BoardProxy(
            "消费", "hk.basket.consumer",
            listOf("116.09633", "116.02319", "116.00291", "116.01929"), "basket",
        ),
        BoardProxy(
            "电讯", "hk.basket.telecom",
            listOf("116.00941", "116.00762", "116.00728"), "basket",
        ),
        BoardProxy(
            "公用事业", "hk.basket.utility",
            listOf("116.00002", "116.00003", "116.00836"), "basket",
        ),
    )

    // ------------------------------------------------------------------ 期货：品种六分类

    /**
     * 内盘六类。归类按交易所品种表的常规分法，**不看涨跌**（分类是静态事实，不是行情派生物）。
     *
     * **成员一律由 `Gs.futSecid(品种码)` 生成，不许手写 secid**（2026-12-06 修）：
     * 原先这里手写 `113.im`（铁矿石）、`113.scm`（原油）、`113.tam`（PTA）、`113.mm`（豆粕）、
     * `113.srm`/`113.cfm`/`113.fgm`（郑商所）—— 这些**全是错的**。东财把期货摊在五个市场号里，
     * 同一个品种换号就回 `data:null`（`FUT_MARKET_NO` 那份实测表是唯一权威）：
     * 铁矿石/豆粕/豆油/棕榈油在 114，PTA/甲醇/棉花/白糖/玻璃在 115（且**必须大写**），原油在 142。
     * 原来的写法只有新浪腿能出数（新浪按品种名映射 `nf_RB0`，不看市场号），
     * 于是"东财那条腿一直空着"没人发现——症状是新闻整块空、代理行忽有忽无，都不像"号写错了"。
     *
     * 成员只取 `Gs.FUT_CONTRACTS` 里**实测有价**的那 15 个品种（`nf_*` 全部 200 实测见 2026-12-06），
     * 六类各 ≥2 个成员，满足 `BoardProxyProbe` 判据②。
     */
    val FUT_CATEGORIES: List<BoardProxy> = listOf(
        // rbm 螺纹钢 / im 铁矿石
        BoardProxy("黑色", "fut.ferrous", futSecids("rbm", "im"), "category"),
        // cum 沪铜 / alm 沪铝
        BoardProxy("有色", "fut.base", futSecids("cum", "alm"), "category"),
        // scm 原油 / tam PTA / mam 甲醇 / fgm 玻璃
        BoardProxy("能化", "fut.energy", futSecids("scm", "tam", "mam", "fgm"), "category"),
        // mm 豆粕 / ym 豆油 / pm 棕榈油
        BoardProxy("农产品", "fut.agri", futSecids("mm", "ym", "pm"), "category"),
        // aum 沪金 / agm 沪银
        BoardProxy("贵金属", "fut.precious", futSecids("aum", "agm"), "category"),
        // srm 白糖 / cfm 棉花
        BoardProxy("软商品", "fut.soft", futSecids("srm", "cfm"), "category"),
    )

    private fun futSecids(vararg codes: String): List<String> = codes.map { Gs.futSecid(it) }

    /**
     * 外盘六类（新浪 `hf_*`，与 [com.ceres.data.markets.GlobalFutures.CONTRACT_LIST] 的 22 个
     * 有行情的合约一致）。这里只放代码，名字/乘数仍在 `GlobalFutures` 那张表里——
     * 两份名字必漂，代码集合不会。
     */
    val HF_CATEGORIES: List<BoardProxy> = listOf(
        BoardProxy("贵金属", "hf.precious", listOf("GC", "SI"), "category"),
        BoardProxy("有色", "hf.base", listOf("HG"), "category"),
        BoardProxy("能化", "hf.energy", listOf("CL", "QM", "NG", "HO"), "category"),
        BoardProxy("农产品", "hf.agri", listOf("C", "W", "S", "SM", "BO", "LE", "GF", "LHC"), "category"),
        BoardProxy("软商品", "hf.soft", listOf("CT", "KC", "CC"), "category"),
        BoardProxy("股指期货", "hf.equity", listOf("ES", "NQ", "YM", "BTC"), "category"),
    )

    /**
     * 按市场取代理表。
     *
     * **FUT 只给内盘六类**（2026-12-06 修）：原先这里写 `FUT_CATEGORIES + HF_CATEGORIES`，
     * 而真机 `GlobalRepository.marketBoards()` 对 FUT 只取 `FUT_CATEGORIES`——
     * 两边分叉的后果是港美期货页在**预览**里多出六行外盘类别（「贵金属」「有色」「能化」
     * 各出现两次，`fut-market` 样张当场能看到），而真机上根本没有这六行。
     * 预览与真机口径必须同源，否则我读图核校时读的是另一个东西。
     *
     * 外盘 `HF_CATEGORIES` 目前**没有生产调用者**：`GlobalRepository.quotes()` 只认带市场号的
     * secid，裸 `GC`/`SI` 会被挡掉，接不通。它留在这里是给"将来外盘有行情"预留的表，
     * 不进 `of()`；要用必须先让 `quotes()` 认这些合约。
     */
    fun of(mode: String): List<BoardProxy> = when (mode) {
        "US" -> US_ETF
        "HK" -> HK_BASKET
        "FUT" -> FUT_CATEGORIES
        else -> emptyList()
    }

    /**
     * 期货成员名：**键由 `Gs.futSecid(品种码)` 生成**，不手写 secid。
     *
     * 手写时踩过一次：表里写 `113.tam`（PTA 的正确 secid 是 `115.TAM`），名字永远查不到，
     * 界面上「领涨 tam」这种裸代码就是这么来的。凡是有"权威换算函数"的东西都不要二次手抄。
     *
     * **必须声明在 [MEMBER_NAMES] 之前**：Kotlin 的 object 按源码顺序初始化，
     * 写在后面时 `MEMBER_NAMES` 那一行读到的是 null（编译不报错，名字整块丢失）。
     */
    private val FUT_MEMBER_NAMES: Map<String, String> = mapOf(
        "rbm" to "螺纹钢", "im" to "铁矿石",
        "cum" to "沪铜", "alm" to "沪铝",
        "scm" to "原油", "tam" to "PTA", "mam" to "甲醇", "fgm" to "玻璃",
        "mm" to "豆粕", "ym" to "豆油", "pm" to "棕榈油",
        "aum" to "沪金", "agm" to "沪银",
        "srm" to "白糖", "cfm" to "棉花",
    ).mapKeys { (code, _) -> Gs.futSecid(code) }

    /**
     * 代理成员的**展示名**（2026-12-06）。
     *
     * 为什么放在这里而不是取自行情：真机的名字来自行情腿，但 **mock/离线兜底没有名字表**，
     * 于是离屏样张里港股那行会印出「领涨 03988」「领涨 00001」——代码冒充股票名，
     * 读图核校时看不出「这行到底是不是接了真数据」。
     *
     * 这张表只用于"拿不到行情名字时的兜底"，`BoardQuote.leaderName` 仍优先用行情里的名字。
     * 名字是静态事实（不是行情），与 [HK_BASKET] 的成员一一对应；改成员必须同步改这里，
     * `BoardProxyProbe` 会核对"每个成员都有名字"。
     */
    val MEMBER_NAMES: Map<String, String> = mapOf(
        // ---- 港股 ----
        "116.00700" to "腾讯控股", "116.09988" to "阿里巴巴-W", "116.03690" to "美团-W",
        "116.01810" to "小米集团-W", "116.09618" to "京东集团-SW",
        "116.00005" to "汇丰控股", "116.02318" to "中国平安", "116.03988" to "中国银行",
        "116.00939" to "建设银行", "116.01398" to "工商银行",
        "116.01109" to "华润置地", "116.00016" to "新鸿基地产", "116.00001" to "长和",
        "116.01209" to "华润万象生活",
        "116.00883" to "中国海洋石油", "116.00386" to "中国石油化工", "116.00857" to "中国石油",
        "116.01177" to "中国生物制药", "116.01093" to "石药集团", "116.06160" to "百济神州-B",
        "116.09633" to "农夫山泉", "116.02319" to "蒙牛乳业", "116.00291" to "华润啤酒",
        "116.01929" to "周大福",
        "116.00941" to "中国移动", "116.00762" to "中国联通", "116.00728" to "中国电信",
        "116.00002" to "中电控股", "116.00003" to "香港中华煤气", "116.00836" to "华润电力",
        // ---- 美股：SPDR 行业 ETF（名字即板块名，leader 就是它自己）----
        "105.XLK" to "科技 ETF", "105.XLF" to "金融 ETF", "105.XLV" to "医疗 ETF",
        "105.XLY" to "可选消费 ETF", "105.XLC" to "通信 ETF", "105.XLI" to "工业 ETF",
        "105.XLP" to "必需消费 ETF", "105.XLE" to "能源 ETF", "105.XLU" to "公用事业 ETF",
        "105.XLRE" to "房地产 ETF", "105.XLB" to "材料 ETF",
    ) + FUT_MEMBER_NAMES

    /** 代理成员名（查不到返回 null，调用方退回行情名或裸代码）。 */
    fun memberName(secid: String): String? = MEMBER_NAMES[secid]
}
