package com.ceres.data.axdata

/**
 * AxData 移植源（财联社 / 开盘红 / 深交所 / 巨潮）之间共用的领域模型。
 *
 * 为什么不复用 `Model.kt` 里的 Quote：这些源的字段集跟行情快照差别太大（涨停原因、连板数、
 * 公告附件、交易日历），硬塞进 Quote 会让所有行情代码都背上用不到的字段。需要和 UI 层对接时
 * 由调用方做一次显式映射 —— 那一步顺便能把单位差异（手/元/%）交代清楚。
 */

/**
 * 涨停/跌停池里的一只票。财联社与开盘红两个源都归一到这个结构。
 *
 * @param code 6 位代码（不带市场前缀）
 * @param reason 涨停原因/题材，如 "物理AI|公司形成了以数字孪生引擎…"；源没有则为空
 * @param streak 连板数（首板=1），源没有则为 0
 * @param time 首次涨停时间 "HH:mm:ss"，源没有则为空
 * @param amount 当日**成交额**（元）；源没有则为 0
 * @param sealAmount 涨停**封单资金**（元），只有开盘红给；财联社不给，故默认 0
 * @param turnover 换手率（%）：两个源都不给，恒 0（结构里保留是为了将来接东财涨停池时能填）
 */
data class LimitUpStock(
    val code: String,
    val name: String,
    val price: Double = 0.0,
    val pct: Double = 0.0,
    val reason: String = "",
    val time: String = "",
    val streak: Int = 0,
    val turnover: Double = 0.0,   // %
    val amount: Double = 0.0,     // 元
    val sealAmount: Double = 0.0, // 元（封单资金）
    val floatCap: Double = 0.0,   // 元
    val industry: String = "",
    val source: String = "",
)

/**
 * 市场情绪（涨跌家数 + 涨停/跌停 + 情绪打分）。
 *
 * 两个源的口径不同：财联社的 [up]/[down] 只统计它自己的样本池（几百只），
 * 开盘红的 [up]/[down] 是全市场（5000+ 只）。[source] 字段就是为了让 UI 能标注口径，
 * 不要把两者混着算同比。
 *
 * @param brokenBoard 炸板数（涨停后打开）
 * @param sentiment 人气/情绪描述，如 "市场人气低迷"；财联社给的是 0~10 的市场温度
 */
data class MarketEmotion(
    val source: String,
    val date: String,
    val limitUp: Int = 0,
    val limitDown: Int = 0,
    val up: Int = 0,
    val down: Int = 0,
    val flat: Int = 0,
    val suspend: Int = 0,
    val brokenBoard: Int = 0,
    val maxStreak: Int = 0,
    val sentiment: String = "",
    val totalAmount: Double = 0.0, // 元
) {
    /** 涨家数占比，0~1；两源都为 0 时返回 0 而不是 NaN。 */
    val upRatio: Double
        get() = if (up + down + flat <= 0) 0.0 else up.toDouble() / (up + down + flat)
}

/**
 * 板块热度（财联社 plate_heat_list / 开盘红 sector_rank 归一）。
 *
 * @param amount 板块**成交额**（元）。开盘红取的是它排行行的第 5 列（实测 2026-11-20：
 *   保险 9.72e9、银行 4.51e10、元件 6.55e10，与 tdx 独立测的"元件 654.52 亿"一致）。
 * @param heat 源自定义的"热度值"，**源间不可比**。开盘红这一列与 [amount] 是**同一个数**
 *   （也等于板块成交额），保留它只是为了不同源的字段位置一致；财联社这里是它自己的
 *   `cur_heat`（0~几百的热度分）。任何跨源排序都不能拿它当统一量纲。
 */
data class PlateHeat(
    val code: String,
    val name: String,
    val pct: Double = 0.0,          // %
    val heat: Double = 0.0,         // 热度值，源间不可比（开盘红=板块成交额）
    val amount: Double = 0.0,       // 元
    val leaderName: String = "",
    val leaderPct: Double = 0.0,
    val upCount: Int = 0,
    val source: String = "",
)

/**
 * 一条公告（巨潮资讯）。
 *
 * @param url 可直接打开的 PDF/HTML 全文地址（已拼上 static.cninfo.com.cn 前缀）
 * @param time "2026-11-18" 格式的日期
 */
data class Announcement(
    val id: String,
    val code: String,
    val name: String,
    val title: String,
    val time: String,
    val url: String,
    val type: String = "",
)

/** 一笔已确认的交易日历信息。 */
data class TradeDay(
    val date: String,      // yyyy-MM-dd
    val open: Boolean,
    val prevTradeDate: String = "",
    val nextTradeDate: String = "",
    /**
     * 这一行的来源：`EXCHANGE` = 交易所月历（权威）；`WEEKDAY_FALLBACK` = 只按"跳过周末"猜的降级结果。
     *
     * 为什么必须带出来：降级行在长假期间会**把节假日当交易日**。如果 UI/日志看不出"这是猜的"，
     * 就会出现"K 线以为今天已收盘 → 把半天数据当定稿写进本地库"这类连锁错误（真实发生过）。
     */
    val source: String = "EXCHANGE",
)
