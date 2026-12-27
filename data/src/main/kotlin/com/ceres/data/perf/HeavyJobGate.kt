package com.ceres.data.perf

import com.ceres.data.diag.RuntimeLog
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay


object HeavyJobGate {


    const val QUANT_WAIT_MS = 5_000L

    @Volatile private var holder: String? = null
    @Volatile private var since: Long = 0L
    private val parallelNoted = AtomicReference<Boolean>(false)

    /** 当前占用者（null = 空闲）。诊断/探针用。 */
    fun current(): String? = holder

    /** 是否两侧正在并行（诊断用；一旦并行过就置 true，直到下次 [release]）。 */
    fun parallel(): Boolean = parallelNoted.get() == true

    fun reset() {
        holder = null
        since = 0L
        parallelNoted.set(false)
    }

    /**
     * 申请闸门。
     *
     * @param owner 任务名（`localdb` / `quant`），只用于日志与诊断
     * @param maxWaitMs 最多等多久；[NEVER_WAIT] = 不等待（本地库用这个）
     * @return true = 拿到闸门（调用方必须在 finally 里 [release]）；false = 等到点后**照跑**（并行）
     *
     * 语义上 false 不是失败：调用方应当继续执行，只是要接受"与别人并行"更慢。
     */
    suspend fun acquire(owner: String, maxWaitMs: Long = QUANT_WAIT_MS): Boolean {
        if (holder == null) {
            holder = owner
            since = System.currentTimeMillis()
            return true
        }
        if (maxWaitMs <= 0L) {
            // 不等待的调用方（本地库）：直接并行跑，并且保持"原占用者"不变（先到先得）。
            parallelNoted.set(true)
            RuntimeLog.warn("HeavyJob", "$owner 与 ${holder} 并行（$owner 不等闸门）")
            return false
        }
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (holder != null && System.currentTimeMillis() < deadline) {
            delay(100)
        }
        val got = holder == null
        if (got) {
            holder = owner
            since = System.currentTimeMillis()
        } else {
            parallelNoted.set(true)
            RuntimeLog.warn("HeavyJob", "$owner 等了 ${maxWaitMs}ms 仍未空（占用者 ${holder}），改为并行")
        }
        return got
    }

    /** 释放闸门（只有持有者该调；非持有者调用是 no-op）。 */
    fun release(owner: String) {
        if (holder == owner) {
            holder = null
            since = 0L
            parallelNoted.set(false)
        }
        // 非持有者（并行方）不改变 holder：否则会把"还没跑完的本地库"的闸门误放开。
    }

    /** 诊断一句话（进 `RuntimeLog.attach` 的报告里）。 */
    fun state(): String {
        val h = holder ?: return "重型任务闸门：空闲"
        val age = (System.currentTimeMillis() - since) / 1000
        return "重型任务闸门：占用者 $h · ${age}s" + if (parallel()) " · 曾与另一方并行" else ""
    }
}
