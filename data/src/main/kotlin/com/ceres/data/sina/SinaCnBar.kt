package com.ceres.data.sina

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.eastmoney.Em


object SinaCnBar {

    private const val BASE =
        "https://quotes.sina.cn/cn/api/json_v2.php/CN_MarketDataService.getKLineData"

    private const val REFERER = "https://finance.sina.com.cn"

    /** 一次最多给多少根：新浪 `datalen` 实测 1023 根即止，这里按 500 保守夹取。 */
    private const val MAX_BARS = 500

    /**
     * 沪深 A 股/ETF/指数：`1.600519` → `sh600519`，`0.000001` → `sz000001`；
     * **北交所** `2.920002` → `bj920002`（2026-12-12 实测这条接口对 bj 前缀能回全历史，
     * 而腾讯 `fqkline` 对北交所只回 1 根 —— 见 `EastmoneyRepository` 的日K腿序注释）。
     */
    fun symbolOf(secid: String): String? {
        val head = secid.substringBefore('.', "")
        val code = secid.substringAfter('.', "")
        if (code.length != 6 || !code.all { it.isDigit() }) return null
        return when (head) {
            "1" -> "sh$code"
            "0" -> "sz$code"
            "2" -> "bj$code"
            else -> null
        }
    }

    fun supports(secid: String): Boolean = symbolOf(secid) != null

    /** 日 K，按日期升序返回最后 [limit] 根。失败一律 `Result.Err`。 */
    fun bars(secid: String, limit: Int = 120): Result<List<Bar>> {
        val sym = symbolOf(secid) ?: return Result.Err("新浪A股日K不支持该标的（$secid）")
        val n = limit.coerceIn(1, MAX_BARS)
        val url = "$BASE?symbol=$sym&scale=240&ma=no&datalen=$n"
        val body = Em.httpGet(url, REFERER, Charsets.UTF_8)
            ?: return Result.Err("新浪A股日K不可达（$sym）")
        val rows = runCatching { Json.parseLoose(body) }.getOrNull()?.asArray()
            ?: return Result.Err("新浪A股日K返回不可解析（$sym，${body.take(60)}）")
        if (rows.isEmpty()) return Result.Err("新浪A股日K为空（$sym）")

        val out = ArrayList<Bar>(rows.size)
        for (row in rows) {
            val date = row.str("day").takeIf { it.length >= 10 } ?: continue
            val close = row.num("close", Double.NaN).takeIf { !it.isNaN() } ?: continue
            out.add(
                Bar(
                    date = date,
                    open = row.num("open", close),
                    close = close,
                    high = row.num("high", close),
                    low = row.num("low", close),
                    // 股 → 手
                    volume = row.num("volume", 0.0) / 100.0,
                    // 源未提供成交额：照实给 0，不编
                    amount = 0.0,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                )
            )
        }
        if (out.isEmpty()) return Result.Err("新浪A股日K解析后为空（$sym）")
        out.sortBy { it.date }
        return Result.Ok(if (out.size > n) out.takeLast(n) else out)
    }
}
