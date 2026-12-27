package com.ceres.data.perf

import com.ceres.data.diag.RuntimeLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong


object StartupSignal {

    /** 没有开屏时，等"重活让位"的兜底上限（正常 1.5~3s 就撤罩了）。 */
    const val SPLASH_FALLBACK_MS = 4_000L

    private val anchorNanos = AtomicLong(0L)
    private val readyFlag = AtomicBoolean(false)
    private val _ready = MutableStateFlow(false)

    /** 首屏首轮取数已结算（成功或失败）。 */
    val readyFlow: StateFlow<Boolean> = _ready

    private val _splashDone = MutableStateFlow(false)

    /** 开屏浮层已撤下。 */
    val splashDoneFlow: StateFlow<Boolean> = _splashDone

    /** 给 Compose `isReady` 用的无锁读口（开屏每 16ms 轮询一次）。 */
    val isReady: Boolean get() = readyFlag.get()

    val isSplashDone: Boolean get() = _splashDone.value

    /** 冷启动起点（首次调用为准）：`CeresApp.onCreate` 第一行调。 */
    fun begin() {
        if (anchorNanos.compareAndSet(0L, System.nanoTime())) {
            log("app.onCreate.begin", "", 0L)
        }
    }

    /** 纯埋点（不改变任何门控状态）：阶段名 + 可选说明，附「距 begin 的毫秒」。 */
    fun mark(name: String, detail: String = "") {
        val a = anchorNanos.get()
        val ms = if (a == 0L) 0L else (System.nanoTime() - a) / 1_000_000L
        log(name, detail, ms)
    }

    /** 内容出过首帧（开屏浮层里的两帧 after withFrameNanos）。 */
    fun markFirstFrame() = mark("firstFrame")

    /** 首屏首轮取数已结算（成功或失败）；重复调用只记第一次。 */
    fun markReady(reason: String) {
        if (readyFlag.compareAndSet(false, true)) {
            _ready.value = true
            mark("firstData", reason)
        }
    }

    /** 开屏浮层撤下。 */
    fun markSplashDone() {
        if (_splashDone.value) return
        _splashDone.value = true
        mark("splashDone")
    }

    /** suspend：等开屏撤下；最多等 [maxMs]，到点放行（没有开屏的进程不卡死）。 */
    suspend fun awaitSplashDone(maxMs: Long = SPLASH_FALLBACK_MS) {
        if (_splashDone.value) return
        withTimeoutOrNull(maxMs) { _splashDone.first { it } }
    }

    /** 阻塞版（给启动期的后台线程用，如 seed-db-install）：每 20ms 看一次，最多等 [maxMs]。 */
    fun awaitSplashDoneBlocking(maxMs: Long = SPLASH_FALLBACK_MS) {
        if (_splashDone.value) return
        val deadline = System.nanoTime() + maxMs * 1_000_000L
        while (!_splashDone.value && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** 探针用：复位到「刚启动、什么都没有」。真实进程里只冷启动一次，不需要复位。 */
    fun reset() {
        anchorNanos.set(0L)
        readyFlag.set(false)
        _ready.value = false
        _splashDone.value = false
    }

    private fun log(name: String, detail: String, ms: Long) {
        RuntimeLog.event(
            kind = RuntimeLog.Kind.UI,
            api = "startup",
            detail = if (detail.isEmpty()) "+${ms}ms $name" else "+${ms}ms $name · $detail",
            ms = ms,
            ok = true,
        )
    }
}
