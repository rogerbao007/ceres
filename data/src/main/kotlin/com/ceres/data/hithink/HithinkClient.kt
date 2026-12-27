package com.ceres.data.hithink

import com.ceres.data.Bar
import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.axdata.AxHttp



internal object HithinkBudget {
    private const val WINDOW_MS = 60_000L

    //   40 次 / 16s（≈150/分）、180 次 / 72s（≈150/分），**全部 code=0，无一次 4001**。
    // 所以"每分钟上限"设 200 是有实测覆盖的（实测峰值 150，留 33% 余量）；
    // 之前写的 300 从来没有被实测过，属于"没证据的乐观值"，降回 200。
    // 单请求最小间隔取 120ms：fuyao_demo 实测「0.12s 间隔、200+ 连发不触发 4001」，
    // 与上面的分钟上限是两道独立闸（峰值 8.3 QPS 但一分钟只能 200 次）。
    private const val MAX_PER_MINUTE = 200
    private const val MIN_INTERVAL_MS = 120L

    private var windowStart = 0L
    private var used = 0
    private var lastAt = 0L


    private var burstLeft = 0
    private const val BURST = 3

    /** 被预算挡下的次数（探针/日志用，重启归零）。 */
    @Volatile
    var blocked: Int = 0
        private set

    /** 拿一次额度：null = 放行；非 null = 拒绝原因（调用方直接返回 Err，**不 sleep**）。 */
    fun tryAcquire(now: Long = System.currentTimeMillis()): String? {
        synchronized(this) {
            if (windowStart == 0L || now - windowStart >= WINDOW_MS) {
                windowStart = now
                used = 0
            }
            if (used >= MAX_PER_MINUTE) {
                blocked++
                return "hithink 本轮额度已用 ${used}/${MAX_PER_MINUTE} 次（每分钟上限），跳过"
            }
            val gap = now - lastAt
            if (lastAt > 0 && gap < MIN_INTERVAL_MS) {
                if (burstLeft <= 0) {
                    blocked++
                    return "hithink 最小间隔 ${MIN_INTERVAL_MS}ms 未到（已过 ${gap}ms），跳过"
                }
                burstLeft--
            } else {
                burstLeft = BURST - 1
            }
            used++
            lastAt = now
            return null
        }
    }

    fun state(): String = synchronized(this) { "本轮 $used/$MAX_PER_MINUTE · 被挡 $blocked 次 · 最小间隔 ${MIN_INTERVAL_MS}ms" }

    fun reset() {
        synchronized(this) {
            windowStart = 0L
            used = 0
            lastAt = 0L
            burstLeft = 0
            blocked = 0
        }
    }
}


internal object HithinkLegStats {
    fun report(ok: Boolean, ms: Long) {
        val ds = com.ceres.data.gate.SourceScheduler.datasetOf()
        val spec = runCatching { com.ceres.data.gate.SourceRegistry.byId(HithinkClient.SPEC_ID) }.getOrNull()
        // B-01（2026-12-23）：同花顺是自有客户端，但**不能**只记展示统计 —— 经调度器 `report`
        // 才能让「健康分 / 连续失败冷却（cooldownMs=10s）/ 恢复脉冲」对它生效；
        // 带 dataset 时 `report` 自己会镜像 (源, 数据集) 桶，所以不再另外 noteDatasetStats（否则双计）。
        if (spec != null) {
            com.ceres.data.gate.SourceScheduler.report(
                spec,
                com.ceres.data.gate.SourceScheduler.EndpointClass.OTHER,
                ok,
                ms,
                "hithink",
                dataset = ds,
            )
        }
        if (ok && ds != null) com.ceres.data.gate.SourceScheduler.noteLegWin("hithink", ds)
    }
}

object HithinkClient {

    const val BASE = "https://fuyao.aicubes.cn"


    const val HOST = "fuyao.aicubes.cn"

    /** 从 HTML 错误页里挖出 `<TITLE>` 的内容（代理的 "Unknown Host" 就藏在这里）。 */
    private fun htmlTitle(body: String): String {
        val m = Regex("<title>(.*?)</title>", RegexOption.IGNORE_CASE).find(body)
        val t = m?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return if (t.isEmpty()) "" else "（标题：${t.take(60)}）"
    }

    /** 源 id，与 `SourceRegistry` 的 spec 一致（限速/冷却都按这个 id 走）。 */
    const val SPEC_ID = "hithink"

    // ---------------------------------------------------------------- Key 注入

    @Volatile
    private var keyProvider: (() -> String?)? = null

    fun bind(provider: (() -> String?)?) {
        keyProvider = provider
    }

    /** 当前可用的 Key：注入的优先，其次环境变量 `HT_KEY`；都没有返回 null。 */

    fun key(): String? {
        val fromUi = runCatching { keyProvider?.invoke() }.getOrNull()?.trim()
        if (!fromUi.isNullOrEmpty()) return fromUi
        val fromStore = runCatching {
            com.ceres.data.keys.KeyStore.get(SPEC_ID)?.trim()
        }.getOrNull()
        if (!fromStore.isNullOrEmpty()) return fromStore
        val env = System.getenv("HT_KEY")?.trim()
        return if (env.isNullOrEmpty()) null else env
    }

    fun hasKey(): Boolean = key() != null


    fun usable(): Boolean {
        if (!hasKey()) return false
        if (com.ceres.data.gate.SourceGate.isDisabled(SPEC_ID)) return false
        val spec = com.ceres.data.gate.SourceRegistry.byId(SPEC_ID) ?: return true
        return !com.ceres.data.gate.SourceScheduler.inCooldown(spec)
    }


    @Volatile
    private var lastError: String = ""

    fun lastErrorText(): String = lastError

    // ---------------------------------------------------------------- 错误分档

    /** 业务错误分类。文案由 [describe] 拼，UI 直接显示，不要在调用点自己拼英文。 */
    enum class Failure(val zh: String) {
        UNAUTH("未认证（没带 X-api-key）"),
        NO_PERMISSION("Key 无效或无权限"),
        NOT_FOUND("标的不存在"),
        NOT_READY("数据未准备"),
        RATE_LIMITED("限流"),
        BAD_REQUEST("请求参数错误"),
        SERVER("上游异常"),
        BAD_ENVELOPE("响应不是预期的 JSON 信封"),


        BLOCKED("请求被中间层拦了（拿到的不是同花顺的返回）"),
    }

    /**
     * 业务码 → 分类。码表来自官方文档（`code` 语义在各业务域文档的"错误"小节里一致）。
     *
     * 返回 null 表示 `code == 0`（成功）。
     */
    fun classify(code: Int, message: String = ""): Failure? = when (code) {
        0 -> null
        2001 -> Failure.UNAUTH
        2003, 2004 -> Failure.NO_PERMISSION
        3001 -> Failure.NOT_FOUND
        3002 -> Failure.NOT_READY
        // 1002 = 无效代码或非交易日。批量接口里**一个坏代码会让整批连坐**（指数快照实测），
        // 所以按"可降级"处理：调用方看到 NOT_FOUND 就该二分重试，把好代码捞回来。
        1002 -> Failure.NOT_FOUND
        4001 -> Failure.RATE_LIMITED
        1001, 1003 -> Failure.BAD_REQUEST
        1004 -> Failure.BAD_REQUEST      // 参数组合非法（如 start_date > end_date）
        3004 -> Failure.BAD_REQUEST      // 不支持的数据类型（场外基金走场内接口）
        5003 -> Failure.NOT_READY        // 未披露报告期
        in 5000..5999 -> Failure.SERVER
        in 500..599 -> Failure.SERVER
        else -> if (message.contains("权限", true)) Failure.NO_PERMISSION else Failure.SERVER
    }


    fun describe(f: Failure, code: Int, message: String, requestId: String): String {
        val tail = StringBuilder()
        if (code != 0) tail.append("code=$code")
        if (message.isNotBlank()) {
            if (tail.isNotEmpty()) tail.append("：")
            tail.append(message.take(120))
        }
        if (requestId.isNotBlank()) {
            if (tail.isNotEmpty()) tail.append("，")
            tail.append("request_id=$requestId")
        }
        return "hithink ${f.zh}" + if (tail.isEmpty()) "" else "（$tail）"
    }

    // ---------------------------------------------------------------- 信封

    data class Envelope(val code: Int, val message: String, val requestId: String, val data: JsonValue?) {
        val failure: Failure? get() = classify(code, message)
        val ok: Boolean get() = code == 0
    }

    fun parseEnvelope(body: String?): Envelope? {
        if (body.isNullOrBlank()) return null
        val root = Json.tryParse(body) ?: return null
        if (!root.str("code").isEmpty()) {
            // 正常
        } else if (root.get("code") == null) {
            return null
        }
        val code = (root.get("code")?.asLongOr(-1L) ?: -1L).toInt()
        if (code < 0) return null
        return Envelope(
            code = code,
            message = root.str("message"),
            requestId = root.str("request_id").ifEmpty { root.str("requestId") },
            data = root.child("data"),
        )
    }

    // ---------------------------------------------------------------- code 归一

    /**
     * 东财 secid / 裸代码 / 腾讯符号 → 同花顺 `thscode`（`600519.SH` / `000001.SZ` / `430047.BJ` / `00700.HK`）。
     *
     * 不认识（港股美股不在它的 A 股范围内、或代码形状不对）返回 null —— **宁可返回 null 让调用方换源**，
     * 也不要拼一个看起来合法的代码去请求（那会拿到"标的不存在"，把配置错误伪装成数据问题）。
     */
    fun thsCode(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        // 已经带后缀：规范化大小写后原样返回
        val dot = s.indexOf('.')
        if (dot > 0 && dot == s.length - 3) {
            val code = s.substring(0, dot)
            val suffix = s.substring(dot + 1).uppercase()
            if (code.length == 6 && code.all { it.isDigit() } && suffix in setOf("SH", "SZ", "BJ")) {
                return "$code.$suffix"
            }
            if (code.length == 5 && code.all { it.isDigit() } && suffix == "HK") return "$code.HK"
            return null
        }
        if (s.startsWith("bj", true)) {
            val c = s.substring(2)
            return if (c.length == 6 && c.all { it.isDigit() }) "$c.BJ" else null
        }
        if (s.startsWith("sh", true) || s.startsWith("sz", true)) {
            val c = s.substring(2)
            if (c.length != 6 || !c.all { it.isDigit() }) return null
            // 以前一律 `.SH`：`sz000001` 被翻成 `000001.SH`（那是上证指数），
            // 深市个股在问财里直接查不到/查到别的标的（R4 D-04）。
            return if (s.startsWith("sh", true)) "$c.SH" else "$c.SZ"
        }
        val secid = s.substringAfter('.', s)
        if (s.startsWith("116.")) {
            val c = secid
            return if (c.length == 5 && c.all { it.isDigit() }) "$c.HK" else null
        }
        // 美股（105/106/107）它没有，明确返回 null
        if (s.startsWith("105.") || s.startsWith("106.") || s.startsWith("107.")) return null
        if (s.startsWith("1.") || s.startsWith("0.")) {
            val c = secid
            if (c.length != 6 || !c.all { it.isDigit() }) return null
            // 0.920002 是**北交所**（沪深 A 股没有 92 开头的 6 位码），以前按前缀 0 → `.SZ`（R4 D-04）。
            if (c.startsWith("92")) return "$c.BJ"
            return if (s.startsWith("1.")) "$c.SH" else "$c.SZ"
        }
        if (s.length == 5 && s.all { it.isDigit() }) return "$s.HK"
        if (s.length != 6 || !s.all { it.isDigit() }) return null
        // 分支顺序是有意义的：`92xxxx` 属于北交所，必须在 `startsWith("9")` 之前判，
        // 否则北交所新码段永远落到 `.SH`，后面那条 BJ 分支成了死代码（R4 D-04）。
        return when {
            s.startsWith("92") || s.startsWith("43") || s.startsWith("83") ||
                s.startsWith("87") || s.startsWith("88") -> "$s.BJ"
            s.startsWith("6") || s.startsWith("9") -> "$s.SH"
            else -> "$s.SZ"
        }
    }

    /** 反向：`600519.SH` → `1.600519`、`000001.SZ` → `0.000001`、`430047.BJ` → `bj430047`、`00700.HK` → `116.00700`。 */
    fun secidOf(thsCode: String): String? {
        val s = thsCode.trim()
        val dot = s.indexOf('.')
        if (dot <= 0) return null
        val code = s.substring(0, dot)
        return when (s.substring(dot + 1).uppercase()) {
            "SH" -> "1.$code"
            "SZ" -> "0.$code"
            "BJ" -> "bj$code"
            "HK" -> "116.$code"
            // `TI` 是同花顺自己的**指数命名空间**（行业 `881101.TI` / 概念 `886042.TI` / 地区 `882001.TI`）。
            // 它没有对应的东财 secid，也没有"1./0."这种市场前缀，所以**保留整串**当 secid：
            // `EastmoneyRepository.boardsUncached` 的同花顺兜底分支用 `pcts[r.thsCode]` 回查涨幅，
            // 只有 secid 与 thscode 逐字相同，那张 map 才对得上。
            //
            // 2026-12-03 修：原来这里没有 TI 分支（返回 null）→ `indexSnapshot` 的 `pairs` 全空 →
            // 直接 `Ok(emptyList())` → 地区板块 33 个**全部** pct=0.0、全部画成"平"，
            // 而接口本身是好的（探针实测 882001.TI 涨幅 0.931014）。这就是"看起来是数据其实是占位"。
            "TI" -> "$code.TI"
            else -> null
        }
    }

    // ---------------------------------------------------------------- 低层 GET

    /**
     * 发一次 GET 并解析信封。
     *
     * 走 `AxHttp` 的共享通道（并发闸 + 按源限速 + RuntimeLog），所以别自己 new 连接。
     */
    suspend fun call(
        key: String?,
        path: String,
        params: Map<String, String> = emptyMap(),
        timeoutMs: Int = 8_000,
        maxWaitMs: Long = 1_500L,
    ): Result<JsonValue> {
        val k = key?.trim()
        val dsNow = com.ceres.data.gate.SourceScheduler.datasetOf()
        if (k.isNullOrEmpty()) {
            dsNow?.let { ds ->
                com.ceres.data.gate.SourceScheduler.noteDatasetRefused(SPEC_ID, ds, "未配置 API Key")
            }
            return Result.Err("hithink 未配置 API Key（设置 → 数据源 → 同花顺官方 API）")
        }
        // B-01（2026-12-23）：同花顺走自己的 client 出口（HithinkBudget 管配额），不在 Em.httpGet 那条
        // 挂闸门的路径上 —— 于是"设置页停用同花顺"和"失败冷却"以前对它完全无效，关掉后仍然照打且总是抢先。
        // 这里在唯一的出口 `call()` 上补两道与 SourceScheduler 同口径的判据：

        //   ② 冷却（report(ok=false) 连败攒到阈值后写的 cooldownUntil，spec.cooldownMs=10s）。
        // 被拒 = 我们自己没发出去 → 只记 refused（noteDatasetRefused），不记 fail、不进冷却。
        val spec = runCatching { com.ceres.data.gate.SourceRegistry.byId(SPEC_ID) }.getOrNull()
        if (spec != null) {
            val gateWhy = when {
                com.ceres.data.gate.SourceGate.isDisabled(SPEC_ID) -> "hithink 已被用户停用"
                else -> com.ceres.data.gate.SourceScheduler.cooldownRemainingMs(spec).let { cd ->
                    if (cd > 0L) "hithink 冷却中 ${(cd + 999) / 1000}s" else null
                }
            }
            if (gateWhy != null) {
                dsNow?.let { ds -> com.ceres.data.gate.SourceScheduler.noteDatasetRefused(SPEC_ID, ds, gateWhy) }
                return Result.Err("$gateWhy（未发请求：设置 → 数据源 可重新启用，或等待冷却）")
            }
        }
        // 预算闸门：到量/间隔不够就**立刻失败**（不排队，排队会把整页拖死），让候选落下一腿。
        HithinkBudget.tryAcquire()?.let { why ->
            RuntimeLog.warn("hithink", "budget: $why")
            // 没发出去的请求记「拒发」而不是留白：否则腿表显示「未使用 0 次」，看不出是额度挡的。
            com.ceres.data.gate.SourceScheduler.datasetOf()?.let { ds ->
                com.ceres.data.gate.SourceScheduler.noteDatasetRefused(SPEC_ID, ds, why)
            }
            return Result.Err("$why（$path）")
        }
        val query = if (params.isEmpty()) "" else
            "?" + params.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }
        val url = BASE + path + query
        val t0 = System.currentTimeMillis()
        val resp = AxHttp.get(
            url = url,
            timeoutMs = timeoutMs,
            // 这里**不能**传源 id：那会把头写成 `Host: hithink`，边缘节点按未知 vhost
            // 回一张 HTML（`Unknown Host`），客户端就会误报"被中间层拦了"（1.9.16 修）。
            host = null,
            extraHeaders = mapOf("X-api-key" to k, "Accept" to "application/json"),
        )
        val ms = System.currentTimeMillis() - t0
        if (resp == null) {
            RuntimeLog.event(RuntimeLog.Kind.NET, "hithink $path", "unreachable", ms, 0, false)
            val msg = "hithink 不可达（$path，${ms}ms）"
            lastError = msg
            HithinkLegStats.report(ok = false, ms = ms)
            return Result.Err(msg)
        }
        val env = parseEnvelope(resp.body)
        if (env == null) {
            val html = resp.body.trimStart().startsWith("<")
            RuntimeLog.event(
                RuntimeLog.Kind.PARSE, "hithink $path",
                if (html) "html instead of json" else "bad envelope", ms, resp.bytes, false,
            )
            val msg = if (html) {

                // 并带上 host 与 HTML 里的标题，免得再去后台折腾 Key。
                describe(
                    Failure.BLOCKED, -1,
                    "host=$HOST，返回 HTML" + htmlTitle(resp.body),
                    "",
                )
            } else {
                describe(Failure.BAD_ENVELOPE, -1, resp.body.take(40), "")
            }
            lastError = msg
            HithinkLegStats.report(ok = false, ms = ms)
            return Result.Err(msg)
        }
        if (!env.ok) {
            val f = env.failure ?: Failure.SERVER
            RuntimeLog.event(RuntimeLog.Kind.NET, "hithink $path", "code=${env.code} ${f.zh}", ms, resp.bytes, false)
            val msg = describe(f, env.code, env.message, env.requestId)
            lastError = msg
            HithinkLegStats.report(ok = false, ms = ms)
            return Result.Err(msg)
        }
        RuntimeLog.event(RuntimeLog.Kind.NET, "hithink $path", "${resp.bytes}B", ms, resp.bytes, true)
        lastError = ""
        // 同花顺是自有客户端、不经闸门（超限不进健康分），闸门那条路根本不会为它记数 →
        // 腿表上它永远是「未使用」。这里直接写 `(源, 数据集)` 展示桶：成功记 ok + 分子，
        // 失败记 fail。数据集从**当前协程上下文**取（`noteLegWin` 拿不到就不记，不猜）。
        HithinkLegStats.report(ok = true, ms = ms)
        return Result.Ok(env.data ?: JsonValue.Null)
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    /**
     * 从 `data` 里取行数组。官方文档里这个键**恒为单数 `item`**（`prices.md` 的响应示例就是 `"item": [...]`）；
     * 这里仍按"裸数组 / item / items"顺序试探，是为了兼容未来版本，不是因为现在不确定。
     */
    internal fun rowsOf(data: JsonValue, vararg keys: String): List<JsonValue> {
        val bare = data.asArray()
        if (bare.isNotEmpty()) return bare
        for (k in keys) {
            val l = data.child(k)?.asArray() ?: emptyList()
            if (l.isNotEmpty()) return l
        }
        return emptyList()
    }

    // ---------------------------------------------------------------- 行情快照

    /**
     * 快照：`/api/a-share/prices/snapshot?thscodes=a,b`（`a-share/prices.md`）。
     *
     * 按入参顺序批量返回；**不返回中文名**（文档 note 明说要另调 meta/tickers 的接口解析），
     * 所以这里 `name` 留空，由调用方或 [TickerNames] 补。
     * 量统一从"股"换成"手"（÷100），与全项目 `Quote.volume` 口径一致。
     */
    suspend fun snapshot(key: String?, secids: List<String>, timeoutMs: Int = 8_000): Result<List<Quote>> =
        snapshotDepth(key, secids, timeoutMs, depth = 2)

    /**
     * 批量连坐兜底（2026-11-27，来自扶摇契约手册的实测经验）。
     *
     * `1002 无效代码` 在批量接口里是**整批失败**：名单里混进一个退市/停牌代码，
     * 同一批里几十只好票一起拿不到。这里按二分重试把好票捞回来：
     * 只有 `code=1002` 且名单 >1 才拆，最多拆 `depth` 层（2 层 = 至多 4 次额外请求），
     * 其它错误（限流/无权限/超时）不拆——拆了只会把同一颗墙撞更多次。
     */
    private suspend fun snapshotDepth(
        key: String?,
        secids: List<String>,
        timeoutMs: Int,
        depth: Int,
    ): Result<List<Quote>> {
        val pairs = secids.mapNotNull { s -> thsCode(s)?.let { it to s } }
        if (pairs.isEmpty()) return Result.Ok(emptyList())
        val data = when (val r = call(key, "/api/a-share/prices/snapshot",
            mapOf("thscodes" to pairs.joinToString(",") { it.first }), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> {
                if (depth > 0 && pairs.size > 1 && r.message.contains("code=1002")) {
                    val mid = pairs.size / 2
                    val left = snapshotDepth(key, pairs.subList(0, mid).map { it.second }, timeoutMs, depth - 1)
                    val right = snapshotDepth(key, pairs.subList(mid, pairs.size).map { it.second }, timeoutMs, depth - 1)
                    val ok = ArrayList<Quote>()
                    if (left is Result.Ok) ok.addAll(left.value)
                    if (right is Result.Ok) ok.addAll(right.value)
                    if (ok.isNotEmpty()) {
                        RuntimeLog.warn("hithink", "批量含无效代码（1002）已二分重试，救回 ${ok.size}/${pairs.size} 只")
                        return Result.Ok(ok)
                    }
                }
                return Result.Err(r.message)
            }
        }
        val rows = rowsOf(data, "item")
        val out = ArrayList<Quote>(rows.size)
        for (row in rows) {
            val code = row.str("thscode").ifEmpty { row.str("ticker") }
            val secid = secidOf(code) ?: continue
            out.add(quoteOf(secid, row))
        }
        return Result.Ok(out)
    }

    /** 由一行快照装配 [Quote]（字段名逐一对 `prices.md` 的 `PriceSnapshotItem` 表）。 */
    private fun quoteOf(secid: String, r: JsonValue): Quote = Quote(
        secid = secid,
        // `882001.TI` 的"代码"是 882001，不是 TI —— 用 `substringAfter('.')` 会把后缀当代码印出去。
        code = if (secid.endsWith(".TI")) secid.substringBefore('.') else secid.substringAfter('.').removePrefix("bj"),
        name = r.str("name"),                            // 文档：快照不给中文名，通常为空
        price = num(r, "last_price"),
        // 字段双命名：实测返回 `prev_price/high_price/low_price`，官方文档写
        // `prev_close_price/highest_price/lowest_price`——两边都试，谁先有值用谁。
        prevClose = num(r, "prev_price", "prev_close_price"),
        open = num(r, "open_price"),
        high = num(r, "high_price", "highest_price"),
        low = num(r, "low_price", "lowest_price"),
        volume = num(r, "volume") / 100.0,                // 文档：股 → 我们的手
        amount = num(r, "turnover"),                      // 文档：原始货币（元）
        turnover = 0.0,                                   // 快照不给换手率（别拿 ratio 凑）
        pe = 0.0,
        pb = 0.0,
        marketCap = 0.0,
        floatCap = 0.0,
        // 快照结构上不给这些列：0 是占位不是事实（B-FMT-02）。
        partialFields = setOf(
            Quote.FIELD_TURNOVER, Quote.FIELD_PE, Quote.FIELD_PB,
            Quote.FIELD_MARKET_CAP, Quote.FIELD_FLOAT_CAP,
            Quote.FIELD_LIMIT_UP, Quote.FIELD_LIMIT_DOWN, Quote.FIELD_AMPLITUDE,
        ),
    )

    // ---------------------------------------------------------------- 历史 K 线

    /** 支持的周期。**单标的接口只支持 `1d`**；`1w`/`1mo` 走批量接口（文档 `prices.md:204`）。 */
    private fun intervalOf(period: String): String = when (period.lowercase()) {
        "1d", "day", "daily" -> "1d"
        "1w", "week", "weekly" -> "1w"
        "1mo", "month", "monthly" -> "1mo"
        else -> "1d"
    }

    /**
     * 单标的历史 K 线。
     *
     * 文档约束（`prices.md:125` 起的参数表）：`interval` 必填、`start`/`end` 必填且是**毫秒戳**、
     * **没有 `limit`**、单次窗口 ≤10 年。所以这里用 `limit` 反推一个足够宽的窗口，再截尾取最后 N 根。
     *
     * `1w`/`1mo` 自动转走 [historicalBatch]（单标的接口仅 `1d`）。
     */
    suspend fun historical(
        key: String?,
        secid: String,
        limit: Int = 250,
        period: String = "1d",
        adjust: String = "forward",
        timeoutMs: Int = 10_000,
    ): Result<List<Bar>> {
        val n = limit.coerceIn(1, 2_000)
        val iv = intervalOf(period)
        if (iv != "1d") {
            val batch = historicalBatch(key, listOf(secid), iv, limit = n, adjust = adjust, timeoutMs = timeoutMs)
            if (batch is Result.Err) return Result.Err(batch.message)
            val bars = (batch as Result.Ok).value[secid] ?: emptyList()
            return if (bars.isEmpty()) Result.Err("hithink 无 K 线：$secid $iv") else Result.Ok(bars)
        }
        val ths = thsCode(secid) ?: return Result.Err("hithink 无法识别的代码：$secid")
        // 窗口：日线每根按 1.6 个自然日估（含周末/节假日），再留 30 天余量；上限 10 年
        val daysBack = minOf(3_500L, (n * 1.6).toLong() + 30L)
        val end = System.currentTimeMillis()
        val start = end - daysBack * 86_400_000L
        val data = when (val r = call(key, "/api/a-share/prices/historical", mapOf(
            "thscode" to ths,
            "interval" to iv,
            "start" to start.toString(),
            "end" to end.toString(),
            "adjust" to adjust,
        ), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val bars = rowsToBars(rowsOf(data, "item")).takeLast(n)
        return if (bars.isEmpty()) Result.Err("hithink 无 K 线：$secid $iv") else Result.Ok(bars)
    }

    /**
     * 批量历史 K 线：`/api/a-share/prices/historical-batch`（最多 10 个代码，`1d`/`1w`/`1mo`）。
     *
     * 返回 `secid → bars`；**合法空组**（`timestamp:null, item:[]`）不出现在结果里——
     * 调用方据"键缺失"判断"这只没有数据"，而不是拿到一条 0 价 K 线。
     */
    suspend fun historicalBatch(
        key: String?,
        secids: List<String>,
        period: String = "1d",
        limit: Int = 250,
        adjust: String = "forward",
        timeoutMs: Int = 15_000,
    ): Result<Map<String, List<Bar>>> {
        val iv = intervalOf(period)
        val pairs = secids.mapNotNull { s -> thsCode(s)?.let { it to s } }.take(10)
        if (pairs.isEmpty()) return Result.Ok(emptyMap())
        val n = limit.coerceIn(1, 2_000)
        val daysBack = when (iv) {
            "1d" -> (n * 1.6).toLong() + 30L
            "1w" -> (n * 7L).coerceAtLeast(30L) + 60L
            else -> (n * 31L).coerceAtLeast(60L) + 90L
        }.coerceAtMost(3_500L)
        val end = System.currentTimeMillis()
        val start = end - daysBack * 86_400_000L
        val data = when (val r = call(key, "/api/a-share/prices/historical-batch", mapOf(
            "thscodes" to pairs.joinToString(",") { it.first },
            "interval" to iv,
            "start" to start.toString(),
            "end" to end.toString(),
            "adjust" to adjust,
        ), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val out = LinkedHashMap<String, List<Bar>>(pairs.size)
        for (group in rowsOf(data, "item")) {
            val ths = group.str("thscode")
            val secid = secidOf(ths) ?: continue
            val bars = rowsToBars(rowsOf(group, "item")).takeLast(n)
            if (bars.isNotEmpty()) out[secid] = bars
        }
        return Result.Ok(out)
    }

    /** `PriceBarItem` → [Bar]：`date_ms` 转 `yyyy-MM-dd`，量股→手（`prices.md` 字段表）。 */
    private fun rowsToBars(rows: List<JsonValue>): List<Bar> = rows.mapNotNull { r ->
        val date = dateOfMs(r.get("date_ms")?.asLongOr(0L) ?: 0L) ?: return@mapNotNull null
        val close = num(r, "close_price")
        if (close <= 0.0) return@mapNotNull null
        Bar(
            date = date,
            open = num(r, "open_price"),
            close = close,
            high = num(r, "high_price"),
            low = num(r, "low_price"),
            volume = num(r, "volume") / 100.0,
            amount = num(r, "turnover"),
            volumeUnit = com.ceres.data.VolumeUnit.HANDS, // B11：A 股/转债/期货这条腿本来就是手
        )
    }.sortedBy { it.date }

    private fun dateOfMs(ms: Long): String? {
        if (ms <= 0L) return null
        return runCatching {
            java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.of("Asia/Shanghai"))
                .toLocalDate().toString()
        }.getOrNull()
    }

    // ---------------------------------------------------------------- 交易日历

    /**
     * 交易日历：`/api/a-share/calendar/trading-days`（`a-share/calendar-trading-days.md`）。
     *
     * 文档写得很清楚：**无入参**，固定窗口 `[今日-1年, 今日]`（Asia/Shanghai），
     * `item[]` 带 `date`（`yyyyMMdd`）。所以 `from`/`to` 只是**调用方过滤**用的，
     * 不会进请求——传了它们才是猜。
     */
    suspend fun tradeDays(key: String?, from: String = "", to: String = ""): Result<List<String>> {
        val data = when (val r = call(key, "/api/a-share/calendar/trading-days")) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val lo = from.replace("-", "").take(8)
        val hi = to.replace("-", "").take(8)
        val out = rowsOf(data, "item").mapNotNull { r ->
            val s = r.str("date").ifEmpty {
                dateOfMs(r.get("date_ms")?.asLongOr(0L) ?: 0L)?.replace("-", "") ?: ""
            }
            s.take(8).takeIf { it.length == 8 && it.all { c -> c.isDigit() } }
        }.filter { d -> (lo.isEmpty() || d >= lo) && (hi.isEmpty() || d <= hi) }
            .sorted()
        return Result.Ok(out)
    }

    // ---------------------------------------------------------------- 估值

    /**
     * 估值快照：`/api/a-share/valuations/snapshot`（`a-share/valuations-snapshot.md`）。
     *
     * 文档字段表：`pe_ttm / pe_mrq / pb_mrq / ps_ttm / pcf_ttm`，**全部可能为 null**（上游空值不补零）；
     * 这个接口**不提供市值、不提供股息率**——别拿别的字段凑。
     */
    data class Valuation(
        val ticker: String,
        val name: String?,
        val peTtm: Double?,
        val peMrq: Double?,
        val pbMrq: Double?,
        val psTtm: Double?,
        val pcfTtm: Double?,
    )

    suspend fun valuations(key: String?, secids: List<String>): Result<Map<String, Valuation>> {
        val pairs = secids.mapNotNull { s -> thsCode(s)?.let { it to s } }
        if (pairs.isEmpty()) return Result.Ok(emptyMap())
        val data = when (val r = call(key, "/api/a-share/valuations/snapshot",
            mapOf("thscodes" to pairs.joinToString(",") { it.first }))) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val out = LinkedHashMap<String, Valuation>(pairs.size)
        for (r in rowsOf(data, "item")) {
            val ths = r.str("thscode")
            val secid = secidOf(ths) ?: continue
            out[secid] = Valuation(
                ticker = r.str("ticker"),
                name = r.get("name")?.asStringOrNull(),
                peTtm = optNum(r, "pe_ttm"),
                peMrq = optNum(r, "pe_mrq"),
                pbMrq = optNum(r, "pb_mrq"),
                psTtm = optNum(r, "ps_ttm"),
                pcfTtm = optNum(r, "pcf_ttm"),
            )
        }
        return Result.Ok(out)
    }

    // ---------------------------------------------------------------- 取值工具

    /** 多个候选键里取第一个存在的数值；全缺 → 0.0（只用于"0 有意义的量"，如成交量）。 */
    private fun num(r: JsonValue, vararg keys: String): Double {
        for (k in keys) {
            val v = r.get(k) ?: continue
            if (v.isNullOrMissing()) continue
            v.asDoubleOr(Double.NaN).let { if (!it.isNaN()) return it }
        }
        return 0.0
    }

    /** 可空数值：缺/`null`/非数字 → null（金额、估值必须用它，对应官方"不得补零"）。 */
    private fun optNum(r: JsonValue, vararg keys: String): Double? {
        for (k in keys) {
            val v = r.get(k) ?: continue
            if (v.isNullOrMissing()) continue
            val d = v.asDoubleOr(Double.NaN)
            if (!d.isNaN()) return d
        }
        return null
    }

    // ---------------------------------------------------------------- 名称补全

    /**
     * 快照不带中文名，用 `meta/tickers/list` 一次性建 `thscode → name` 表（文档 `meta/tickers-list.md`）。
     *
     * 为什么值得单独一个对象：`prices.md` 的 note 明确说名要另解析，
     * 而"每只票再发一次 search"在批量 20 只时就是 20 次请求。代码表一天变不了几只，
     * 所以拉一次（`limit=10000` 一页搞定全部 A 股）缓存 24h 更省。
     */
    object TickerNames {

        private const val TTL_MS = 24L * 60L * 60L * 1000L

        @Volatile
        private var names: Map<String, String> = emptyMap()

        @Volatile
        private var at: Long = 0L

        fun get(thsCode: String): String? = names[thsCode.trim().uppercase()]

        fun size(): Int = names.size

        fun clear() {
            names = emptyMap()
            at = 0L
        }

        /** 拉一次全量 A 股代码表（`offset` 循环直到不满页）。失败不影响行情，只是名字为空。 */
        suspend fun ensure(key: String? = HithinkClient.key(), force: Boolean = false): Map<String, String> {
            val now = System.currentTimeMillis()
            if (!force && names.isNotEmpty() && now - at < TTL_MS) return names
            val acc = LinkedHashMap<String, String>(6_000)
            var offset = 0
            while (offset < 20_000) {
                val r = call(key, "/api/meta/tickers/list", mapOf(
                    "asset_type" to "a-share", "limit" to "10000", "offset" to offset.toString(),
                ))
                if (r is Result.Err) break
                val rows = rowsOf((r as Result.Ok).value, "item")
                for (row in rows) {
                    val ths = row.str("thscode")
                    val nm = row.str("name")
                    if (ths.isNotEmpty() && nm.isNotEmpty()) acc[ths.uppercase()] = nm
                }
                if (rows.size < 10_000) break
                offset += rows.size
            }
            if (acc.isNotEmpty()) {
                names = acc
                at = now
            }
            return names
        }
    }

    // ---------------------------------------------------------------- 指数

    /**
     * 指数 secid → 同花顺指数 thscode（`index/a-share-index.md`：`000001.SH`/`399001.SZ`/`886042.TI`）。
     *
     * 注意同名歧义：`000001.SH` 是上证指数，`000001.SZ` 是平安银行——**后缀决定一切**，
     * 所以指数走这条路、个股走 [thsCode]，两条路不要互相兜底。
     */

    private val THS_NAMESPACES = setOf("SH", "SZ", "BJ", "HK", "TI")

    fun indexThsCode(secid: String): String? {
        val s = secid.trim()
        val id = s.substringAfter('.', s)
        if (id.length != 6 || !id.all { it.isDigit() }) return null
        return when {
            s.startsWith("1.") && id.startsWith("000") -> "$id.SH"   // 上证系列（000001 上证指数 / 000688 科创50）
            s.startsWith("1.") -> "$id.SH"
            s.startsWith("0.") && id.startsWith("399") -> "$id.SZ"   // 深证系列
            s.startsWith("0.") -> "$id.SZ"
            else -> null                                             // 港美（100.*/105.*）它没有
        }
    }

    /** 指数快照：`/api/a-share-index/prices/snapshot?thscodes=`（**必须传 thscodes**，字段同 A 股快照）。 */
    suspend fun indexSnapshot(key: String?, secids: List<String>, timeoutMs: Int = 8_000): Result<List<Quote>> {
        // 入参有两种形态：① `1.000001` 这种我们的 secid（要 `indexThsCode` 换算成 `000001.SH`）；
        // ② 本身就已经是同花顺 thscode（`882001.TI` / `886042.TI`，板块目录直接给的就是这种）。
        // 旧写法只走 ①，于是 ② 被 `indexThsCode` 判成"不覆盖该指数"直接丢掉——地区板块全平的真因。
        val pairs = secids.mapNotNull { s ->
            val trimmed = s.trim()
            when {
                // 已经带后缀、且后缀是 thscode 合法命名空间 → 原样用
                trimmed.contains('.') && trimmed.substringAfterLast('.').uppercase() in THS_NAMESPACES -> trimmed to trimmed
                else -> indexThsCode(trimmed)?.let { it to trimmed }
            }
        }
        if (pairs.isEmpty()) return Result.Ok(emptyList())
        val data = when (val r = call(key, "/api/a-share-index/prices/snapshot",
            mapOf("thscodes" to pairs.joinToString(",") { it.first }), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        return Result.Ok(quotesFromRows(rowsOf(data, "item")))
    }

    /** 指数日线：`/api/a-share-index/prices/historical`（`interval=1d`、毫秒窗口、近 5 年内）。 */
    suspend fun indexBars(key: String?, secid: String, limit: Int = 250, timeoutMs: Int = 10_000): Result<List<Bar>> {
        val ths = indexThsCode(secid) ?: return Result.Err("hithink 不覆盖该指数：$secid")
        val n = limit.coerceIn(1, 2_000)
        val daysBack = minOf(1_800L, (n * 1.6).toLong() + 30L)
        val end = System.currentTimeMillis()
        val start = end - daysBack * 86_400_000L
        val data = when (val r = call(key, "/api/a-share-index/prices/historical", mapOf(
            "thscode" to ths, "interval" to "1d",
            "start" to start.toString(), "end" to end.toString(),
        ), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val bars = rowsToBars(rowsOf(data, "item")).takeLast(n)
        return if (bars.isEmpty()) Result.Err("hithink 无指数 K 线：$secid") else Result.Ok(bars)
    }

    // ---------------------------------------------------------------- 板块目录与成分

    /** 同花顺板块/指数目录的一行（`index/a-share-index.md:22` 的 `catalog/ths-index-list`）。 */
    data class CatalogRow(val thsCode: String, val name: String)

    /**
     * 同花顺板块目录：`/api/a-share-index/catalog/ths-index-list?tag=…`。
     *
     * `tag` 白名单：`cn_concept`（概念）/`region`（区域）/`tszs`（特色）/`industry`（行业），
     * **单个 tag 一次性全量返回、无分页**（文档 `a-share-index.md:22-30`），所以这里不带 page/size。
     * 只有 `thscode` + `name` 两个字段，没有纯代码 ticker —— 所以板块涨幅必须另发指数快照，
     * 不能拿目录当行情用。
     */
    suspend fun catalog(key: String?, tag: String = "cn_concept", timeoutMs: Int = 10_000): Result<List<CatalogRow>> {
        val data = when (val r = call(key, "/api/a-share-index/catalog/ths-index-list",
            mapOf("tag" to tag), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val out = ArrayList<CatalogRow>(400)
        for (row in rowsOf(data, "item")) {
            val code = row.str("thscode")
            val name = row.str("name")
            if (code.isEmpty() || name.isEmpty()) continue
            out.add(CatalogRow(code, name))
        }
        return if (out.isEmpty()) Result.Err("hithink 板块目录为空（tag=$tag）") else Result.Ok(out)
    }

    /**
     * 指数/板块成分股：`/api/a-share-index/constituents/ths-stock-list?thscode=…`。
     *
     * 文档（`a-share-index.md:89-105`）：**单次只支持一个指数**、不接受逗号、入参会被
     * `trim().toUpperCase()` 规范化；既支持同花顺板块指数（`886042.TI`）也支持标准指数
     * （`000300.SH`）。返回只有 `thscode/ticker/name` —— **没有价格**，要用价格得再发一次快照。
     */
    suspend fun indexConstituents(key: String?, thsIndexCode: String, timeoutMs: Int = 10_000):
        Result<List<Pair<String, String>>> {
        val ths = thsIndexCode.trim().uppercase()
        if (ths.isEmpty() || ths.contains(',')) return Result.Err("成分股只支持单个指数：$thsIndexCode")
        val data = when (val r = call(key, "/api/a-share-index/constituents/ths-stock-list",
            mapOf("thscode" to ths), timeoutMs)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val out = ArrayList<Pair<String, String>>(300)
        for (row in rowsOf(data, "item")) {
            val secid = secidOf(row.str("thscode")) ?: continue
            out.add(secid to row.str("name"))
        }
        return if (out.isEmpty()) Result.Err("hithink 成分股为空：$ths") else Result.Ok(out)
    }

    // ---------------------------------------------------------------- 三表（补位用）

    /**
     * 财报三表合并成一期一行：利润表给营收/净利/EPS 与毛利率，资产负债表给负债率，现金流量表给经营现金流。
     *
     * 口径（文档 `a-share/financials.md`）：
     * - `operating_income` 营业收入（元）、`operating_costs` 营业成本、
     *   `parent_holder_net_profit` 归母净利、`basic_eps` 基本每股收益；
     * - `assets_total` 资产总计、`total_debt` 负债合计 → 负债率 = ŧ / 资产 × 100；
     * - `act_cash_flow_net` 经营活动现金流量净额；
     * - **ROE 不填**：文档没有加权 ROE，用"归母净利/期末权益"算出来是期口径，
     *   与我们 `FinancialRow.roe` 的加权口径不是一回事，宁缺勿混（lead 要求"对不上的不填"）。
     *
     * 三期按 `fiscal_year` + `fiscal_period` 对齐；某期缺哪张表就留 null，绝不补 0。
     */
    suspend fun financialReport(key: String?, secid: String, limit: Int = 8, timeoutMs: Int = 10_000):
        Result<com.ceres.data.FinancialReport> {
        val ths = thsCode(secid) ?: return Result.Err("hithink 不覆盖该标的：$secid")
        val n = limit.coerceIn(1, 20)
        val req = mapOf("thscode" to ths, "period" to "quarterly", "limit" to n.toString())
        val income = when (val r = call(key, "/api/a-share/financials/income-statements", req, timeoutMs)) {
            is Result.Ok -> rowsOf(r.value, "item")
            is Result.Err -> emptyList()                      // 一张表读不到不算整体失败
        }
        val balance = when (val r = call(key, "/api/a-share/financials/balance-sheets", req, timeoutMs)) {
            is Result.Ok -> rowsOf(r.value, "item")
            is Result.Err -> emptyList()
        }
        val cash = when (val r = call(key, "/api/a-share/financials/cash-flow-statements", req, timeoutMs)) {
            is Result.Ok -> rowsOf(r.value, "item")
            is Result.Err -> emptyList()
        }
        if (income.isEmpty() && balance.isEmpty() && cash.isEmpty()) {
            return Result.Err("hithink 三表都为空：$secid")
        }
        val rows = mergeStatements(income, balance, cash)
        return if (rows.isEmpty()) Result.Err("hithink 三表无可用报告期：$secid")
        else Result.Ok(com.ceres.data.FinancialReport(rows, "hithink"))
    }

    /** 把三表按报告期对齐成 [[com.ceres.data.FinancialRow]]，供探针直接喂文档样例。 */
    internal fun mergeStatements(
        income: List<JsonValue>,
        balance: List<JsonValue>,
        cash: List<JsonValue>,
    ): List<com.ceres.data.FinancialRow> {
        fun key(r: JsonValue): String? {
            val y = r.num("fiscal_year", 0.0).toInt()
            val p = r.str("fiscal_period")
            if (y <= 0 || p.isEmpty()) return null
            return "$y$p"
        }
        fun periodLabel(r: JsonValue): String {
            val y = r.num("fiscal_year", 0.0).toInt()
            val p = r.str("fiscal_period")
            val ms = r.num("period_end_ms", 0.0).toLong()
            if (ms > 0) {
                val d = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                d.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                return d.format(java.util.Date(ms))
            }
            return when (p) {
                "FY" -> "$y-12-31"
                "Q1" -> "$y-03-31"
                "Q2" -> "$y-06-30"
                "Q3" -> "$y-09-30"
                "Q4" -> "$y-12-31"
                else -> "$y"
            }
        }
        val byPeriod = LinkedHashMap<String, com.ceres.data.FinancialRow>()
        fun ensure(r: JsonValue): String? {
            val k = key(r) ?: return null
            if (!byPeriod.containsKey(k)) byPeriod[k] = com.ceres.data.FinancialRow(period = periodLabel(r))
            return k
        }
        for (r in income) {
            val k = ensure(r) ?: continue
            val s = byPeriod.getValue(k)
            val rev = optNum(r, "operating_income")
            val cost = optNum(r, "operating_costs")
            byPeriod[k] = s.copy(
                revenue = rev,
                netProfit = optNum(r, "parent_holder_net_profit"),
                eps = optNum(r, "basic_eps"),
                grossMargin = if (rev != null && cost != null && rev > 0) (rev - cost) / rev * 100.0 else null,
            )
        }
        for (r in balance) {
            val k = ensure(r) ?: continue
            val assets = optNum(r, "assets_total")
            val debt = optNum(r, "total_debt")
            byPeriod[k] = byPeriod.getValue(k).copy(
                debtRatio = if (assets != null && debt != null && assets > 0) debt / assets * 100.0 else null,
            )
        }
        for (r in cash) {
            val k = ensure(r) ?: continue
            byPeriod[k] = byPeriod.getValue(k).copy(ocf = optNum(r, "act_cash_flow_net"))
        }
        // 报告期降序、最多 8 期（与 FinancialReport 的契约一致）
        return byPeriod.values.sortedByDescending { it.period }.take(8)
    }

    // ---------------------------------------------------------------- 涨跌停池

    /**
     * 涨停池：`/api/a-share/special-data/limit-up-pool`（`a-share/limit-up-data.md`）。
     *
     * 参数表：`date_ms`（省略回退服务端当天）、`page`、`size`（1..200）、`sort_field`
     * （`last_price`/`continue_day_cnt`/`seal_money`/`limit_up_time`）、`sort_dir`。
     * 行字段见文档：`thscode/ticker/name/is_st/is_new/last_price/…`（其余用 [str] 原样带出，不猜单位）。
     */
    data class PoolRow(val secid: String, val name: String, val price: Double, val raw: Map<String, String>)

    /** 池子结果：`total` 是服务端给的总条数（不是本页条数），`rows` 是当前页。 */
    /**
     * 涨跌停池一页。
     *
     * [total] = 服务端 `total`（总家数）；**-1 = 服务端没给/给的不是非负数（未知）**，绝不是"本页条数"。
     * 调用方只认 `>= 0` 的值；-1 时保持上游的"未知"（`Breadth.limitUp/limitDown = -1` → UI 画「—」）。
     */
    data class PoolResult(val total: Int, val rows: List<PoolRow>) {
        val totalKnown: Boolean get() = total >= 0
    }

    /**
     * 池子响应里的总数：**取不到 / 非正数 → -1（未知）**，不回退本页行数。
     * （合入自方案A；[pool] 用同一口径。）
     */
    internal fun poolTotalOf(data: JsonValue): Int {
        val t = data.get("total")?.asIntOr(-1) ?: -1
        return if (t > 0) t else if (t == 0) 0 else -1
    }

    /**
     * 涨跌停池（`special-data/limit-up-pool`、`limit-down-pool`、`limit-break-pool`）。
     *
     * 参数表（`a-share/limit-up-data.md:38-44`）：`date_ms`（省略回退服务端当天）、`page`、
     * `size`（1..200）、`sort_field`（`last_price`/`continue_day_cnt`/`seal_money`/`limit_up_time`）、`sort_dir`。
     * 行字段：`thscode/ticker/name/is_st/is_new/last_price/…`——**其余列原样带出**（[PoolRow.raw]），
     * 我不猜单位，UI 自己判断"这一列有没有值"（空列画 0 就是编数据）。
     */
    suspend fun pool(
        key: String?,
        kind: String,
        dateMs: Long? = null,
        size: Int = 50,
        sortField: String = "seal_money",
        sortDir: String = "desc",
    ): Result<PoolResult> {
        val path = when (kind) {
            "up" -> "/api/a-share/special-data/limit-up-pool"
            "down" -> "/api/a-share/special-data/limit-down-pool"
            "break" -> "/api/a-share/special-data/limit-break-pool"
            else -> return Result.Err("未知的池子类型：$kind")
        }
        val params = LinkedHashMap<String, String>()
        if (dateMs != null && dateMs > 0) params["date_ms"] = dateMs.toString()
        params["page"] = "1"
        params["size"] = size.coerceIn(1, 200).toString()
        params["sort_field"] = sortField
        params["sort_dir"] = sortDir
        val data = when (val r = call(key, path, params)) {
            is Result.Ok -> r.value
            is Result.Err -> return Result.Err(r.message)
        }
        val out = ArrayList<PoolRow>()
        for (row in rowsOf(data, "item")) {
            val secid = secidOf(row.str("thscode")) ?: continue
            val raw = LinkedHashMap<String, String>()
            for ((k, v) in row.asObject()) raw[k] = v.asStringOrNull() ?: v.toString()
            out.add(PoolRow(secid, row.str("name"), num(row, "last_price"), raw))
        }
        // B-02（2026-12-23）：`total` 缺失/非数时**不许**回退成 `out.size`（本页条数）。
        // 调用方用 `size=1` 只问总数时 `out.size` 恒为 1，于是「未知」被写成「1 家涨停」，
        // 直接覆盖上游正确的 `limitUp=-1`（`Breadth` KDoc：0 是事实、不知道是 -1）。
        // 现在：服务端给了非负整数才采用（0 是"真的 0 家"），否则一律 -1（未知）。
        val totalNode = data.get("total")
        val total = when {
            totalNode == null || totalNode is JsonValue.Null -> -1
            else -> totalNode.asIntOr(-1).let { if (it >= 0) it else -1 }
        }
        return Result.Ok(PoolResult(total, out))
    }

    /** 涨停池（旧调用点保留）。 */
    suspend fun limitUpPool(key: String?, dateMs: Long? = null, size: Int = 50): Result<List<PoolRow>> =
        when (val r = pool(key, "up", dateMs, size)) {
            is Result.Ok -> Result.Ok(r.value.rows)
            is Result.Err -> Result.Err(r.message)
        }


    internal fun fillFromValuation(q: Quote, v: Valuation?): Quote {
        if (v == null) return q
        val pe = if (q.pe > 0.0) q.pe else (v.peTtm ?: 0.0)
        val pb = if (q.pb > 0.0) q.pb else (v.pbMrq ?: 0.0)
        return if (pe == q.pe && pb == q.pb) q else q.copy(pe = pe, pb = pb)
    }

    // ---------------------------------------------------------------- 纯解析（探针直接用文档样例喂它）

    /** 快照行 → [Quote]（字段名与 `prices.md` 表一致；批量按入参顺序由调用方负责）。 */
    internal fun quotesFromRows(rows: List<JsonValue>): List<Quote> {
        val out = ArrayList<Quote>(rows.size)
        for (row in rows) {
            val secid = secidOf(row.str("thscode")) ?: continue
            out.add(quoteOf(secid, row))
        }
        return out
    }

    /** K 线 data → bars（升序、过滤掉 close<=0 的脏行）。 */
    internal fun barsOf(data: JsonValue): List<Bar> = rowsToBars(rowsOf(data, "item"))

    /** 估值 data → map。 */
    internal fun valuationsOf(data: JsonValue): Map<String, Valuation> {
        val out = LinkedHashMap<String, Valuation>()
        for (r in rowsOf(data, "item")) {
            val secid = secidOf(r.str("thscode")) ?: continue
            out[secid] = Valuation(
                ticker = r.str("ticker"),
                name = r.get("name")?.asStringOrNull(),
                peTtm = optNum(r, "pe_ttm"),
                peMrq = optNum(r, "pe_mrq"),
                pbMrq = optNum(r, "pb_mrq"),
                psTtm = optNum(r, "ps_ttm"),
                pcfTtm = optNum(r, "pcf_ttm"),
            )
        }
        return out
    }

    /** 日历 data → `yyyyMMdd` 升序（文档：`item[].date` 直接就是 `yyyyMMdd`）。 */
    internal fun tradingDaysOf(data: JsonValue): List<String> = rowsOf(data, "item").mapNotNull { r ->
        val s = r.str("date").ifEmpty { dateOfMs(r.get("date_ms")?.asLongOr(0L) ?: 0L)?.replace("-", "") ?: "" }
        s.take(8).takeIf { it.length == 8 && it.all { c -> c.isDigit() } }
    }.sorted()
}
