package com.ceres.data.tencent

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.eastmoney.Em


object TencentHkBar {

    private const val BASE = "https://ifzq.gtimg.cn/appstock/app/hkfqkline/get"

    /** 港股代码 → 腾讯符号：`116.00700` → `hk00700`。 */
    fun symbolOf(secid: String): String? {
        if (!secid.startsWith("116.")) return null
        val code = secid.substringAfter('.').trim()
        if (code.length != 5 || !code.all { it.isDigit() }) return null
        return "hk$code"
    }

    /** 本源是否负责该标的（港股个股；港股指数走别的腿，腾讯的 `hkHSI` 日 K 列形不同，未验不接）。 */
    fun supports(secid: String): Boolean = symbolOf(secid) != null

    /**
     * 前复权日 K，**按日期升序**返回最后 [limit] 根。
     *
     * 失败一律 `Result.Err`（不返回空列表）：空列表会让 UI 分不清"源没有"和"这段没数据"。
     */
    fun bars(secid: String, limit: Int = 120): Result<List<Bar>> {
        val sym = symbolOf(secid) ?: return Result.Err("腾讯港股日K不支持该标的（$secid）")
        val n = limit.coerceIn(1, 640)
        val url = "$BASE?param=$sym,day,,,$n,qfq"
        val body = Em.httpGet(url, charset = Charsets.UTF_8)
            ?: return Result.Err("腾讯港股日K不可达（$sym）")
        val root = runCatching { Json.parse(body) }.getOrNull()
            ?: return Result.Err("腾讯港股日K返回不可解析（$sym，${body.take(60)}）")
        val rows = root.path("data", sym, "qfqday")?.asArray()
            ?: root.path("data", sym, "day")?.asArray()
            ?: return Result.Err("腾讯港股日K没有 qfqday（$sym）")
        if (rows.isEmpty()) return Result.Err("腾讯港股日K为空（$sym）")

        val out = ArrayList<Bar>(rows.size)
        for (row in rows) {
            val a = row.asArray()
            if (a.size < 6) continue
            val date = a[0].asStringOrNull()?.takeIf { it.length >= 10 } ?: continue
            val open = a[1].asDoubleOr(Double.NaN).takeIf { !it.isNaN() } ?: continue
            val close = a[2].asDoubleOr(Double.NaN).takeIf { !it.isNaN() } ?: continue
            val high = a[3].asDoubleOr(Double.NaN).takeIf { !it.isNaN() } ?: continue
            val low = a[4].asDoubleOr(Double.NaN).takeIf { !it.isNaN() } ?: continue
            // 列序自检：任何一根 high<close 或 low>close 都说明列序变了，宁可报错也不画错图
            if (high + 1e-9 < close || low - 1e-9 > close) {
                return Result.Err("腾讯港股日K列序异常（$sym $date: 开$open 收$close 高$high 低$low）")
            }
            val shares = a[5].asDoubleOr(0.0)
            val amountWan = a.getOrNull(8)?.asDoubleOr(0.0) ?: 0.0
            out.add(
                Bar(
                    date = date,
                    open = open,
                    close = close,
                    high = high,
                    low = low,
                    // 股 → 手
                    // B11：港股 K 线量**保持股**（源第 5 列就是股），单位由 Bar 声明，UI 自己格式化
                    volume = shares,
                    volumeUnit = com.ceres.data.VolumeUnit.SHARES,
                    // 万 → 元；源没给就是 0（不拿 量×价 编）
                    amount = amountWan * 1e4,
                )
            )
        }
        if (out.isEmpty()) return Result.Err("腾讯港股日K解析后为空（$sym）")
        out.sortBy { it.date }
        return Result.Ok(if (out.size > n) out.takeLast(n) else out)
    }
}
