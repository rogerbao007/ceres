package com.ceres.android

import android.app.Application
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.status.SecurityStatusProvider
import com.ceres.data.status.SecurityStatusStore
import com.ceres.ui.data.AlertCheck
import com.ceres.ui.data.KeyCipherRegistry
import com.ceres.ui.perf.GpuCompute
import com.ceres.android.gpu.OclHost
import com.ceres.ui.data.WatchlistStorage
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 应用级入口：只做一件与业务无关的事 —— 把 AOT 预热的投递挪到进程最早期（比首帧更早，
 * 但仍在后台线程），并保持主线程零等待。
 *
 * 注意：`androidx.profileinstaller` 自带 `ProfileInstallerInitializer`（androidx.startup）也会装 profile，
 * 两条路径都写同一份 `assets/dexopt/baseline.prof`，库内部按 versionCode 去重，重复调用只会得到
 * `RESULT_ALREADY_INSTALLED`。显式调用是我们能拿到诊断回调（首启耗时/结果）的唯一办法。
 */
class CeresApp : Application() {
    override fun onCreate() {
        // 冷启动分段埋点的起点（2026-12-23）：+Xms 全部相对这一行
        com.ceres.data.perf.StartupSignal.begin()
        super.onCreate()
        // 后台 Worker 可能在没有 Activity 的进程里启动，所有"宿主注入"必须在 Application 里做：
        // 偏好（DisplayPrefs 解密/读取）、自选 KV（AlertStorage 退到它）、通知出口。
        // 这些调用都是幂等的，MainActivity 之后重复装也没问题。

        // Application 比 Activity 早，而这里原来漏了这一步 —— load() 在宿主为 null 时把所有
        // `enc:v1:aes:…` 当"解不开"处理（明文置空 + 记进 unreadableSecrets，save() 于是跳过写盘），
        // 而且 `load()` 有 loaded 一次性守卫，MainActivity 之后再 install 也不会重解一遍 →
        // 界面上就是"Key 一个都不见了"。MainActivity 里那句保留（幂等），但真正先跑的是这里。
        KeyCipherRegistry.install(AndroidKeyCipher())
        DisplayPrefs.store = AndroidPrefsStore(applicationContext)
        runCatching { DisplayPrefs.load() }
        WatchlistStorage.kv = AndroidWatchlistStore(applicationContext)
        installAlertNotifications(applicationContext)
        // 先绑定冷启动读盘屏障，再装 Worker；今日批量刷新不依赖建库开关、预警或界面重组。
        val restored = statusScope.launch { restoreSecurityStatus() }
        AlertCheck.awaitStatusRestore = { restored.join() }
        AlertCheck.requestStatusRefresh = { requestSecurityStatus() }
        requestSecurityStatus()
        // 预警后台检查：15 分钟一次（系统下限），联网才跑，已排过就 KEEP 不动
        installAlertWorker(applicationContext)
        // 进程可能只由 WorkManager 唤醒；本地库也不能依赖 Activity 提供根目录和偏好。
        LocalDbAndroid.install(applicationContext)
        // GPU 算力桥注入（2026-12-04）：`ui` 侧只声明接口，真正的 native 实现在 :app。
        // **这里不做探测**（探测要试 7 条路径 + JIT 编内核，几十毫秒），

        // 注入本身是零成本的：只存一个对象引用。
        GpuCompute.host = OclHost()

        com.ceres.data.localdb.PanelAccel.impl = com.ceres.android.gpu.OclPanel()

        // Java 的 try/catch 一律拦不住、logcat 在他手机上又拿不到。这里只**记录**不改行为：
        // 记完照常交回系统默认 handler，该崩还是崩，但下次反馈时诊断导出里能带出确切位置。
        runCatching { CrashLog.install(applicationContext) }

        AotWarmup.schedule(this)
        // 内置免费大模型目录（方案 D）：启动后在后台线程检查 12h 更新窗口，不阻塞主线程；
        // 失败按 15/30/60/120/240 分钟重试，状态持久化在 WatchlistStorage.kv（见 FreeLlmCatalog）。
        runCatching { com.ceres.ui.analysis.FreeLlmCatalog.warmUp() }

        // 日历页（TTL 7 天，失败静默降级到内置表/旧缓存）。两者都走后台 IO。
        runCatching {
            val year = com.ceres.data.clock.MarketClock.todayKey().take(4).toIntOrNull() ?: 2026
            statusScope.launch {
                runCatching {
                    com.ceres.data.clock.MarketClock.warmUp("$year-01-01", "${year + 1}-12-31", budgetMs = 120_000L)
                }.onFailure { RuntimeLog.warn("CALENDAR", "月历预热失败：${it.message}") }
                runCatching { com.ceres.data.clock.MarketCalendarOnline.warmUp() }
                    .onFailure { RuntimeLog.warn("CALENDAR", "港美在线日历预热失败：${it.message}") }
            }
        }
        com.ceres.data.perf.StartupSignal.mark("app.onCreate.end")
    }

    private val statusScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var refreshing: Job? = null

    /** 仅 IO 线程调用。Worker 再做一次幂等初始化，不依赖 Activity 或启动协程的先后。 */
    internal fun restoreSecurityStatus() {
        try {
            SecurityStatusStore.init(LocalDbAndroid.root(this))
        } catch (e: Exception) {
            RuntimeLog.warn("security-status", "状态缓存未加载，保留行情判定：${e.message}")
        }
    }

    /** 进程内共用正在执行的刷新；等待方超时不取消请求，也不会被阻塞式网络 IO 拖住。 */
    @Synchronized
    internal fun requestSecurityStatus(): Job = refreshing?.takeIf { it.isActive } ?: statusScope.launch {
        try {
            AlertCheck.awaitStatusRestore()
            SecurityStatusProvider.refreshToday()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RuntimeLog.warn("security-status", "今日状态刷新失败，保留有效缓存：${e.message}")
        }
    }.also { refreshing = it }
}
