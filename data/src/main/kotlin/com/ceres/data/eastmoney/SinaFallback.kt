package com.ceres.data.eastmoney
import com.ceres.data.units.FastDouble

import com.ceres.data.Board
import com.ceres.data.BoardCodeKind
import com.ceres.data.BookLevel
import com.ceres.data.Capital
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.OrderBook
import com.ceres.data.Quote
import com.ceres.data.Tradeless
import com.ceres.data.units.Units
import java.nio.charset.Charset

/**
 * 新浪行情腿（`hq.sinajs.cn` / `vip.stock.finance.sina.com.cn`）。
 *
 * 2026-12-09 从 `EastmoneyEndpoints.kt` 拆出。**这条腿最容易配错的一件事**：
 * `hq.sinajs.cn` 必须带 `Referer`（不带会先挂 5 秒再回 403，读超时 700ms 的门会把它判成
 * "出口不可达"，2026-12-09 的覆盖表探针就是这么误报的）。
 */
// =====================================================================================
// Sina fallback (GBK, needs Referer). Verified live 2026-11-21 10:47 CST.
// =====================================================================================

internal object Sina {

    const val HOST_HQ = "https://hq.sinajs.cn"
    const val HOST_VIP = "https://vip.stock.finance.sina.com.cn"
    const val REFERER = "https://finance.sina.com.cn"

    val GBK: Charset = Charset.forName("GBK")

    fun quoteUrl(codes: List<String>): String = "$HOST_HQ/list=" + codes.joinToString(",")

    fun rankUrl(node: String, sort: String, asc: Int, page: Int, num: Int): String =
        "$HOST_VIP/quotes_service/api/json_v2.php/Market_Center.getHQNodeData" +
            "?page=$page&num=$num&sort=$sort&asc=$asc&node=$node"

    /** Returns "5579" (a quoted JSON string) — the size of a market node, used to bound the breadth scan. */
    fun stockCountUrl(node: String): String =
        "$HOST_VIP/quotes_service/api/json_v2.php/Market_Center.getHQNodeStockCount?node=$node"

    /**
     * 个股**资金流排行**（实测 2026-11-22 可用，无需 cookie）：按 netamount 降序。
     * 行字段：`symbol/name/trade/changeratio(小数)/turnover/amount(元)/inamount/outamount/netamount(元)/r0_in、r0_out 等`。
     * 坑：它把 ETF/LOF/债券也混进来（510050 上证50ETF 常年霸榜），个股榜必须在调用方按代码前缀过滤。
     */
    fun netInflowRankUrl(page: Int, num: Int): String =
        "$HOST_VIP/quotes_service/api/json_v2.php/MoneyFlow.ssl_bkzj_ssggzj" +
            "?page=$page&num=$num&sort=netamount&asc=0&bankuai=&shangzhang="

    /**
     * 上面的行 → [Quote]。只填得住的字段：现价 `trade`、涨跌幅 `changeratio`（小数→%）、
     * 成交额 `amount`（元）、主力净流入 `netamount`（元）。
     * 昨收由 `price/(1+ratio)` 反推（接口不给昨收）；换手率该接口口径是"额/流通市值×万"一类的怪值，
     * 与本项目 `turnover`（%）不同量纲，**留 0 而不是硬转**。
     */
    fun rowsToNetInflowQuotes(rows: List<JsonValue>): List<Quote> = rows.mapNotNull { r ->
        val symbol = r.str("symbol")
        val code = symbol.removePrefix("sh").removePrefix("sz").removePrefix("bj")
        if (code.length < 6) return@mapNotNull null
        val market = if (symbol.startsWith("sh")) "1" else "0"
        val price = r.num("trade")
        if (price <= 0.0) return@mapNotNull null
        val ratio = r.num("changeratio")   // 小数：-0.0259 = -2.59%
        val prev = if (ratio > -1.0) price / (1.0 + ratio) else 0.0
        Quote(
            secid = "$market.$code",
            code = code,
            name = r.str("name"),
            price = price,
            prevClose = prev,
            volume = 0.0,
            amount = r.num("amount"),
            netInflow = r.num("netamount"),
            turnover = 0.0,
        )
    }

    /** 个股资金流（实测 2026-11-21 可用，单位元）。r0 超大单 / r1 大单 / r2 中单 / r3 小单。 */
    fun moneyFlowUrl(code: String): String =
        "$HOST_VIP/quotes_service/api/json_v2.php/MoneyFlow.ssi_ssfx_flzjtj?daima=$code"


    fun parseCapital(secid: String, body: String?): Capital? {
        val root = body?.let { Json.tryParse(it) } ?: return null
        fun net(k: String): Double {
            val i = root.num("${k}_in", Double.NaN)
            val o = root.num("${k}_out", Double.NaN)
            if (i.isNaN() && o.isNaN()) return Double.NaN
            return (if (i.isNaN()) 0.0 else i) - (if (o.isNaN()) 0.0 else o)
        }
        val sup = net("r0")
        val large = net("r1")
        val medium = net("r2")
        var small = net("r3")
        if (sup.isNaN() && large.isNaN() && medium.isNaN() && small.isNaN()) return null
        val s = if (sup.isNaN()) 0.0 else sup
        val l = if (large.isNaN()) 0.0 else large
        val m = if (medium.isNaN()) 0.0 else medium
        if (small.isNaN() || small == 0.0) {
            val total = root.num("netamount", Double.NaN)
            if (!total.isNaN()) {
                val residual = total - (s + l + m)
                if (kotlin.math.abs(residual) > 1.0) small = residual else if (small.isNaN()) small = 0.0
            } else if (small.isNaN()) {
                small = 0.0
            }
        }
        return Capital(
            secid = secid,
            mainNet = s + l,
            superNet = s,
            largeNet = l,
            mediumNet = m,
            smallNet = small,

            source = "新浪·资金流向分档",
            origin = "sina",
        )
    }

    const val INDUSTRY_URL = "$HOST_VIP/q/view/newSinaHy.php"
    const val CONCEPT_URL = "$HOST_VIP/q/view/newFLJK.php?param=class"

    /** Sina caps a page at 100 rows regardless of `num`. */
    const val PAGE_SIZE = 100


    fun parseQuotes(body: String, secidByCode: Map<String, String>): List<Quote> {
        val out = ArrayList<Quote>()
        for (line in body.split(';')) {
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val varName = line.substring(0, eq).trim().removePrefix("var hq_str_")
            val inner = line.substring(eq + 1).trim().trim('"')
            if (inner.isEmpty()) continue
            val f = inner.split(',')
            if (f.size < 32) continue
            val volumeShares = FastDouble.parse(f[8]) ?: 0.0
            val price = FastDouble.parse(f[3]) ?: 0.0
            val prev = FastDouble.parse(f[2]) ?: 0.0
            // 同上：新浪的 "var hq_str_sh600519" 变量名就是身份；认不出就丢，不猜。
            val knownSina = secidByCode[varName]
            if (knownSina == null) {
                if (secidByCode.isNotEmpty()) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "IDENT",
                        "sina 回了没请求的符号 $varName，已丢弃",
                    )
                }
                continue
            }
            val secid = knownSina
            // 成交量（手）与成交额（元）先算出来：停牌判定要用它们，不能只在 Quote 里内联。
            val amtYuan = FastDouble.parse(f[9]) ?: 0.0
            val volLots = if (Units.isConvertibleBond(secid)) {
                val viaAmount = Units.bondLotsFromAmount(amtYuan, price)
                if (viaAmount > 0.0) viaAmount else Units.bondSheetsToLots(volumeShares)
            } else {
                volumeShares / 100.0
            }
            out.add(
                Quote(
                    secid = secid,
                    // B-12：北交所新浪代码是 `bj920002`，以前只剥 sh/sz，code 会原样带 `bj` 前缀。
                    code = varName.removePrefix("sh").removePrefix("sz").removePrefix("bj"),
                    name = f[0],
                    price = price,
                    prevClose = prev,
                    open = FastDouble.parse(f[1]) ?: price,
                    high = FastDouble.parse(f[4]) ?: price,
                    low = FastDouble.parse(f[5]) ?: price,
                    // 股 -> 手。**转债不能一律 /100**（2026-12-11 盘中实测）：
                    //   深债 123291 新浪 vol=143794、amt=18,991,089.68、amt÷vol=132.07≈现价
                    //   ⇒ 它给的是「张」，1 手 = 10 张，按 100 算会把成交量印小 10 倍；
                    //   而 2026-11 实测沪债 113052 新浪给的是「手」（见 Units.SHEETS_PER_BOND_HAND 注释）。
                    // 两段口径不同 ⇒ 用与源无关的那一个量反推：`amount/(price×10)` 恒等于手数，
                    // 源给张（÷10）与给手（×1）都对；反推不出（停牌/无成交）才退回张口径。
                    volume = volLots,
                    amount = amtYuan,
                    // 行情时刻：`f[30]` 日期(`2026-12-03`) + `f[31]` 时刻(`10:12:57`)，北京时间
                    // （2026-12-03 实测确认，见 QuoteTimeProbe 的 [2] 组）。
                    // 以前这里**不填**，于是新浪腿赢下来的每一帧 `fetchedAt` 都是 0 ——
                    // 与腾讯 `quoteAtOf` 只认 19 位是同一天发现的两个同型缺陷：
                    // 报文里明明有时间，解析器却把它丢掉了。拆成两个字段是新浪的格式，
                    // 不是我们漏读；拼接交给 `quoteAtOfDateAndTime`，合法性仍走同一条 beijing()。
                    quoteAt = QuoteTimes.quoteAtOfDateAndTime(f.getOrNull(30), f.getOrNull(31)),
                    // 停牌判定必须走**唯一函数**：这条腿原来只判 `price <= 0`，于是同一只停牌转债
                    // 在腾讯腿显示"停牌"、在这里显示"今天 144.967 收盘"（2026-12-11 盘中实测 113050）。
                    suspended = Tradeless.ofSessionAware(price, prev, volLots, amtYuan),
                    // 新浪 A 股报价协议里没有换手/PE/PB/市值/振幅/涨跌停列：把结构性缺失的列名
                    // 记进 partialFields（B-FMT-02，合入自方案A），0 仍作占位。
                    partialFields = setOf(
                        "turnover", "pe", "pb", "marketCap", "floatCap",
                        "amplitude", "limitUp", "limitDown",
                    ),
                )
            )
        }
        return out
    }

    /** bid1..5 = fields 11/13/15/17/19 (price) with 10/12/… (股); ask1..5 = 21/23/… with 20/22/… */
    fun parseBook(body: String): OrderBook? {
        for (line in body.split(';')) {
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val inner = line.substring(eq + 1).trim().trim('"')
            val f = inner.split(',')
            if (f.size < 32) continue
            val bids = ArrayList<BookLevel>()
            val asks = ArrayList<BookLevel>()
            for (i in 0 until 5) {
                val bv = (FastDouble.parse(f[10 + i * 2]) ?: 0.0) / 100.0
                val bp = FastDouble.parse(f[11 + i * 2]) ?: 0.0
                val av = (FastDouble.parse(f[20 + i * 2]) ?: 0.0) / 100.0
                val ap = FastDouble.parse(f[21 + i * 2]) ?: 0.0
                if (bp > 0.0) bids.add(BookLevel(bp, bv))
                if (ap > 0.0) asks.add(BookLevel(ap, av))
            }
            if (bids.isEmpty() && asks.isEmpty()) return null
            return OrderBook(bids, asks)
        }
        return null
    }

    /** Rank rows: [{"symbol":"sz300812","name":"易天股份","trade":"18.000","changepercent":20,...}] */
    fun rowsToQuotes(rows: List<JsonValue>): List<Quote> = rows.map { r ->
        val symbol = r.str("symbol")
        val market = if (symbol.startsWith("sh")) "1" else "0"
        val price = r.num("trade")
        Quote(
            secid = "$market." + r.str("code"),
            code = r.str("code"),
            name = r.str("name"),
            price = price,
            prevClose = r.num("settlement"),
            open = r.num("open", price),
            high = r.num("high", price),
            low = r.num("low", price),
            volume = r.num("volume") / 100.0,     // 股 -> 手
            amount = r.num("amount"),
            turnover = r.num("turnoverratio"),
            pe = r.num("per"),
            pb = r.num("pb"),
            marketCap = r.num("mktcap") * 10000.0,   // 万元 -> 元
            floatCap = r.num("nmc") * 10000.0,
            suspended = price <= 0.0
        )
    }


    fun parseBoards(body: String): List<Board> {
        val start = body.indexOf('{')
        val end = body.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        val root = Json.tryParse(body.substring(start, end + 1)) ?: return emptyList()
        val out = ArrayList<Board>()
        for ((_, v) in root.asObject()) {
            val line = v.asStringOrNull() ?: continue
            val f = line.split(',')
            if (f.size < 13) continue
            out.add(
                Board(
                    code = f[0],
                    name = f[1],
                    pct = FastDouble.parse(f[5]) ?: 0.0,
                    upCount = 0,
                    downCount = 0,
                    leaderName = f[12],
                    leaderPct = FastDouble.parse(f[9]) ?: 0.0,
                    netInflow = 0.0,
                    amount = FastDouble.parse(f[7]) ?: 0.0,   // fields[7] = 板块成交额（元）
                    // B-04：新浪板块码是 new_/gn_ 拼音码，不是东财 BK 码 —— 显式声明，别让
                    // `constituents()` 拿它去问 clist（它只能问 b:<code>）。
                    codeKind = BoardCodeKind.SINA,
                )
            )
        }
        // 与东财同口径：按成交额（热度）降序；两条成交额相等时再比涨幅
        return out.sortedWith(compareByDescending<Board> { it.amount }.thenByDescending { it.pct })
    }
}
