package com.ceres.data.tushare

import com.ceres.data.Bar
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import com.ceres.data.audit.PriceAudit
import com.ceres.data.diag.RuntimeLog


object TushareEnrich {

    /** 只有 A 股（沪 1./深 0.）走这条；港股美股走 hk_daily/us_daily 但 `daily_basic` 没有对应数据。 */
    private fun isAShare(secid: String): Boolean {
        val mkt = secid.substringBefore('.')
        return mkt == "1" || mkt == "0"
    }

    /** 是不是我们**不**该补字段的标的（指数/转债/ETF）：这些的 PE/市值语义不同，补了反而错。 */
    private fun isOddInstrument(secid: String, code: String): Boolean {
        // 指数/转债判据统一走 Units（2026-12-31）：原来看裸 code 前缀会把深市 0.000xxx 个股误判成指数
        if (com.ceres.data.units.Units.isCnIndex(secid)) return true
        if (com.ceres.data.units.Units.isConvertibleBond(secid)) return true
        return false
    }

    private fun token(): String? = TradeCalCache.token()?.trim()?.takeIf { it.isNotEmpty() }

    /** `daily_basic` 一次取回的可选字段（全部可能是 null = 源没给，绝不填 0 冒充）。 */
    data class Extras(
        val peTtm: Double?,
        val pb: Double?,
        val totalMvYuan: Double?,
        val circMvYuan: Double?,
        val dividendPctTtm: Double?,
    )

    /**
     * 一次把 `daily_basic` 里我们能用的列取回来（含 `dv_ttm`，它不在 [TushareClient.DailyBasic] 里，
     * 因为那个结构是"稳定字段集"，而 `dv_ttm` 属于可选列）。
     *
     * 调用方是 `detail()` 的并行分支：无 token 或非 A 股时立刻返回 null，不发请求。
     */
    suspend fun quoteExtras(secid: String, date: String? = null): Extras? {
        val t = token() ?: return null
        if (!isAShare(secid)) return null
        val code = secid.substringAfter('.', "")
        if (isOddInstrument(secid, code)) return null
        val tsCode = TushareClient.tsCodeOf(secid) ?: return null
        val day = (date ?: com.ceres.data.clock.MarketClock.todayKey()).replace("-", "")
        val r = TushareClient.callCached(
            token = t,
            api = "daily_basic",
            params = mapOf("ts_code" to tsCode, "start_date" to shiftDays(day, -7), "end_date" to day),
            fields = "ts_code,trade_date,turnover_rate,pe_ttm,pb,total_mv,circ_mv,dv_ttm",
        )
        val table = (r as? Result.Ok)?.value ?: run {
            if (RuntimeLog.enabled && r is Result.Err) {
                RuntimeLog.warn("tushare", "daily_basic 不可用：${r.message.take(60)}")
            }
            return null
        }
        if (table.size == 0) return null
        val i = table.size - 1  // 升序取最新一期
        fun pos(field: String): Double? {
            val v = table.num(i, field, Double.NaN)
            return if (v.isNaN() || v <= 0.0) null else v
        }
        val mv = pos("total_mv")
        val cmv = pos("circ_mv")
        return Extras(
            peTtm = pos("pe_ttm"),
            pb = pos("pb"),
            totalMvYuan = mv?.times(10_000.0),
            circMvYuan = cmv?.times(10_000.0),
            dividendPctTtm = pos("dv_ttm"),
        )
    }

    /**
     * 用 `daily_basic` 补 [Quote] 的空字段：PE(TTM)、总市值、流通市值、股息率。
     *
     * 只补**空**的（来源给 0 的才补），已有值不动 —— 主源的口径与界面一致，第三方只填空。
     * 拿不到就原样返回，**不编**。
     */
    suspend fun enrichQuote(secid: String, base: Quote, date: String? = null): Quote {
        val t = token() ?: return base
        if (!isAShare(secid) || isOddInstrument(secid, base.code)) return base
        val tsCode = TushareClient.tsCodeOf(secid) ?: return base
        val day = date ?: runCatching { com.ceres.data.clock.MarketClock.todayKey() }.getOrNull()
            ?.replace("-", "") ?: return base
        // 查最近 7 天：当天可能还没出数据（收盘后才有），拿最近一行就够
        val start = shiftDays(day, -7)
        val rows = when (val r = TushareClient.dailyBasic(t, tsCode, start, day)) {
            is Result.Ok -> r.value
            is Result.Err -> {
                if (RuntimeLog.enabled) RuntimeLog.warn("tushare", "daily_basic 不可用：${r.message.take(60)}")
                return base
            }
        }
        val row = rows.lastOrNull() ?: return base
        var out = base
        if (out.pe <= 0.0 && row.peTtm > 0.0) out = out.copy(pe = row.peTtm)
        if (out.pb <= 0.0 && row.pb > 0.0) out = out.copy(pb = row.pb)
        if (out.marketCap <= 0.0 && row.totalMvYuan > 0.0) out = out.copy(marketCap = row.totalMvYuan)
        if (out.floatCap <= 0.0 && row.circMvYuan > 0.0) out = out.copy(floatCap = row.circMvYuan)
        return out
    }

    /**
     * 股息率（TTM，%）。`daily_basic` 的 `dv_ttm` 直接给百分数（3.5015 = 3.5015%）。
     *
     * 与 [com.ceres.data.eastmoney.CompanySource] 的 `dividendPerShare` 是两个口径：
     * 那个是"最近一个已实施年度的每股现金分红"（要看年份），这个是"过去 12 个月的股息率"。
     * 两者都对，界面上别混为一谈。
     */
    suspend fun dividendPctTtm(secid: String, date: String? = null): Double? {
        val t = token() ?: return null
        if (!isAShare(secid)) return null
        val tsCode = TushareClient.tsCodeOf(secid) ?: return null
        val day = (date ?: com.ceres.data.clock.MarketClock.todayKey()).replace("-", "")
        val rows = when (val r = TushareClient.dailyBasic(t, tsCode, shiftDays(day, -7), day)) {
            is Result.Ok -> r.value
            is Result.Err -> return null
        }
        // dv_ttm 不在 DailyBasic 里（那是个稳定结构），单独再取一次带 dv_ttm 的列
        val raw = TushareClient.callCached(
            token = t,
            api = "daily_basic",
            params = mapOf("ts_code" to tsCode, "start_date" to shiftDays(day, -7), "end_date" to day),
            fields = "ts_code,trade_date,dv_ttm",
        )
        if (raw is Result.Err) return null
        val table = (raw as Result.Ok).value
        if (table.size == 0) return null
        val v = table.num(table.size - 1, "dv_ttm", Double.NaN)
        return if (v.isNaN() || v <= 0.0) null else v
    }

    /**
     * 给 [PriceAudit] 造一个 tushare 样本：某天的收盘价 + 成交额。
     *
     * 用途是"第三方对账"：东财与 TDX 都在 0.5% 内，但两个源可能一起错（比如都按不复权/都错位一天），
     * 第三个来源能把这种情况挑出来。拿不到（无 token / 当天无数据 / 已退市）返回 null。
     */
    suspend fun auditSample(secid: String, date: String): PriceAudit.Sample? {
        val t = token() ?: return null
        val tsCode = TushareClient.tsCodeOf(secid) ?: return null
        val mkt = secid.substringBefore('.')
        val r = when (mkt) {
            "116" -> TushareClient.hkDaily(t, tsCode, date, date)
            "105", "106", "107" -> TushareClient.usDaily(t, tsCode, date, date)
            else -> TushareClient.daily(t, tsCode, date, date)
        }
        val bars = (r as? Result.Ok)?.value.orEmpty()
        val b = bars.lastOrNull { it.close > 0.0 } ?: return null
        val note = when (mkt) {
            "116", "105", "106", "107" -> "tushare 日线（vol=股, amount=元）"
            else -> "tushare 日线（vol=手, amount=千元）"
        }
        return PriceAudit.Sample("tushare", b.close, b.tradeDate, note)
    }

    /** `yyyyMMdd` 加减天数（只用于构造查询窗口，不参与交易日判断）。 */
    private fun shiftDays(ymd8: String, delta: Int): String {
        if (ymd8.length != 8) return ymd8
        return runCatching {
            val d = java.time.LocalDate.of(ymd8.substring(0, 4).toInt(), ymd8.substring(4, 6).toInt(), ymd8.substring(6, 8).toInt())
            d.plusDays(delta.toLong()).let { "${it.year}%02d%02d".format(it.monthValue, it.dayOfMonth) }
        }.getOrDefault(ymd8)
    }

    // ---------------------------------------------------------------- 日线（主源路径）

    /**
     * A 股日线，**前复权**由我们自己用 `adj_factor` 算：`价 × 当日因子 / 最新因子`。
     *
     * 为什么自己做复权而不直接用 tushare 的复权接口：免费档没有"前复权日线"接口，
     * 但 `adj_factor` 是免费的，除法一次就够（`600519` 2026-11 因子恒 8.6463，比值=1，价格不变）。
     * 这也比"拿两份重叠区间比价猜基准"可靠——那是启发式，这是恒等式。
     *
     * 成交量/成交额经过**量纲自洽检查**（`成交额 元 ÷ (量 × 价)` 应在 0.2~5 之间）：
     * tushare `daily` 的 `vol` 是手、`amount` 是千元，算下来该比值 ≈ 1；
     * 若某天出现 0.01 或 100 这种，说明量纲与我们以为的不同 → 丢掉量额只留 OHLC，绝不硬塞。
     */
    suspend fun dailyBars(secid: String, limit: Int): Result<List<Bar>> {
        val t = token() ?: return Result.Err("tushare 未配置 token")
        if (!isAShare(secid)) return Result.Err("tushare daily 只覆盖 A 股")
        val tsCode = TushareClient.tsCodeOf(secid) ?: return Result.Err("无法把 $secid 映射成 ts_code")
        val n = limit.coerceIn(1, 500)
        val end = MarketClock.dataSourceDay()
        val start = shiftDays(end, -(n * 2 + 40))
        val bars = when (val r = TushareClient.daily(t, tsCode, start, end)) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        if (bars.isEmpty()) return Result.Err("tushare daily 无数据（$tsCode $start-$end）")
        // 前复权因子：拿不到就当不复权（并把注释里的"已复权"降级为事实）
        val factors: Map<String, Double> = when (val f = TushareClient.adjFactor(t, tsCode, start, end)) {
            is Result.Ok -> f.value.associate { it.tradeDate to it.factor }
            is Result.Err -> {
                if (RuntimeLog.enabled) RuntimeLog.warn("tushare", "adj_factor 不可用，按不复权返回：${f.message.take(50)}")
                emptyMap()
            }
        }
        val latest = bars.mapNotNull { factors[it.tradeDate] }.lastOrNull()
        val out = ArrayList<Bar>(bars.size)
        for (b in bars) {
            val ratio = if (latest != null && latest > 0.0) (factors[b.tradeDate] ?: latest) / latest else 1.0
            val close = b.close * ratio
            val coherent = coherentHands(b.vol, b.amountK, close)   // vol 手、amountK 千元
            out.add(
                Bar(
                    date = dashOf(b.tradeDate),
                    open = b.open * ratio,
                    close = close,
                    high = b.high * ratio,
                    low = b.low * ratio,
                    volume = if (coherent) b.vol else 0.0,
                    amount = if (coherent) b.amountK * 1000.0 else 0.0,
                    // A 股 `daily` 的 vol 是**手**（官方 doc_id=27），与港美（股）不同 ——
                    // 这里原先盖了 SHARES，是同一个"量纲盖章"缺陷的另一半（2026-12-27 一并修正）。
                    volumeUnit = com.ceres.data.VolumeUnit.HANDS,
                )
            )
        }
        val sorted = out.sortedBy { it.date }
        return Result.Ok(if (sorted.size > n) sorted.subList(sorted.size - n, sorted.size) else sorted)
    }


    suspend fun overseasDailyBars(secid: String, limit: Int): Result<List<Bar>> {
        val t = token() ?: return Result.Err("tushare 未配置 token")
        val mkt = secid.substringBefore('.')
        val tsCode = TushareClient.tsCodeOf(secid) ?: return Result.Err("无法把 $secid 映射成 ts_code")
        val n = limit.coerceIn(1, 500)
        val end = MarketClock.dataSourceDay()
        val start = shiftDays(end, -(n * 2 + 40))
        val r = when (mkt) {
            "116" -> TushareClient.hkDaily(t, tsCode, start, end)
            "105", "106", "107" -> TushareClient.usDaily(t, tsCode, start, end)
            else -> return Result.Err("tushare 港美日线只覆盖 116./105./106./107. 段")
        }
        val bars = when (r) {
            is Result.Ok -> r.value
            is Result.Err -> return r
        }
        if (bars.isEmpty()) return Result.Err("tushare 港美日线无数据（$tsCode）")
        val out = ArrayList<Bar>(bars.size)
        for (b in bars) out.add(overseasBarOf(b))
        val sorted = out.sortedBy { it.date }
        return Result.Ok(if (sorted.size > n) sorted.subList(sorted.size - n, sorted.size) else sorted)
    }

    /**
     * 单行港美日线 → `Bar`（纯映射，探针直接钉：官方两条示例就能验单位与折算）。
     *
     * 入参 `DailyBar.amountK` 已经是**千元**（`TushareClient.rowsToBars(amountIsYuan=true)` 折过），
     * `vol` 是**股**（官方文档/示例闭合）。输出 `Bar.volumeUnit = SHARES`。
     */
    internal fun overseasBarOf(b: TushareClient.DailyBar): Bar {
        val coherent = coherentShares(b.vol, b.amountK, b.close)
        return Bar(
            date = dashOf(b.tradeDate),
            open = b.open,
            close = b.close,
            high = b.high,
            low = b.low,
            volume = if (coherent) b.vol else 0.0,
            amount = if (coherent) b.amountK * 1000.0 else 0.0,
            volumeUnit = com.ceres.data.VolumeUnit.SHARES,
        )
    }

    /**
     * 「成交额 ÷ (量 × 价)」在**手**口径下是否合理（A 股/转债/期货：vol=手）。
     *
     * 0.2~5 倍都算正常：日内价格在变，VWAP 与收盘价差 10% 很常见；量纲错会差 100 倍。
     */
    private fun coherentHands(vol: Double, amountK: Double, price: Double): Boolean {
        if (vol <= 0.0 || amountK <= 0.0 || price <= 0.0) return false
        val ratioPerHand = amountK * 1000.0 / (vol * 100.0 * price)
        return ratioPerHand in 0.2..5.0
    }

    /**
     * 同上，但**股**口径（港美：vol=股）。
     *
     * 拆成两个函数而不是"两种解释任一放行"：早先那条判据对 `ratioPerShare ≈ 1.0` 也放行，
     * 于是它**从不在判单位** —— 单位错了照样通过，错标签就这样被盖了章（2026-12-27 修）。
     */
    private fun coherentShares(vol: Double, amountK: Double, price: Double): Boolean {
        if (vol <= 0.0 || amountK <= 0.0 || price <= 0.0) return false
        val ratioPerShare = amountK * 1000.0 / (vol * price)
        return ratioPerShare in 0.2..5.0
    }


    private fun dashOf(ymd8: String): String =
        if (ymd8.length == 8) "${ymd8.substring(0, 4)}-${ymd8.substring(4, 6)}-${ymd8.substring(6, 8)}" else ymd8
}
