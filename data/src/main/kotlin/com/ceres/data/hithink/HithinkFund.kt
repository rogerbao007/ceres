package com.ceres.data.hithink

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result


internal object HithinkFund {

    // ------------------------------------------------------------ 上限（我们自己的夹取）

    /**
     * 个股异动原因：文档写「去重前最多 50 个 token」，超了返回 `code=1003`。
     * 我们**先夹取再发**，不靠服务端报错来发现"多传了"（报错会让整批白跑一次）。
     */
    const val ANOMALY_MAX = 50

    /** 基金快照：文档写单请求最多 100 个 thscode。 */
    const val FUND_SNAPSHOT_MAX = 100

    // ------------------------------------------------------------ 基金：区间收益

    /**
     * `GET /api/fund/performance/returns?thscode=…`
     *
     * 文档样例（**未实测**）：`item[]` 里有 `return_month/return_week/return_tmonth/return_hyear/
     * return_year/return_twoyear/return_tyear/return_fyear/return_nowyear/return_now`，
     * 另有 `peer_average_*`（同类平均）与 `rank_* / rank_total_*`（排名/总数）。
     * **全部是"百分数原值"**（`-3.33` 表示 −3.33%），不是小数。
     */
    suspend fun returns(client: HithinkClient, key: String?, thscode: String): Result<FundReturns> {
        val data = when (val r = client.call(key, "/api/fund/performance/returns",
            mapOf("thscode" to thscode))) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val row = client.rowsOf(data, "item").firstOrNull()
            ?: return Result.Err("同花顺没给这只基金的区间收益（$thscode）")
        return Result.Ok(parseReturns(row))
    }

    /** 把一行 `returns` 摊平：周期名 → 值。`null` = 该周期没给（新基金常见）。 */
    internal fun parseReturns(row: JsonValue): FundReturns {
        fun pct(base: String): Double? = num(row, "return_$base", "return$base")
        fun peer(base: String): Double? = num(row, "peer_average_$base", "peer_${base}_average")
        fun rank(base: String): Int? = num(row, "rank_$base")?.toInt()
        fun total(base: String): Int? = num(row, "rank_total_$base", "total_$base")?.toInt()
        val periods = listOf("week", "month", "tmonth", "hyear", "year", "twoyear", "tyear", "fyear", "nowyear", "now")
        return FundReturns(
            pct = periods.mapNotNull { p -> pct(p)?.let { p to it } }.toMap(),
            peerPct = periods.mapNotNull { p -> peer(p)?.let { p to it } }.toMap(),
            rank = periods.mapNotNull { p -> rank(p)?.let { p to it } }.toMap(),
            rankTotal = periods.mapNotNull { p -> total(p)?.let { p to it } }.toMap(),
        )
    }

    // ------------------------------------------------------------ 基金：最大回撤

    /**
     * `GET /api/fund/performance/drawdowns?thscode=…`
     *
     * 文档样例（**未实测**）：`item[0]` 里 `week/month/tmonth/hyear/year/twoyear/tyear/fyear/
     * nowyear/now`，**值是负数**（`-12.5` = 近一年最大回撤 12.5%）。
     * 也有 `thscode`/`ticker`。注意键名**没有** `return_` 前缀，与 returns 不同。
     */
    suspend fun drawdowns(client: HithinkClient, key: String?, thscode: String): Result<FundDrawdowns> {
        val data = when (val r = client.call(key, "/api/fund/performance/drawdowns",
            mapOf("thscode" to thscode))) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val row = client.rowsOf(data, "item").firstOrNull()
            ?: return Result.Err("同花顺没给这只基金的回撤（$thscode）")
        return Result.Ok(parseDrawdowns(row))
    }

    internal fun parseDrawdowns(row: JsonValue): FundDrawdowns {
        val periods = listOf("week", "month", "tmonth", "hyear", "year", "twoyear", "tyear", "fyear", "nowyear", "now")
        return FundDrawdowns(
            maxDownPct = periods.mapNotNull { p -> num(row, p, "drawdown_$p")?.let { p to it } }.toMap(),
        )
    }

    // ------------------------------------------------------------ 基金：行业配置

    /**
     * `GET /api/fund/portfolio/industry-allocation?thscode=…`
     *
     * 文档样例（**未实测**）：`item[]` 每行 `report_period`（如 `2026Q2`）、`industry_name`、
     * `ratio_pct`（百分数原值）。**同一报告期可能多行**，调用方按 `reportPeriod` 分组。
     */
    suspend fun industryAllocation(
        client: HithinkClient,
        key: String?,
        thscode: String,
    ): Result<List<FundIndustrySlice>> {
        val data = when (val r = client.call(key, "/api/fund/portfolio/industry-allocation",
            mapOf("thscode" to thscode))) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val rows = client.rowsOf(data, "item")
        // 空行不是错：指数基金/债基常常没有行业配置，这时返回空列表（known=true 的语义在调用方）。
        return Result.Ok(rows.mapNotNull { r ->
            val name = str(r, "industry_name", "industry") ?: return@mapNotNull null
            FundIndustrySlice(
                reportPeriod = str(r, "report_period", "reportPeriod").orEmpty(),
                industry = name,
                ratioPct = num(r, "ratio_pct", "ratio") ?: return@mapNotNull null,
            )
        })
    }

    // ------------------------------------------------------------ 基金：基金经理详情


    suspend fun managerDetail(
        client: HithinkClient,
        key: String?,
        managerId: String,
    ): Result<FundManagerProfile> {
        val data = when (val r = client.call(key, "/api/fund/managers/detail",
            mapOf("manager_id" to managerId))) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val row = client.rowsOf(data, "item").firstOrNull()
            ?: return Result.Err("同花顺没给这位基金经理的详情（$managerId）")
        return Result.Ok(
            FundManagerProfile(
                managerId = str(row, "manager_id", "id") ?: managerId,
                name = str(row, "name", "manager_name").orEmpty(),
                workTime = str(row, "work_time", "workTime").orEmpty(),
                fundSize = str(row, "fund_size", "fundSize").orEmpty(),
                company = str(row, "company", "company_name").orEmpty(),
                bestReturnPct = num(row, "best_return", "best_return_pct", "max_return"),
                annualizedReturnPct = num(row, "annualized_return", "yearly_return"),
            ),
        )
    }

    // ------------------------------------------------------------ A 股：连板天梯

    /**
     * `GET /api/a-share/special-data/limit-up-ladder`（无入参）
     *
     * 文档样例（**未实测**）：`data.window`（`length/date_list/board_caps`）+ `data.item[]`，
     * 每项 `date` + `boards.{two_board,three_board,four_board,five_board,six_board,seven_over}[]`，
     * 每只 `thscode/ticker/name/board_num/seal_nextday/sign_level`。
     * 这里摊平成一行一只（带 `date` 与 `boardKey`），因为 UI 要的是"按板高分组"的列表。
     */
    suspend fun limitUpLadder(client: HithinkClient, key: String?): Result<LimitUpLadder> {
        val data = when (val r = client.call(key, "/api/a-share/special-data/limit-up-ladder")) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        return Result.Ok(parseLadder(client, data))
    }

    internal fun parseLadder(client: HithinkClient, data: JsonValue): LimitUpLadder {
        val window = data.child("window")
        val dateList = window?.child("date_list")?.asArray()?.mapNotNull { it.asStringOrNull() }.orEmpty()
        val caps = window?.child("board_caps")?.let { c ->
            BOARD_KEYS.mapNotNull { k -> num(c, k)?.let { k to it.toInt() } }.toMap()
        }.orEmpty()
        val rows = ArrayList<LadderRow>()
        for (day in client.rowsOf(data, "item")) {
            val date = str(day, "date").orEmpty()
            val boards = day.child("boards") ?: continue
            for (k in BOARD_KEYS) {
                for (r in boards.child(k)?.asArray() ?: emptyList()) {
                    val code = str(r, "thscode", "ticker") ?: continue
                    rows.add(
                        LadderRow(
                            secid = HithinkClient.secidOf(code) ?: code,
                            code = str(r, "ticker") ?: code.substringBefore('.'),
                            name = str(r, "name").orEmpty(),
                            date = date,
                            boardKey = k,
                            boardNum = num(r, "board_num")?.toInt() ?: boardNumOf(k),
                            sealNextDay = bool(r, "seal_nextday"),
                            signLevel = num(r, "sign_level")?.toInt(),
                        ),
                    )
                }
            }
        }
        return LimitUpLadder(dates = dateList, caps = caps, rows = rows)
    }

    /** `two_board→2` … `seven_over→7`（源没给 `board_num` 时按梯队名兜底，不是补 0）。 */
    private fun boardNumOf(boardKey: String): Int = when (boardKey) {
        "two_board" -> 2
        "three_board" -> 3
        "four_board" -> 4
        "five_board" -> 5
        "six_board" -> 6
        else -> 7
    }

    // ------------------------------------------------------------ A 股：个股异动原因

    /**
     * `GET /api/a-share/special-data/anomaly-analysis-stock?thscodes=a,b`
     *
     * 约束（文档）：空 token 或格式不对 → `1002`（**整批失败**）；**去重前 >50 个 token → `1003`**。
     * 所以我们先按 [ANOMALY_MAX] 夹取并去重，再发；宁可少问几只，也不让整批白跑。
     */
    suspend fun anomalyStock(
        client: HithinkClient,
        key: String?,
        secids: List<String>,
    ): Result<AnomalyList> {
        // 该接口只认沪深北（`000001.SZ`/`600519.SH`/`430001.BJ`）；港股 `00700.HK` 传进去会让
        // **整批 1002**（服务端不挑行，直接拒），所以在这里就滤掉，并且不是"静默"——数给调用方。
        val all = secids.mapNotNull { HithinkClient.thsCode(it) }.distinct()
        val codes = all.filter { it.endsWith(".SH") || it.endsWith(".SZ") || it.endsWith(".BJ") }
        val notCn = all.size - codes.size
        if (codes.isEmpty()) {
            return Result.Err("没有可查询的同花顺代码（异动接口只认沪深北；本次 ${secids.size} 只里 A 股 0 只）")
        }
        val clamped = codes.take(ANOMALY_MAX)
        val dropped = codes.size - clamped.size
        val data = when (val r = client.call(key, "/api/a-share/special-data/anomaly-analysis-stock",
            mapOf("thscodes" to clamped.joinToString(",")))) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        return parseAnomalies(data, clamped, dropped, notCn)
    }

    /** 只有明确的空数组才是无匹配。批量允许少回股票，但不能混入别的股票或静默吞掉坏行。 */
    internal fun parseAnomalies(
        data: JsonValue,
        clamped: List<String>,
        dropped: Int = 0,
        notCn: Int = 0,
    ): Result<AnomalyList> {
        // 保留原先对裸数组的兼容；rowsOf 会把缺键、错类型也折成空表，这里必须分辨。
        val items = (data as? JsonValue.Arr) ?: (data.child("item") as? JsonValue.Arr)
            ?: return Result.Err("同花顺异动记录列表缺失或格式异常")
        val rows = items.items.map { r ->
            val code = str(r, "thscode", "ticker")?.uppercase()
                ?: return Result.Err("同花顺异动记录缺少股票代码")
            // 需带交易所后缀：仅六位 ticker 不能证明市场，尤其 000001.SH 与 000001.SZ。
            val ticker = str(r, "ticker")?.uppercase()
            if (code !in clamped || (ticker != null && ticker != code && ticker != code.substringBefore('.'))) {
                return Result.Err("同花顺异动记录的股票代码与查询不符")
            }
            val secid = HithinkClient.secidOf(code)
                ?: return Result.Err("同花顺异动记录的股票代码格式异常")
            val tag = str(r, "tag_name", "tag").orEmpty()
            val content = str(r, "analysis_content", "content").orEmpty()
            val keywords = r.child("keyword_list")?.asArray()?.mapNotNull {
                (it as? JsonValue.Str)?.value?.trim()?.takeIf { word -> word.isNotEmpty() }
            }.orEmpty()
            if (tag.isEmpty() && content.isEmpty() && keywords.isEmpty()) {
                return Result.Err("同花顺异动记录缺少标签、解读和关键词")
            }
            AnomalyItem(
                secid = secid,
                name = str(r, "stock_name", "name").orEmpty(),
                tag = tag,
                content = content,
                keywords = keywords,
            )
        }
        return Result.Ok(
            AnomalyList(
                rows = rows,
                requested = clamped.size,
                dropped = dropped,
                notCn = notCn,
                note = listOfNotNull(
                    if (dropped > 0) "异动原因单次最多 $ANOMALY_MAX 只，本次少问 $dropped 只" else null,
                    if (notCn > 0) "另有 $notCn 只不是沪深北标的，该接口不认" else null,
                    if (rows.isEmpty()) "同花顺仅查当日，本次查询的 ${clamped.size} 只股票均未返回异动解读" else null,
                ).joinToString("；"),
            ),
        )
    }

    // ------------------------------------------------------------ A 股：龙虎榜

    /**
     * `GET /api/a-share/special-data/dragon-tiger-list?date=yyyy-MM-dd&board_type=all`
     *
     * 文档样例（**未实测**）：`data.trade_date/count/stock_count/stock_items[]`，
     * 每只 `thscode/ticker/name/change`（**小数**，0.09994）+ `net_value/net_rate/buy_value/
     * sell_value/limit_reason/range_days/org_net_value/org_buy_num/org_sell_num`。
     * **显式传非交易日会 `1002`，不自动回退** —— 所以这里只在调用方给了日期时才传。
     */
    suspend fun dragonTiger(
        client: HithinkClient,
        key: String?,
        date: String = "",
        boardType: String = "all",
    ): Result<DragonTigerList> {
        val params = LinkedHashMap<String, String>()
        if (date.isNotBlank()) params["date"] = date
        params["board_type"] = boardType
        val data = when (val r = client.call(key, "/api/a-share/special-data/dragon-tiger-list", params)) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        val rows = client.rowsOf(data, "stock_items").mapNotNull { r ->
            val code = str(r, "thscode", "ticker") ?: return@mapNotNull null
            DragonTigerRow(
                secid = HithinkClient.secidOf(code) ?: code,
                code = str(r, "ticker") ?: code.substringBefore('.'),
                name = str(r, "name").orEmpty(),
                // 源给小数（0.09994），我们统一成百分数（9.994），与全仓其它涨跌幅口径一致。
                pct = num(r, "change")?.let { it * 100.0 },
                netValue = num(r, "net_value"),
                netRate = num(r, "net_rate"),
                buyValue = num(r, "buy_value"),
                sellValue = num(r, "sell_value"),
                limitReason = str(r, "limit_reason").orEmpty(),
                rangeDays = num(r, "range_days")?.toInt(),
                orgNetValue = num(r, "org_net_value"),
                orgBuyNum = num(r, "org_buy_num")?.toInt(),
                orgSellNum = num(r, "org_sell_num")?.toInt(),
            )
        }
        return Result.Ok(
            DragonTigerList(
                tradeDate = str(data, "trade_date").orEmpty(),
                rows = rows,
                stockCount = num(data, "stock_count")?.toInt(),
            ),
        )
    }

    // ------------------------------------------------------------ 多键取值小工具

    internal val BOARD_KEYS = listOf("two_board", "three_board", "four_board", "five_board", "six_board", "seven_over")

    /** 数值：按顺序试多个键，第一个能解析成数字的赢；全没有 → `null`（**不是 0**）。 */
    internal fun num(v: JsonValue?, vararg keys: String): Double? {
        if (v == null) return null
        for (k in keys) {
            v.child(k)?.let { c ->
                val d = c.asDoubleOr(Double.NaN)
                if (!d.isNaN()) return d
            }
        }
        return null
    }

    internal fun str(v: JsonValue?, vararg keys: String): String? {
        if (v == null) return null
        for (k in keys) {
            val s = v.child(k)?.asStringOrNull()?.trim()
            if (!s.isNullOrEmpty()) return s
        }
        return null
    }

    internal fun bool(v: JsonValue?, vararg keys: String): Boolean? {
        if (v == null) return null
        for (k in keys) {
            val s = v.child(k)?.asStringOrNull()?.lowercase()
            if (s == "true" || s == "1") return true
            if (s == "false" || s == "0") return false
        }
        return null
    }
}

// 说明：上面用到 `Json`/`JsonValue` 的 `child/asArray/asDoubleOr/asStringOrNull`，
// 都是 `data/Json.kt` 已有的最小 API；`HithinkClient.thsCodeOf` 见同包（1.600519 → 600519.SH）。

/** 基金区间收益：周期键 → 值（百分比原值）。`pct` 缺某周期就是没有，不是 0。 */
data class FundReturns(
    val pct: Map<String, Double>,
    val peerPct: Map<String, Double> = emptyMap(),
    val rank: Map<String, Int> = emptyMap(),
    val rankTotal: Map<String, Int> = emptyMap(),
)

/** 基金区间最大回撤（**负数**表示回撤幅度，与源一致）。 */
data class FundDrawdowns(val maxDownPct: Map<String, Double>)

/** 基金行业配置一行。`reportPeriod` 形如 `2026Q2`。 */
data class FundIndustrySlice(val reportPeriod: String, val industry: String, val ratioPct: Double)

/** 基金经理详情（键名多试探后的结果；取不到的字段保持空串/`null`）。 */
data class FundManagerProfile(
    val managerId: String,
    val name: String,
    val workTime: String = "",
    val fundSize: String = "",
    val company: String = "",
    val bestReturnPct: Double? = null,
    val annualizedReturnPct: Double? = null,
)

/** 连板天梯：`dates` 是窗口内的交易日（新→旧，源顺序），`caps` 是各梯队家数。 */
data class LimitUpLadder(
    val dates: List<String> = emptyList(),
    val caps: Map<String, Int> = emptyMap(),
    val rows: List<LadderRow> = emptyList(),
    val known: Boolean = true,
    val note: String = "",
)

/** 天梯里的一行：一只票在某一天属于哪个梯队。 */
data class LadderRow(
    val secid: String,
    val code: String = "",
    val name: String = "",
    val date: String = "",
    val boardKey: String = "",
    val boardNum: Int = 0,
    val sealNextDay: Boolean? = null,
    val signLevel: Int? = null,
)

/** 个股异动原因。`dropped` = 因为超过 50 只上限没问的只数（我们自己的夹取，不是源报错）。 */
data class AnomalyList(
    val rows: List<AnomalyItem> = emptyList(),
    val requested: Int = 0,
    /** 因为超过 50 只上限没问的只数。 */
    val dropped: Int = 0,
    /** 因为不是沪深北标的被滤掉的只数（港美/期货）。 */
    val notCn: Int = 0,
    val known: Boolean = true,
    val note: String = "",
)

data class AnomalyItem(
    val secid: String,
    val name: String = "",
    val tag: String = "",
    val content: String = "",
    val keywords: List<String> = emptyList(),
)

/** 龙虎榜（股票维度；游资维度的 `hot_money_items` 暂不摊平）。 */
data class DragonTigerList(
    val tradeDate: String = "",
    val rows: List<DragonTigerRow> = emptyList(),
    val stockCount: Int? = null,
    val known: Boolean = true,
    val note: String = "",
)

data class DragonTigerRow(
    val secid: String,
    val code: String = "",
    val name: String = "",
    /** 百分数（源给小数 0.09994 → 9.994），与全仓涨跌幅口径一致。 */
    val pct: Double? = null,
    val netValue: Double? = null,
    val netRate: Double? = null,
    val buyValue: Double? = null,
    val sellValue: Double? = null,
    val limitReason: String = "",
    val rangeDays: Int? = null,
    val orgNetValue: Double? = null,
    val orgBuyNum: Int? = null,
    val orgSellNum: Int? = null,
)
