package com.ceres.data.tdx

import com.ceres.data.diag.RuntimeLog
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong


object TdxCircuit {

    /** 连续多少次"源本身坏了"才熔断。 */
    const val FAILURES_TO_TRIP = 3

    /**
     * 熔断时长：60 秒（2026-12-23 拍板：5 分钟 → 60s）。
     * 原值让"网络闪断 3 次"把量化页硬挂 5 分钟；缩短后即使误判也只损失 1 分钟，
     * 到点后由 [enter] 放一个半开探测出去，源真坏了会立刻再把窗口延回来。
     */
    const val COOLDOWN_MS = 60_000L

    /**
     * 半开探测名额的租期：认领后这个请求超时/卡死也不能永久占着名额，
     * 超过租期允许下一个请求重新认领（要盖住 screenEx 的 25s 硬超时）。
     */
    const val PROBE_STALE_MS = 30_000L

    private val failures = AtomicInteger(0)
    private val openUntil = AtomicLong(0L)

    /** 半开探测的认领时刻（0 = 没人认领）。用时间戳而不是布尔：租期到期自动作废。 */
    private val probeClaimedAt = AtomicLong(0L)

    /** 最近一次被判为"算失败"的原因，给设置页/日志看，别只留一个数字。 */
    @Volatile
    var lastFailure: String? = null
        private set

    /** 最近一次被**忽略**（不算失败）的原因，同样要留痕 —— 否则"为什么没熔断"也查不出来。 */
    @Volatile
    var lastIgnored: String? = null
        private set

    /**
     * 「现在还能不能发 TDX 请求」：
     * - 冷却中（now < openUntil）→ true（拦住）；
     * - 冷却到期后的半开阶段：有人认领了探测（[enter]）且未超租期 → true（别的人让路）；
     * - 未熔断 / 到期无人认领 → false（放行）。
     */
    fun isOpen(now: Long = System.currentTimeMillis()): Boolean {
        val until = openUntil.get()
        if (until == 0L) return false
        if (now < until) return true
        val at = probeClaimedAt.get()
        return at != 0L && now - at < PROBE_STALE_MS
    }

    /**
     * 认领"要发一次 TDX 请求"的资格（**只在真正发请求前调**，不要在算文案/可用性里调）。
     *
     * - 未熔断（openUntil==0）→ true，正常放行；
     * - 冷却中 → false；
     * - 冷却到期（半开）→ CAS 抢唯一探测名额，抢到 true、抢不到 false（调用方走备用腿）。
     */
    fun enter(now: Long = System.currentTimeMillis()): Boolean {
        val until = openUntil.get()
        if (until == 0L) return true
        if (now < until) return false
        val at = probeClaimedAt.get()
        if (at != 0L && now - at < PROBE_STALE_MS) return false
        return probeClaimedAt.compareAndSet(at, now)
    }

    /** 冷却剩余毫秒（0 = 没熔断）。 */
    fun remainingMs(now: Long = System.currentTimeMillis()): Long = (openUntil.get() - now).coerceAtLeast(0L)

    fun consecutiveFailures(): Int = failures.get()

    /**
     * 记一次成败。返回**这次是否被计为失败**（探针用它断言"三种非失败 reason 不计"）。
     *
     * [message] 是上层拿到的失败文案：TDX 自己的 `Result.Err` 文案，或闸门给的"结果无效：…"。
     */
    fun note(ok: Boolean, message: String? = null, now: Long = System.currentTimeMillis()): Boolean {
        if (ok) {
            // 成功必须**同时**复位熔断窗口（R4 B-15）：以前只清 failures，
            // `openUntil` 还留着 → 一次成功后仍然"熔断中"，要等窗口自然过期才恢复。
            // 半开探测成功也走这里：名额一起清掉，立即全开。
            failures.set(0)
            openUntil.set(0L)
            probeClaimedAt.set(0L)
            return false
        }
        if (!countsAsFailure(message)) {
            lastIgnored = message ?: "（无文案）"
            // 半开探测拿到的是"不算失败"的结果（如盘前无数据）：释放名额，让下一次请求再探，
            // 否则名额会白占到租期结束。
            probeClaimedAt.set(0L)
            if (RuntimeLog.enabled) {
                RuntimeLog.event(
                    kind = RuntimeLog.Kind.TDX,
                    api = "circuit-skip",
                    detail = lastIgnored ?: "",
                    ms = 0,
                    ok = true,
                )
            }
            return false
        }
        lastFailure = message ?: "（无文案）"
        val until = openUntil.get()
        if (until > 0L) {
            if (now < until) {
                // 冷却窗口还没结束（例如旁路的量化腿发的失败）：不累加、不延长窗口。
                return true
            }
            // 半开探测失败 → 立刻再延一个冷却窗（不要求再凑 3 次）。
            openUntil.set(now + COOLDOWN_MS)
            failures.set(0)
            probeClaimedAt.set(0L)
            RuntimeLog.warn(
                "TDX",
                "半开探测失败（${lastFailure}），熔断再延 ${COOLDOWN_MS / 1000} 秒",
            )
            return true
        }
        val n = failures.incrementAndGet()
        if (n >= FAILURES_TO_TRIP) {
            openUntil.set(now + COOLDOWN_MS)
            failures.set(0)
            probeClaimedAt.set(0L)
            RuntimeLog.warn(
                "TDX",
                "熔断 ${COOLDOWN_MS / 1000} 秒：连续 $n 次源侧失败（${lastFailure}），期间全部走 HTTP；到期后半开探测一次",
            )
        }
        return true
    }

    /**
     * 这条失败文案算不算"源本身坏了"。
     *
     * 用文案判断是因为所有 `Result.Err` 到 `HybridRepository` 时只剩字符串（`TdxUnavailableException`
     * 的 reason 在 `TdxRepository.ioCall` 里已经折叠成中文前缀）。文案是我这边定的，改文案必须同步这里，
     * 所以两个常量列表放在同一个文件里，且 [TdxRepository] 的文案由 [messagesFor] 统一生成。
     */
    fun countsAsFailure(message: String?): Boolean {
        val m = message ?: return true
        if (m.isEmpty()) return true
        if (m.startsWith("结果无效")) return false
        if (m.contains("返回空结果")) return false
        for (k in IGNORED_KEYS) if (m.contains(k)) return false
        return true
    }

    /**
     * [TdxUnavailableReason.NO_SESSION_DATA] 的统一前缀 —— **全仓唯一一份字符串**。
     *
     * 为什么单独暴露：`TdxRepository.ioCall` 要在"抛点自己写了文案"的情况下补前缀，而
     * [messageFor] 只能在全新文案上生成。两处各写一遍迟早会漂，所以由这里出。
     */
    const val NO_SESSION_PREFIX = "tdx 盘前暂无数据："

    /**
     * "不是源的问题"的中文文案前缀（与 `TdxRepository.requireKnown` / [messageFor] 一一对应）。
     *
     * **这张表必须覆盖所有 `NO_SESSION_DATA` 的抛点**（2026-12-03 真机事故）：
     * 盘前（09:15 前）TDX 逐笔 0 笔，`capital()` / `flowSnapshot()` 抛的是
     * 「今天还没有成交（TDX 逐笔 0 笔，09:15 集合竞价后再来）」，它**不带**
     * [NO_SESSION_PREFIX]，于是被当成源侧失败，连打 3 次熔断 5 分钟；熔断后
     * `HybridRepository.deltaTry` 的第④步直接 `return null` → 当天日志里
     * 「已熔断（剩余 276s）」和「增量刷新 608 次全量 / 0 次增量」是同一个 bug 的两面。
     *
     * 兜底是两道、不是一道：`TdxRepository.ioCall` 已按 **reason** 补前缀（新抛点忘写文案
     * 也不会漏判），这里再列一遍裸文案，挡住"前缀被改措辞"这种更隐蔽的漂移。
     */
    private val IGNORED_KEYS = listOf(
        "代码表加载中",
        "代码表无此标的",
        "不支持该市场",
        "快照无有效数据",
        // 盘前（09:15 前）快照整批为 0：源好好的，是我们来得太早。算进熔断会让"每天早上第一次
        // 打开 App"必然把 TDX 停 5 分钟，正好和开盘最需要实时数据的时段撞上。
        "盘前暂无数据",
        "盘前暂无成交数据",
        // 下面三条是 NO_SESSION_DATA 的**其它**抛点文案（盘前/停牌时合法出现）：
        "今天还没有成交",   // capital() / flowSnapshot()：逐笔 0 笔
        "分时无数据",       // trends()：今段空且历史段也空
        "统计指数",         // statBreadth()：880005 没回数据
        // 半开探测名额被别的请求抢走：是我们自己的排队不是源故障（TdxCircuit.enter 返回 false 时用）
        "半开探测",
    )

    /** 给 [TdxUnavailableReason] 生成统一文案；`TdxRepository` 与探针都从这里取，避免两处不一致。 */
    fun messageFor(reason: TdxUnavailableReason, desc: String): String = when (reason) {
        TdxUnavailableReason.TABLE_LOADING -> "tdx 代码表加载中：$desc"
        TdxUnavailableReason.NOT_IN_TABLE -> "tdx 代码表无此标的：$desc"
        TdxUnavailableReason.MARKET_UNSUPPORTED -> "tdx 不支持该市场：$desc"
        TdxUnavailableReason.NO_SESSION_DATA -> "$NO_SESSION_PREFIX$desc"
    }

    fun reset() {
        failures.set(0)
        openUntil.set(0L)
        probeClaimedAt.set(0L)
        lastFailure = null
        lastIgnored = null
    }

    fun summary(): String {
        val now = System.currentTimeMillis()
        val until = openUntil.get()
        return when {
            now < until -> "已熔断（剩余 ${(until - now) / 1000}s，最后失败：${lastFailure ?: "-"}）"
            until > 0L -> "半开探测中（冷却已到，等首个探测结果；最后失败：${lastFailure ?: "-"}）"
            else -> "未熔断（连续失败 ${failures.get()}/$FAILURES_TO_TRIP）"
        }
    }
}
