package com.ceres.data.bond
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result

/**
 * 新浪转债兜底源（列表 + 单只行情）。
 *
 * 只能给：价格 / 涨跌幅 / 成交额 / 昨收 —— 没有转股价、转股价值、溢价率、评级、正股联动。
 * 所以它排在东财后面，只在东财整段不可达时顶上，UI 会显示"降级数据源"提示。
 * 实测 2026-11-21 16:05 CST：node=hskzz_z 共 322 条（东财口径 315 只在市，差异来自
 * 未上市/待退市），单页 num 上限 100（传 500 仍回 100 行）。
 */
internal object SinaBondSource : BondSource {

    private const val REFERER = "https://finance.sina.com.cn"
    private const val API =
        "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/Market_Center.getHQNodeData"

    override val name: String get() = "sina"

    override suspend fun list(): Result<List<ConvertibleBond>> {
        val out = ArrayList<ConvertibleBond>(360)
        var page = 1
        while (page <= 8) {
            val url = "$API?page=$page&num=100&sort=changepercent&asc=0&node=hskzz_z"
            val body = BondHttp.get(url, REFERER) ?: break
            val rows = Json.tryParse(body)?.asArray() ?: break
            if (rows.isEmpty()) break
            var added = 0
            for (r in rows) {
                val b = rowToBond(r) ?: continue
                if (b.traded) {
                    out.add(b)
                    added++
                }
            }
            // 新浪分页越界会重复返回最后一页，所以以「本页没有新增」为终止条件
            if (added == 0) break
            page++
        }
        if (out.isEmpty()) return Result.Err("新浪 hskzz_z 节点无数据（302 或改版）")
        out.sortWith(compareByDescending<ConvertibleBond> { it.amount })
        return Result.Ok(out)
    }

    override suspend fun detail(code: String): Result<BondDetail> {
        val tx = TencentBond.txCode(code)
        if (tx.isEmpty()) return Result.Err("新浪源不认这个转债代码 $code")
        // 单只用新浪 hq 接口能拿到价格/昨收/五档，比整表筛更快
        val quoteUrl = "https://hq.sinajs.cn/list=$tx"
        val text = BondHttp.get(quoteUrl, REFERER, charset = "GBK") ?: return Result.Err("新浪单只行情不可达")
        val body = text.substringAfter('"', "").substringBefore('"')
        val f = body.split(',')
        if (f.size < 32) return Result.Err("新浪单只行情格式异常")
        val name = f[0]
        val open = FastDouble.parse(f[1]) ?: 0.0
        val prevClose = FastDouble.parse(f[2]) ?: 0.0
        val price = FastDouble.parse(f[3]) ?: 0.0
        if (price <= 0) return Result.Err("$name 现价为 0（停牌或未上市）")
        val pct = if (prevClose > 0) (price - prevClose) / prevClose * 100.0 else 0.0
        val bond = ConvertibleBond(
            code = code,
            name = name,
            price = price,
            pct = pct,
            amount = FastDouble.parse(f[9]) ?: 0.0,
            turnover = 0.0,
            stockCode = "",
            stockName = "",
            stockPct = 0.0,
            convPrice = 0.0,
            convValue = 0.0,
            convPremium = 0.0,
            remainSize = 0.0,
            remainYears = 0.0,
            rating = "",
            listed = "",
            source = "sina",
        )
        val notes = arrayListOf("降级到新浪：只有价格/涨跌/成交额，转股价值与溢价率暂缺", "开盘 $open 昨收 $prevClose")
        return Result.Ok(
            BondDetail(
                bond = bond,
                pureValue = null,
                bars = TencentBond.bars(code, 90),
                trends = emptyList(),
                book = TencentBond.book(code),
                redeemClause = "",
                resaleClause = "",
                notes = notes,
            )
        )
    }

    private fun rowToBond(r: JsonValue): ConvertibleBond? {
        val symbol = r.str("symbol")
        val code = r.str("code").ifBlank { symbol.takeLast(6) }
        if (code.isBlank()) return null
        val price = r.num("trade")
        if (price <= 0) return null
        val amount = r.num("amount")
        return ConvertibleBond(
            code = code,
            name = r.str("name"),
            price = price,
            pct = r.num("changepercent"),
            amount = amount,
            turnover = r.num("turnoverratio"),
            stockCode = "",
            stockName = "",
            stockPct = 0.0,
            convPrice = 0.0,
            convValue = 0.0,
            convPremium = 0.0,
            remainSize = 0.0,
            remainYears = 0.0,
            rating = "",
            listed = "",
            source = "sina",
        )
    }
}
