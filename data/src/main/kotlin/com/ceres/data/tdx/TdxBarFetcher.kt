package com.ceres.data.tdx

import com.ceres.data.Bar
import com.ceres.data.localdb.LocalDbBuilder
import kotlinx.coroutines.ensureActive

/**
 * 用 TDX 7709 拉历史 K 线，喂给 `localdb` 的建库器。
 *
 * 为什么放在 `tdx` 包而不是 `localdb`：`localdb` 是"存什么、怎么校验"的纯存储层，
 * 不依赖网络；建库器只声明一个 [LocalDbBuilder.BarFetcher] 接口，谁来实现由调用方决定
 * （探针里还能塞假实现做离线测试）。
 *
 * 分页：TDX `klines` 单次最多 800 根（实测请求 1800 会被服务端截断），所以 5 年 ≈ 1250 根要拉 2 页。
 * 页码用 `start`（**从最新往前的偏移**）：start=0 是最新的 800 根，start=800 是更早的 800 根。
 */
class TdxBarFetcher(
    private val client: TdxClient,
    /** 代码 → decimal（A 股 2 / ETF 3 / 转债 4）。写库时价格按 10^decimal 定长存，错了就是 10 倍误差。 */
    private val decimals: (String) -> Int = { 2 },
    /** 指数代码用 `indexMode`（每根多 4 字节涨跌家数），否则会解出垃圾。 */
    private val isIndex: (String) -> Boolean = { false },
) : LocalDbBuilder.PagedBarFetcher {

    override suspend fun fetchPages(secid: String, code: String, need: Int, adjust: Int, period: Int,
        beforeSend: (() -> Unit)?): List<Bar> {
        val order = TdxOrder.parse(secid)
            ?: throw IllegalArgumentException("secid 解析失败：$secid")
        val decimal = decimals(code) // 只为下面的 sharesPerHand 判断（转债 decimal=4）
        // period 是我们自己的周期码（4=日/5=周/6=月），TDX 的 (period, param) 由 TdxPeriod 给。
        val (tdxPeriod, param) = periodOf(period)
        val indexMode = isIndex(code)
        val sharesPerHand = if (decimal >= 4) 10 else 100 // 转债 1 手 = 10 张

        val out = ArrayList<Bar>(need)
        var start = 0
        while (out.size < need) {
            val count = (need - out.size).coerceAtMost(BarsFreshnessMaxPerRequest)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val body = TdxBodies.klines(order.market, order.code, tdxPeriod, param, start, count, adjust)
            val payload = if (beforeSend == null) client.request(TdxCommand.KLINES, body) { it }
                else client.historyPage(body, beforeSend)
            // parseKlines 的 decimal 是从 payload 子头里读的（服务器每根都带），不用我们传；
            // 传进去的只有 indexMode（指数每根多 4 字节）与 sharesPerHand（转债 1 手=10 张）。
            val page = TdxParsers.parseKlines(payload, tdxPeriod, indexMode, sharesPerHand)
                .filter { it.date.isNotBlank() }
            if (page.isEmpty()) break // 服务器没更多数据了（上市时间短/停牌）
            out += page.map {
                Bar(
                    it.date, it.open, it.close, it.high, it.low, it.volume.toDouble(), it.amount,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // 通达信给的是手
                )
            }
            if (page.size < count) break // 不满页 = 到底了
            start += page.size
        }
        return out.distinctBy { it.date }.sortedBy { it.date }
    }

    /** 我们的周期码 → TDX 的 `(period, periodParam)`。只覆盖进本地库的几种（分钟线不进库）。 */
    private fun periodOf(period: Int): Pair<Int, Int> = when (period) {
        4 -> TdxPeriod.DAY to 1
        5 -> TdxPeriod.WEEK to 1
        6 -> TdxPeriod.MONTH to 1
        10 -> TdxPeriod.QUARTER to 1
        11 -> TdxPeriod.YEAR to 1
        else -> TdxPeriod.fromKlt(period)
    }

    private companion object {
        /** 与 `BarsFreshness.MAX_BARS_PER_REQUEST` 同值；这里单独写一份避免 tdx→localdb 的常量耦合。 */
        const val BarsFreshnessMaxPerRequest = 800
    }
}
