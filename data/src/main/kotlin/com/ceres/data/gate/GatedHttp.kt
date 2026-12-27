package com.ceres.data.gate

import com.ceres.data.Result
import com.ceres.data.axdata.NetGate
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.perf.IOAudit
import com.ceres.data.perf.Pools
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream


object GatedHttp {

    /** 移动端 UA：东财对陌生 UA 直接 RST；新浪对无 UA 的请求也更容易 403（实测）。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** 重试次数上限：spec 里写了 3 也最多再试 2 次 —— 一个腿等 4 轮就不叫"降级到下一腿"了。 */
    private const val MAX_ATTEMPTS = 3


    suspend fun get(
        url: String,
        spec: SourceSpec,
        cls: SourceScheduler.EndpointClass = SourceScheduler.EndpointClass.OTHER,
        referer: String? = null,
        charset: java.nio.charset.Charset = Charsets.UTF_8,
        timeoutMs: Int = 0,
        interactive: Boolean = true,
        cost: Int = 1,
        headers: Map<String, String> = emptyMap(),
    ): Result<String> = gated(spec, cls, interactive, cost) {
        rawGet(url, referer, charset, timeoutMs, headers)
    }

    /**
     * 只借闸门：`block` 自己发请求、自己给 [Result]。
     *
     * 记账规则：
     * - 令牌拿不到 → 记 `Refusals`（带人话原因）+ `refused`，返回 `Err`，**不**报 fail；
     * - `block` 返回 `Err` → 按 `spec.retries` 退避重试，最后 `report(ok=false)`；
     * - `block` 返回 `Ok` → `report(ok=true)`（会清冷却与连续失败计数）。
     */
    suspend fun gated(
        spec: SourceSpec,
        cls: SourceScheduler.EndpointClass = SourceScheduler.EndpointClass.OTHER,
        interactive: Boolean = true,
        cost: Int = 1,
        block: suspend () -> Result<String>,
    ): Result<String> {
        val who = if (cls == SourceScheduler.EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}"
        val attempts = (1 + spec.retries.coerceAtLeast(0)).coerceAtMost(MAX_ATTEMPTS)
        var lastErr = "未发出（$who）"
        for (attempt in 0 until attempts) {
            val d = SourceScheduler.tryAcquire(
                spec, cls,
                interactive = interactive,

                maxWaitMs = if (interactive) SourceScheduler.INTERACTIVE_MAX_WAIT_MS else 0L,
                cost = cost,
            )
            if (!d.allowed) {
                val reason = d.reason ?: "限速拒发"
                Refusals.note(spec.id, reason, d.waitMs, if (interactive) "interactive" else "background")
                RuntimeLog.warn("gate", "$who 未发出：$reason")
                // 被自己拒发**不是**源失败：不 report，避免自咬冷却
                return Result.Err("$who 被自身限速，未发出（$reason）")
            }
            val t0 = System.currentTimeMillis()
            // 同源并发闸：suspend 版（`withSource`）配合挂起 lambda，别用阻塞版——
            // 阻塞版收的是 `() -> T`，挂起 lambda 传不进去（编译期就报 "suspension functions can only…"）。
            val out: Result<String> = try {
                withContext(Pools.net) {
                    ConcurrencyGate.withSource(spec.id) { block() }
                }
            } catch (t: Throwable) {
                // R4 B-08：取消（页面切走/`withTimeout`）或 `block` 抛异常时走不到下面的 `report`，
                // 在飞名额必须在这里显式还回去，否则 60s 内该源一律"并发已满"拒发。
                SourceScheduler.releaseGrant(spec)
                throw t
            }
            val ms = System.currentTimeMillis() - t0
            when (out) {
                is Result.Ok -> {
                    // `dataset` 取当前请求正在服务的数据集（`HybridRepository.run()` 逐次设置）：
                    // 展示层要按 (源, 数据集) 分开计数，否则 tdx 给自选和板块成分股共用一个桶。
                    SourceScheduler.report(spec, cls, true, ms, "ok", dataset = dsKey())
                    return out
                }
                is Result.Err -> {
                    lastErr = out.message
                    // **一次逻辑请求只记一次账**（R4 B-01）：以前每次尝试都 `report(false)`，
                    // 于是"一次 3 次重试的请求"直接凑满 `COOLDOWN_AFTER=3` —— 源没坏，是记账把自己
                    // 冷却掉了（冷却期间又被拒发，拒发又记一次失败，自咬）。
                    // 现在的口径：中间尝试失败**不报**（它不是"源不可用"的证据，只是"这次没成"），
                    // 只有**放弃**的那一刻才报一次 fail：不可重试（断连/状态码不在 retryStatuses）、
                    // 或者已经用完所有尝试。
                    if (spec.failFastOnDisconnect && looksDisconnected(out.message)) {
                        // push2 系：断连即判死，重试只会把冷却拖长（akshare `Push2RateLimitError` 同款）
                        SourceScheduler.report(spec, cls, false, ms, out.message, dataset = dsKey())
                        return out
                    }
                    val code = statusOf(out.message)
                    if (code != null && code !in spec.retryStatuses) {
                        SourceScheduler.report(spec, cls, false, ms, out.message, dataset = dsKey())
                        return out
                    }
                    if (attempt == attempts - 1) {
                        // 最后一次尝试仍失败 = 这条腿这次真的没成 → 记一次失败（冷却/健康按这一次算）
                        SourceScheduler.report(spec, cls, false, ms, out.message, dataset = dsKey())
                    }
                    if (attempt < attempts - 1) {
                        val base = spec.retryBackoffMs.coerceAtLeast(0L)
                        val jitter = (base * spec.jitterRatio * Math.random()).toLong()
                        delay(base * (attempt + 1) + jitter)
                    }
                }
            }
        }
        return Result.Err(lastErr)
    }

    /** 用主机名反查 spec（认不出来就按"无 spec 的保守默认"直发：不限速，但仍在 NetGate 里）。 */
    suspend fun getByHost(
        url: String,
        cls: SourceScheduler.EndpointClass = SourceScheduler.EndpointClass.OTHER,
        referer: String? = null,
        charset: java.nio.charset.Charset = Charsets.UTF_8,
        timeoutMs: Int = 0,
        interactive: Boolean = true,
        cost: Int = 1,
    ): Result<String> {
        val spec = SourceRegistry.forHost(url)
            ?: return withContext(Pools.net) { rawGet(url, referer, charset, timeoutMs, emptyMap()) }
        return get(url, spec, cls, referer, charset, timeoutMs, interactive, cost)
    }

    /**
     * 阻塞版（给"本来就是阻塞 IO、并且由调用方自己循环降级"的腿，如转债池/外盘/资讯正文）。
     *
     * 与 [gated] 的区别：**这里不重试**。理由：这些调用点本身就在"逐腿 for 循环"里，
     * 每一腿由它决定要不要换下一个源；在 `os-net-*` 线程里 `Thread.sleep` 做退避会把 12 个
     * 网络线程占住，反而让别的腿拿不到线程（实测并发闸打满时失败率 57%，见 SourceSpec.maxConcurrency）。
     */
    fun gatedBlocking(
        spec: SourceSpec,
        cls: SourceScheduler.EndpointClass = SourceScheduler.EndpointClass.OTHER,
        interactive: Boolean = true,
        cost: Int = 1,
        block: () -> Result<String>,
    ): Result<String> = gatedBlockingOf(spec, cls, interactive, cost, block)

    /**
     * 泛型版：正文抓取要拿 `(HTML, 最终 URL)` 两个值（30x 目标要回写），套 `Result<String>`
     * 会被迫把二进制/元组降级成字符串再解析回来——那正是"看起来统一、实际丢信息"的写法。
     */
    fun <T> gatedBlockingOf(
        spec: SourceSpec,
        cls: SourceScheduler.EndpointClass = SourceScheduler.EndpointClass.OTHER,
        interactive: Boolean = true,
        cost: Int = 1,
        block: () -> Result<T>,
    ): Result<T> {
        val who = if (cls == SourceScheduler.EndpointClass.OTHER) spec.id else "${spec.id}:${cls.key}"
        val d = SourceScheduler.tryAcquire(
            spec, cls,
            interactive = interactive,
            maxWaitMs = if (interactive) SourceScheduler.INTERACTIVE_MAX_WAIT_MS else 0L,
            cost = cost,
        )
        if (!d.allowed) {
            val reason = d.reason ?: "限速拒发"
            Refusals.note(spec.id, reason, d.waitMs, if (interactive) "interactive" else "background")
            RuntimeLog.warn("gate", "$who 未发出：$reason")
            // **源侧真的限流了（冷却中/已判 DOWN）就把这条腿临时停掉**，别在窗口内一回合一回地撞墙

            // 只停"我们自己的冷却"与"已被判定不可用"两种：它们是**已知的、有时限的**；
            // "同源并发已满"是瞬时排队，不停（否则高并发页面会互相把对方停掉）。
            if (reason.contains("冷却") || reason.contains("down") || reason.contains("DOWN")) {
                SourceGate.tempDisable(spec.id, spec.cooldownMs.coerceAtLeast(5_000L))
            }
            return Result.Err("$who 被自身限速，未发出（$reason）")
        }
        val t0 = System.currentTimeMillis()
        val out: Result<T>? = ConcurrencyGate.withSourceBlocking(
            spec.id,
            maxWaitMs = if (interactive) 400L else 0L,
        ) { IOAudit.track(IOAudit.Kind.HTTP, who) { block() } }
        val ms = System.currentTimeMillis() - t0
        if (out == null) {
            Refusals.note(spec.id, "tier-full", ms, if (interactive) "interactive" else "background")
            return Result.Err("$who 同源并发已满，未发出（maxConcurrency=${spec.maxConcurrency}）")
        }
        when (out) {
            // 阻塞版以前**不带 dataset**，于是转债池/集思录/外盘期货/资讯正文这些腿的请求

            // 这里直接读协程上下文里的数据集键，与 `gated()` 那份保持同一口径。
            is Result.Ok -> SourceScheduler.report(spec, cls, true, ms, "ok", dataset = dsKey())
            is Result.Err -> SourceScheduler.report(spec, cls, false, ms, out.message, dataset = dsKey())
        }
        return out
    }

    // ---------------------------------------------------------------- 原始 IO

    private fun rawGet(
        url: String,
        referer: String?,
        charset: java.nio.charset.Charset,
        timeoutMs: Int,
        headers: Map<String, String>,
    ): Result<String> {
        val tag = "gated:" + url.substringAfter("://").substringBefore('/')
        val t0 = System.nanoTime()
        var bytes = 0
        return try {
            val body = IOAudit.track(IOAudit.Kind.HTTP, tag) {
                NetGate.call(tag) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = if (timeoutMs > 0) timeoutMs else 8_000
                            readTimeout = if (timeoutMs > 0) timeoutMs else 12_000
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", UA)
                            setRequestProperty("Accept", "*/*")
                            setRequestProperty("Accept-Encoding", "gzip")
                            // 每次新建连接：keep-alive 复用会被部分站点判成爬虫（akshare fresh_session 同款）
                            setRequestProperty("Connection", "close")
                            if (referer != null) setRequestProperty("Referer", referer)
                            headers.forEach { (k, v) -> setRequestProperty(k, v) }
                        }
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            return@call "§HTTP $code"
                        }
                        val stream = if (conn.contentEncoding?.contains("gzip", true) == true) {
                            GZIPInputStream(conn.inputStream)
                        } else {
                            conn.inputStream
                        }
                        stream.use { s ->
                            val out = ByteArrayOutputStream(16 * 1024)
                            val buf = ByteArray(8 * 1024)
                            while (true) {
                                val n = s.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                            bytes = out.size()
                            String(out.toByteArray(), charset)
                        }
                    } finally {
                        conn?.disconnect()
                    }
                }
            }
            when {
                body == null -> Result.Err("$tag 无回包（连接被断/超时）")
                body.startsWith("§HTTP ") -> Result.Err("$tag " + body.removePrefix("§"))
                body.isBlank() -> Result.Err("$tag 200 但正文为空")
                else -> Result.Ok(body)
            }
        } catch (t: Throwable) {
            val m = t.message ?: t.toString()
            Result.Err("$tag 网络异常：$m")
        } finally {
            if (RuntimeLog.enabled) {
                RuntimeLog.event(
                    RuntimeLog.Kind.NET, tag, charset.name(),
                    (System.nanoTime() - t0) / 1_000_000, bytes, bytes > 0,
                )
            }
        }
    }

    private fun looksDisconnected(msg: String): Boolean {
        val m = msg.lowercase()
        return m.contains("无回包") || m.contains("reset") || m.contains("unexpected end")
    }

    /** 从 `…HTTP 503…` 里抠状态码：只有状态码能决定"要不要重试"。 */
    private fun statusOf(msg: String): Int? =
        Regex("HTTP\\s+(\\d{3})").find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
}

/** 当前请求的数据集键（`QUOTES`/`BARS`…）；拿不到就 null，表示"只记旧的类别桶"。 */
private fun dsKey(): String? =
    com.ceres.data.gate.SourceScheduler.datasetOf()
