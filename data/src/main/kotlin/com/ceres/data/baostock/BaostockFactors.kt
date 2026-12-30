package com.ceres.data.baostock
import com.ceres.data.units.FastDouble

/**
 * 复权因子（`query_adjust_factor`）—— 用它把"复权基准是否变化"从**猜**变成**判定**。
 *
 * ## 背景：我们原来的判据是启发式
 *
 * `BarsFreshness.merge` 用"重叠交易日收盘价比价 > 0.5%"来判 rebase（`BarsGate.judge` 的
 * `overlapMismatchPct`）。它是自证：不需要额外请求，但有两个死角 ——
 * ① 本地没有重叠交易日（比如只存了 1 根）时无从判断；② 除权幅度很小时可能低于阈值而漏判。
 *
 * ## 因子给的是确定答案
 *
 * 服务端返回每只票的除权除息日与因子（实测 sh.600519）：
 * ```
 * code,dividOperateDate,foreAdjustFactor,backAdjustFactor,adjustFactor
 * sh.600519,2025-06-26,0.960527,7.366525,0.960527
 * sh.600519,2025-12-19,0.976883,7.491968,0.976883
 * sh.600519,2026-06-26,1.000000,7.669257,1.000000
 * ```
 * 语义：**除权日之后**买入的因子（`foreAdjustFactor` 前复权因子在当天回落到该值）。
 * 我们只需要一个结论：**本地最后一根 K 线之后，是否还有除权日**。
 * 有 → 前面所有历史的前复权价都会整体平移 → **必须整份重拉**。这在数学上是确定的，不依赖阈值。
 *
 * ## 为什么不缓存/批量
 *
 * 复权事件一年几次，一只票一次请求在 1.2s 左右（限流 1 req/s）。所以只在
 * `judge()` 说"可以只补增量"的前提下、且**距上次检查超过 [CACHE_TTL_MS]** 时才查一次；
 * 查不到就退回原来的重叠比价启发式（[rebaseSignal] 返回 null）。
 */
object BaostockFactors {

    /** 一次除权事件。`factor` 就是 `adjustFactor` 列（前复权口径下与 `foreFactor` 相同）。 */
    data class Entry(
        val code: String,
        val dividOperateDate: String,
        val foreFactor: Double,
        val backFactor: Double,
        val factor: Double,
    )

    /** 因子检查结果的有效期：一天。除权日不会在盘中突然变化。 */
    const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L

    /** 把响应解析成事件列表（列顺序优先用响应自带的 `columns()`，缺了退回固定顺序）。 */
    fun parse(reply: BaostockReply): List<Entry> {
        val cols = reply.columns()
        val idx = if (cols.isNotEmpty()) {
            fun at(name: String, fallback: Int) = cols.indexOf(name).takeIf { it >= 0 } ?: fallback
            intArrayOf(at("code", 0), at("dividOperateDate", 1), at("foreAdjustFactor", 2),
                at("backAdjustFactor", 3), at("adjustFactor", 4))
        } else {
            intArrayOf(0, 1, 2, 3, 4)
        }
        return reply.records().mapNotNull { r ->
            if (r.size <= idx.max()) return@mapNotNull null
            val date = r[idx[1]].trim()
            if (date.length < 10) return@mapNotNull null
            Entry(
                code = r[idx[0]].trim(),
                dividOperateDate = date.substring(0, 10),
                foreFactor = FastDouble.parse(r[idx[2]]) ?: 0.0,
                backFactor = FastDouble.parse(r[idx[3]]) ?: 0.0,
                factor = FastDouble.parse(r[idx[4]]) ?: 0.0,
            )
        }.sortedBy { it.dividOperateDate }
    }

    /**
     * 判定：本地最后一根之后是否有除权 → 有就是 rebase。
     *
     * @param localLastDay `yyyy-MM-dd`（本地库里该票最后一根的日期）
     * @return true = 必须整份重拉；false = 之后没有除权，可以安全只补增量
     */
    fun rebaseSince(entries: List<Entry>, localLastDay: String?): Boolean {
        if (localLastDay.isNullOrBlank()) return false // 本地没数据就是整份拉，不用因子参与
        return entries.any { it.dividOperateDate > localLastDay }
    }

    /**
     * 给 `BarsGate.judge(overlapMismatchPct = …)` 用的**信号**：
     * 除权命中时返回一个必然超过阈值（`REBASE_TOLERANCE` = 0.5%）的值，否则返回 null。
     *
     * 为什么要"借用"这个参数而不是给 BarsGate 加布尔标志：`BarsGate` 归 perf，
     * 我这边只提供判据；用现成的入参就能接线，不用等接口变更。
     */
    fun rebaseSignal(entries: List<Entry>, localLastDay: String?): Double? =
        if (rebaseSince(entries, localLastDay)) 1.0 else null

    /** 拼 9 字符代码：`1.600519` → `sh.600519`；市场号不认识就返回 null（港美不进这边）。 */
    fun toBaostockCode(secid: String): String? {
        val i = secid.indexOf('.')
        if (i <= 0) return null
        val market = secid.substring(0, i)
        val code = secid.substring(i + 1)
        if (code.length != 6 || !code.all { it.isDigit() }) return null
        return when (market) {
            "1" -> "sh.$code"
            "0" -> "sz.$code"
            else -> null // 北交所（2）/港（116）/美（105）baostock 不支持，直接放弃
        }
    }
}
