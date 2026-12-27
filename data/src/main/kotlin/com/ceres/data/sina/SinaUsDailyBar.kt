package com.ceres.data.sina

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.eastmoney.Em

/**
 * 美股日 K（新浪 `US_MinKService.getDailyK`）。
 *
 * 与 [UsIndexSource] 同一个接口、不同符号：那边是 `.dji`/`.ixic`/`.inx` 这种**指数**符号，
 * 这里是 `AAPL` 这种**股票**符号。两者可以合并，但先分开写——指数那支已经在用、行为稳定，
 * 合并只会让"哪一处改了"变得难查（而且指数分支的 `supports()` 是精确白名单，股票是"任意大写字母"）。
 *
 * ## 体积坑（perf 实测，也是最容易把内存吃爆的地方）
 *
 * 这个接口**一次返回全历史**：`AAPL` 是 **943,808 字节**（1984 年至今约 1 万根）。
 * 所以这里必须：
 * 1. 解析后**立刻截断到请求条数**（只 `takeLast(n)`，不把整包塞进任何缓存）；
 * 2. 设硬上限 [MAX_BARS] = 5000（再多的日线对手机屏没有意义，却能让一次请求吃掉几 MB）。
 * 缓存层若按"整包"存，一次点击就等于把 1 万根 K 线写进磁盘，这是明确禁止的。
 *
 * ## 口径
 *
 * 列 `d/o/h/l/c/v/a`：日期、开、高、低、收、成交量（**股**）、成交额（元，实测恒为 `"0"`）。
 * 成交量同样 `/100` 转手；成交额源未提供 → 0，不用 量×价 编。
 */
object SinaUsDailyBar {

    private const val BASE =
        "https://stock.finance.sina.com.cn/usstock/api/jsonp.php/var%20t=/US_MinKService.getDailyK"

    /** 新浪要求带一个缓存穿透参数（网页端用 3），缺了会回空。 */
    private const val QN = "___qn=3"

    private const val REFERER = "https://finance.sina.com.cn"

    /** 一次请求的硬上限：超过这个数对手机没有意义，却会让一次响应几 MB。 */
    private const val MAX_BARS = 5000

    /** 美股 secid（`105.`/`106.`/`107.`）→ 新浪符号（原样大写代码）。 */
    fun symbolOf(secid: String): String? {
        val head = secid.substringBefore('.', "")
        if (head != "105" && head != "106" && head != "107") return null
        val code = secid.substringAfter('.', "").trim().uppercase()
        if (code.isEmpty() || code.length > 6 || !code.all { it.isLetter() }) return null
        // **指数不归这条腿**（2026-11-27）：新浪对 `symbol=DJI` 只回 62 字节的 `var t=(null);`，
        // 而这条路 `burst=1` —— 白吃唯一令牌，还会把同池的个股一起拖住（60s 整桶冷却）。
        // 指数有专门的 `sina-us-index`（T1，1 QPS，按 `symbol=.` 分桶），见 `UsIndexSource`。
        if (code in INDEX_CODES) return null
        return code
    }

    /**
     * 美股指数代码（东财 `105.DJI`/`100.DJIA` 那一族）。
     *
     * 为什么不靠"形如 .dji 的点前缀"判断：这里拿到的是裸代码（`DJI`），点已经在 URL 里由
     * `UsIndexSource` 加了。名单写死比猜安全——猜错的代价是"把某只真股票当指数送走"。
     */
    private val INDEX_CODES = setOf("DJI", "DJIA", "IXIC", "INX", "NDX", "SPX")

    fun supports(secid: String): Boolean = symbolOf(secid) != null

    /** 日 K，按日期升序返回最后 [limit] 根（[limit] 会被夹到 [MAX_BARS] 之内）。 */
    fun bars(secid: String, limit: Int = 120): Result<List<Bar>> {
        val sym = symbolOf(secid) ?: return Result.Err("新浪美股日K不支持该标的（$secid）")
        val n = limit.coerceIn(1, MAX_BARS)
        val url = "$BASE?symbol=$sym&$QN"
        val body = Em.httpGet(url, REFERER, Charsets.UTF_8)
            ?: return Result.Err("新浪美股日K不可达（$sym）")
        val rows = runCatching { Json.parseLoose(body) }.getOrNull()?.asArray()
            ?: return Result.Err("新浪美股日K返回不可解析（$sym，${body.take(60)}）")
        if (rows.isEmpty()) return Result.Err("新浪美股日K为空（$sym）")

        // 只留最后 n 根再解析：整包是 1 万根、近 1 MB，为一个 120 根的画面解析全部是浪费
        val tail = if (rows.size > n) rows.subList(rows.size - n, rows.size) else rows
        val out = ArrayList<Bar>(tail.size)
        for (row in tail) {
            val date = row.str("d").takeIf { it.length >= 10 } ?: continue
            val close = row.num("c", Double.NaN).takeIf { !it.isNaN() } ?: continue
            out.add(
                Bar(
                    date = date,
                    open = row.num("o", close),
                    close = close,
                    high = row.num("h", close),
                    low = row.num("l", close),
                    // 股 → 手
                    // B11：美股 K 线量是股（源 `v` 就是股），不做 ÷100
                    volume = row.num("v", 0.0),
                    volumeUnit = com.ceres.data.VolumeUnit.SHARES,
                    amount = row.num("a", 0.0),
                )
            )
        }
        if (out.isEmpty()) return Result.Err("新浪美股日K解析后为空（$sym）")
        out.sortBy { it.date }
        return Result.Ok(out)
    }
}
