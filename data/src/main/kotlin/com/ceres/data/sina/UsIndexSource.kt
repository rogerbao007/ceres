package com.ceres.data.sina

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.eastmoney.Em


object UsIndexSource {


    private val SYMBOLS: Map<String, String> = mapOf(
        "100.DJIA" to ".dji", "100.NDX" to ".ixic", "100.SPX" to ".inx",
        "105.DJI" to ".dji", "105.IXIC" to ".ixic", "105.INX" to ".inx",

        "105.DJIA" to ".dji", "105.SPX" to ".inx", "105.NDX" to ".ixic",
        "100.DJI" to ".dji", "100.IXIC" to ".ixic", "100.INX" to ".inx",
    )

    /** 新浪的 JSONP 包装：`var t=([{…}])`，前面还可能挂一段防抓站的 script。 */
    private const val BASE = "https://stock.finance.sina.com.cn/usstock/api/jsonp.php/var%20t=/US_MinKService.getDailyK"

    /** 没有它接口会回空（新浪要求带一个缓存穿透参数，3 是网页端用的值）。 */
    private const val QN = "___qn=3"

    private const val REFERER = "https://finance.sina.com.cn"

    /** 该 secid 是否由本源负责（调用方可以据此跳过其它源，省一次必然失败的请求）。 */
    fun supports(secid: String): Boolean = SYMBOLS.containsKey(secid)

    fun symbolOf(secid: String): String? = SYMBOLS[secid]

    /**
     * 日线。`limit<=0` 表示"给多少要多少"（新浪一次就给全历史）。
     *
     * 失败一律 `Result.Err`，**绝不返回空列表**：空列表会让 UI 分不清"这个源没有"和"这段没数据"，
     * 而那正是自选页画空槽却看不出原因的老问题。
     */
    fun bars(secid: String, limit: Int = 32): Result<List<Bar>> {
        val sym = SYMBOLS[secid] ?: return Result.Err("新浪美股日线不支持该标的（$secid）")
        val url = "$BASE?symbol=$sym&$QN"
        // 走 Em.httpGet 复用统一出口：Host 命中 SourceRegistry 的 sina spec（4 QPS + 冷却），
        // 并且自动进 NetGate 并发闸与 RuntimeLog。不要在这里自己 new HttpURLConnection。
        val body = Em.httpGet(url, REFERER, Charsets.UTF_8)
            ?: return Result.Err("新浪美股日线不可达（$sym）")
        // 响应是 `var t=([{…}])`，前面还可能挂一段 `<script>`；`parseLoose` 就是为这种
        // "JS 变量包裹的 JSON" 写的（切第一个 `[` 到最后一个 `]`），别在这里自己写正则。
        val rows = Json.parseLoose(body)?.asArray()
            ?: return Result.Err("新浪美股日线返回不可解析（$sym，${body.take(60)}）")
        if (rows.isEmpty()) return Result.Err("新浪美股日线为空（$sym）")

        val out = ArrayList<Bar>(rows.size)
        for (row in rows) {
            val date = row.str("d")
            val close = row.num("c", Double.NaN)
            if (date.isEmpty() || close.isNaN()) continue
            out.add(
                Bar(
                    date = date,
                    open = row.num("o", close),
                    close = close,
                    high = row.num("h", close),
                    low = row.num("l", close),
                    // 指数成交量是"股/份"，新浪直接给；成交额经常是 "0"，就照实给 0（不编）
                    volume = row.num("v", 0.0),
                    amount = row.num("a", 0.0),
                    // B11：美股指数的量源给的就是股/份
                    volumeUnit = com.ceres.data.VolumeUnit.SHARES,
                )
            )
        }
        if (out.isEmpty()) return Result.Err("新浪美股日线解析后为空（$sym）")
        out.sortBy { it.date }
        return Result.Ok(if (limit > 0 && out.size > limit) out.takeLast(limit) else out)
    }
}
