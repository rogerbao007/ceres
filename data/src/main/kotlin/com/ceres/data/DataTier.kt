package com.ceres.data

import com.ceres.data.clock.MarketClock
import com.ceres.data.perf.DayPolicy

/**
 * 数据的"新鲜度档位"——**一等概念**，对标上游 OpenStock 的 `lib/market-data.ts`。
 *
 * 为什么要有它：上游只有 14 行的 `DataMode(cached|realtime)` 就同时决定了三件事
 * （TTL、界面文案、功能开关 `alertsEnabled = isRealtime`）；我们此前把这三件事
 * 分散在 `stale` 标记、`quoteAt`、`PollPolicy`、各处的 `60/300/900s` 判断里，
 * 于是出现过「池子给 3 分、自选行已标灰」这种同一份报价两种口径（2026-11-25 charts 报的 P0）。
 *
 * **规则（R0.4）**：界面任何"上次 …"/"暂无"/"延迟"的文案都必须由 `FreshnessLabel` 生成，
 * 且必须同时说出**实际时间**与**预期刷新频率**——上游的句子是
 * `As of Nov 24, 7:08 PM · refreshed hourly`，只写「上次 19:08」等于没说这数据该多新。
 *
 * 判断归数据层（本文件），UI 只渲染文案：档位随会话/市场变，不能交给 UI 自己算。
 */
enum class DataTier(
    /** 稳定 id，探针与文档引用它，不改。 */
    val id: String,
    /** 档位短名（给"预期刷新"那半句用）。 */
    val expected: String,
    /**
     * 允许的最大年龄（毫秒）。超过它就该标旧。
     * `Long.MAX_VALUE` = 不按时间判（如"按需"）。
     */
    val maxAgeMs: Long,
) {
    /** 盘中实时：报价、五档。 */
    LIVE("live", "每 3 秒", 15_000L),

    /** 盘中准实时：分时、资金流。 */
    INTRADAY("intraday", "每 30 秒", 60_000L),

    /** 小时级：榜单、板块、资讯。 */
    HOURLY("hourly", "每小时", 3_600_000L),

    /** 日级：K 线、财报、日历。 */
    DAILY("daily", "每个交易日", 24 * 3_600_000L),

    /** 按需：基金/转债/公司资料这类"点进去才取"的数据。 */
    ON_DEMAND("on-demand", "手动刷新", Long.MAX_VALUE),
    ;

    /** 两个档位的"配额等价"比较：谁更新。 */
    fun fresherThan(other: DataTier): Boolean = ordinal < other.ordinal

    companion object {
        /**
         * `DayPolicy.Dataset`（7 项）→ 档位。
         *
         * 收盘后报价不再是"每 3 秒"，而是"收盘价"：面板上写「收盘 · 15:00」比写「每 3 秒」诚实。
         * 这张映射是 `PollPolicy`（多久取一次）在数据面的另一半（多久算旧）。
         */
        fun of(dataset: DayPolicy.Dataset, session: MarketClock.Session): DataTier =
            when (dataset) {
                DayPolicy.Dataset.QUOTES, DayPolicy.Dataset.GLOBAL -> if (isLive(session)) LIVE else HOURLY
                DayPolicy.Dataset.TRENDS -> if (isLive(session)) INTRADAY else HOURLY
                DayPolicy.Dataset.RANK, DayPolicy.Dataset.BOARDS, DayPolicy.Dataset.NEWS -> HOURLY
                DayPolicy.Dataset.BARS -> DAILY
                // 转债：列表在交易时段跟分钟级动（价格/涨幅），收盘后是"当日终值"。
                DayPolicy.Dataset.BOND -> if (isLive(session)) INTRADAY else HOURLY
                // 基金：净值一天一次（15:00 后），估值分时在交易时段有，但界面是"点进去才取"，

                DayPolicy.Dataset.FUND -> DAILY
                // 条件选股：结果只在"换条件/点了/缓存过期"时才变，`screenMemo` 盘中 60s、
                // 非盘中 600s。所以它既不进 LIVE（没有秒级刷新的东西），也不进 HOURLY
                // （一小时内会变）；归 INTRADAY 与 `screenMemo` 的盘中 60s 同量级对齐，
                // 界面据此写「扫描于 14:32」而不是「每 3 秒」（2026-12-05 补 SCREEN 时定）。
                DayPolicy.Dataset.SCREEN -> if (isLive(session)) INTRADAY else HOURLY
            }


        fun ofDatasetId(id: String, session: MarketClock.Session): DataTier = when (id) {
            "book" -> if (isLive(session)) LIVE else HOURLY
            "capital" -> if (isLive(session)) INTRADAY else HOURLY
            "financials", "calendar", "limit pool", "limitpool" -> DAILY
            "fund", "bond", "profile", "dividend", "holders" -> ON_DEMAND
            else -> ON_DEMAND
        }

        /** 会话是否"数据在动"（集合竞价到收盘）。 */
        fun isLive(session: MarketClock.Session): Boolean =
            session == MarketClock.Session.CALL_AUCTION ||
                session == MarketClock.Session.AUCTION_GAP ||
                session == MarketClock.Session.TRADING
    }
}

/**
 * 数据"有多新"的三档结论（**结论在数据层，UI 只渲染**）。
 *
 * 为什么不让 UI 自己比 `nowMs - atMs > 某阈值`：UI 一旦拿到 [DataTier.maxAgeMs]，
 * 就会自然地写出 `if (age <= 60_000)` 这种"自己的新鲜度判据"，然后同一份报价
 * 在自选行叫「较旧」、在池子里还能拿满分（1.9.35 前的真实事故，arch-check 有专门一条规则挡它）。
 */
enum class FreshBucket {
    /** 在当前刷新周期内（例如盘中报价的 15 秒内）。 */
    FRESH,

    /** 已超过一个周期，但还没到"明显过期"（≤3 个周期）。 */
    AGING,

    /** 明显过期，或根本没有时间戳（`atMs <= 0`）。 */
    OLD,
}

/**
 * 三档判定：[atMs] <= 0 → [FreshBucket.OLD]；[DataTier.maxAgeMs] 为 `Long.MAX_VALUE`（按需数据）→ FRESH；
 * 其余按 1×/3× 周期分档。**只有数据层可以调用这个函数**——它是唯一知道"该多新"的地方。
 */
fun bucketOf(tier: DataTier, atMs: Long, nowMs: Long): FreshBucket {
    if (atMs <= 0L) return FreshBucket.OLD
    val maxAge = tier.maxAgeMs
    if (maxAge == Long.MAX_VALUE) return FreshBucket.FRESH
    val age = (nowMs - atMs).coerceAtLeast(0L)
    return when {
        age <= maxAge -> FreshBucket.FRESH
        age <= maxAge * 3 -> FreshBucket.AGING
        else -> FreshBucket.OLD
    }
}


object FreshnessLabel {
    /** `nowMs` 显式传入，方便探针与"定格"预览；UI 侧默认取 `System.currentTimeMillis()`。 */
    fun of(tier: DataTier, asOfMs: Long, nowMs: Long, liveSuffix: String? = null): String {
        if (tier == DataTier.ON_DEMAND) return asOfMs.takeIf { it > 0 }?.let { "手动刷新 · ${clock(it, nowMs)}" } ?: "手动刷新"
        if (asOfMs <= 0) return tier.expected + "刷新"
        val aged = tier.maxAgeMs != Long.MAX_VALUE && nowMs - asOfMs > tier.maxAgeMs
        val head = when (tier) {
            DataTier.LIVE, DataTier.INTRADAY -> if (liveSuffix != null) "实时 · $liveSuffix" else "实时 · ${tier.expected}"
            else -> "更新于 ${clock(asOfMs, nowMs)}"
        }
        val tail = when (tier) {
            DataTier.LIVE, DataTier.INTRADAY -> ""
            else -> " · ${tier.expected}"
        }
        return (if (aged) "较旧 · " else "") + head + tail
    }

    /** `HH:mm`；跨日时带月-日，避免"昨天 15:00"看起来像今天。 */
    fun clock(asOfMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        // R9-TZ：这里原来两个 `Calendar.getInstance()`（设备时区），在 GMT 真机上
        // 「09:34」会印成「01:34」，跨日判断也跟着错。市场时钟有唯一实现 `clockText`。
        // 实现收敛到 `MarketClock.clockText`（同一天/跨天的比较也必须在市场时区里做）。
        return com.ceres.data.clock.MarketClock.clockText(asOfMs, nowMs)
    }
}
