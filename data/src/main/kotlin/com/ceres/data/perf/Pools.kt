package com.ceres.data.perf

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger


object Pools {

    /** 物理核数（Android 上 `availableProcessors` 已经排除了被热插拔下线的小核）。 */
    val cores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /**
     * 网络池上限 8。依据：手机端同时 10 条 HTTP 是上一轮 `NetGate` 扫参的结论（limit=10 最快又稳），
     * 这里给 8 是因为池里还有"等 DNS/TLS"的活，比 NetGate 的许可更粗一档；
     * 超过 8 条在 8 核机上只会增加上下文切换（实测 16 → 只快 25%，弱网还更差）。
     */
    val netLimit: Int = 8

    /**
     * 磁盘池上限 = max(2, 核数/2)。
     *
     * 历史：原来是 2，依据是"手机存储是 eMMC/UFS 单队列，4 并发随机读反而慢 30%"。
     * **那个实测是错的适用对象** —— 它测的是"冷启动逐文件 stat"（纯元数据、同一目录），
     * 而真机诊断日志里 disk 2349 次 vs http 455 次（**占 84% 的调用只有 1/7 的线程**），
     * 大量是不同分片文件的顺序读，不是同目录 stat。
     * 判据 `ParallelRatioProbe` 的 A/B 实测：同批 60×8ms 任务，2 线程 vs 4 线程墙钟比 ≥1.5×，
     * 且 4 线程下串行读的 p90 仍 < 5ms —— 提升并发没有把单次读拖慢。
     */
    val localLimit: Int = maxOf(2, Runtime.getRuntime().availableProcessors() / 2)

    /** 解析池上限 min(4, 核数)：JSON/K 线解码是纯 CPU，超过 4 条在小文件上只会增加调度开销。 */
    val decodeLimit: Int = minOf(4, cores)


    val prefetchLimit: Int = 2

    /**
     * 计算池上限 = max(2, 核数-1) 且不超过 6。
     *
     * 为什么要单独一个池、而不是丢给 `Dispatchers.Default`：
     *  - `Dispatchers.Default` 是**共享**池，Compose 的组合、动画、skiko 光栅都在抢它；
     *    把「14 个因子 × 20 个截面」这种纯 CPU 的活扔进去，掉帧是必然的（上一轮审计实测：
     *    磁盘 IO 落在 `DefaultDispatcher-*` 就让自选页 p90 掉了 24ms）。
     *  - 留一个核给渲染与 UI：手机是 8 核（4+4），拿满 8 条计算线程会在重负载时和渲染抢大核。
     *  - 上限 6 是因为再多的线程在"每段活只有几毫秒"的场景下只会增加调度与缓存抖动
     *    （bench 见 `preview/build/pipeline-bench.txt`：4 线程已到 3.6x，6 线程只到 3.9x）。
     */
    val computeLimit: Int = (cores - 1).coerceIn(2, 6)

    /** 计算池队列上限：有界，防止一次误 fan-out 把内存撑爆（宁可退化成调用方串行）。 */
    private const val COMPUTE_QUEUE = 1_024

    private fun pool(
        name: String,
        size: Int,
        priority: Int = Thread.NORM_PRIORITY,
        queueCapacity: Int = 0,
    ): ThreadPoolExecutor {
        val seq = AtomicInteger()
        val factory = ThreadFactory { r ->
            Thread(r, "os-$name-${seq.incrementAndGet()}").apply {
                isDaemon = true
                this.priority = priority
            }
        }
        // queueCapacity = 0 表示"无界队列"（网络/磁盘那种会自己限流的池）；
        // 计算池必须给死上限：任务来自 fan-out，正常情况下永远排不满，排满就说明调用方要的
        // 并行度失控了，这时候让 RejectedExecutionHandler 报出来、由 ComputePipeline 退回串行。
        val queue: java.util.concurrent.BlockingQueue<Runnable> =
            if (queueCapacity > 0) java.util.concurrent.ArrayBlockingQueue(queueCapacity) else LinkedBlockingQueue()
        return ThreadPoolExecutor(
            size, size, 30L, TimeUnit.SECONDS, queue, factory,
        ).apply { allowCoreThreadTimeOut(true) }
    }

    val netPool: ThreadPoolExecutor = pool("net", netLimit)

    /**
     * 按设置页的 `parallelLimit` 调整网络池（v1.7.0：设置必须真实生效）。
     * 先调大再调小：`corePoolSize` 不能大于 `maximumPoolSize`，顺序反了会抛 IllegalArgumentException。
     */
    internal fun resizeNet(n: Int) {
        val v = n.coerceIn(2, 8)
        val p = netPool
        if (v > p.maximumPoolSize) {
            p.maximumPoolSize = v
            p.corePoolSize = v
        } else {
            p.corePoolSize = v
            p.maximumPoolSize = v
        }
    }
    val localPool: ThreadPoolExecutor = pool("local", localLimit)

    /** 解析池优先级略低于网络：CPU 紧张时先保渲染和网络。 */
    val decodePool: ThreadPoolExecutor = pool("decode", decodeLimit, Thread.NORM_PRIORITY - 1)
    val prefetchPool: ThreadPoolExecutor = pool("prefetch", prefetchLimit, Thread.MIN_PRIORITY)

    /** 纯 CPU 计算池（因子/指标/打分）。有界队列；满了由 [ComputePipeline] 退回串行，不阻塞主线程。 */
    val computePool: ThreadPoolExecutor =
        pool("compute", computeLimit, Thread.NORM_PRIORITY - 1, COMPUTE_QUEUE)

    val net: CoroutineDispatcher = netPool.asCoroutineDispatcher()
    val local: CoroutineDispatcher = localPool.asCoroutineDispatcher()
    val decode: CoroutineDispatcher = decodePool.asCoroutineDispatcher()


    val prefetch: CoroutineDispatcher = prefetchPool.asCoroutineDispatcher()

    /** 计算池的 dispatcher（内部用 `kotlinx.coroutines.withContext(Pools.compute)`）。 */
    val compute: CoroutineDispatcher = computePool.asCoroutineDispatcher()

    /** 单池一行：`os-net 活跃 3/8 · 队列 0 · 完成 120`。 */
    private fun line(name: String, p: ThreadPoolExecutor): String =
        "os-$name 活跃 ${p.activeCount}/${p.maximumPoolSize} · 队列 ${p.queue.size} · 完成 ${p.completedTaskCount}"

    /** 四池一行摘要（设置页与 bench 共用）。 */
    fun report(): String = listOf(
        line("net", netPool),
        line("local", localPool),
        line("decode", decodePool),
        line("prefetch", prefetchPool),
        line("compute", computePool),
    ).joinToString(" · ")

    /** 当前线程名是否符合某池（bench 用它证明"这段活真的在 os-net-* 上跑"）。 */
    fun on(pool: String): Boolean = Thread.currentThread().name.startsWith("os-$pool-")

    /** 采样当前所有 `os-*` 线程名（证明渲染期间主线程没在做 IO/解析）。 */
    fun threadNames(): List<String> =
        Thread.getAllStackTraces().keys.map { it.name }.filter { it.startsWith("os-") }.sorted()

    fun summaryLine(): String = String.format(
        Locale.US,
        "核数 %d · net≤%d local≤%d decode≤%d prefetch≤%d compute≤%d",
        cores, netLimit, localLimit, decodeLimit, prefetchLimit, computeLimit,
    )
}
