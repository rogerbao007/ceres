package com.ceres.ui


enum class CnOnly(
    /** 探针与日志用的稳定 id（别改：改动会让既有探针的期望值失效）。 */
    val id: String,

    val title: String,
    /** 一句话说清"为什么这个市场没有它"（兜底页用，也用于入口禁用时的提示）。 */
    val why: String,
) {
    QUANT(
        id = "quant",
        title = "量化筛选",
        why = "量化的评分（主力净占比、承接、5 分钟增量、换手与市值下沉）全部读 A 股全市场快照，" +
            "港股/美股/期货的免费通道既给不出这套字段，也没有对应的板块与资金流。切到 A 股就能用。",
    ),
    DUAL_POOL(
        id = "dual-pool",
        title = "双池交集",
        why = "双池只对 A 股量化观察池与明日池求交集，判据同样来自 A 股快照。",
    ),
    POOLS(
        id = "pools",
        title = "量化池子",
        why = "观察池/明日池由 A 股量化筛选写入，并按 A 股收盘结转；其它市场没有这份池子。",
    ),
    LIMITUP(
        id = "limitup",
        title = "涨停与连板天梯",
        why = "涨跌停价、连板档位、龙虎榜都是 A 股交易制度与交易所披露，港股/美股/期货没有对应口径。",
    ),
    BOND(
        id = "bond",
        title = "转债池",
        why = "可转债与转股溢价率只覆盖沪深交易所；港/美市场没有可转债行情源。",
    ),
    FUND(
        id = "fund",
        title = "基金",
        why = "内置基金库是境内公募（净值、持仓、估值来自第三方公开接口），只覆盖 A 股口径。",
    ),
    BOARDS(
        id = "boards",
        title = "行业/概念板块",
        why = "行业与概念板块划分是 A 股交易所口径；港/美/期货没有同源板块清单（行情页的板块格用的是 SPDR ETF 代理，另算）。",
    ),
    HEATMAP(
        id = "heatmap",
        title = "板块热力图",
        why = "热力图按 A 股行业/概念板块与成分股成交额铺面积，其它市场没有这套板块树。",
    ),
}

/** 该市场是否拥有 A 股专属能力。目前只有 CN；新增市场（如 BJ）时改这一处。 */
fun marketHasCnOnly(market: String): Boolean = market == Markets.CN

/** 路由 → 它依赖的 A 股专属能力（null = 跨市场通用，任何市场都可用）。 */
fun routeCnOnly(route: Route): CnOnly? = when (route) {
    is Route.Quant ->
        // 双池交集是 `Route.Quant(strategy = DUAL_POOL_KEY)` 的同一个路由，按 strategy 分流：
        // 兜底页要能说清"是量化没有，还是双池没有"。
        if (route.strategy == DUAL_POOL_KEY) CnOnly.DUAL_POOL else CnOnly.QUANT
    is Route.Pools -> CnOnly.POOLS
    is Route.LimitUp -> CnOnly.LIMITUP
    is Route.Bond, is Route.BondDetail -> CnOnly.BOND
    is Route.Fund -> CnOnly.FUND
    is Route.Boards -> CnOnly.BOARDS
    Route.Heatmap -> CnOnly.HEATMAP
    else -> null
}

/** 某个路由在某个市场下是否可用（全部页面渲染前都该问这一句）。 */
fun routeAvailable(route: Route, market: String): Boolean =
    routeCnOnly(route)?.let { marketHasCnOnly(market) } ?: true


fun stripUnavailable(stack: List<Route>, market: String): List<Route> {
    val kept = stack.filter { routeAvailable(it, market) }
    return kept.ifEmpty { listOf(Route.Watchlist) }
}

/**
 * 「我的」页常用入口的能力位（入口列表本身由 ProfileScreen 组装，这里只给"这一项属于哪个能力"）。
 * 返回 null = 跨市场通用（预警等）。
 */
fun profileEntryCnOnly(key: String): CnOnly? = when (key) {
    "bond" -> CnOnly.BOND
    "fund" -> CnOnly.FUND
    "quant" -> CnOnly.QUANT
    "pools" -> CnOnly.POOLS
    "limitup" -> CnOnly.LIMITUP
    else -> null
}
