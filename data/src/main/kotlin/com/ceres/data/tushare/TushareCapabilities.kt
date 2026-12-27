package com.ceres.data.tushare

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.Result
import com.ceres.data.clock.MarketClock
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.eastmoney.EastmoneyRepository
import com.ceres.data.gate.SourceRegistry


object TushareCapabilities {

    /** 一个接口的能力状态。 */
    enum class State {
        OK,
        /** 被限流（可重试，但不是现在）。 */
        LIMITED,
        /** 这个账号没有该接口的权限（永久性，重试无用）。 */
        NO_PERMISSION,
        /** token 本身不对。 */
        INVALID_TOKEN,

        WAITING,
        /**
         * 被自家限速器拦住且**要等 >5 秒**：这不是接口状态，是**我们的配置不合理**。
         * 单列一档，免得下次有人看到一屏 WAITING 却以为是 tushare 的问题。
         */
        CONFIG_ERROR,

        UNTESTED,
        /** 网络/服务不可达（与 token 无关）。 */
        UNREACHABLE,
    }

    data class Cap(val api: String, val state: State, val ms: Long, val note: String = "")

    data class Report(val checkedAtMs: Long, val caps: List<Cap>) {
        fun ok(api: String): Boolean = caps.firstOrNull { it.api == api }?.state == State.OK

        /** 一句话中文摘要，设置页直接显示（不在这里拼英文缩写）。 */
        fun summary(): String {
            if (caps.isEmpty()) return "尚未体检"
            val okList = caps.filter { it.state == State.OK }.map { it.api }
            val untested = caps.count { it.state == State.UNTESTED }
            val bad = caps.filter { it.state != State.OK && it.state != State.UNTESTED }
            val head = if (okList.isEmpty()) "没有可用接口" else "可用 ${okList.size} 个：${okList.joinToString("、")}"
            val parts = ArrayList<String>(3)
            parts.add(head)
            if (untested > 0) parts.add("$untested 个未测（首次使用后自动记录）")
            if (bad.isNotEmpty()) parts.add("不可用：" + bad.joinToString("；") { "${it.api}=${label(it.state)}" })
            return parts.joinToString("。")
        }

        private fun label(s: State): String = when (s) {
            State.OK -> "正常"
            State.LIMITED -> "限流"
            State.WAITING -> "排队中"
            State.CONFIG_ERROR -> "限速配置不合理"
            State.NO_PERMISSION -> "无权限"
            State.INVALID_TOKEN -> "token 无效"
            State.UNREACHABLE -> "不可达"
            State.UNTESTED -> "未测"
        }
    }

    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val CAPS_FILE = "caps.json"

    @Volatile
    private var memory: Report? = null

    /** 当前报告的 token 键（sha256 前 8 位）：懒探写盘时要沿用同一个键，否则会写成另一份报告。 */
    @Volatile
    private var memoryKey: String? = null


    @Synchronized
    fun lazyNote(api: String, state: State, note: String) {
        val cur = memory ?: return
        if (cur.caps.none { it.api == api }) return
        val updated = cur.caps.map { if (it.api == api) it.copy(state = state, note = note.take(80)) else it }
        val rep = Report(cur.checkedAtMs, updated)
        memory = rep
        memoryKey?.let { k -> runCatching { writeCacheRaw(k, rep) } }
    }

    /** 内存/磁盘缓存的报告；token 不匹配返回 null（换了 token 就要重探）。 */
    @Synchronized
    fun cached(token: String): Report? {
        val key = tokenKey(token)
        memory?.let { if (keyOf(it) == key) return it }
        val f = capsFile() ?: return null
        if (!f.isFile) return null
        if (System.currentTimeMillis() - f.lastModified() > CACHE_TTL_MS) return null
        val root = runCatching { Json.parse(f.readText()) }.getOrNull() ?: return null
        val savedKey = root.str("token")
        if (savedKey != key) return null
        val at = root.num("checkedAtMs").toLong()
        val arr = root.child("caps")?.asArray() ?: return null
        val caps = ArrayList<Cap>(arr.size)
        for (v in arr) {
            val api = v.str("api")
            val st = runCatching { State.valueOf(v.str("state")) }.getOrDefault(State.UNREACHABLE)
            caps.add(Cap(api, st, v.num("ms").toLong(), v.str("note")))
        }
        if (caps.isEmpty()) return null
        return Report(at, caps).also { memory = it }
    }

    /** 强制体检，并把结果写内存 + 磁盘。 */
    suspend fun probe(token: String): Report {
        val t = token.trim()
        if (t.isEmpty()) {
            return Report(System.currentTimeMillis(), listOf(Cap("token", State.INVALID_TOKEN, 0, "未配置")))
        }
        val today = MarketClock.sessionTradingDate()
        // 登录后**只探 `daily`**：2026-11-23 实测只有它宽松（3 连打全过），其余接口 1 次/小时，

        // 第一次真正使用该接口时由 callLive 懒探并写回 caps.json。
        val from = shiftDays(today, -10)
        val caps = ArrayList<Cap>(9)
        caps.add(callOne(t, "daily", mapOf("ts_code" to "600519.SH", "start_date" to from, "end_date" to today), "ts_code,trade_date,close"))
        // 其余接口：不探测，只登记"未测"。顺序固定，便于 UI 稳定显示。
        val rest = listOf("stock_basic", "daily_basic", "adj_factor", "index_daily", "hk_daily", "us_daily", "stk_limit", "trade_cal")
        val tokenDead = caps.first().state == State.INVALID_TOKEN
        for (api in rest) {
            val b = TushareBudget.of(api)
            val note = when {
                tokenDead -> "token 无效，未探测"
                b.permanentlyBlocked -> "无接口权限（实测），不会探测"
                else -> "未测（首次使用后自动记录）：${b.note}"
            }
            caps.add(Cap(api, State.UNTESTED, 0, note))
        }

        val report = Report(System.currentTimeMillis(), caps)
        memory = report
        writeCache(t, report)
        RuntimeLog.warn("tushare", "能力体检：" + report.summary())
        return report
    }

    /** 0~250ms 抖动：避免 9 个接口整齐地踩在同一个 1 秒边界上。 */
    private fun jitter(): Long = (Math.random() * 250).toLong()

    /** 探一个接口：**1 行**数据，只看"能不能拿到"，不看数据本身。 */
    private suspend fun callOne(token: String, api: String, params: Map<String, String>, fields: String): Cap {
        val t0 = System.nanoTime()
        // maxWaitMs=1200：排队 1 秒是正常的，不该被记成"接口不可用"。
        val r = TushareClient.call(token, api, params, fields, maxWaitMs = 1200L)
        val ms = (System.nanoTime() - t0) / 1_000_000
        return when (r) {
            is Result.Ok -> {
                // 拿到空表也算 OK：有些接口对"某天"确实没有数据（比如今天还没收盘），
                // 但"没报错"已经证明权限与额度没问题。
                Cap(api, State.OK, ms, if (r.value.size == 0) "返回 0 行（权限与额度过关）" else "返回 ${r.value.size} 行")
            }
            is Result.Err -> {
                val cls = TushareClient.classify(r.message)
                val state = when (cls) {
                    is TushareClient.TokenCheck.RateLimited -> State.LIMITED
                    is TushareClient.TokenCheck.NoPermission -> State.NO_PERMISSION
                    is TushareClient.TokenCheck.Invalid -> State.INVALID_TOKEN
                    is TushareClient.TokenCheck.Empty -> State.INVALID_TOKEN
                    is TushareClient.TokenCheck.Quota -> State.LIMITED
                    is TushareClient.TokenCheck.Unreachable ->
                        // 自家限速器拦住 = WAITING，不是"不可达"（这条曾让真实 token 体检误报 8 个接口）
                        when {
                            r.message.contains("限速中") -> {
                                // "需等 58794ms" 这种数字只可能来自整源冷却，不是 1 QPS 令牌 —— 它说明配置错了
                                val waitMs = Regex("需等 (\\d+)ms").find(r.message)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                                if (waitMs > 5_000L) State.CONFIG_ERROR else State.WAITING
                            }
                            r.message.contains("限流冷却中") -> {
                                val secs = Regex("剩 (\\d+)s").find(r.message)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                                if (secs > 5L) State.CONFIG_ERROR else State.WAITING
                            }
                            r.message.contains("token 无效") || r.message.contains("未配置") -> State.INVALID_TOKEN
                            else -> State.UNREACHABLE
                        }
                    else -> State.UNREACHABLE
                }
                Cap(api, state, ms, r.message.take(120))
            }
        }
    }

    // ---------------------------------------------------------------- 落盘

    private fun capsFile(): java.io.File? {
        val dir = EastmoneyRepository.defaultCacheDir() ?: return null
        val d = java.io.File(dir, "tushare")
        if (!d.isDirectory && !d.mkdirs()) return null
        return java.io.File(d, CAPS_FILE)
    }

    private fun writeCache(token: String, r: Report) {
        memoryKey = tokenKey(token)
        writeCacheRaw(memoryKey ?: "none", r)
    }

    private fun writeCacheRaw(key: String, r: Report) {
        val f = capsFile() ?: return
        val sb = StringBuilder(512)
        sb.append("{\"token\":\"").append(key).append("\",")
        sb.append("\"checkedAtMs\":").append(r.checkedAtMs).append(',')
        sb.append("\"caps\":[")
        r.caps.forEachIndexed { i, c ->
            if (i > 0) sb.append(',')
            sb.append("{\"api\":\"").append(c.api).append("\",\"state\":\"").append(c.state.name)
                .append("\",\"ms\":").append(c.ms).append(",\"note\":\"")
                .append(c.note.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")).append("\"}")
        }
        sb.append("]}")
        runCatching { f.writeText(sb.toString()) }
    }

    /** token 只以 sha256 前 8 位出现在磁盘上（换 token → 旧报告自动失效）。 */
    private fun tokenKey(token: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> "%02x".format(b) }
            .take(8)
    }.getOrDefault("none")

    private fun keyOf(r: Report): String? = runCatching {
        val f = capsFile() ?: return null
        Json.parse(f.readText()).str("token")
    }.getOrNull()

    /** 清缓存（换 token / 手工刷新用）。 */
    @Synchronized
    fun invalidate() {
        memory = null
        capsFile()?.delete()
    }

    private fun shiftDays(ymd8: String, delta: Int): String {
        if (ymd8.length != 8) return ymd8
        return runCatching {
            val d = java.time.LocalDate.of(ymd8.substring(0, 4).toInt(), ymd8.substring(4, 6).toInt(), ymd8.substring(6, 8).toInt())
            d.plusDays(delta.toLong()).let { "${it.year}%02d%02d".format(it.monthValue, it.dayOfMonth) }
        }.getOrDefault(ymd8)
    }

    /** 仅测试/调试：把 JsonValue 直接当字符串看（避免探针自己写一套）。 */
    internal fun raw(v: JsonValue?): String = v?.toString() ?: "null"
}
