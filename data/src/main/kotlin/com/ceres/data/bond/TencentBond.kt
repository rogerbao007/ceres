package com.ceres.data.bond
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.BookLevel
import com.ceres.data.Json
import com.ceres.data.OrderBook

/**
 * 腾讯转债兜底：五档盘口 + 日/周/月 K。
 *
 * 为什么需要它：东财 stock/get 快照里根本没有买卖盘字段，转债的五档只能从腾讯/新浪拿；
 * 腾讯分时走 BondIntraday.tencent()（2026-12-11 实测沪深转债各 242 点，此前"回 501"的结论已推翻）。
 * 实测 2026-11-21 16:05 CST：qt.gtimg.cn/q=sz123291 返回 GBK 文本，五档齐全；
 * web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=sz123291,day,,,3,qfq 返回 6 列日K。
 */
internal object TencentBond {

    private const val QUOTE_HOST = "https://qt.gtimg.cn/q="
    private const val KLINE_HOST = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get"

    /** 转债代码 → 腾讯代码：沪市 11x → sh，深市 12x → sz */
    fun txCode(code: String): String = when {
        code.startsWith("11") -> "sh$code"
        code.startsWith("12") -> "sz$code"
        else -> ""
    }

    /**
     * 五档。腾讯字段（~ 分隔）：9/10 买一价/量，11..18 买二..五，19/20 卖一价/量，21..28 卖二..五。
     * 量的单位是「手」（1 手 = 10 张），与项目里 stock 的手口径一致，UI 不再换算。
     */
    fun book(code: String): OrderBook? {
        val tx = txCode(code)
        if (tx.isEmpty()) return null
        val text = BondHttp.get("$QUOTE_HOST$tx", charset = "GBK") ?: return null
        val body = text.substringAfter('"', "").substringBefore('"')
        if (body.isBlank()) return null
        val f = body.split('~')
        if (f.size < 30) return null
        val bids = ArrayList<BookLevel>(5)
        val asks = ArrayList<BookLevel>(5)
        // 买盘从 9 开始每 2 个一组；缺档时价格为 0，跳过
        for (i in 0 until 5) {
            val p = FastDouble.parse(f[9 + i * 2]) ?: 0.0
            val v = FastDouble.parse(f[10 + i * 2]) ?: 0.0
            if (p > 0) bids.add(BookLevel(p, v))
            val ap = FastDouble.parse(f[19 + i * 2]) ?: 0.0
            val av = FastDouble.parse(f[20 + i * 2]) ?: 0.0
            if (ap > 0) asks.add(BookLevel(ap, av))
        }
        if (bids.isEmpty() && asks.isEmpty()) return null
        return OrderBook(bids = bids, asks = asks)
    }

    /**
     * 日K（前复权）。返回 6 列：日期/开/收/高/低/量(手)，没有成交额列 —— 转债日成交额
     * 用 成交量 * 均价 估会失真，所以 amount 置 0，图表只用 OHLC。
     */
    fun bars(code: String, limit: Int): List<Bar> {
        val tx = txCode(code)
        if (tx.isEmpty()) return emptyList()
        val url = "$KLINE_HOST?param=$tx,day,,,$limit,qfq"
        val body = BondHttp.get(url) ?: return emptyList()
        val json = Json.tryParse(body) ?: return emptyList()
        val node = json.path("data", tx) ?: return emptyList()
        // 前复权时键名是 qfqday，不复权是 day；先按 qfqday 取，取不到再退回 day
        val rows = (node.get("qfqday") ?: node.get("day"))?.asArray() ?: return emptyList()
        val out = ArrayList<Bar>(rows.size)
        for (r in rows) {
            val p = r.asArray().map { it.asStringOrNull() ?: "" }
            if (p.size < 6) continue
            out.add(
                Bar(
                    date = p[0],
                    open = FastDouble.parse(p[1]) ?: continue,
                    close = FastDouble.parse(p[2]) ?: continue,
                    high = FastDouble.parse(p[3]) ?: continue,
                    low = FastDouble.parse(p[4]) ?: continue,
                    volume = FastDouble.parse(p[5]) ?: 0.0,
                    amount = 0.0,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                )
            )
        }
        return out
    }
}
