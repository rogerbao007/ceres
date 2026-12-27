package com.ceres.data.perf

import java.util.concurrent.atomic.AtomicInteger


object NetPrefs {

    const val TIMEOUT_MIN = 1
    const val TIMEOUT_MAX = 30
    const val TIMEOUT_DEFAULT = 5

    const val RETRY_MIN = 0
    const val RETRY_MAX = 3
    const val RETRY_DEFAULT = 1

    const val PARALLEL_MIN = 2
    const val PARALLEL_MAX = 8
    const val PARALLEL_DEFAULT = 4

    @Volatile
    var timeoutSec: Int = TIMEOUT_DEFAULT
        set(v) {
            field = v.coerceIn(TIMEOUT_MIN, TIMEOUT_MAX)
            timeoutChanges.incrementAndGet()
        }

    /** 失败重试次数（不含首次）。0 = 不重试。 */
    @Volatile
    var retryCount: Int = RETRY_DEFAULT
        set(v) {
            field = v.coerceIn(RETRY_MIN, RETRY_MAX)
        }

    /** `os-net` 并发上限；改它要连带把线程池与 NetGate 的信号量一起换掉，见 [applyParallelLimit]。 */
    @Volatile
    var parallelLimit: Int = PARALLEL_DEFAULT
        private set


    @Volatile
    var wifiOnlyHeavy: Boolean = false

    /** app 层注入：当前是否是计费网络（移动数据）。默认 false（未知按"不计费"处理，宁可多取不要空屏）。 */
    @Volatile
    var isMetered: Boolean = false

    private val timeoutChanges = AtomicInteger(0)

    /** 连接/读取超时（毫秒）。HTTP 层直接用这个，不再各自写 8000/12000。 */
    fun timeoutMs(): Int = timeoutSec * 1000


    fun tdxTimeoutMs(): Int = minOf(timeoutSec, 3) * 1000

    /** 重活是否应该跳过（仅 Wi-Fi 重活 + 当前是计费网络）。 */
    fun heavySkipped(): Boolean = wifiOnlyHeavy && isMetered

    /** 一次性应用设置页的全部网络项。返回生效后的摘要（写日志/给面板显示）。 */
    fun apply(
        timeoutSec: Int = this.timeoutSec,
        retryCount: Int = this.retryCount,
        parallelLimit: Int = this.parallelLimit,
        wifiOnlyHeavy: Boolean = this.wifiOnlyHeavy,
    ): String {
        this.timeoutSec = timeoutSec
        this.retryCount = retryCount
        this.wifiOnlyHeavy = wifiOnlyHeavy
        applyParallelLimit(parallelLimit)
        return summary()
    }

    /** 改并发上限：线程池与 NetGate 一起走，避免"只改了池、信号量还卡在旧值"。 */
    fun applyParallelLimit(n: Int) {
        val v = n.coerceIn(PARALLEL_MIN, PARALLEL_MAX)
        parallelLimit = v
        Pools.resizeNet(v)
        runCatching { com.ceres.data.axdata.NetGate.configure(newLimit = v) }
    }

    fun summary(): String =
        "超时 ${timeoutSec}s · 重试 $retryCount 次 · 并发 $parallelLimit · 仅Wi-Fi重活=${if (wifiOnlyHeavy) "开" else "关"}" +
            "（当前网络${if (isMetered) "计费" else "不计费"}）· 设置变更 $timeoutChanges 次"
}
