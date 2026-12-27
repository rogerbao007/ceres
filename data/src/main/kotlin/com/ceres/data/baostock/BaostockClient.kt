package com.ceres.data.baostock

import com.ceres.data.Json
import com.ceres.data.JsonValue
import com.ceres.data.diag.RuntimeLog
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * baostock（证券宝）行情客户端 —— **明文文本协议，不是 HTTP**。
 *
 * ## 为什么会有这个源
 *
 * 它的独有价值是 **官方复权因子**（`query_adjust_factor`）：我们判断"本地 K 线要不要整份重拉"
 * 一直靠"重叠交易日比价 > 0.5%"这个自证启发式（`BarsFreshness.merge`），有因子就能改成确定性判断。
 * 次要价值：`query_trade_dates` 可以给 `MarketClock` 当第二个交易日历校验源。
 *
 * ## 协议（全部来自官方 Python 客户端 0.9.4 源码，`pip download baostock` 的 sdist）
 *
 * ```
 * 请求帧 = 头(21B) + 体 + \x01 + crc32(头+体)的十进制串 + "\n"
 *   头   = "00.9.40" + \x01 + 消息类型(2 字符) + \x01 + 体长度(右对齐补 0 到 10 位)
 *   体   = 方法名 \x01 参数1 \x01 参数2 …
 * 响应帧 = 同样的头 + 体，但**结尾标记不同**：
 *   明文响应以 "\n" 结尾；压缩响应以 "<![CDATA[]]>" + "\n"（13 字节）结尾。
 *   压缩响应的体 = zlib(原始体)，原始体长度就是头里的"体长度"字段。
 * ```
 *
 * ## 三个容易踩的点（都实测过）
 *
 * 1. **不能靠读固定字节数判断收完**：服务端一次 `recv` 可能只给半条消息，必须读到结尾标记。
 * 2. **压缩只对部分响应类型**（`96` K 线 / `99` 全市场日 K / `9B` ETF / `9D` 复权因子全市场），
 *    其它响应是明文；按类型判断而不是"试着解压"。
 * 3. **`\x01` 是分隔符而不是换行**：体里的 JSON（K 线数据）本身不含 `\x01`，但**不要**先按 `\n` 切。
 *
 * ## 限流
 *
 * baostock 没公开 QPS。按"对方是免费公共服务"的性质，这里**串行 + 最小间隔 1 秒**（[minIntervalMs]），
 * 并发恒为 1。真要提速应该先跟对方确认，而不是从我们这边压测。
 */
class BaostockClient(
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    /** 连接/读超时。实测应答 100~900ms，10s 足够且不会把慢请求当成失败。 */
    private val timeoutMs: Int = 10_000,
    /** 两次请求之间的最小间隔（限流）。设 0 只在探针里用。 */
    private val minIntervalMs: Long = 1_000,
) : AutoCloseable {

    private var socket: Socket? = null
    private var lastSentAt = 0L
    private var loggedIn = false
    private var requestCount = 0
    private var consecutiveFailures = 0
    private var blockedUntil = 0L

    /** 已发出的请求数（探针用来看限流是否生效）。 */
    fun requestCount(): Int = requestCount

    fun isLoggedIn(): Boolean = loggedIn

    // ---------------------------------------------------------------- 对外 API

    /**
     * 匿名登录。`anonymous/123456` 是官方给的默认账号，不需要注册。
     * 协议要求先 login 才能查任何数据（服务端按 `user_id` 记账）。
     */
    fun login(user: String = "anonymous", password: String = "123456"): BaostockReply =
        call(TYPE_LOGIN_REQ, fields = listOf("login", user, password, "0")).also {
            loggedIn = it.ok
        }

    fun logout(): BaostockReply = call(TYPE_LOGOUT_REQ, fields = listOf("logout"))

    /**
     * 历史 K 线。`code` 必须 **9 字符** `sh.600519` / `sz.000001`（服务端按长度校验）。
     *
     * @param fields 逗号分隔，常用 `date,code,open,high,low,close,preclose,volume,amount,turn,pctChg`
     * @param adjust 1=后复权 2=前复权 3=不复权
     * @param page 从 1 开始；`perPage` 官方默认 2000，超过会被服务端截断
     */
    fun kData(
        code: String,
        fields: String,
        start: String,
        end: String,
        freq: String = "d",
        adjust: String = "3",
        page: Int = 1,
        perPage: Int = DEFAULT_PAGE_SIZE,
    ): BaostockReply = call(
        TYPE_KDATA_REQ,
        fields = listOf(
            "query_history_k_data_plus", requireUser(), page.toString(), perPage.toString(),
            requireCode(code), fields, start, end, freq, adjust,
        ),
    )

    /** 复权因子：这是本源对我们的核心价值（判 rebase 用它，不再靠重叠比价猜）。 */
    fun adjustFactor(code: String, start: String = "2015-01-01", end: String = today()): BaostockReply =
        call(
            TYPE_ADJUSTFACTOR_REQ,
            fields = listOf(
                "query_adjust_factor", requireUser(), "1", DEFAULT_PAGE_SIZE.toString(),
                requireCode(code), start, end,
            ),
        )

    /** 交易日历（`calendar_date` / `is_trading_day` 两列），给 `MarketClock` 当第二校验源。 */
    fun tradeDates(start: String, end: String): BaostockReply =
        call(
            TYPE_TRADEDATES_REQ,
            fields = listOf(
                "query_trade_dates", requireUser(), "1", DEFAULT_PAGE_SIZE.toString(), start, end,
            ),
        )

    // ---------------------------------------------------------------- 会话

    private fun requireUser(): String {
        if (!loggedIn) throw IllegalStateException("baostock 未登录：先调 login()")
        return "anonymous"
    }

    /** 代码必须是 9 字符 `xx.000000`，否则服务端直接回参数错误（源码里就是这么校验的）。 */
    private fun requireCode(code: String): String {
        val c = code.trim().lowercase()
        require(c.length == 9 && c[2] == '.') { "baostock 代码必须是 sh.600519 这种 9 字符形式，收到 '$code'" }
        return c
    }

    @Synchronized
    private fun call(type: String, fields: List<String>): BaostockReply {
        // 熔断：连续 [MAX_CONSECUTIVE_FAILURES] 次失败 → 停 [COOLDOWN_MS]。
        // 为什么必须停：它没公开 QPS，也没有"你被限了"的明确错误码；如果它挂了或限流，

        if (blockedUntil > System.currentTimeMillis()) {
            return BaostockReply(
                type, errCode = -2,
                errMsg = "连续失败 ${consecutiveFailures} 次，冷却中（剩余 ${(blockedUntil - System.currentTimeMillis()) / 1000}s）",
                fields = emptyList(), body = "",
            )
        }
        // 限流：串行 + 最小间隔。宁可慢，也别把免费服务打出问题。
        if (minIntervalMs > 0) {
            val wait = minIntervalMs - (System.currentTimeMillis() - lastSentAt)
            if (wait > 0) Thread.sleep(wait)
        }
        val attemptErrors = ArrayList<String>()
        for (attempt in 0..1) { // 失败重连一次（与 TDX 客户端同策略）
            try {
                val s = ensure()
                val raw = sendAndReceive(s, type, fields)
                lastSentAt = System.currentTimeMillis()
                requestCount++
                val reply = parseReply(raw, type)
                // 业务错误码（errCode != 0）不算"连接失败"，不触发熔断——那是参数问题，重试也没用
                consecutiveFailures = 0
                return reply
            } catch (t: Throwable) {
                attemptErrors += "${t.javaClass.simpleName}: ${t.message}"
                closeQuietly()
                if (RuntimeLog.enabled) {
                    RuntimeLog.warn("BAOSTOCK", "请求失败（第 ${attempt + 1} 次）$type：${t.javaClass.simpleName}: ${t.message}")
                }
                if (attempt == 1) {
                    consecutiveFailures++
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        blockedUntil = System.currentTimeMillis() + COOLDOWN_MS
                        if (RuntimeLog.enabled) {
                            RuntimeLog.warn("BAOSTOCK", "连续失败 ${consecutiveFailures} 次，进入 ${COOLDOWN_MS / 60_000} 分钟冷却")
                        }
                    }
                    return BaostockReply(type, errCode = -1, errMsg = "连接失败：" + attemptErrors.joinToString(" / "), fields = emptyList(), body = "")
                }
            }
        }
        error("unreachable")
    }

    private fun ensure(): Socket {
        socket?.let { if (!it.isClosed) return it }
        val s = Socket()
        s.tcpNoDelay = true
        s.soTimeout = timeoutMs
        s.connect(InetSocketAddress(host, port), timeoutMs)
        socket = s
        loggedIn = false
        return s
    }

    /** 组帧 + 发 + 读到结尾标记。返回**去掉请求回显前的原始响应字节**。 */
    private fun sendAndReceive(s: Socket, type: String, fields: List<String>): ByteArray {
        val body = fields.joinToString(SPLIT)
        val header = VERSION + SPLIT + type + SPLIT + body.length.toString().padStart(10, '0')
        val headBody = header + body
        val crc = CRC32().apply { update(headBody.toByteArray(Charsets.UTF_8)) }.value
        val frame = headBody + SPLIT + crc.toString() + DELIM
        s.getOutputStream().write(frame.toByteArray(Charsets.UTF_8))
        s.getOutputStream().flush()

        val buf = ByteArrayOutputStream(8192)
        val chunk = ByteArray(8192)
        while (true) {
            val n = s.getInputStream().read(chunk)
            if (n < 0) throw java.io.EOFException("服务端关闭连接（已收 ${buf.size()} 字节）")
            buf.write(chunk, 0, n)
            val bytes = buf.toByteArray()
            if (endsWith(bytes, TAIL_BYTES)) break
            if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\n'.code.toByte()) break
            if (bytes.size > MAX_FRAME_BYTES) throw IllegalStateException("响应超过 ${MAX_FRAME_BYTES}B，疑似协议不同步")
        }
        return buf.toByteArray()
    }

    private fun endsWith(b: ByteArray, tail: ByteArray): Boolean {
        if (b.size < tail.size) return false
        val off = b.size - tail.size
        for (i in tail.indices) if (b[off + i] != tail[i]) return false
        return true
    }

    /**
     * 解析响应：头 21 字节 + 体。
     * 压缩类型（[COMPRESSED_TYPES]）的体是 zlib，解压后长度应等于头里的长度字段。
     */
    private fun parseReply(raw: ByteArray, reqType: String): BaostockReply {
        if (raw.size < HEADER_BYTES) {
            return BaostockReply(reqType, -1, "响应只有 ${raw.size} 字节，短于头长度", emptyList(), "")
        }
        val head = String(raw, 0, HEADER_BYTES, Charsets.UTF_8)
        val headParts = head.split(SPLIT)
        val respType = headParts.getOrNull(1) ?: ""
        val bodyLen = headParts.getOrNull(2)?.trim()?.toIntOrNull() ?: -1
        var bodyBytes = raw.copyOfRange(HEADER_BYTES, raw.size)
        // 去掉结尾标记（\n 或 <![CDATA[]]>\n）
        if (endsWith(bodyBytes, TAIL_BYTES)) {
            bodyBytes = bodyBytes.copyOfRange(0, bodyBytes.size - TAIL_BYTES.size)
        } else if (bodyBytes.isNotEmpty() && bodyBytes[bodyBytes.size - 1] == '\n'.code.toByte()) {
            bodyBytes = bodyBytes.copyOfRange(0, bodyBytes.size - 1)
        }
        if (respType in COMPRESSED_TYPES && bodyLen in 0..bodyBytes.size) {
            bodyBytes = inflate(bodyBytes.copyOfRange(0, bodyLen))
        }
        val body = String(bodyBytes, Charsets.UTF_8)
        val parts = body.split(SPLIT)
        val code = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: -1
        val msg = parts.getOrNull(1) ?: ""
        return BaostockReply(reqType = reqType, errCode = code, errMsg = msg, fields = parts, body = body, respType = respType)
    }

    private fun inflate(src: ByteArray): ByteArray {
        val inf = Inflater()
        try {
            inf.setInput(src)
            val out = ByteArrayOutputStream(src.size * 4)
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            inf.end()
        }
    }

    override fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        socket?.let { s ->
            try {
                s.close()
            } catch (t: Throwable) {
                if (RuntimeLog.enabled) RuntimeLog.warn("BAOSTOCK", "关闭 socket 失败：${t.message}")
            }
        }
        socket = null
        loggedIn = false
    }

    private fun today(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date())

    companion object {
        const val DEFAULT_HOST = "public-api.baostock.com"

        /** 注意：`baostock.com:10030` 是**官网域名**，连不上；服务域名是 `public-api.baostock.com`。 */
        const val DEFAULT_PORT = 10030

        /** 官方客户端版本串，服务端会回显在响应头里（它是 21 字节头的一部分）。 */
        const val VERSION = "00.9.40"

        const val SPLIT = "\u0001"
        const val DELIM = "\n"

        /** 压缩响应的结尾标记（12 字节标记 + \n = 13）。 */
        const val TAIL_COMPRESSED = "<![CDATA[]]>\n"

        private val TAIL_BYTES = TAIL_COMPRESSED.toByteArray(Charsets.UTF_8)

        /** 头固定 21 字节：版本(7) + \x01 + 类型(2) + \x01 + 长度(10)。 */
        const val HEADER_BYTES = 21

        const val DEFAULT_PAGE_SIZE = 2000

        /** 连续失败多少次进入冷却。3 次：够排除"偶发超时"，又不会把一次抖动当成长期故障。 */
        const val MAX_CONSECUTIVE_FAILURES = 3

        /** 冷却时长 30 分钟。 */
        const val COOLDOWN_MS = 30 * 60 * 1000L

        private const val MAX_FRAME_BYTES = 32 * 1024 * 1024

        // 消息类型（来自 contants.py）
        const val TYPE_LOGIN_REQ = "00"
        const val TYPE_LOGIN_RESP = "01"
        const val TYPE_LOGOUT_REQ = "02"
        const val TYPE_LOGOUT_RESP = "03"
        const val TYPE_ADJUSTFACTOR_REQ = "15"
        const val TYPE_ADJUSTFACTOR_RESP = "16"
        const val TYPE_TRADEDATES_REQ = "33"
        const val TYPE_TRADEDATES_RESP = "34"
        const val TYPE_KDATA_REQ = "95"
        const val TYPE_KDATA_RESP = "96"

        /** 只有这几种响应体是 zlib 压缩的（`COMPRESSED_MESSAGE_TYPE_TUPLE`）。 */
        val COMPRESSED_TYPES = setOf("96", "99", "9B", "9D")
    }
}

/**
 * 一条响应。`fields` 是按 `\x01` 切开的原始段：
 * `[0]=errCode [1]=errMsg [2]=method [3]=user_id [4]=page [5]=perPage [6]=JSON数据 …`
 */
data class BaostockReply(
    val reqType: String,
    val errCode: Int,
    val errMsg: String,
    val fields: List<String>,
    val body: String,
    val respType: String = "",
) {
    val ok: Boolean get() = errCode == 0

    /** K 线/因子的数据行：`body` 第 7 段是 `{"record":[[...],[...]]}`。 */
    fun records(): List<List<String>> {
        val jsonText = fields.getOrNull(6) ?: return emptyList()
        if (!jsonText.trimStart().startsWith("{")) return emptyList()
        val json: JsonValue = runCatching { Json.parse(jsonText) }.getOrNull() ?: return emptyList()
        return json.list("record").map { row -> row.asArray().map { it.asStringOrNull() ?: "" } }
    }

    /**
     * 响应里声明的字段名（`records()` 的列顺序就按它）。
     *
     * 为什么不能写死下标：不同接口的体段数不同 —— K 线是
     * `errCode|msg|method|user|page|perPage|json|code|fields|start|end|freq|adjust`（fields 在 8），
     * 而复权因子是 `…|json|code|start|end|fields`（fields 在 10）。所以按"长得像字段名列表"来找。
     */
    fun columns(): List<String> {
        val namePattern = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        for (seg in fields) {
            if (!seg.contains(',')) continue
            val parts = seg.split(',').map { it.trim() }
            if (parts.size >= 2 && parts.all { namePattern.matches(it) }) return parts
        }
        return emptyList()
    }
}
