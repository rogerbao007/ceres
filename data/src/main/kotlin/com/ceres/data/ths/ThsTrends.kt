package com.ceres.data.ths
import com.ceres.data.units.FastDouble

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import com.ceres.data.TrendPoint
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.gate.SourceScheduler
import com.ceres.data.gate.LegTier
import com.ceres.data.gate.SourceSpec
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream


object ThsTrends {

    const val ID = "ths-trends"

    private const val HOST = "https://d.10jqka.com.cn"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val REFERER = "https://stockpage.10jqka.com.cn/"

    /**
     * 一天的分钟槽上限。
     *
     * 241 是「09:30–11:30 + 13:00–15:00」的连续竞价时段；但同花顺这条接口**还带盘后固定价格交易**
     * （响应里的 `rt` 字段写着 `0930-1130,1300-1500,1505-1530`），实测 600519 在 11-23 给了 **268 点**
     * （09:30 → 15:30）。所以上限取 270，判"是不是完整一天"用 [SLOTS_DAY]。
     */
    const val SLOTS_DAY = 241
    const val SLOTS = 270

    /**
     * 硬约束：`maxQps = 2.0`（2026-11-24 由 1.0 提到 2.0）。
     *
     * 依据：20 连打 20/20 都是 200（perf 实测），1 QPS 时交互等待 1007ms×3 已接近 1s 红线；
     * 提到 2 QPS 后仍远低于"同花顺对同一 IP 连续突发给 502/401"的量级（`THS` 主 spec 的 note 里记过）。
     * 分时本身是"每分钟才需要新一次"的数据，2 QPS 只是给"进个股页那一拍"留的余量，不是轮询速率。
     *
     * 注意：本 spec 还没进 `SourceRegistry.ALL`（那张表归 datascout），接入前要他加一行。
     */
    val SPEC = SourceSpec(
        id = ID,
        // 策略 v3：T2 备用（能力专属/单请求很贵，只在本数据集 KEY+T1 全失败后顶一次，永不进预取）
        tier = LegTier.BACKUP,
        label = "同花顺分时（d.10jqka.com.cn）",
        markets = setOf("CN"),
        maxQps = 2.0,
        burst = 2,
        maxBatch = 1,
        timeoutMs = 6_000,
        retries = 1,
        retryBackoffMs = 400,
        cooldownMs = 60_000,
        note = "2026-11-24 实测：20/20 200、223ms、约 240 点/10KB、免 key 免 cookie；量与额是每分钟值（avg 才是累计均价）",
    )

    /** 上一次解析用的是哪种口径（诊断与探针断言用）。 */
    @Volatile
    var lastMode: String = "-"
        private set

    /**
     * 「源给的日期是不是今天」的判据（纯函数，探针直接测）。
     *
     * 只在**今天是交易日**且**源给了非今天的日期**时返回错误；源没给日期（旧响应/其他站点）不判，
     * 非交易日不判（那时"最近一个交易日"就是正确答案）。
     */
    internal fun dateProblem(srcDate: String, today: String, tradeDay: Boolean): String? {
        val d = srcDate.trim()
        if (d.isEmpty() || d == today || !tradeDay) return null
        return "同花顺分时的日期是 $d（不是今天 $today）"
    }

    /** 上一次取到的数据日期（`yyyyMMdd`，源自响应里的 `date` 字段；探针断言用）。 */
    @Volatile
    var lastDate: String = "-"
        private set

    /** 分时。[Result.Ok] 的点按时间升序，`volume` 单位是**手**（原始是股，÷100）。 */
    fun trends(secid: String): Result<List<TrendPoint>> {
        val sym = symbolOf(secid) ?: return Result.Err("同花顺分时只覆盖 A 股（$secid）")
        val body = get("$HOST/v6/time/$sym/last.js") ?: return Result.Err("同花顺分时请求失败（$sym）")
        val json = Json.tryParse(body.substringAfter('(').substringBeforeLast(')'))
            ?: return Result.Err("同花顺分时不是合法 JS（$sym）")
        val node = (json[sym] as? JsonValue.Obj) ?: (json["data"] as? JsonValue.Obj)
        val raw = node?.str("data", "") ?: ""
        if (raw.isEmpty()) return Result.Err("同花顺分时没有数据（$sym）")
        val prev = FastDouble.parse(node?.str("pre", "")) ?: 0.0

        // 这条接口叫 `last.js` —— 它给的是"最近一个有数据的交易日"，**盘前（09:15 之前）就是昨天**，


        // 判据：只在「今天本身是交易日」且「源给的 date 不是今天」时判这条腿失败，让上层换腿；
        // 非交易日（周末/节假日）不判——那时"最后一次交易日"就是正确答案。
        val srcDate = node?.str("date", "")?.trim().orEmpty()
        val today = com.ceres.data.clock.MarketClock.todayYmd8()
        val tradeDay = com.ceres.data.clock.MarketClock.now().isTradeDay
        dateProblem(srcDate, today, tradeDay)?.let { msg ->
            RuntimeLog.event(
                RuntimeLog.Kind.PARSE, ID,
                "分时日期不是今天（源 $srcDate / 今天 $today），判这条腿没数据",
                0L, 0, false,
            )
            return Result.Err(msg)
        }
        lastDate = srcDate
        return when (val r = parse(raw, prevClose = prev)) {
            is Result.Ok -> {
                // 串号自检：上证 `1.000001` 曾因代码映射漏了指数分支被拼成 `hs_000001`（平安银行），
                // 拿回 12.28 元的曲线贴到 3538.95 的基准上，整条线落到可见区间之外 —— 页面看起来就是
                // 「这个指数没有分时」。判据：>20% 的点与昨收偏离超过 50%，就一定不是这只标的。
                val bad = if (prev > 0.0) r.value.count { kotlin.math.abs(it.price / prev - 1.0) > 0.5 } else 0
                if (bad > r.value.size / 5) {
                    RuntimeLog.event(
                        RuntimeLog.Kind.PARSE, "ths-trends",
                        "价格与昨收相差过大（$bad/${r.value.size} 点偏离>50%，昨收 $prev），疑似串号", 0L, 0, false,
                    )
                    return Result.Err("同花顺分时与昨收差太远（$bad/${r.value.size} 点），疑似拿错标的")
                }
                trimOutsideSession(r.value)
            }
            is Result.Err -> r
        }
    }


    internal fun trimOutsideSession(points: List<com.ceres.data.TrendPoint>): Result<List<com.ceres.data.TrendPoint>> {
        if (points.isEmpty()) return Result.Ok(points)
        fun inWindow(t: String): Boolean {
            val hhmm = t.replace(":", "")
            val n = hhmm.toIntOrNull() ?: return false
            return n >= SESSION_FROM && n <= SESSION_TO
        }
        val lastBad = points.indexOfLast { !inWindow(it.time) }
        if (lastBad < 0) return Result.Ok(points)
        // 第一个越界点之后必须全是越界点，才算"尾部连续"
        val firstBad = points.indexOfFirst { !inWindow(it.time) }
        val tailBad = points.drop(firstBad).all { !inWindow(it.time) }
        if (!tailBad) {
            RuntimeLog.event(
                RuntimeLog.Kind.PARSE, "ths-trends",
                "非尾部出现越界时间点（${points[firstBad].time}），疑似时间轴错乱", 0L, 0, false,
            )
            return Result.Err("同花顺分时时间轴异常（${points[firstBad].time} 不在交易时段内）")
        }
        val kept = points.take(firstBad)
        if (kept.size < MIN_POINTS) return Result.Err("同花顺分时裁掉越界点后只剩 ${kept.size} 点")
        if (kept.isNotEmpty()) {
            RuntimeLog.event(
                RuntimeLog.Kind.PARSE, "ths-trends",
                "裁掉尾部 ${points.size - kept.size} 个越界点（最后一个 ${points[lastBad].time}）", 0L, 0, true,
            )
        }
        return Result.Ok(kept)
    }

    /** 交易时段窗（HHmm 整数）：09:15 起（含集合竞价），15:00 止。 */
    private const val SESSION_FROM = 915
    private const val SESSION_TO = 1500

    /** 裁完至少要有这么多点，否则当作"这一腿没成"（30 点 ≈ 半小时，再少画不出形状）。 */
    private const val MIN_POINTS = 30

    /**
     * 解析 `data` 串。抽成纯函数是为了让探针能喂人造数据验三种情况：
     * 每分钟值（正常）、累计值（退化）、以及"出现负增量"的脏数据（必须整条丢弃）。
     */
    internal fun parse(raw: String, prevClose: Double = 0.0): Result<List<TrendPoint>> {
        data class Row(val hm: String, val price: Double, val amount: Double, val avg: Double, val vol: Double)

        val rows = ArrayList<Row>(280)
        for (row in raw.split(';')) {
            val c = row.split(',')
            if (c.size < 5) continue
            val hm = c[0].trim()
            if (hm.length != 4) continue
            val price = FastDouble.parse(c[1]) ?: continue
            val amount = FastDouble.parse(c[2]) ?: 0.0
            val avg = FastDouble.parse(c[3]) ?: price
            val vol = FastDouble.parse(c[4]) ?: 0.0
            rows.add(Row(hm, price, amount, avg, vol))
        }
        if (rows.isEmpty()) return Result.Err("同花顺分时解析为空")

        // 判定口径：真正"每分钟值"的数据里成交量会随开盘/尾盘起伏，单调不减的比例远低于 95%
        val inc = rows.zipWithNext().count { (a, b) -> b.vol >= a.vol }
        val monotonic = rows.size > 2 && inc >= (rows.size - 1) * 0.95
        val cumulative = monotonic
        lastMode = if (cumulative) "累计→差分" else "每分钟值（原样）"

        val out = ArrayList<TrendPoint>(rows.size)
        var prevVol = 0.0
        for (r in rows) {
            val vol = if (cumulative) r.vol - prevVol else r.vol
            if (vol < 0) {
                // 差分出负数 = 数据不是我们以为的形状 → 整条丢掉，宁缺勿错
                RuntimeLog.event(
                    RuntimeLog.Kind.PARSE, "ths-trends", "差分出现负量（${r.hm}），整条丢弃", 0L, 0, false
                )
                return Result.Err("同花顺分时数据异常（${r.hm} 增量为负），已丢弃")
            }
            prevVol = if (cumulative) r.vol else prevVol
            out.add(
                TrendPoint(
                    time = r.hm.substring(0, 2) + ":" + r.hm.substring(2),
                    price = r.price,
                    avg = r.avg,
                    volume = vol / 100.0, // 股 → 手
                )
            )
        }
        // 均价自检：累计均价必须在当日高低之间；跑到区间外的点说明列序读错了（例如把额当均价）
        if (prevClose > 0) {
            val bad = out.count { it.avg > 0 && (it.avg > prevClose * 1.3 || it.avg < prevClose * 0.7) }
            if (bad > out.size / 4) {
                return Result.Err("同花顺分时均价自检失败（$bad/${out.size} 点离昨收 $prevClose 超 30%），疑似列序错位")
            }
        }
        return Result.Ok(out)
    }


    internal fun symbolOf(secid: String): String? {
        com.ceres.data.ths.ThsSource.INDEX_SYMBOLS[secid]?.let { return it }
        val market = secid.substringBefore('.', "")
        val code = secid.substringAfter('.', "")
        if (code.length != 6 || !code.all { it.isDigit() }) return null
        val prefix = when (market) {
            "1" -> "hs_" // 沪市
            "0" -> "hs_" // 深市：同花顺沪深的 url 前缀都是 hs_
            else -> return null
        }
        return prefix + code
    }

    private fun get(url: String): String? {
        val spec = SPEC
        val need = SourceScheduler.acquire(spec)
        if (need > 0L) {
            RuntimeLog.event(RuntimeLog.Kind.FALLBACK, "ths-trends:rate", "跳过（限速 ${need}ms）", 0L, 0, false)
            return null
        }
        val t0 = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", REFERER)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (code != 200) {
                SourceScheduler.report(spec, false, ms, "HTTP $code")
                return null
            }
            val stream = conn.inputStream
            val text = (if (conn.contentEncoding?.contains("gzip") == true) GZIPInputStream(stream) else stream)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            SourceScheduler.report(spec, true, ms, "")
            text
        } catch (t: Throwable) {
            SourceScheduler.report(spec, false, (System.nanoTime() - t0) / 1_000_000, t.message ?: t.toString())
            null
        } finally {
            conn?.disconnect()
        }
    }
}
