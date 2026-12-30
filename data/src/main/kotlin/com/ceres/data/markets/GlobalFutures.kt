package com.ceres.data.markets
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream


internal object FuturesHttp {
    private val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** 新浪的 Referer 必须带尾斜杠，否则 403（实测）。 */
    private const val SINA_REFERER = "https://finance.sina.com.cn/"

    val GBK: Charset = Charset.forName("GBK")

    /**
     * 抓一段文本；失败返回 null（调用方据此决定降级，不用异常控制流程）。
     * 手写 gzip 解压：Android 上 `HttpURLConnection` 不会自动解开。
     */
    fun get(url: String, charset: Charset = Charsets.UTF_8, referer: String = SINA_REFERER): String? {
        // 2026-11-25：外盘 `hf_*` 原来完全裸发（grep SourceScheduler = 0）。并入统一闸门后，
        // "外盘被掐"与"我们自己限速"在 `[GATE]` 与 `Refusals` 里能分开看。
        val spec = com.ceres.data.gate.SourceRegistry.forHost(url)
            ?: com.ceres.data.gate.SourceRegistry.SINA_GLOBAL_FUTURES
        val out = com.ceres.data.gate.GatedHttp.gatedBlocking(
            spec,
            com.ceres.data.gate.SourceScheduler.EndpointClass.QUOTE,
            interactive = true,
        ) {
            rawGet(url, charset, referer)?.let { com.ceres.data.Result.Ok(it) }
                ?: com.ceres.data.Result.Err("外盘源无回包/HTTP≠200：$url")
        }
        return (out as? com.ceres.data.Result.Ok)?.value
    }

    private fun rawGet(url: String, charset: Charset = Charsets.UTF_8, referer: String = SINA_REFERER): String? {
        var conn: HttpURLConnection? = null
        val tag = "futures:" + url.substringAfter("://").substringBefore('/')
        val t0 = System.nanoTime()
        var nBytes = 0
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 12000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", referer)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val raw = conn.inputStream.use { input ->
                val stream = if (conn.contentEncoding?.contains("gzip", true) == true) {
                    GZIPInputStream(input)
                } else {
                    input
                }
                val out = ByteArrayOutputStream(16 * 1024)
                val buf = ByteArray(8 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            nBytes = raw.size
            String(raw, charset)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    tag,
                    charset.name(),
                    (System.nanoTime() - t0) / 1_000_000,
                    nBytes,
                    nBytes > 0,
                )
            }
        }
    }
}

/** 一条外盘期货行情。[prevSettle] 是"昨结算"，不是昨收——期货排行/涨跌幅都按结算价算。 */
data class FuturesQuote(
    val symbol: String,
    val name: String,
    val price: Double,
    val prevSettle: Double,
    val open: Double,
    val high: Double,
    val low: Double,
    val day: String,
    val time: String,
) {
    val change: Double get() = if (prevSettle > 0) price - prevSettle else 0.0
    val pct: Double get() = if (prevSettle > 0) (price - prevSettle) / prevSettle * 100.0 else 0.0
    val traded: Boolean get() = price > 0
}

/** 日 K 一行。[volume] 在外盘日 K 里常为 0（新浪不提供），显示时按"无数据"处理。 */
data class FuturesBar(
    val date: String,
    val open: Double,
    val close: Double,
    val high: Double,
    val low: Double,
    val volume: Double,
    val openInterest: Double,
)

/**
 * 外盘期货源：新浪 `hf_*` 行情 + `GlobalFuturesService` 日 K。
 *
 * 常用代码（新浪符号，不带 `hf_` 前缀）：`GC` 纽约黄金、`CL` 纽约原油、`SI` 白银、
 * `HG` 铜、`NG` 天然气、`ZC` 玉米、`S` 大豆。
 */
object GlobalFuturesSource {

    private const val SINA_HQ = "https://hq.sinajs.cn/list="
    private const val SINA_KLINE =
        "https://stock2.finance.sina.com.cn/futures/api/json_v2.php/" +
            "GlobalFuturesService.getGlobalFuturesDailyKLine?symbol="

    /**
     * 一个外盘合约的静态说明：交易所、报价单位、合约乘数。
     *
     * 为什么这些要写死在代码里：新浪 `hf_*` 只给"价格 + 昨结算 + 时间"，
     * **不给单位、不给乘数、也不给成交量**。价格本身没有量纲（GC 是美元/盎司、C 是美分/蒲式耳、
     * CC 是美元/吨），乘数更是纯合约规格。这些值来自各交易所公开合约规格（CME Group / ICE），
     * 属于"不会变的产品定义"，而不是行情数据 —— 所以放静态表，并且**明确标注是规格而非接口字段**。
     *
     * @param symbol 新浪 `hf_` 后的符号
     * @param unit 报价单位（中文，UI 直接显示）
     * @param multiplier 合约乘数（价格 × 乘数 = 每张合约的名义价值，单位同 [currency]）
     * @param currency "USD" / "USX"（美分计价：价格字段本身就是美分，不要再 /100）
     */
    data class Contract(
        val symbol: String,
        val name: String,
        val exchange: String,
        val unit: String,
        val multiplier: Double,
        val currency: String,
        /** 最小变动价位（同 [currency] 计价单位），仅文档/提示用。 */
        val tick: Double,
        /** 实测是否有行情（2026-11-22）；false 的也留在表里，UI 显示"无行情"。 */
        val live: Boolean = true,
    )

    /**
     * 全部外盘合约（实测覆盖 2026-11-22，共 22 个有行情 + 6 个常见但该源没数据）。
     *
     * 有行情的 22 个：NYMEX/COMEX 7（GC SI HG CL QM NG HO）、CBOT 5（C W S SM BO）、
     * ICE 3（CT KC CC）、CME 4（ES NQ YM + 畜产 LE GF）、CME 瘦肉猪 1（LHC）、比特币 1（BTC）。
     * 另外 GB 系列里 `PL/PA/RB/ZC/KE/SB/HE/RTY/NKD` 实测返回空串 —— 表里标 `live=false`，
     * 别让 UI 以为能看（要接只能换源）。
     */
    val CONTRACT_LIST: List<Contract> = listOf(
        // ---- NYMEX / COMEX（CME Group 的能源与金属分部）----
        Contract("GC", "纽约黄金", "COMEX", "美元/盎司", 100.0, "USD", 0.1),
        Contract("SI", "纽约白银", "COMEX", "美元/盎司", 5000.0, "USD", 0.005),
        Contract("HG", "美铜", "COMEX", "美分/磅", 25000.0, "USX", 0.05),
        Contract("CL", "纽约原油", "NYMEX", "美元/桶", 1000.0, "USD", 0.01),
        Contract("QM", "小型原油", "NYMEX", "美元/桶", 500.0, "USD", 0.025),
        Contract("NG", "美国天然气", "NYMEX", "美元/百万英热", 10000.0, "USD", 0.001),
        Contract("HO", "美燃油", "NYMEX", "美元/加仑", 42000.0, "USD", 0.0001),
        // ---- CBOT（农产品与利率，这里只有农产品）----
        Contract("C", "美国玉米", "CBOT", "美分/蒲式耳", 5000.0, "USX", 0.25),
        Contract("W", "美国小麦", "CBOT", "美分/蒲式耳", 5000.0, "USX", 0.25),
        Contract("S", "美国大豆", "CBOT", "美分/蒲式耳", 5000.0, "USX", 0.25),
        Contract("SM", "美黄豆粉", "CBOT", "美元/短吨", 100.0, "USD", 0.1),
        Contract("BO", "美黄豆油", "CBOT", "美分/磅", 60000.0, "USX", 0.01),
        // ---- ICE（软商品）----
        Contract("CT", "美国棉花", "ICE", "美分/磅", 50000.0, "USX", 0.01),
        Contract("KC", "美国咖啡", "ICE", "美分/磅", 37500.0, "USX", 0.05),
        Contract("CC", "可可", "ICE", "美元/吨", 10.0, "USD", 1.0),
        // ---- CME（指数与畜产）----
        Contract("ES", "标普500指数期货", "CME", "指数点", 50.0, "USD", 0.25),
        Contract("NQ", "纳斯达克指数期货", "CME", "指数点", 20.0, "USD", 0.25),
        Contract("YM", "道琼斯指数期货", "CME", "指数点", 5.0, "USD", 1.0),
        Contract("LE", "活牛", "CME", "美分/磅", 40000.0, "USX", 0.025),
        Contract("GF", "育肥牛", "CME", "美分/磅", 50000.0, "USX", 0.025),
        Contract("LHC", "美瘦猪肉", "CME", "美分/磅", 40000.0, "USX", 0.025),
        Contract("BTC", "比特币期货", "CME", "美元/枚", 5.0, "USD", 5.0),
        // ---- 该源实测没有数据的常见品种（保留只为"别让 UI 以为能看"）----
        Contract("PL", "铂金", "NYMEX", "美元/盎司", 50.0, "USD", 0.1, live = false),
        Contract("PA", "钯金", "NYMEX", "美元/盎司", 100.0, "USD", 0.05, live = false),
        Contract("RB", "RBOB 汽油", "NYMEX", "美元/加仑", 42000.0, "USD", 0.0001, live = false),
        Contract("ZC", "玉米(旧代码)", "CBOT", "美分/蒲式耳", 5000.0, "USX", 0.25, live = false),
        Contract("KE", "堪萨斯小麦", "CBOT", "美分/蒲式耳", 5000.0, "USX", 0.25, live = false),
        Contract("SB", "原糖", "ICE", "美分/磅", 112000.0, "USX", 0.01, live = false),
        Contract("HE", "瘦肉猪(旧代码)", "CME", "美分/磅", 40000.0, "USX", 0.025, live = false),
        Contract("RTY", "罗素2000期货", "CME", "指数点", 50.0, "USD", 0.1, live = false),
        Contract("NKD", "日经225期货", "CME", "指数点", 5.0, "USD", 5.0, live = false),
    )

    /** 只保留有行情的品种（UI 列表默认用这个），顺序按交易所分组。 */
    val LIVE_CONTRACTS: List<Contract> = CONTRACT_LIST.filter { it.live }

    /** 按交易所分组（文档/页面分区用）。 */
    fun byExchange(): Map<String, List<Contract>> =
        LIVE_CONTRACTS.groupBy { it.exchange }

    fun contract(symbol: String): Contract? =
        CONTRACT_LIST.firstOrNull { it.symbol.equals(symbol.trim(), ignoreCase = true) }

    /** 品种表：新浪符号 → 中文名（历史接口，保留兼容）。 */
    val CONTRACTS: List<Pair<String, String>> = LIVE_CONTRACTS.map { it.symbol to it.name }

    /** 批量行情。空入参直接返回空，不发请求。 */
    fun quotes(symbols: List<String>): List<FuturesQuote> {
        val list = symbols.map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        if (list.isEmpty()) return emptyList()
        val body = FuturesHttp.get(SINA_HQ + list.joinToString(",") { "hf_$it" }, FuturesHttp.GBK)
            ?: return emptyList()
        return parseQuotes(body)
    }

    /** 日 K（按时间升序，最多 [limit] 根；接口一次给全历史，这里只切尾部）。 */
    fun dailyBars(symbol: String, limit: Int = 250): List<FuturesBar> {
        val code = symbol.trim().uppercase()
        if (code.isEmpty()) return emptyList()
        val body = FuturesHttp.get(SINA_KLINE + code) ?: return emptyList()
        val arr = Json.tryParse(body)?.asArray() ?: return emptyList()
        val out = ArrayList<FuturesBar>(arr.size)
        for (item in arr) {
            val date = item.str("date")
            if (date.isEmpty()) continue
            out += FuturesBar(
                date = date,
                open = item.num("open"),
                close = item.num("close"),
                high = item.num("high"),
                low = item.num("low"),
                volume = item.num("volume"),
                openInterest = item.num("position"),
            )
        }
        return if (out.size > limit) out.subList(out.size - limit, out.size) else out
    }

    /**
     * 解析 `var hq_str_hf_GC="…";` 多行文本。
     *
     * 字段（0 基，实测）：0 最新价、2 买价、3 卖价、4 最高、5 最低、6 时间、7 昨结算、
     * 8 开盘、9 持仓、10 买量、11 卖量、12 日期、13 名称。
     * 注意 1 号位是空字符串，所以**不能跳过空字段**，只能按索引取。
     */
    fun parseQuotes(body: String): List<FuturesQuote> {
        val out = ArrayList<FuturesQuote>()
        for (line in body.split("\n")) {
            val start = line.indexOf("hq_str_hf_")
            if (start < 0) continue
            // "hq_str_hf_" 是 10 个字符：早先写成 +9，符号会多带一个下划线（`_GC`），
            // 导致 contract("GC") 查不到 → 单位/乘数整列变 null（2026-11-22 修）。
            val symbol = line.substring(start + 10).substringBefore('=').trim().uppercase()
            val quoted = line.substringAfter("=\"", "").substringBefore("\"")
            if (quoted.isEmpty()) continue
            val f = quoted.split(",")
            if (f.size < 14) continue
            fun at(i: Int): Double = FastDouble.parse(f.getOrNull(i)?.trim()) ?: 0.0
            out += FuturesQuote(
                symbol = symbol,
                name = f[13].trim().ifEmpty { symbol },
                price = at(0),
                prevSettle = at(7),
                open = at(8),
                high = at(4),
                low = at(5),
                day = f[12].trim(),
                time = f[6].trim(),
            )
        }
        return out
    }

    /** 供 UI 用的摘要行（百分比保留两位；没成交的合约直接说"无行情"）。 */
    fun summary(q: FuturesQuote): String =
        if (!q.traded) "${q.name} 无行情"
        else "${q.name} ${q.price} " + (if (q.pct >= 0) "+" else "") + String.format(java.util.Locale.US, "%.2f", q.pct) + "%"

    /** 只有测试/文档需要：把 [JsonValue] 数组长度数出来，避免各处重复写。 */
    internal fun countRows(v: JsonValue?): Int = v?.asArray()?.size ?: 0
}
