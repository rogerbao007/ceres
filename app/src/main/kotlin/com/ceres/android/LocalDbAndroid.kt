package com.ceres.android

import android.content.Context
import com.ceres.data.getOrNull
import kotlinx.coroutines.launch
import com.ceres.ui.data.HeadlessLocalDbHost
import com.ceres.ui.data.LocalDbHosts


fun installLocalDb(context: Context) {
    val root = java.io.File(context.filesDir, "localdb")
    // 随包基础库：先装（后台线程、临时目录 + 原子改名），再挂宿主。
    // 顺序不能倒：宿主一旦挂上，UI 就会立刻读矩阵；先拷贝能让"第一次打开就有数"。
    installBundledDb(context, root)
    LocalDbHosts.install(HeadlessLocalDbHost(root))

    // 只在**后台**做：合成全市场当日 bar 实测 105.7s/5223 只，挡在首帧前面就是假死。
    autoUpdateScope.launch {
        runCatching {

            com.ceres.data.perf.StartupSignal.awaitSplashDone()
            // R12 Phase 2：启动增量与量化预热会抢同一条 TDX 连接 —— 本地库**优先**（不等待），
            // 量化预热最多等 5s 后并行（`HeavyJobGate`）。闸门只影响调度顺序，不影响数据。
            val held = com.ceres.data.perf.HeavyJobGate.acquire("localdb", maxWaitMs = 0L)
            try {
            // 真正的活都在 data 层（`LocalDbIncremental.autoUpdateAt`）：这里只决定"什么时候做"。
            // 之所以不在这儿 new LocalDb：本地库构造器属 data 层，`:app` 写它会被 arch-check 判红。
            com.ceres.data.localdb.LocalDbIncremental.autoUpdateAt(
                root,
                com.ceres.data.eastmoney.EastmoneyRepository(),
            ) { msg -> android.util.Log.i("LocalDb", msg) }
            } finally {
                if (held) com.ceres.data.perf.HeavyJobGate.release("localdb")
            }
        }.onFailure { android.util.Log.w("LocalDb", "启动增量失败（不影响已有库）", it) }
    }
}

/** 后台增量用的作用域：与界面无关，失败只记日志。 */
private val autoUpdateScope =
    kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
