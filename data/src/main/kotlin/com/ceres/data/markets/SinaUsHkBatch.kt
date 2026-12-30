package com.ceres.data.markets
import com.ceres.data.units.FastDouble

import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.Em
import com.ceres.data.gate.SourceRegistry

/**
 * 港股 / 美股**批量**行情（新浪 `hq.sinajs.cn`，GBK，必须带 Referer）。
 *
 * ## 为什么需要它
 *
 * 腾讯一次能带几十只港美（80–96ms，最快），但它**不给 PE 与 52 周高低**；
 * 新浪虽然是 184–544ms，却能一次拿回这几列。两者组合：
 * 腾讯当主（快）、新浪当副（字段全 + 腾讯挂了能顶上），而不是"新浪只做备份"。
 *
 * ## 为什么单独一个文件
 *
 * `Em.parseQuotes` 是 A 股布局（32+ 列、量是**股**、按 sh/sz 推 secid）；
 * 港/美的列数与时序完全不同（港 25 列、美 38 列，且**美股没有昨收列**），
 * 混在一个解析器里必然互相踩。这里按"每市场一个解析函数"写死下标并附实测值。
 *
 * ## 实测字段表（2026-11-22，数据=11-20 收盘）
 *
 * ### 港股 `rt_hk00700`（25 列）
 * | 下标 | 含义 | 实测 |
 * |---|---|---|
 * | 0 | 英文名 | `TENCENT` |
 * | 1 | 中文名 | `腾讯控股` |
 * | 2 | 今开 | 341.0 |
 * | 3 | 昨收 | 348.4 |
 * | 4 | 最高 | 349.6 |
 * | 5 | 最低 | 339.6 |
 * | 6 | 现价 | 344.0 |
 * | 7 | 涨跌额 | −4.4 |
 * | 8 | 涨跌幅 **%** | −1.263 |
 * | 9 / 10 | 买一 / 卖一 | 343.8 / 344.0 |
 * | 11 | 成交额（**元**） | 14,089,992,865.68 |
 * | 12 | 成交量（**股**） | 41,094,469 |
 * | 15 / 16 | 52 周高 / 低 | 631.641 / 339.6 |
 * | 17 / 18 | 日期 / 时间 | `2026/11/20` / `16:08:36` |
 *
 * 港股**指数**（`rt_hkHSI`）只有 19 列且更简单：0 代码、1 名称、2 今开、3 昨收、4 高、5 低、
 * 6 现价、7 涨跌额、8 涨跌幅%，11 成交量、12 成交额，17/18 日期时间。
 *
 * ### 美股 `gb_aapl`（38 列）
 * | 下标 | 含义 | 实测 |
 * |---|---|---|
 * | 0 | 中文名 | `苹果` |
 * | 1 | 现价 | 342.56 |
 * | 2 | 涨跌幅 **%** | −1.90 |
 * | 3 | 时间 | `2026-11-21 09:17:17`（**美东时间**，不是北京时间） |
 * | 4 | 涨跌额 | −6.65 |
 * | 5 / 6 / 7 | 开 / 高 / 低 | 352.865 / 354.34 / 340.56 |
 * | 8 / 9 | 52 周高 / 低 | 360.83 / 242.35 |
 * | 10 | 成交量（**股**） | 80,692,545 |
 * | 12 | 总市值（**美元**） | 4,978,144,265,577 |
 * | 13 | EPS | 8.30 |
 * | 14 | PE | 41.27 |
 * | 19 | 总股本（股） | 14,532,181,999 |
 *
 * **美股没有昨收列**：昨收 = 现价 − 涨跌额（342.56 −(−6.65) = 349.21），这是唯一可靠算法。
 *
 * ## 单位（和 [Quote] 的约定对齐，别自行换算）
 *
 * - `volume`：港股/美股一律**股**（与腾讯港美一致；只有 A 股/ETF 才是手）
 * - `amount`：**元**（港股 CNY 计价即港币原值）
 * - `pct`：百分数（−1.263 表示 −1.263%），不是小数
 *
 * ## 限速
 *
 * 走 `SourceRegistry.SINA_HK` / `SINA_US`（3–4 QPS、带宽预算 50 只/请求），
 * 经 `Em.httpGet` 复用 `NetGate` 与 `SourceScheduler`，不另开限速通道。
 */
object SinaUsHkBatch {

    private const val HOST = "https://hq.sinajs.cn/list="
    private const val REFERER = "https://finance.sina.com.cn"

    /** 港股指数（`rt_hk` + 指数代码，无 00 前缀）。 */
    private val HK_INDEX = mapOf(
        "100.HSI" to "hkHSI",
        "116.HSI" to "hkHSI",
    )

    /**
     * 美股指数（`gb_ixic` / `gb_inx` / `gb_dji`）。
     *
     * 为什么要专门列一张表：`gb_` + 代码 的拼法只对**股票**成立，三个指数的符号是
     * `.ixic` / `.inx` / `.dji` 而不是 `NDX`/`SPX`/`DJIA`（那三个是东财的 secid 名，
     * 新浪 `gb_ndx` 会静默回空）。两套 secid 写法（东财大盘卡 `100.*`、
     * 东财市场号 `105.*`）都认，与 `UsIndexSource.SYMBOLS` 保持一致。
     */
    private val US_INDEX = mapOf(
        "100.DJIA" to "gb_dji", "100.NDX" to "gb_ixic", "100.SPX" to "gb_inx",
        "105.DJI" to "gb_dji", "105.IXIC" to "gb_ixic", "105.INX" to "gb_inx",
        "105.DJIA" to "gb_dji", "105.NDX" to "gb_ixic", "105.SPX" to "gb_inx",
        "100.DJI" to "gb_dji", "100.IXIC" to "gb_ixic", "100.INX" to "gb_inx",
    )

    /** secid → 新浪符号；null = 这个 secid 不归本模块管（交给腾讯/A 股链路）。 */
    fun symbolOf(secid: String): String? {
        val mkt = secid.substringBefore('.')
        val code = secid.substringAfter('.', "")
        if (code.isEmpty()) return null
        HK_INDEX[secid]?.let { return it }
        US_INDEX[secid]?.let { return it }
        return when (mkt) {
            "116" -> if (code.all { it.isDigit() }) "rt_hk" + code.padStart(5, '0') else null
            // 美股代码是字母（AAPL/MSFT/BRK.A），不能像港股那样要求"含数字"——
            // 这里只拦明显不是代码的输入（空/带空格/超长）。
            "105", "106", "107" -> if (code.isNotEmpty() && code.length <= 12 &&
                code.all { it.isLetterOrDigit() || it == '.' || it == '-' }
            ) "gb_" + code.lowercase() else null
            else -> null
        }
    }

    fun supports(secid: String): Boolean = symbolOf(secid) != null


    fun quotes(secids: List<String>): Result<List<Quote>> {
        // 一个新浪符号可能对应多个 secid（`100.NDX` 与 `105.IXIC` 都是 `gb_ixic`）：
        // 以前用 Map<String,String> 后写覆盖前写，同名的另一只**静默消失**（自选少一只、也不报错）。
        val wanted = LinkedHashMap<String, MutableList<String>>()   // sinaSymbol -> secids
        for (id in secids) {
            val sym = symbolOf(id) ?: continue
            wanted.getOrPut(sym) { ArrayList(1) }.add(id)
        }
        if (wanted.isEmpty()) return Result.Err("该标的不是港股/美股（SinaUsHkBatch 只处理 116.*/105-107.*）")

        val chunk = when {
            wanted.keys.any { it.startsWith("rt_hk") } -> SourceRegistry.SINA_HK.itemsPerRequest
            else -> SourceRegistry.SINA_US.itemsPerRequest
        }.coerceIn(1, 200)

        val out = ArrayList<Quote>(wanted.size)
        val failures = ArrayList<String>()
        for (symbols in wanted.keys.chunked(chunk)) {
            val spec = if (symbols.first().startsWith("rt_hk")) SourceRegistry.SINA_HK else SourceRegistry.SINA_US
            // **令牌只在这里领一次**（2026-12-09 修，T-041 的一部分）。
            // 以前这里先 `SourceScheduler.acquire(spec, QUOTE, symbols.size)` 领一份，
            // 紧接着 `Em.httpGet` 内部又按 `forHost` 领一份（cost 默认 1）——
            // 同一次网络请求扣两次令牌、上报两次（`report` 也在两处各调一次），
            // 于是港美批量的实际吞吐被砍成配额的一半，腿表上的请求数还翻倍。
            // 现在统一由 `httpGet` 那唯一一处出口领令牌并按 `cost = 符号数` 记账；
            // `forHost` 也已按 query 前缀把 `gb_`/`rt_hk` 分进 `sina-us`/`sina-hk` 两个桶，
            // 所以 `httpGet` 自己就能查到正确的 spec，不需要这里替它挑。
            val url = HOST + symbols.joinToString(",")
            // 按符号数记账：这一条 URL 里塞了 symbols.size 个代码（服务端就是按符号数限流的）
            val body = Em.httpGet(url, REFERER, java.nio.charset.Charset.forName("GBK"), cost = symbols.size)
            if (body == null) {
                // 被自家闸门拒发 vs 真的不可达：这两件事在旧日志里长得一模一样，
                // 而 `httpGet` 已经会 `report` 失败并留下 `blockedReason()`，所以这里只把原因带出来。
                val why = com.ceres.data.eastmoney.Em.blockedReason()
                failures.add(if (why != null) "quota(${spec.id}:$why)" else "net(${symbols.size})")
                continue
            }
            val parsed = parseUsHk(body, wanted)
            out.addAll(parsed)
            if (parsed.size < symbols.size) {
                failures.add("partial(${parsed.size}/${symbols.size})")
            }
        }
        if (out.isEmpty()) {
            return Result.Err("sina 港美批量失败: " + failures.joinToString("; "))
        }
        if (failures.isNotEmpty() && RuntimeLog.enabled) {
            RuntimeLog.warn("sina-us-hk", "部分分片不完整: " + failures.joinToString("; ") + "（已回 ${out.size} 条）")
        }
        return Result.Ok(out)
    }

    /** 解析 `hq.sinajs.cn` 的港美响应（GBK 已在 HTTP 层解好）。 */
    fun parseUsHk(body: String, secidsBySymbol: Map<String, List<String>>): List<Quote> {
        val out = ArrayList<Quote>()
        for (line in body.split(';')) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val varName = line.substring(0, eq).trim().removePrefix("var hq_str_")
            val inner = line.substring(eq + 1).trim().trim('"')
            if (inner.isEmpty()) continue
            val f = inner.split(',')
            if (f.size < 10) continue
            // 身份只认变量名（var hq_str_gb_ixic 就是我们请求时用的符号），认不出就丢。
            val ids = secidsBySymbol[varName] ?: continue
            val first = ids.first()
            val q = when {
                // 港股指数：19 列，无买卖盘/无 52 周
                varName.startsWith("hk") && f.size < 25 -> parseHkIndex(first, f)
                varName.startsWith("rt_hk") -> parseHkStock(first, f)
                varName.startsWith("gb_") -> parseUsStock(first, f)
                else -> null
            }
            if (q == null || q.price <= 0.0) continue
            // 同一符号对应多个 secid 时，把这一行摊给每一个（价格同源，不是编的）。
            for (id in ids) {
                out.add(if (id == first) q else q.copy(secid = id, code = id.substringAfter('.')))
            }
        }
        return out
    }

    /**
     * 港股 25 列。**不给 PE**：实测 `f[13]` 对腾讯是 `12.500`，而东财/腾讯口径的 PE(TTM) 是 21.6，
     * 说明这一列不是 PE（语义未确认，宁可不填）。`f[15]/f[16]` 才是 52 周高/低。
     */
    private fun parseHkStock(secid: String, f: List<String>): Quote {
        val price = FastDouble.parse(f[6]) ?: 0.0
        val prev = FastDouble.parse(f[3]) ?: 0.0
        return Quote(
            secid = secid,
            code = secid.substringAfter('.'),
            name = f[1].ifBlank { f[0] },
            price = price,
            prevClose = prev,
            open = FastDouble.parse(f[2]) ?: price,
            high = FastDouble.parse(f[4]) ?: price,
            low = FastDouble.parse(f[5]) ?: price,
            volume = FastDouble.parse(f[12]) ?: 0.0,

            volumeUnit = com.ceres.data.VolumeUnit.SHARES,      // 股（港美不做 ÷100）
            amount = FastDouble.parse(f[11]) ?: 0.0,      // 元
            // 52 周高/低：`rt_hk` 第 15/16 段（实测 00700 = 631.641 / 333.000）。

            weekHigh52 = (FastDouble.parse(f.getOrNull(15)) ?: 0.0).coerceAtLeast(0.0),
            weekLow52 = (FastDouble.parse(f.getOrNull(16)) ?: 0.0).coerceAtLeast(0.0),
            // 港美这条腿的量额单位是"股/原币"，但停牌判定只关心"是否为 0"，所以同一套口径可用
            suspended = com.ceres.data.Tradeless.of(
                price, FastDouble.parse(f[12]) ?: 0.0, FastDouble.parse(f[11]) ?: 0.0,
            ),
        )
    }

    private fun parseHkIndex(secid: String, f: List<String>): Quote {
        val price = FastDouble.parse(f[6]) ?: 0.0
        return Quote(
            secid = secid,
            code = f[0],
            name = f[1].ifBlank { f[0] },
            price = price,
            prevClose = FastDouble.parse(f[3]) ?: 0.0,
            open = FastDouble.parse(f[2]) ?: price,
            high = FastDouble.parse(f[4]) ?: price,
            low = FastDouble.parse(f[5]) ?: price,
            volume = FastDouble.parse(f[11]) ?: 0.0,

            volumeUnit = com.ceres.data.VolumeUnit.SHARES,
            amount = FastDouble.parse(f[12]) ?: 0.0,
            // 52 周高/低：**港股指数行**是第 15/16 段，不是 8/9（R4 D-11）。
            // 2026-12-20 实测 `rt_hkHSI`（22 段）：

            //   f[15]=28056.100、f[16]=21714.370 —— 后两个才是区间。
            // 美股 `gb_` 行才是 8/9（见 parseUsStock 的注释，实测 AAPL 360.83/242.35），两套不能混用。
            weekHigh52 = (FastDouble.parse(f.getOrNull(15)) ?: 0.0).coerceAtLeast(0.0),
            weekLow52 = (FastDouble.parse(f.getOrNull(16)) ?: 0.0).coerceAtLeast(0.0),
            suspended = price <= 0.0,
        )
    }

    /**
     * 美股 38 列。**没有昨收列**：`prevClose = price - change`（342.56 − (−6.65) = 349.21）。
     * 用 `price / (1 + pct/100)` 也能算，但 pct 只有 2 位小数，误差更大。
     */
    private fun parseUsStock(secid: String, f: List<String>): Quote {
        val price = FastDouble.parse(f[1]) ?: 0.0
        val change = FastDouble.parse(f[4]) ?: 0.0
        val prev = if (price - change > 0.0) price - change else 0.0
        return Quote(
            secid = secid,
            code = secid.substringAfter('.'),
            name = f[0],
            price = price,
            prevClose = prev,
            open = FastDouble.parse(f[5]) ?: price,
            high = FastDouble.parse(f[6]) ?: price,
            low = FastDouble.parse(f[7]) ?: price,
            volume = FastDouble.parse(f[10]) ?: 0.0,

            volumeUnit = com.ceres.data.VolumeUnit.SHARES,      // 股
            amount = 0.0,                                 // 美股不给成交额（只有量×均价可估，不伪造）
            pe = FastDouble.parse(f[14]) ?: 0.0,
            marketCap = FastDouble.parse(f[12]) ?: 0.0,   // 美元
            suspended = price <= 0.0,
        )
    }
}
