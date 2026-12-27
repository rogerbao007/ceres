package com.ceres.data.jisilu

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 集思录可转债（`www.jisilu.cn/data/cbnew/cb_list_new/`）—— **半可用**源，专补 `BondRules` 缺的三格：
 * 双低（`dblow`）、转股溢价率（`premium_rt`）、评级/剩余年限（`rating_cd`/`year_left`）。
 *
 * ## 为什么叫"半可用"（2026-11-24 实测，20 次里只有 8 次 200）
 *
 * - 12 次是 `http=000` —— **连接被直接重置**，不是 DNS 不通也不是超时。这跟"网站挂了"是两件事：
 *   风控/限流会把 TCP 直接掐掉，看日志的人必须能一眼分清（见 [noteOf] 里的 `风控断开` 文案）。
 * - 用 `webapi/cb/list/`（新路径）只回 30 条**精简字段**（无 `bond_nm`/`rating_cd`/`year_left`）；
 *   用 `data/cbnew/cb_list_new/`（老路径）回 **63 个字段**但游客只给**前 30 条**，
 *   并且响应里自带 `"warn":"共有 316 条转债记录，游客仅显示前 30 条，请登录查看完整列表数据"`。
 *   → 结论：**免费能给的是"前 30 条的全字段"**，不是全市场。所以它只能做"转债页首屏那几只"的补完，
 *   不能当转债池的主源（主源仍是东财 datacenter / 新浪 / 腾讯）。
 *
 * ## 使用纪律（都是硬编码，不暴露开关）
 *
 * - `MIN_INTERVAL_MS = 5_000`：QPS ≤ 0.2。实测 300ms 间隔连打会被掐，5 秒是能稳定命中的节奏。
 * - `FAIL_BACKOFF_MS = 60_000`：一次 `000` 之后 60 秒内不再试（风控窗口，打了也没用还加重）。
 * - **绝不进预取**：[isPrefetch] 为真时直接拒绝，避免后台把唯一的转债补充源打死。
 * - 必须带 `Referer`：不带会被掐（实测 200 但正文是空/风控页）。
 */
object JisiluBond {

    const val ID = "jisilu"

    private const val URL_LIST =
        "https://www.jisilu.cn/data/cbnew/cb_list_new/?___jsl=LST___t="

    private const val REFERER = "https://www.jisilu.cn/data/cbnew/"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** 两次请求之间至少隔 5 秒（QPS 0.2）。 */
    const val MIN_INTERVAL_MS = 5_000L

    /** 一次失败后静默 60 秒。 */
    const val FAIL_BACKOFF_MS = 60_000L

    @Volatile
    private var lastCallAt = 0L

    @Volatile
    private var backoffUntil = 0L

    /** 最近一次失败原因（人读；`风控断开` 与 `网络不通` 必须能分辨）。 */
    @Volatile
    var lastNote: String = "-"
        private set

    /** 最近一次成功的时间戳（毫秒），0 = 从未成功。 */
    @Volatile
    var lastOkAt: Long = 0L
        private set

    /**
     * 一条转债的"免费字段"。
     *
     * 字段来源全部实测（600519 附近的 113062 常银转债）：
     * `price=121.999`、`premium_rt=-0.22`、`dblow=121.78`、`rating_cd=AAA`、`year_left=1.814`、
     * `convert_price=5.12`、`convert_value=122.27`、`curr_iss_amt=58.38`（剩余规模，亿元）、
     * `force_redeem_price=6.656`（强赎触发价，**按正股价算**）、`ytm_rt=-6.41`、`turnover_rt=3.76`。
     *
     * **拿不到的**：`redeem_count`（已满足强赎条件的天数）在免费可见的 30 条里是 null ——
     * 强赎"天数进度"必须登录才有。所以 UI 侧只能显示"触发价 X 元"，不能显示"已满足 N/15 天"。
     */
    data class BondRow(
        val bondId: String,
        val name: String,
        val price: Double,
        val premiumPct: Double,
        val dblow: Double,
        val rating: String?,
        val yearsLeft: Double,
        val convPrice: Double,
        val convValue: Double,
        val remainYi: Double,
        val forceRedeemPrice: Double,
        val ytmPct: Double,
        val turnoverPct: Double,
        /** 已满足强赎条件天数；免费接口为 null（见类注释）。 */
        val redeemDays: Int?,
    )

    /** 结果附带"这回是不是游客视图"的说明，让上层知道只有 30 条。 */
    data class Snapshot(val rows: List<BondRow>, val guestHint: String?)

    /**
     * 拉一次列表。
     *
     * [isPrefetch] 为真时**直接拒绝**（返回 Err）—— 这是纪律不是优化：预取可能一次排 20 个任务，
     * 而这个源 5 秒才放行一次，排进来只会把后面所有真实请求堵住。
     */
    fun list(isPrefetch: Boolean = false): Result<Snapshot> {
        if (isPrefetch) return Result.Err("集思录是半可用源（20 次里 8 次成功），不允许进预取")

        val now = System.currentTimeMillis()
        if (now < backoffUntil) {
            val left = (backoffUntil - now) / 1000
            lastNote = "风控退避中（还有 ${left}s）"
            return Result.Err("集思录冷却中（${left}s 后再试）：$lastNote")
        }
        val since = now - lastCallAt
        if (since in 0 until MIN_INTERVAL_MS) {
            val wait = MIN_INTERVAL_MS - since
            lastNote = "节流（还需 ${wait}ms）"
            return Result.Err("集思录节流中（还需 ${wait}ms，最小间隔 5s）")
        }
        lastCallAt = now

        val url = URL_LIST + now
        val t0 = System.nanoTime()
        var conn: HttpURLConnection? = null
        // 2026-11-25：抓取改走统一闸门（`GatedHttp`）。原来这里自己维护 MIN_INTERVAL/backoff，
        // 但 `[GATE]` 台账里看不到它 —— "集思录没数据"到底是撞墙还是被我们限速，日志里查不出来。

        val fetched = com.ceres.data.gate.GatedHttp.gatedBlocking(
            com.ceres.data.gate.SourceRegistry.JISILU,
            com.ceres.data.gate.SourceScheduler.EndpointClass.LIST,
            interactive = !isPrefetch,
        ) { fetchBody(url) }
        if (fetched is Result.Err) return fail(fetched.message)
        val body = (fetched as Result.Ok).value

        val json = Json.tryParse(body)
        if (json == null) {
            val empty = body.isBlank()
            return fail(if (empty) "风控断开（200 但正文为空）" else "正文不是 JSON（前 80 字：${body.take(80)}）")
        }
        val rows = (json["rows"] as? JsonValue.Arr)?.items ?: emptyList()
        val parsed = rows.mapNotNull { rowOf((it["cell"] as? JsonValue.Obj) ?: it) }
        if (parsed.isEmpty()) return fail("解析为空（rows=${rows.size}）")

        lastOkAt = System.currentTimeMillis()
        lastNote = "ok ${parsed.size} 条（${(System.nanoTime() - t0) / 1_000_000}ms）"
        val hint = json.str("warn", "").takeIf { it.isNotBlank() }
        return Result.Ok(Snapshot(parsed, hint))
    }

    /** 按转债代码取一条（命中免费 30 条内才有）。 */
    fun one(bondCode: String): Result<BondRow> {
        val snap = list().let { if (it is Result.Ok) it.value else return it as Result.Err }
        val hit = snap.rows.firstOrNull { it.bondId == bondCode }
            ?: return Result.Err("集思录免费视图只给前 30 条，没有 $bondCode")
        return Result.Ok(hit)
    }

    private fun fail(note: String): Result.Err {
        backoffUntil = System.currentTimeMillis() + FAIL_BACKOFF_MS
        lastNote = note
        RuntimeLog.event(RuntimeLog.Kind.FALLBACK, "jisilu:list", note, 0L, 0, false)
        return Result.Err("集思录不可用：$note（已退避 60s）")
    }

    private fun rowOf(cell: JsonValue): BondRow? {
        val id = cell.str("bond_id", "").ifBlank { cell.str("id", "") }
        if (id.isBlank()) return null
        val price = cell.num("price", 0.0)
        if (price <= 0) return null
        return BondRow(
            bondId = id,
            name = cell.str("bond_nm", ""),
            price = price,
            premiumPct = cell.num("premium_rt", Double.NaN).let { if (it.isNaN()) 0.0 else it },
            dblow = cell.num("dblow", Double.NaN).let { if (it.isNaN()) 0.0 else it },
            rating = cell.str("rating_cd", "").takeIf { it.isNotBlank() },
            yearsLeft = cell.num("year_left", 0.0),
            convPrice = cell.num("convert_price", 0.0),
            convValue = cell.num("convert_value", 0.0),
            remainYi = cell.num("curr_iss_amt", 0.0),
            forceRedeemPrice = cell.num("force_redeem_price", 0.0),
            ytmPct = cell.num("ytm_rt", 0.0),
            turnoverPct = cell.num("turnover_rt", 0.0),
            redeemDays = cell.num("redeem_count", Double.NaN).let { if (it.isNaN()) null else it.toInt() },
        )
    }

    /** 诊断行：给 `RuntimeLog.attach` 与探针用。 */
    fun state(): String = "集思录 上次成功=${if (lastOkAt == 0L) "从未" else "${(System.currentTimeMillis() - lastOkAt) / 1000}s 前"} · $lastNote"

    /**
     * 真正发一次 GET，返回正文。**只负责 IO**：限速/冷却/记账全在 [GatedHttp.gatedBlocking]。
     *
     * 返回值刻意用 `Result` 而不是 `String?`：这段代码以前把"http=000 被 RST" "403" "200 但空体"
     * 全折成 null，结果 `lastNote` 永远只有一句"风控断开"，分不出是哪种，复盘时只能靠猜。
     */
    private fun fetchBody(url: String): Result<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 10_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", REFERER)
                setRequestProperty("Accept", "application/json,text/plain,*/*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            if (code != 200) {
                val note = when (code) {
                    0 -> "风控断开（http=000：TCP 被重置，不是域名不通）"
                    403 -> "风控拒绝（http=403）"
                    else -> "HTTP $code"
                }
                return Result.Err(note)
            }
            val stream = conn.inputStream
            val text = (if (conn.contentEncoding?.contains("gzip") == true) GZIPInputStream(stream) else stream)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (text.isBlank()) Result.Err("风控断开（200 但正文为空）") else Result.Ok(text)
        } catch (t: Throwable) {
            val msg = t.message ?: t.toString()
            val note = if (msg.contains("reset", true) || msg.contains("Closed", true) || msg.contains("Connection")) {
                "风控断开（TCP 被重置）"
            } else {
                "网络异常：$msg"
            }
            Result.Err(note)
        } finally {
            conn?.disconnect()
        }
    }

}
