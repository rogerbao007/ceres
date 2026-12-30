package com.ceres.data.global
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.MarketMode
import com.ceres.data.Quote
import com.ceres.data.SearchHit
import com.ceres.data.TrendPoint
import java.nio.charset.Charset


internal object Gs {

    val GBK: Charset = Charset.forName("GBK")

    const val TENCENT_QUOTE = "http://qt.gtimg.cn"
    const val TENCENT_IFZQ = "https://web.ifzq.gtimg.cn"
    const val TENCENT_SEARCH = "https://smartbox.gtimg.cn"
    const val SINA_HQ = "https://hq.sinajs.cn"
    const val SINA_FUT_JSONP = "https://stock2.finance.sina.com.cn/futures/api/jsonp.php/var%20t="
    const val SINA_US_JSONP = "https://stock.finance.sina.com.cn/usstock/api/jsonp.php/var%20t="

    /** 腾讯港股/美股页面拿它当 Referer；不带也能通，带上更像浏览器。 */
    const val TENCENT_REFERER = "https://gu.qq.com/"

    const val SINA_REFERER = "https://finance.sina.com.cn/"

    // ------------------------------------------------------------- symbol 翻译

    /**
     * secid → 腾讯符号：`116.00700` → `hk00700`、`105.AAPL` → `usAAPL`。
     * 腾讯的美股代码在行情接口里不要 `.OQ` 后缀（带后缀只有 K 线接口认）。
     */
    /**
     * 美股三个指数在东财 secid 里有两套名字（大盘卡 `100.NDX/SPX/DJIA`、市场号 `105.IXIC/INX/DJI`），
     * 而腾讯的代码只有一套（`usIXIC`/`usINX`/`usDJI`）。**`usDJIA` 不是道琼斯指数**
     * ——实测它回的是「道琼斯ETF-Global X」（21.37 美元），张冠李戴比没有更糟（2026-11-23 实测）。
     */
    private val US_INDEX_TENCENT = mapOf(
        "DJIA" to "usDJI", "NDX" to "usIXIC", "SPX" to "usINX",
        "DJI" to "usDJI", "IXIC" to "usIXIC", "INX" to "usINX",
    )

    /**
     * 剥掉交易所后缀：`AAPL.OQ` → `AAPL`、`BABA.N` → `BABA`；没有后缀原样返回。
     *
     * 只认 `.` 后两位字母的形态（`.OQ`/`.N`/`.P`/`.A`…），不碰期货的 `RB0`（没有点）、
     * 也不碰带小数点的非常规代码 —— 剥错比不剥更糟（会变成一个查不到的身份）。
     */
    internal fun stripExchangeSuffix(code: String): String {
        val dot = code.lastIndexOf('.')
        if (dot <= 0) return code
        val tail = code.substring(dot + 1)
        return if (tail.length == 2 && tail.all { it.isLetter() }) code.substring(0, dot) else code
    }

    fun tencentCode(mode: MarketMode, code: String): String? = when (mode) {
        MarketMode.HK -> "hk" + code
        MarketMode.US -> US_INDEX_TENCENT[code.uppercase()] ?: ("us" + code.uppercase())
        else -> null
    }

    /**
     * 东财外盘期货主力代码（`113.rbm`）→ 新浪连续合约（`nf_RB0`）。
     * 两套命名不同：东财是"品种缩写 + m(主力)"，新浪是"品种 + 0(连续)"。
     * 只放实测拿得到价格的（动力煤 `ZC0` 新浪返回空串，已剔除）。
     */
    val FUT_SINA: Map<String, String> = mapOf(
        "rbm" to "RB0", "cum" to "CU0", "aum" to "AU0", "agm" to "AG0",
        "scm" to "SC0", "im" to "I0", "mm" to "M0", "ym" to "Y0",
        "pm" to "P0", "tam" to "TA0", "mam" to "MA0", "cfm" to "CF0",
        "srm" to "SR0", "fgm" to "FG0", "alm" to "AL0",
    )

    /** secid → 新浪符号：`116.00700` → `hk00700`、`105.AAPL` → `gb_aapl`、`113.rbm` → `nf_RB0`。 */
    fun sinaCode(mode: MarketMode, code: String): String? = when (mode) {
        MarketMode.HK -> "hk" + code
        MarketMode.US -> "gb_" + code.lowercase()
        // 期货的 code 可能带着 115 那批的大写（`TAM`），查表前先归一化；
        // 查不到时才退回"原样大写"（那是新浪自己的 `nf_XX` 命名，与东财市场号无关）。
        MarketMode.FUT -> "nf_" + (FUT_SINA[code.lowercase()] ?: code.uppercase())
        else -> null
    }

    /** 新浪连续合约（`RB0`）→ 东财代码（`rbm`）：搜索结果与自选统一回填东财 secid。 */
    fun futSinaToEm(sina: String): String? =
        FUT_SINA.entries.firstOrNull { it.value.equals(sina, ignoreCase = true) }?.key

    // ------------------------------------------------------------------ URL

    fun tencentQuoteUrl(codes: List<String>): String = "$TENCENT_QUOTE/q=" + codes.joinToString(",")

    fun sinaQuoteUrl(codes: List<String>): String = "$SINA_HQ/list=" + codes.joinToString(",")

    /** 日/周/月 K：`param=hk00700,day,,,60`。返回 6 列（无成交额）。 */
    /**
     * 腾讯 K 线。**港股必须走 `hkfqkline`**：
     * `appstock/app/fqkline/get?param=hk00700,...` 直接回 **HTTP 501 Not Implemented**，
     * `kline/kline?param=hk00700,day,,,32` 与 `fqkline` 一样不是给港股的路径。
     * 实测（2026-11-23）：`appstock/app/hkfqkline/get?param=hk00700,day,,,32,qfq` → 200 / 5654B，
     * `data.hk00700.qfqday` 32 根，首根 2026-10-07、末根 2026-11-20。
     * A 股/美股仍走 `fqkline`（美股另有 `usBars` 走交易所后缀，见 `usBars`）。
     */
    fun ifzqKlineUrl(code: String, period: String, limit: Int): String =
        if (code.startsWith("hk")) {
            "$TENCENT_IFZQ/appstock/app/hkfqkline/get?param=$code,$period,,,$limit,qfq"
        } else {
            "$TENCENT_IFZQ/appstock/app/fqkline/get?param=$code,$period,,,$limit,qfq"
        }


    fun ifzqMinuteUrl(code: String): String = "$TENCENT_IFZQ/appstock/app/minute/query?code=$code"

    /**
     * 新浪港股分时（港股分时第二腿）：`https://quotes.sina.cn/hk/api/openapi.php/HK_MinlineService.getMinline`。
     *
     * `day=1` 当天、`day=5` 最近五日；`symbol` 是**裸 5 位码**（`00700`，不带 `hk` 前缀）。
     */
    fun ifzqSinaHkMinuteUrl(code: String, day: Int = 1): String =
        "https://quotes.sina.cn/hk/api/openapi.php/HK_MinlineService.getMinline" +
            "?symbol=$code&type=1&day=" + day.coerceIn(1, 5)

    /**
     * 解析新浪港股分时。
     *
     * 形状：`result.data` 是**按天分组的数组**，每天又是一个点数组；**只有当天第一点**带
     * `date`（`2026-11-24`）与 `prevclose`（`344.00000`），其余点只有 `m/price/volume/avg_p`。
     *
     * 三个与腾讯那条腿的差别，别混：
     * 1. `volume` 是**当分钟股数**（腾讯是累计量），这里 /100 折成手即可，**不要差分**；
     * 2. `avg_p` 是源直接给的累计均价（腾讯要 `累计额/累计量` 自己反推）；
     * 3. `m` 是 `09:30:00`（带秒），我们统一成 `09:30`。
     */
    fun parseSinaHkMinute(
        root: JsonValue?,
        days: Int,
        lotDiv: Double = 100.0,
        expectDate: String? = null,
    ): List<TrendPoint> {
        val groups = root?.path("result", "data")?.asArray() ?: return emptyList()
        // 1) 先按"天"拆开，**每组取它自己的 `date`**（源只在首行给 date）。
        //    这一步是 2026-11-26 自查补的：原来是把所有组拍平成一个序列，`day=5` 的响应
        //    （实测 5 组 × 332 行）会被拼成"一天 1660 点"，昨天整段混进今天。
        class Day(val date: String, val rows: List<JsonValue>)
        val byDay = ArrayList<Day>(groups.size)
        for (g in groups) {
            val rows = g.asArray() ?: continue
            val date = rows.firstOrNull()?.let { r -> (r as? JsonValue.Obj)?.str("date") }?.take(10).orEmpty()
            byDay.add(Day(date, rows))
        }
        // 2) 给了 expectDate（调用方按市场时区算的"今天"）就必须**逐日核对**：
        //    对不上的整天丢掉 —— 键带了 date 而值不校验，正是"昨天当今天"那一类事故。
        val days0 = byDay.filter { expectDate == null || it.date == expectDate }
        if (days0.isEmpty()) return emptyList()
        val keep = if (days <= 1) days0.takeLast(1) else days0.takeLast(days.coerceAtLeast(1))
        val out = ArrayList<TrendPoint>(400 * keep.size)
        for (day in keep) {
            var firstOfDay = true
            // `day` 这个局部名同时是 Day 对象（带 .date）——首点带完整日期，供界面标"这是哪一场"。
            for (r in day.rows) {
                val o = r as? JsonValue.Obj ?: continue
                val m = o.str("m").trim()
                if (m.length < 5) continue
                val price = o.num("price")
                if (price <= 0.0) continue
                val vol = o.num("volume") / lotDiv
                val avg = o.num("avg_p").let { if (it > 0.0) it else price }
                // 昨收只在**当天首点**给（其余行没有这个键）；不给每个点都填，见 `TrendPoint.prevClose` 的 KDoc
                val prev = if (firstOfDay) o.num("prevclose").takeIf { it > 0.0 } else null
                // `day.date` 是这一整组的交易日（源只在每组首行给）：首点带上，供界面写"这是哪一场"。
                val dayKey = if (firstOfDay) day.date else ""
                firstOfDay = false
                out.add(
                    TrendPoint(
                        time = m.substring(0, 5), price = price, avg = avg, volume = vol, prevClose = prev,
                        day = dayKey,
                    ),
                )
            }
        }
        return out
    }


    fun ifzqDayQueryUrl(code: String, days: Int): String =
        "$TENCENT_IFZQ/appstock/app/day/query?code=$code&days=$days"

    /** 美股 K：type=1 分钟、type=5 五分钟（新浪一次给最近 5 个交易日）。 */
    fun sinaUsMinKUrl(code: String, type: Int): String =
        "${SINA_US_JSONP}/US_MinKService.getMinK?symbol=${code.uppercase()}&type=$type"

    /** 期货分时（1 分钟 OHLC，给最近 3 个交易日左右）。 */
    fun sinaFutMinuteUrl(code: String): String =
        "${SINA_FUT_JSONP}/InnerFuturesNewService.getFewMinLine?symbol=" +
            (FUT_SINA[code.lowercase()] ?: code.uppercase()) + "&type=1"

    /** 期货日 K：从上市日一路给到今天，调用方自己截最后 N 根。 */
    fun sinaFutDailyUrl(code: String): String =
        "${SINA_FUT_JSONP}/InnerFuturesNewService.getDailyKLine?symbol=" +
            (FUT_SINA[code.lowercase()] ?: code.uppercase())

    /** 走腾讯 ifzq 的备用主机池（主域名会被 WAF 501，见 Tencent.IFZQ_HOSTS）。 */
    fun ifzq(url: String): String? = com.ceres.data.eastmoney.Tencent.ifzqGet(url)

    fun smartboxUrl(keyword: String): String = "$TENCENT_SEARCH/s3/?q=" + urlEncode(keyword) + "&t=all"

    private fun urlEncode(s: String): String = try {
        java.net.URLEncoder.encode(s, "UTF-8")
    } catch (t: Throwable) {
        s
    }

    // -------------------------------------------------------------- 解析：行情

    /**
     * 腾讯 `v_hk00700="100~腾讯控股~00700~344.000~…"` → Quote。
     *
     * 字段（实测，港股/美股同一套布局）：1 名称、2 代码、3 现价、4 昨收、5 开盘、6 成交量(股)、
     * 30 时间、31 涨跌、32 涨跌幅、33 最高、34 最低、37 成交额(本币元)、39 市盈率、
     * 43 振幅%、44 总市值(亿)、45 流通市值(亿)。
     *
     * 单位陷阱：腾讯港股/美股的成交量是**股**，而 A 股口径是**手**，这里统一 /100 折成手，
     * 否则自选页的成交量会比 A 股大两个数量级。
     */
    fun parseTencentQuotes(body: String?, mode: MarketMode): List<Quote> {
        if (body.isNullOrBlank()) return emptyList()
        val out = ArrayList<Quote>()
        for (line in body.split(';', '\n')) {
            val q1 = line.indexOf("=\"")
            if (q1 < 0) continue
            val payload = line.substring(q1 + 2).trimEnd('"')
            if (payload.isEmpty()) continue
            val f = payload.split('~')
            if (f.size < 38) continue
            // 第 3 段是**带交易所后缀**的代码：美股 `AAPL.OQ`（纳斯达克）/ `BABA.N`（纽交所）、
            // 港股 `00700`（裸）、期货 `RB0`（连续合约）。后缀只有腾讯的 K 线接口需要
            // （见 [tencentCode] 的注释），行情接口与我们的契约都不认它。
            //
            // 2026-12-04 修：原样塞进 `Quote.code` 会污染契约 —— `secid = MarketMode.secidOf(mode, "AAPL.OQ")`
            // 变成 `105.AAPL.OQ`，与请求的 `105.AAPL` 对不上（`rebind` 靠剥后缀才能查回来，
            // 但任何一个不走 rebind 的路径——缓存键、骨架键、逐只补齐——都会错）。
            // 期货的 `RB0` 不动：那是新浪的连续合约代码，逆表在 [GlobalRepository] 侧。
            val code = stripExchangeSuffix(f[2].trim())
            if (code.isEmpty()) continue
            out.add(
                quoteOf(
                    mode = mode,
                    code = code,
                    name = f[1].trim(),
                    price = f[3].d(),
                    prevClose = f[4].d(),
                    open = f[5].d(),
                    high = f[33].d(),
                    low = f[34].d(),
                    volumeShares = f[6].d(),
                    amount = f[37].d(),
                    pct = f.getOrNull(32)?.d() ?: 0.0,
                    pe = f.getOrNull(39)?.d() ?: 0.0,
                    // 振幅：统一用 (high-low)/prevClose 自己算；源 f43 只是对拍值（见 NameFallback 同批改动）
                    amplitude = run {
                        val amp = com.ceres.data.units.Units.amplitudePct(
                            f[33].d(), f[34].d(), f[4].d(),
                        )
                        if (amp > 0.0) amp else (f.getOrNull(43)?.d() ?: 0.0)
                    },
                    marketCapYi = f.getOrNull(44)?.d() ?: 0.0,
                    turnover = 0.0,
                    // 52 周高低：港美腾讯行第 48/49 段（实测 hk00700 633.700/333.000、
                    // usAAPL 360.83/242.57；A 股是另两个下标 47/48，见 EastmoneyEndpoints）
                    // 负值（部分标的给 -1）一律归 0，否则 UI 会显示"52 周最低 −1"
                    weekHigh52 = (f.getOrNull(48)?.d() ?: 0.0).coerceAtLeast(0.0),
                    weekLow52 = (f.getOrNull(49)?.d() ?: 0.0).coerceAtLeast(0.0),
                )
            )
        }
        return out.distinctBy { it.secid }
    }

    /**
     * 新浪兜底。
     *
     * - 港股 `hk00700`：0 英文名、1 中文名、2 开盘、3 昨收、4 最高、5 最低、6 最新、7 涨跌、
     *   8 涨跌幅、11 成交额、12 成交量(股)。
     * - 美股 `gb_aapl`：0 名称、1 最新、2 涨跌幅、3 时间(北京)、4 涨跌、5 开盘、6 最高、7 最低、
     *   10 成交量(股)、12 总市值(本币元)、14 市盈率；昨收 = 最新 − 涨跌。
     * - 期货 `nf_RB0`：0 名称、2 开盘、3 最高、4 最低、8 最新、10 昨结算、13 持仓、
     *   14 成交量(手)、17 日期。**涨跌幅按昨结算算**（新浪的"昨收"字段恒为 0）。
     */
    fun parseSinaQuotes(body: String?, mode: MarketMode): List<Quote> {
        if (body.isNullOrBlank()) return emptyList()
        val out = ArrayList<Quote>()
        for (line in body.split('\n')) {
            val q1 = line.indexOf("=\"")
            if (q1 < 0) continue
            // B-FMT-02 附带（探针抓到的真红）：新浪一行是 `var hq_str_x="a,b,…,z";`，
            // 行尾是 `";` 两个字符 —— 原来只 `trimEnd('"')`，`;` 留在最后一个字段里，
            // 于是 HK 的 weekLow52（第 16 段）、US 的 pe（第 14 段）永远解析成 0。
            // 这里把行尾的引号/分号/空白一起去掉，再拆字段。
            val payload = line.substring(q1 + 2).trimEnd(';', '"', ' ', '\r')
            if (payload.isEmpty()) continue
            val f = payload.split(',')
            when (mode) {
                MarketMode.HK -> {
                    if (f.size < 13) continue
                    val code = line.substringAfter("hq_str_hk").substringBefore('=')
                    out.add(
                        quoteOf(
                            mode, code, f[1].ifBlank { f[0] },
                            price = f[6].d(), prevClose = f[3].d(), open = f[2].d(),
                            high = f[4].d(), low = f[5].d(), volumeShares = f[12].d(),
                            amount = f[11].d(), pct = f[8].d(), pe = 0.0, amplitude = 0.0,
                            marketCapYi = 0.0, turnover = 0.0,
                            // `rt_hk` 第 15/16 段就是 52 周高/低（实测 00700 = 631.641 / 333.000）。
                            // 新浪这条腿是腾讯挂掉时的兜底，**兜底也得有这两格**，否则同一只票
                            // 换个腿 52 周区间就从"有数"变成"源没给"。
                            weekHigh52 = (f.getOrNull(15)?.d() ?: 0.0).coerceAtLeast(0.0),
                            weekLow52 = (f.getOrNull(16)?.d() ?: 0.0).coerceAtLeast(0.0),
                        )
                    )
                }
                MarketMode.US -> {
                    if (f.size < 11) continue
                    val code = line.substringAfter("hq_str_gb_").substringBefore('=').uppercase()
                    val price = f[1].d()
                    val chg = f.getOrNull(4)?.d() ?: 0.0
                    out.add(
                        quoteOf(
                            mode, code, f[0],
                            price = price, prevClose = price - chg, open = f.getOrNull(5)?.d() ?: price,
                            high = f.getOrNull(6)?.d() ?: price, low = f.getOrNull(7)?.d() ?: price,
                            volumeShares = f[10].d(), amount = 0.0, pct = f[2].d(),
                            pe = f.getOrNull(14)?.d() ?: 0.0, amplitude = 0.0,
                            marketCapYi = (f.getOrNull(12)?.d() ?: 0.0) / 1e8, turnover = 0.0,
                            // `gb_` 第 8/9 段 = 52 周高/低（实测 AAPL = 360.83 / 242.35）
                            weekHigh52 = (f.getOrNull(8)?.d() ?: 0.0).coerceAtLeast(0.0),
                            weekLow52 = (f.getOrNull(9)?.d() ?: 0.0).coerceAtLeast(0.0),
                        )
                    )
                }
                MarketMode.FUT -> {
                    if (f.size < 15) continue
                    val code = line.substringAfter("hq_str_nf_").substringBefore('=').uppercase()
                    val price = f[8].d()
                    val prevSettle = f[10].d()
                    val pct = if (prevSettle > 0) (price - prevSettle) / prevSettle * 100.0 else 0.0
                    out.add(
                        quoteOf(
                            mode, code, f[0].trim(),
                            price = price, prevClose = prevSettle, open = f[2].d(),
                            // 第 14 段是**手**，不是股：乘 100 再声明 `volumeUnit = HANDS`

                            // 港美那两条腿第 10/12 段确实是"股"，乘不乘的对错由各自那行决定，不能共用一个乘数。
                            high = f[3].d(), low = f[4].d(), volumeShares = f[14].d(),
                            amount = 0.0, pct = pct, pe = 0.0, amplitude = 0.0,
                            marketCapYi = 0.0, turnover = 0.0,
                            // 期货专属两列（2026-11-26）：第 14 段=持仓量(手)、第 10 段=当日结算价。
                            // 股票/港美恒 0（"该源没有这个字段"），不要当"持仓为 0"。
                            openInterest = f.getOrNull(13)?.d() ?: 0.0,
                            settle = f.getOrNull(9)?.d() ?: 0.0,
                        )
                    )
                }
                MarketMode.CN -> Unit
            }
        }
        return out.distinctBy { it.secid }
    }

    private fun quoteOf(
        mode: MarketMode,
        code: String,
        name: String,
        price: Double,
        openInterest: Double = 0.0,
        settle: Double = 0.0,
        weekHigh52: Double = 0.0,
        weekLow52: Double = 0.0,
        prevClose: Double,
        open: Double,
        high: Double,
        low: Double,
        volumeShares: Double,
        amount: Double,
        pct: Double,
        pe: Double,
        amplitude: Double,
        marketCapYi: Double,
        turnover: Double,
    ): Quote {
        // 振幅口径统一为我们自己算（`(high-low)/prevClose`）：腾讯 f43 与它对拍差 <0.01pp 才算同源，
        // 对拍由 `AmplitudeNameProbe` 负责。f43 只在算不出来时兜底，**不做事实来源**——

        val amp = com.ceres.data.units.Units.amplitudePct(high, low, prevClose)
        val ampOut = if (amp > 0.0) amp else amplitude
        // B-FMT-02（2026-12-23）：港美/期货腿**没有**这些列（`quoteOf` 自己就知道：pb/floatCap/
        // limitUp/limitDown 恒 0，pe/marketCap/turnover/amplitude/amount 视市场缺席），
        // 以前一律留 0，换腿后同一个无线表把"源没给"画成"确实是 0"（换腿静默归零）。
        // 这里按"入参就是 0（没给）"如实记进 partialFields；有值的不记。UI/统计据此画 `—`。
        val partial = LinkedHashSet<String>(12)
        if (volumeShares <= 0.0) partial += com.ceres.data.Quote.FIELD_VOLUME
        if (amount <= 0.0) partial += com.ceres.data.Quote.FIELD_AMOUNT
        if (pe <= 0.0) partial += com.ceres.data.Quote.FIELD_PE
        partial += com.ceres.data.Quote.FIELD_PB
        if (marketCapYi <= 0.0) partial += com.ceres.data.Quote.FIELD_MARKET_CAP
        partial += com.ceres.data.Quote.FIELD_FLOAT_CAP
        if (turnover <= 0.0) partial += com.ceres.data.Quote.FIELD_TURNOVER
        if (ampOut <= 0.0) partial += com.ceres.data.Quote.FIELD_AMPLITUDE
        partial += com.ceres.data.Quote.FIELD_LIMIT_UP
        partial += com.ceres.data.Quote.FIELD_LIMIT_DOWN
        if (mode == MarketMode.FUT && openInterest <= 0.0) partial += com.ceres.data.Quote.FIELD_OPEN_INTEREST
        if (mode == MarketMode.FUT && settle <= 0.0) partial += com.ceres.data.Quote.FIELD_SETTLE
        if (weekHigh52 <= 0.0) partial += com.ceres.data.Quote.FIELD_WEEK_HIGH_52
        if (weekLow52 <= 0.0) partial += com.ceres.data.Quote.FIELD_WEEK_LOW_52
        return Quote(
        secid = MarketMode.secidOf(mode, code),
        code = code,
        // 名称回退链见 `NameFallback`（永不以 secid 当名字）
        name = NameFallback.resolve(MarketMode.secidOf(mode, code), name),
        price = price,
        prevClose = prevClose,
        open = if (open > 0) open else price,
        high = if (high > 0) high else price,
        low = if (low > 0) low else price,
        // 港美成交量**就是股**：源给股、契约也声明 SHARES，UI 自己格式化（B1）
        volume = volumeShares,
        amount = amount,
        turnover = turnover,
        pe = pe,
        pb = 0.0,
        marketCap = marketCapYi * 1e8,
        floatCap = 0.0,
        amplitude = ampOut,
        limitUp = 0.0,
        limitDown = 0.0,
        suspended = com.ceres.data.Tradeless.ofSessionAware(price, prevClose, volumeShares, amount),
        // 期货专属（股票/港美恒 0 = "源没给"）：持仓量与当日结算价，期货详情页直接用
        openInterest = openInterest,
        settle = settle,
        weekHigh52 = weekHigh52,
        weekLow52 = weekLow52,
        // 港美成交量是"股"，但期货的"手"语义不同（1 手 = 交易所乘数），
        // 这里沿用 SHARES 只是为了不让 UI 去 ÷100；期货的量本来就不显示成"手/股"。
        volumeUnit = if (mode == MarketMode.FUT) com.ceres.data.VolumeUnit.HANDS
        else com.ceres.data.VolumeUnit.SHARES,
        partialFields = partial,
    )
    }

    // ---------------------------------------------------------------- 解析：K 线

    /**
     * 腾讯 ifzq 日/周/月 K：`data.<code>.<period> = [[date, open, close, high, low, volume(股)], …]`。
     * **注意第 3 列是收盘、不是最高**（跟东财 klines 的 open,close,high,low 同序，但跟 A 股
     * 腾讯 fqkline 一样容易看错）。
     *
     * 第 5 列就是**股**，**不再 ÷100 折手**（B11 之后就这样；旧实现在这里折过手，那段历史
     * 留在 `GlobalRepository.barsCacheKey()` 的注释里——旧缓存因此有"手口径歧义行"，靠换版本键隔离）。
     */
    fun parseIfzqBars(root: JsonValue?, code: String, period: String): List<Bar> {
        val data = root?.path("data", code) ?: return emptyList()
        val rows = data.child(period)?.asArray() ?: data.child("qfq$period")?.asArray() ?: return emptyList()
        return rows.mapNotNull { r ->
            val p = r.asArray().map { it.asStringOrNull() ?: "" }
            if (p.size < 6) return@mapNotNull null
            Bar(
                date = p[0],
                open = p[1].d(),
                close = p[2].d(),
                high = p[3].d(),
                low = p[4].d(),
                // B11：`ifzq` 的 K 线腿**只服务港美**（`hkfqkline` / `us*.OQ`），第 5 列就是**股**。
                // 以前在这里 ÷100 折成手、又没有单位字段，UI 只能写"手"——等于把 2359 万股说成 23.59 万手。
                volume = p[5].d(),
                amount = 0.0,
                volumeUnit = com.ceres.data.VolumeUnit.SHARES,
            )
        }
    }


    fun parseIfzqMinute(root: JsonValue?, code: String, lotDiv: Double = 100.0): List<TrendPoint> {
        val rows = root?.path("data", code, "data", "data")?.asArray() ?: return emptyList()
        val date = root?.path("data", code, "data", "date")?.asStringOrNull()?.takeIf { it.isNotBlank() }
        return minuteRows(rows, defaultDate = date, lotDiv = lotDiv)
    }


    fun parseIfzqDayMinutes(root: JsonValue?, code: String, lotDiv: Double = 100.0): List<TrendPoint> {
        val days = root?.path("data", code, "data")?.asArray() ?: return emptyList()
        val out = ArrayList<TrendPoint>()
        for (d in days) {
            val date = d.child("date")?.asStringOrNull() ?: continue
            val rows = d.child("data")?.asArray() ?: continue
            out.addAll(minuteRows(rows, defaultDate = date, lotDiv = lotDiv))
        }
        return out
    }

    /**
     * 分钟行 → TrendPoint。行内可能是"累计量+累计额"（腾讯），这里按累计差分成每分钟量，
     * 均价用 累计额/累计量 反推——腾讯给的均价与这个值一致（实测 0931 累计额/累计量 = 1454.032
     * 正好等于它自带的 avg 字段）。
     */
    private fun minuteRows(rows: List<JsonValue>, defaultDate: String?, lotDiv: Double): List<TrendPoint> {
        val out = ArrayList<TrendPoint>(rows.size)
        var prevVol = 0.0
        var prevAmt = 0.0
        for (r in rows) {
            val line = r.asStringOrNull()?.trim() ?: continue
            val p = line.split(' ').filter { it.isNotEmpty() }
            if (p.size < 4) continue
            val hm = p[0]
            if (hm.length < 4) continue
            val price = p[1].d()
            if (price <= 0.0) continue
            val cumVol = p[2].d()
            val cumAmt = p[3].d()
            val vol = if (cumVol - prevVol > 0) cumVol - prevVol else 0.0
            val amt = if (cumAmt - prevAmt > 0) cumAmt - prevAmt else 0.0
            prevVol = cumVol
            prevAmt = cumAmt
            val avg = if (cumVol > 0) cumAmt / cumVol else price
            val time = if (defaultDate != null) fmtDate(defaultDate) + " " + hm.substring(0, 2) + ":" + hm.substring(2, 4)
            else hm.substring(0, 2) + ":" + hm.substring(2, 4)
            out.add(
                TrendPoint(
                    time = time, price = price, avg = avg, volume = vol / lotDiv,
                    // 腾讯 `minute/query` 的 `date` 字段常常是空串（实测 2026-12-04 `"date":""`），
                    // 此时日期未知 → 留空串，界面按"未知"处理，不许猜成今天。
                    day = defaultDate?.let { fullDate(it) }.orEmpty(),
                ),
            )
        }
        return out
    }

    /**
     * 新浪 JSONP 里的行数组：`[{d,o,h,l,c,v,a}, …]`（美股 5 分钟 / 期货 1 分钟）。
     * `d` 是 `"2026-11-03 15:20:00"`（美股）或 `"2026-11-18 09:13:00"`（期货）。
     */
    fun parseSinaRows(body: String?): List<JsonValue> {
        if (body.isNullOrBlank()) return emptyList()
        val start = body.indexOf('[')
        val end = body.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val root = Json.tryParse(body.substring(start, end + 1)) ?: return emptyList()
        return root.asArray()
    }

    /**
     * 新浪 `hf_*` 行 → `Bar`。
     *
     * `v` 的单位随市场（美股按股、内盘期货按手），所以**单位必须由调用方声明**并随结果带出去：
     * 以前这条腿只做 `/lotDiv` 不写单位，`Bar.volumeUnit` 缺省 `HANDS`，于是美股分时量被当手显示，
     * 差 100 倍（与 B11 同类）。期货行里没有成交额（`p` 是持仓量，别当额用）。
     */
    fun sinaRowsToBars(
        rows: List<JsonValue>,
        lotDiv: Double,
        hasAmount: Boolean,
        volumeUnit: com.ceres.data.VolumeUnit = com.ceres.data.VolumeUnit.HANDS,
    ): List<Bar> = rows.mapNotNull { r ->
        val d = r.child("d")?.asStringOrNull() ?: return@mapNotNull null
        val c = r.child("c")?.asStringOrNull()?.d() ?: return@mapNotNull null
        Bar(
            date = d,
            open = r.child("o")?.asStringOrNull()?.d() ?: c,
            close = c,
            high = r.child("h")?.asStringOrNull()?.d() ?: c,
            low = r.child("l")?.asStringOrNull()?.d() ?: c,
            volume = (r.child("v")?.asStringOrNull()?.d() ?: 0.0) / lotDiv,
            amount = if (hasAmount) r.child("a")?.asStringOrNull()?.d() ?: 0.0 else 0.0,
            volumeUnit = volumeUnit,
        )
    }

    /**
     * 把 1/5 分钟 K 线摊成分时：同一个点上 price=close，volume=当根量，
     * avg 用累计额/累计量算（没有额时退化成价格均价，charts 照样能画）。
     *
     * [days] > 1 时按日期截最后几天，并把时间写成 `MM-dd HH:mm`——chart 的真实换天刻度靠它；
     * 单日仍然给 `HH:mm`，跟 A 股口径一致。
     */
    /**
     * 期货分时：取**最近一场**，按"连续段"而不是按日历日期。
     *
     * 事故（2026-12-05 实测）：`113.cum`（沪铜）直连拿到 1023 根、按日期分组是
     * `12-02(39) / 12-03(465) / 12-04(458) / 12-05(60) / 12-07(1)` ——
     * 最后一组是**新浪把周五夜盘的尾巴标成了下周一 00:00 的单根**。
     * 而 [barsToTrends] 的 days<=1 规则是"取最后一个日期"，于是整段分时只剩 **1 个点**，
     * 界面画出个空图；同一时刻 `113.rbm`（螺纹）末组是 12-04 的 339 根，看着正常 ——
     * 所以这个 bug 只在"末组很稀"的品种上暴露，靠肉眼看不出规律。
     *
     * 规则：先丢掉"时间在未来"的孤立点（上面那根 12-07 00:00），再从末尾往前把间隔
     * ≤ [FUT_GAP_MIN] 分钟的 bar 串成一场。跨午夜（21:00→次日 02:30）本来就是一场，
     * 按日期切会把一场劈成两半。
     */
    fun futuresSessionTrends(bars: List<Bar>, days: Int): List<TrendPoint> {
        if (bars.isEmpty()) return emptyList()
        val sorted = bars.sortedBy { it.date }
        if (days > 1) return barsToTrends(sorted, days, dated = true)
        // ① 丢掉未来点（源把跨周末夜盘的尾巴标成下周一）
        val nowMs = System.currentTimeMillis()
        val notFuture = sorted.filter { runCatching { parseBarTime(it.date) }.getOrNull()?.let { t -> t <= nowMs + 5 * 60_000L } ?: true }
        if (notFuture.isEmpty()) return emptyList()
        // ② 从末尾往前串成一个连续段
        var start = notFuture.lastIndex
        while (start > 0) {
            val prev = runCatching { parseBarTime(notFuture[start - 1].date) }.getOrNull() ?: break
            val cur = runCatching { parseBarTime(notFuture[start].date) }.getOrNull() ?: break
            if (cur - prev > FUT_GAP_MIN * 60_000L) break
            start--
        }
        // ②b 丢掉"末尾孤零零的夜盘尾巴标记"（2026-12-07 凌晨实测）：
        // 周一 02:2x（周日夜里没有夜盘）时新浪给的末段是**孤立一根** `2026-12-07 00:00`
        // （成交量 31 手，是占位快照），它与上一场（周五夜盘 12-04 21:00–12-05 01:00）相隔
        // 47 小时，按 [FUT_GAP_MIN] 断开成单独一段。就这样交出去的话，days<=1 的"取最后日期"
        // 会把整段分时降成这 1 个点。
        // 判据：末段只有 ≤1 点、时刻落在夜盘尾（00:00–02:30）、且前面还有别的段 → 丢弃，回落到上一段。
        val tailMark = notFuture.subList(start, notFuture.size)
        val isLoneTailMark = tailMark.size <= 1 && start > 0 && run {
            val t = tailMark.firstOrNull()?.date?.take(19)?.substringAfter(' ') ?: return@run false
            val hh = t.substringBefore(':').toIntOrNull() ?: return@run false
            hh < 9
        }
        if (isLoneTailMark) {
            var s2 = start - 1
            while (s2 > 0) {
                val prev = runCatching { parseBarTime(notFuture[s2 - 1].date) }.getOrNull() ?: break
                val cur = runCatching { parseBarTime(notFuture[s2].date) }.getOrNull() ?: break
                if (cur - prev > FUT_GAP_MIN * 60_000L) break
                s2--
            }
            start = s2
        }
        val window = notFuture.subList(start, notFuture.size)
        // ③ 交给老函数做累积量与首点日期（days<=1 时它只取一个日期，这里先归一成同一场）。
        //
        // **日期要归一成"这场属于哪个交易日"，不是"这场开始于哪个日历日"**：
        // 21:00 开的夜盘归下一个交易日（周五夜盘归下周一）。原来这里统一取
        // `window.first().date.take(10)`，于是周五夜盘的 day 印成 12-04，而行情钟算出的"本场"

        val firstBar = window.first()
        val firstDay = firstBar.date.take(10)
        val firstHh = firstBar.date.take(19).substringAfter(' ').substringBefore(':').toIntOrNull() ?: -1
        val ownerDay = if (firstHh >= 21) {
            runCatching { com.ceres.data.clock.MarketClock.nextTradeDay(firstDay) }.getOrDefault(firstDay)
        } else {
            firstDay
        }
        val fake = window.map { b -> if (b.date.length >= 19) b.copy(date = ownerDay + b.date.substring(10)) else b }
        return barsToTrends(fake, 1, dated = false)
    }

    private fun parseBarTime(d: String): Long? {
        if (d.length < 16) return null
        return runCatching {
            val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            f.parse(d.substring(0, 16))?.time
        }.getOrNull()
    }

    /** 同一场内的相邻分钟允许的最大空档（期货夜盘 21:00–02:30 中间不停；横跨收盘才会超过）。 */
    private const val FUT_GAP_MIN = 45L

    /**
     * K 线 → 分时点。
     *
     * [lotDiv] = "1 手等于多少个 [Bar.volume] 单位"，决定均价 `累计额/累计量` 的分母：
     *  · A 股/港股腿（通达信、腾讯）的 `volume` 是**手** → 100；
     *  · **新浪美股**的 `volume` 已经是**股** → 1（R4 D-10：以前一律 ×100，美股均价线整条差 100 倍，
     *    图上表现为均价线贴在 0 附近/完全不走）。
     */
    fun barsToTrends(bars: List<Bar>, days: Int, dated: Boolean, lotDiv: Double = 100.0): List<TrendPoint> {
        if (bars.isEmpty()) return emptyList()
        val byDate = bars.groupBy { it.date.take(10) }.toSortedMap()
        val keep = if (days <= 1) byDate.keys.toList().takeLast(1) else byDate.keys.toList().takeLast(days)
        var cumVol = 0.0
        var cumAmt = 0.0
        val out = ArrayList<TrendPoint>()
        for (d in keep) {
            val rows = byDate[d] ?: continue
            // 每个交易日的首点带完整日期（判据字段，见 `TrendPoint.day`）：只用首点带，
            // 语义与 `prevClose` 一致——"这一份属于哪一场"是整段的属性，不该每个点重复一遍。
            var firstOfDay = true
            for (b in rows) {
                cumVol += b.volume
                cumAmt += if (b.amount > 0) b.amount else b.close * b.volume * 100.0
                val hm = if (b.date.length >= 16) b.date.substring(11, 16) else ""
                val avg = if (cumVol > 0) cumAmt / (cumVol * lotDiv) else b.close
                val time = if (dated) fmtDate(d.replace("-", "")) + " " + hm else hm
                out.add(
                    TrendPoint(
                        time = time, price = b.close, avg = if (avg > 0) avg else b.close, volume = b.volume,
                        day = if (firstOfDay) d.take(10) else "",
                    ),
                )
                firstOfDay = false
            }
        }
        return out
    }

    // ---------------------------------------------------------------- 解析：搜索

    /**
     * 腾讯 smartbox：`v_hint="hk~00700~\u817e\u8baf\u63a7\u80a1~txkg~GP^us~aapl.oq~Apple~apple~GP^…"`。
     * 只保留指定市场的条目（港股只给 hk、美股只给 us），中文名是 `\uXXXX` 转义，必须还原。
     */
    fun parseSmartbox(body: String?, mode: MarketMode): List<SearchHit> {
        if (body.isNullOrBlank()) return emptyList()
        val start = body.indexOf('"')
        val end = body.lastIndexOf('"')
        if (start < 0 || end <= start) return emptyList()
        val want = when (mode) {
            MarketMode.HK -> "hk"
            MarketMode.US -> "us"
            else -> return emptyList()
        }
        val out = ArrayList<SearchHit>()
        for (entry in body.substring(start + 1, end).split('^')) {
            val f = entry.split('~')
            if (f.size < 4 || f[0] != want) continue
            val code = f[1]
            val name = unescape(f[2])
            val secid = MarketMode.secidOf(mode, if (mode == MarketMode.US) code.substringBefore('.').uppercase() else code)
            out.add(
                SearchHit(
                    secid = secid,
                    code = MarketMode.bareCode(secid),
                    name = name,
                    market = mode.label,
                    pinyin = f.getOrNull(3) ?: "",
                )
            )
        }
        return out.distinctBy { it.secid }
    }

    /** `\u817e\u8baf` → `腾讯`。smartbox 把非 ASCII 全转义了，不还原就是一堆反斜杠。 */
    fun unescape(s: String): String {
        if (!s.contains("\\u")) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 5 < s.length && s[i + 1] == 'u') {
                val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                if (code == null) {
                    sb.append(c); i++
                } else {
                    sb.append(code.toChar()); i += 6
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- 期货品种表

    /**
     * 期货品种表：**东财代码**（`rbm`）+ 中文名。搜索结果与自选都用东财口径（`113.rbm`），
     * 拉数据时再翻成新浪的 `nf_RB0`。只列 [FUT_SINA] 里有的品种，保证"能搜到 = 能取到价"。
     */
    val FUT_CONTRACTS: List<Pair<String, String>> = listOf(
        "rbm" to "螺纹钢", "cum" to "沪铜", "aum" to "沪金", "agm" to "沪银",
        "scm" to "原油", "im" to "铁矿石", "mm" to "豆粕", "ym" to "豆油",
        "pm" to "棕榈油", "tam" to "PTA", "mam" to "甲醇", "cfm" to "棉花",
        "srm" to "白糖", "fgm" to "玻璃", "alm" to "沪铝",
    )

    /**
     * 品种代码 → **它在东财哪个市场号下**。查不到就用 [FUT_HOME_MARKET]。
     *
     * 为什么需要这张表：东财把国内期货摊在五个市场号里，**同一个品种换号就取不到**
     * （2026-11-28 实测：`142.scm` 回"原油主连"，`113.scm` 回 `rc:100 data:null`）。
     * 而 secid 是缓存的键、是自选里存的字符串、是资讯请求的参数 —— 拼错号的后果分别是
     * "每次都 miss"、"存进去就永远没有行情"、"资讯整块空"，三个症状都不像"号写错了"。
     *
     * 逐个实测（`push2/api/qt/stock/get` 的 `f58` 返回中文名才算认）：
     * - 113 上期/大商/郑商主力：rbm 螺纹钢、cum 沪铜、aum 沪金、agm 沪银、alm 沪铝、
     *   znm 沪锌、nim 沪镍、snm 沪锡、pbm 沪铅、bum 沥青、hcm 热卷、rum 橡胶
     * - 114 大商所：im 铁矿石、mm 豆粕、ym 豆油、pm 棕榈油、jmm 焦煤、cm 玉米、vm PVC、lm 聚乙烯
     * - 115 郑商所：TAM PTA、MAM 甲醇、CFM 棉花、SRM 白糖、FGM 玻璃（**必须大写**）
     * - 142 上期能源：scm 原油
     */
    val FUT_MARKET_NO: Map<String, Int> = mapOf(
        "scm" to 142,
        "im" to 114, "mm" to 114, "ym" to 114, "pm" to 114, "jmm" to 114,
        "cm" to 114, "vm" to 114, "lm" to 114,
        "tam" to 115, "mam" to 115, "cfm" to 115, "srm" to 115, "fgm" to 115,
    )

    /** 期货 secid 的默认市场号（查不到品种时用它；也是 `MarketMode.FUT.marketNo`）。 */
    const val FUT_HOME_MARKET = 113

    /**
     * 品种代码 → 完整 secid（**带正确的市场号**）。期货的 secid 一律从这里生成，
     * 不要再用 `MarketMode.secidOf(FUT, code)`（那个只补默认号，会把原油写成 `113.scm`）。
     *
     * 大小写：115 那批郑商所合约东财要求**大写**（`115.tam` 回 `data:null`、`115.TAM` 正常），
     * 所以这里按 [FUT_MARKET_NO] 里的品种名大小写决定，不做统一大小写转换。
     */
    fun futSecid(code: String): String {
        val market = FUT_MARKET_NO[code.lowercase()] ?: FUT_HOME_MARKET
        val body = when (market) {
            // 郑商所那批东财要大写；其余用小写（与 `FUT_SINA`/`FUT_CONTRACTS` 的写法一致）
            115 -> FUT_CONTRACTS.firstOrNull { it.first.equals(code, ignoreCase = true) }?.first?.uppercase()
                ?: code.uppercase()
            else -> code.lowercase()
        }
        return "$market.$body"
    }

    // ------------------------------------------------------------------ 小工具


    fun fmtDate(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length >= 8 -> digits.substring(4, 6) + "-" + digits.substring(6, 8)
            else -> raw
        }
    }


    fun fullDate(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return if (digits.length >= 8) {
            digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8)
        } else {
            ""
        }
    }

    fun String.d(): Double = FastDouble.parse(trim()) ?: 0.0
}
