package com.ceres.data.fund

import com.ceres.data.Json
import com.ceres.data.eastmoney.Em
import com.ceres.data.JsonValue
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.perf.Pools
import kotlinx.coroutines.withContext
import java.io.File


class FundRepository(private val root: File?) {

    /** 缓存统计（设置页「存储」用它，和行情缓存分开展示）。 */
    data class Stats(val files: Int, val bytes: Long, val lastWriteAt: Long)

    private val dir: File? = root?.let { File(it, "fund") }

    fun stats(): Stats {
        val d = dir ?: return Stats(0, 0, 0)
        val files = d.listFiles()?.filter { it.isFile } ?: emptyList()
        return Stats(files.size, files.sumOf { it.length() }, files.maxOfOrNull { it.lastModified() } ?: 0L)
    }

    fun clear() {
        dir?.listFiles()?.forEach { it.delete() }
    }

    // ---------------------------------------------------------------- 热门

    /**
     * 热门基金（接口一次给 10 只）。缓存 6 小时。
     *
     * `force=true` 时跳过缓存 —— 下拉刷新走这条。
     */
    suspend fun hot(force: Boolean = false): FundResult<List<FundBrief>> = cacheOrFetch(
        key = "hot",
        ttlMs = 6 * 3600_000L,
        force = force,
        fetch = {
            val root = FundSource.post("/get-hot-fund")
            root["list"].asArray().mapNotNull { row ->
                val code = row["code"].asStringOrNull() ?: return@mapNotNull null
                val name = row["name"].asStringOrNull() ?: return@mapNotNull null
                FundBrief(
                    code = code,
                    name = name,
                    investType = row["investType"].asStringOrNull() ?: "—",
                    sort = row["sort"].asIntOr(0),
                )
            }
        },
        encode = { list ->
            list.joinToString(",", "[", "]") { f ->
                """{"code":"${f.code}","name":${quote(f.name)},"investType":${quote(f.investType)},"sort":${f.sort}}"""
            }
        },
        decode = { text ->
            Json.parse(text).asArray().mapNotNull { row ->
                val code = row["code"].asStringOrNull() ?: return@mapNotNull null
                FundBrief(
                    code = code,
                    name = row["name"].asStringOrNull() ?: "",
                    investType = row["investType"].asStringOrNull() ?: "—",
                    sort = row["sort"].asIntOr(0),
                )
            }.ifEmpty { null }
        },
    )

    // ---------------------------------------------------------------- 详情

    suspend fun detail(code: String, force: Boolean = false): FundResult<FundDetail> = cacheOrFetch(
        key = "detail-$code",
        ttlMs = 6 * 3600_000L,
        force = force,
        fetch = {
            val d = FundSource.dataOf(FundSource.post("/get-fund-detail-v310", """{"code":"$code"}"""), "detail")
            // 不存在的代码不会报错，而是返回一个只有交易状态字段、**没有 code/name/nav** 的空壳
            // （实测 000000 / 999999 都一样）。不判这一条，界面就会显示一只"名字是代码、净值 0"的假基金。
            if (d["code"].asStringOrNull() == null || d["name"].asStringOrNull() == null) {
                throw FundSource.FundApiError("查不到这只基金（代码 $code）")
            }
            // 档案页那两块（同类排名 / 规模变动）来自另一份静态 js，失败也不许把详情页判死：
            // 它们只影响"多两行"，详情页的净值/收益才是主数据。
            val pz = pingzhong(code, force)
            // 分红页（G27）：取不到只影响"多一块列表"，**不许**把净值详情判死（与 pingzhong 同一条纪律）
            val (divRows, divKnown) = dividendsOf(code, force)
            // 近 5/20/60 个交易日的涨跌：用净值序列自己算（基金公司给的 yieldMonth 是自然月口径且可能滞后）。
            // 净值拉不到就三格全 null —— **不许"有多少算多少"**（见 RangeStats.changeNd 的 KDoc）。
            val navSeries = (runCatching { navHistory(code) }.getOrNull() as? FundResult.Ok)
                ?.value?.map { it.unit }.orEmpty()
            FundDetail(
                code = code,
                name = d["name"].asStringOrNull() ?: code,
                investType = d["investType"].asStringOrNull() ?: "—",
                investStyle = d["investStyle"].asStringOrNull(),
                investWorth = d["investWorth"].asStringOrNull(),
                fundFirstClass = d["fundFirstClass"].asStringOrNull(),
                setupDate = d["setupDate"].asStringOrNull(),
                isIndexFund = d["isIndexFund"].asBoolOr(false),
                isQdii = d["isQDII"].asBoolOr(false),
                nav = d["nav"].asDoubleOr(0.0),
                navDate = d["latestPriceDate"].asStringOrNull(),
                // 日涨幅：`/get-fund-detail-v310` **没有 `dailyYield` 这个字段**（2026-11-26 实测 57 个键里
                // 一个都没有），真名是 `lastYield`（比例，0.008461 = +0.846%），与净值历史末点
                // `equityReturn/change` 逐位一致。以前读 `dailyYield` → 恒 0.0 → 基金页「日涨幅」永远 0.00%。
                // 保留 `dailyYield` 作兜底：万一上游改回旧名，两边都认。
                dailyPct = d["lastYield"].asDoubleOr(d["dailyYield"].asDoubleOr(0.0)) * 100.0,
                weekPct = d.nullablePct("yieldWeek"),
                monthPct = d.nullablePct("yieldMonth"),
                quarterPct = d.nullablePct("yieldQuarter"),
                halfYearPct = d.nullablePct("yieldHalfYear"),
                yearPct = d.nullablePct("yieldYear"),
                threeYearPct = d.nullablePct("yieldTreeYear"),
                thisYearPct = d.nullablePct("yieldThisYear"),
                sinceFoundPct = d.nullablePct("yieldSinceFound"),
                maxDownYearPct = d.nullablePct("maxdownYear"),
                maxDownThreeYearPct = d.nullablePct("maxdownThreeYear"),
                purchaseFeeText = d["purchFeeRatio"].asStringOrNull(),
                redeemFeeText = d["redemFeeRatio"].asStringOrNull(),
                purchaseType = d["purchaseType"].asStringOrNull(),
                change5d = com.ceres.data.stat.RangeStats.changeNd(navSeries, 5),
                change20d = com.ceres.data.stat.RangeStats.changeNd(navSeries, 20),
                change60d = com.ceres.data.stat.RangeStats.changeNd(navSeries, 60),
                rankLatest = pz.ranks.lastOrNull(),
                rankSeries = pz.ranks,
                scaleSeries = pz.scales,
                assetAllocation = pz.assets,
                managers = pz.managers,
                cumulative = pz.cum,
                evaluation = pz.eval,
                dividends = divRows.map { r ->
                    FundDividend(
                        year = r.year,
                        recordDate = r.recordDate,
                        exDate = r.exDate,
                        planText = r.planText,
                        // 页面单位是「每 10 份」，这里显式除 10；原文留在 planText 里可核对
                        dividendPerUnit = r.cashPer10?.let { it / 10.0 },
                        currency = "CNY",
                        payDate = r.payDate,
                    )
                },
                dividendsKnown = divKnown,
            )
        },
        encode = { f -> detailToJson(f) },
        decode = { text -> detailFromJson(Json.parse(text)) },
    )


    /** 档案页那六块（排名/规模/资产配置/经理/累计收益/评价）的一次性搬运单元。 */
    private data class Pingzhong(
        val ranks: List<PingzhongData.RankPoint> = emptyList(),
        val scales: List<PingzhongData.ScalePoint> = emptyList(),
        val assets: List<PingzhongData.AssetPoint> = emptyList(),
        val managers: List<PingzhongData.Manager> = emptyList(),
        val cum: List<PingzhongData.CumPoint> = emptyList(),
        val eval: PingzhongData.Evaluation? = null,
    )


    private suspend fun pingzhong(code: String, force: Boolean): Pingzhong {
        val r = cacheOrFetch(
            key = "pingzhong-$code",
            ttlMs = 24 * 3600_000L,
            force = force,
            fetch = {
                val js = PingzhongData.fetch(code)
                    ?: throw FundSource.FundApiError("基金档案页取不到（$code）")
                Pingzhong(
                    ranks = PingzhongData.parseRank(js),
                    scales = PingzhongData.parseScale(js),
                    assets = PingzhongData.parseAssetAllocation(js),
                    managers = PingzhongData.parseManagers(js),
                    cum = PingzhongData.parseCumulative(js),
                    eval = PingzhongData.parseEvaluation(js),
                )
            },
            encode = { p -> pingzhongToJson(p) },
            decode = { text -> pingzhongFromJson(Json.parse(text)) },
        )
        return (r as? FundResult.Ok)?.value ?: Pingzhong()
    }

    private fun ranksJson(ranks: List<PingzhongData.RankPoint>): String = buildString(512) {
        append('[')
        ranks.forEachIndexed { i, p ->
            if (i > 0) append(',')
            append("{\"d\":").append(quote(p.date)).append(",\"k\":").append(p.rank)
                .append(",\"t\":").append(p.total).append('}')
        }
        append(']')
    }

    private fun scalesJson(scales: List<PingzhongData.ScalePoint>): String = buildString(256) {
        append('[')
        scales.forEachIndexed { i, p ->
            if (i > 0) append(',')
            append("{\"d\":").append(quote(p.date)).append(",\"y\":").append(p.scaleYi)
                .append(",\"m\":").append(p.momPct ?: "null").append('}')
        }
        append(']')
    }

    /** 三列占比 + 净资产；缺的那列写 `null`（不写 0：0% 与"没给"不一样）。 */
    private fun assetsJson(assets: List<PingzhongData.AssetPoint>): String = buildString(512) {
        append('[')
        assets.forEachIndexed { i, p ->
            if (i > 0) append(',')
            append("{\"d\":").append(quote(p.date))
                .append(",\"s\":").append(p.stockPct ?: "null")
                .append(",\"b\":").append(p.bondPct ?: "null")
                .append(",\"c\":").append(p.cashPct ?: "null")
                .append(",\"n\":").append(p.netAssetsYi ?: "null").append('}')
        }
        append(']')
    }

    private fun managersJson(ms: List<PingzhongData.Manager>): String = buildString(512) {
        append('[')
        ms.forEachIndexed { i, m ->
            if (i > 0) append(',')
            append("{\"id\":").append(quote(m.id)).append(",\"n\":").append(quote(m.name))
                .append(",\"star\":").append(m.star)
                .append(",\"w\":").append(quote(m.workTime))
                .append(",\"fs\":").append(quote(m.fundSize))
                .append(",\"tr\":").append(m.tenureReturnPct ?: "null")
                .append(",\"avr\":").append(m.powerAvr ?: "null")
                .append(",\"ps\":[")
            m.powerScores.forEachIndexed { j, (k, v) ->
                if (j > 0) append(',')
                append("{\"k\":").append(quote(k)).append(",\"v\":").append(v).append('}')
            }
            append("]}")
        }
        append(']')
    }

    private fun cumJson(cs: List<PingzhongData.CumPoint>): String = buildString(512) {
        append('[')
        cs.forEachIndexed { i, p ->
            if (i > 0) append(',')
            append("{\"d\":").append(quote(p.date)).append(",\"f\":").append(p.fundPct)
                .append(",\"p\":").append(p.peerPct ?: "null").append('}')
        }
        append(']')
    }

    private fun evalJson(e: PingzhongData.Evaluation?): String {
        if (e == null) return "null"
        return buildString(256) {
            append("{\"avr\":").append(e.avr ?: "null").append(",\"items\":[")
            e.items.forEachIndexed { j, (k, v) ->
                if (j > 0) append(',')
                append("{\"k\":").append(quote(k)).append(",\"v\":").append(v).append('}')
            }
            append("]}")
        }
    }

    private fun pingzhongToJson(p: Pingzhong): String =
        "{\"r\":" + ranksJson(p.ranks) +
            ",\"s\":" + scalesJson(p.scales) +
            ",\"a\":" + assetsJson(p.assets) +
            ",\"m\":" + managersJson(p.managers) +
            ",\"c\":" + cumJson(p.cum) +
            ",\"e\":" + evalJson(p.eval) + "}"

    /** JSON `null` → null；数字 → Double。**负数照收**（规模环比 -7.26% 是有意义的数据）。 */
    private fun nullableDouble(v: JsonValue?): Double? =
        if (v == null || v is JsonValue.Null) null else v.asDoubleOr(Double.NaN).takeIf { !it.isNaN() }

    private fun pingzhongFromJson(v: JsonValue): Pingzhong = Pingzhong(
        ranks = (v["r"].asArray() ?: emptyList()).mapNotNull { e ->
            val d = e["d"].asStringOrNull() ?: return@mapNotNull null
            PingzhongData.RankPoint(d, e["k"].asDoubleOr(0.0).toInt(), e["t"].asDoubleOr(0.0).toInt())
        }.filter { it.rank > 0 && it.total > 0 },
        scales = (v["s"].asArray() ?: emptyList()).mapNotNull { e ->
            val d = e["d"].asStringOrNull() ?: return@mapNotNull null
            PingzhongData.ScalePoint(d, e["y"].asDoubleOr(0.0), nullableDouble(e["m"]))
        }.filter { it.scaleYi > 0.0 },
        assets = (v["a"].asArray() ?: emptyList()).mapNotNull { e ->
            val d = e["d"].asStringOrNull() ?: return@mapNotNull null
            PingzhongData.AssetPoint(d, nullableDouble(e["s"]), nullableDouble(e["b"]),
                nullableDouble(e["c"]), nullableDouble(e["n"]))
        },
        managers = (v["m"].asArray() ?: emptyList()).mapNotNull { e ->
            val id = e["id"].asStringOrNull() ?: return@mapNotNull null
            PingzhongData.Manager(
                id = id,
                name = e["n"].asStringOrNull() ?: return@mapNotNull null,
                star = e["star"].asDoubleOr(0.0).toInt(),
                workTime = e["w"].asStringOrNull() ?: "",
                fundSize = e["fs"].asStringOrNull() ?: "",
                tenureReturnPct = nullableDouble(e["tr"]),
                powerAvr = nullableDouble(e["avr"]),
                powerScores = (e["ps"].asArray() ?: emptyList()).mapNotNull { q ->
                    val k = q["k"].asStringOrNull() ?: return@mapNotNull null
                    k to q["v"].asDoubleOr(0.0)
                },
            )
        },
        cum = (v["c"].asArray() ?: emptyList()).mapNotNull { e ->
            val d = e["d"].asStringOrNull() ?: return@mapNotNull null
            PingzhongData.CumPoint(d, e["f"].asDoubleOr(0.0), nullableDouble(e["p"]))
        },
        eval = (v["e"] as? JsonValue.Obj)?.let { o ->
            PingzhongData.Evaluation(
                avr = nullableDouble(o["avr"]),
                items = (o["items"].asArray() ?: emptyList()).mapNotNull { q ->
                    val k = q["k"].asStringOrNull() ?: return@mapNotNull null
                    k to q["v"].asDoubleOr(0.0)
                },
            )
        },
    )

    // ---------------------------------------------------------------- 历史净值

    suspend fun navHistory(code: String, force: Boolean = false): FundResult<List<FundNavPoint>> = cacheOrFetch(
        key = "nav-$code",
        // 净值一天一根，缓存到明天开盘前；判据交给当天日期，不做滑动 TTL
        ttlMs = 12 * 3600_000L,
        force = force,
        fetch = {
            val d = FundSource.dataOf(FundSource.post("/get-position-nav", """{"code":"$code"}"""), "nav")
            d["nav"].asArray().mapNotNull { row ->
                val date = row["d"].asStringOrNull() ?: return@mapNotNull null
                FundNavPoint(
                    date = date,
                    unit = row["n"].asDoubleOr(Double.NaN).takeIf { !it.isNaN() } ?: return@mapNotNull null,
                    accum = row["a"].asDoubleOr(0.0),
                    change = row["y"].asDoubleOr(0.0),
                )
            }
        },
        encode = { list ->
            list.joinToString(",", "[", "]") { p ->
                """{"d":"${p.date}","n":${p.unit},"a":${p.accum},"y":${p.change}}"""
            }
        },
        decode = { text ->
            Json.parse(text).asArray().mapNotNull { row ->
                FundNavPoint(
                    date = row["d"].asStringOrNull() ?: return@mapNotNull null,
                    unit = row["n"].asDoubleOr(0.0),
                    accum = row["a"].asDoubleOr(0.0),
                    change = row["y"].asDoubleOr(0.0),
                )
            }.ifEmpty { null }
        },
    )

    // ---------------------------------------------------------------- 今日估值


    private val estimateMemo = LinkedHashMap<String, Pair<Long, List<FundEstimatePoint>>>()

    suspend fun estimate(code: String, force: Boolean = false): FundResult<List<FundEstimatePoint>> {
        val now = System.currentTimeMillis()
        if (!force) {
            estimateMemo[code]?.let { (at, v) -> if (now - at < 30_000L) return FundResult.Ok(v) }
        }
        return try {
            val rows = FundSource.post("/get-net-worth-es", """{"code":"$code"}""").asArray()
                .mapNotNull { row ->
                    val quote = row["quote"].asDoubleOr(Double.NaN).takeIf { !it.isNaN() }
                        ?: return@mapNotNull null
                    // 接口里 quote 有时是字符串 "0.9370"，asDoubleOr 已兼容
                    FundEstimatePoint(
                        time = row["update"].asStringOrNull() ?: "",
                        unit = quote,
                        change = row["change"].asDoubleOr(0.0),
                    )
                }
            if (rows.isEmpty()) {
                FundResult.Err("估值接口没有返回数据（该基金今天可能还没有估值）")
            } else {
                estimateMemo[code] = now to rows
                while (estimateMemo.size > 8) estimateMemo.remove(estimateMemo.keys.first())
                FundResult.Ok(rows)
            }
        } catch (e: Throwable) {
            if (RuntimeLog.enabled) RuntimeLog.warn("fund/estimate", e)
            FundResult.Err(describe(e, "估值"))
        }
    }

    // ---------------------------------------------------------------- 持仓

    suspend fun holdings(code: String, force: Boolean = false): FundResult<List<FundHolding>> = cacheOrFetch(
        key = "hold-$code",
        ttlMs = 12 * 3600_000L,
        force = force,
        fetch = {
            val d = FundSource.dataOf(FundSource.post("/get-fund-position-ratio", """{"code":"$code"}"""), "hold")
            // 实测形状：data.data = [ { code, type, isQDII, position: [ {code,name,weight,value,...} ] } ]
            val first = d["data"].asArray().firstOrNull()
                ?: throw FundSource.FundApiError("该基金没有公开持仓明细")
            first["position"].asArray().mapNotNull { row ->
                val c = row["code"].asStringOrNull() ?: return@mapNotNull null
                FundHolding(
                    code = c,
                    name = row["name"].asStringOrNull() ?: c,
                    weightPct = row["weight"].asDoubleOr(0.0),
                    valueYuan = row["value"].asDoubleOr(0.0),
                    stockChange = row["change"].asDoubleOr(0.0),
                    industry = row["industry"].asStringOrNull(),
                )
            }
        },
        encode = { list ->
            list.joinToString(",", "[", "]") { h ->
                """{"code":"${h.code}","name":${quote(h.name)},"w":${h.weightPct},"v":${h.valueYuan},"c":${h.stockChange},"i":${h.industry?.let { quote(it) } ?: "null"}}"""
            }
        },
        decode = { text ->
            Json.parse(text).asArray().mapNotNull { row ->
                val c = row["code"].asStringOrNull() ?: return@mapNotNull null
                FundHolding(
                    code = c,
                    name = row["name"].asStringOrNull() ?: c,
                    weightPct = row["w"].asDoubleOr(0.0),
                    valueYuan = row["v"].asDoubleOr(0.0),
                    stockChange = row["c"].asDoubleOr(0.0),
                    industry = row["i"].asStringOrNull(),
                )
            }.ifEmpty { null }
        },
    )

    // ---------------------------------------------------------------- 持仓报告期


    suspend fun holdingsAsOf(code: String, force: Boolean = false): String? {
        val r = cacheOrFetch(
            key = "holdasof-$code",
            ttlMs = 24 * 3600_000L,
            force = force,
            fetch = {
                val url = "https://fundf10.eastmoney.com/FundArchivesDatas.aspx" +
                    "?type=jjcc&code=$code&topline=10"
                val html = FundSource.recordSelfLeg("fund-eastmoney") {
                    Em.httpGet(url, "https://fundf10.eastmoney.com/", Charsets.UTF_8)
                }
                    ?: throw FundSource.FundApiError("持仓报告期接口不可达（$code）")
                // 只认第一处（最新一期），后面的历史季度不要
                val m = Regex("截止至：<font class='px12'>(\\d{4}-\\d{2}-\\d{2})</font>").find(html)
                m?.groupValues?.get(1) ?: throw FundSource.FundApiError("持仓页没有报告期（$code）")
            },
            encode = { it },
            decode = { text -> text.takeIf { it.length >= 10 } },
        )
        return (r as? FundResult.Ok)?.value
    }

    /**
     * 基金分红（G27）：天天基金分红页 `fhsp_<code>.html`。
     *
     * 返回 `(rows, known)`：`known=true` 且 `rows` 空 = **这只基金从没分过红**（005827 实测），
     * `known=false` = 页面取不到（别拿它当"不分红"）。
     *
     * 单独一条缓存（24h）：分红一年最多几次，跟净值缓存一起过期没必要。
     */
    private suspend fun dividendsOf(code: String, force: Boolean): Pair<List<FundDividendPage.Row>, Boolean> {
        val r = cacheOrFetch(
            key = "fhsp-$code",
            ttlMs = 24 * 3600_000L,
            force = force,
            fetch = {
                val url = "https://fundf10.eastmoney.com/fhsp_$code.html"
                val html = FundSource.recordSelfLeg("fund-eastmoney") {
                    Em.httpGet(url, "https://fundf10.eastmoney.com/", Charsets.UTF_8)
                }
                    ?: throw FundSource.FundApiError("基金分红页不可达（$code）")
                // 空列表也是"取到了"（页面明确写「暂无分红信息!」），所以这里只用异常表示没取到
                FundDividendPage.parse(html)
            },
            encode = { rows ->
                buildString(256) {
                    append('[')
                    rows.forEachIndexed { i, r ->
                        if (i > 0) append(',')
                        append("{\"year\":\"").append(r.year).append("\",\"recordDate\":\"").append(r.recordDate)
                        append("\",\"exDate\":\"").append(r.exDate).append("\",\"planText\":\"").append(r.planText)
                        append("\",\"cashPer10\":").append(r.cashPer10?.toString() ?: "null")
                        append(",\"payDate\":\"").append(r.payDate).append("\"}")
                    }
                    append(']')
                }
            },
            decode = { text ->
                Json.parse(text).asArray().map { o ->
                    FundDividendPage.Row(
                        year = o["year"].asStringOrNull() ?: "",
                        recordDate = o["recordDate"].asStringOrNull() ?: "",
                        exDate = o["exDate"].asStringOrNull() ?: "",
                        planText = o["planText"].asStringOrNull() ?: "",
                        cashPer10 = o["cashPer10"].asDoubleOr(0.0).takeIf { it > 0.0 },
                        payDate = o["payDate"].asStringOrNull() ?: "",
                    )
                }
            },
        )
        return when (r) {
            is FundResult.Ok -> r.value to true
            is FundResult.Err -> emptyList<FundDividendPage.Row>() to false
        }
    }

    // ---------------------------------------------------------------- 标签

    suspend fun tags(code: String): FundResult<List<FundTagGroup>> = try {
        val root = FundSource.post("/get-fund-tag", """{"code":"$code"}""")
        val out = ArrayList<FundTagGroup>()
        listOf("fund", "manager").forEach { kind ->
            root[kind].asArray().forEach { row ->
                val text = row["txt"].asStringOrNull() ?: return@forEach
                val tips = when (val t = row["tips"]) {
                    is JsonValue.Arr -> t.items.mapNotNull { it.asStringOrNull() }
                    null -> emptyList()
                    else -> listOfNotNull(t.asStringOrNull())
                }
                out += FundTagGroup(kind = kind, text = text, tips = tips)
            }
        }
        if (out.isEmpty()) FundResult.Err("该基金没有评价标签") else FundResult.Ok(out)
    } catch (e: Throwable) {
        if (RuntimeLog.enabled) RuntimeLog.warn("fund/tags", e)
        FundResult.Err(describe(e, "评价标签"))
    }

    // ---------------------------------------------------------------- 内部

    private fun describe(e: Throwable, what: String): String = when (e) {
        is FundSource.FundApiError -> "$what：${e.message}"
        is java.net.UnknownHostException -> "$what：域名解析失败（检查网络）"
        is java.net.SocketTimeoutException -> "$what：请求超时"
        else -> "$what：${e.javaClass.simpleName}${e.message?.let { " · $it" } ?: ""}"
    }


    private suspend fun <T> cacheOrFetch(
        key: String,
        ttlMs: Long,
        force: Boolean,
        fetch: suspend () -> T,
        encode: (T) -> String,
        decode: (String) -> T?,
    ): FundResult<T> {
        val file = dir?.let { File(it, "$key.json") }
        if (!force && file != null && file.isFile && System.currentTimeMillis() - file.lastModified() < ttlMs) {
            val cached = runCatching { withContext(Pools.decode) { decode(file.readText()) } }.getOrNull()
            if (cached != null) return FundResult.Ok(cached)
        }
        return try {
            val fresh = fetch()
            if (file != null) {
                runCatching {
                    withContext(Pools.local) {
                        file.parentFile?.mkdirs()
                        val tmp = File(file.parentFile, "${file.name}.tmp")
                        tmp.writeText(encode(fresh))
                        if (!tmp.renameTo(file)) {
                            file.delete()
                            tmp.renameTo(file)
                        }
                    }
                }.onFailure { if (RuntimeLog.enabled) RuntimeLog.warn("fund/cache", it) }
            }
            FundResult.Ok(fresh)
        } catch (e: Throwable) {
            if (RuntimeLog.enabled) RuntimeLog.warn("fund/$key", e)
            FundResult.Err(describe(e, "基金数据"))
        }
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        s.forEach { c ->
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private fun detailToJson(f: FundDetail): String = buildString(256) {
        append("{\"code\":").append(quote(f.code))
        append(",\"name\":").append(quote(f.name))
        append(",\"investType\":").append(quote(f.investType))
        append(",\"investStyle\":").append(f.investStyle?.let { quote(it) } ?: "null")
        append(",\"investWorth\":").append(f.investWorth?.let { quote(it) } ?: "null")
        append(",\"fundFirstClass\":").append(f.fundFirstClass?.let { quote(it) } ?: "null")
        append(",\"setupDate\":").append(f.setupDate?.let { quote(it) } ?: "null")
        append(",\"isIndexFund\":").append(f.isIndexFund)
        append(",\"isQdii\":").append(f.isQdii)
        append(",\"nav\":").append(f.nav)
        append(",\"navDate\":").append(f.navDate?.let { quote(it) } ?: "null")
        append(",\"dailyPct\":").append(f.dailyPct)
        append(",\"weekPct\":").append(f.weekPct ?: "null")
        append(",\"change5d\":").append(f.change5d ?: "null")
        append(",\"change20d\":").append(f.change20d ?: "null")
        append(",\"change60d\":").append(f.change60d ?: "null")
        append(",\"monthPct\":").append(f.monthPct ?: "null")
        append(",\"quarterPct\":").append(f.quarterPct ?: "null")
        append(",\"halfYearPct\":").append(f.halfYearPct ?: "null")
        append(",\"yearPct\":").append(f.yearPct ?: "null")
        append(",\"threeYearPct\":").append(f.threeYearPct ?: "null")
        append(",\"thisYearPct\":").append(f.thisYearPct ?: "null")
        append(",\"sinceFoundPct\":").append(f.sinceFoundPct ?: "null")
        append(",\"maxDownYearPct\":").append(f.maxDownYearPct ?: "null")
        append(",\"maxDownThreeYearPct\":").append(f.maxDownThreeYearPct ?: "null")
        append(",\"purchaseFeeText\":").append(f.purchaseFeeText?.let { quote(it) } ?: "null")
        append(",\"redeemFeeText\":").append(f.redeemFeeText?.let { quote(it) } ?: "null")
        append(",\"purchaseType\":").append(f.purchaseType?.let { quote(it) } ?: "null")
        // 排名/规模两块也要进缓存：不写进来，热启一轮就丢（UI 会莫名从"122/603"变回「—」）
        append(",\"rankLatest\":").append(
            f.rankLatest?.let { "{\"d\":${quote(it.date)},\"k\":${it.rank},\"t\":${it.total}}" } ?: "null"
        )
        append(",\"rankSeries\":").append(ranksJson(f.rankSeries))
        append(",\"scaleSeries\":").append(scalesJson(f.scaleSeries))
        append(",\"assetAllocation\":").append(assetsJson(f.assetAllocation))
        append(",\"managers\":").append(managersJson(f.managers))
        append(",\"cumulative\":").append(cumJson(f.cumulative))
        append(",\"evaluation\":").append(evalJson(f.evaluation))
        // 分红也要进缓存：否则热启一轮，UI 上"从没分过红"与"没取到"就分不清了
        append(",\"dividendsKnown\":").append(f.dividendsKnown)
        append(",\"dividends\":[")
        f.dividends.forEachIndexed { i, d ->
            if (i > 0) append(',')
            append("{\"year\":").append(quote(d.year))
            append(",\"recordDate\":").append(quote(d.recordDate))
            append(",\"exDate\":").append(quote(d.exDate))
            append(",\"planText\":").append(quote(d.planText))
            append(",\"dividendPerUnit\":").append(d.dividendPerUnit ?: "null")
            append(",\"currency\":").append(quote(d.currency))
            append(",\"payDate\":").append(quote(d.payDate))
            append('}')
        }
        append(']')
        append('}')
    }

    private fun detailFromJson(d: JsonValue): FundDetail? {
        val code = d["code"].asStringOrNull() ?: return null
        return FundDetail(
            code = code,
            name = d["name"].asStringOrNull() ?: code,
            investType = d["investType"].asStringOrNull() ?: "—",
            investStyle = d["investStyle"].asStringOrNull(),
            investWorth = d["investWorth"].asStringOrNull(),
            fundFirstClass = d["fundFirstClass"].asStringOrNull(),
            setupDate = d["setupDate"].asStringOrNull(),
            isIndexFund = d["isIndexFund"].asBoolOr(false),
            isQdii = d["isQdii"].asBoolOr(false),
            nav = d["nav"].asDoubleOr(0.0),
            navDate = d["navDate"].asStringOrNull(),
            dailyPct = d["dailyPct"].asDoubleOr(0.0),
            weekPct = d.nullablePct("weekPct"),
            change5d = d.nullablePct("change5d"),
            change20d = d.nullablePct("change20d"),
            change60d = d.nullablePct("change60d"),
            monthPct = d.nullablePct("monthPct"),
            quarterPct = d.nullablePct("quarterPct"),
            halfYearPct = d.nullablePct("halfYearPct"),
            yearPct = d.nullablePct("yearPct"),
            threeYearPct = d.nullablePct("threeYearPct"),
            thisYearPct = d.nullablePct("thisYearPct"),
            sinceFoundPct = d.nullablePct("sinceFoundPct"),
            maxDownYearPct = d.nullablePct("maxDownYearPct"),
            maxDownThreeYearPct = d.nullablePct("maxDownThreeYearPct"),
            purchaseFeeText = d["purchaseFeeText"].asStringOrNull(),
            redeemFeeText = d["redeemFeeText"].asStringOrNull(),
            purchaseType = d["purchaseType"].asStringOrNull(),
            rankLatest = d["rankLatest"]?.let { r ->
                val dd = r["d"].asStringOrNull() ?: return@let null
                PingzhongData.RankPoint(dd, r["k"].asDoubleOr(0.0).toInt(), r["t"].asDoubleOr(0.0).toInt())
            },
            rankSeries = (d["rankSeries"].asArray() ?: emptyList()).mapNotNull { e ->
                val dd = e["d"].asStringOrNull() ?: return@mapNotNull null
                PingzhongData.RankPoint(dd, e["k"].asDoubleOr(0.0).toInt(), e["t"].asDoubleOr(0.0).toInt())
            },
            scaleSeries = (d["scaleSeries"].asArray() ?: emptyList()).mapNotNull { e ->
                val dd = e["d"].asStringOrNull() ?: return@mapNotNull null
                PingzhongData.ScalePoint(dd, e["y"].asDoubleOr(0.0),
                e["m"].let { if (it == null || it is JsonValue.Null) null else it.asDoubleOr(0.0) })
            },
            assetAllocation = (d["assetAllocation"].asArray() ?: emptyList()).mapNotNull { e ->
                val dd = e["d"].asStringOrNull() ?: return@mapNotNull null
                PingzhongData.AssetPoint(dd, nullableDouble(e["s"]), nullableDouble(e["b"]),
                    nullableDouble(e["c"]), nullableDouble(e["n"]))
            },
            managers = (d["managers"].asArray() ?: emptyList()).mapNotNull { e ->
                val id = e["id"].asStringOrNull() ?: return@mapNotNull null
                PingzhongData.Manager(id, e["n"].asStringOrNull() ?: return@mapNotNull null,
                    e["star"].asDoubleOr(0.0).toInt(), e["w"].asStringOrNull() ?: "",
                    e["fs"].asStringOrNull() ?: "", nullableDouble(e["tr"]), nullableDouble(e["avr"]),
                    (e["ps"].asArray() ?: emptyList()).mapNotNull { q ->
                        val k = q["k"].asStringOrNull() ?: return@mapNotNull null
                        k to q["v"].asDoubleOr(0.0)
                    })
            },
            cumulative = (d["cumulative"].asArray() ?: emptyList()).mapNotNull { e ->
                val dd = e["d"].asStringOrNull() ?: return@mapNotNull null
                PingzhongData.CumPoint(dd, e["f"].asDoubleOr(0.0), nullableDouble(e["p"]))
            },
            dividends = d["dividends"].asArray().map { o ->
                FundDividend(
                    year = o["year"].asStringOrNull() ?: "",
                    recordDate = o["recordDate"].asStringOrNull() ?: "",
                    exDate = o["exDate"].asStringOrNull() ?: "",
                    planText = o["planText"].asStringOrNull() ?: "",
                    dividendPerUnit = if (o["dividendPerUnit"].asDoubleOr(0.0) > 0.0) o["dividendPerUnit"].asDoubleOr(0.0) else null,
                    currency = o["currency"].asStringOrNull() ?: "CNY",
                    payDate = o["payDate"].asStringOrNull() ?: "",
                )
            },
            dividendsKnown = d["dividendsKnown"].asBoolOr(false),
            evaluation = (d["evaluation"] as? JsonValue.Obj)?.let { o ->
                PingzhongData.Evaluation(nullableDouble(o["avr"]),
                    (o["items"].asArray() ?: emptyList()).mapNotNull { q ->
                        val k = q["k"].asStringOrNull() ?: return@mapNotNull null
                        k to q["v"].asDoubleOr(0.0)
                    })
            },
        )
    }
}

/** 缺字段返回 null（界面显示「—」），有字段则原样 —— 不把缺数据当 0。 */
// 下面三个是"可空接收者"的桥：`JsonValue` 的成员函数只存在于非空类型上，
// 而 `obj["k"]` 天然可空（键可能不存在）。没有这三个，取值处会到处写 `?.` 或 `!!`，
// 前者让链式解析断掉、后者会在字段缺失时崩 —— 基金接口的字段确实会缺（港股/QDII 缺日内估值）。
private fun JsonValue?.asStringOrNull(): String? = this?.asStringOrNull()

private fun JsonValue?.asDoubleOr(default: Double = 0.0): Double = this?.asDoubleOr(default) ?: default

private fun JsonValue?.asArray(): kotlin.collections.List<JsonValue> = this?.asArray() ?: emptyList()

private fun JsonValue?.nullablePct(key: String): Double? {
    val v = this?.get(key) ?: return null
    if (v is JsonValue.Null) return null
    val d = v.asDoubleOr(Double.NaN)
    return if (d.isNaN()) null else d
}

private fun JsonValue?.asIntOr(default: Int): Int {
    val v = this ?: return default
    if (v is JsonValue.Null) return default
    val d = v.asDoubleOr(Double.NaN)
    return if (d.isNaN()) default else d.toInt()
}

private fun JsonValue?.asBoolOr(default: Boolean): Boolean = when (this) {
    is JsonValue.Bool -> value
    is JsonValue.Num -> toDoubleOr(0.0) != 0.0
    is JsonValue.Str -> value.equals("true", true) || value == "1"
    else -> default
}
