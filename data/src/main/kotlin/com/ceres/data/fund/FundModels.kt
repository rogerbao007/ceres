package com.ceres.data.fund


data class FundBrief(
    val code: String,
    val name: String,
    val investType: String,
    /** 热度排序值（越小越热），接口 `sort`。仅用于保持服务端顺序，不展示。 */
    val sort: Int = 0,
)

/** 一只基金的完整资料。缺的字段一律给 `null`，界面显示「—」，**不编数字**。 */

data class FundDividend(
    /** 自然年，如 `2025`（页面写 `2025年`）。 */
    val year: String = "",
    /** 权益登记日 `yyyy-MM-dd`。 */
    val recordDate: String = "",
    /** 除息日 `yyyy-MM-dd`。 */
    val exDate: String = "",
    /** 方案原文，如 `每10份派现金0.1000元`。UI 直接展示这句。 */
    val planText: String = "",
    /** 每份派现金；解析不出为 null（**不是 0**）。 */
    val dividendPerUnit: Double? = null,
    /** 币种，默认 `CNY`（页面不写币种，境内基金都是人民币）。 */
    val currency: String = "CNY",
    /** 分红发放日 `yyyy-MM-dd`。 */
    val payDate: String = "",
)

data class FundDetail(
    val code: String,
    val name: String,
    val investType: String,
    val investStyle: String? = null,
    val investWorth: String? = null,
    val fundFirstClass: String? = null,
    val setupDate: String? = null,
    val isIndexFund: Boolean = false,
    val isQdii: Boolean = false,
    /** 单位净值（元/份）。 */
    val nav: Double = 0.0,
    /** 净值日期，接口 `latestPriceDate`（yyyy-MM-dd）。 */
    val navDate: String? = null,
    /** 当日/最新一日涨跌，百分数。 */
    val dailyPct: Double = 0.0,
    val weekPct: Double? = null,
    /**
     * 近 N 个交易日涨跌（%），由净值序列算，**窗口写在名字里**。
     *
     * 为什么不复用 [monthPct]：那个是基金公司给的"近一月"（自然月口径，且可能滞后一天），
     * 这两个是"最后 N 个净值点"的比值——用于"近一周/近一月/近三月"这种滑动窗口展示，
     * 两个数在同一屏上可以不一样，所以必须分开存。null = 净值点不够（新基金）。
     */
    val change5d: Double? = null,
    val change20d: Double? = null,
    val change60d: Double? = null,
    val monthPct: Double? = null,
    val quarterPct: Double? = null,
    val halfYearPct: Double? = null,
    val yearPct: Double? = null,
    val threeYearPct: Double? = null,
    val thisYearPct: Double? = null,
    val sinceFoundPct: Double? = null,
    val maxDownYearPct: Double? = null,
    val maxDownThreeYearPct: Double? = null,
    /** 申购费/赎回费原文（接口给的是整段中文规则，不解析、不四舍五入）。 */
    /**
     * 同类排名的**最近一个点**（`Data_rateInSimilarType` 末尾）。`null` = 没取到。
     *
     * 注意 `rank` 是名次、`total` 是同类只数：显示成「122/603」，**不要**换算成百分位 ——
     * 分母逐日变化，换算出来的"前 20%"会跳。
     */
    val rankLatest: PingzhongData.RankPoint? = null,
    /** 同类排名历史（旧 → 新，最多 250 点）。UI 画"排名走势"用它。 */
    val rankSeries: List<PingzhongData.RankPoint> = emptyList(),
    /** 规模变动（季报，旧 → 新，最多 8 期）。`null` = 没取到，界面显示「—」而不是 0 亿。 */
    val scaleSeries: List<PingzhongData.ScalePoint> = emptyList(),
    /** 季报资产配置（旧 → 新，最多 12 期）。空 = 源没给。 */
    val assetAllocation: List<PingzhongData.AssetPoint> = emptyList(),
    /** 基金经理：**第一个是现任主理**，后面是历任（源顺序，已与 f10 页核对）。空 = 源没给。 */
    val managers: List<PingzhongData.Manager> = emptyList(),
    /** 累计收益（本基金 vs 同类平均），旧 → 新，最多 250 点。 */
    val cumulative: List<PingzhongData.CumPoint> = emptyList(),
    /** 五维评价（雷达图）；`null` = 源没给。 */
    val evaluation: PingzhongData.Evaluation? = null,
    /**
     * 分红记录（旧 → 新按页面顺序，页面本身是倒序，这里**原样保留**）。
     *
     * 空列表要分两种：[dividendsKnown]=true + 空 = **确实从没分过红**（005827 就是这样）；
     * false = 这一格没取到。UI 混起来就会把"不分红"写成"取数失败"。
     */
    val dividends: List<FundDividend> = emptyList(),
    /** 分红这一格是否取到了（false 时 [dividends] 恒空，且不能据此判断"不分红"）。 */
    val dividendsKnown: Boolean = false,
    val purchaseFeeText: String? = null,
    val redeemFeeText: String? = null,
    val purchaseType: String? = null,

    val shReturns: com.ceres.data.hithink.FundReturns? = null,
    /** `/api/fund/performance/drawdowns`（区间最大回撤）。`null` = 没取到。 */
    val shDrawdowns: com.ceres.data.hithink.FundDrawdowns? = null,
    /**
     * `/api/fund/portfolio/industry-allocation`（行业配置，按报告期）。
     * `null` = 没取到；**空列表** = 源明确给了"该报告期没有行业配置"（指数基金常见）。
     */
    val shIndustryAllocation: List<com.ceres.data.hithink.FundIndustrySlice>? = null,
    /** `/api/fund/managers/detail`（基金经理详情，按 `manager_id` 查）。`null` = 没取到。 */
    val shManagers: List<com.ceres.data.hithink.FundManagerProfile>? = null,
)

/** 历史净值点：`n` 单位净值、`a` 累计净值、`y` 当日涨跌（比例）。 */
data class FundNavPoint(
    val date: String,
    /** 单位净值 */
    val unit: Double,
    /** 累计净值 */
    val accum: Double,
    /** 当日涨跌，**比例**（-0.0161 = -1.61%）。 */
    val change: Double,
)

/** 今日实时估值点（`/get-net-worth-es`，逐分钟）。 */
data class FundEstimatePoint(
    /** "HH:mm:ss" */
    val time: String,
    /** 估算净值 */
    val unit: Double,
    /** 相对上一日净值的涨跌，**比例**。 */
    val change: Double,
)

/** 前十大重仓。 */
data class FundHolding(
    val code: String,
    val name: String,
    /** 占净值比，百分数（18.54 = 18.54%）。 */
    val weightPct: Double,
    /** 持仓市值（元）。 */
    val valueYuan: Double,
    /** 该股当日涨跌，**比例**。 */
    val stockChange: Double,
    val industry: String? = null,
)

/** 基金评价标签（来源 `/get-fund-tag`，是对方给的结论 + 依据，原样展示并标注来源）。 */
data class FundTagGroup(
    /** "fund" 基金本身 / "manager" 基金经理 */
    val kind: String,
    val text: String,
    val tips: List<String>,
)

/** 一次基金请求的结果：要么有数据，要么有一个**人能看懂**的原因（沿用本项目"失败≠空"的规矩）。 */
sealed class FundResult<out T> {
    data class Ok<T>(val value: T) : FundResult<T>()
    data class Err(val reason: String) : FundResult<Nothing>()
}
