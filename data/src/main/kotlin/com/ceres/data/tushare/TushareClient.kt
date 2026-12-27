package com.ceres.data.tushare

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import com.ceres.data.axdata.AxHttp
import com.ceres.data.gate.SourceRegistry
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.gate.SourceScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext


object TushareClient {

    const val HOST = "https://api.tushare.pro"

    /** 单次返回的行数上限由服务端决定；我们只在本地截断，避免一次解析几十万行。 */
    private const val MAX_ROWS = 5_000

    /**
     * 每个接口的**落盘 TTL**。数值不是拍脑袋，是按"这列数据多久才可能变"定的：
     *
     * | 接口 | TTL | 理由 |
     * |---|---|---|
     * | `daily` / `daily_basic` / `hk_daily` / `us_daily` | 1h | 日线一天只多一根，盘中不变；1h 足够覆盖一次盘中校核 |
     * | `adj_factor` | 12h | 除权才变（实测 600519 近两周恒 8.6463），半天一次足够 |
     * | `stock_basic` | 24h | 基础信息（含校验 token 用）一天一次 |
     * | `trade_cal` | 1h | **接口本身 1 次/小时**，TTL 必须 ≥ 这个硬限，否则缓存等于没有 |
     */
    fun ttlMs(api: String): Long = when (api) {
        "daily", "daily_basic", "hk_daily", "us_daily" -> 60L * 60_000L
        "adj_factor" -> 12L * 60L * 60_000L
        "stock_basic" -> 24L * 60L * 60_000L
        "trade_cal" -> 60L * 60_000L
        else -> 0L
    }

    /** 缓存目录：Android 是应用 cacheDir，桌面是 java.io.tmpdir，与其它数据层组件同源。 */
    private val cacheDir: java.io.File? by lazy {
        runCatching {
            com.ceres.data.eastmoney.EastmoneyRepository.defaultCacheDir()
                ?.let { java.io.File(it, "tushare").also { d -> d.mkdirs() } }
        }.getOrNull()
    }

    /** 一次调用拿到的表：列名 + 行（每行是 JsonValue，索引与 [fields] 对齐）。 */
    data class Table(
        val fields: List<String>,
        val rows: List<List<JsonValue>>,
    ) {
        val size: Int get() = rows.size

        /** 按列名取值；列不存在时给 [default]。 */
        fun num(row: Int, field: String, default: Double = 0.0): Double {
            val i = fields.indexOf(field)
            if (i < 0 || row >= rows.size) return default
            return rows[row].getOrNull(i)?.asDoubleOr(default) ?: default
        }

        fun str(row: Int, field: String, default: String = ""): String {
            val i = fields.indexOf(field)
            if (i < 0 || row >= rows.size) return default
            return rows[row].getOrNull(i)?.asStringOrNull() ?: default
        }
    }

    /** [checkToken] 的结果。带 [kind] 是为了让 UI 文案能区分三种失败，而不是一句"校验失败"。 */
    sealed class TokenCheck(val ok: Boolean, val message: String) {
        /** 空串：未配置（不是错误，UI 不该飘红）。 */
        object Empty : TokenCheck(false, "未配置 token")

        /** 校验通过。[rows] 是 `trade_cal` 返回的行数，用来证明"是真调通了"，不是只看 code==0。 */
        data class Valid(val rows: Int) :
            TokenCheck(true, "token 有效（trade_cal 返回 $rows 行）")

        /** 40101：token 错 **或** 该接口无权限（服务端先验 token 后验 api）。 */
        data class Invalid(val detail: String) :
            TokenCheck(false, "token 无效，或该接口无此权限")


        data class RateLimited(val detail: String) :
            TokenCheck(false, "该接口限流（1 次/小时），稍后再试：" + detail)

        /** 40203 且 msg 是"没有权限"：换接口，不是等时间。 */
        data class NoPermission(val detail: String) :
            TokenCheck(false, "该账号无此接口权限：" + detail)

        /** code<0：配额不足（如"每分钟最多访问 N 次"），按服务端 msg 透传。 */
        data class Quota(val detail: String) : TokenCheck(false, "配额不足：" + detail)

        /** 网络不可达/解析失败。 */
        data class Unreachable(val detail: String) : TokenCheck(false, "无法连接 tushare：" + detail)
    }


    suspend fun checkToken(token: String): TokenCheck = withContext(Dispatchers.IO) {
        val t = token.trim()
        if (t.isEmpty()) return@withContext TokenCheck.Empty
        // 探针接口选 `daily`（单票单日，1 行）：2026-11-23 实测**只有它宽松**（3 连打全过）。

        val call = call(
            token = t,
            api = "daily",
            params = mapOf("ts_code" to "600519.SH", "start_date" to "20260101", "end_date" to "20260110"),
            fields = "ts_code,trade_date,close",
            bypassGate = true,
        )
        when (call) {
            is Result.Ok -> {
                val rows = call.value.size
                // code==0 但一行都不给也说明通了（有些账号对日历无权限时会返回空表）
                TokenCheck.Valid(rows)
            }
            is Result.Err -> classify(call.message)
        }
    }

    /** 把 [call] 的错误信息翻译成可操作的 [TokenCheck]（文案集中在这里，UI 不自己拼）。 */
    fun classify(message: String): TokenCheck {
        // 传上来的 message 形如 "tushare 40101: 您的token不对，请确认。"
        return when {
            message.contains("您上传Token") || message.contains("未配置") -> TokenCheck.Empty
            // 40101 是"token 不对"，但真实响应体里 code 与文案可能只保留其一：

            message.contains("40101") || message.contains("token不对") || message.contains("Token不对") ||
                message.contains("token 不对") -> TokenCheck.Invalid(message)
            // 40203 两种毛病共用一个码，必须看文案：先判限流，再判无权限
            message.contains("频率超限") || message.contains("频率") && message.contains("超限") ->
                TokenCheck.RateLimited(message)
            message.contains("没有访问该接口的权限") || message.contains("无权限") ||
                message.contains("权限不足") ||
                // 真实 40203 文案：「抱歉，您没有接口(stk_limit)访问权限」（2026-11-23 实测）
                (message.contains("没有接口") && message.contains("权限")) -> TokenCheck.NoPermission(message)
            message.contains("40203") -> TokenCheck.RateLimited(message)
            message.contains("code=-") || message.contains("配额") -> TokenCheck.Quota(message)
            else -> TokenCheck.Unreachable(message)
        }
    }

    /**
     * 底层调用。[api] 见 tushare 文档（`daily` / `daily_basic` / `hk_daily` / `us_daily` / `trade_cal`）。
     * 失败一律 [Result.Err]（带 code 与原始 msg），不返回空表——空表和"没权限"必须能分开。
     */
    suspend fun call(
        token: String,
        api: String,
        params: Map<String, String>,
        fields: String,

        bypassGate: Boolean = false,
        /**
         * 最多允许等多久（毫秒）拿令牌。默认 0 = 不等（取数路径上宁可换源）。
         * 能力体检会给 1200ms：那里"等 1 秒"是正常代价，直接判 Err 会把 8 个接口误报成不可用。
         */
        maxWaitMs: Long = 0L,
    ): Result<Table> = callCached(token, api, params, fields, bypassGate, maxWaitMs)


    suspend fun callCached(
        token: String,
        api: String,
        params: Map<String, String>,
        fields: String,
        bypassGate: Boolean = false,
        maxWaitMs: Long = 0L,
    ): Result<Table> = withContext(Dispatchers.IO) {
        val ttl = ttlMs(api)
        val key = listOf(api, fields, params.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" })
            .joinToString("|")
        if (ttl > 0L) {
            readCache(key, ttl)?.let { body -> parse(body)?.let { return@withContext it } }
        }
        val r = callLive(token, api, params, fields, bypassGate, maxWaitMs)
        if (ttl > 0L && r is Result.Ok) writeCache(key, lastBody ?: "")
        r
    }

    /** `trade_cal` 这类按接口限流的冷却（tushare 是**按接口**限，不是按账号）。 */
    private val apiBlockedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 凭证/权限失败后的短期静默（60s），避免每个页面各打一次网络。 */
    @Volatile
    private var authFailUntil: Long = 0L


    @Volatile
    private var authFailToken: String? = null

    /**
     * 外部（能力体检 / 日历同步）登记的接口级冷却。
     *
     * 为什么要有：`trade_cal` 1 次/小时的额度是**账号级、不可再生**的，谁先调用谁就把它用掉。
     * 能力体检探完立刻登记，后面的日历同步就不会在同一天里第二次撞墙。
     */
    fun blockApi(api: String, ms: Long) {
        apiBlockedUntil[api] = System.currentTimeMillis() + ms
    }

    /** 该接口是否还在冷却（调用方据此决定"跳过"而不是"打一次再看"）。 */
    fun apiBlocked(api: String): Boolean {
        val until = apiBlockedUntil[api] ?: return false
        return until > System.currentTimeMillis()
    }

    /** 剩余冷却毫秒（0 = 没在冷却）。 */
    fun apiCooldownLeftMs(api: String): Long {
        val until = apiBlockedUntil[api] ?: return 0L
        return (until - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    /** 40203 频率超限：trade_cal 明说 1 次/小时，按一小时封（object 里不能写 companion，常量就放这层）。 */
    private const val API_BLOCK_MS = 60L * 60L * 1000L


    private const val AUTH_FAIL_TTL_MS = 60L * 1000L

    /** 最近一次原始响应体（只给 [callCached] 落盘用，避免再解析一遍）。 */
    @Volatile
    private var lastBody: String? = null

    private fun cacheFile(key: String): java.io.File? {
        val dir = cacheDir ?: return null
        val sha = java.security.MessageDigest.getInstance("SHA-1")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> "%02x".format(b) }
        return java.io.File(dir, sha + ".txt")
    }

    private fun readCache(key: String, ttl: Long): String? {
        val f = cacheFile(key) ?: return null
        if (!f.isFile) return null
        if (System.currentTimeMillis() - f.lastModified() > ttl) return null
        return runCatching { f.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun writeCache(key: String, body: String) {
        if (body.isBlank()) return
        val f = cacheFile(key) ?: return
        runCatching {
            val tmp = java.io.File(f.parentFile, f.name + ".tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    /** 把响应体解析成 [Table]；`code!=0` 或结构不对时返回 null（缓存过期/损坏时静默重取）。 */
    private fun parse(body: String): Result<Table>? {
        val root = Json.tryParse(body) ?: return null
        val code = root.child("code")?.asIntOr(0) ?: 0
        if (code != 0) return null
        val data = root.child("data") ?: return null
        val fieldList = data.get("fields")?.asArray()?.map { it.asStringOrNull() ?: "" } ?: emptyList()
        val items = data.get("items")?.asArray() ?: emptyList()
        val rows = ArrayList<List<JsonValue>>(minOf(items.size, MAX_ROWS))
        for (i in 0 until minOf(items.size, MAX_ROWS)) rows.add(items[i].asArray())
        return Result.Ok(Table(fieldList, rows))
    }

    /** 真正发请求的那层（无缓存）。[call] 与 [callCached] 都走它。 */
    private suspend fun callLive(
        token: String,
        api: String,
        params: Map<String, String>,
        fields: String,
        bypassGate: Boolean,
        maxWaitMs: Long,
    ): Result<Table> = withContext(Dispatchers.IO) {
        val spec = SourceRegistry.TUSHARE
        val now = System.currentTimeMillis()
        // 每个接口单独记"冷却到什么时候"：40203 在 tushare 里是**按接口**限流
        // （trade_cal 1 次/小时），如果按整源冷却，一次日历请求会把日线全部拖死。
        // 额度是**按接口**的（见 TushareBudget 的实测表）。这里给出人话，而不是让调用方从
        // "40203 频率超限"里自己猜要等多久。
        val budgetWait = TushareBudget.waitMs(api)
        if (budgetWait == Long.MAX_VALUE) {
            return@withContext Result.Err("tushare $api 无接口权限（不是限流），不会重试")
        }
        if (budgetWait > 0L) {
            return@withContext Result.Err("tushare ${TushareBudget.describeWait(api, budgetWait)}")
        }

        if (authFailUntil > now && authFailToken == token) {
            return@withContext Result.Err("tushare token 无效（请先在设置 → 数据源里更新）")
        }
        // 令牌不够就放弃（让上层换源/稍后再试），别在这里阻塞 20 秒等配额。
        if (!bypassGate) {
            // 令牌不够时的两种处理，差别很大：
            //  - 取数路径（maxWaitMs=0）：立刻 Err，让上层换源（腾讯/东财更快，不该陪 tushare 等）；
            //  - 能力体检（maxWaitMs≈1.2s）：**等令牌**再发一次。tushare 是 1 QPS，9 个接口连探

            val wait = SourceScheduler.acquire(spec)
            if (wait > 0L) {
                if (wait > maxWaitMs) return@withContext Result.Err("tushare 限速中（${spec.id}，需等 ${wait}ms）")
                kotlinx.coroutines.delay(wait + 40L)
                val again = SourceScheduler.acquire(spec)
                if (again > 0L) return@withContext Result.Err("tushare 限速中（${spec.id}，需等 ${again}ms）")
            }
        }
        val body = buildBody(token, api, params, fields)
        val t0 = System.nanoTime()
        // 注意：这里要保留**底层原因**。曾经把异常整个吞掉只留"tushare 不可达（adj_factor）"，
        // 结果体检矩阵里那一行既不是限流也不是权限，光看文案根本分不出是超时、连接被掐还是空 body。
        var cause: Throwable? = null
        val resp = runCatching {
            AxHttp.postJson(HOST, body, referer = "https://tushare.pro/", timeoutMs = spec.timeoutMs)
        }.onFailure { cause = it }.getOrNull()
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (resp == null) {
            val why = cause?.let { c ->
                val root = generateSequence(c) { it.cause }.last()
                val text = root.message?.take(70) ?: ""
                root.javaClass.simpleName + if (text.isEmpty()) "" else ": $text"
            } ?: "无响应且无异常（极可能是空 body）"
            SourceScheduler.report(spec, ok = false, ms = ms, detail = "tushare $api unreachable ($why)")
            return@withContext Result.Err("tushare 不可达（$api）：$why")
        }
        lastBody = resp.body
        val root = Json.tryParse(resp.body)
        if (root == null) {
            SourceScheduler.report(spec, ok = false, ms = ms, detail = "tushare $api bad-json")
            return@withContext Result.Err("tushare 返回不可解析（$api，${resp.bytes}B）")
        }
        val code = root.child("code")?.asIntOr(0) ?: 0
        val msg = root.str("msg")
        if (code != 0) {
            val err: Result<Table> = Result.Err("tushare $code: $msg")
            when {
                // ① 按接口限流（trade_cal 1 次/小时）：只封这个接口，别动整个源
                msg.contains("频率超限") || msg.contains("频率") && msg.contains("超限") -> {
                    // 同接口两种文案都会出现："(1次/小时)" 与 "(1次/分钟)"，必须按文案分别记冷却，
                    // 否则按 1 小时记会把本可 1 分钟后重试的接口白白封一小时。
                    val hourly = msg.contains("1次/小时") || msg.contains("小时")
                    TushareBudget.noteRateLimited(api, hourly, now)
                    TushareCapabilities.lazyNote(api, TushareCapabilities.State.LIMITED, msg.take(60))
                    apiBlockedUntil[api] = now + if (hourly) API_BLOCK_MS else 60_000L
                    SourceScheduler.report(spec, ok = true, ms = ms, detail = "tushare $api rate-limit(按接口冷却)")
                }
                // ② 凭证/权限问题：不是网络故障，冷却整源没有意义，但要把错误留档 60s 免得每个页面各打一次
                code == 40101 || msg.contains("token不对") || msg.contains("权限") -> {
                    authFailUntil = now + AUTH_FAIL_TTL_MS
                    authFailToken = token
                    SourceScheduler.report(spec, ok = true, ms = ms, detail = "tushare $api auth-fail")
                    RuntimeLog.warn("tushare", "$api 凭证/权限失败：${msg.take(40)}")
                    val st = if (msg.contains("没有") && msg.contains("权限")) TushareCapabilities.State.NO_PERMISSION
                    else TushareCapabilities.State.INVALID_TOKEN
                    TushareCapabilities.lazyNote(api, st, msg.take(60))
                }
                // ③ 其它（配额、参数错）：报失败，让调度器降权
                else -> SourceScheduler.report(spec, ok = false, ms = ms, detail = "tushare $api code=$code")
            }
            return@withContext err
        }
        val data = root.child("data")
        val fieldList = data?.get("fields")?.asArray()?.map { it.asStringOrNull() ?: "" } ?: emptyList()
        val items = data?.get("items")?.asArray() ?: emptyList()
        val rows = ArrayList<List<JsonValue>>(minOf(items.size, MAX_ROWS))
        for (i in 0 until minOf(items.size, MAX_ROWS)) {
            rows.add(items[i].asArray())
        }
        SourceScheduler.report(spec, ok = true, ms = ms, detail = "tushare $api ${rows.size}行")
        TushareBudget.noteUsed(api, now)
        // 懒探：第一次真正用某个接口成功/失败，就把结论写进能力表（登录时不再全量体检）
        TushareCapabilities.lazyNote(api, TushareCapabilities.State.OK, "${rows.size} 行")
        Result.Ok(Table(fieldList, rows))
    }

    // ---------------------------------------------------------------- 日历

    /**
     * `trade_cal` 的一行。
     *
     * [isOpen] 是**交易所是否开市**，不是"是否周末"：调休上班的周六在这里是 `false`，
     * 这正是它比"周一到周五"更值得用的地方（`MarketClock` 的 2026 表也是这么标的）。
     */
    data class CalDay(val date: String, val isOpen: Boolean)

    /**
     * 取交易所日历。
     *
     * 单位/口径：`cal_date` 是 `yyyyMMdd` 字符串；`is_open` 是 `1/0`。
     * 调用方想跟 `MarketClock` 对齐时必须自己把 `yyyyMMdd` 转 `yyyy-MM-dd`（见 [CalDay.date]）。
     */
    suspend fun tradeCal(
        token: String,
        start: String,
        end: String,
        exchange: String = "SSE",
    ): Result<List<CalDay>> = when (val r = call(
        token = token,
        api = "trade_cal",
        params = mapOf("exchange" to exchange, "start_date" to start, "end_date" to end),
        fields = "exchange,cal_date,is_open",
    )) {
        is Result.Ok -> {
            val t = r.value
            val days = ArrayList<CalDay>(t.size)
            for (i in 0 until t.size) {
                val d = t.str(i, "cal_date")
                if (d.length != 8) continue
                days.add(CalDay(d, t.num(i, "is_open") > 0.5))
            }
            if (days.isEmpty()) Result.Err("tushare trade_cal 返回空表（该账号可能无此接口权限）")
            else Result.Ok(days)
        }
        is Result.Err -> r
    }

    /** 某区间的**开市日**（升序，`yyyyMMdd`）——交叉校验 `MarketClock` 用的就是这个集合。 */
    fun openDates(days: List<CalDay>): List<String> = days.filter { it.isOpen }.map { it.date }.sorted()

    // ---------------------------------------------------------------- 日线

    /**
     * `daily` 的一行。**单位与接口原始值一致，没有偷偷换算**：
     *
     * | 字段 | tushare 单位 | 说明 |
     * |---|---|---|
     * | [open]/[high]/[low]/[close]/[preClose] | 元 | 未复权（tushare 该接口本身不复权） |
     * | [change] | 元 | 涨跌额 |
     * | [pctChg] | **百分数**（1.23 = +1.23%） | 不是小数 |
     * | [vol] | **手**（100 股） | 与东财 f5/腾讯 f6 同口径 |
     * | [amount] | **千元** | 要变成元需 ×1000，**最容易错的一列** |
     */
    data class DailyBar(
        val tsCode: String,
        val tradeDate: String,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val preClose: Double,
        val change: Double,
        val pctChg: Double,
        val vol: Double,
        val amountK: Double,
    ) {
        /** 成交额（元）= 千元 × 1000。 */
        val amountYuan: Double get() = amountK * 1000.0
    }

    /**
     * 个股/指数日线（`daily`，A 股）。
     *
     * [tsCode] 形如 `600519.SH` / `000001.SZ` / `399001.SZ`（指数也用 `daily`）。
     * 列顺序由 `fields` 决定，这里固定请求顺序，解析按下标取，避免服务端列序变动。
     */
    suspend fun daily(
        token: String,
        tsCode: String,
        start: String,
        end: String,
    ): Result<List<DailyBar>> = when (val r = call(
        token = token,
        api = "daily",
        params = mapOf("ts_code" to tsCode, "start_date" to start, "end_date" to end),
        fields = "ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount",
    )) {
        is Result.Ok -> {
            val t = r.value
            val bars = ArrayList<DailyBar>(t.size)
            for (i in 0 until t.size) {
                bars.add(
                    DailyBar(
                        tsCode = t.str(i, "ts_code", tsCode),
                        tradeDate = t.str(i, "trade_date"),
                        open = t.num(i, "open"),
                        high = t.num(i, "high"),
                        low = t.num(i, "low"),
                        close = t.num(i, "close"),
                        preClose = t.num(i, "pre_close"),
                        change = t.num(i, "change"),
                        pctChg = t.num(i, "pct_chg"),
                        vol = t.num(i, "vol"),
                        // A 股 `daily` 的 amount 本来就是**千元**，原样进 amountK（别折）。
                        amountK = t.num(i, "amount"),
                    )
                )
            }
            // tushare 默认按 trade_date 升序，但别依赖它：上层要降序自己排。
            if (bars.isEmpty()) Result.Err("tushare daily 返回 0 行（$tsCode $start-$end）")
            else Result.Ok(bars)
        }
        is Result.Err -> r
    }

    // ---------------------------------------------------------------- 每日指标

    /**
     * `daily_basic` 的一行。单位同样保持接口原样：
     * [turnoverRate]/[pe]/[peTtm]/[pb] 分别是 **%** 与 **倍**；
     * [totalMv]/[circMv] 是 **万元**（要元需 ×10000）；[totalShare]/[floatShare] 是 **万股**。
     */
    data class DailyBasic(
        val tsCode: String,
        val tradeDate: String,
        val turnoverRate: Double,
        val pe: Double,
        val peTtm: Double,
        val pb: Double,
        val totalMvWan: Double,
        val circMvWan: Double,
        val totalShareWan: Double,
        val floatShareWan: Double,
    ) {
        val totalMvYuan: Double get() = totalMvWan * 10_000.0
        val circMvYuan: Double get() = circMvWan * 10_000.0
    }

    suspend fun dailyBasic(
        token: String,
        tsCode: String,
        start: String,
        end: String,
    ): Result<List<DailyBasic>> = when (val r = call(
        token = token,
        api = "daily_basic",
        params = mapOf("ts_code" to tsCode, "start_date" to start, "end_date" to end),
        fields = "ts_code,trade_date,turnover_rate,pe,pe_ttm,pb,total_mv,circ_mv,total_share,float_share",
    )) {
        is Result.Ok -> {
            val t = r.value
            val out = ArrayList<DailyBasic>(t.size)
            for (i in 0 until t.size) {
                out.add(
                    DailyBasic(
                        tsCode = t.str(i, "ts_code", tsCode),
                        tradeDate = t.str(i, "trade_date"),
                        turnoverRate = t.num(i, "turnover_rate"),
                        pe = t.num(i, "pe"),
                        peTtm = t.num(i, "pe_ttm"),
                        pb = t.num(i, "pb"),
                        totalMvWan = t.num(i, "total_mv"),
                        circMvWan = t.num(i, "circ_mv"),
                        totalShareWan = t.num(i, "total_share"),
                        floatShareWan = t.num(i, "float_share"),
                    )
                )
            }
            if (out.isEmpty()) Result.Err("tushare daily_basic 返回 0 行（$tsCode $start-$end）")
            else Result.Ok(out)
        }
        is Result.Err -> r
    }

    // ---------------------------------------------------------------- 复权因子

    /** `adj_factor` 的一行：复权因子只随除权除息变化（实测 600519 近两周恒 8.6463）。 */
    data class AdjRow(val tradeDate: String, val factor: Double)

    /**
     * 复权因子（`adj_factor`）。
     *
     * **用途只有一个**：判断本地日线要不要整体重取——比较"本地末根日期的因子"与"最新因子"是否相等。
     * 不要拿它去算前复权价：它与东财 `fqt=1` 的口径没对齐过（东财是"以最新价为锚"的前复权），
     * 硬换会把整条 K 线搬错位置。复权价的唯一权威仍是各源自己给的复权序列。
     */
    suspend fun adjFactor(
        token: String,
        tsCode: String,
        start: String,
        end: String,
    ): Result<List<AdjRow>> = when (val r = callCached(
        token = token,
        api = "adj_factor",
        params = mapOf("ts_code" to tsCode, "start_date" to start, "end_date" to end),
        fields = "ts_code,trade_date,adj_factor",
    )) {
        is Result.Ok -> {
            val t = r.value
            val out = ArrayList<AdjRow>(t.size)
            for (i in 0 until t.size) {
                val d = t.str(i, "trade_date")
                if (d.length != 8) continue
                out.add(AdjRow(d, t.num(i, "adj_factor")))
            }
            if (out.isEmpty()) Result.Err("tushare adj_factor 返回 0 行（$tsCode $start-$end）")
            else Result.Ok(out.sortedBy { it.tradeDate })
        }
        is Result.Err -> r
    }

    // ---------------------------------------------------------------- 港美日线

    /**
     * 港股日线（`hk_daily`）。实测 `00700.HK` 2026-11-20 close **344.0**，与腾讯腿一致。
     *
     * 【2026-12-27 单位已定】官方 `hk_daily`（doc_id=192）写明 `vol` = **成交量(股)**、
     * `amount` = **成交额(元)**；A 股 `daily` 是手/千元，两者**不同**，所以这条腿要多传
     * `amountIsYuan = true` 让 `rowsToBars` 把"元"折成千元，别把 amount 放大 1000 倍。
     */
    suspend fun hkDaily(
        token: String,
        tsCode: String,
        start: String,
        end: String,
    ): Result<List<DailyBar>> = when (val r = callCached(
        token = token,
        api = "hk_daily",
        params = mapOf("ts_code" to tsCode, "start_date" to start, "end_date" to end),
        fields = "ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount",
    )) {
        is Result.Ok -> rowsToBars(r.value, tsCode, amountIsYuan = true)
        is Result.Err -> r
    }


    suspend fun usDaily(
        token: String,
        tsCode: String,
        start: String,
        end: String,
    ): Result<List<DailyBar>> = when (val r = callCached(
        token = token,
        api = "us_daily",
        params = mapOf("ts_code" to tsCode, "start_date" to start, "end_date" to end),
        fields = "ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount",
    )) {
        is Result.Ok -> rowsToBars(r.value, tsCode, amountIsYuan = true)
        is Result.Err -> r
    }

    /**
     * @param amountIsYuan 这条接口的 `amount` 是**元**（港美）还是**千元**（A 股）。
     *   `DailyBar.amountK` 的语义固定是千元，所以港美要在这里折一次（2026-12-27：
     *   官方文档写明港美 amount 是元，原来直接塞进 amountK 会把成交额放大 1000 倍）。
     */
    private fun rowsToBars(t: Table, tsCode: String, amountIsYuan: Boolean = false): Result<List<DailyBar>> {
        val out = ArrayList<DailyBar>(t.size)
        for (i in 0 until t.size) {
            val d = t.str(i, "trade_date")
            if (d.length != 8) continue
            out.add(
                DailyBar(
                    tsCode = t.str(i, "ts_code", tsCode),
                    tradeDate = d,
                    open = t.num(i, "open"),
                    high = t.num(i, "high"),
                    low = t.num(i, "low"),
                    close = t.num(i, "close"),
                    preClose = t.num(i, "pre_close"),
                    change = t.num(i, "change"),
                    pctChg = t.num(i, "pct_chg"),
                    vol = t.num(i, "vol"),
                    amountK = amountKOf(t.num(i, "amount"), amountIsYuan),
                )
            )
        }
        return if (out.isEmpty()) Result.Err("tushare 日线返回 0 行（$tsCode）")
        else Result.Ok(out.sortedBy { it.tradeDate })
    }

    /** 单位折算的唯一实现（探针直接钉它）：元 → 千元；千元原样。 */
    internal fun amountKOf(amount: Double, amountIsYuan: Boolean): Double =
        if (amountIsYuan) amount / 1000.0 else amount

    /** secid（`1.600519`）→ tushare `ts_code`（`600519.SH`）；不支持的返回 null。 */
    fun tsCodeOf(secid: String): String? {
        val mkt = secid.substringBefore('.')
        val code = secid.substringAfter('.', "")
        if (code.isEmpty()) return null
        // 港股：`hk_daily` 要 `00700.HK`；美股：`us_daily` 要**裸代码** `AAPL`（实测，带后缀查不到）。
        return when (mkt) {
            "1" -> "$code.SH"
            "0" -> "$code.SZ"
            "105", "106", "107" -> code
            "116" -> "$code.HK"
            else -> null
        }
    }

    private fun buildBody(token: String, api: String, params: Map<String, String>, fields: String): String {
        val sb = StringBuilder(128)
        sb.append('{')
        sb.append("\"api_name\":\"").append(esc(api)).append("\",")
        sb.append("\"token\":\"").append(esc(token)).append("\",")
        sb.append("\"params\":{")
        var first = true
        for ((k, v) in params) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(esc(k)).append("\":\"").append(esc(v)).append('"')
        }
        sb.append("},")
        sb.append("\"fields\":\"").append(esc(fields)).append('"')
        sb.append('}')
        return sb.toString()
    }

    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
    /**
     * 取某天的收盘价，直接包成 [com.ceres.data.audit.PriceAudit.Sample]，用于"多源校核"。
     *
     * 为什么放在这里而不是 `PriceAudit` 里：`PriceAudit` 只认识"来源名 + 价格"，
     * 它不该知道 tushare 的 `ts_code` 与字段名；把"怎么从某个源取一条样本"留在各源自己的文件里，
     * 加一个新源时只改一处，校核表本身不用动。
     *
     * @param date `yyyyMMdd`
     * @return 没有这一天/没 token/权限不足 → null（**不返回 0.0**，否则校核会报假差异）
     */
    suspend fun dailySample(token: String, secid: String, date: String): com.ceres.data.audit.PriceAudit.Sample? {
        val code = tsCodeOf(secid) ?: return null
        val bars = when (val r = daily(token, code, date, date)) {
            is Result.Ok -> r.value
            is Result.Err -> return null
        }
        val close = bars.firstOrNull { it.close > 0.0 }?.close ?: return null
        return com.ceres.data.audit.PriceAudit.Sample(
            source = "tushare",
            close = close,
            date = date,
            note = "daily 不复权",
        )
    }
}
