package com.ceres.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.ceres.data.diag.RuntimeLog
import com.ceres.data.localdb.LocalDbMaintenance
import com.ceres.data.perf.StartupSignal
import com.ceres.ui.data.HeadlessLocalDbHost
import com.ceres.ui.data.LocalDbHosts
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class UnmeteredRecovery(initiallyOffline: Boolean) {
    private var ready: Boolean? = if (initiallyOffline) false else null

    fun update(available: Boolean): Boolean {
        val restored = available && ready == false
        ready = available
        return restored
    }
}

/** Activity 的既有入口。后台进程只装宿主和周期检查，不因 Worker 拉起进程再给自己派活。 */
fun installLocalDb(context: Context) {
    val app = context.applicationContext
    LocalDbAndroid.install(app)
    LocalDbWorker.request(app)
}

/** Application、Activity、Worker 共用一个宿主，重建 Activity 也保留手动任务的进度。 */
internal object LocalDbAndroid {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var installed = false
    private val seedGate = Mutex()
    private var prepared = false

    fun root(context: Context) = File(context.filesDir, "localdb")
    private fun prefs(context: Context) = context.getSharedPreferences("localdb-maintenance", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean("enabled", true)
    fun epoch(context: Context) = prefs(context).getLong("epoch", 0L)
    fun active(context: Context, expected: Long) = enabled(context) && epoch(context) == expected

    @Synchronized
    fun install(app: Context) {
        if (installed) return
        LocalDbHosts.install(
            HeadlessLocalDbHost(
                root(app),
                onAutoChange = { active ->
                    // 这是清空/取消的持久屏障，不用 apply：清空后立刻杀进程也不能在下次启动重建。
                    val previous = enabled(app)
                    // 取消与下一次开启之间，旧片即使尚在收尾也不能再追加工作。
                    val oldEpoch = epoch(app)
                    val nextEpoch = if (active) oldEpoch else oldEpoch + 1
                    if (!prefs(app).edit().putBoolean("enabled", active).putLong("epoch", nextEpoch).commit()) {
                        // commit 失败时内存可能已更新；复原旧值，由宿主拒绝本次清空/变更。
                        prefs(app).edit().putBoolean("enabled", previous).putLong("epoch", oldEpoch).apply()
                        throw IllegalStateException("自动维护开关保存失败")
                    }
                    // 手动开始会立即占写锁；恢复周期即可，不另起一轮自动任务与其竞争。
                    LocalDbWorker.schedule(app)
                },
                autoEnabled = { enabled(app) },
            ),
        )
        installed = true
        LocalDbWorker.schedule(app)
        watchNetwork(app)
        // 不受网络约束：首次离线也要有基础库，且不阻塞主线程。
        scope.launch {
            try {
                prepare(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RuntimeLog.warn("seed-db", "基础库准备失败，后台任务将重试：${e.message}")
            }
        }
    }

    /** 已无排队任务时也响应网络恢复。进程不在时则由 WorkManager 的网络约束负责。 */
    private fun watchNetwork(app: Context) {
        runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
            // 已联网冷启的初次回报不算恢复，避免 Worker 自唤醒；完全离线时没有初次回报。
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var current: Network? = cm.activeNetwork
                private val recovery = UnmeteredRecovery(initiallyOffline = current == null)

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    current = network
                    val available = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    if (recovery.update(available)) LocalDbWorker.request(app)
                }

                override fun onLost(network: Network) {
                    if (network == current) recovery.update(false)
                }
            })
        }.onFailure { RuntimeLog.warn("localdb", "网络监听不可用，保留系统任务：${it.message}") }
    }

    /** Worker 必须 await；不能像旧的独立解压线程一样让维护抢先创建空目录。 */
    suspend fun prepare(app: Context, expectedEpoch: Long = epoch(app)) {
        StartupSignal.awaitSplashDone()
        seedGate.withLock {
            if (prepared || !active(app, expectedEpoch)) return
            val root = root(app)
            val caller = currentCoroutineContext()
            LocalDbMaintenance.installSeed(root) {

                installBundledDb(app, root) {
                    caller.ensureActive()
                    if (!active(app, expectedEpoch)) throw CancellationException("已停用本地库自动维护")
                }
            }
            prepared = true
        }
    }
}
