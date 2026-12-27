package com.ceres.ui.perf

import com.ceres.data.ScreenFilter


object GpuCompute {

    /** 一次探测结果。`detail` 是可读的设备串或"为什么不可用"。 */
    data class Status(
        val available: Boolean,
        val detail: String,
        /** 探测本身耗时（毫秒）。dlopen 试 7 条路径 + JIT 编内核，首次几十毫秒，之后缓存。 */
        val probeMs: Int = 0,
    )

    interface Host {
        /** 探测（内部缓存，重复调用几乎零成本）。 */
        fun status(): Status
        /** 用 GPU 筛一遍；返回命中行号，不可用或失败返回 null。 */
        fun screen(columns: ComputeEngine.Columns, filter: ScreenFilter, outCap: Int): IntArray?
    }

    @Volatile
    var host: Host? = null

    /**
     * 后台探测结果（2026-12-05 加）。
     *
     * 为什么必须有这一层：`status` 的实现（`OclHost.status()` → `OclFilter.available`）
     * **首次调用会做真活**——依次 dlopen 9 条候选路径、逐条 `dlsym` 21 个符号、枚举平台与设备、
     * 再 JIT 编译内核。这些全在调用它的那个线程上同步执行。
     * 而设置页原来是 `remember { GpuCompute.status }` —— 也就是在 **Compose 组合线程**里做，
     * 厂商驱动（尤其高通的 Adreno OpenCL）在这种"UI 线程里 dlopen + JIT"的用法下会崩或卡死。
     * 所以改成：组合期只读这个**已算好的缓存**，真探测放到后台协程里跑。
     *
     * 三态：`null` = 还没探（界面按"探测中"显示，不许冒充"不可用"）、否则是上次结果。
     */
    @Volatile
    var probed: Status? = null
        private set

    /** 正在后台探测中的标记（防止连点设置页时开两条线程抢同一个 native 会话）。 */
    @Volatile
    private var probing: Boolean = false

    /**
     * 后台探测一次并缓存。**必须在 IO 线程调用**（它是同步阻塞的）。
     * 返回 true 表示本次真的跑了探测，false 表示已有缓存或已有别的线程在跑。
     */
    fun probeBlocking(force: Boolean = false): Boolean {
        if (!force && probed != null) return false
        synchronized(this) {
            if (!force && probed != null) return false
            if (probing) return false
            probing = true
        }
        return try {
            probed = status
            true
        } catch (t: Throwable) {
            // 探测本身抛异常也只能变成"不可用"，绝不允许把异常抛回组合线程。
            probed = Status(false, "探测异常：" + (t.message ?: t::class.simpleName))
            true
        } finally {
            synchronized(this) { probing = false }
        }
    }

    /** **同步**探测（会做真活，见 [probeBlocking] 的说明）。界面上只许用 [cached]。 */
    val status: Status
        get() = host?.status() ?: Status(false, "本构建没有注入 GPU 实现（桌面预览 / 旧包）")

    /** 已经算好的结果；`null` = 还没探过。组合期只允许读这个。 */
    val cached: Status?
        get() = probed

    val available: Boolean get() = status.available


    fun screen(columns: ComputeEngine.Columns, filter: ScreenFilter, outCap: Int = 64): IntArray? =
        host?.screen(columns, filter, outCap)


    fun preFilter(pool: List<com.ceres.data.Quote>, filter: ScreenFilter): List<com.ceres.data.Quote>? {

        counters.attempts++

        // 之前的 `pool.size < CROSSPOINT_ROWS` 门槛（实测交叉点 ≈1.5 万行，而 A 股全市场只有 5,585 行）

        // 任何池规模都真的过一遍 GPU（结果仍交 CPU 富轴精判，GPU 只做旧轴粗筛，不误杀）。
        if (cached == null) {

            // 探成了直接用。失败按"驱动不可用"处理，不抛。
            runCatching { probeBlocking() }
        }
        if (cached?.available != true) { counters.skip("驱动不可用", pool.size); return null }
        val cols = ComputeEngine.Columns.of(pool)
        val t0 = System.nanoTime()
        val idx = screen(cols, filter, outCap = cols.size) ?: run {
            /* 真用的时候失败了（最常见是 `nativeOpen` 的 JIT 编内核失败）—— 把失败原因
             * 同步进缓存，让设置页下一帧就显示"不可用 + 原因"，而不是继续宣称"已探测到"。
             * 这一步只是读 `OclFilter` 里已经算好的字段，不做任何真活。 */
            probed = status
            return null
        }
        counters.hit(cols.size, (System.nanoTime() - t0) / 1_000_000f)
        return idx.map { pool[it] }
    }


    private fun backgroundProbe() {
        if (host == null) return                 // 预览/旧包：没有实现，探也没用
        PROBE_EXECUTOR.execute { runCatching { probeBlocking() } }
    }

    private val PROBE_EXECUTOR: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "gpu-probe").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
    }


    /**
     * 生产侧真实计数器（**不是自测数字**）：量化页每扫一次就记一次，
     * 设置页直接读它，所以"面板显示用过 GPU"与"生产真的走过 GPU"是同一个数。
     */
    object counters {
        @Volatile var attempts: Int = 0
        @Volatile var used: Int = 0
        @Volatile var lastRows: Int = 0
        @Volatile var lastGpuMs: Float = 0f
        @Volatile var lastReason: String? = null

        fun skip(reason: String, rows: Int) { lastReason = reason; lastRows = rows }

        fun hit(rows: Int, ms: Float) { used++; lastRows = rows; lastGpuMs = ms; lastReason = null }

        /** 可读一行，给设置页副标题用。毫秒走统一格式化函数（显示层不许自己拼格式串）。 */
        fun summary(): String {
            val base = if (attempts == 0) "尚未在量化页扫描过"
            else "扫描 $attempts 次 · 走 GPU $used 次 · 最近 $lastRows 行"
            val ms = if (lastGpuMs > 0f) " · GPU " + com.ceres.ui.component.formatMs(lastGpuMs) else ""
            val why = lastReason?.let { " · 上次未走：$it" } ?: ""
            return base + ms + why
        }
    }

    /** 探针用：清掉 native 会话。 */
    fun reset() {
        host = null
    }
}
