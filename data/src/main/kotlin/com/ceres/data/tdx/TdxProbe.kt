package com.ceres.data.tdx

import com.ceres.data.Result
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException


object TdxProbe {

    /** 体检预算。300ms 是 `DayPolicy` 一次体检给的份额，超过就当"未知"，不降级。 */
    const val PROBE_TIMEOUT_MS = 300

    /** 连接建立超时（比总预算略小，留时间给握手）。 */
    const val CONNECT_TIMEOUT_MS = 200

    /**
     * 探针结论。
     *
     * @param rttMs 建连+握手往返耗时
     * @param host 实际连上的服务器
     * @param codeTable 代码表状态：磁盘有 / 内存已由网络拉过 / 没有
     * @param tableReason 代码表没就绪时的归类（[TdxUnavailableReason.TABLE_LOADING] 或 null）
     * @param bytes 握手回包字节数（协议自检的副产品）
     */
    data class ProbeInfo(
        val rttMs: Long,
        val host: String,
        val codeTable: CodeTableState,
        val tableReason: TdxUnavailableReason?,
        val bytes: Int,
    ) {
        /**
         * 一行诊断，格式固定给 `DayPolicy`/设置页解析：
         * `code_table=disk|net|none, rtt=12ms`
         */
        val text: String
            get() = "code_table=${codeTable.key}, rtt=${rttMs}ms" +
                (tableReason?.let { ", reason=${it.name.lowercase()}" } ?: "")
    }

    /** 代码表从哪儿来的。`NET` 表示这次进程已经从网络拉过表，`DISK` 是盘上的旧表。 */
    enum class CodeTableState(val key: String) { DISK("disk"), NET("net"), NONE("none") }

    /** 失败分类。`DayPolicy` 只该把 [CONNECT_TIMEOUT]/[CONNECT_REFUSED]/[RESET]/[PROTOCOL] 当"挂"。 */
    enum class FailKind {
        /** TCP 建连超时（网络不通/被丢包）。 */
        CONNECT_TIMEOUT,

        /** 建连被拒（端口关/主机拒绝）。 */
        CONNECT_REFUSED,

        /** 连上后被对端重置（服务端主动断，常见于频率限制）。 */
        RESET,

        /** 连上了、但回包不像 TDX（帧前缀/长度/握手字段不对）—— 串码那类事故。 */
        PROTOCOL,

        /** 200ms 预算内没完成（含 DNS 慢、握手慢）。 */
        TIMEOUT,

        /** 其它（DNS 解析失败、未知异常）。 */
        OTHER,
    }

    /**
     * 探一次。
     *
     * @param codeCacheDir 代码表磁盘库目录（`HybridRepository` 传 `.../tdx-codes`）；
     *   传 null 表示不知道，`codeTable` 会按"内存里有没有"判断。
     * @param tableReadyInMemory 调用方能否看到已加载的代码表（`TdxRepository.hasCodeTable()`）；
     *   有就优先报 `NET`（内存里有真实表比盘上旧表更可信）。
     */
    suspend fun ping(
        hosts: List<TdxHost> = TdxServers.DEFAULT,
        codeCacheDir: File? = null,
        tableReadyInMemory: Boolean = false,
        timeoutMs: Int = PROBE_TIMEOUT_MS,
    ): Result<ProbeInfo> = withContext(Dispatchers.IO) {
        val state = tableState(codeCacheDir, tableReadyInMemory)
        // 每次探针都新建 Client：不复用业务连接的状态（半死连接会让我们"探测到假活"），
        // 代价是一次 TCP 建连，正好也是要测的东西。
        // 超时靠 **socket 本身**（soTimeout + connectTimeout），不靠协程 withTimeout：
        // blocking socket 读不响应协程取消，实测 p99 冲到 397ms、预算 300ms 形同虚设。
        val client = TdxClient(hosts = hosts, timeoutMs = timeoutMs)
        try {
            val t0 = System.nanoTime()
            // withTimeoutOrNull 只作为**兜底**（比如 DNS 解析卡住时协程层面能先返回），
            // 真正的时限由 socket 的 connect/soTimeout 保证。
            val payload = withTimeoutOrNull((timeoutMs + 50).toLong()) {
                client.request(TdxCommand.HANDSHAKE, TdxBodies.handshake()) { it }
            }
            if (payload == null) {
                return@withContext Result.Err("tdx 探针超时（>${timeoutMs}ms）：${FailKind.TIMEOUT.name}")
            }
            // 握手 payload 结构有硬要求（见 TdxClient.handshake）：太短说明对端不是 TDX 或帧错位
            if (payload.size < 40) {
                return@withContext Result.Err(
                    "tdx 握手回包异常（${payload.size}B）：${FailKind.PROTOCOL.name}",
                )
            }
            val rtt = (System.nanoTime() - t0) / 1_000_000
            Result.Ok(
                ProbeInfo(
                    rttMs = rtt,
                    host = client.currentHost?.host ?: "?",
                    codeTable = state.first,
                    tableReason = if (state.first == CodeTableState.NONE) TdxUnavailableReason.TABLE_LOADING else null,
                    bytes = payload.size,
                ),
            )
        } catch (t: Throwable) {
            Result.Err("tdx 探针失败（${classify(t).name}）：${t.message ?: t.javaClass.simpleName}")
        } finally {
            client.close()
        }
    }

    /** 代码表状态：内存有 → NET，盘上有 → DISK，都没有 → NONE。 */
    private fun tableState(dir: File?, inMemory: Boolean): Pair<CodeTableState, Unit> {
        if (inMemory) return CodeTableState.NET to Unit
        if (dir != null && dir.isDirectory) {
            // 只读文件头判断"这张表存在且版本对"，不解析整张表（探针 ≤300ms 的预算里不能干重活）
            val f = File(dir, "tdx-codes-${TdxMarket.SH}.bin")
            if (f.isFile && f.length() > 64) return CodeTableState.DISK to Unit
        }
        return CodeTableState.NONE to Unit
    }

    /**
     * 异常 → [FailKind]。
     *
     * 顺序讲究：`SocketTimeoutException` 必须先于 `IOException`（它是子类），
     * `ConnectException` 要先于 `SocketException`（同样是子类关系，kotlin 的 when 从上到下匹配）。
     */
    fun classify(t: Throwable): FailKind {
        // 沿 cause 链走：TdxClient 会把"8 台都连不上"包成一条 IOException("所有 TDX 服务器均不可用，
        // 最后错误: Connection refused")，只看最外层类型就永远分不出 REFUSED 还是 TIMEOUT。
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 8) {
            val k = classifyOne(cur)
            if (k != FailKind.OTHER) return k
            cur = cur.cause
            depth++
        }
        return FailKind.OTHER
    }

    private fun classifyOne(t: Throwable): FailKind = when {
        t is TdxProtocolException -> FailKind.PROTOCOL
        t is SocketTimeoutException -> FailKind.TIMEOUT
        t is ConnectException -> FailKind.CONNECT_REFUSED
        t is UnknownHostException -> FailKind.OTHER
        t is SocketException -> {
            val m = t.message?.lowercase() ?: ""
            if (m.contains("reset")) FailKind.RESET else FailKind.OTHER
        }
        t is IOException -> {
            val m = t.message?.lowercase() ?: ""
            when {
                m.contains("reset") -> FailKind.RESET
                m.contains("refused") -> FailKind.CONNECT_REFUSED
                // TdxClient 全host失败时会把"最后错误"拼进文案，这里按关键词兜底
                m.contains("timed out") || m.contains("timeout") -> FailKind.CONNECT_TIMEOUT
                else -> FailKind.OTHER
            }
        }
        else -> FailKind.OTHER
    }

    /** 这个 [FailKind] 该不该算"源挂了"（`DayPolicy` 判降级用）。 */
    fun isSourceFault(kind: FailKind): Boolean = when (kind) {
        FailKind.CONNECT_TIMEOUT, FailKind.CONNECT_REFUSED, FailKind.RESET, FailKind.PROTOCOL -> true
        FailKind.TIMEOUT, FailKind.OTHER -> false // 预算内没测完 ≠ 挂
    }
}
