package com.ceres.data.eastmoney
import com.ceres.data.units.FastDouble

import com.ceres.data.units.Units

import com.ceres.data.Bar
import com.ceres.data.Board
import com.ceres.data.BoardKind
import com.ceres.data.Capital
import com.ceres.data.JsonValue
import com.ceres.data.NewsItem
import com.ceres.data.Quote
import com.ceres.data.RankKind
import com.ceres.data.SearchHit
import com.ceres.data.TrendPoint
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream


internal object Em {

    // ---------------------------------------------------------------- hosts

    /** Batch/snapshot hosts. push2 redirects to push2delay; both are tried, then the numbered pool. */
    val QUOTE_HOSTS = listOf(
        "https://push2.eastmoney.com",
        "https://push2delay.eastmoney.com",
        "https://82.push2.eastmoney.com",
        "https://push2.eastmoney.com" // last resort, second attempt after the others rotated
    )

    /** Historical bars live on a separate cluster. */
    val HIS_HOSTS = listOf(
        "https://push2his.eastmoney.com",
        "https://push2.eastmoney.com"
    )

    const val HOST_SEARCH = "https://searchapi.eastmoney.com"
    const val HOST_NEWS_LIST = "https://np-listapi.eastmoney.com"
    const val HOST_NEWS_FLASH = "https://newsapi.eastmoney.com"
    const val HOST_ZT = "https://push2ex.eastmoney.com"
    const val HOST_RANK_HOT = "https://emappdata.eastmoney.com"

    const val UA =
        "Mozilla/5.0 (Linux; Android 14; V2309A) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    /** quote.eastmoney.com sends this; the API tolerates its absence but rate limits less without it. */
    const val REFERER = "https://quote.eastmoney.com/"

    /**
     * 令牌不够时最多肯等多久（毫秒）。按 [com.ceres.data.gate.SourceRegistry] 的 spec：
     * datacenter 8 QPS → 差一个令牌也就 125ms，等一下比换源便宜；push2 5 QPS → 200ms，
     * 超过 250ms 说明"这一波真发不出去"，此时换腾讯比干等快（腾讯 81ms 就能出数）。
     */

    private const val SHORT_WAIT_MS = 900L

    /** Public read token seen in every eastmoney web request. Not a secret, not per-user. */
    const val UT = "fa5fd1943c7b386f172d6893dbfba10b"
    const val UT_ZT = "7eea3edcaed734bea9cbfc24409ed989"
    const val SEARCH_TOKEN = "D43BF722C8E33BDC906FB84D85E326E8"

    // ------------------------------------------------------------- field sets

    /** ulist.np / clist row fields shared by quotes, rank and constituents. */
    // f104/f105 = 上涨/下跌家数（2026-11-29 实测：clist 与 slist 都会回，以前没点这两个字段，
    // 于是 `Board.upCount` 恒 0、界面只能印「—」。板块卡与短线档的「板块联动只数」都要它。）
    const val LIST_FIELDS =
        "f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f12,f13,f14,f15,f16,f17,f18,f20,f21,f23,f62,f100,f104,f105,f124"

    /** stock/get fields for one symbol: everything [Quote] needs, incl. limit up/down. */
    const val SNAPSHOT_FIELDS =
        // f107 = 市场号（1 沪/0 深/116 港/105-106 美/…）。以前没点它，`snapshotToQuote` 的
        // `market` 只能兜底成 1，于是 `secid` 被拼成 "1.00700"（港股）/ "1.AAPL" 这种串号，
        // 下游按 secid 反查、连板/涨跌幅口径全跟着错（R4 D-02）。
        "f43,f44,f45,f46,f47,f48,f50,f51,f52,f57,f58,f60,f71,f84,f85,f86,f107,f116,f117,f162,f167,f168,f169,f170,f171"

    // ------------------------------------------------------------------ urls

    fun quotesPath(secids: List<String>): String =
        "/api/qt/ulist.np/get?fltt=2&invt=2&ut=$UT&fields=$LIST_FIELDS&secids=" +
            secids.joinToString(",") { encode(it) }

    fun snapshotPath(secid: String): String =
        "/api/qt/stock/get?fltt=2&invt=2&ut=$UT&fields=$SNAPSHOT_FIELDS&secid=" + encode(secid)



    fun fflowPath(secid: String): String =
        "/api/qt/stock/fflow/daykline/get?lmt=0&klt=101&ut=$UT&secid=" + encode(secid) +
            "&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61,f62,f63"

    fun trendsPath(secid: String, days: Int): String =
        "/api/qt/stock/trends2/get?ut=$UT&iscr=0&ndays=$days&secid=" + encode(secid) +
            "&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13" +
            "&fields2=f51,f52,f53,f54,f55,f56,f57,f58&fltt=2&invt=2"

    /** klt: 1/5/15/30/60 minute, 101 day, 102 week, 103 month. fqt: 0 none, 1 qfq, 2 hfq. */
    fun klinePath(secid: String, klt: Int, fqt: Int, limit: Int): String =
        "/api/qt/stock/kline/get?ut=$UT&secid=" + encode(secid) +
            "&klt=$klt&fqt=$fqt&lmt=$limit&end=20500101" +
            "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61&fltt=2&invt=2"

    /** fs: market filters. m:0+t:6 深主板, t:80 创业板, m:1+t:2 沪主板, t:23 科创板. */
    fun clistPath(fs: String, fid: String, page: Int, size: Int, po: Int): String =
        "/api/qt/clist/get?pn=$page&pz=$size&po=$po&np=1&fltt=2&invt=2&ut=$UT&fid=$fid&fs=" +
            encode(fs) + "&fields=$LIST_FIELDS&dect=1"

    fun searchPath(keyword: String, count: Int): String =
        "/api/suggest/get?input=" + encode(keyword) + "&type=14&token=$SEARCH_TOKEN&count=$count"

    /**
     * 个股资讯列表。
     *
     * **`page_size` 实测硬上限 10**（2026-11-22：传 50/200 都只回 10 行、字节数都是 3627B，静默截断），
     * 所以 `limit > 10` 时调用方要按 [pageIndex] 翻页，别指望一次要 20 条能拿到。
     */
    fun stockNewsPath(secid: String, limit: Int, pageIndex: Int = 1): String =
        "/comm/web/getListInfo?client=web&biz=web_news_col&type=1&mTypeAndCode=" + encode(secid) +
            // 注意参数名是 **pageIndex**（驼峰）。写成 `page_index` 不会报错，
            // 但服务端会**静默忽略**、永远返回第一页——2026-11-22 实测（pageIndex=2/3 才能拿到后续条目）。
            "&pageIndex=$pageIndex&page_size=$limit&fields=code,showTime,title,summary,mediaName,uniqueUrl&types=1,20"

    /**
     * 发现页「市场资讯」列表：np-listapi 的「财经导读」栏目（column=345）。
     *
     * 为什么换掉 kuaixun 快讯：`getlist_102_ajaxResult_*` 系列 2026-11-27 起全部 404
     * （返回"页面不存在"HTML），导致发现页资讯**整块取不到**；而 columns 接口
     * 1) 免 Key、2) 支持 `page_index` 真翻页（page_index=2 实测返回不同条目），
     * 正好也是"往下翻页"需要的。
     */
    fun columnsNewsPath(limit: Int, pageIndex: Int, column: Int = 345): String =
        "/comm/web/getNewsByColumns?client=web&biz=web_news_col&column=$column&order=1" +
            "&needInteractData=0&page_index=$pageIndex&page_size=$limit&req_trace=1" +
            "&fields=code,showTime,title,url,mediaName&types=1,20"

    fun flashNewsPath(limit: Int): String =
        "/kuaixun/v1/getlist_102_ajaxResult_${limit}_1_.html"

    /** date = yyyyMMdd of the trading day; push2ex only serves pool lists for real trading days. */
    fun ztPoolPath(date: String, pageSize: Int): String =
        "/getTopicZTPool?ut=$UT_ZT&dpt=wz.ztzt&Pageindex=0&pagesize=$pageSize&sort=fbt%3Aasc&date=$date"

    fun dtPoolPath(date: String, pageSize: Int): String =
        "/getTopicDTPool?ut=$UT_ZT&dpt=wz.ztzt&Pageindex=0&pagesize=$pageSize&sort=fund%3Aasc&date=$date"

    // ---------------------------------------------------------------- boards

    /** clist fs strings for the three board kinds the app shows. */
    fun boardFs(kind: BoardKind): String = when (kind) {
        BoardKind.INDUSTRY -> "m:90+t:2"
        BoardKind.CONCEPT -> "m:90+t:3"
        BoardKind.REGION -> "m:90+t:1"
    }

    fun constituentsFs(boardCode: String): String = "b:$boardCode"


    const val PAGE_MAX = 100

    /**
     * 个股 → 所属板块反查（`slist/get?spt=3`）。实测 2026-11-28：20/20 命中、单只 0.119–0.168s。
     *
     * `pz` 必须 ≥ `total`：`116.00700` total=53，`pz=50` 会少 3 行（港美板块比 A 股多）。
     * 上限与 `clist` 一样是 100，所以固定 100 一次拿完，**别翻页也别缩小**。
     *
     * 与 `clist` 的区别：这边是"这只票属于哪些板块"（每行一个板块，`f12=BKxxxx`/`f13=90|201|202`/
     * `f14=板块名`），不是"这个板块有哪些票"。指数回 `{"rc":102,"data":null}` —— 那是
     * "指数没有所属板块"，不是"取不到"，调用方要分开判。
     */
    fun slistBoardsPath(secid: String, page: Int = 1, size: Int = 100): String =
        "/api/qt/slist/get?spt=3&fltt=2&invt=2&ut=$UT&secid=" + encode(secid) +
            "&pn=$page&pz=$size&np=1&fields=$SLIST_FIELDS"

    /**
     * `slist` 要的字段。
     *
     * 2026-11-29 修正：旧注释写"`slist` 不给涨跌家数"，那是**因为请求里没点这个字段**，不是源没有。
     * 实测（`secid=1.600519`，加 `f104/f105` 后）：
     * ```
     * {"f3":2.95,"f12":"BK0438","f13":90,"f14":"食品饮料","f104":119,"f105":12}
     * {"f3":2.38,"f12":"BK1277","f13":90,"f14":"白酒Ⅱ","f104":19,"f105":1}
     * ```
     * 而 `constituentsFull("BK0438")` 逐条数出来的上涨家数正好也是 119 —— 两个独立算法对得上。
     * 这一列是**白拿**的（同一次请求，不多打网），短线档的「板块联动只数」就靠它。
     */
    const val SLIST_FIELDS = "f12,f13,f14,f19,f3,f62,f104,f105,f128,f136"

    /**
     * `slist` 行 → [Board]。
     *
     * 映射：`f12` 板块码 / `f14` 板块名 / `f3` 板块涨幅 / `f104` 上涨家数 / `f105` 下跌家数 /
     * `f128` 领涨股 / `f136` 领涨股涨幅 / `f62` 主力净流入。
     *
     * 缺字段时 `upCount=0` 仍表示"这份数据没有这一列"（`Cache` 与 `SkeletonStore` 都按这个约定存），
     * UI 侧只在 `upCount > 0` 时展示家数。
     */
    fun slistBoards(root: JsonValue?): List<Board> = diffRows(root).mapNotNull { row ->
        val code = row.str("f12")
        val name = row.str("f14")
        if (code.isEmpty() && name.isEmpty()) return@mapNotNull null
        Board(
            code = code,
            name = name,
            // f13=90 是板块市场，非类别。实测 000333、600519：f19 对应 m:90+t:1/2/3。
            boardKind = if (row.get("f13")?.asIntOr(-1) == 90) when (row.get("f19")?.asIntOr(-1)) {
                1 -> BoardKind.REGION
                2 -> BoardKind.INDUSTRY
                3 -> BoardKind.CONCEPT
                else -> null
            } else null,
            pct = row.num("f3"),
            upCount = row.get("f104")?.asIntOr(0) ?: 0,
            downCount = row.get("f105")?.asIntOr(0) ?: 0,
            leaderName = row.str("f128"),
            leaderPct = row.num("f136"),
            netInflow = row.num("f62"),
            // 取数时刻：板块页要印「数据 HH:mm」。旧写法一律 0 → 页面只能说"共 N 个"，

            at = System.currentTimeMillis(),
        )
    }

    /** `slist` 的分类号：这是"交易所自己的行业分类"，A 股/港/美三套口径不通用。 */
    fun slistClassOf(root: JsonValue?): Int =
        diffRows(root).firstOrNull()?.get("f13")?.asIntOr(-1) ?: -1

    val A_SHARE_FS = "m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23"

    /** fid used by each rank kind (f3 pct, f8 turnover, f6 amount, f62 main net inflow). */
    fun rankFid(kind: RankKind): String = when (kind) {
        RankKind.GAINERS -> "f3"
        RankKind.LOSERS -> "f3"       // po=0
        RankKind.TURNOVER -> "f8"
        RankKind.AMOUNT -> "f6"
        RankKind.NET_INFLOW -> "f62"
    }

    fun rankPo(kind: RankKind): Int = if (kind == RankKind.LOSERS) 0 else 1

    // --------------------------------------------------------------- parsing

    /** Pulls the `data.diff` array out of ulist.np / clist responses (ulist returns an object keyed by index in some builds). */
    fun diffRows(root: JsonValue?): List<JsonValue> {
        val diff = root?.path("data", "diff") ?: return emptyList()
        val direct = diff.asArray()
        if (direct.isNotEmpty()) return direct
        // some responses hand back {"0":{...},"1":{...}}
        return diff.asObject().values.toList()
    }

    /** One ulist/clist row -> Quote. Units: price already decimal (fltt=2), volume 手, amount 元, caps 元. */
    fun rowToQuote(row: JsonValue, secidFallback: String = ""): Quote {
        val code = row.str("f12")
        val market = row.get("f13")?.asIntOr(-1) ?: -1
        val secid = if (code.isNotEmpty() && market >= 0) "$market.$code" else secidFallback
        val price = row.num("f2")
        val prev = row.num("f18")
        return Quote(
            secid = secid,
            code = code.ifEmpty { secidFallback.substringAfter('.', "") },
            name = row.str("f14"),
            price = price,
            prevClose = prev,
            open = row.num("f17", price),
            high = row.num("f15", price),
            low = row.num("f16", price),
            volume = row.num("f5"),
            amount = row.num("f6"),
            // f62 主力净流入（fltt=2 → 元）。只对"资金流榜"有意义，其他榜单这一列也可能是数字，
            // 这里只负责落库，是否使用由 rank() 决定。
            netInflow = row.num("f62"),
            turnover = row.num("f8"),
            pe = row.num("f9"),
            pb = row.num("f23"),
            marketCap = row.num("f20"),
            floatCap = row.num("f21"),
            amplitude = row.num("f7"),
            limitUp = 0.0,
            limitDown = 0.0,

            // 这个字段一直在 `LIST_FIELDS`（第 94 行）里问着，`rowToQuote` 却从来没读过 ——
            // 于是东财腿赢下来的每一帧 `fetchedAt` 都是 0。同一天发现的第三个同型缺陷
            // （腾讯 19 位/14 位、新浪拆两字段、东财 f124 没读）。
            // 解析走 `QuoteTimes.fromUnixSeconds`，非法/0 值一律回 0，绝不拿 now 顶替。
            quoteAt = QuoteTimes.fromUnixSeconds(row.num("f124")),
            // 停牌判定走唯一函数（不然同一只停牌转债在腾讯腿"停牌"、在这条腿"正常收盘"）。
            suspended = com.ceres.data.Tradeless.ofSessionAware(
                price, row.num("f18"), row.num("f5"), row.num("f6"),
            ),
        )
    }

    /** stock/get -> Quote, including 涨停/跌停 (f51/f52) and 总股本/流通股本. */
    fun snapshotToQuote(d: JsonValue): Quote {
        val code = d.str("f57")
        val market = d.get("f107")?.asIntOr(-1).takeIf { it != null && it >= 0 }
            ?: if (code.length >= 6) 1 else 0
        val price = d.num("f43")
        val prev = d.num("f60")
        val vol = d.num("f47")
        val amount = d.num("f48")
        val turnover = d.num("f168")
        val amplitude = d.num("f171")
        return Quote(
            secid = "$market.$code",
            code = code,
            name = d.str("f58"),
            price = price,
            prevClose = prev,
            open = d.num("f46", price),
            high = d.num("f44", price),
            low = d.num("f45", price),
            volume = vol,
            amount = amount,
            turnover = turnover,
            pe = d.num("f162"),
            pb = d.num("f167"),
            marketCap = d.num("f116"),
            floatCap = d.num("f117"),
            amplitude = amplitude,
            limitUp = d.num("f51"),
            limitDown = d.num("f52"),
            suspended = com.ceres.data.Tradeless.ofSessionAware(price, prev, vol, amount),
        )
    }

    /** trends2 rows: "2026-11-20 09:30,open,close,high,low,vol(手),amount(元),avg". */
    fun trendsToPoints(root: JsonValue?, days: Int): List<TrendPoint> {
        val rows = root?.path("data", "trends")?.asArray() ?: return emptyList()
        val out = ArrayList<TrendPoint>(rows.size)
        for (r in rows) {
            val line = r.asStringOrNull() ?: continue
            val p = line.split(',')
            if (p.size < 8) continue
            val stamp = p[0].trim()                 // "2026-11-20 09:30"
            var time = if (stamp.length >= 16) stamp.substring(11, 16) else stamp
            if (days > 1 && stamp.length >= 10) time = stamp.substring(5, 10) + " " + time  // 5日: 11-20 09:30
            out.add(
                TrendPoint(
                    time = time,
                    price = FastDouble.parse(p[2]) ?: 0.0,   // close/最新价
                    avg = FastDouble.parse(p[7]) ?: 0.0,     // 均价线
                    volume = FastDouble.parse(p[5]) ?: 0.0   // 手
                )
            )
        }
        return out
    }

    /** kline rows: date,open,close,high,low,vol(手),amount(元),amplitude%,pct%,change,换手%. */
    fun klinesToBars(root: JsonValue?): List<Bar> {
        val rows = root?.path("data", "klines")?.asArray() ?: return emptyList()
        val out = ArrayList<Bar>(rows.size)
        for (r in rows) {
            val line = r.asStringOrNull() ?: continue
            val p = line.split(',')
            if (p.size < 6) continue
            out.add(
                Bar(
                    date = p[0],
                    open = FastDouble.parse(p[1]) ?: 0.0,
                    close = FastDouble.parse(p[2]) ?: 0.0,
                    high = FastDouble.parse(p[3]) ?: 0.0,
                    low = FastDouble.parse(p[4]) ?: 0.0,
                    volume = FastDouble.parse(p[5]) ?: 0.0,
                    amount = if (p.size > 6) FastDouble.parse(p[6]) ?: 0.0 else 0.0,
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                )
            )
        }
        return out
    }

    /** clist rows -> Board (板块). f12 code (BK0475), f14 name, f3 pct, f6 amount(成交额), f104 up, f105 down, f128 leader, f136 net inflow. */
    fun rowsToBoards(rows: List<JsonValue>): List<Board> = rows.map { row ->
        Board(
            code = row.str("f12"),
            name = row.str("f14"),
            pct = row.num("f3"),
            upCount = row.get("f104")?.asIntOr(0) ?: 0,
            downCount = row.get("f105")?.asIntOr(0) ?: 0,
            leaderName = row.str("f128"),
            leaderPct = row.num("f136"),
            netInflow = row.num("f62"),
            amount = row.num("f6"),
            // 同上：取数时刻（板块页的「数据 HH:mm」用它）
            at = System.currentTimeMillis(),
        )
    }

    /** stock/get(data) -> Capital. 缺字段用 NaN 表示，全缺则返回 null（由调用方走兜底）。 */

    fun parseCapitalDayKline(secid: String, d: JsonValue?): Capital? {
        val rows = d?.path("klines")?.asArray() ?: return null
        val last = rows.lastOrNull()?.asStringOrNull() ?: return null
        val c = last.split(',')
        if (c.size < 6) return null
        fun at(i: Int): Double = FastDouble.parse(c.getOrNull(i)?.trim()) ?: Double.NaN
        val main = at(1)
        val small = at(2)
        val med = at(3)
        val large = at(4)
        val sup = at(5)
        if (main.isNaN() && sup.isNaN() && large.isNaN()) return null
        val s = if (sup.isNaN()) 0.0 else sup
        val l = if (large.isNaN()) 0.0 else large
        return Capital(
            secid = secid,
            mainNet = if (main.isNaN()) s + l else main,
            superNet = s,
            largeNet = l,
            mediumNet = if (med.isNaN()) 0.0 else med,
            smallNet = if (small.isNaN()) 0.0 else small,
            source = "东方财富·主力净流入",
            origin = "em",
        )
    }

    fun parseCapital(secid: String, d: JsonValue?): Capital? {
        if (d == null) return null
        val main = d.num("f62", Double.NaN)
        val sup = d.num("f66", Double.NaN)
        val large = d.num("f72", Double.NaN)
        val medium = d.num("f78", Double.NaN)
        val small = d.num("f84", Double.NaN)
        if (main.isNaN() && sup.isNaN() && large.isNaN() && medium.isNaN() && small.isNaN()) return null
        val s = if (sup.isNaN()) 0.0 else sup
        val l = if (large.isNaN()) 0.0 else large
        return Capital(
            secid = secid,
            mainNet = if (main.isNaN()) s + l else main,
            superNet = s,
            largeNet = l,
            mediumNet = if (medium.isNaN()) 0.0 else medium,
            smallNet = if (small.isNaN()) 0.0 else small,
            source = "东方财富·主力净流入",
            origin = "em",
        )
    }

    /** searchapi suggest rows -> SearchHit. QuoteID is the secid ("1.600519" / "105.AAPL"). */
    fun suggestToHits(root: JsonValue?): List<SearchHit> {
        val rows = root?.path("QuotationCodeTable", "Data")?.asArray() ?: return emptyList()
        val out = ArrayList<SearchHit>(rows.size)
        for (r in rows) {
            val secid = r.str("QuoteID")
            if (secid.isEmpty()) continue
            out.add(
                SearchHit(
                    secid = secid,
                    code = r.str("Code"),
                    name = r.str("Name"),
                    market = r.str("SecurityTypeName"),
                    pinyin = r.str("PinYin")
                )
            )
        }
        return out
    }

    /** np-listapi 个股资讯 -> NewsItem. */
    fun stockNews(root: JsonValue?): List<NewsItem> {
        val rows = root?.path("data", "list")?.asArray() ?: return emptyList()
        return rows.mapNotNull { r ->
            val title = r.str("Art_Title").ifEmpty { return@mapNotNull null }
            NewsItem(
                id = r.str("Art_Code"),
                title = title,
                summary = r.str("Art_Summary"),
                // 媒体名**真的没有**：`getListInfo` 的响应行只有
                // `Art_ShowTime / Art_Code / Np_dst / Art_Title / Art_SortStart / Art_OriginUrl / Art_Url`，
                // 就算在 `fields` 里点 `mediaName`/`Art_MediaName` 也不会多出一列（2026-11-29 实测，
                // 加 `type=2`/`type=20`/换 `page_size` 都不变）。以前这里默认填「东方财富」，

                // 而且把"东财聚合"说成了"这篇报道来自东方财富"（不实）。
                // 现在留空：界面只在有时才印（见 `StockScreen` 的资讯行），正文页打开后
                // 由 `NewsArticleFetcher` 从原文里取真来源（实测「财联社」）。
                source = r.str("Art_MediaName"),
                time = shortTime(r.str("Art_ShowTime")),
                url = r.str("Art_Url").ifEmpty { r.str("Art_OriginUrl") }
            )
        }
    }

    /** columns 接口（发现页市场资讯）：字段是 `title/url/showTime/mediaName`，**不是** `Art_*` 前缀。 */
    fun columnsNews(root: JsonValue?): List<NewsItem> {
        val rows0 = root?.path("data", "list")?.asArray() ?: return emptyList()
        // 接口按栏目顺序给（实测 20 条里 9 处时间回退）；与个股资讯同口径按 showTime 降序（B-07，合入自方案A）。
        val rows = rows0.sortedByDescending { it.str("showTime") }
        return rows.mapNotNull { r ->
            val title = r.str("title").trim()
            val url = r.str("url")
            if (title.isEmpty() || url.isEmpty()) return@mapNotNull null
            NewsItem(
                id = r.str("code"),
                title = title,
                summary = r.str("summary"),
                source = r.str("mediaName", "东方财富"),
                time = shortTime(r.str("showTime")),
                url = url,
            )
        }
    }

    /** 7x24 全市场快讯: `var ajaxResult={"LivesList":[{...}]}`. */
    fun flashNews(root: JsonValue?): List<NewsItem> {
        val rows = root?.path("LivesList")?.asArray() ?: return emptyList()
        return rows.mapNotNull { r ->
            val title = r.str("title").ifEmpty { r.str("digest").ifEmpty { return@mapNotNull null } }
            NewsItem(
                id = r.str("newsid").ifEmpty { r.str("id") },
                title = title,
                summary = r.str("digest"),
                source = r.str("mediaName", "快讯"),
                time = shortTime(r.str("showtime")),
                url = r.str("url_unique").ifEmpty { r.str("url_w") }
            )
        }
    }

    /** "2026-11-21 08:27:00" -> "11-21 08:27"; passes anything shorter through. */
    fun shortTime(raw: String): String {
        val s = raw.trim()
        if (s.length >= 16) return s.substring(5, 16)
        return s
    }

    // ---------------------------------------------------------------- HTTP

    /**
     * GET with UA/Referer, gzip and explicit charset. Returns null on any failure (the repository turns
     * that into Result.Err, never into zeroed data).
     */
    /** 请求时间轴上的短标签：只取路径末尾一段（`…/api/qt/trends2/get` → `trends2`）。 */
    internal fun tagOf(url: String): String {
        val path = url.substringBefore('?').substringAfter("://").substringAfter('/')
        val parts = path.split('/').filter { it.isNotEmpty() }
        return when {
            parts.size >= 2 && parts[parts.size - 2] == "get" -> parts[parts.size - 3].ifEmpty { parts.last() }
            parts.isNotEmpty() -> parts.last()
            else -> "http"
        }
    }

    /**
     * 日志用的标签：优先用 [tagOf] 的语义名（`kline`/`trends2`/`ulist.np`…），
     * 但 datacenter 那种 `/api/data/v1/get` 会被 [tagOf] 归成没信息量的 `get`，
     * 探针里 9 条 NET 记录全叫 `get` 根本认不出是谁 —— 所以退化时改用 `host/短路径`。
     */
    internal fun logTagOf(url: String): String {
        val t = tagOf(url)
        if (t != "get" && t != "http" && t.length > 2) return t
        val host = url.substringAfter("://").substringBefore('/')
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?')
        val short = if (path.length > 22) path.substring(0, 22) else path
        return if (short.isEmpty()) host else host + "/" + short
    }

    fun httpGet(
        url: String,
        referer: String = REFERER,
        charset: Charset = Charsets.UTF_8,
        timeoutMs: Int = 0,

        interactive: Boolean = true,
        /** 这一次请求塞了几个符号（批量报价腿要传 `secids.size`，单标的 1）。见 `tryAcquire` 的 KDoc。 */
        cost: Int = 1,
    ): String? {
        // 运行日志埋点（v1.9）：这是东财/全球行情/资讯正文共用的唯一 HTTP 出口，
        // 所以只在这里记一次就能覆盖绝大多数请求；循环里的批量请求走 RuntimeLog.batch()。
        val tag = logTagOf(url)
        val t0 = System.nanoTime()
        var bytes = 0
        var ok = false
        // 按源限速（v1.9.7）：同一条出口下面挂着三类完全不同的服务端——
        // datacenter-web 是 CDN（40 QPS 突发都过），push2his/push2 是路径级 WAF（1 QPS 就开始断连）。
        // 这里按主机名查出 spec 再决定"现在能不能发"，比全局一个并发数有意义得多。
        val spec = com.ceres.data.gate.SourceRegistry.forHost(url)
        // 端点类别（行情/K线/分时/榜单/排行/板块/资讯/其它）：冷却与限速按"源 + 类别"分桶，
        // 这样 push2 的行情端点被 WAF 断连时，同 host 的 clist 榜单不会被一起拖黑（见 SourceScheduler.EndpointClass）。
        val cls = classify(url)
        if (spec != null && !throttleOk(spec, cls, tag, interactive, cost)) return null
        try {
            // 同源并发闸（v1.9.9）：实测"12 路并发同时啃同一个源"会把失败率从 4.8% 打到 57%，
            // 所以同一 spec 的并发上限由 SourceSpec.maxConcurrency 决定（默认 1，腾讯 3、东财 CDN 2）。
            // 拿不到许可就直接放弃这次（返回 null 让调用方换源），不在这里干等——等待也会拖长首屏。

            // 为什么需要它：`sina-us-bar` 一次回 943KB 全历史，5s 读超时下会被判失败，然后 60s 整桶冷却——
            // 个股一挂，指数跟着挂；而 `SINA_US_BAR.timeoutMs = 15_000` 以前是**装饰品**（没人读它）。
            val effTimeout = if (timeoutMs > 0) timeoutMs else maxOf(
                com.ceres.data.perf.NetPrefs.timeoutMs(),
                spec?.timeoutMs ?: 0,
            )
            val gated: String? = if (spec == null) {
                com.ceres.data.axdata.NetGate.call(tag) {
                    httpGetRaw(url, referer, charset, effTimeout, onBytes = { bytes = it })
                }
            } else {
                com.ceres.data.gate.ConcurrencyGate.withSourceBlocking(spec.id) {
                    com.ceres.data.axdata.NetGate.call(tag) {
                        httpGetRaw(url, referer, charset, effTimeout, onBytes = { bytes = it })
                    }
                }
            }
            ok = gated != null
            return gated
        } catch (t: Throwable) {
            if (com.ceres.data.diag.RuntimeLog.enabled) com.ceres.data.diag.RuntimeLog.warn(tag, t)
            throw t
        } finally {
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    tag,
                    if (bytes > 0) charset.name() else "no-body",
                    (System.nanoTime() - t0) / 1_000_000,
                    bytes,
                    ok,
                )
            }
            // R4 B-03：被自己拒发（`NetGate` 分级/总池满、`ConcurrencyGate` 按源并发满）返回的 null
            // 是"我们主动放弃"，不是"源不可用"。以前一并 `report(ok=false)`，于是并发一高就自咬冷却。
            val refused = !ok && (com.ceres.data.axdata.NetGate.wasRefused() ||
                com.ceres.data.gate.ConcurrencyGate.wasRefused())
            if (refused && spec != null) com.ceres.data.gate.SourceScheduler.releaseGrant(spec)
            if (spec != null && !refused) {

                // 不带的话请求只记进 `(源, 类别)` 桶，而命中率的分子 `wins` 是 `(源, 数据集)` 的——
                // 分母取的是"这条源在所有数据集上的总请求数"，分子只认它赢的那一个数据集，
                // 于是一条同时服务报价/K线/分时的源（腾讯）会显示成「51 次 · 0%」。
                com.ceres.data.gate.SourceScheduler.report(
                    spec, cls, ok, (System.nanoTime() - t0) / 1_000_000, tag,
                    dataset = com.ceres.data.gate.SourceScheduler.datasetOf(),
                )
            }
        }
    }

    /**
     * 取令牌：能立刻发就 true；只差一点点（[SHORT_WAIT_MS] 内）就短暂等一下；
     * 差太多、或本源正在冷却（比如 push2 刚被断连，封 5 分钟）就返回 false，
     * 让调用方**立刻**换下一个源——首屏宁可少一个源，也不要多等半秒。
     *
     * 为什么在这里睡：`httpGet` 是阻塞函数（HttpURLConnection），调用方都在后台线程（NetGate/Pools.net），
     * 所以在这一层 sleep 不会卡 UI。UI 线程不许进这条路径（RuntimeLog 里 mainThreadIo 会记账）。
     */
    private fun throttleOk(
        spec: com.ceres.data.gate.SourceSpec,
        cls: com.ceres.data.gate.SourceScheduler.EndpointClass,
        tag: String,
        interactive: Boolean = true,
        cost: Int = 1,
    ): Boolean {

        // 不能像以前那样统一返回 null 让调用方写 "unreachable" —— 那是把"被自己拒发"伪装成"网络不可达"。
        val d = com.ceres.data.gate.SourceScheduler.tryAcquire(spec, cls, interactive = interactive, cost = cost)
        if (d.allowed) return true
        val why = d.reason ?: "限速拒发"
        com.ceres.data.diag.RuntimeLog.warn("gate", "$tag 未发出：$why")
        return false
    }


    fun circuitOpen(): Boolean = EmCircuit.isOpen()

    /** 最近一次被闸门拒发的原因（线程本地）。`httpGet` 返回 null 后调用方可读它写进 note。 */
    fun blockedReason(): String? = com.ceres.data.gate.SourceScheduler.peekReject()

    /**
     * URL → 端点类别。按"服务端怎么限流"分类，不按业务概念：
     * push2 的行情/K线/分时是一族（都容易被 WAF 断），clist 榜单是另一套限流，datacenter 是 CDN。
     */
    internal fun classify(url: String): com.ceres.data.gate.SourceScheduler.EndpointClass {
        val u = url.lowercase()
        return when {
            u.contains("/api/qt/ulist") || u.contains("qt/stock/get") ||
                u.contains("qt/slist") -> com.ceres.data.gate.SourceScheduler.EndpointClass.QUOTE
            u.contains("kline/get") || u.contains("fqkline") || u.contains("getklinedata") ||
                u.contains("getdailyk") -> com.ceres.data.gate.SourceScheduler.EndpointClass.KLINE
            u.contains("trends2") || u.contains("minute/query") || u.contains("usminute") ->
                com.ceres.data.gate.SourceScheduler.EndpointClass.TREND
            u.contains("clist/get") -> com.ceres.data.gate.SourceScheduler.EndpointClass.LIST
            u.contains("getHQNodeData") || u.contains("gethqnodestockcount") ->
                com.ceres.data.gate.SourceScheduler.EndpointClass.RANK
            u.contains("newsinahy") || u.contains("newfljk") -> com.ceres.data.gate.SourceScheduler.EndpointClass.BOARD
            // 2026-11-24 新增两条腿：不归类的话会落进 OTHER 桶，腿表永远显示"未测"，
            // 而且和报价共用冷却 —— 五档挂了会把报价一起封掉。
            u.contains("getquotation") -> com.ceres.data.gate.SourceScheduler.EndpointClass.QUOTE   // 百度五档
            u.contains("/v6/time/") -> com.ceres.data.gate.SourceScheduler.EndpointClass.TREND        // 同花顺分时
            u.contains("getlistinfo") || u.contains("kuaixun") -> com.ceres.data.gate.SourceScheduler.EndpointClass.NEWS
            // 腾讯/新浪的行情快照：URL 里没有东财那套路径关键字，必须显式认，
            // 否则它们的统计会落到 OTHER 桶，腿表里"报价腿"永远是"未测"（账对不上）。
            u.contains("qt.gtimg.cn") || u.contains("hq.sinajs.cn") ->
                com.ceres.data.gate.SourceScheduler.EndpointClass.QUOTE
            else -> com.ceres.data.gate.SourceScheduler.EndpointClass.OTHER
        }
    }

    /**
     * [timeoutMs] > 0 时用它同时作连接与读取超时（毫秒）。行情路径传 3000：
     * 一个源卡 3 秒就该让位给下一个源，而不是等 8+12 秒把整页拖死。
     */
    private fun httpGetRaw(
        url: String,
        referer: String,
        charset: Charset,
        timeoutMs: Int,
        onBytes: (Int) -> Unit = {},
    ): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"

                connectTimeout = if (timeoutMs > 0) timeoutMs else com.ceres.data.perf.NetPrefs.timeoutMs()
                readTimeout = if (timeoutMs > 0) timeoutMs else com.ceres.data.perf.NetPrefs.timeoutMs()
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", referer)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val stream: InputStream = conn.inputStream
            val raw = when (val enc = conn.contentEncoding) {
                null -> stream
                else -> if (enc.lowercase().contains("gzip")) GZIPInputStream(stream) else stream
            }
            val bytes = raw.use { readAll(it) }
            if (bytes.isEmpty()) return null
            onBytes(bytes.size)
            return String(bytes, charset)
        } catch (t: Throwable) {
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (ignored: Throwable) {
            }
        }
    }

    fun httpPostJson(url: String, body: String, referer: String): String? {
        val tag = logTagOf(url)
        val t0 = System.nanoTime()
        var bytes = 0
        var ok = false
        try {
            val r = com.ceres.data.axdata.NetGate.call(tag) {
                httpPostJsonRaw(url, body, referer, onBytes = { bytes = it })
            }
            ok = r != null
            return r
        } catch (t: Throwable) {
            if (com.ceres.data.diag.RuntimeLog.enabled) com.ceres.data.diag.RuntimeLog.warn(tag, t)
            throw t
        } finally {
            if (com.ceres.data.diag.RuntimeLog.enabled) {
                com.ceres.data.diag.RuntimeLog.event(
                    com.ceres.data.diag.RuntimeLog.Kind.NET,
                    tag + "(POST)",
                    if (bytes > 0) "json" else "no-body",
                    (System.nanoTime() - t0) / 1_000_000,
                    bytes,
                    ok,
                )
            }
        }
    }

    private fun httpPostJsonRaw(url: String, body: String, referer: String, onBytes: (Int) -> Unit = {}): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = com.ceres.data.perf.NetPrefs.timeoutMs()
                readTimeout = com.ceres.data.perf.NetPrefs.timeoutMs()
                doOutput = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", referer)
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "*/*")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { readAll(it) }
            if (bytes.isEmpty()) return null
            onBytes(bytes.size)
            return String(bytes, Charsets.UTF_8)
        } catch (t: Throwable) {
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (ignored: Throwable) {
            }
        }
    }

    /**
     * Tries each host in order; the first one answering with a non-empty body wins.
     * Each host gets [ATTEMPTS] tries because the push2 edge load-balances over nodes that sometimes
     * reset a connection while its sibling answers normally (observed 2026-11-21).
     */
    fun getFromHosts(
        hosts: List<String>,
        path: String,
        charset: Charset = Charsets.UTF_8,
        timeoutMs: Int = 0,
    ): Pair<String, String>? {
        val totalStart = System.nanoTime()
        var tried = 0
        for (h in hosts) {
            for (attempt in 0 until ATTEMPTS) {
                tried++
                val body = httpGet(h + path, REFERER, charset, timeoutMs)
                if (body != null && body.isNotEmpty()) {
                    // 换源留痕：第一个 host 就成功时不记（否则每条都是噪音），
                    // 只在"换了源"或"重试过"时记一条，说明这次是怎么拿到数据的。
                    if (tried > 1 && com.ceres.data.diag.RuntimeLog.enabled) {
                        com.ceres.data.diag.RuntimeLog.warn(
                            "hosts:" + tagOf(path),
                            "第 $tried 次才成功（host=${h.substringAfter("//").substringBefore('/')}）" +
                                "，前 ${tried - 1} 次失败或空body，累计 ${(System.nanoTime() - totalStart) / 1_000_000}ms",
                        )
                    }
                    return Pair(h, body)
                }
                if (attempt + 1 < ATTEMPTS) {
                    try {
                        Thread.sleep(120L)
                    } catch (ignored: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
        }
        if (com.ceres.data.diag.RuntimeLog.enabled) {
            com.ceres.data.diag.RuntimeLog.warn(
                "hosts:" + tagOf(path),
                "全部 ${hosts.size} 个 host × $ATTEMPTS 次都失败，累计 ${(System.nanoTime() - totalStart) / 1_000_000}ms",
            )
        }
        return null
    }

    private val ATTEMPTS: Int get() = 1 + com.ceres.data.perf.NetPrefs.retryCount

    private fun readAll(input: InputStream): ByteArray {
        val buf = ByteArrayOutputStream(16 * 1024)
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    // ------------------------------------------------------------- helpers

    fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    /** "1.600519" -> "sh600519"; used for the tencent/sina fallbacks. */
    fun toTencentCode(secid: String): String? {
        val market = secid.substringBefore('.')
        val code = secid.substringAfter('.')
        return when (market) {
            "1" -> "sh$code"
            // 北交所挂在东财的"深市"市场号下，但腾讯/新浪要用 bj 前缀：
            // 实测 q=bj920002 → 万达轴承 40.44（而 q=sz920002 查不到）
            "0" -> if (isBeijing(code)) "bj$code" else "sz$code"
            // 港股：东财 116.00700 → 腾讯 hk00700
            "116" -> "hk$code"
            // 美股：105=纳斯达克 106=纽交所 107=美交所 → 腾讯 usAAPL
            "105", "106", "107" -> "us$code"
            "100" -> when (code) {
                "HSI" -> "hkHSI"
                "NDX" -> "usIXIC"   // eastmoney 100.NDX is the Nasdaq *Composite* (verified 2026-11-21)
                "SPX" -> "usINX"
                "DJIA" -> "usDJI"
                else -> null
            }
            else -> null
        }
    }

    fun toSinaCode(secid: String): String? {
        val market = secid.substringBefore('.')
        val code = secid.substringAfter('.')
        return when (market) {
            "1" -> "sh$code"
            "0" -> if (isBeijing(code)) "bj$code" else "sz$code"
            "116" -> "hk$code"
            // 新浪美股是 gb_ 前缀 + 小写代码：gb_aapl
            "105", "106", "107" -> "gb_" + code.lowercase()
            else -> null
        }
    }

    /**
     * 北交所代码段：43/83/87/88（新老代码）与 92（2024 年后新发）。
     * 这些票在东财的 secid 市场号是 `0`（与深市同号），但行情源要 `bj` 前缀，
     * 混用会让 `quotes()` 把整只票悄悄丢掉（2026-11-22 核对时实测）。
     */
    private fun isBeijing(code: String): Boolean =
        code.startsWith("43") || code.startsWith("83") || code.startsWith("87") ||
            code.startsWith("88") || code.startsWith("92")

    /**
     * 是不是**指数**的 secid。
     *
     * 关键点：`0000xx` 只代表"沪市指数"（市场号 1，如 `1.000001` 上证指数）。
     * 以前不带市场号就直接 `code.startsWith("0000")`，于是深市 `0.000001`（平安银行）、
     * `0.000002`（万科A）这类个股被当成指数 → 同花顺兜底分支被跳过、页面把它们按指数渲染（R4 D-06）。
     */
    fun looksLikeIndex(secid: String): Boolean {
        val market = secid.substringBefore('.')
        val code = secid.substringAfter('.')
        return when (market) {
            "100", "90" -> true                                     // 东财/同花顺自己的全球指数命名空间
            "1" -> code.startsWith("0000") || code == "000688" || code == "000016" || code == "000300"
            "0" -> code.startsWith("3990") || code == "399001" || code == "399006"
            else -> false
        }
    }
}

// =====================================================================================
// Eastmoney circuit breaker.
//
// 实测 2026-11-21：push2 / push2his 全家族（push2、push2delay、1/7/33/82 号池、push2his）在部分
// IDC/机房出网段上是**整体**被 WAF 掐断的（curl http=000，TCP 都没有），而不是个别接口失败。
// 一次 quotes() 会在 4 个 host × 2 次重试上空转 ~0.5-1.5s 才轮到腾讯兜底——这是首屏慢的主因之一。
// 所以：一旦 push2 家族失败，30 秒内直接跳过东财、只问腾讯/新浪；期间只要有任意一次成功就立刻复位。
// =====================================================================================

internal object EmCircuit {

    private val until = java.util.concurrent.atomic.AtomicLong(0L)
    private val trips = java.util.concurrent.atomic.AtomicLong(0L)

    fun isOpen(): Boolean = System.currentTimeMillis() < until.get()

    fun trip(afterMs: Long = 30_000L) {
        trips.incrementAndGet()
        until.set(System.currentTimeMillis() + afterMs)
    }

    fun noteSuccess() {
        until.set(0L)
    }

    fun stats(): String = "eastmoneyCircuit=" + (if (isOpen()) "open" else "closed") + " trips=" + trips.get()
}

// =====================================================================================
// Tencent fallback (GBK). Verified live 2026-11-21 10:47 CST from push2-blocked host.
// =====================================================================================

/**
 * 行情时间解析的**唯一出口**（腾讯/新浪两条快照腿共用）。
 *
 * 放在 Tencent 之外的原因：新浪的报文格式不同（日期与时刻拆成两个字段），
 * 但"合法性校验 + 北京时间换算"必须只有一份实现 —— 上次就是两个解析器各自判长度，
 * 腾讯那侧改格式时整条腿静默失明。判据见 `QuoteTimeProbe`。
 */
internal object QuoteTimes {

/** 北京时间的年月日时分秒 → epoch ms；字段越界（月份 0/13、日 32、时 25…）一律返回 0。 */
internal fun beijing(year: Int, month0: Int, day: Int, h: Int, m: Int, s: Int): Long {
    if (year < 1990 || year > 2100) return 0L
    if (month0 !in 0..11 || day !in 1..31) return 0L
    if (h !in 0..23 || m !in 0..59 || s !in 0..60) return 0L
    val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai")).apply {
        clear()
        set(year, month0, day, h, m, s)
    }
    return cal.timeInMillis
}

/**
 * 新浪把时间拆成两个字段：`f[30]="2026-12-03"`、`f[31]="10:12:57"`。
 *
 * 为什么单独一个函数而不是让调用方拼字符串：拼位置写错一格（`substring(11,19)`）就会
 * 静默退化成 0，而这正是上一次"所有报价没时间戳"的成因 —— 解析必须集中一处，判据才好钉。
 */
/**
 * 东财 `f124` 秒级 unix 时间戳 → epoch ms。
 *
 * 判空口径：`<= 0` 或明显不在合理区间（1990–2100）一律回 0。
 * 为什么要有区间校验：东财有时给 `0` 或 `-1`（字段缺失），把它乘 1000 当 1970 年，
 * 界面会显示"更新于 1970"，比不显示更糟。绝不用 `System.currentTimeMillis()` 顶替。
 */
internal fun fromUnixSeconds(sec: Double): Long {
    if (sec <= 0.0) return 0L
    val ms = (sec * 1000.0).toLong()
    val lo = 631152000000L   // 1990-01-01
    val hi = 4102444800000L  // 2100-01-01
    return if (ms in lo until hi) ms else 0L
}

internal fun quoteAtOfDateAndTime(date: String?, time: String?): Long {
    val d = date?.trim().orEmpty()
    val t = time?.trim().orEmpty()
    if (d.length != 10 || d[4] != '-' || d[7] != '-') return 0L
    if (t.length != 8 || t[2] != ':' || t[5] != ':') return 0L
    return runCatching {
        beijing(
            d.substring(0, 4).toInt(), d.substring(5, 7).toInt() - 1, d.substring(8, 10).toInt(),
            t.substring(0, 2).toInt(), t.substring(3, 5).toInt(), t.substring(6, 8).toInt(),
        )
    }.getOrDefault(0L)
}
}
