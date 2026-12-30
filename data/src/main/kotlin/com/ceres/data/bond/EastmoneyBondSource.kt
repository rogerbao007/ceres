package com.ceres.data.bond
import com.ceres.data.units.FastDouble

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import com.ceres.data.TrendPoint

/**
 * 东财转债主源。
 *
 * 1) 列表：datacenter 报表 RPT_BOND_CB_LIST 一次请求把「静态要素 + 实时行情」一起给全，
 *    行情靠 quoteColumns 挂在报表上（市场码 10 = 债券；正股要单独用市场码 01）。
 *    实测 2026-11-21 16:05 CST：全表 count=1068（含历史退市），在市 315 只、能报价 309 只。
 * 2) 详情：同一报表按 SECURITY_CODE 过滤拿单只，再补 RPTA_WEB_KZZ_LS（纯债价值/纯债溢价率，
 *    列表报表没有这两列）+ push2his 分时/日K + 腾讯五档（东财快照没有盘口字段）。
 *
 * 所有字段名都写死在这里、只此一处，方便以后东财改列名时定点修。
 */
internal object EastmoneyBondSource : BondSource {

    private const val HOST = "https://datacenter-web.eastmoney.com/api/data/v1/get"
    private const val REFERER = "https://data.eastmoney.com/"
    private const val HIS_HOST = "https://push2his.eastmoney.com"

    /** 估值/历史报表（RPTA_WEB_KZZ_LS）要带 token，否则 401；这个 token 是东财页面自己用的 */
    private const val HIS_TOKEN = "894050c76af8597a853f5b408b759f5d"

    /** 最近一次估值表的日期与行数，BondCheck 用它证明「纯债溢价率是全市场的，不只详情页」 */
    @Volatile internal var lastValuationDate: String? = null
        private set
    @Volatile internal var lastValuationCount: Int = 0
        private set

    /** 官方估值表的转股价值/溢价率与列表字段不一致的条数（交叉校验，正常应接近 0） */
    @Volatile internal var lastCrossMismatch: Int = 0
        private set

    /** 静态要素列；DELIST_DATE 必须取，用来判断是否已退市（排序也靠它） */
    private const val STATIC_COLUMNS =
        "SECURITY_CODE,SECURITY_NAME_ABBR,RATING,ACTUAL_ISSUE_SCALE,BOND_EXPIRE,EXPIRE_DATE,LISTING_DATE," +
            "DELIST_DATE,CONVERT_STOCK_CODE,SECURITY_SHORT_NAME,IS_REDEEM,IS_SELLBACK,PAR_VALUE,REDEEM_CLAUSE,RESALE_CLAUSE," +
            // 2026-11-27 筛选底座：YTM 与强赎状态要的原料（都是**文本/日期**字段，源没有数值列）
            "VALUE_DATE,PAY_INTEREST_DAY,INTEREST_RATE_EXPLAIN,NOTICE_DATE_SH,NOTICE_DATE_HS," +
            "EXECUTE_PRICE_SH,EXECUTE_PRICE_HS,EXECUTE_REASON_SH,EXECUTE_REASON_HS"

    /**
     * 行情列。格式 f{字段}~{市场}~{代码列}~{别名}：
     *  f2 现价 f3 涨跌幅 f5 成交量(手) f6 成交额(元) f8 换手率
     *  f235 转股价 f236 转股价值 f237 转股溢价率 f239 回售触发价 f240 强赎触发价
     * 正股：f229 正股价 f230 正股涨跌幅（市场 01，代码取 CONVERT_STOCK_CODE）
     */
    private const val QUOTE_COLUMNS =
        "f2~10~SECURITY_CODE~P,f3~10~SECURITY_CODE~PCT,f5~10~SECURITY_CODE~VOL,f6~10~SECURITY_CODE~AMT," +
            "f8~10~SECURITY_CODE~TO,f229~10~SECURITY_CODE~BASEP,f230~10~SECURITY_CODE~BASEPCT," +
            "f235~10~SECURITY_CODE~CP,f236~10~SECURITY_CODE~CV,f237~10~SECURITY_CODE~PREM," +
            "f239~10~SECURITY_CODE~RST,f240~10~SECURITY_CODE~RDT," +
            "f2~01~CONVERT_STOCK_CODE~SP,f3~01~CONVERT_STOCK_CODE~SPCT"

    /** 东财评级列里的展望后缀，如 "AA-sti" → "AA-" */
    private val RATING_OUTLOOK = Regex("(?i)sti$")

    override val name: String get() = "eastmoney"

    override suspend fun list(): Result<List<ConvertibleBond>> {
        val out = ArrayList<ConvertibleBond>(360)
        var page = 1
        while (page <= 6) {
            val url = "$HOST?reportName=RPT_BOND_CB_LIST&pageSize=500&pageNumber=$page" +
                "&columns=$STATIC_COLUMNS&quoteColumns=${BondHttp.enc(QUOTE_COLUMNS)}" +
                // 按退市日升序：未退市（null）排在最前，翻到第一个已退市的行就说明在市的全拿到了
                "&sortColumns=DELIST_DATE&sortTypes=1&source=WEB&client=WEB"
            val body = BondHttp.get(url, REFERER)
                ?: return if (out.isEmpty()) Result.Err("datacenter 不可达（无响应或被风控断连）") else Result.Ok(out)
            val json = Json.tryParse(body) ?: return if (out.isEmpty()) Result.Err("datacenter 返回非 JSON") else Result.Ok(out)
            if (!json.get("success")?.asBoolOr(false)!!) {
                val msg = json.str("message")
                return if (out.isEmpty()) Result.Err("datacenter 报错: $msg") else Result.Ok(out)
            }
            val rows = json.path("result", "data")?.asArray() ?: emptyList()
            if (rows.isEmpty()) break
            var sawDelisted = false
            for (row in rows) {
                val delisted = row.get("DELIST_DATE")?.let { !it.isNullOrMissing() && it.asStringOrNull()?.isNotBlank() == true } ?: true
                if (delisted) {
                    sawDelisted = true
                    continue
                }
                val bond = rowToBond(row) ?: continue
                if (bond.traded) out.add(bond)
            }
            if (sawDelisted) break
            page++
        }
        if (out.isEmpty()) return Result.Err("datacenter 未返回在市转债（报表结构可能变了）")
        out.sortWith(compareByDescending<ConvertibleBond> { it.amount })
        // 用一个额外的官方报表把「纯债溢价率」补到全表（列表报表没有这一列），
        // 顺便交叉校验 转股价值/转股溢价率：两份报表各算一遍，对不上说明有一边是脏的。
        fillValuations(out)
        return Result.Ok(out)
    }

    /**
     * 补全市场估值。RPTA_WEB_KZZ_LS 支持按日期批量取（filter 里日期必须用**单引号**，
     * 双引号会报「filter字段中日期参数格式错误」），一次 500 行覆盖全市场。
     */
    private suspend fun fillValuations(list: MutableList<ConvertibleBond>) {
        val date = latestValuationDate() ?: return
        val map = valuations(date)
        if (map.isEmpty()) return
        var mismatch = 0
        for (i in list.indices) {
            val v = map[list[i].code] ?: continue
            val purePremium = v.numOrNull("PUREBONDOR")
            val officialCv = v.numOrNull("SWAPVALUE")
            val officialPrem = v.numOrNull("SWAPOR")
            val b = list[i]
            if (officialCv != null && officialCv > 0 && b.convValue > 0) {
                if (kotlin.math.abs(officialCv - b.convValue) / officialCv > 0.005) mismatch++
            }
            if (officialPrem != null && !b.convPremium.isNaN()) {
                if (kotlin.math.abs(officialPrem - b.convPremium) > 0.05) mismatch++
            }
            list[i] = b.copy(purePremium = purePremium ?: b.purePremium)
        }
        lastValuationDate = date
        lastValuationCount = map.size
        lastCrossMismatch = mismatch
    }

    /** 最近估值日：报表按 date 降序取一行即可（收盘后当日就有数据） */
    private suspend fun latestValuationDate(): String? {
        val url = "$HOST?columns=DATE&token=$HIS_TOKEN&reportName=RPTA_WEB_KZZ_LS" +
            "&sortColumns=date&sortTypes=-1&pageNumber=1&pageSize=1&source=WEB&client=WEB"
        val body = BondHttp.get(url, REFERER) ?: return null
        return Json.tryParse(body)?.path("result", "data")?.asArray()?.firstOrNull()?.str("DATE")?.take(10)
    }

    /** 某日的全市场估值行，按转债代码索引 */
    private suspend fun valuations(date: String): Map<String, JsonValue> {
        val out = HashMap<String, JsonValue>(512)
        var page = 1
        while (page <= 3) {
            val url = "$HOST?columns=ALL&token=$HIS_TOKEN&reportName=RPTA_WEB_KZZ_LS&pageSize=500&pageNumber=$page" +
                "&source=WEB&client=WEB&filter=${BondHttp.enc("(DATE='$date')")}"
            val body = BondHttp.get(url, REFERER) ?: break
            val rows = Json.tryParse(body)?.path("result", "data")?.asArray() ?: break
            if (rows.isEmpty()) break
            for (r in rows) {
                val c = r.str("ZCODE")
                if (c.isNotBlank()) out[c] = r
            }
            if (rows.size < 500) break
            page++
        }
        return out
    }

    override suspend fun detail(code: String): Result<BondDetail> {
        val notes = ArrayList<String>()
        val row = fetchRow(code) ?: return Result.Err("东财报表里没有 $code")
        val bond = rowToBond(row) ?: return Result.Err("$code 的行情字段解析失败")

        // 纯债价值 / 纯债溢价率：只有历史报表有，误差可忽略（都是收盘后算的）
        var pureValue: Double? = null
        var purePremium: Double? = null
        val hisUrl = "$HOST?columns=ALL&token=894050c76af8597a853f5b408b759f5d&reportName=RPTA_WEB_KZZ_LS" +
            "&sortColumns=date&sortTypes=-1&pageNumber=1&pageSize=1&source=WEB&filter=${BondHttp.enc("(zcode=\"$code\")")}"
        val his = BondHttp.get(hisUrl, REFERER)?.let { Json.tryParse(it) }
        val hisRow = his?.path("result", "data")?.asArray()?.firstOrNull()
        val hisDate = hisRow?.str("DATE")?.take(10) ?: ""
        if (hisRow != null) {
            pureValue = hisRow.numOrNull("PUREBONDVALUE")
            purePremium = hisRow.numOrNull("PUREBONDOR")
            if (pureValue != null) notes.add("纯债价值取 $hisDate 收盘口径")
        }

        val secid = bond.secid

        val (trends, trendNote) = BondIntraday.trends(bond)
        if (trendNote != null) notes.add(trendNote)
        val bars = bars(bond)
        if (bars.isNotEmpty()) notes += "日K ${bars.size} 根（${bars.first().date} ~ ${bars.last().date}）"

        if (!bond.traded) notes.add("该转债已退市或停牌，行情字段为空")
        val book = TencentBond.book(bond.code)
        if (book == null) notes.add("五档盘口暂不可用")
        notes.add("参数自 东财 datacenter 实时快照")

        return Result.Ok(
            BondDetail(
                bond = bond.copy(purePremium = purePremium),
                pureValue = pureValue,
                bars = bars,
                trends = trends,
                book = book,
                redeemClause = row.str("REDEEM_CLAUSE"),
                resaleClause = row.str("RESALE_CLAUSE"),
                notes = notes,
            )
        )
    }

    /** 单只：直接用 filter 取一行，比拉全表再找省一个数量级的流量 */
    private fun fetchRow(code: String): JsonValue? {
        val url = "$HOST?reportName=RPT_BOND_CB_LIST&pageSize=1&pageNumber=1" +
            "&columns=$STATIC_COLUMNS&quoteColumns=${BondHttp.enc(QUOTE_COLUMNS)}" +
            "&source=WEB&client=WEB&filter=${BondHttp.enc("(SECURITY_CODE=\"$code\")")}"
        val body = BondHttp.get(url, REFERER) ?: return null
        return Json.tryParse(body)?.path("result", "data")?.asArray()?.firstOrNull()
    }

    private fun rowToBond(row: JsonValue): ConvertibleBond? {
        val code = row.str("SECURITY_CODE")
        if (code.isBlank()) return null
        val vol = row.num("VOL")
        val to = row.num("TO")
        val issue = row.num("ACTUAL_ISSUE_SCALE")
        val price = row.num("P")
        val remain = BondRepository.remainSize(vol, to, issue)
        val convPriceRaw = row.num("CP")
        val stockPriceRaw = row.num("SP")
        // 转股价值 = 100 / 转股价 × 正股价（一张债 100 元面值能换多少股的正股）
        val cvCalc = if (convPriceRaw > 0 && stockPriceRaw > 0) 100.0 / convPriceRaw * stockPriceRaw else row.num("CV")
        val premCalc = if (cvCalc > 0 && price > 0) (price / cvCalc - 1.0) * 100.0 else row.num("PREM")
        val premSrc = row.num("PREM")
        if (premSrc != 0.0 && cvCalc > 0 && Math.abs(premCalc - premSrc) > 0.5) {
            // 差值 >0.5pp 才记：正常盘中抖动在 0.1pp 内，超过基本是源用了上一次正股价
            com.ceres.data.diag.RuntimeLog.warn(
                "bond",
                "$code 溢价率自算 ${"%.2f".format(premCalc)}% 与源 $premSrc% 差 " +
                    "${"%.2f".format(premCalc - premSrc)}pp（以自算为准；源可能滞后于正股当刻价）",
            )
        }
        val couponRates = BondTerms.couponRates(row.str("INTEREST_RATE_EXPLAIN"))
        val redeemClauseText = row.str("REDEEM_CLAUSE")
        val maturityPct = BondTerms.maturityRedeemPct(redeemClauseText) ?: 0.0
        val rule = BondTerms.redeemRule(redeemClauseText)
        val valueDate = row.str("VALUE_DATE").take(10)
        val expireDateRaw = row.str("EXPIRE_DATE").take(10)
        val ytmPre = if (couponRates.isNotEmpty() && valueDate.length == 10) {
            BondYtm.ytm(
                price,
                BondYtm.flows(couponRates, valueDate, expireDateRaw, maturityPct, afterTax = false),
            )
        } else null
        val ytmAfter = if (couponRates.isNotEmpty() && valueDate.length == 10) {
            BondYtm.ytm(
                price,
                BondYtm.flows(couponRates, valueDate, expireDateRaw, maturityPct, afterTax = true),
            )
        } else null
        val noticeDate = row.str("NOTICE_DATE_SH").ifBlank { row.str("NOTICE_DATE_HS") }.take(10)
        val execPrice = row.num("EXECUTE_PRICE_SH").takeIf { it > 0 } ?: row.num("EXECUTE_PRICE_HS")
        val delisted = row.str("DELIST_DATE").take(10)
        val redeemStatus = when {
            delisted.isNotEmpty() && delisted <= BondRepository.todayKey() && execPrice > 0 -> RedeemStatus.EXECUTED
            noticeDate.isNotEmpty() -> RedeemStatus.ANNOUNCED
            rule != null && !row.str("IS_REDEEM").isBlank() && row.str("IS_REDEEM") != "是" -> RedeemStatus.UNKNOWN
            rule == null -> RedeemStatus.UNKNOWN
            else -> RedeemStatus.NOT_TRIGGERED // 计数由详情路径（有正股 K 线时）再细分
        }
        return ConvertibleBond(
            code = code,
            name = row.str("SECURITY_NAME_ABBR"),
            price = price,
            pct = row.num("PCT"),
            amount = row.num("AMT"),
            turnover = to,
            stockCode = row.str("CONVERT_STOCK_CODE"),
            stockName = row.str("SECURITY_SHORT_NAME"),
            stockPct = row.num("SPCT"),
            stockPrice = row.num("SP"),
            convPrice = row.num("CP"),
            convValue = cvCalc,
            // 溢价率**自己算**并与源的 f237 对拍：源字段可能滞后于正股当刻价，
            // 筛选是"拿此刻两个价比较"，用滞后的会选出已不符合条件的债（见 ConvertibleBond.convPremiumSource）
            convPremium = premCalc,
            convPremiumSource = row.num("PREM"),
            remainSize = remain,
            // 详情页也要标「推算值」：这个数是 成交量/换手率 反推的，不是官方字段
            remainEstimated = remain > 0,
            remainYears = BondRepository.yearsUntil(row.str("EXPIRE_DATE")),
            expireDate = row.str("EXPIRE_DATE").take(10),
            // 东财评级偶尔带展望后缀（AA-sti / AA+sti 里的 sti = 稳定），UI 只显示评级本身
            rating = row.str("RATING").replace(RATING_OUTLOOK, "").let { if (it == "-") "" else it },
            listed = row.str("LISTING_DATE").take(10),
            issueSize = issue,
            resaleTrigger = row.num("RST"),
            redeemTrigger = row.num("RDT"),
            hasRedeemClause = row.str("IS_REDEEM") == "是",
            hasResaleClause = row.str("IS_SELLBACK") == "是",
            // 三态：这两列**在不在响应里**决定 `hasXxxClause=false` 是"没有条款"还是"没说"。
            // 东财对部分老债整列缺失，把"没说"当"没有"会让规则层得出"永不强赎"的结论。
            isRedeemColumnPresent = row.get("IS_REDEEM")?.asStringOrNull() != null,
            isSellbackColumnPresent = row.get("IS_SELLBACK")?.asStringOrNull() != null,
            source = "eastmoney",
            couponRates = couponRates,
            maturityRedeemPct = maturityPct,
            redeemRule = rule,
            ytmPreTax = ytmPre,
            ytmAfterTax = ytmAfter,
            redeemStatus = redeemStatus,
            redeemNoticeDate = noticeDate,
            redeemExecPrice = execPrice,
        )
    }



    private suspend fun bars(bond: ConvertibleBond): List<Bar> {
        val secid = bond.secid
        val url = "$HIS_HOST/api/qt/stock/kline/get?secid=$secid&klt=101&fqt=1&lmt=90&end=20500101" +
            "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57"
        val body = BondHttp.getWithRetry(url, "https://quote.eastmoney.com/")
        val rows = body?.let { Json.tryParse(it)?.path("data", "klines")?.asArray() }
        if (rows != null && rows.isNotEmpty()) {
            val out = ArrayList<Bar>(rows.size)
            for (r in rows) {
                val p = r.asStringOrNull()?.split(',') ?: continue
                if (p.size < 7) continue
                out.add(
                    Bar(
                        date = p[0],
                        open = FastDouble.parse(p[1]) ?: continue,
                        close = FastDouble.parse(p[2]) ?: continue,
                        high = FastDouble.parse(p[3]) ?: continue,
                        low = FastDouble.parse(p[4]) ?: continue,
                        volume = FastDouble.parse(p[5]) ?: 0.0,
                        amount = FastDouble.parse(p[6]) ?: 0.0,
                        volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
                    )
                )
            }
            return out
        }
        // 东财被拦时退腾讯（债券支持日/周/月 K，但不支持分时）
        // as of 2026-12-12 复测：腾讯 `sh113052` 日K 220 根、分钟线 242 点（`BondTrendProbe` ② 项）。
        // 注意腾讯**能**给转债分时（只是不给交易日），"不支持分时"是旧口径，别再据此跳过腾讯腿。
        val tx = TencentBond.bars(bond.code, 90)
        if (tx.isNotEmpty()) return tx
        // 腾讯也没有时退通达信（能取 90 根，成交量单位是「百手」，换回手）
        return BondIntraday.bars(bond, 90)
    }

    /** 报表里未知值是字符串 "-"，统一当 null/0 处理 */
    private fun JsonValue.numOrNull(key: String): Double? {
        val v = get(key) ?: return null
        if (v.isNullOrMissing()) return null
        val d = v.asDoubleOr(Double.NaN)
        return if (d.isNaN()) null else d
    }
}
