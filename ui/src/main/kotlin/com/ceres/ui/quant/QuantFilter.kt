package com.ceres.ui.quant

import com.ceres.data.Quote
import com.ceres.data.ScreenFilter

/**
 * 可编辑条件（滑杆 / 输入框的绑定对象）。
 *
 * 全部用 Float 是因为 [androidx.compose.material3.RangeSlider] 只要 Float 区间；
 * 边界值 = 「不限」的哨兵：例如 PE 上限拖到 [PE_MAX] 就等价于 maxPe = null，
 * 这样界面永远有值可显示，而查询条件仍然干净（不会给服务端发 maxPe=100 这种假条件）。
 */
data class FilterDraft(
    val minPct: Float = PCT_MIN,
    val maxPct: Float = PCT_MAX,
    val minTurnover: Float = TURNOVER_MIN,
    val maxTurnover: Float = TURNOVER_MAX,
    val minPe: Float = PE_MIN,
    val maxPe: Float = PE_MAX,
    val minCapYi: Float = CAP_MIN_YI,
    val maxCapYi: Float = CAP_MAX_YI,
    val minAmountYi: Float = AMOUNT_MIN_YI,
) {
    /** 转成仓库层条件。等于滑杆端点的区间视为「不限」，limit 由页面统一给。 */
    fun toFilter(limit: Int = 60): ScreenFilter {
        return ScreenFilter(
            minPct = if (minPct <= PCT_MIN + 0.001f) null else minPct.toDouble(),
            maxPct = if (maxPct >= PCT_MAX - 0.001f) null else maxPct.toDouble(),
            minTurnover = if (minTurnover <= TURNOVER_MIN + 0.001f) null else minTurnover.toDouble(),
            maxTurnover = if (maxTurnover >= TURNOVER_MAX - 0.001f) null else maxTurnover.toDouble(),
            // PE 下限保留 0：让「PE0~15」这类条件往返后文案不变（pe>0 本身已隐含）。
            minPe = if (maxPe >= PE_MAX - 0.001f && minPe <= PE_MIN + 0.001f) null else minPe.toDouble(),
            maxPe = if (maxPe >= PE_MAX - 0.001f) null else maxPe.toDouble(),
            minMarketCap = if (minCapYi <= CAP_MIN_YI + 0.001f) null else minCapYi.toDouble() * 1e8,
            maxMarketCap = if (maxCapYi >= CAP_MAX_YI - 0.001f) null else maxCapYi.toDouble() * 1e8,
            minAmount = if (minAmountYi <= AMOUNT_MIN_YI + 0.001f) null else minAmountYi.toDouble() * 1e8,
            limit = limit,
        )
    }

    val pctRange: ClosedFloatingPointRange<Float> get() = minPct..maxPct
    val turnoverRange: ClosedFloatingPointRange<Float> get() = minTurnover..maxTurnover
    val peRange: ClosedFloatingPointRange<Float> get() = minPe..maxPe

    companion object {
        const val PCT_MIN = -11f
        const val PCT_MAX = 11f
        const val TURNOVER_MIN = 0f
        const val TURNOVER_MAX = 50f
        const val PE_MIN = 0f
        const val PE_MAX = 100f
        const val CAP_MIN_YI = 0f
        const val CAP_MAX_YI = 20000f
        const val AMOUNT_MIN_YI = 0f
        const val AMOUNT_MAX_YI = 50f

        /** 反解：预设条件 → 面板控件位置（超出滑杆量程的值被夹到端点）。 */
        fun from(f: ScreenFilter): FilterDraft = FilterDraft(
            minPct = (f.minPct?.toFloat() ?: PCT_MIN).coerceIn(PCT_MIN, PCT_MAX),
            maxPct = (f.maxPct?.toFloat() ?: PCT_MAX).coerceIn(PCT_MIN, PCT_MAX),
            minTurnover = (f.minTurnover?.toFloat() ?: TURNOVER_MIN).coerceIn(TURNOVER_MIN, TURNOVER_MAX),
            maxTurnover = (f.maxTurnover?.toFloat() ?: TURNOVER_MAX).coerceIn(TURNOVER_MIN, TURNOVER_MAX),
            minPe = (f.minPe?.toFloat() ?: PE_MIN).coerceIn(PE_MIN, PE_MAX),
            maxPe = (f.maxPe?.toFloat() ?: PE_MAX).coerceIn(PE_MIN, PE_MAX),
            minCapYi = ((f.minMarketCap ?: 0.0) / 1e8).toFloat().coerceIn(CAP_MIN_YI, CAP_MAX_YI),
            maxCapYi = ((f.maxMarketCap ?: (CAP_MAX_YI * 1e8)) / 1e8).toFloat().coerceIn(CAP_MIN_YI, CAP_MAX_YI),
            minAmountYi = ((f.minAmount ?: 0.0) / 1e8).toFloat().coerceIn(AMOUNT_MIN_YI, AMOUNT_MAX_YI),
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 客户端筛选 / 排序（筛选接口与榜单降级共用同一套口径）
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * 实时选股范围（不代表已确认可交易）。榜单里混着指数("1.000001")、ETF("1.510300") 时，
 * 不剔掉就会出现「上证指数 +0.42%」这种假命中。
 */
fun Quote.isTradableStock(suspension: com.ceres.data.Tri = com.ceres.data.Tri.ANY): Boolean {
    // 品种判据**只有一份**，在数据层 `Units.kindOf`（SecurityKind）里。
    // 这里以前自己写 `code.startsWith("39")` + ETF 前缀 + `1.000001` 特例：既漏了 `0.399006`（创业板指）
    // 这类同类，也和 `screen/MetricsScreen.kt` 的 `isIndexQuote`、`screen/StockScreen.kt:212` 的
    // `isIndexSecid` 各说一套（三项判据三份实现，2026-11-26 lead 裁决收敛到数据层）。
    return com.ceres.data.units.Units.kindOf(secid) == com.ceres.data.units.SecurityKind.STOCK &&
        com.ceres.data.screen.LocalScreen.accepts(this, suspension)
}

/**
 * 单只股票是否满足条件。PE 条件存在时过滤掉亏损股（pe <= 0）：A 股软件里
 * 「PE 0~15」从不包含亏损股，否则会选出一堆 *ST。
 */
fun Quote.matches(f: ScreenFilter): Boolean {
    if (!isTradableStock(f.suspended)) return false
    val change = pct
    if (f.minPct != null && change < f.minPct) return false
    if (f.maxPct != null && change > f.maxPct) return false
    if (f.minTurnover != null && turnover < f.minTurnover) return false
    if (f.maxTurnover != null && turnover > f.maxTurnover) return false
    if (f.minPe != null || f.maxPe != null) {
        if (pe <= 0.0) return false
        if (f.minPe != null && pe < f.minPe) return false
        if (f.maxPe != null && pe > f.maxPe) return false
    }
    if (f.minMarketCap != null && marketCap < f.minMarketCap) return false
    if (f.maxMarketCap != null && marketCap > f.maxMarketCap) return false
    if (f.minAmount != null && amount < f.minAmount) return false
    return true
}

/** 按 [SortKey] 排序。亏损股（pe<=0）在 PE 升序里排最后——它们不是「最便宜的」。 */
fun sortByKey(rows: List<Quote>, key: SortKey): List<Quote> = when (key) {
    SortKey.PCT_DESC -> rows.sortedByDescending { it.pct }
    SortKey.PCT_ASC -> rows.sortedBy { it.pct }
    SortKey.TURNOVER_DESC -> rows.sortedByDescending { it.turnover }
    SortKey.PE_ASC -> rows.sortedWith(compareBy({ it.pe <= 0.0 }, { it.pe }))
    SortKey.CAP_DESC -> rows.sortedByDescending { it.marketCap }
    SortKey.CAP_ASC -> rows.sortedWith(compareBy({ it.marketCap <= 0.0 }, { it.marketCap }))
    SortKey.AMOUNT_DESC -> rows.sortedByDescending { it.amount }
}
