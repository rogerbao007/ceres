package com.ceres.data.eastmoney
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Quote
import com.ceres.data.TrendPoint

/**
 * 同花顺 `d.10jqka.com.cn` —— 第三级兜底（K 线 / 分时 / 实时快照）。
 *
 * 2026-12-09 从 `EastmoneyEndpoints.kt` 拆出。返回是 JSONP：`quotebridge_v6_...(…)`，
 * 解析要剥外层包。不需要 hexin-v cookie（实测 2026-11-21 空 cookie 也 200）。
 */
// =====================================================================================
// 同花顺 d.10jqka.com.cn — 第三级兜底（K线 / 分时 / 实时快照）。
//

// 空 cookie 全省掉也返回 200）。返回是 JSONP：`quotebridge_v6_line_hs_600519_01_last({...})`。
//
// 单位坑（实测核对过，别猜）：
//   line:  date,open,high,low,close,volume(**股**),amount(**元**),换手率,…


//   time:  时间,价格,**累计**成交额(元),均价,**累计**成交量(股)

//          → 均价 = 累计额/累计量，所以每分量要用差分，别把累计量当成本分钟量。
//   realhead items: 10 现价、6 昨收、7 开、8 高、9 低、13 成交量(股)、19 成交额(元)、
//          402/407 总股本、24/25 买一价/量(手)、30/31 卖一价/量(手)、stockStatus=闭市。
//          只有一档盘口，所以 book 不用它兜底。
// =====================================================================================

internal object Ths {

    const val HOST = "https://d.10jqka.com.cn"
    const val REFERER = "https://stockpage.10jqka.com.cn/"

    /**
     * "1.600519" -> "hs_600519"；只支持沪深 **个股**。
     *
     * 为什么指数必须返回 null（v1.7.0 B3 回归抓到的真实错标）：同花顺的 `hs_` 前缀是"沪深个股"命名空间，
     * `1.000001`（上证指数）拼出来就是 `hs_000001`，而它正好是**平安银行**（深市 000001）。
     * 实测同一条回归里同花顺给 12.22 / 12.04，其他三源 3533.79 / 3577.62 —— 指数位显示的是银行股价格。
     * 指数的同花顺代码是另一套（上证 `1A0001` 等），未实测通过前一律不猜：直接不给代码，
     * 让 `trends/bars/quotes` 自然降级到腾讯/新浪/东财。
     */
    fun code(secid: String): String? {
        if (Em.looksLikeIndex(secid)) return null
        val market = secid.substringBefore('.')
        val code = secid.substringAfter('.')
        return if (market == "1" || market == "0") "hs_$code" else null
    }

    /** fq: 01 = 前复权（实测口径，除权缺口已补），00 = 不复权。 */
    fun lineUrl(code: String, fq: String = "01"): String = "$HOST/v6/line/$code/$fq/last.js"

    fun timeUrl(code: String): String = "$HOST/v6/time/$code/last.js"

    fun headUrl(code: String): String = "$HOST/v6/realhead/$code/last.js"

    /** 剥掉 JSONP 外壳 `quotebridge_xxx({...})`，返回里面的对象。 */
    private fun unwrap(body: String?): JsonValue? {
        if (body == null) return null
        val l = body.indexOf('(')
        val r = body.lastIndexOf(')')
        val json = if (l >= 0 && r > l) body.substring(l + 1, r) else body
        return Json.tryParse(json)
    }

    /** 日/周/月 K：date,open,high,low,close,vol(股),amount(元)。量换算成手，符合 [Bar] 约定。 */
    fun parseLine(body: String?): List<Bar> {
        val data = unwrap(body)?.child("data")?.asStringOrNull() ?: return emptyList()
        if (data.isEmpty()) return emptyList()
        val out = ArrayList<Bar>(256)
        for (rec in data.split(';')) {
            if (rec.isEmpty()) continue
            val p = rec.split(',')
            if (p.size < 7) continue
            val close = FastDouble.parse(p[4]) ?: continue
            out.add(
                Bar(
                    date = p[0].trim(),
                    open = FastDouble.parse(p[1]) ?: close,
                    close = close,
                    high = FastDouble.parse(p[2]) ?: close,
                    low = FastDouble.parse(p[3]) ?: close,
                    volume = (FastDouble.parse(p[5]) ?: 0.0) / 100.0,   // 股 -> 手
                    amount = FastDouble.parse(p[6]) ?: 0.0,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                )
            )
        }
        return out
    }


    fun parseMinute(body: String?): List<TrendPoint> {
        val root = unwrap(body) ?: return emptyList()
        val node = root.asObject().values.firstOrNull()?.child("data")?.asStringOrNull() ?: return emptyList()
        if (node.isEmpty()) return emptyList()
        val out = ArrayList<TrendPoint>(300)
        for (rec in node.split(';')) {
            if (rec.isEmpty()) continue
            val p = rec.split(',')
            if (p.size < 5) continue
            val hm = p[0].trim()
            if (hm.length < 4) continue
            val price = FastDouble.parse(p[1]) ?: continue
            val avg = FastDouble.parse(p[3]) ?: price
            val volShares = FastDouble.parse(p[4]) ?: 0.0
            out.add(TrendPoint(time = hm.substring(0, 2) + ":" + hm.substring(2, 4), price = price, avg = avg,
                volume = volShares / 100.0))
        }
        return out
    }

    /** 实时快照（只有一档盘口，够做行情兜底）。 */
    fun parseHead(body: String?, secid: String): Quote? {
        val root = unwrap(body) ?: return null
        val items = root.child("items") ?: return null
        fun v(k: String): Double = items.num(k, Double.NaN)
        val price = v("10")
        if (price.isNaN() || price <= 0.0) return null
        val code = secid.substringAfter('.')
        return Quote(
            secid = secid,
            code = code,
            name = root.str("name").filterNot { it.isWhitespace() },
            price = price,
            prevClose = if (v("6").isNaN()) price else v("6"),
            open = if (v("7").isNaN()) price else v("7"),
            high = if (v("8").isNaN()) price else v("8"),
            low = if (v("9").isNaN()) price else v("9"),
            volume = if (v("13").isNaN()) 0.0 else v("13") / 100.0,   // 股 -> 手
            amount = if (v("19").isNaN()) 0.0 else v("19"),
            // 原来写死 `false`：同花顺扶摇回停牌票时仍然带昨收价，于是这条腿永远说"没停牌"，
            // 与腾讯腿的"停牌"直接打架（2026-12-11 盘中实测 113050）。统一走唯一判定函数。
            suspended = com.ceres.data.Tradeless.ofSessionAware(
                price,
                if (v("6").isNaN()) price else v("6"),
                if (v("13").isNaN()) 0.0 else v("13") / 100.0,
                if (v("19").isNaN()) 0.0 else v("19"),
            ),
        )
    }
}
