package com.ceres.data.ths
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.TrendPoint
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.gate.SourceRegistry
import com.ceres.data.gate.SourceScheduler
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlin.math.roundToLong


object ThsSource {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    /** 同花顺要 Referer，否则部分路径 401（实测 `q.10jqka` 必须 `/ajax/1/` 且带 Referer）。 */
    private const val REFERER = "https://stockpage.10jqka.com.cn/"

    /** 令牌不够时最多愿意等这么久（毫秒），超过就换源（THS 4 QPS ≈ 每 250ms 一个令牌）。 */
    private const val SHORT_WAIT_MS = 250L

    private const val HOST = "https://d.10jqka.com.cn"

    /** 周期码：实测 `01` 日、`11` 周、`12` 月、`30` 30 分、`60`/`61` 60 分；`05`/`15` 走这条路径 404。 */
    val PERIODS: Map<String, String> = linkedMapOf(
        "01" to "日线", "11" to "周线", "12" to "月线", "30" to "30分钟", "60" to "60分钟",
    )

    /**
     * 指数在 `zs_` 命名空间里，且**代码不是 6 位数字**：上证是 `zs_1A0001`（`zs_000001` 404）。
     * 只映射实测过的；没测到的返回 null，让调用方走别的源，别猜。
     */
    internal val INDEX_SYMBOLS = mapOf(
        "1.000001" to "zs_1A0001", // 上证指数 3533.79 ✓
        "0.399001" to "zs_399001", // 深证成指 10256.39 ✓
        "0.399006" to "zs_399006", // 创业板指（同前缀，2026-11-22 实测 200）
    )

    /** secid → 同花顺代码。返回 null 表示这个标的同花顺没有（港美/北交所/期货都不支持）。 */
    fun symbolOf(secid: String): String? {
        INDEX_SYMBOLS[secid]?.let { return it }
        val market = secid.substringBefore('.', "")
        val code = secid.substringAfter('.', "")
        if (code.length != 6 || code.any { !it.isDigit() }) return null
        return when {
            // 沪深 A 股/ETF/LOF 共用一个 `hs_` 前缀（实测 hs_600519 / hs_000001 / hs_300750 都是 200）
            market == "1" || market == "0" -> "hs_$code"
            else -> null
        }
    }

    // ------------------------------------------------------------------ 对外方法

    /**
     * 单只快照。字段口径见类注释；`pct` 用同花顺自己给的 199112（不再拿 price/prevClose 反算，
     * 避免"除零"和"除权日"两件事混在一起）。
     */
    fun quote(secid: String): Result<Quote> {
        val sym = symbolOf(secid) ?: return Result.Err("THS 不支持该标的（$secid）")
        val body = get("$HOST/v6/realhead/$sym/last.js") ?: return Result.Err("THS 快照请求失败（$sym）")
        val json = parseJs(body) ?: return Result.Err("THS 快照不是合法 JS（$sym）")
        val items = json["items"] as? JsonValue.Obj ?: return Result.Err("THS 快照缺少 items（$sym）")
        fun f(key: String): Double = items.num(key, Double.NaN)
        val price = f("10")
        if (price.isNaN() || price <= 0.0) return Result.Err("THS 快照没有现价（$sym）")
        val code = secid.substringAfter('.')
        val prevClose = f("6").let { if (it.isNaN()) price else it }
        val volShares = f("13").let { if (it.isNaN()) 0.0 else it }
        val amount = f("19").let { if (it.isNaN()) 0.0 else it }
        val cap = f("3475914").let { if (it.isNaN()) 0.0 else it }
        val floatCap = f("3541450").let { if (it.isNaN()) cap else it }
        return Result.Ok(
            Quote(
                secid = secid,
                code = code,
                name = items.str("name", ""),
                price = price,
                prevClose = prevClose,
                open = f("7").takeIf { !it.isNaN() } ?: 0.0,
                high = f("8").takeIf { !it.isNaN() } ?: 0.0,
                low = f("9").takeIf { !it.isNaN() } ?: 0.0,
                // 手：同花顺给的是股，除以 100（和 Units 里 SHARES_PER_HAND 一致）
                volume = volShares / 100.0,
                amount = amount,
                turnover = f("1968584").takeIf { !it.isNaN() } ?: 0.0,
                pe = f("2942").takeIf { !it.isNaN() && it != 0.0 } ?: 0.0,
                pb = 0.0,
                marketCap = cap,
                floatCap = floatCap,
                amplitude = f("526792").takeIf { !it.isNaN() } ?: 0.0,
                limitUp = f("69").takeIf { !it.isNaN() && it > 0.0 } ?: 0.0,
                limitDown = f("70").takeIf { !it.isNaN() && it > 0.0 } ?: 0.0,
            )
        )
    }

    /**
     * K 线。`period` 用 [PERIODS] 的键。`limit<=0` 表示"给多少要多少"（`last.js` 约 140 根）。
     * 想要全历史用 [allBars]（一次 195KB，适合建库，不适合放进首屏）。
     */
    fun bars(secid: String, period: String = "01", limit: Int = 140): Result<List<com.ceres.data.Bar>> {
        val sym = symbolOf(secid) ?: return Result.Err("THS 不支持该标的（$secid）")
        if (!PERIODS.containsKey(period)) return Result.Err("THS 不支持该周期（$period）")
        val body = get("$HOST/v6/line/$sym/$period/last.js") ?: return Result.Err("THS K线请求失败（$sym/$period）")
        return when (val r = parseBars(body, sym)) {
            is Result.Ok -> {
                val list = r.value
                Result.Ok(if (limit > 0 && list.size > limit) list.takeLast(limit) else list)
            }
            is Result.Err -> r
        }
    }

    /**
     * 全历史 K 线（`all.js`）。**这是本地建库的主力**：一只票一个请求、一次拿全，
     * 东财 push2his 要分页且会封 IP，这里不会。
     */
    fun allBars(secid: String, period: String = "01", fromYear: Int = 2017): Result<List<com.ceres.data.Bar>> {
        val sym = symbolOf(secid) ?: return Result.Err("THS 不支持该标的（$secid）")
        if (!PERIODS.containsKey(period)) return Result.Err("THS 不支持该周期（$period）")
        // 实测：`all.js` 的 `price` 是**按年 delta 编码的扁平数组**（`-31467,30,88,48,…` + `priceFactor`），
        // 解它要写一套差分还原，而且不同标的的年份分段长度只能靠 `sortYear` 推。
        // 但 `v6/line/<sym>/<period>/<year>.js` 是**跟 last.js 完全相同的 schema**（`"data":"date,o,h,l,c,vol,amt,to;…"`），
        // 一年一个请求即可拿到全历史，逻辑简单、坏一处不影响其他年。
        //
        // **默认从 2017 起**（2026-11-22 实测换出来的边界，别随手改小）：
        // 600519 逐年文件里 2017+ 的价格都是正数且与真实价同量级（2017 首日 42.62、2018 末 316.14、
        // 2026-11-20 收 1485.75 = 真实收盘），而 **2016 及更早会给负数**（2013 首日 -135.52、2015 首日
        // -129.42、2016 首末 -79.83）：那是"减去基准价"的复权表示，直接入库会把 K 线画成倒挂。
        // 要更早的历史得自己按 all.js 的 priceFactor 还原，不在本函数的责任范围内。
        val out = ArrayList<com.ceres.data.Bar>(6000)
        val got = ArrayList<Int>(12)
        val skipped = ArrayList<Int>(12)
        for (year in fromYear..2026) {
            // 被限流（冷却中）时先等一小段再试，最多等 8s；仍拿不到就停在这里，
            // 让上层知道"这次只补到第 N 年"，而不是把 12 个年文件全跳过、返回一个 2 年的残缺序列还不说。
            var body = get("$HOST/v6/line/$sym/$period/$year.js")
            if (body == null) {
                SourceScheduler.waitOutCooldown(SourceRegistry.THS, 8_000L)
                body = get("$HOST/v6/line/$sym/$period/$year.js")
            }
            if (body == null) {
                skipped.add(year)
                continue
            }
            when (val r = parseBars(body, sym)) {
                is Result.Ok -> {
                    out.addAll(r.value)
                    got.add(year)
                }
                is Result.Err -> Unit   // 该年无数据（未上市/停牌整年），继续
            }
        }
        if (out.isEmpty()) return Result.Err("THS 全历史为空（$sym/$period）")
        out.sortBy { it.date }
        // 把"这次补到哪年、哪几年没拿到"记下来：建库任务（夜间回补）靠它做断点续传，
        // UI 也能显示"历史只到 2020 年"，而不是画一条安静地短了一截的线。
        lastBackfillNote = if (skipped.isEmpty()) {
            "全量：${got.joinToString(",")}（${out.size} 根）"
        } else {
            "部分：拿到 ${got.joinToString(",")}；缺 ${skipped.joinToString(",")}（限流跳过，可稍后重跑续传）"
        }
        return Result.Ok(out)
    }

    /**
     * 最近一次 [allBars] 的覆盖情况（`null` = 还没跑过）。
     * 例：`部分：拿到 2017,2018,2019,2020；缺 2021,2022,…（限流跳过，可稍后重跑续传）`
     */
    @Volatile
    var lastBackfillNote: String? = null
        private set

    /**
     * 当日分时。返回 [TrendPoint]（time="HH:mm"、price、avg、volume=手）。
     * 列序：`HHmm, 价, 该分钟成交额(元), 当日均价, 该分钟成交量(股)`；均价直接用它给的
     * （比自己按额/量算更准，除权日也不会跳）。保留盘后 15:05–15:30 的行（源就给了，删掉反而丢信息）。
     */
    fun trends(secid: String): Result<List<TrendPoint>> {
        val sym = symbolOf(secid) ?: return Result.Err("THS 不支持该标的（$secid）")
        val body = get("$HOST/v6/time/$sym/last.js") ?: return Result.Err("THS 分时请求失败（$sym）")
        val json = parseJs(body) ?: return Result.Err("THS 分时不是合法 JS（$sym）")
        // 外层键就是 sym（`{"hs_600519":{…}}`），但也见过 `{"data":…}` 的旧格式，两种都试
        val node = (json[sym] as? JsonValue.Obj) ?: (json["data"] as? JsonValue.Obj)
        val raw = node?.str("data", "") ?: ""
        if (raw.isEmpty()) return Result.Err("THS 分时没有数据（$sym）")
        val out = ArrayList<TrendPoint>(280)
        for (row in raw.split(';')) {
            val c = row.split(',')
            if (c.size < 5) continue
            val hm = c[0].trim()
            if (hm.length != 4) continue
            val price = FastDouble.parse(c[1]) ?: continue
            val avg = FastDouble.parse(c[3]) ?: price
            // 实测（600519 11-20）：列序是 `HHmm,该分钟价,该分钟成交额(元),当日均价,该分钟成交量(股)`，
            // **量与额都是当分钟值、不是累计**——0930 给 23497 股 = 235 手，与东财 09:30 的 235 手一致；
            // 15:00 给 192209 股 = 1922 手，与东财 15:00 的 1922 手一致。所以这里**不做差**。
            val minuteVol = FastDouble.parse(c[4]) ?: 0.0
            out.add(TrendPoint(time = hm.substring(0, 2) + ":" + hm.substring(2), price = price, avg = avg, volume = minuteVol / 100.0))
        }
        if (out.isEmpty()) return Result.Err("THS 分时解析为空（$sym）")
        return Result.Ok(out)
    }

    // ------------------------------------------------------------------ 内部

    private fun parseBars(body: String, sym: String): Result<List<com.ceres.data.Bar>> {
        val json = parseJs(body) ?: return Result.Err("THS K线不是合法 JS（$sym）")
        val raw = json.str("data", "")
        if (raw.isEmpty()) return Result.Err("THS K线没有 data 字段（$sym）")
        val out = ArrayList<com.ceres.data.Bar>(140)
        for (row in raw.split(';')) {
            val c = row.split(',')
            if (c.size < 7) continue
            val date = c[0].trim()
            if (date.length != 8) continue
            // 列序是 日期,开,高,低,收,量(股),额(元) —— 注意是高在前、收在后（与东财相反）
            val o = FastDouble.parse(c[1]) ?: continue
            val h = FastDouble.parse(c[2]) ?: continue
            val l = FastDouble.parse(c[3]) ?: continue
            val cl = FastDouble.parse(c[4]) ?: continue
            val volShares = FastDouble.parse(c[5]) ?: 0.0
            val amt = FastDouble.parse(c[6]) ?: 0.0
            out.add(
                com.ceres.data.Bar(
                    date = date.substring(0, 4) + "-" + date.substring(4, 6) + "-" + date.substring(6),
                    open = o, close = cl, high = h, low = l,
                    volume = volShares / 100.0,
                    amount = amt,
                )
            )
        }
        if (out.isEmpty()) return Result.Err("THS K线解析为空（$sym）")
        return Result.Ok(out)
    }

    /** 同花顺返回 `quotebridge_v6_xxx_yyy_last({...})` —— 剥壳后就是标准 JSON。 */
    private fun parseJs(body: String): JsonValue? {
        val a = body.indexOf('(')
        val b = body.lastIndexOf(')')
        val json = if (a >= 0 && b > a) body.substring(a + 1, b) else body
        return Json.tryParse(json)
    }

    /**
     * 带限速的 GET。THS 的 spec 是 4 QPS、不支持批量、冷却 30s —— 取不到令牌就**立刻放弃**
     * （返回 null），让调用方换源：等 250ms 换一次可能成功，比"卡住 250ms 再失败"划算。
     */
    private fun get(url: String, timeoutMs: Int = 6_000): String? {
        val spec = SourceRegistry.THS
        var need = SourceScheduler.acquire(spec)
        if (need > 0L && need <= SHORT_WAIT_MS) {
            // 短期等待（≤250ms）就等：THS 是 4 QPS，年报/全历史这类"连拉十几个文件"的场景
            // 每次换源比等 250ms 贵得多。超过 250ms 说明本源自顾不暇，直接放弃让上层换源。
            Thread.sleep(need)
            need = SourceScheduler.acquire(spec)
        }
        if (need > 0L) {
            RuntimeLog.event(RuntimeLog.Kind.FALLBACK, "ths:rate", "跳过（限速 ${need}ms）", 0L, 0, false)
            return null
        }
        val started = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", REFERER)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            if (code != 200) {
                SourceScheduler.report(spec, false, msSince(started), "HTTP $code")
                return null
            }
            val bytes = readBody(conn)
            val text = String(bytes, Charsets.UTF_8)
            val ms = msSince(started)
            SourceScheduler.report(spec, true, ms)
            RuntimeLog.event(RuntimeLog.Kind.NET, "ths:" + url.substringAfter("d.10jqka.com.cn/").take(48), "", ms, bytes.size, true)
            text
        } catch (e: Exception) {
            SourceScheduler.report(spec, false, msSince(started), e.javaClass.simpleName)
            RuntimeLog.warn("ths", e)
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readBody(conn: HttpURLConnection): ByteArray {
        val gz = conn.contentEncoding?.contains("gzip", true) == true
        val input = conn.inputStream.let { if (gz) GZIPInputStream(it) else it }
        input.use { inp ->
            val buf = ByteArrayOutputStream(16 * 1024)
            val tmp = ByteArray(8 * 1024)
            while (true) {
                val n = inp.read(tmp)
                if (n <= 0) break
                buf.write(tmp, 0, n)
            }
            return buf.toByteArray()
        }
    }

    private fun msSince(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

    /** 建库用：一只票的"全历史 + 当日分时"一次拉完，返回给上层写本地库。 */
    fun bundleForBackfill(secid: String): Result<Pair<List<com.ceres.data.Bar>, List<TrendPoint>>> {
        val all = allBars(secid, "01")
        if (all is Result.Err) return Result.Err(all.message)
        val tr = trends(secid)
        val bars = (all as Result.Ok).value
        val points = (tr as? Result.Ok)?.value ?: emptyList()
        return Result.Ok(bars to points)
    }

    /** 估算"全市场建库"需要多少请求/字节（给 lead 决定是否值得做）。 */
    fun backfillEstimate(stockCount: Int, avgBytes: Int = 195_201): Pair<Int, Long> =
        stockCount to (stockCount.toLong() * avgBytes)

    /** 把"元"四舍五入到分（THS 的均价是 3 位小数，落库前统一）。 */
    internal fun roundCents(v: Double): Double = (v * 100.0).roundToLong() / 100.0
}
