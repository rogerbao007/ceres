package com.ceres.data.baidu
import com.ceres.data.units.FastDouble

import com.ceres.data.BookLevel
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.gate.SourceScheduler
import com.ceres.data.gate.LegTier
import com.ceres.data.gate.SourceSpec
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream


object BaiduQuote {

    const val ID = "baidu"

    private const val HOST = "https://finance.pae.baidu.com"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /**
     * 这条源的硬约束。
     *
     * `maxQps = 2.0`：实测 20 次里 0 次限流；但它一次 25–51KB，2 QPS 已经是 ~80KB/s，再高没必要。
     * `cooldownMs = 60s`：一旦开始 `hit risk`，实测同参数短时间内继续打没有用（风控窗口），冷却一分再试。
     * 注意：本 spec 还没进 `SourceRegistry.ALL`（那张表归 datascout），接入前需要他加一行。
     */
    val SPEC = SourceSpec(
        id = ID,
        // 策略 v3（2026-11-27 Lead 分层表）：A 股五档的**唯一非 TDX 腿** → T1 主力。
        // 原来标 T2 时它必须带顶替标记才发得出去，而五档没有任何 T1 腿能顶在前面，
        // 结果就是"百度五档永远是死的"。单请求 25–51KB 仍按 2 QPS 限速，别往上提。
        tier = LegTier.PRIMARY,
        label = "百度行情（五档/A股）",
        markets = setOf("CN"),
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 400,
        cooldownMs = 60_000,
        note = "2026-11-24 实测：20/20 200、255ms、25–51KB；参数组合敏感（换 pointType/finClientType 会 403 hit risk）；只覆盖 A 股",
    )

    /**
     * 五档。[Result.Ok] 里 `null` 表示**这次源没给五档**（收盘后、停牌、字段缺失），
     * 与 `Result.Err`（源不可达 / 标的不属于本市场）严格区分 —— 上层据此决定"沿用旧盘口"还是"换腿"。
     */
    fun book(secid: String): Result<OrderBook?> {
        val code = cnCode(secid) ?: return Result.Err("百度五档只覆盖 A 股（$secid）")
        val json = fetch(code) ?: return Result.Err("百度五档请求失败（$secid）")
        val book = parseBook(json)
            ?: return Result.Ok(null) // 没给 ≠ 挂了：让上层去用别的腿或沿用旧值
        return Result.Ok(book)
    }

    /** 快照（现价/涨跌/量额/换手/PE）。用于 `BOOK` 成功后补齐行情，或作 `QUOTES` 第三腿。 */
    fun quote(secid: String): Result<Quote> {
        val code = cnCode(secid) ?: return Result.Err("百度行情只覆盖 A 股（$secid）")
        val json = fetch(code) ?: return Result.Err("百度行情请求失败（$secid）")
        val q = parseQuote(secid, json) ?: return Result.Err("百度行情字段不完整（$secid）")
        return Result.Ok(q)
    }

    // ------------------------------------------------------------------ 解析

    /**
     * 只解析五档。**任一档价格或量为 0 视为"没给"**（百度在集合竞价前会把整片填 0）。
     */
    internal fun parseBook(json: JsonValue): OrderBook? {
        val result = json["Result"] as? JsonValue.Obj ?: return null
        val asksRaw = (result["askinfos"] as? JsonValue.Arr)?.items ?: emptyList()
        val bidsRaw = (result["buyinfos"] as? JsonValue.Arr)?.items ?: emptyList()
        val asks = asksRaw.mapNotNull { level(it, "askprice", "askvolume") }
            .filter { it.price > 0 && it.volume > 0 }
            .sortedBy { it.price }          // 卖一在最前（最低价）
            .take(5)
        val bids = bidsRaw.mapNotNull { level(it, "bidprice", "bidvolume") }
            .filter { it.price > 0 && it.volume > 0 }
            .sortedByDescending { it.price } // 买一在最前（最高价）
            .take(5)
        if (asks.isEmpty() && bids.isEmpty()) return null
        return OrderBook(bids = bids, asks = asks)
    }

    internal fun parseQuote(secid: String, json: JsonValue): Quote? {
        val result = json["Result"] as? JsonValue.Obj ?: return null
        val cur = result["cur"] as? JsonValue.Obj ?: return null
        val price = FastDouble.parse(cur.str("price", "")) ?: return null
        if (price <= 0) return null
        val pankou = (result["pankouinfos"] as? JsonValue.Obj)
            ?.let { it["list"] as? JsonValue.Arr }
            ?.items
            ?.associateBy { it.str("ename", "") }
            ?: emptyMap()
        fun panel(ename: String): Double = num(pankou[ename]?.str("value", "") ?: "")
        val prev = panel("preClose").takeIf { it > 0 } ?: price
        val basic = result["basicinfos"] as? JsonValue.Obj
        val name = basic?.str("name", "") ?: ""
        return Quote(
            secid = secid,
            code = secid.substringAfter('.'),
            name = name,
            price = price,
            prevClose = prev,
            open = panel("open").takeIf { it > 0 } ?: price,
            high = panel("high").takeIf { it > 0 } ?: price,
            low = panel("low").takeIf { it > 0 } ?: price,
            volume = panel("volume"),      // 手（百度展示的"万手"已换算回手）
            amount = panel("amount"),      // 元（"亿"已换算）
            turnover = panel("turnoverRatio"),
            pe = panel("peratio"),
            pb = 0.0,
            marketCap = panel("capitalization"),
            floatCap = 0.0,
            amplitude = panel("amplitudeRatio"),
            limitUp = 0.0,
            limitDown = 0.0,
            suspended = com.ceres.data.Tradeless.of(price, 0.0, 0.0),
        )
    }

    private fun level(node: JsonValue, priceKey: String, volKey: String): BookLevel? {
        val p = FastDouble.parse(node.str(priceKey, "")) ?: return null
        val v = FastDouble.parse(node.str(volKey, "")) ?: return null
        if (p <= 0) return null
        return BookLevel(price = p, volume = v)
    }

    /**
     * 把百度展示串换成数值：`"1475.35"`→1475.35、`"5.70万手"`→57000、`"82.24亿"`→8.224e9、`"0.46%"`→0.46。
     *
     * 为什么不直接读 JSON 的 `originValue`：`pankouinfos.list[].originValue` 只有部分行有，
     * 而 `cur` 里是纯数字 —— 两条路都留着，谁有值用谁。单位换算写成通用函数是因为
     * 百度的单位会随量级在"万/亿/万亿"之间跳（茅台市值 `1.80万亿`）。
     */
    internal fun num(raw: String): Double {
        val s = raw.trim().replace(",", "")
        if (s.isEmpty()) return 0.0
        val digits = s.takeWhile { it.isDigit() || it == '.' || it == '-' }
        val base = FastDouble.parse(digits) ?: return 0.0
        return when {
            s.contains("万亿") -> base * 1e12
            s.contains("亿") -> base * 1e8
            s.contains("万") -> base * 1e4
            else -> base
        }
    }

    /** secid → 百度 6 位代码；非 A 股（港股 116./美股 105./期货 113.）返回 null，**不许串市场**。 */
    internal fun cnCode(secid: String): String? {
        val market = secid.substringBefore('.', "")
        val code = secid.substringAfter('.', "")
        if (code.length != 6 || !code.all { it.isDigit() }) return null
        return if (market == "0" || market == "1") code else null
    }

    // ------------------------------------------------------------------ HTTP

    private fun fetch(code: String): JsonValue? {
        val spec = SPEC
        val need = SourceScheduler.acquire(spec)
        if (need > 0L) {
            RuntimeLog.event(RuntimeLog.Kind.FALLBACK, "baidu:rate", "跳过（限速 ${need}ms）", 0L, 0, false)
            return null
        }
        val url = "$HOST/vapi/v1/getquotation?srcid=5353&all=1&code=$code" +
            "&group=quotation_minute_ab&query=$code&code_type=stock"
        val t0 = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = spec.timeoutMs
                readTimeout = spec.timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
            }
            val code200 = conn.responseCode
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (code200 != 200) {
                SourceScheduler.report(spec, false, ms, "HTTP $code200")
                return null
            }
            val stream = conn.inputStream
            val text = (if (conn.contentEncoding?.contains("gzip") == true) GZIPInputStream(stream) else stream)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            SourceScheduler.report(spec, true, ms, "")
            Json.tryParse(text)
        } catch (t: Throwable) {
            SourceScheduler.report(spec, false, (System.nanoTime() - t0) / 1_000_000, t.message ?: t.toString())
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 供探针/诊断用：把一次解析结果讲成人话。 */
    fun describe(secid: String): String {
        val b = book(secid)
        return when (b) {
            is Result.Ok -> b.value?.let { "五档 买${it.bids.size}/卖${it.asks.size}" + (it.bids.firstOrNull()?.let { l -> " 买一 ${l.price}×${l.volume}手" } ?: "") }
                ?: "这次没给五档（Ok(null)）"
            is Result.Err -> "Err: ${b.message}"
        }
    }
}
