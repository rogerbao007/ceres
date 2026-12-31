package com.ceres.data.eastmoney
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.BookLevel
import com.ceres.data.JsonValue
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.SearchHit
import com.ceres.data.TrendPoint
import com.ceres.data.units.Units
import java.nio.charset.Charset

/**
 * 腾讯行情腿（`qt.gtimg.cn` / `ifzq.gtimg.cn`）的 URL 模板与行解析。
 *
 * 2026-12-09 从 `EastmoneyEndpoints.kt` 拆出（原文件 1947 行混了东财/腾讯/新浪/同花顺四条腿）。
 * 拆分理由：四条腿的**失败形态完全不同**（东财被 WAF 按路径拦、腾讯 GBK 且给 5 档、
 * 新浪必须带 Referer、同花顺要 JSONP 解包），混在一个文件里改一条腿要通读另外三条的 KB。
 *
 * 依赖约定：只认 java.net / java.nio.charset，不碰协程与 Android SDK（与 `Em` 同一约束）。
 */
internal object Tencent {

    const val HOST_QUOTE = "http://qt.gtimg.cn"
    const val HOST_IFZQ = "https://web.ifzq.gtimg.cn"
    const val HOST_SEARCH = "https://smartbox.gtimg.cn"

    val GBK: Charset = Charset.forName("GBK")

    fun quoteUrl(codes: List<String>): String = "$HOST_QUOTE/q=" + codes.joinToString(",")

    fun minuteUrl(code: String): String = "$HOST_IFZQ/appstock/app/minute/query?code=$code"


    fun usMinuteUrl(code: String): String = "$HOST_IFZQ/appstock/app/usMinute/query?code=$code"


    fun dayQueryUrl(code: String, days: Int): String =
        "$HOST_IFZQ/appstock/app/day/query?code=$code&days=" + days.coerceIn(1, 5)

    /** period: day | week | month (qfq) or m1|m5|m15|m30|m60 (intraday, no adjustment). */
    fun klineUrl(code: String, period: String, limit: Int): String =
        "$HOST_IFZQ/appstock/app/fqkline/get?param=$code,$period,,,$limit,qfq"

    fun minklineUrl(code: String, period: String, limit: Int): String =
        "https://ifzq.gtimg.cn/appstock/app/kline/mkline?param=$code,$period,,$limit"

    fun searchUrl(kw: String): String = "$HOST_SEARCH/s3/?q=" + Em.encode(kw) + "&t=all"

    /**
     * 腾讯 ifzq 的备用主机。**这是实测得来的**（2026-11-21）：
     * `web.ifzq.gtimg.cn` 在连续请求十几次后会直接给腾讯 WAF 的 501 页
     * （`<script>window.location.href="https://waf.tencent.com/501page.html…"`），
     * 而同一路径换成 `ifzq.gtimg.cn` / `proxy.finance.qq.com/ifzqgtimg` 立刻 200，
     * 返回体一字不差。所以"港股分时打不出来"并不是接口挂了，是主域名被限流。
     */
    val IFZQ_HOSTS = listOf(
        // 顺序是实测排出来的：`web.` 被 WAF 拦的概率最高（拦了也回 501 页，白等一秒），
        // `ifzq.` 与 `proxy.finance.qq.com/ifzqgtimg` 两种路径都能一字不差地拿到同一份数据，
        // 所以把最稳的放前面，`web.` 只当最后的退路。
        "https://ifzq.gtimg.cn" to "",
        "https://proxy.finance.qq.com/ifzqgtimg" to "",
        "https://web.ifzq.gtimg.cn" to "",
    )

    /** 按 [IFZQ_HOSTS] 轮询拉 ifzq 接口：传完整 URL，内部只取路径部分。遇到 WAF 页/OOM 空体就换下一个。 */
    @Volatile
    private var ifzqPreferred = 0

    fun ifzqGet(url: String, referer: String = "https://gu.qq.com/"): String? {
        val path = url.substringAfter("://").substringAfter('/', "")
        if (path.isEmpty()) return null
        // 从上次成功的主机开始试：主域名被 WAF 拦的时候不必每条请求都先吃一次 501 页
        val start = ifzqPreferred.coerceIn(0, IFZQ_HOSTS.lastIndex)
        for (step in IFZQ_HOSTS.indices) {
            val i = (start + step) % IFZQ_HOSTS.size
            val (host, prefix) = IFZQ_HOSTS[i]
            val seg = if (prefix.isEmpty()) "/$path" else "/$prefix/$path"
            val body = Em.httpGet(host + seg, referer)
            if (body.isNullOrBlank()) continue
            val head = body.trimStart()
            if (head.startsWith("<") || body.contains("501page.html")) continue
            ifzqPreferred = i
            return body
        }
        return null
    }

    /**
     * `v_sh600519="1~贵州茅台~600519~1485.75~1460.21~...";` — tilde separated, GBK.
     * Index map (0-based): 1 name, 2 code, 3 price, 4 prevClose, 5 open, 6 volume(手), 9..18 bid1..5
     * (price@9, vol@10, price@11, vol@12, ...), 19..28 ask1..5, 30 time, 31 change, 32 pct, 33 high,
     * 34 low, 37 amount(万元), 38 turnover %, 39 PE(TTM), 43 amplitude, 44 floatCap(亿), 45 totalCap(亿),
     * 46 PB, 47 limitUp, 48 limitDown.
     */

    private fun ymdDash(raw: String?): String {
        val d = raw?.filter { it.isDigit() }.orEmpty()
        return if (d.length >= 8) d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6, 8) else ""
    }

    // 腾讯量纲换算：科创板（sh688 与 sh689 开头的代码）的 f6 是「股」，其余是「手」。
    // 判据取 varName（v_sh688981）而不是 6 位数字，因为 689 也是科创板。
    internal fun tencentVolumeHands(varName: String, raw: Double): Double {
        val star = (varName.startsWith("sh688") || varName.startsWith("sh689"))
        return if (star) raw / Units.SHARES_PER_HAND else raw
    }

    fun parseQuotes(body: String, secidByCode: Map<String, String>): List<Quote> {
        val out = ArrayList<Quote>()
        for (line in body.split(';')) {
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val varName = line.substring(0, eq).trim().removePrefix("v_")
            if (varName.isEmpty()) continue
            val raw = line.substring(eq + 1).trim().trim('"')
            if (raw.isEmpty()) continue
            val f = raw.split('~')
            if (f.size < 40) continue
            val code = f[2]
            // 身份只认**变量名**（v_sh600519 就是请求时用的符号），不猜：
            // 认不出就丢弃。猜出来的 secid 会把一行行情的价格挂到别的票上（串号 P0）。
            val known = secidByCode[varName]
            if (known == null) {
                if (secidByCode.isNotEmpty()) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "IDENT",
                        "tencent 回了没请求的符号 $varName（code=$code），已丢弃",
                    )
                }
                continue
            }
            val secid = known
            val price = FastDouble.parse(f[3]) ?: 0.0
            val prev = FastDouble.parse(f[4]) ?: 0.0
            val amountRaw = FastDouble.parse(f.getOrNull(37)) ?: 0.0
            // 成交额单位按市场不同（2026-11-22 三源核对）：
            //   A股/ETF/转债/北交所 → field37 是**万元**（600519 实测 979631 万元 = 97.96 亿）
            //   港股/美股           → field37 已经是**元**（hk00700 实测 14,089,992,865.68 ≈ 140.9 亿 HKD，
            //                         与新浪 hk00700 的 13,102,850,465 同量级）

            val isHkUs = varName.startsWith("hk") || varName.startsWith("us")
            val amount = when {
                secid.startsWith("100.") && secid != "100.HSI" -> 0.0
                isHkUs -> amountRaw
                else -> amountRaw * 10000.0
            }
            val vol = if (isHkUs) (FastDouble.parse(f.getOrNull(6)) ?: 0.0)
            else tencentVolumeHands(varName, FastDouble.parse(f.getOrNull(6)) ?: 0.0)
            out.add(
                Quote(
                    secid = secid,
                    code = code,
                    // 腾讯把部分 A 股名写成 "五 粮 液"；UI 里不该出现这些内部空格
                    name = f[1].filterNot { it.isWhitespace() },
                    price = price,
                    prevClose = prev,
                    open = FastDouble.parse(f.getOrNull(5)) ?: price,
                    high = FastDouble.parse(f.getOrNull(33)) ?: price,
                    low = FastDouble.parse(f.getOrNull(34)) ?: price,
                    // 腾讯的成交量单位按板块不同：科创板（688/689）给的是「股」，
                    // 其余 A 股 / ETF / 转债 / 北交所给的是「手」。实测 688981：

                    // 港股/美股腾讯直接给「股」（hk00700 f6=41,094,469 股，AAPL f6=80,692,545 股），
                    // 与 A 股的「手」不同——这是 [Quote.volume] 唯一的口径例外，UI 显示量时不要统一按手换算。
                    volume = vol,
                    // 量纲由数据层声明（B11 口径）：港美腾讯直接给「股」，A 股/ETF/转债给「手」。
                    volumeUnit = if (isHkUs) com.ceres.data.VolumeUnit.SHARES else com.ceres.data.VolumeUnit.HANDS,
                    amount = amount,                       // 万元 -> 元
                    turnover = FastDouble.parse(f.getOrNull(38)) ?: 0.0,
                    pe = FastDouble.parse(f.getOrNull(39)) ?: 0.0,
                    pb = FastDouble.parse(f.getOrNull(46)) ?: 0.0,
                    marketCap = (FastDouble.parse(f.getOrNull(45)) ?: 0.0) * 1e8, // 亿 -> 元
                    floatCap = (FastDouble.parse(f.getOrNull(44)) ?: 0.0) * 1e8,
                    amplitude = FastDouble.parse(f.getOrNull(43)) ?: 0.0,
                    // **内外盘**（2026-12-08 空值普查抓出的第三个"解析了但没接"）：
                    // 腾讯行第 **7/8** 段就是外盘(主动买)/内盘(主动卖)，量纲随第 6 段（成交量）同一套规则：
                    //   · 科创板 688/689 给的是「股」→ 同样要 /100 换成手；
                    //   · 其余 A 股 / ETF / 转债 / 北交所给的是「手」；
                    //   · 港股/美股给「股」——那里 `vol` 本来就是股，内外盘也保持股，不换算。
                    // 实测 600519：f7=6043(外) f8=8418(内) f6=14471，**6043+8418=14461≈14471**（差 10 手是
                    // 集合竞价未归类的量）。所以判据里用"内外之和 ≈ 总量 ±20%"当一致性断言，而不是相等。
                    // 顺序**不要猜**：腾讯第 7 段是**外盘**（主动买）、第 8 段是**内盘**（主动卖）。
                    // 实测 2026-12-08 10:35 茅台下跌 -0.9% 时 f7=6578、f8=8831 —— 跌势里主动卖更大，
                    // 所以 8831 必然是内盘；两者之和 15409 ≈ f6 成交量 15414（差 5 手是集合竞价未归类）。
                    // 这里写反过一次（把 f7 当内盘），靠"跌势里内盘必须更大"这条自证抓回来。
                    outsideVolume = when {
                        !isHkUs -> tencentVolumeHands(varName, FastDouble.parse(f.getOrNull(7)) ?: 0.0)
                        else -> FastDouble.parse(f.getOrNull(7)) ?: 0.0
                    },
                    insideVolume = when {
                        !isHkUs -> tencentVolumeHands(varName, FastDouble.parse(f.getOrNull(8)) ?: 0.0)
                        else -> FastDouble.parse(f.getOrNull(8)) ?: 0.0
                    },
                    // 腾讯对"没有涨跌停的标的"（转债、部分 ETF、A 股指数）给 **-1**，不是 0。
                    // 直接把 -1 透传出去，UI 会显示"跌停价 -1"或按 -1 画线；归一到 0 表示"不判"。
                    //
                    // 2026-12-29 修（ContractFuzz 100.SPX 抓出）：港美行**没有涨跌停**，f47/f48 是别的东西
                    // （实测 usINX price=7418.97，f48=7844.52 是 52 周高；usAAPL f48/f49=52 周高/低；

                    // 以前照 A 股字段位读，把 52 周高当跌停价 → 100.SPX 现价"低于跌停"、UI 画错涨跌停线。
                    // 港美一律 0（不判涨跌停）。
                    limitUp = if (isHkUs) 0.0 else (FastDouble.parse(f.getOrNull(47)) ?: 0.0).coerceAtLeast(0.0),
                    limitDown = if (isHkUs) 0.0 else (FastDouble.parse(f.getOrNull(48)) ?: 0.0).coerceAtLeast(0.0),
                    // 停牌口径：价格缺失，或**盘中一点都没成交**（量额同时为 0）。
                    // 加时段判断是因为盘前所有票的量额都是 0 —— 那时把它们全标成停牌是另一种说谎。
                    suspended = com.ceres.data.Tradeless.ofSessionAware(price, prev, vol, amount),
                    // 52 周高低：A 股腾讯行第 **67/68** 段（港美是 48/49，别照抄）。
                    // 踩过的坑：第 47/48 段是**涨跌停价**（600519 = 1606.00/1314.00 = 1460×1.1/0.9），
                    // 用它当 52 周区间会"永远包住现价"，探针全绿而结论全错。
                    // 实测 67/68：600519 1539.98/1151.01、000001 12.51/9.74、601398 9.49/6.53；
                    // 指数行给 -1（没有 52 周概念），负值一律归 0。
                    // 指数不填（lead 口径）：`sh000001` 这两段给的是**指数自己的区间**（实测 4258.86），
                    // 不是「个股 52 周高」。指数要区间请用 `StockDetail.high252d`（按 K 线算）。
                    // 港美的段位与 A 股**不同**（R4 D-03，2026-12-20 实测腾讯原文）：
                    //   hk00700: f[48]=633.70 / f[49]=333.00（52 周高/低）；f[67]=-0.87 / f[68]=-22.68（是涨跌幅）
                    //   usAAPL : f[48]=360.83 / f[49]=242.57（区间）；f[67]=336.57（不是区间）
                    // 以前一律读 67/68，港美的 52 周高低拿到的其实是两个涨跌幅（负数再被 coerce 成 0，
                    // 界面于是把"52 周高 0"当已知印出来）。A 股仍用 67/68。
                    weekHigh52 = when {
                        isIndexSecid(secid) -> 0.0
                        isOverseasSecid(secid) -> (FastDouble.parse(f.getOrNull(48)) ?: 0.0).coerceAtLeast(0.0)
                        else -> (FastDouble.parse(f.getOrNull(67)) ?: 0.0).coerceAtLeast(0.0)
                    },
                    weekLow52 = when {
                        isIndexSecid(secid) -> 0.0
                        isOverseasSecid(secid) -> (FastDouble.parse(f.getOrNull(49)) ?: 0.0).coerceAtLeast(0.0)
                        else -> (FastDouble.parse(f.getOrNull(68)) ?: 0.0).coerceAtLeast(0.0)
                    },
                    quoteAt = quoteAtOf(f.getOrNull(30)),
                )
            )
        }
        return out
    }


    private fun quoteAtOf(raw: String?): Long {
        val t = raw?.trim().orEmpty()
        // 19 位：yyyy-MM-dd HH:mm:ss
        if (t.length >= 19 && t[4] == '-' && t[7] == '-' && t[10] == ' ' && t[13] == ':') {
            return runCatching {
                val d = t.substring(0, 10).split('-')
                val hms = t.substring(11, 19).split(':')
                QuoteTimes.beijing(d[0].toInt(), d[1].toInt() - 1, d[2].toInt(),
                    hms[0].toInt(), hms[1].toInt(), hms[2].toInt())
            }.getOrDefault(0L)
        }
        // 14 位紧凑：yyyyMMddHHmmss
        if (t.length == 14 && t.all { it.isDigit() }) {
            return runCatching {
                QuoteTimes.beijing(
                    t.substring(0, 4).toInt(), t.substring(4, 6).toInt() - 1, t.substring(6, 8).toInt(),
                    t.substring(8, 10).toInt(), t.substring(10, 12).toInt(), t.substring(12, 14).toInt(),
                )
            }.getOrDefault(0L)
        }
        return 0L
    }


    /** Five levels each side from the same payload: bid1 price@9 vol@10, … ask1 price@19 vol@20, … */
    fun parseBook(body: String): OrderBook? {
        for (line in body.split(';')) {
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val raw = line.substring(eq + 1).trim().trim('"')
            val f = raw.split('~')
            if (f.size < 30) continue
            val bids = ArrayList<BookLevel>()
            val asks = ArrayList<BookLevel>()
            for (i in 0 until 5) {
                val bp = FastDouble.parse(f.getOrNull(9 + i * 2)) ?: 0.0
                val bv = FastDouble.parse(f.getOrNull(10 + i * 2)) ?: 0.0
                val ap = FastDouble.parse(f.getOrNull(19 + i * 2)) ?: 0.0
                val av = FastDouble.parse(f.getOrNull(20 + i * 2)) ?: 0.0
                if (bp > 0.0) bids.add(BookLevel(bp, bv))
                if (ap > 0.0) asks.add(BookLevel(ap, av))
            }
            if (bids.isEmpty() && asks.isEmpty()) return null
            return OrderBook(bids, asks)
        }
        return null
    }


    fun parseMinute(root: JsonValue?, code: String): List<TrendPoint> {
        val rows = root?.path("data", code, "data", "data")?.asArray() ?: return emptyList()

        val day = ymdDash(root?.path("data", code, "data", "date")?.asStringOrNull())
        val out = ArrayList<TrendPoint>(rows.size)
        var prevVol = 0.0
        for (r in rows) {
            val line = r.asStringOrNull() ?: continue
            val p = line.trim().split(' ')
            if (p.size < 4) continue
            val hm = p[0]
            if (hm.length < 4 || hm > "1500") continue
            val price = FastDouble.parse(p[1]) ?: continue
            val cumVol = FastDouble.parse(p[2]) ?: 0.0
            val cumAmount = FastDouble.parse(p[3]) ?: 0.0
            val vol = if (cumVol - prevVol > 0) cumVol - prevVol else 0.0
            prevVol = cumVol
            val avg = if (cumVol > 0) cumAmount / (cumVol * 100.0) else price
            out.add(TrendPoint(time = hm.substring(0, 2) + ":" + hm.substring(2, 4), price = price, avg = avg, volume = vol, day = day))
        }
        return out
    }


    fun parseHkMinute(root: JsonValue?, code: String): List<TrendPoint> {
        val rows = root?.path("data", code, "data", "data")?.asArray() ?: return emptyList()
        val day = ymdDash(root?.path("data", code, "data", "date")?.asStringOrNull())
        val out = ArrayList<TrendPoint>(rows.size)
        var prevVol = 0.0
        for (r in rows) {
            val line = r.asStringOrNull()?.trim() ?: continue
            val p = line.split(' ')
            if (p.size < 4) continue
            val hm = p[0]
            if (hm.length < 4) continue
            val price = FastDouble.parse(p[1]) ?: continue
            if (price <= 0.0) continue
            val cumVol = FastDouble.parse(p[2]) ?: 0.0
            val cumAmount = FastDouble.parse(p[3]) ?: 0.0
            val vol = if (cumVol - prevVol > 0) cumVol - prevVol else 0.0
            prevVol = cumVol
            val avg = if (cumVol > 0 && cumAmount > 0) cumAmount / cumVol else price
            out.add(
                TrendPoint(
                    time = hm.substring(0, 2) + ":" + hm.substring(2, 4),
                    price = price,
                    avg = if (avg > 0) avg else price,
                    volume = vol,
                    day = day,
                ),
            )
        }
        return out
    }


    fun parseUsMinute(root: JsonValue?, code: String): List<TrendPoint> {
        val rows = root?.path("data", code, "data", "data")?.asArray() ?: return emptyList()
        val day = ymdDash(root?.path("data", code, "data", "date")?.asStringOrNull())
        val out = ArrayList<TrendPoint>(rows.size)
        var prevVol = 0.0
        for (r in rows) {
            val line = r.asStringOrNull()?.trim() ?: continue
            val p = line.split(' ')
            if (p.size < 3) continue
            val hm = p[0]
            if (hm.length < 4) continue
            val price = FastDouble.parse(p[1]) ?: continue
            if (price <= 0.0) continue
            val cumVol = FastDouble.parse(p[2]) ?: 0.0
            val vol = if (cumVol - prevVol > 0) cumVol - prevVol else 0.0
            prevVol = cumVol
            out.add(
                TrendPoint(
                    time = hm.substring(0, 2) + ":" + hm.substring(2, 4),
                    price = price,
                    avg = price,
                    volume = vol,
                    day = day,
                ),
            )
        }
        return out
    }

    /**
     * day/query 的多日分时：每天一个 {date, data:[…]}，行格式与 [parseMinute] 相同（手 + 累计额）。
     * 时间写成 `MM-dd HH:mm`——chart 靠"日期变了"画换天刻度，单写 HH:mm 会看起来像同一天。
     */
    fun parseDayMinutes(root: JsonValue?, code: String, days: Int): List<TrendPoint> {
        val daysArr = root?.path("data", code, "data")?.asArray() ?: return emptyList()
        val out = ArrayList<TrendPoint>()
        // 腾讯 day/query 的 data 数组是「新→旧」（最后一天在最前），照原序拼出来横轴就是倒着走的

        val ordered = daysArr
            .mapNotNull { d -> d.child("date")?.asStringOrNull()?.let { it to d } }
            .sortedBy { it.first }
        for ((date, d) in ordered) {
            val rows = d.child("data")?.asArray() ?: continue
            var prevVol = 0.0
            val label = if (date.length >= 8) date.substring(4, 6) + "-" + date.substring(6, 8) else date
            for (r in rows) {
                val line = r.asStringOrNull()?.trim() ?: continue
                val p = line.split(' ')
                if (p.size < 4) continue
                val hm = p[0]
                if (hm.length < 4 || hm > "1500") continue
                val price = FastDouble.parse(p[1]) ?: continue
                if (price <= 0.0) continue
                val cumVol = FastDouble.parse(p[2]) ?: 0.0
                val cumAmount = FastDouble.parse(p[3]) ?: 0.0
                val vol = if (cumVol - prevVol > 0) cumVol - prevVol else 0.0
                prevVol = cumVol
                val avg = if (cumVol > 0) cumAmount / (cumVol * 100.0) else price
                out.add(
                    TrendPoint(
                        time = label + " " + hm.substring(0, 2) + ":" + hm.substring(2, 4),
                        price = price,
                        avg = if (avg > 0) avg else price,
                        volume = vol,
                        day = ymdDash(date),
                    )
                )
            }
        }
        // days 只是上限：源可能给得更多，按"最后 days 个交易日"截
        if (out.isEmpty()) return out
        val dates = out.map { it.time.take(5) }.distinct()
        if (dates.size <= days) return out
        val keep = dates.takeLast(days).toSet()
        return out.filter { it.time.take(5) in keep }
    }

    /** qfqday rows: [date, open, close, high, low, volume(手)]; 5 columns, no amount. */
    fun parseBars(root: JsonValue?, code: String, period: String): List<Bar> {
        val data = root?.path("data", code) ?: return emptyList()
        val keys = listOf("qfq$period", period)
        for (k in keys) {
            val rows = data.child(k)?.asArray() ?: continue
            if (rows.isEmpty()) continue
            return rows.mapNotNull { r ->
                val p = r.asArray().map { it.asStringOrNull() ?: "" }
                if (p.size < 6) return@mapNotNull null
                Bar(
                    date = p[0],
                    open = FastDouble.parse(p[1]) ?: 0.0,
                    close = FastDouble.parse(p[2]) ?: 0.0,
                    high = FastDouble.parse(p[3]) ?: 0.0,
                    low = FastDouble.parse(p[4]) ?: 0.0,
                    volume = FastDouble.parse(p[5]) ?: 0.0,
                    amount = 0.0,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                )
            }
        }
        return emptyList()
    }


    fun parseMinuteBars(root: JsonValue?, code: String, period: String): List<Bar> {
        val rows = root?.path("data", code, period)?.asArray() ?: return emptyList()
        return rows.mapNotNull { r ->
            val p = r.asArray().map { it.asStringOrNull() ?: "" }
            if (p.size < 6) return@mapNotNull null
            Bar(
                date = p[0],
                open = FastDouble.parse(p[1]) ?: 0.0,
                close = FastDouble.parse(p[2]) ?: 0.0,
                high = FastDouble.parse(p[3]) ?: 0.0,
                low = FastDouble.parse(p[4]) ?: 0.0,
                volume = FastDouble.parse(p[5]) ?: 0.0,
                amount = 0.0,
                volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
            )
        }
    }

    /** `v_hint="sh~600519~贵州茅台~gzmt~GP-A^sz~000001~平安银行~payh~GP-A"` */
    /** 把 `\u82f9\u679c` 还原成 `苹果`（只处理 `\uXXXX`，别的转义原样留着）。 */
    fun unescapeJs(s: String): String {
        if (!s.contains("\\u")) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 5 < s.length && s[i + 1] == 'u') {
                val hex = s.substring(i + 2, i + 6)
                val cp = hex.toIntOrNull(16)
                if (cp != null) {
                    sb.append(cp.toChar())
                    i += 6
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    fun parseSearch(body: String): List<SearchHit> {
        val start = body.indexOf('"')
        val end = body.lastIndexOf('"')
        if (start < 0 || end <= start) return emptyList()
        val inner = body.substring(start + 1, end)
        if (inner.isEmpty()) return emptyList()
        val out = ArrayList<SearchHit>()
        for (entry in inner.split('^')) {
            val f = entry.split('~')
            if (f.size < 5) continue
            val prefix = f[0]           // sh / sz / hk / us
            val code = f[1]
            // 腾讯 smartbox 对**部分**条目会把中文转成 `\u82f9\u679c` 这种 JS 转义（实测 2026-11-23：
            // 美股 `105.aapl.oq`、`105.aapy.am` 这类带交易所后缀的行就是转义过的）。
            // 不还原就会在搜索框里显示成一串反斜杠，看着像乱码。
            val name =unescapeJs(f[2])
            val market = when (prefix) {
                "sh" -> "沪A"
                "sz" -> "深A"
                "hk" -> "港股"
                "us" -> "美股"
                else -> prefix.uppercase()
            }
            val secid = when (prefix) {
                "sh" -> "1.$code"
                "sz" -> "0.$code"
                "hk" -> "116.$code"
                "us" -> "105.$code"
                else -> ""
            }
            if (secid.isEmpty()) continue
            out.add(SearchHit(secid = secid, code = code, name = name, market = market, pinyin = f.getOrNull(3) ?: ""))
        }
        return out
    }

}

/** 港/美标的：腾讯原始行里 52 周高低的段位与 A 股不同（见 `weekHigh52` 处注释）。 */
internal fun isOverseasSecid(secid: String): Boolean =
    secid.startsWith("hk") || secid.startsWith("us") || secid.startsWith("gb_")
