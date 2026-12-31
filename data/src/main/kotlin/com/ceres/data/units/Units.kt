package com.ceres.data.units

import com.ceres.data.MarketMode
import com.ceres.data.clock.MarketClock
import com.ceres.data.clock.MarketClock.ClockMarket



enum class SecurityKind(val digits: Int, val label: String) {
    /** A 股/北交所个股：2 位（`DisplayPrefs.priceDigits` 可覆盖到 3）。 */
    STOCK(2, "A股"),

    /** ETF/LOF/分级等场内基金：3 位（最小变动 0.001）。 */
    ETF(3, "ETF"),

    /** 可转债：4 位（最小变动 0.001，且 100 元附近的有效差在第三、四位）。 */
    BOND(4, "转债"),

    /** 指数：2 位。 */
    INDEX(2, "指数"),

    /** 港股/美股：2 位（报价货币不同，但小数位一致）。 */
    GLOBAL(2, "港美股"),

    /** 期货：能推最小变动就推（见 [futuresDigits]），推不出用 2 位。 */
    FUTURES(2, "期货"),
}

object Units {

    /** 1 手 = 100 股。 */
    const val SHARES_PER_HAND = 100.0

    /** 1 万元 = 10000 元。 */
    const val YUAN_PER_WAN = 10_000.0

    /** 1 亿元 = 1e8 元。 */
    const val YUAN_PER_YI = 100_000_000.0

    /** 1 万手 = 10000 手。 */
    const val HANDS_PER_WAN = 10_000.0

    /** 转债：1 手 = 10 张 = 1000 元面值。 */
    const val BOND_FACE_PER_HAND = 1_000.0

    // —— 量：股 / 手 ——

    /** 新浪/同花顺成交量（股）→ 手。新浪 A 股 `volume`、同花顺 `items.13` 都是股。 */
    fun sharesToHands(shares: Double): Double = shares / SHARES_PER_HAND

    /** 手 → 股。 */
    fun handsToShares(hands: Double): Double = hands * SHARES_PER_HAND

    /**
     * 手 → 万手（展示用）。A 股习惯说「N 万手」，界面与文案都用它换算，
     * 不要在调用点写 `/ 10_000.0`：这个除数散在三处，改一次就漏两处。
     */
    fun handsToWanHands(hands: Double): Double = hands / HANDS_PER_WAN

    /**
     * 通达信 K 线成交量（协议里是"百手"）→ 手。
     * 实测：123291 转债 11-20 的 TDX bar 给 1371.0，东财同日给 137147 手 → ×100。
     */
    fun tdxBarHundredLotsToHands(hundredLots: Double): Double = hundredLots * 100.0

    /** 转债成交量（手）→ 面值（元）：1 手 = 10 张 × 100 元面值。 */
    fun bondHandsToFaceValue(hands: Double): Double = hands * BOND_FACE_PER_HAND

    // —— 额：元 / 万元 / 亿元 ——

    /** 腾讯 `f[37]` 成交额（万元）→ 元。 */
    fun wanToYuan(wan: Double): Double = wan * YUAN_PER_WAN

    /** 亿元 → 元。腾讯 `f[44]/f[45]`（流通/总市值）是亿元；新浪 `mktcap` 是万元。 */
    fun yiToYuan(yi: Double): Double = yi * YUAN_PER_YI

    /** 元 → 亿元（展示用）。 */
    fun yuanToYi(yuan: Double): Double = yuan / YUAN_PER_YI

    /** 元 → 万元（新浪 `mktcap/nmc` 口径）。 */
    fun yuanToWan(yuan: Double): Double = yuan / YUAN_PER_WAN

    // —— 缩放：东财 fltt=1 的 ×100 ——


    fun eastmoneyScaled100(raw: Double, fltt: Int = 2): Double =
        if (fltt == 2) raw else raw / 100.0

    /** 东财 `fltt=1` 的百分比（175 → 1.75）。 */
    fun eastmoneyPct(raw: Double, fltt: Int = 2): Double = eastmoneyScaled100(raw, fltt)

    /** 东财转债池 `push2ex` 里 `p` 字段是 ×1000（122 y 之类的整数），只用于涨停池展示。 */
    fun eastmoneyPoolPriceX1000(raw: Double): Double = raw / 1000.0

    // —— 百分比：从价格反算 ——

    /** 涨跌幅 %：(price/prevClose - 1) × 100；prevClose ≤ 0 返回 0（新股/停牌没有昨收）。 */
    fun pctFromPrices(price: Double, prevClose: Double): Double =
        if (prevClose > 0.0) (price / prevClose - 1.0) * 100.0 else 0.0

    /** 均价 = 成交额 / (成交量(手) × 100)。腾讯/东财分时的 `avg` 字段可直接用，自己算时用这个。 */
    fun avgPrice(amountYuan: Double, volumeHands: Double): Double =
        if (volumeHands > 0.0) amountYuan / handsToShares(volumeHands) else 0.0

    /** 换手率 %：成交量(手) × 100 / 流通股本(股) × 100。 */
    fun turnoverPct(volumeHands: Double, floatShares: Double): Double =
        if (floatShares > 0.0) handsToShares(volumeHands) / floatShares * 100.0 else 0.0

    /** 同上，但量在 TDX 侧是 Long（手）。 */
    fun turnoverPct(volumeLots: Long, floatShares: Double): Double =
        turnoverPct(volumeLots.toDouble(), floatShares)

    // —— 时间 ——


    fun tencentTimestamp(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.length != 14 || !s.all { it.isDigit() }) return null
        return "${s.substring(0, 4)}-${s.substring(4, 6)}-${s.substring(6, 8)} " +
            "${s.substring(8, 10)}:${s.substring(10, 12)}:${s.substring(12, 14)}"
    }


    fun ymd8(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.length != 8 || !s.all { it.isDigit() }) return null
        return "${s.substring(0, 4)}-${s.substring(4, 6)}-${s.substring(6, 8)}"
    }

    /**
     * 东财 `f124` / `f86` 的 epoch **秒** → `yyyy-MM-dd HH:mm:ss`（北京时间，UTC+8）。
     *
     * **固定 `Locale.ROOT`**（同本文件格式化一节第 3 条）：这是数据层的规范时间戳文本，
     * 机器可读；ar（阿拉伯-印度数字）与 de/fr（逗号小数）的默认区域会把它印成另一套字符。
     */
    fun epochSecondsToText(sec: Long): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        cal.timeInMillis = sec * 1000L
        return String.format(
            java.util.Locale.ROOT,
            "%04d-%02d-%02d %02d:%02d:%02d",
            cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH), cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE), cal.get(java.util.Calendar.SECOND),
        )
    }

    /** 分时的 "0930" / "930" → "09:30"；非法返回 null。 */
    fun hhmm(raw: String?): String? {
        val s = raw?.trim().orEmpty().padStart(4, '0')
        if (s.length != 4 || !s.all { it.isDigit() }) return null
        return s.substring(0, 2) + ":" + s.substring(2, 4)
    }

    // —— 断言（巡检用，抛 [UnitMismatch] 让调用方看到三源原始值）——

    /** 相对误差是否在 [tol] 内（[tol] 是比例，0.005 = 0.5%）。任一为 0/NaN 时按绝对 1e-9 判。 */
    fun close(a: Double, b: Double, tol: Double): Boolean {
        if (a.isNaN() || b.isNaN()) return false
        val base = maxOf(kotlin.math.abs(a), kotlin.math.abs(b))
        if (base < 1e-9) return true
        return kotlin.math.abs(a - b) / base <= tol
    }

    fun relDiff(a: Double, b: Double): Double {
        val base = maxOf(kotlin.math.abs(a), kotlin.math.abs(b))
        return if (base < 1e-9) 0.0 else kotlin.math.abs(a - b) / base
    }

    fun requireClose(field: String, a: Double, b: Double, tol: Double, context: String = "") {
        if (!close(a, b, tol)) {
            throw UnitMismatch(
                "$field 跨源不一致：${fmt(a)} vs ${fmt(b)} 相对差 ${"%.2f".format(relDiff(a, b) * 100)}% " +
                    "（阈值 ${"%.2f".format(tol * 100)}%）$context",
            )
        }
    }

    fun fmt(v: Double): String =
        when {
            v.isNaN() -> "NaN"
            kotlin.math.abs(v) >= 1e8 -> "%.4f亿".format(v / 1e8)
            kotlin.math.abs(v) >= 1e4 -> "%.2f万".format(v / 1e4)
            else -> "%.4f".format(v)
        }

    /** 口径不一致（单位/量纲错），巡检时抛它，信息里带三源原始值。 */
    class UnitMismatch(message: String) : Exception(message)
    // ================================================================
    // 以下函数由 tdx / perf / axdata 三方的解析器共同调用（`Units.xxx` 是唯一口径入口），
    // 名字里的方向就是"从谁到谁"，改实现前先看 tools/smoke 的 TdxUnitsCheck 期望值。
    // ================================================================

    /**
     * 通达信价格：raw / 10^decimal。decimal 来自代码表（A 股 2、ETF 3、转债 4）。
     *
     * 越界（<2 或 >4）按 2 处理而不是抛异常：代码表偶尔给 0/7 这种脏值，
     * 静默按 A 股口径算出来的数字最多是错，抛异常会让整页报价失败（取不到比取错更糟）。
     */
    fun tdxPrice(raw: Int, decimal: Int): Double {
        val d = if (decimal in 2..4) decimal else 2
        return raw / POW10[d]
    }

    /**
     * 通达信分时「均价」：raw / 10^(decimal+2)。
     * 为什么多两位：分时段的均价字段是"价格×100"存进 price 通道的（TDX 内部用整数万分位），
     * 写死 /10000 会让 ETF(dec=3) 大 10 倍、转债(dec=4) 大 100 倍。
     */
    fun tdxAveragePrice(raw: Int, decimal: Int): Double {
        val d = (if (decimal in 2..4) decimal else 2) + 2
        return raw / POW10[d]
    }


    fun tdxKlinePrice(milli: Int): Double = milli / 1000.0

    /** 同上，但调用方可能已经是 Long（协议里累计价差会溢出 Int）。 */
    fun tdxKlinePrice(milli: Long): Double = milli / 1000.0

    /**
     * 通达信 K 线成交量 → 手。
     *
     * 实测规则（600519 对账）：分钟线与日线原始值是**股**（÷100），
     * 周/月/季/年线原始值**已经是手**（不再除）。照抄 AxData 一律 ÷100 会把周线量缩小 100 倍。
     */
    fun tdxKlineLots(volumeWire: Double, period: Int): Long =
        if (period >= 5) volumeWire.toLong() else (volumeWire / SHARES_PER_HAND).toLong()

    /** 手 → 股（Double 版）。 */
    fun lotsToShares(lots: Int): Double = lots.toDouble() * SHARES_PER_HAND

    fun lotsToShares(lots: Long): Double = lots.toDouble() * SHARES_PER_HAND

    /** 股 → 手，向下取整（不足一手的零股不计）。 */
    fun sharesToLots(shares: Double): Long = (shares / SHARES_PER_HAND).toLong()

    /** 价 × 手数 → 成交额（元）：1485.75 × 1922 手 = 285,561,150 元。 */
    fun amountFromPriceLots(price: Double, lots: Long): Double = price * handsToShares(lots.toDouble())

    fun amountFromPriceLots(price: Double, lots: Int): Double = price * handsToShares(lots.toDouble())

    /** 成交额 ÷ 均价 → 手数（用于服务端 amount 有值但 volume 写 0 的补数）。 */
    fun lotsFromAmount(amountYuan: Double, avgPrice: Double): Long =
        if (avgPrice > 0.0) (amountYuan / handsToShares(avgPrice)).toLong() else 0L

    /** 万元 → 元（财联社/开盘红 `qscln` 这类"万元"字段）。 */
    fun wanYuanToYuan(wan: Double): Double = wan * YUAN_PER_WAN

    /** 通达信财务 f32 股本（万股）→ 股。 */
    fun tdxFinanceShares(wan: Double): Double = wan * 10_000.0

    /** 通达信财务 f32 金额（千元）→ 元。 */
    fun tdxFinanceMoney(thousand: Double): Double = thousand * 1_000.0

    /** 通达信 rise_speed：百分之一 % → %（548 → 5.48）。 */
    fun tdxHundredthsToPct(raw: Int): Double = raw / 100.0

    /** 财联社 change 是百分之一单位（997 → 9.97%）。 */
    fun clsChangeToPct(raw: Double): Double = raw / 100.0

    /** PE = 价 / 每股收益；EPS ≤ 0（亏损）返回 0，UI 显示"—"而不是负数市盈率。 */
    fun peRatio(price: Double, eps: Double): Double = if (eps > 0.0) price / eps else 0.0

    /** PB = 价 / 每股净资产；BPS ≤ 0 返回 0。 */
    fun pbRatio(price: Double, bps: Double): Double = if (bps > 0.0) price / bps else 0.0

    /** 流通市值（元）= 价 × 流通股本（股）。 */
    fun floatCapYuan(price: Double, floatShares: Double): Double = price * floatShares

    /** 总市值（元）= 价 × 总股本（股）。 */
    fun totalCapYuan(price: Double, totalShares: Double): Double = price * totalShares

    /** 振幅 % = (最高 − 最低) / 昨收 × 100。 */
    fun amplitudePct(high: Double, low: Double, prevClose: Double): Double =
        if (prevClose > 0.0) (high - low) / prevClose * 100.0 else 0.0

    /**
     * 涨跌停价（四舍五入到分）。A 股 10%、创业板/科创板 20%、北交所 30%、ST 5%。
     * 返回 (涨停, 跌停)。为什么集中在这里：各处写 `prev * 1.1` 会各自用不同的取整方式，
     * 出现"涨跌停价 1606.2249"这种和交易所不一致的数字。
     */
    fun limitPrices(prevClose: Double, limitPct: Double): Pair<Double, Double> {
        if (prevClose <= 0.0) return 0.0 to 0.0
        val up = kotlin.math.round(prevClose * (1.0 + limitPct / 100.0) * 100.0) / 100.0
        val down = kotlin.math.round(prevClose * (1.0 - limitPct / 100.0) * 100.0) / 100.0
        return up to down
    }


    /**
     * 可转债 1 手 = **10 张**（不是 100 股），且报价是"每百元面值"的价格。
     * 所以转债成交额 = 价 × 手 × 10，按 100 算会大 10 倍。
     * 实测 sh113052：111.048 × 1,193,366 手 × 10 = 1.3249e9 元，服务端 amount = 1.3238e9 元 ✓；
     * 若按 ×100 则得 1.325e10，整整差一个数量级。
     */
    const val SHEETS_PER_BOND_HAND: Long = 10L

    /** 按"每手多少张/股"算成交额（元）。默认 A 股/ETF 100，转债传 [SHEETS_PER_BOND_HAND]。 */
    fun amountFromPriceLots(price: Double, lots: Long, perLot: Long): Double =
        price * lots.toDouble() * perLot.toDouble()


    // —— v1.7.0 B2/B4：跨源口径归一（回归里抓到的 10× / 100× 错标） ——

    /** 转债 secid 判定：沪 11x/113、深 12x/123/127/128 段。用于决定"手/张"口径。 */
    fun isConvertibleBond(secid: String): Boolean {
        val code = secid.substringAfter('.')
        // 带市场号时只认沪深 A 股口径（0/1/2）：港美/期货的 12xxxx 不是转债。
        // 不带市场号的裸 6 位 code 保持旧判（新浪兜底腿按裸 code 调）。
        if (secid.contains('.')) {
            val head = secid.substringBefore('.')
            if (head != "0" && head != "1" && head != "2") return false
            // 北交所转债：810/821 段（2026-12-31 补）
            if (head == "2") return code.startsWith("810") || code.startsWith("821")
        }
        return (code.startsWith("110") || code.startsWith("111") || code.startsWith("113") ||
            code.startsWith("118") || code.startsWith("123") || code.startsWith("127") ||
            code.startsWith("128"))
    }

    /** 港美指数 symbol 白名单（东财市场号 116 / 105-107）。只有这些才算「指数」 */
    private val HK_INDEX_CODES = setOf("HSI", "HSCEI", "HSTECH", "HSTECH50")
    private val US_INDEX_CODES = setOf("DJI", "DJIA", "IXIC", "NDX", "INX", "SPX", "SPX500")

    /**
     * A 股指数 secid：沪 `1.000*`（000001/000300/000688…）、沪 `880/881/999`（通达信指数段）、
     * 深 `0.399*`、北交所 `2.899*`。**必须带市场号看**：`1.000001` 是上证指数，`0.000001` 是平安银行。
     */
    fun isCnIndex(secid: String): Boolean {
        val head = secid.substringBefore('.')
        val code = secid.substringAfter('.', secid)
        if (code.isEmpty()) return false
        return when (head) {
            "1" -> code.startsWith("000") || code.startsWith("880") || code.startsWith("881") || code.startsWith("999")
            "0" -> code.startsWith("399")
            "2" -> code.startsWith("899")
            else -> false
        }
    }

    /**
     * 是不是指数（跨市场，用于「指数没有涨跌停/没有 52 周高低/量按手」这类判断）：
     * A 股指数 [isCnIndex] + 东财全球指数 `100.*` + 港美指数 symbol 白名单。
     * 注意：只有 [isCnIndex] 才做「成交额反推手数」（港美指数给的是股，不能 ÷100）。
     */
    fun isIndexSecid(secid: String): Boolean {
        if (isCnIndex(secid)) return true
        val head = secid.substringBefore('.')
        val code = secid.substringAfter('.', secid).uppercase()
        if (head == "100") return true
        if (head == "116") return code in HK_INDEX_CODES
        if (head == "105" || head == "106" || head == "107") return code in US_INDEX_CODES
        return false
    }

    /**
     * 转债成交量 **张 → 手**：1 手 = 10 张。
     *
     * 为什么必须有这一层：tdx / 腾讯回的是张数，新浪回的是手数（实测 sh113052：
     * tdx/腾讯 119.34 万 vs 新浪 11.93 万，amount 三源一致 13.24 亿），
     * 不归一化时转债页的换手率会整体差 10 倍（"换手 1227%" 就是这么来的）。
     */
    fun bondSheetsToLots(sheets: Double): Double = sheets / SHEETS_PER_BOND_HAND.toDouble()

    /**
     * 用"成交额 / 单价"反推转债手数：`amount / (price × 10)`。
     * 这是唯一与源无关的口径（amount 四源一致），用来判定源给的是张还是手。
     */
    fun bondLotsFromAmount(amountYuan: Double, price: Double): Double =
        if (amountYuan <= 0.0 || price <= 0.0) 0.0 else amountYuan / (price * SHEETS_PER_BOND_HAND)

    /**
     * 指数成交量（手）交叉校验：`amount / (price × 100)`。
     *
     * 实测四源对同一个指数差 100×：tdx/腾讯 5.00 亿、新浪 499.71 万、同花顺 213.50 万，
     * 而 amount 四源一致 —— 说明差异纯粹是"股 vs 手"的口径错，不是数据错。
     * 规则：与反推值相差 5 倍以内就信源；否则用反推值（amount 口径最可靠）。
     */
    fun indexVolumeHands(amountYuan: Double, price: Double, reportedHands: Double): Double {
        if (amountYuan <= 0.0 || price <= 0.0) return reportedHands
        val implied = amountYuan / (price * SHARES_PER_HAND)
        // 指数一律用反推值：成交额四源一致，而"成交量"各源口径混乱（实测 tdx 198.82 万 /
        // 新浪 499.71 万 / 同花顺 213.50 万，同一个指数差 2.5×）。反推值是唯一自洽的。
        return if (implied > 0.0) implied else reportedHands
    }

    /**
     * 把任意源的 Quote 归一到项目口径（v1.7.0 B2/B4/B5）。
     *
     * @param source 源标识（`tdx` / `tencent` / `sina` / `ths` / `eastmoney`），只用于决定 PE 口径。
     *
     * PE 口径：项目统一 **TTM**（东财/同花顺/腾讯都是 TTM）。通达信给的是**静态 PE**
     * （茅台 28.83 vs 腾讯 22.61，差 21.6%），两个口径混在一张表里会让"估值排序"整体错位，
     * 所以 tdx 的 pe 一律置 0（表示"该源不提供 TTM"），由 http 腿补齐；UI 显示 0 时走"—"。
     */
    fun normalizeQuote(q: com.ceres.data.Quote, source: String): com.ceres.data.Quote =
        normalizeQuote(q, source, System.currentTimeMillis())

    fun normalizeQuote(
        q: com.ceres.data.Quote, source: String, nowMs: Long,
        market: ClockMarket = when (MarketMode.of(q.secid)) {
            MarketMode.HK -> ClockMarket.HK
            MarketMode.US -> ClockMarket.US
            MarketMode.FUT -> ClockMarket.FUT
            else -> ClockMarket.CN
        },
    ): com.ceres.data.Quote {
        var out = q
        if (isConvertibleBond(q.secid)) {
            val lots = bondLotsFromAmount(q.amount, q.price)
            // 反推值可信时以它为准（amount 四源一致），否则按源给的张数 /10
            out = if (lots > 0.0) {
                val ratio = q.volume / lots
                // 与 amount 反推值差 2 倍以上就认为源的口径不对（实测新浪给的是"手/10"），
                // amount 四源一致，所以以反推值为准。
                out.copy(volume = if (ratio in 0.5..2.0) q.volume else lots)
            } else {
                out.copy(volume = bondSheetsToLots(q.volume))
            }
        }
        // 指数成交额反推手数：只对 A 股指数做（港美指数给的是股，不能 ÷100；见 isCnIndex 注释）。
        if (isCnIndex(q.secid)) {
            out = out.copy(volume = indexVolumeHands(q.amount, q.price, q.volume), volumeUnit = com.ceres.data.VolumeUnit.HANDS)
        }
        if (source == "tdx" && out.pe > 0.0) {
            // 静态 PE 不能冒充 TTM：置 0，让上层用 http 腿补，而不是让两个口径混排
            out = out.copy(pe = 0.0)
        }
        // 休市时间不消耗行情寿命。骨架/失败回退自带的 stale 不可抹掉；无时间戳也不编造日期。
        if (!out.stale && out.quoteAt > 0 && !isCurrentQuote(out.quoteAt, market, nowMs)) {
            out = out.copy(stale = true)
        }
        return out
    }

    /** A 股按集合竞价开始 09:15 换场（见 `MarketClock.quoteSessionDate`）；港美按当地开市时间和假日表。期货比较夜盘归属日而非自然日。 */
    fun isCurrentQuote(quoteAt: Long, market: ClockMarket, nowMs: Long): Boolean {
        if (quoteAt <= 0L) return false
        val now = MarketClock.at(nowMs, market)
        if (market == ClockMarket.CN) return MarketClock.ymd8Of(quoteAt) == MarketClock.quoteSessionDate(now)
        val quote = MarketClock.at(quoteAt, market)
        val day = if (market == ClockMarket.FUT) MarketClock.sessionTradingKey(quote, market) else quote.date
        return day == MarketClock.sessionTradingKey(now, market)
    }

    // ---------------------------------------------------------------- 格式化


    const val DASH = "—"

    /**
     * A-10：定点小数格式化 —— `String.format(Locale.ROOT, "%.<d>f", v)` 的逐字节等价替代。
     *
     * 为什么换掉 `String.format`：每调一次就新建 `Formatter`、解析格式串、查 Locale 符号表；
     * 自选/行情列表一屏十几行的价格/涨跌/额全走这里（3s 档一刷新就是每行 2–3 次）。
     * 实测（JVM，30 万次随机小数）：`String.format` ≈ 2.9–5.2µs/次，
     * `BigDecimal.valueOf(v).setScale(d, HALF_UP).toPlainString()` ≈ 0.9–1.5µs/次（≈3.3×），
     * 且 2.35M 组值逐字节一致（`QuoteRowTextProbe` 用 10 万组随机 + 边界值比对钉住）。
     *
     * 为什么不用 `DecimalFormat` 单例：它对 double 按**二进制精确值**舍入，而 `Formatter(%f)`
     * 按 `Double.toString` 的最短十进制表示舍入 —— 实测 2.1M 组里 704 组不同
     * （如 34.65 打 1 位：Formatter `34.7`、DecimalFormat `34.6`）。要逐字节等价必须走
     * `BigDecimal.valueOf`（内部即 `Double.toString`）。
     *
     * 负零：`Formatter` 把「负值舍入到 0」打成 `-0.00`，BigDecimal 只给 `0.00` —— 这里按原行为补负号。
     */
    private fun fixed(d: Int, v: Double): String {
        val b = java.math.BigDecimal.valueOf(v).setScale(d, java.math.RoundingMode.HALF_UP)
        val s = b.toPlainString()
        val neg = (java.lang.Double.doubleToRawLongBits(v) and Long.MIN_VALUE) != 0L
        return if (neg && b.signum() == 0 && !s.startsWith("-")) "-$s" else s
    }

    /**
     * secid → 品种类别。
     *
     * 判据只依赖代码本身（不查表、不发请求）：`11/12` 开头是转债（沪 110/113、深 123/127/128），
     * `15/16/50/51/56/58` 开头是场内基金，`399`/`000`+沪市 是指数，其余按市场号归。
     * 判不出时给 [SecurityKind.STOCK]（2 位）——宁可少一位，也不要给转债用 4 位却全是 0。
     */
    fun kindOf(secid: String): SecurityKind {
        val marketNo = secid.substringBefore('.').toIntOrNull()
        val bare = secid.substringAfter('.', secid).lowercase()
        if (marketNo == 116) return SecurityKind.GLOBAL
        if (marketNo == 105 || marketNo == 106 || marketNo == 107) return SecurityKind.GLOBAL
        // 期货散在东财五个市场号里（113/114/115/142/225），只看 113 会让 `114.im`（铁矿石）
        // 落进下面的"股票"分支 —— 单位文案会按"手"渲染一个按"吨/桶/克"报价的合约。
        if (marketNo != null && marketNo in com.ceres.data.MarketMode.FUT_MARKET_NOS) return SecurityKind.FUTURES
        if (marketNo == 8) return SecurityKind.FUTURES
        // 转债：沪 110/111/113/118、深 123/127/128 开头；期货号位已在上面的分支返回。
        if (bare.startsWith("11") || bare.startsWith("12")) {
            // 1130xx 是转债不是期货（期货走 113. 市场号，已在上面拦掉）
            return SecurityKind.BOND
        }
        // 北交所转债：810/821 段（市场号 2）
        if (marketNo == 2 && (bare.startsWith("810") || bare.startsWith("821"))) return SecurityKind.BOND
        // 场内基金：沪 50/51/52/56/58、深 15/16/18
        if (bare.startsWith("15") || bare.startsWith("16") || bare.startsWith("18")) return SecurityKind.ETF
        if (bare.startsWith("50") || bare.startsWith("51") || bare.startsWith("52") ||
            bare.startsWith("56") || bare.startsWith("58")
        ) {
            return SecurityKind.ETF
        }
        // 指数：深 399xxx；沪 000001/000016/000300/000688/000905/000852/000985 等（000xxx 既可能是指数也可能是个股，
        // 只有这组白名单在沪市）。市场号 100 是"外盘指数"，也归指数。
        if (marketNo == 100) return SecurityKind.INDEX
        // A 股指数统一走 isCnIndex（2026-12-31）：补齐 1.000300/1.000688、880/881/999、0.399 加 head 守卫。
        // 港美指数仍归 GLOBAL（本波不改 UI 行为；是否归 INDEX 留 P2 决策）。
        if (isCnIndex(secid)) return SecurityKind.INDEX
        return SecurityKind.STOCK
    }

    /** 沪市指数代码白名单（000001 在深市是个股、在沪市是上证指数，只能按市场号区分）。 */
    private val CN_INDEX_CODES = setOf(
        "000001", "000016", "000010", "000009", "000300", "000688", "000905", "000852",
        "000985", "000906", "000922", "000932", "000933", "000015",
    )

    /** 期货的最小变动位数：主力合约报价常见 1–2 位（螺纹 2997.0、沪金 758.28），按品种推不出就 2 位。 */
    fun futuresDigits(secid: String): Int = when (secid.substringAfter('.', "").lowercase()) {
        "agm", "aum", "cum", "alm", "znm", "nim", "pbm", "snm" -> 2   // 贵金属/有色金属：2 位
        else -> 1                                                     // 黑色/化工/农产品：1 位
    }

    /**
     * 价格（元）→ 字符串。位数由 [kind] 决定；只有 STOCK 认 [digitsOverride]（设置里的 1..3）。
     */
    fun fmtPrice(
        value: Double,
        kind: SecurityKind = SecurityKind.STOCK,
        digitsOverride: Int? = null,
    ): String {
        if (!value.isFinite()) return DASH
        var digits = if (kind == SecurityKind.FUTURES) futuresDigits("") else kind.digits
        if (kind == SecurityKind.STOCK) {
            digits = (digitsOverride ?: digits).coerceIn(2, 3)
        }
        return fixed(digits, value)
    }

    /** 带 secid 的便捷重载：位数按 [kindOf] 自动判（转债 4 位、ETF 3 位）。 */
    fun fmtPriceFor(secid: String, value: Double, digitsOverride: Int? = null): String {
        val kind = kindOf(secid)
        if (!value.isFinite()) return DASH
        val digits = when (kind) {
            SecurityKind.FUTURES -> futuresDigits(secid)
            SecurityKind.STOCK -> (digitsOverride ?: kind.digits).coerceIn(2, 3)
            else -> kind.digits
        }
        return fixed(digits, value)
    }

    /**
     * 基金净值 → 固定 4 位小数（`0.5721`）。
     *
     * 为什么单独一个函数：净值不是"价格"——它没有最小变动价位，四舍五入到 2 位会把
     * 日涨幅 0.85% 抹成 0.24%，而 3 位又不够（多个份额类差在第四位）。基金不走 [SecurityKind]，
     * 因为那个枚举是"交易品种"，净值是"估值口径"。
     */
    fun fmtFundNav(value: Double): String {
        if (!value.isFinite()) return DASH
        return fixed(4, value)
    }

    /**
     * 百分比 → `1.75%` / `+1.75%` / `-1.75%`。
     *
     * 平盘不带符号（`+0.00%` 会被读成"微涨"，同花顺/通达信都输出 `0.00%`）。
     */
    fun fmtPct(value: Double, withSign: Boolean = true, digits: Int = 2): String {
        if (!value.isFinite()) return DASH
        val d = digits.coerceIn(0, 4)
        // 负零要按平盘处理：`String.format("%.2f", -0.0)` 给 `-0.00`，
        // 单独带符号时就是 `-0.00%` —— 屏幕上看起来像"跌了"，实际是平盘。
        if (value == 0.0) return fixed(d, 0.0) + "%"
        val body = fixed(d, value)
        return if (withSign && value > 0) "+$body%" else "$body%"
    }


    fun fmtAmplitude(value: Double, digits: Int = 2): String {
        if (!value.isFinite()) return DASH
        return fixed(digits.coerceIn(0, 4), value) + "%"
    }

    /**
     * 条件摘要里的数字化：最多 [digits] 位小数、去掉尾随零（`150` / `20.5` / `0.8`）。
     *
     * 为什么单独一个函数：筛选条件写进摘要时，`双低 ≤ 150.00` 里的 `.00` 是噪声，
     * 而 `取整` 又会把 20.5% 抹成 21%。页面里就地写 `if (abs(v - v.toInt()) < 1e-9)` 会撞
     * 格式化门（显示层不许自己拼格式串），所以口径收到这里。
     */
    fun fmtCompact(value: Double, digits: Int = 2): String {
        if (!value.isFinite()) return DASH
        val d = digits.coerceIn(0, 4)
        var out = fixed(d, value)
        if (out.contains('.')) out = out.trimEnd('0').trimEnd('.')
        return out
    }

    /**
     * 倍数（量比 / 量能相对 5 日均）：`2.4` → `2.40 倍`。
     *
     * 为什么必须单独有：`fmtPct(2.4)` 会印成 `+2.40%`，阈值写「≤2×」而值写「2.40%」，
     * 读者无法核对（2026-12-18 qshot-b 实测）。
     */
    fun fmtRatio(value: Double, digits: Int = 2): String {
        if (!value.isFinite()) return DASH
        return fmtPctBare(value, digits) + " 倍"
    }

    /** 不带百分号的百分比（`换手 1.75` 这种拼接用）；位数同上。 */
    fun fmtPctBare(value: Double, digits: Int = 2): String {
        if (!value.isFinite()) return DASH
        return fixed(digits.coerceIn(0, 4), value)
    }

    /**
     * 一个"数字 + 单位后缀"的二元组（2026-11-26 designscout 需求）：
     * `value` 是数字本体（可带千分位/符号），`suffix` 是万/亿/万亿/手/股/% 这一截，`null` = 没有后缀。
     *
     * 为什么要拆：排版上后缀要换字号（10sp）、要能单独换行、要能被主题染色；
     * 拼成一整串字符串的话，显示层只能自己 `substring` 或自己重新拼格式串——两套口径迟早打架。
     * **拼接回去必须与原来的 `fmt*` 逐字节相等**，旧调用方一个都不用改。
     */
    data class FmtNumber(val value: String, val suffix: String?)

    /** 拼接视图：`fmt*` 全都由它实现，保证"二元组"与"整串"永不漂移。 */
    fun FmtNumber.join(): String = value + (suffix ?: "")

    /** 成交额（元）→ 二元组。口径与 [fmtAmount] 完全同一份代码。 */
    fun fmtAmountParts(yuan: Double, full: Boolean = false): FmtNumber = when {
        !yuan.isFinite() -> FmtNumber(DASH, null)
        full -> FmtNumber(amtFmt(AMT_FULL, yuan), null)
        kotlin.math.abs(yuan) >= 1e12 -> FmtNumber(amtFmt(AMT_2, yuan / 1e12), "万亿")
        kotlin.math.abs(yuan) >= 1e11 -> FmtNumber(amtFmt(AMT_0, yuan / 1e8), "亿")
        kotlin.math.abs(yuan) >= 1e8 -> FmtNumber(amtFmt(AMT_2, yuan / 1e8), "亿")
        kotlin.math.abs(yuan) >= 1e4 -> FmtNumber(amtFmt(AMT_1, yuan / 1e4), "万")
        else -> FmtNumber(amtFmt(AMT_0, yuan), null)
    }

    /** 成交额（元）→ `1.23万亿` / `7300亿` / `12.3万` / `1234`。口径见 [fmtAmountFull]。 */
    fun fmtAmount(yuan: Double, full: Boolean = false): String = fmtAmountParts(yuan, full).join()

    /** 涨跌幅 → 二元组（符号留在 `value` 里，`suffix` 固定是 `%`）。 */
    fun fmtPctParts(value: Double, withSign: Boolean = true, digits: Int = 2): FmtNumber {
        val whole = fmtPct(value, withSign, digits)
        if (whole == DASH) return FmtNumber(DASH, null)
        return FmtNumber(whole.removeSuffix("%"), "%")
    }

    /** 成交额全数字（研究/截图对账要能一眼数清位数），带千分位。 */
    fun fmtAmountFull(yuan: Double): String = if (yuan.isFinite()) amtFmt(AMT_FULL, yuan) else DASH

    // 与 `ui/component/Common.kt` 原来那套**逐字节一致**（AmountFormatProbe 300+ 组边界比对过）：
    // HALF_UP + Locale.US 符号表 + 喂 BigDecimal.valueOf（最短十进制），
    // 否则 `.5` 边界与负零会和 `String.format` 差 1 分。
    private const val AMT_FULL = 0
    private const val AMT_0 = 1
    private const val AMT_1 = 2
    private const val AMT_2 = 3

    private val AMT_PATTERNS = arrayOf("#,##0", "0", "0.0", "0.00")

    private val AMT_FMTS: Array<ThreadLocal<java.text.DecimalFormat>> = Array(AMT_PATTERNS.size) { idx ->
        ThreadLocal.withInitial {
            val symbols = java.text.DecimalFormatSymbols(java.util.Locale.US)
            java.text.DecimalFormat(AMT_PATTERNS[idx], symbols).apply {
                roundingMode = java.math.RoundingMode.HALF_UP
            }
        }
    }

    private fun amtFmt(which: Int, v: Double): String {
        if (v == 0.0 && java.lang.Double.doubleToRawLongBits(v) != 0L) {
            return "-" + AMT_FMTS[which].get()!!.format(java.math.BigDecimal.ZERO)
        }
        return AMT_FMTS[which].get()!!.format(java.math.BigDecimal.valueOf(v))
    }


    fun fmtHands(hands: Double): String = when {
        !hands.isFinite() -> DASH
        hands >= 1e8 -> fixed(2, hands / 1e8) + "亿手"
        hands >= 1e4 -> fixed(1, hands / 1e4) + "万手"
        else -> fixed(0, hands) + "手"
    }


    fun fmtVolume(hands: Double, market: MarketMode = MarketMode.CN, shareUnit: Boolean = false): String =
        fmtVolumeParts(hands, market, shareUnit).join()

    /**
     * 成交量 → 二元组。后缀是 `亿手`/`万手`/`手`（港美是 `亿股`/`万股`/`股`），
     * 整串版本 [fmtVolume] 就是 `value + suffix`。
     */
    fun fmtVolumeParts(
        hands: Double,
        market: MarketMode = MarketMode.CN,
        shareUnit: Boolean = false,
    ): FmtNumber {
        if (!hands.isFinite()) return FmtNumber(DASH, null)
        val share = shareUnit || market == MarketMode.HK || market == MarketMode.US
        val unit = if (share) "股" else "手"
        val v = kotlin.math.abs(hands)
        return when {
            v >= 1e8 -> FmtNumber(amtFmt(AMT_2, hands / 1e8), "亿" + unit)
            v >= 1e4 -> {
                // 「万」前面的整数到 4 位就别再给小数：3800 万股写 `3800万股`，8 万手写 `8.00万手`。
                val wan = hands / 1e4
                val body = if (kotlin.math.abs(wan) >= 1000) amtFmt(AMT_0, wan) else amtFmt(AMT_2, wan)
                FmtNumber(body, "万" + unit)
            }
            else -> FmtNumber(amtFmt(AMT_0, hands), unit)
        }
    }

    /** 10 的幂表，避免每次 Math.pow（这些函数在每根 K 线上都会跑）。 */
    /**
     * 字节数 → `12.4 MB` 这类容量串。
     *
     * 为什么收进 `Units` 而不是留在设置页里（2026-12-09 `format_check` 抓到的 R1）：
     * `SettingsStorage.formatBytes` 与 `SettingsPerf.formatKb` 各自写了一份 `String.format`，
     * 于是同一台机器上"缓存 1.5 GB"和"日志 1.5 GB"可能是两种小数位。显示层不许自己拼格式串
     * （`tools/format_check.py` 的 R1），口径必须收到这里。
     *
     * 进制：**1024**（与设置页原来那两份一致；不是磁盘厂商的 1000）。
     * 位数：GB/MB 给不同精度，因为 MB 量级的抖动不值得多一位。
     */
    fun fmtBytes(bytes: Long): String {
        if (bytes <= 0L) return DASH
        return when {
            bytes >= 1L shl 30 -> String.format(java.util.Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
            bytes >= 1L shl 20 -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
            bytes >= 1L shl 10 -> String.format(java.util.Locale.ROOT, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    /** 10 的幂表，避免每次 Math.pow（这些函数在每根 K 线上都会跑）。 */
    private val POW10 = doubleArrayOf(
        1.0, 10.0, 100.0, 1_000.0, 10_000.0, 100_000.0, 1_000_000.0, 10_000_000.0,
    )
}

/**
 * 顶层拼接视图（`Units.FmtNumber` 的二元组 → 整串）。
 *
 * 为什么不是唯一的 `join()`：`Units` 里那个 `fun FmtNumber.join()` 是**成员扩展**，
 * 出了 `object Units` 的作用域就看不见（`UnitsFormatProbe` 第一次就是这么编红的：
 * `Unresolved reference 'join'`）。显示层拿到 `FmtNumber` 后要拼回整串时用这个。
 * 两者实现完全相同，都不做任何格式化——格式化已经在生成二元组时做完了。
 */
fun Units.FmtNumber.joinText(): String = value + (suffix ?: "")
