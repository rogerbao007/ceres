package com.ceres.data.us

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.Em
import com.ceres.data.keys.KeyStore


object TwelveDataClient {

    private const val BASE = "https://api.twelvedata.com"
    const val SOURCE_ID = "twelvedata"
    private const val BATCH = 8

    /** 指数（免费档不提供，别塞进来：`DJI` 会被当成某只 ADR）。 */
    private val INDEX_CODES = setOf("DJI", "DJIA", "IXIC", "NDX", "INX", "SPX", "GSPC", "HSI")

    fun configured(): Boolean = KeyStore.has(SOURCE_ID)

    private fun key(): String? = KeyStore.get(SOURCE_ID)

    /** `105.AAPL` → `AAPL`；指数与认不出的返回 null。 */
    fun symbolOf(secid: String): String? {
        val code = secid.substringAfter('.', "").uppercase().trim()
        if (code.isEmpty() || !code.all { it.isLetterOrDigit() || it == '.' }) return null
        if (code in INDEX_CODES) return null
        return code
    }

    /** 批量快照，**只返回拿到的**（缺的由上层按序补「—」，不静默少一行）。 */
    suspend fun quotes(secids: List<String>): Result<List<Quote>> {
        val k = key() ?: return Result.Err("未配置 API Key（设置 → 数据源 → Twelve Data）")
        val wanted = secids.mapNotNull { id -> symbolOf(id)?.let { it to id } }
        if (wanted.isEmpty()) return Result.Err("Twelve Data 只做美股个股（指数与港股不在免费档内）")
        val out = ArrayList<Quote>(wanted.size)
        val errs = ArrayList<String>()
        for (chunk in wanted.chunked(BATCH)) {
            val syms = chunk.joinToString(",") { it.first }
            val body = Em.httpGet("$BASE/quote?symbol=$syms&apikey=$k", timeoutMs = 8_000)
            if (body == null) { errs += "quote $syms 无响应"; continue }
            val root = Json.parseLoose(body)
            if (root !is JsonValue.Obj) { errs += "quote $syms 不是 JSON"; continue }
            if (root.str("status") == "error" || (root.num("code") >= 400.0)) {
                val why = root.str("message").ifEmpty { "error" }
                errs += "quote $syms：$why"
                RuntimeLog.warn("twelvedata", "quote 失败：$why")
                continue
            }
            // 单符号时根就是一只票；多符号时根是 `{"AAPL":{…},"MSFT":{…}}`
            val items: List<JsonValue.Obj> =
                if (root.str("symbol").isNotEmpty()) listOf(root)
                else root.fields.values.mapNotNull { it as? JsonValue.Obj }
            for (item in items) {
                val sym = item.str("symbol").uppercase()
                val secid = chunk.firstOrNull { it.first == sym }?.second ?: continue
                quoteOf(secid, item)?.let { out += it }
            }
        }
        if (out.isEmpty()) return Result.Err("Twelve Data：" + errs.joinToString("；").ifEmpty { "无数据" })
        return Result.Ok(out)
    }


    private fun quoteOf(secid: String, o: JsonValue.Obj): Quote? {
        val price = o.num("close").takeIf { it > 0.0 } ?: return null
        val prev = o.num("previous_close")
        val high = o.num("high")
        val low = o.num("low")
        return Quote(
            secid = secid,
            code = secid.substringAfter('.', secid),
            name = o.str("name").ifEmpty { secid.substringAfter('.', secid) },
            price = price,
            prevClose = prev,
            open = o.num("open").let { if (it > 0.0) it else price },
            high = if (high > 0.0) high else price,
            low = if (low > 0.0) low else price,
            volume = o.num("volume"),
            amount = 0.0,                       // 源未提供
            turnover = 0.0,
            amplitude = if (prev > 0.0 && high > 0.0 && low > 0.0) (high - low) / prev * 100.0 else 0.0,
            quoteAt = (o.num("timestamp") * 1000.0).toLong(),
        )
    }

    /**
     * 日/分钟 K 线。官方 `values` 是**新→旧**，这里统一翻成旧→新（顺序坑已在腾讯日线/五日分时踩过三次）。
     */
    suspend fun bars(secid: String, klt: Int = 101, limit: Int = 250): Result<List<Bar>> {
        val k = key() ?: return Result.Err("未配置 API Key（设置 → 数据源 → Twelve Data）")
        val sym = symbolOf(secid) ?: return Result.Err("Twelve Data 只做美股个股")
        val interval = when (klt) {
            101 -> "1day"; 102 -> "1week"; 103 -> "1month"
            5 -> "5min"; 15 -> "15min"; 30 -> "30min"; 60 -> "1h"
            else -> "1day"
        }
        val n = limit.coerceIn(20, 5000)
        val body = Em.httpGet(
            "$BASE/time_series?symbol=$sym&interval=$interval&outputsize=$n&apikey=$k",
            timeoutMs = 10_000,
        ) ?: return Result.Err("Twelve Data $interval 无响应")
        val root = Json.parseLoose(body) as? JsonValue.Obj ?: return Result.Err("Twelve Data 返回的不是 JSON")
        if (root.str("status") == "error") return Result.Err("Twelve Data：${root.str("message").ifEmpty { "error" }}")
        val values = root.list("values").mapNotNull { v ->
            val o = v as? JsonValue.Obj ?: return@mapNotNull null
            val d = o.str("datetime").replace(' ', 'T')
            if (d.isEmpty()) return@mapNotNull null
            val close = o.num("close").takeIf { it > 0.0 } ?: return@mapNotNull null
            Bar(
                date = if (interval.endsWith("min") || interval == "1h") d else d.take(10),
                open = o.num("open").let { if (it > 0.0) it else close },
                high = o.num("high").let { if (it > 0.0) it else close },
                low = o.num("low").let { if (it > 0.0) it else close },
                close = close,
                volume = o.num("volume"),
                amount = 0.0,                   // 源未提供
                // B11：美股源的量是股
                volumeUnit = com.ceres.data.VolumeUnit.SHARES,
            )
        }.reversed()
        if (values.isEmpty()) return Result.Err("Twelve Data $interval 没有可解析的 K 线")
        return Result.Ok(values)
    }
}
