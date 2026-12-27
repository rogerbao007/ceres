package com.ceres.data.screen

import com.ceres.data.Result
import com.ceres.data.getOrNull
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.perf.HeavyJobGate
import com.ceres.data.perf.ScanJobs
import com.ceres.data.tdx.FullQuantSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * R12 量化快照预热/刷新状态（UI 契约，Lead 在 main 先落的接口）。
 *
 * 实现由 Phase 2 的 QuantWarmup 补齐：单飞刷新 + 旧盘可用 + 启动预热都发布到这个 StateFlow。
 * UI（QuantOnePage 仪表盘）只观察它，不自己拼进度文本。
 */
sealed class QuantWarmupState {
    /** 还没开始过（也没有可报的状态）。 */
    data object Idle : QuantWarmupState()

    /** 正在建/刷新全市场快照：阶段名 + 进度计数（页/批），单位 `unit`。 */
    data class Scanning(
        val phase: String,
        val done: Int,
        val total: Int,
        val unit: String,
        val startedAt: Long,
    ) : QuantWarmupState()

    /**
     * 有可用快照：`at` 快照落盘/生成时刻（epoch ms），`sessionKey` 场次键，
     * `fresh` 是否仍处新鲜期，`rows` 行数，`origin` 来源标记（memory / disk / net / stale）。
     */
    data class Ready(
        val at: Long,
        val sessionKey: String,
        val fresh: Boolean,
        val rows: Int,
        val origin: String,
    ) : QuantWarmupState()

    data class Failed(val message: String) : QuantWarmupState()
}


sealed class QuantWarmupWait {
    /** 首扫完成：拿到快照。 */
    data class Done(val snapshot: FullQuantSnapshot) : QuantWarmupWait()

    /** 首扫仍在进行（前台等待超时）：后台 job **未取消**，phase/done/total/unit 可显示。 */
    data class Pending(val state: QuantWarmupState.Scanning) : QuantWarmupWait()

    /** 真正失败（首扫 job 返回 Err 且没有任何可用旧盘）。 */
    data class Failed(val message: String) : QuantWarmupWait()

    /** 没有可等的东西（未绑定 provider）。 */
    data object Unavailable : QuantWarmupWait()
}


object QuantWarmup {

    private val _state = MutableStateFlow<QuantWarmupState>(QuantWarmupState.Idle)

    /** 当前预热/刷新状态；UI 用 collectAsState() 观察。 */
    val state: StateFlow<QuantWarmupState> = _state

    /** 独立后台作用域：不依赖 UI 协程，页面退出也继续跑。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lock = Any()


    private val demandWaiters = java.util.concurrent.atomic.AtomicInteger(0)

    /** 是否有前台在等这轮首扫（供 TdxRepository.fullMarketRows 选并发：无人等=4，有人等=8）。 */
    fun foregroundWaiting(): Boolean = demandWaiters.get() > 0

    /** 唯一的刷新入口（由 HybridRepository 在 init 里绑到 `TdxRepository` 的真扫描）。 */
    @Volatile private var provider: (suspend () -> Result<FullQuantSnapshot>)? = null

    /**
     * 最近一次**成功**快照（失败时用它兜住屏幕）。与 [state] 分开：state 在刷新期间是 Scanning，
     * 若直接拿 state 判"有没有旧盘可守"，刷新中失败就会被误判成"从没有过快照"→ 发 Failed 打空屏幕。
     */
    @Volatile private var lastGood: QuantWarmupState.Ready? = null

    /** 单飞句柄：非空且 active 就是"当前正在跑的那一次"。 */
    private var job: Deferred<Result<FullQuantSnapshot>>? = null

    /** 数据层绑定真实扫描入口；preview/无网络腿的环境不绑，[kickRefresh] 自动 no-op。 */
    fun bind(p: (suspend () -> Result<FullQuantSnapshot>)?) {
        provider = p
    }

    /** 是否已绑定真实入口（探针/诊断用）。 */
    fun bound(): Boolean = provider != null

    /** 首扫进行中的可区分标记（不是普通失败）。 */
    const val PENDING_TAG = "首扫进行中"


    const val QUANT_YIELD_MS = 20_000L

    /** UI / note 的统一前缀（「全市场首扫中：<phase> <done>/<total> <unit>」）。 */
    const val WARMING_PREFIX = "全市场首扫中"

    /** `<phase> <done>/<total> <unit>`（唯一格式化点）。 */
    fun progressOf(st: QuantWarmupState.Scanning): String =
        "${st.phase} ${st.done}/${st.total} ${st.unit}"

    /** 数据层 Err 里的 pending 文案（带 [PENDING_TAG]，可被 [isPendingMessage] 识别）。 */
    fun pendingMessage(st: QuantWarmupState.Scanning): String =
        "$PENDING_TAG：${progressOf(st)}（后台继续，完成后自动重跑）"

    /** UI 结果 note 的统一首扫文案。 */
    fun warmingNote(st: QuantWarmupState.Scanning): String =
        "$WARMING_PREFIX：${progressOf(st)}"

    /** 这条文案是不是「首扫进行中」（Pending）而不是普通失败。 */
    fun isPendingMessage(msg: String?): Boolean =
        msg != null && (msg.contains(PENDING_TAG) || msg.contains(WARMING_PREFIX))

    /**
     * 触发一次后台刷新（单飞：已有刷新在跑则忽略；不挂起、不抛）。
     * 结果通过 [state] 发布。
     */
    fun kickRefresh() {
        startJob()?.let { d ->
            // 后台 job 的异常在 onResult 里已经转成状态；这里只防止"没人 await"被吞。
            d.invokeOnCompletion { }
        }
        prewarmDividendsIfCold()
    }


    private fun prewarmDividendsIfCold() {
        if (com.ceres.data.eastmoney.DividendSnapshot.peekCached() != null) return
        scope.launch {
            runCatching { com.ceres.data.eastmoney.DividendSnapshot.loadCached() }
        }
    }

    /**
     * 前台等待一次刷新（冷启首扫用）：超时返回 null，**后台 job 继续跑**（下次进来直接命中）。
     *
     * 为什么要有超时：`screenEx` 那条腿有 25s 预算，首扫实测分钟级；超时返回 Err 让页面
     * 走"正在扫（带进度）"的形态，而不是把 UI 协程拖死。
     */
    suspend fun awaitRefresh(timeoutMs: Long): FullQuantSnapshot? {
        val d = startJob() ?: return null
        return withTimeoutOrNull(timeoutMs) {
            val r = d.await()
            r.getOrNull()
        }
    }

    /**
     * [awaitRefresh] 的可区分版本：首扫超时且状态仍是 [QuantWarmupState.Scanning] 时返回
     * [QuantWarmupWait.Pending]（不是失败），只有 job 真 Err / 状态 Failed 才返回 [QuantWarmupWait.Failed]。
     *
     * 超时**不取消**单飞 job（[scope] 独立于调用方协程；`d.await()` 被外部取消也不会取消 Deferred）。
     */
    suspend fun awaitRefreshDetailed(timeoutMs: Long): QuantWarmupWait {
        demandWaiters.incrementAndGet()
        try {
            val d = startJob() ?: return QuantWarmupWait.Unavailable
            val r = withTimeoutOrNull(timeoutMs) { d.await() }
            if (r == null) {
                return when (val st = _state.value) {
                    is QuantWarmupState.Scanning -> QuantWarmupWait.Pending(st)
                    is QuantWarmupState.Failed -> QuantWarmupWait.Failed(st.message)
                    // 超时但状态不是 Scanning（例如 reset 过后 Idle）：仍在跑就算首扫中，否则算不可用。
                    else -> if (d.isActive) {
                        QuantWarmupWait.Pending(
                            QuantWarmupState.Scanning("准备中", 0, 0, "页", System.currentTimeMillis()),
                        )
                    } else QuantWarmupWait.Unavailable
                }
            }
            return when (r) {
                is Result.Ok -> QuantWarmupWait.Done(r.value)
                is Result.Err -> when (val st = _state.value) {
                    is QuantWarmupState.Scanning -> QuantWarmupWait.Pending(st)
                    is QuantWarmupState.Failed -> QuantWarmupWait.Failed(st.message)
                    else -> QuantWarmupWait.Failed(r.message)
                }
            }
        } finally {
            demandWaiters.decrementAndGet()
        }
    }

    /** 启动/加入单飞 job；不可用（未绑定）时返回 null。 */
    private fun startJob(): Deferred<Result<FullQuantSnapshot>>? = synchronized(lock) {
        job?.takeIf { it.isActive }?.let { return it }
        val p = provider ?: return null
        val startedAt = System.currentTimeMillis()
        val d = scope.async {
            // 闸门：本地库启动增量优先；量化最多等 20s（见 QUANT_YIELD_MS 注释），等不到就并行。
            val held = runCatching { HeavyJobGate.acquire("quant", maxWaitMs = QUANT_YIELD_MS) }
                .getOrDefault(false)
            publish(
                QuantWarmupState.Scanning(phase = "准备中", done = 0, total = 0, unit = "页", startedAt = startedAt),
            )
            // 进度镜像：`ScanProgress` 是数据层已有的阶段源（页/批），这里每 250ms 抄一份进状态，
            // 不给扫描流程加回调（扫描代码一行都不用改）。
            val mirror = scope.launch { mirrorProgress(startedAt) }
            try {
                // 告诉数据层"这轮扫描是后台预热在驱动" → 扫描并发用 4（省 CPU），

                // 评审 2026-12-22 第 1 点：把两件事拆开，不能再让预热的口径拖垮前台首扫。
                com.ceres.data.tdx.TdxRepository.backgroundScanHint = true
                val r = runCatching { p() }.getOrElse { e ->
                    Result.Err("全市场快照刷新异常：" + (e.message ?: e::class.simpleName))
                }
                onResult(r)
                r
            } finally {
                com.ceres.data.tdx.TdxRepository.backgroundScanHint = false
                mirror.cancel()
                if (held) HeavyJobGate.release("quant")
            }
        }
        job = d
        d
    }

    private suspend fun mirrorProgress(startedAt: Long) {
        while (currentCoroutineContext().isActive) {
            // Phase 3：只镜像**自己**的作业（owner 前缀 `quant`，即 quant.rows / quant.finance），
            // 别的扫描（榜单取样/本地库增量）不再把量化页的进度覆盖成它们的阶段名。
            val j = ScanJobs.latestUnder("quant")
            // 只在"当前状态仍是自己这一轮的 Scanning"时才写：onResult 已经 publish Ready 之后，
            // 镜像还有一次 250ms 的尾巴（finally 里 cancel 之前），早先会把 Ready 顶回 Scanning，
            // 页面于是"结果出来了但进度条又转起来"（R4 A-05）。
            val cur = _state.value
            if (j != null && cur is QuantWarmupState.Scanning && cur.startedAt == startedAt) {
                _state.value = QuantWarmupState.Scanning(
                    phase = j.phase,
                    done = j.done,
                    total = j.total,
                    unit = j.unit,
                    startedAt = startedAt,
                )
            }
            delay(250)
        }
    }

    private fun onResult(r: Result<FullQuantSnapshot>) {
        when (r) {
            is Result.Ok -> {
                val s = r.value
                val fresh = SnapshotBank.isFresh(s.at, s.sessionKey)
                val ready = QuantWarmupState.Ready(
                    at = s.at, sessionKey = s.sessionKey, fresh = fresh,
                    rows = s.rows.size, origin = if (fresh) s.origin else "stale",
                )
                lastGood = ready
                publish(ready)
            }
            is Result.Err -> {
                // 失败不覆盖可用旧盘：有 lastGood 就回到它（fresh=false，保留旧 at/sessionKey/rows），
                // 只把"刷新失败"记进日志；只有从未成功过才发 Failed。
                val good = lastGood
                if (good != null) {
                    val shown = if (good.fresh) good.copy(fresh = false) else good
                    lastGood = shown
                    publish(shown)
                    RuntimeLog.warn("QuantWarmup", "后台刷新失败，继续用旧盘：" + r.message)
                } else {
                    publish(QuantWarmupState.Failed(r.message))
                }
            }
        }
    }

    internal fun publish(next: QuantWarmupState) {
        _state.value = next
    }

    /**
     * 清空状态与单飞句柄（**不取消**正在跑的 job；那个 job 的结果到达时照旧 publish）。
     *
     * 用途：① 探针里把"上一场"的状态抹掉，逐个场景独立断言；② 诊断页"重新扫描"若要重开一轮，
     * 先 reset 再 kickRefresh，UI 立刻回到 Idle 而不是继续显示上一轮的 Ready。
     */
    fun reset() {
        lastGood = null
        _state.value = QuantWarmupState.Idle
        synchronized(lock) { job = null }
    }
}
