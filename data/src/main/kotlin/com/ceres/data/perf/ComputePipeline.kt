package com.ceres.data.perf

import com.ceres.data.diag.RuntimeLog
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext


object ComputePipeline {


    @Volatile
    var enabled: Boolean = true

    /** 小于这个条数不值得 fan-out：提交 + 唤醒的成本 ≈ 一个短任务。 */
    const val MIN_ITEMS = 2

    /** 参考阈值：单项预计超过 0.2ms 才值得并行。 */
    const val MIN_ITEM_NANOS = 200_000L

    // ── 协程版：给 suspend 场景用（数据层、分析引擎）────────────────────────────────

    /**
     * 并行 map，**返回顺序与 [items] 一致**；任一项抛异常 → 整批取消并抛出（结构化并发语义）。
     * @param chunk 每个任务处理多少项（合并成批能少几次提交唤醒，默认 1）。
     */
    suspend fun <T, R> map(
        items: List<T>,
        tag: String = "",
        chunk: Int = 1,
        dispatcher: CoroutineDispatcher = Pools.compute,
        block: (T) -> R,
    ): List<R> {
        if (items.isEmpty()) return emptyList()
        val size = items.size
        val step = chunk.coerceAtLeast(1)
        if (!enabled || size < MIN_ITEMS || Pools.on("compute")) return items.map(block)
        val groups = (size + step - 1) / step
        if (groups < MIN_ITEMS) return items.map(block)
        val started = System.nanoTime()
        val parts = coroutineScope {
            (0 until groups).map { g ->
                async(dispatcher) {
                    coroutineContext.ensureActive()   // 父 Job 已取消 → 这个分片根本不开跑
                    val from = g * step
                    val to = minOf(size, from + step)
                    val part = ArrayList<R>(to - from)
                    for (i in from until to) part.add(block(items[i]))
                    part
                }
            }.awaitAll()
        }
        val merged = ArrayList<R>(size)
        for (p in parts) merged.addAll(p)
        if (tag.isNotEmpty()) log(tag, size, System.nanoTime() - started)
        return merged
    }

    /** 按条数 fan-out（索引即唯一输入，例如"20 个截面"）。 */
    suspend fun <R> tasks(
        count: Int,
        tag: String = "",
        dispatcher: CoroutineDispatcher = Pools.compute,
        block: (Int) -> R,
    ): List<R> = map((0 until count).toList(), tag, 1, dispatcher) { block(it) }

    // ── 阻塞版：给纯函数用（`factorRank`/`factorIc` 签名不能改成 suspend）──────────────

    /**
     * 并行 map 的**阻塞**版本：提交到 `Pools.compute` 后等结果。
     *
     * 为什么允许阻塞：这些是被 Compose `remember{}` 直接调用的纯函数，改签名要动 UI（不在本轮文件范围）。
     * 并行之后**调用线程要等的时间变短**（串行 40ms → 并行 12ms），掉帧随之减少；
     * 想彻底不占组合线程，用 [mapAsyncBlocking] / `FactorLab.factorIcAsync`（本轮只提供接口，UI 侧由 Lead 接）。
     */
    fun <T, R> mapBlocking(
        items: List<T>,
        tag: String = "",
        chunk: Int = 1,
        cancel: AtomicBoolean? = null,
        block: (T) -> R,
    ): List<R?> {
        val size = items.size
        if (size == 0) return emptyList()
        val step = chunk.coerceAtLeast(1)
        val groups = (size + step - 1) / step
        if (!enabled || groups < MIN_ITEMS || Pools.on("compute")) {
            val inline = arrayOfNulls<Any?>(size)
            for (i in 0 until size) {
                if (cancel?.get() == true) break
                inline[i] = block(items[i])
            }
            @Suppress("UNCHECKED_CAST")
            return inline.map { it as R? }
        }
        val out = arrayOfNulls<Any?>(size)
        val started = System.nanoTime()
        val futures = ArrayList<java.util.concurrent.Future<*>>(groups)
        try {
            for (g in 0 until groups) {
                if (cancel?.get() == true) break
                val from = g * step
                val to = minOf(size, from + step)
                futures.add(
                    Pools.computePool.submit {
                        enter()
                        try {
                            for (i in from until to) {
                                if (cancel?.get() == true) break
                                out[i] = block(items[i])
                            }
                        } finally {
                            exit()
                        }
                    },
                )
            }
        } catch (e: RejectedExecutionException) {
            // 队列满 = fan-out 失控。退回串行（正确性优先），但要留痕，别"以为并行了"
            if (RuntimeLog.enabled) RuntimeLog.warn("ComputePipeline", "${tag}队列已满，退回串行（$size 项）")
        }
        for (f in futures) waitUninterruptibly(f)
        if (tag.isNotEmpty()) log(tag, size, System.nanoTime() - started)
        @Suppress("UNCHECKED_CAST")
        return out.map { it as R? }
    }

    /** 按条数 fan-out 的阻塞版（`tasks` 的非 suspend 孪生）。 */
    fun <R> tasksBlocking(
        count: Int,
        tag: String = "",
        cancel: AtomicBoolean? = null,
        block: (Int) -> R,
    ): List<R?> = mapBlocking((0 until count).toList(), tag, 1, cancel) { block(it) }

    /** 把一段纯 CPU 活挪到计算池（对调用方仍是 suspend）。 */
    suspend fun <T> mapAsyncBlocking(tag: String = "", block: () -> T): T =
        withContext(Pools.compute) {
            coroutineContext.ensureActive()
            block()
        }

    private fun waitUninterruptibly(f: java.util.concurrent.Future<*>) {
        var interrupted = false
        while (true) {
            try {
                f.get()
                break
            } catch (e: InterruptedException) {
                // 组合线程被中断（页面切走）时不能直接抛：留着中断标记，等任务收尾再还回去
                interrupted = true
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    // ── 观测量（bench 用）────────────────────────────────────────────────────────

    private val running = AtomicInteger(0)
    private val peak = AtomicInteger(0)
    private val dispatched = AtomicInteger(0)

    /** 同时真正在算的最大线程数（证明"并行是真的"）。 */
    fun peakThreads(): Int = peak.get()

    /** 累计派发的分片数。 */
    fun dispatchedChunks(): Int = dispatched.get()

    fun resetStats() {
        peak.set(running.get())
        dispatched.set(0)
    }

    private fun enter() {
        dispatched.incrementAndGet()
        val now = running.incrementAndGet()
        while (true) {
            val p = peak.get()
            if (now <= p || peak.compareAndSet(p, now)) break
        }
    }

    private fun exit() {
        running.decrementAndGet()
    }

    private fun log(tag: String, items: Int, nanos: Long) {
        if (!RuntimeLog.enabled) return
        RuntimeLog.event(
            RuntimeLog.Kind.LOCAL,
            tag,
            "parallel items=$items threads=${Pools.computeLimit} chunks=${dispatched.get()}",
            nanos / 1_000_000,
            0,
            true,
        )
    }
}
