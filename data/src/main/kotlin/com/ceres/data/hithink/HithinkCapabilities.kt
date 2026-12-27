package com.ceres.data.hithink

import com.ceres.data.Json
import com.ceres.data.Result
import com.ceres.data.eastmoney.EastmoneyRepository


object HithinkCapabilities {

    enum class State {
        OK,

        /** 没配 Key（未配置）。UI 不飘红，只提示"去设置里填"。 */
        NO_KEY,
        UNAUTH,
        NO_PERMISSION,
        NOT_FOUND,
        NOT_READY,
        RATE_LIMITED,
        SERVER,


        UNTESTED,
    }

    data class Cap(val id: String, val state: State, val ms: Long, val note: String = "")

    data class Report(val checkedAtMs: Long, val caps: List<Cap>) {
        fun ok(id: String): Boolean = caps.firstOrNull { it.id == id }?.state == State.OK

        /** 中文摘要：可用几个、哪些不可用。UI 直接显示。 */
        fun summary(): String {
            if (caps.isEmpty()) return "尚未检查"
            val ok = caps.filter { it.state == State.OK }.map { label(it.id) }
            val bad = caps.filter { it.state != State.OK && it.state != State.UNTESTED }
            val untested = caps.count { it.state == State.UNTESTED }
            val parts = ArrayList<String>(3)
            parts.add(if (ok.isEmpty()) "没有可用数据集" else "可用 ${ok.size} 个：${ok.joinToString("、")}")
            if (untested > 0) parts.add("$untested 个未测")
            if (bad.isNotEmpty()) parts.add("不可用：" + bad.joinToString("；") { "${label(it.id)}=${label(it.state)}" })
            return parts.joinToString("。")
        }

        /**
         * 设置页存盘用的紧凑串。
         *
         * `NO_KEY` / `UNTESTED` 不写（它们不是"能力状态"，写进去会让下次打开时误显示成"测过"）；
         * 三态映射与 ui 的 `CapState` 一致：OK→USABLE、RATE_LIMITED→LIMITED、其余→DENIED。
         */
        fun capsPref(): String = caps.mapNotNull { c ->
            val st = when (c.state) {
                State.OK -> "USABLE"
                State.RATE_LIMITED -> "LIMITED"
                State.NO_KEY, State.UNTESTED -> return@mapNotNull null
                else -> "DENIED"
            }
            "${c.id}:$st"
        }.joinToString(",")

        private fun label(id: String): String = when (id) {
            "snapshot" -> "行情快照"
            "kline" -> "历史K线"
            "trade_cal" -> "交易日历"
            "valuation" -> "估值快照"
            else -> id
        }

        private fun label(s: State): String = when (s) {
            State.OK -> "正常"
            State.NO_KEY -> "未配置 Key"
            State.UNAUTH -> "未认证"
            State.NO_PERMISSION -> "Key 无权限"
            State.NOT_FOUND -> "标的不存在"
            State.NOT_READY -> "数据未准备"
            State.RATE_LIMITED -> "限流"
            State.SERVER -> "上游异常"
            State.UNTESTED -> "未测"
        }
    }

    /** 校验结果（形状与 ui 的 `HithinkCheck` 对齐，但不共享类型）。 */
    data class KeyCheck(
        val ok: Boolean,
        val message: String,
        /** `UNAUTH` / `NO_PERMISSION` / `NOT_READY` / `RATE_LIMITED` / `NETWORK`；成功/未知为空串。 */
        val error: String,
        val requestId: String,
        val caps: List<Cap> = emptyList(),
        val capsPref: String = "",
    )

    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val CAPS_FILE = "caps.json"


    private val IDS = listOf("snapshot", "kline", "trade_cal", "valuation")

    @Volatile
    private var memory: Report? = null

    @Volatile
    private var memoryKey: String? = null


    suspend fun checkKey(key: String? = HithinkClient.key()): KeyCheck {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) {
            return KeyCheck(false, "未配置 API Key（设置 → 数据源 → 同花顺官方 API）", "", "")
        }
        val t0 = System.currentTimeMillis()
        val r = HithinkClient.snapshot(k, listOf("1.600519"))
        val ms = System.currentTimeMillis() - t0
        return when (r) {
            is Result.Ok -> {
                val q = r.value.firstOrNull()
                val note = if (q == null || q.price <= 0.0) "接口通了但没有报价" else
                    "接口通了：${q.name} ${q.price}"
                KeyCheck(
                    ok = true,
                    message = "$note（${ms}ms）",
                    error = "",
                    requestId = lastRequestId(),
                    caps = listOf(Cap("snapshot", State.OK, ms, note)),
                    capsPref = "snapshot:USABLE",
                )
            }
            is Result.Err -> {
                val st = stateOf(r.message)
                KeyCheck(
                    ok = false,
                    message = r.message,
                    error = errorName(st),
                    requestId = lastRequestId(),
                    caps = listOf(Cap("snapshot", st, ms, r.message.take(70))),
                    capsPref = "",
                )
            }
        }
    }


    suspend fun probe(key: String? = HithinkClient.key()): Report {
        val k = key?.trim().orEmpty()
        val caps = ArrayList<Cap>(IDS.size)
        if (k.isEmpty()) {
            for (id in IDS) caps.add(Cap(id, State.NO_KEY, 0, "未配置 API Key"))
            val r = Report(System.currentTimeMillis(), caps)
            memory = r
            return r
        }
        val now = System.currentTimeMillis()
        val day = com.ceres.data.clock.MarketClock.todayKey()
        val from = shiftDays(day, -7).replace("-", "")
        for (id in IDS) {
            val t0 = System.currentTimeMillis()
            val res: Result<*> = when (id) {
                "snapshot" -> HithinkClient.snapshot(k, listOf("1.600519"))
                "kline" -> HithinkClient.historical(k, "1.600519", limit = 30)
                "trade_cal" -> HithinkClient.tradeDays(k, from, day.replace("-", ""))
                else -> HithinkClient.valuations(k, listOf("1.600519"))
            }
            val ms = System.currentTimeMillis() - t0
            caps.add(
                when (res) {
                    is Result.Ok -> Cap(id, State.OK, ms, shapeNote(res.value))
                    is Result.Err -> Cap(id, stateOf(res.message), ms, res.message.take(70))
                }
            )
            kotlinx.coroutines.delay(300)
        }
        val r = Report(now, caps)
        memory = r
        memoryKey = tokenKey(k)
        runCatching { writeCacheRaw(memoryKey ?: "none", r) }
        return r
    }

    /** 成功时把"拿到几条"写进 note —— 只有 code==0 且形状对得上才算真的可用。 */
    private fun shapeNote(v: Any?): String = when (v) {
        is List<*> -> "${v.size} 条"
        is Map<*, *> -> "${v.size} 项"
        else -> "有数据"
    }

    /** 从错误文案反推状态（文案是 [HithinkClient.describe] 生成的）。 */
    fun stateOf(message: String): State = when {
        message.contains("未配置 API Key") -> State.NO_KEY
        message.contains("未认证") -> State.UNAUTH
        message.contains("无权限") || message.contains("无效") -> State.NO_PERMISSION
        message.contains("标的不存在") -> State.NOT_FOUND
        message.contains("数据未准备") -> State.NOT_READY
        message.contains("限流") -> State.RATE_LIMITED
        // 「请求被中间层拦了」= 手机侧网络/代理问题，与 Key 无关 → 归 SERVER（UI 显示"连不上"），

        message.contains("中间层") || message.contains("返回 HTML") -> State.SERVER
        message.contains("不可达") -> State.SERVER
        else -> State.SERVER
    }

    /** 状态 → 设置页错误分类名（ui 侧 `HithinkError.parse` 认得这五个）。 */
    fun errorName(s: State): String = when (s) {
        State.UNAUTH, State.NO_KEY -> "UNAUTH"
        State.NO_PERMISSION -> "NO_PERMISSION"
        State.NOT_READY, State.NOT_FOUND -> "NOT_READY"
        State.RATE_LIMITED -> "RATE_LIMITED"
        State.SERVER -> "NETWORK"
        State.OK, State.UNTESTED -> ""
    }

    /** 缓存的报告（键含 Key 指纹，换 Key 自动失效）。 */
    @Synchronized
    fun cached(key: String? = HithinkClient.key()): Report? {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return null
        val want = tokenKey(k)
        memory?.let { if (memoryKey == want) return it }
        val f = capsFile() ?: return null
        if (!f.isFile) return null
        if (System.currentTimeMillis() - f.lastModified() > CACHE_TTL_MS) return null
        val root = runCatching { Json.parse(f.readText()) }.getOrNull() ?: return null
        if (root.str("key") != want) return null
        val arr = root.list("caps")
        if (arr.isEmpty()) return null
        val caps = arr.mapNotNull { v ->
            val id = v.str("id").ifEmpty { v.str("api") }
            if (id.isEmpty()) null else Cap(
                id,
                runCatching { State.valueOf(v.str("state")) }.getOrDefault(State.UNTESTED),
                v.num("ms").toLong(),
                v.str("note"),
            )
        }
        if (caps.isEmpty()) return null
        memoryKey = want
        return Report(root.num("checkedAtMs").toLong(), caps).also { memory = it }
    }

    fun invalidate() {
        memory = null
        memoryKey = null
        runCatching { capsFile()?.delete() }
    }

    // ---------------------------------------------------------------- 落盘

    private fun capsFile(): java.io.File? {
        val dir = EastmoneyRepository.defaultCacheDir() ?: return null
        val d = java.io.File(dir, "hithink")
        if (!d.isDirectory && !d.mkdirs()) return null
        return java.io.File(d, CAPS_FILE)
    }

    @Synchronized
    private fun writeCacheRaw(key: String, r: Report) {
        val f = capsFile() ?: return
        val sb = StringBuilder(512)
        sb.append("{\"key\":\"").append(key).append("\",\"checkedAtMs\":").append(r.checkedAtMs).append(",\"caps\":[")
        r.caps.forEachIndexed { i, c ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(c.id).append("\",\"state\":\"").append(c.state.name)
                .append("\",\"ms\":").append(c.ms).append(",\"note\":\"")
                .append(c.note.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")).append("\"}")
        }
        sb.append("]}")
        runCatching { f.writeText(sb.toString()) }
    }

    /** Key 只以 sha256 前 8 位出现在磁盘上（换 Key → 旧报告自动失效）。 */
    private fun tokenKey(key: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> "%02x".format(b) }
            .take(8)
    }.getOrDefault("none")

    private fun shiftDays(dash: String, delta: Int): String = runCatching {
        java.time.LocalDate.parse(dash).plusDays(delta.toLong()).toString()
    }.getOrDefault(dash)

    /** 最近一次错误文案里的 `request_id=`（排查用；取不到返回空串，不许瞎编）。 */
    private fun lastRequestId(): String {
        val m = Regex("request_id=([A-Za-z0-9_\\-]+)").find(HithinkClient.lastErrorText()) ?: return ""
        return m.groupValues[1]
    }
}
