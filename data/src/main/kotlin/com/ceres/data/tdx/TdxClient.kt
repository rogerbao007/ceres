package com.ceres.data.tdx

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import com.ceres.data.diag.RuntimeLog
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

/** 一台行情服务器。端口全站统一 7709（不是 7009，写错会连不上或被对端直接 RST）。 */
data class TdxHost(val host: String, val port: Int = 7709) {
    override fun toString(): String = "$host:$port"
}

/**
 * 服务器列表，顺序=优先顺序。
 * 前 4 台来自 AxData `_host_defaults.DEFAULT_QUOTE_HOSTS`（本项目已实测全部可连），
 * 后面是同一份清单里的备胎：故障切换按这个顺序往后轮，绕一圈再回到第一台。
 */
object TdxServers {
    val DEFAULT: List<TdxHost> = listOf(
        TdxHost("116.205.183.150"),
        TdxHost("116.205.171.132"),
        TdxHost("111.230.186.52"),
        TdxHost("129.204.230.128"),
        TdxHost("116.205.163.254"),
        TdxHost("110.41.2.72"),
        TdxHost("159.75.29.111"),
        TdxHost("43.139.95.83"),
        TdxHost("175.178.128.227"),
        TdxHost("110.41.147.114"),
        TdxHost("124.71.9.153"),
        TdxHost("81.71.32.47"),
        TdxHost("43.139.18.171"),
        TdxHost("119.97.185.59"),
        TdxHost("123.60.70.228"),
    )
}

/**
 * 运行期统计。汇报里的"成功率/切换耗时"全部取自这里，避免事后凭感觉描述。
 *
 * 2026-12-22（R10-B r10-03）：字段对外仍是 `var Long`（探针与诊断都在读它，不改签名），
 * 但内部换成 `AtomicLong` 落地——连接池化后多个会话会同时 ++，非原子的 `var` 会丢计数。
 * 计数器只增不减，读取口径（`snapshot()` 的字符串格式）与以前逐字一致。
 */
class TdxStats {
    private val cRequests = AtomicLong()
    private val cFailures = AtomicLong()
    private val cRetries = AtomicLong()
    private val cFailovers = AtomicLong()
    private val cConnects = AtomicLong()
    private val cHandshakes = AtomicLong()
    private val cHeartbeats = AtomicLong()
    private val cBytesIn = AtomicLong()

    var requests: Long
        get() = cRequests.get()
        set(value) { cRequests.set(value) }
    var failures: Long
        get() = cFailures.get()
        set(value) { cFailures.set(value) }
    var retries: Long
        get() = cRetries.get()
        set(value) { cRetries.set(value) }
    var failovers: Long
        get() = cFailovers.get()
        set(value) { cFailovers.set(value) }
    var connects: Long
        get() = cConnects.get()
        set(value) { cConnects.set(value) }
    var handshakes: Long
        get() = cHandshakes.get()
        set(value) { cHandshakes.set(value) }
    var heartbeats: Long
        get() = cHeartbeats.get()
        set(value) { cHeartbeats.set(value) }
    var bytesIn: Long
        get() = cBytesIn.get()
        set(value) { cBytesIn.set(value) }

    internal fun incRequests() { cRequests.incrementAndGet() }
    internal fun incFailures() { cFailures.incrementAndGet() }
    internal fun incRetries() { cRetries.incrementAndGet() }
    internal fun incFailovers() { cFailovers.incrementAndGet() }
    internal fun incConnects() { cConnects.incrementAndGet() }
    internal fun incHandshakes() { cHandshakes.incrementAndGet() }
    internal fun incHeartbeats() { cHeartbeats.incrementAndGet() }
    internal fun addBytesIn(n: Long) { if (n > 0) cBytesIn.addAndGet(n) }

    var lastConnectMs: Long = 0

    /** 最近一次从"发现故障"到"在新服务器上握手完成"的耗时。 */
    @Volatile
    var lastFailoverMs: Long = 0

    fun snapshot(): String =
        "req=${requests} fail=${failures} retry=${retries} failover=${failovers} " +
            "conn=${connects} hs=${handshakes} hb=${heartbeats} in=${bytesIn}B"
}

/**
 * 通达信 7709 协议客户端。
 *
 * 设计要点（每条都是为了线上稳定，不是"看起来工程化"）：
 * - **一问一答 + 连接池（2026-12-22 改）**：TDX 服务器是"一问一答"，**一个 socket 同时只能跑一条
 *   请求-响应**（共享 socket 必然串包）。改前的做法是"整个实例一把全局锁 → 全局串行"，
 *   代价是**所有调用方互相排队**：R10-B 实测 40s 内 59 条 `Long monitor contention`，
 *   单次等待最高 **1.066s**，8 个扫描 worker 的有效并发因此只有 1。
 *   现在改为**每会话一条独立连接**（`Session`，各自一套 socket/msgId/握手状态），
 *   由 [maxConcurrency] 个许可限流：协议语义（一次一问一答、msg_id 认领、心跳、故障切换、重试）
 *   全部不变，只是把"1 条连接"变成"最多 N 条连接"。默认 4（与 `NetPrefs.parallelLimit` 同档），
 *   可用 `TdxClient(..., maxConcurrency = 1)` 退回旧行为（探针对拍时用）。
 * - **心跳**：TDX 服务端对空闲连接有回收（实测 30~60s 无流量被断），
 *   所以每次请求前若距上次 I/O 超过 [heartbeatIdleMs] 就先发 0x0004，避免"下一个请求莫名超时"。
 * - **故障切换**：连接/读超时/帧损坏都算故障 → 关连接、换下一台、重连并重新握手，整个请求重试一次。
 *   切到哪台是**实例级**偏好（`hostIndex`）：一个会话发现故障换台后，其它会话下一次连接也跟着走。
 * - **不动点校验**：读响应时按 msg_id+msg_type 认领，对不上的帧（服务器主动推送）丢弃并记日志，
 *   否则一旦有推送帧插进来，后续所有请求都会错位一帧。
 */
class TdxClient(
    private val hosts: List<TdxHost> = TdxServers.DEFAULT,
    private val timeoutMs: Int = 3000,
    private val heartbeatIdleMs: Long = 15_000,
    private val log: (String) -> Unit = {},

    private val maxConcurrency: Int = 1,
) : AutoCloseable {

    /**
     * 一条物理连接的全部可变状态。**每个会话独占**——这就是"不串包"的保证：
     * 同一个 socket 上的 msg_id / 握手标志 / 最后 I/O 时刻，只有持有它的那条请求能看见。
     */
    private class Session {
        var socket: Socket? = null
        var input: InputStream? = null
        var output: OutputStream? = null
        var msgId = 1
        var handshaken = false
        var lastIoAt = 0L
    }

    /** 空闲会话池（谁拿到谁用，`poll/offer` 都无锁）。 */
    private val free = ConcurrentLinkedQueue<Session>()

    /** 所有已创建会话（`reset`/`close` 要逐个关）。 */
    private val sessions = ConcurrentLinkedQueue<Session>()

    /** 并发许可；拿到许可才有资格取/建会话。 */
    private val permits = Semaphore(maxConcurrency.coerceAtLeast(1))

    /** 当前首选服务器（故障切换后所有会话都往这里走）。 */
    @Volatile
    private var hostIndex = 0

    val stats = TdxStats()

    /** 当前实际在用的服务器（故障切换后会变），UI/诊断用。 */
    val currentHost: TdxHost? get() = hosts.getOrNull(hostIndex)

    /** 本实例的并发上限（诊断/探针用）。 */
    fun concurrency(): Int = maxConcurrency

    /** 强制下次请求重新连接（例如收到"数据不对"的怀疑时）。 */
    fun reset() {
        sessions.forEach { s -> synchronized(s) { closeQuietly(s) } }
        hostIndex = 0
    }

    /**
     * 发一条命令并解析响应。decoder 拿到的是**已解压**的 payload。
     *
     * 重试策略：首次失败 → 切换服务器 → 再试一次；第二次仍失败就把异常抛给上层（不吞）。
     * 为什么不再多试：3s 超时 × 多台 × 多轮会让一次 UI 刷新拖到十几秒，
     * 个股页宁可显示"连接失败"也不要卡住。
     */
    fun <T> request(command: Int, body: ByteArray, decoder: (ByteArray) -> T): T =
        requestImpl(command, body, null, decoder)

    /** 仅建库：每页只尝试一次，由外层共享退避后重试，避免传输层绕过发包预算。 */
    internal fun historyPage(body: ByteArray, beforeSend: () -> Unit): ByteArray =
        requestImpl(TdxCommand.KLINES, body, beforeSend) { it }

    private fun <T> requestImpl(command: Int, body: ByteArray, beforeSend: (() -> Unit)?, decoder: (ByteArray) -> T): T {
        try {
            permits.acquire()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("等待 TDX 连接被中断")
        }
        val session = free.poll() ?: Session().also { sessions.offer(it) }
        try {
            // 会话已被本线程独占，这把锁只防 `reset()` 在别人手里把它关掉时的重入
            return synchronized(session) {
                stats.incRequests()
                var lastError: Exception? = null
                for (attempt in 0..1) {
                    try {
                        return@synchronized execute(session, command, body, beforeSend, decoder)
                    } catch (e: IOException) {
                        lastError = e
                        stats.incFailures()
                        log?.invoke("TDX 请求失败(0x%04x) 第${attempt + 1}次: ${e.message}".format(command))
                        if (RuntimeLog.enabled) RuntimeLog.warn("TDX", "I/O 失败 ${apiName(command)} 第${attempt + 1}次: ${e.message}")
                        if (beforeSend != null) throw failHistoryPage(session, e)
                        handleFailure(session, "IO 异常")
                    } catch (e: TdxProtocolException) {
                        // 协议错误也按"这台服务器不可信"处理：换一台重试一次，仍失败就上抛
                        lastError = e
                        stats.incFailures()
                        log?.invoke("TDX 协议错误(0x%04x) 第${attempt + 1}次: ${e.message}".format(command))
                        if (RuntimeLog.enabled) RuntimeLog.warn("TDX", "协议错误 ${apiName(command)}: ${e.message}")
                        if (beforeSend != null) throw failHistoryPage(session, e)
                        handleFailure(session, "协议错误")
                    }
                    if (attempt == 0) stats.incRetries()
                }
                throw lastError ?: IOException("未知错误")
            }
        } finally {
            free.offer(session)
            permits.release()
        }
    }

    private fun failHistoryPage(session: Session, failure: Exception): Exception {
        closeQuietly(session)
        if (hosts.size > 1) {
            hostIndex = (hostIndex + 1) % hosts.size
            stats.incFailovers()
        }
        return failure
    }

    private fun <T> execute(session: Session, command: Int, body: ByteArray, beforeSend: (() -> Unit)?, decoder: (ByteArray) -> T): T {

        val t0 = System.nanoTime()
        ensureConnected(session, singleHost = beforeSend != null)
        // 半死连接（对端已回收但本地 socket 还没报错）会表现为"握手状态丢失"，这里补一次
        if (!session.handshaken) handshake(session)
        val id = nextMsgId(session)
        val frame = TdxWire.buildRequest(id, command, body)
        val out = session.output ?: throw IOException("socket 未连接")
        beforeSend?.invoke()
        out.write(frame)
        out.flush()
        val payload = readPayload(session, id, command)
        session.lastIoAt = System.currentTimeMillis()
        val result = decoder(payload)
        // 埋点的**唯一出口**：所有 TDX 请求都从这里出去，所以这里记一条就等于全记上了。
        // 关闭日志时连字符串都不拼（`if (enabled)` 在外层），保证零分配。
        if (RuntimeLog.enabled) {
            val ms = (System.nanoTime() - t0) / 1_000_000
            RuntimeLog.event(
                kind = RuntimeLog.Kind.TDX,
                api = apiName(command),
                detail = "req=${body.size}B resp=${payload.size}B host=${currentHost?.host ?: "?"}",
                ms = ms,
                bytes = payload.size + frame.size,
                ok = true,
            )
        }
        return result
    }


    private fun apiName(command: Int): String = when (command) {
        TdxCommand.HANDSHAKE -> "handshake"
        TdxCommand.HEARTBEAT -> "heartbeat"
        TdxCommand.SECURITY_COUNT -> "security_count"
        TdxCommand.SECURITY_LIST -> "security_list"
        TdxCommand.LEGACY_QUOTES -> "legacy_quotes"
        TdxCommand.EXPLICIT_QUOTES -> "explicit_quotes"
        TdxCommand.REFRESH_QUOTES -> "refresh_quotes"
        TdxCommand.TODAY_INTRADAY -> "today_intraday"
        TdxCommand.HISTORICAL_INTRADAY -> "historical_intraday"
        TdxCommand.KLINES -> "klines"
        TdxCommand.TODAY_TRADES -> "today_trades"
        TdxCommand.FINANCE_INFO -> "finance_info"
        TdxCommand.AUCTION_PROCESS -> "auction_process"
        else -> "0x%04X".format(command)
    }

    private fun nextMsgId(session: Session): Int {
        val id = session.msgId
        session.msgId = if (session.msgId >= Int.MAX_VALUE) 1 else session.msgId + 1
        return id
    }

    /**
     * 建立连接 + 握手（如果还没握手）。
     * 连接超时与读超时统一用 [timeoutMs]：局域网外的公网服务器实测 connect 30~120ms，3s 足够判死。
     */
    private fun ensureConnected(session: Session, singleHost: Boolean = false) {
        val s = session.socket
        if (s?.isConnected == true && s?.isClosed == false) {
            // 空闲太久先心跳，避免服务端已回收连接而我们不知道
            if (System.currentTimeMillis() - session.lastIoAt > heartbeatIdleMs) sendHeartbeat(session)
            return
        }
        closeQuietly(session)
        var lastError: Exception? = null
        // 从当前索引起，最多绕一圈尝试所有服务器
        for (offset in if (singleHost) 0..0 else hosts.indices) {
            val idx = (hostIndex + offset) % hosts.size
            val host = hosts[idx]
            val switchStart = System.currentTimeMillis()
            try {
                val sock = Socket()
                session.socket = sock // connect 失败时也由 closeQuietly 回收
                sock.tcpNoDelay = true // 行情报文小，关掉 Nagle 能把往返再压几毫秒
                sock.soTimeout = timeoutMs
                val t0 = System.nanoTime()
                sock.connect(InetSocketAddress(host.host, host.port), timeoutMs)
                val ms = (System.nanoTime() - t0) / 1_000_000
                session.input = sock.getInputStream()
                session.output = sock.getOutputStream()
                session.msgId = 1
                hostIndex = idx
                stats.incConnects()
                stats.lastConnectMs = ms
                session.handshaken = false
                session.lastIoAt = System.currentTimeMillis()
                handshake(session)
                log?.invoke("TDX 已连接 $host 握手完成 ${ms}ms")
                return
            } catch (e: IOException) {
                lastError = e
                closeQuietly(session)
                // 只要还有下一台可试，这就是一次真实的"切换"，耗时从发现故障算到换手结束
                if (!singleHost && offset < hosts.size - 1) {
                    stats.incFailovers()
                    stats.lastFailoverMs = System.currentTimeMillis() - switchStart
                }
                log?.invoke("TDX 连接 $host 失败: ${e.message}")
            } catch (e: TdxProtocolException) {
                lastError = e
                closeQuietly(session)
                if (!singleHost && offset < hosts.size - 1) {
                    stats.incFailovers()
                    stats.lastFailoverMs = System.currentTimeMillis() - switchStart
                }
                log?.invoke("TDX 握手 $host 失败: ${e.message}")
            }
        }
        // 带上 cause：上层（TdxProbe.classify / DayPolicy）要能从异常链里分出
        // "连接被拒"和"超时"，只剩一句中文文案就只能瞎猜。
        throw IOException("所有 TDX 服务器均不可用，最后错误: ${lastError?.message}", lastError)
    }

    /** 握手 0x000D，body=0x01；响应 payload 里是时间与服务器名，不解析但必须收到。 */
    private fun handshake(session: Session) {
        val id = nextMsgId(session)
        val out = session.output ?: throw IOException("socket 未连接")
        out.write(TdxWire.buildRequest(id, TdxCommand.HANDSHAKE, TdxBodies.handshake()))
        out.flush()
        val payload = readPayload(session, id, TdxCommand.HANDSHAKE)
        if (payload.size < 40) {
            // 正常应 ≥189 字节；短到这个程度基本是错帧，宁可换服务器
            throw TdxProtocolException("握手响应过短: ${payload.size} 字节")
        }
        session.handshaken = true
        stats.incHandshakes()
    }

    /** 心跳失败不抛给业务：它只是保活手段，真正的失败会在紧接着的业务请求上体现。 */
    private fun sendHeartbeat(session: Session) {
        try {
            val id = nextMsgId(session)
            val out = session.output ?: return
            out.write(TdxWire.buildRequest(id, TdxCommand.HEARTBEAT, TdxBodies.heartbeat()))
            out.flush()
            readPayload(session, id, TdxCommand.HEARTBEAT)
            stats.incHeartbeats()
            session.lastIoAt = System.currentTimeMillis()
        } catch (e: IOException) {
            log?.invoke("TDX 心跳失败(将重连): ${e.message}")
            closeQuietly(session)
        } catch (e: TdxProtocolException) {
            log?.invoke("TDX 心跳协议错误(将重连): ${e.message}")
            closeQuietly(session)
        }
    }

    /**
     * 读一帧完整响应，只接受 msg_id/msg_type 都对得上的那一帧。
     *
     * 帧布局：4 字节前缀 B1 CB 74 00 + 12 字节头
     *   control(1) msg_id(u32) reserved(1) msg_type(u16) zip_length(u16) length(u16)
     * + zip_length 字节 payload（zip_length != length 时是 zlib 压缩的）。
     */
    private fun readPayload(session: Session, expectedId: Int, expectedType: Int): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        var discarded = 0
        while (true) {
            alignToPrefix(session, deadline)
            val header = readFully(session, 12, deadline)
            val id = TdxWire.leU32(header, 1).toInt()
            val type = TdxWire.leU16(header, 6)
            val zipLen = TdxWire.leU16(header, 8)
            val len = TdxWire.leU16(header, 10)
            if (len == 0 && zipLen == 0 && type == 0) {
                throw TdxProtocolException("响应头全零，连接可能已错位")
            }
            val body = if (zipLen > 0) readFully(session, zipLen, deadline) else ByteArray(0)
            stats.addBytesIn((12 + body.size).toLong())
            val data = if (zipLen != len) TdxWire.inflate(body, len) else body
            if (id == expectedId && type == expectedType) return data
            // 对不上的帧是服务端主动推送（异动/权息），记录下来丢掉，继续等自己那一帧
            discarded++
            log?.invoke("TDX 丢弃无关帧 msg_id=$id type=0x%04x len=${data.size}".format(type))
            if (discarded > 8) throw TdxProtocolException("连续丢弃 $discarded 个无关帧，判定连接错位")
        }
    }

    /** 滑窗对齐到响应前缀，最多容忍 64 字节垃圾（服务端在错位后偶尔吐几个杂字节）。 */
    private fun alignToPrefix(session: Session, deadline: Long) {
        val window = ByteArray(4)
        var filled = 0
        var scanned = 0
        while (true) {
            val one = readFully(session, 1, deadline)
            window[0] = window[1]
            window[1] = window[2]
            window[2] = window[3]
            window[3] = one[0]
            filled++
            if (filled >= 4 && window.contentEquals(TdxWire.RESPONSE_PREFIX)) return
            scanned++
            if (scanned > 64) throw TdxProtocolException("找不到响应前缀，连接不可用")
        }
    }

    private fun readFully(session: Session, n: Int, deadline: Long): ByteArray {
        val ins = session.input ?: throw IOException("socket 未连接")
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            if (System.currentTimeMillis() > deadline) throw SocketTimeoutException("读响应超时(${timeoutMs}ms)")
            val r = ins.read(buf, read, n - read)
            if (r < 0) throw IOException("对端关闭连接")
            read += r
        }
        return buf
    }

    /** 故障处理：断开 + 换下一台。同时统计"发现故障到可用"的耗时，汇报里的切换数字来自这里。 */
    private fun handleFailure(session: Session, reason: String) {
        val t0 = System.nanoTime()
        closeQuietly(session)
        if (hosts.size > 1) {
            hostIndex = (hostIndex + 1) % hosts.size
            stats.incFailovers()
        }
        try {
            ensureConnected(session)
            stats.lastFailoverMs = (System.nanoTime() - t0) / 1_000_000
            log?.invoke("TDX $reason → 切换到 ${currentHost}，耗时 ${stats.lastFailoverMs}ms")
            if (RuntimeLog.enabled) {
                RuntimeLog.warn("TDX", "$reason → 切换服务器 ${currentHost?.host}:${currentHost?.port}，${stats.lastFailoverMs}ms")
            }
        } catch (e: IOException) {
            stats.lastFailoverMs = (System.nanoTime() - t0) / 1_000_000
            log?.invoke("TDX $reason → 切换失败: ${e.message}")
            throw e
        }
    }

    private fun closeQuietly(session: Session) {
        try {
            session.socket?.close()
        } catch (e: IOException) {
            // 关闭失败没有补救动作，只记录（封闭 socket 关不掉不影响后续重建）
            log?.invoke("关闭 socket 出错: ${e.message}")
        }
        session.socket = null
        session.input = null
        session.output = null
        session.handshaken = false
    }

    override fun close() = reset()
}
