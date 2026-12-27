package com.ceres.data.gate

import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore as JSemaphore


object ConcurrencyGate {

    /** 数据集级并发上限（实测 x4 是甜点，x8 是负收益）。 */
    const val DATASET_PARALLEL = 4

    /** 源的默认并发：串行。少数源由 [SourceSpec.maxConcurrency] 放宽。 */
    const val SOURCE_PARALLEL_DEFAULT = 1

    private val sourceCoroutine = ConcurrentHashMap<String, Semaphore>()
    private val sourceBlocking = ConcurrentHashMap<String, JSemaphore>()
    private val dataset = ConcurrentHashMap<String, Semaphore>()

    /** 「这次没发出去」标记：同 `NetGate.refusedFlag`，被按源并发闸拒发**不算源失败**（R4 B-03）。 */
    private val refusedFlag = ThreadLocal.withInitial { false }

    fun wasRefused(): Boolean = refusedFlag.get()

    fun clearRefused() {
        refusedFlag.set(false)
    }

    private val blocked = java.util.concurrent.atomic.AtomicLong()
    private val totalWaitMs = java.util.concurrent.atomic.AtomicLong()
    private val lastMaxWait = java.util.concurrent.atomic.AtomicLong()

    /** 某源当前允许几个并发（`SourceRegistry` 里可覆盖）。 */
    fun sourcePermits(specId: String): Int {
        val spec = SourceRegistry.byId(specId) ?: return SOURCE_PARALLEL_DEFAULT
        return spec.maxConcurrency.coerceAtLeast(1)
    }

    private fun coroutineSem(specId: String): Semaphore =
        sourceCoroutine.computeIfAbsent(specId) { Semaphore(sourcePermits(specId)) }

    private fun blockingSem(specId: String): JSemaphore =
        sourceBlocking.computeIfAbsent(specId) { JSemaphore(sourcePermits(specId), true) }

    private fun datasetSem(name: String): Semaphore =
        dataset.computeIfAbsent(name) { Semaphore(DATASET_PARALLEL) }

    /** 协程侧：按源限并发。`SourceRegistry` 里没有这个 id 时按默认 1 处理。 */
    suspend fun <T> withSource(specId: String, block: suspend () -> T): T =
        coroutineSem(specId).withPermit { block() }

    /**
     * 阻塞侧：按源限并发（给 `HttpURLConnection` 这种同步出口用）。
     *
     * 等待上限 [maxWaitMs]：拿不到就**直接放弃**（返回 null 由调用方换源），
     * 不要在这里干等——等待本身也会拖长首屏。
     */
    fun <T> withSourceBlocking(specId: String, maxWaitMs: Long = 400L, block: () -> T): T? {
        refusedFlag.set(false)
        val sem = blockingSem(specId)
        val t0 = System.currentTimeMillis()
        val got = if (maxWaitMs <= 0) sem.tryAcquire() else sem.tryAcquire(maxWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        val waited = System.currentTimeMillis() - t0
        if (!got) {
            refusedFlag.set(true)
            blocked.incrementAndGet()
            if (RuntimeLog.enabled) {
                RuntimeLog.warn("gate", "源并发已满，放弃 $specId（等待 ${waited}ms≥${maxWaitMs}ms）")
            }
            return null
        }
        totalWaitMs.addAndGet(waited)
        if (waited > lastMaxWait.get()) lastMaxWait.set(waited)
        return try {
            block()
        } finally {
            sem.release()
        }
    }

    /** 数据集级：单只取数的路径（trends/bars/detail…）最多 [DATASET_PARALLEL] 路。 */
    suspend fun <T> withDataset(name: String, block: suspend () -> T): T =
        datasetSem(name).withPermit { block() }

    // ---------------------------------------------------------------- 观测（探针/设置页用）

    fun stats(): String =
        "源桶 " + sourceCoroutine.size + " 个 · 数据集桶 " + dataset.size +
            " 个 · 因并发满放弃 " + blocked.get() + " 次 · 累计等待 " + totalWaitMs.get() +
            "ms · 最大等待 " + lastMaxWait.get() + "ms"

    fun reset() {
        sourceCoroutine.clear()
        sourceBlocking.clear()
        dataset.clear()
        blocked.set(0)
        totalWaitMs.set(0)
        lastMaxWait.set(0)
    }
}
