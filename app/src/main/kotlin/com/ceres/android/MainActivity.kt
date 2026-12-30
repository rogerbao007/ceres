package com.ceres.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import com.ceres.ui.analysis.NewsBrief
import com.ceres.data.MarketMode
import com.ceres.data.SwitchableRepository
import com.ceres.ui.AppState
import com.ceres.ui.data.KeyCipherRegistry
import com.ceres.ui.data.WatchlistStorage
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.ceres.ui.CeresRoot
import com.ceres.ui.theme.DisplayPrefs

class MainActivity : ComponentActivity() {
    /**
     * A-03：系统报内存偏低（≥ TRIM_MEMORY_RUNNING_LOW）时清掉进程级数字段落缓存
     * （`com.ceres.ui.perf.clearLayoutCache()`，512 条上限，实测上界约 1.5MB）。
     * 只清缓存不丢功能：下一次组合会重新测量并填回。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.ceres.ui.perf.clearLayoutCache()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.ceres.data.perf.StartupSignal.mark("activity.onCreate.begin")
        // 凭据加密宿主必须在**装载偏好之前**装好：`DisplayPrefs.load()` 里要解密磁盘上的
        // `enc:v1:` 密文，也要把老版本的明文 Key 加密回写（一次性迁移）。装晚了就是
        // "先按未配置读一遍、再写一遍明文"——正好把要保护的东西写坏。
        KeyCipherRegistry.install(AndroidKeyCipher())
        // 偏好要在第一帧之前装载，否则主题/显示比例会先闪一下默认值
        DisplayPrefs.store = AndroidPrefsStore(applicationContext)
        DisplayPrefs.load()
        // 兜底：Application 里若再次出现"先 load 后 install"的顺序错误，这里把解不开的凭据救回来。
        // 正常路径下这个调用返回 0（`DisplayPrefs.load()` 早就在 CeresApp 里装好宿主后跑完了）。
        runCatching { DisplayPrefs.reloadSecretsIfUnreadable() }
        // 派生缓存按安装版本分目录：覆盖安装不清 cacheDir，共用根目录会让上一版的

        // 必须在第一个仓库建起来之前注入 —— 仓库构造时就决定了缓存目录。
        // 派生缓存的版本隔离：**只在这里同步注入版本号**（路径判定必须早于第一个仓库构造），
        // 真正的删除动作丢到 IO 线程——`prune` 是 `deleteRecursively`，1 GiB 配额吃满时
        // 手机上要 1–3s，放主线程会卡首帧甚至 ANR。
        runCatching {
            @Suppress("DEPRECATION")
            val code = packageManager.getPackageInfo(packageName, 0).versionCode
            com.ceres.data.local.DiskScope.apply(code.toString())
            Thread {
                runCatching {
                    val base = java.io.File(cacheDir, "ceres-cache")
                    // 港美的目录多下沉两层（`<base>/global/<tag>/v<code>/`），
                    // 只扫 `<base>/v*` 清不到它们 —— 必须一起清，否则旧版港美缓存永远留着。
                    val pruned = com.ceres.data.local.DiskScope.prune(base) +
                        com.ceres.data.local.DiskScope.pruneGlobal(base)
                    val legacy = com.ceres.data.local.DiskScope.pruneLegacyCacheFiles(base)
                    if (pruned > 0 || legacy > 0) {
                        com.ceres.data.diag.RuntimeLog.warn(
                            "scope",
                            "升级到 $code：清掉 $pruned 个旧版本目录 + $legacy 个旧缓存文件",
                        )
                    }
                }
            }.apply { name = "os-prune"; isDaemon = true }.start()
        }
        // 网络四键（超时/重试/并发/仅 Wi-Fi 重活）必须**在第一个仓库建起来之前**灌进数据层：

        applyNetPreferences()
        // 触感反馈：**只注入平台实现**，开关不在这里灌值。
        // 为什么不再灌 `Haptics.enabled`：那是"把偏好复制进单例"的第三处拷贝点（另两处在
        // 设置页与 App 外壳，2026-12-25 已删）。真值由 provider 在每次 fire 时向
        // `DisplayPrefs.hapticFeedback` 求值，第一帧之前也不会有"闪一下默认值"的问题
        // —— 没有 provider 时才退回 `enabled` 兜底，那种环境（离屏探针）本来就没有偏好。

        runCatching {
            com.ceres.ui.data.Haptics.install(HapticAndroid(applicationContext))
        }
        registerNetworkWatch()
        // 自选股要在 AppState 构造前注入，否则首帧拿到的还是内存默认值
        val watchStore = AndroidWatchlistStore(applicationContext)
        // store 是老接口（v1），kv 是新接口（v2 分市场/分类）；两个都注入，
        // 否则港股/美股/期货的自选只存在内存里，进程一退就回默认值。
        WatchlistStorage.store = watchStore
        WatchlistStorage.kv = watchStore
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // 启动 intent 里的那条通知**只在还没消费过时**重新装上：

        //    莫名其妙被弹回预警页；
        //  - 但"首帧前进程就死了、跳转还没消费"这种情况必须把跳转捡回来，所以不能简单用
        //    `savedInstanceState == null` 一刀切 —— 用消费标记（见 [onSaveInstanceState]）。
        if (!(savedInstanceState?.getBoolean(KEY_ALERT_CONSUMED) ?: false)) {
            pendingAlertOpen.value = alertTargetOf(intent)
        }
        // 边到边之后系统仍会在导航栏/手势条区域自动叠一层 scrim（Android 10+ 默认开），
        // 那层 scrim 恰好压在悬浮 dock 底下 → 看起来"底栏还是不透明"。
        // 只是关掉系统替我们画的对比度遮罩，不影响边缘手势，也不影响深色/浅色适配。
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        // 资讯详情用内嵌 WebView：宿主必须在首帧组合前注册，否则第一帧会拿到桌面占位卡
        installWebContentHost()
        // 备份的导出/导入走系统文件选择器：ActivityResultLauncher 必须在 STARTED 之前注册，
        // 所以只能在 onCreate 里创建（晚于此会抛 IllegalStateException）。
        installBackupHost(this)
        // 本地 K 线库的根目录必须是 filesDir（不是 tmpdir，缓存目录会被系统清掉）
        installLocalDb(applicationContext)
        // 基金数据（第三方接口）走自己的子目录 + 自己的缓存，与行情仓库完全隔离
        installFund(applicationContext)
        // 「在浏览器打开」要用 Intent，ui 层拿不到 android.*，只能宿主注入；
        // 不注入时资讯页不渲染这三个入口（不给点了没反应的假按钮）
        installExternalLinks(this)
        // 预警命中的系统通知出口。后台 Worker 在没有 Activity 的进程里已经由
        // CeresApp.onCreate 装过一份（那份 activity = null，不能申请权限）；这里补上 activity，
        // 让「去授权」能在前台真的弹系统权限框。
        installAlertNotifications(applicationContext, this)
        // MiSans 必须在首帧组合前装进 OsFonts：OsTypography 在首次访问时求值，
        // 装晚了第一帧会用系统字体，随后整屏跳字。
        installMiSansFonts(applicationContext)
        // 云雾底是预渲染位图（tools/gen_cloud.py → drawable-nodpi），同样必须首帧前注入
        installCloudAssets(applicationContext)
        com.ceres.data.perf.StartupSignal.mark("setContent")
        setContent {
            // 状态栏/导航栏的**图标颜色**要跟着主题走：`enableEdgeToEdge()` 只按启动那一刻的

            // 结果就会是"浅色主题 + 白图标"（状态栏文字全看不见）。
            // 读 `DisplayPrefs.isDark()` 在组合内求值，所以跟随系统时会随 uiMode 变化自动重算；
            // 用 SideEffect 而不是直接调，是因为写窗口属性属于"提交后生效"的副作用。
            val darkNow = DisplayPrefs.isDark()
            androidx.compose.runtime.SideEffect {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkNow
                    isAppearanceLightNavigationBars = !darkNow
                }
            }

            // 必须在 Compose 里注册（ActivityResultLauncher 只能由 Activity 创建）。
            rememberFileSaveHost(applicationContext)
            // 多市场：modeProvider 读 DisplayPrefs.marketMode，切市场后各屏幕的 rememberData
            // 会因为 key 变化重新取数；缓存 key 带市场 tag，不会串数据。
            //
            // `marketModeProvider` 在文件底部，是一个**顶层 lambda**：偏好是在它**被调用时**
            // 才读的（每次取数，永远最新值），所以 `AppState` 这个 remember 不带 key 是正确的 ——
            // 反过来写成 `remember(DisplayPrefs.marketMode) { AppState(...) }` 是错的：切一次市场
            // 就重建 AppState + SwitchableRepository，把自选/池子/内存镜像全丢。
            // 把 lambda 提到组合外，也让"无 key remember 里读偏好"的扫描能干净地归零（B7）。
            val state = remember { AppState(repo = SwitchableRepository(modeProvider = marketModeProvider)) }
            // 网络恢复回调需要活仓库：写进 Activity 字段，onAvailable 时直接调 onNetworkChanged。
            SideEffect { activeNetRepo = state.repo }
            DisposableEffect(state) { onDispose { if (activeNetRepo === state.repo) activeNetRepo = null } }
            // 从系统通知点进来（冷启动走 onCreate 的 intent、热启动走 onNewIntent）：

            //
            // **必须用可观察状态 + 带键的 LaunchedEffect**：以前是 companion 的 `@Volatile`
            // 字段 + `LaunchedEffect(Unit)`（Unit 键只在首帧跑一次）—— App 存活时从通知栏再点
            // 一条，`onNewIntent` 写了字段却没人消费，页面不跳、目标票不设（接线审查 P2-2）。
            // 消费后立刻置回 null，所以**同一个标的/同一条通知再来一次也还能触发**。
            val alertOpen = pendingAlertOpen.value
            LaunchedEffect(alertOpen) {
                val target = alertOpen ?: return@LaunchedEffect
                pendingAlertOpen.value = null
                alertJumpConsumed = true
                // 从通知点进来时手上没有现价：第三位 0.0 表示「上游没给价」（预警页退回手填/按 byId）
                state.pendingAlertTarget = Triple(target.first, target.second, 0.0)
                state.push(com.ceres.ui.Route.Alerts)
            }
            // 缓存上限：走契约 [com.ceres.data.CacheAdmin] 打到**活仓库**上。
            // 以前那句是"为一个设置 new 一个临时仓库"——那个实例随后就被 GC，配额只存在它自己的
            // RepoCache 里，等于什么都没做（settings 审计里「改完重启回到 1 GiB」的真因）。
            LaunchedEffect(state.repo, DisplayPrefs.cacheQuotaBytes) {
                runCatching { state.repo.cacheAdmin?.setQuotaBytes(DisplayPrefs.cacheQuotaBytes) }
            }
            // In-app stack first (stock detail / search), then fall through to the system behaviour.
            // 页面内部二级导航（如转债详情）先吃返回键，再退路由栈。
            BackHandler(enabled = state.stack.size > 1 || state.backInterceptor != null) { state.handleBack() }
            // AI 分析团队的执行器：协程作用域取组合作用域（界面销毁即取消）。

            // AppState 持有「自选落盘防抖」等长期协程；界面销毁时统一收尾（预览模块每渲一张
            // 会新建一个 AppState，真机上只在 Activity 销毁时触发一次）。
            DisposableEffect(state) { onDispose { runCatching { state.release() } } }
            val analysisScope = rememberCoroutineScope()
            // 引擎是"一次性构造"的对象：用 `remember` 产出**值**、再用 `SideEffect` 写回 state。
            // 以前写成 `remember(x) { state.engine = Engine(...) }`——lambda 返回 Unit，lint 的
            // RememberReturnType 判 Error：这种写法每次重组都会被当成"记得一个 Unit"，
            // 一旦 key 变化就重建引擎，而且**没有任何东西能被记住**。
            val analysisEngine = remember(state.repo, analysisScope) {
                com.ceres.ui.analysis.DefaultAnalysisEngine(state.repo, analysisScope)
            }
            SideEffect { state.analysisEngine = analysisEngine }

            // 预取只在 App 在前台时跑：退到后台立刻停（省流量/省电），回前台续上。
            // 注意用 LocalLifecycleOwner 而不是 ProcessLifecycleOwner —— 后者要额外依赖，
            // 而单 Activity 应用的 Activity 生命周期已经等价。
            //
            // **不能 `state.repo as? HybridRepository`**：`state.repo` 是包装层
            // （`SwitchableRepository`，见 `:140`），那个 cast 恒 null，于是 ON_STOP/ON_START
            // 的 pause/resume 从来没执行过，后台巡检照旧每 15s 打一轮（接线审查 P2-1）。
            // 现在改走包装层的正式入口（`SwitchableRepository.pausePrefetch/resumePrefetch`，
            // data 层 2026-12-27 新增，见 `MarketRouter.kt:549-556`）：它只广播给**已经活起来**的

            // 暂停本身不会为多市场各造一条腿 —— 这里不用按市场遍历，将来 data 层加腿自动跟着走。
            // 巡检块（下一个 LaunchedEffect）仍用 `cnHybridOf`：`startPatrol` 只在 HybridRepository 上。
            val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, state.repo) {
                val repo = state.repo
                val switchable = repo as? com.ceres.data.SwitchableRepository
                // 兜底：直接构造的 HybridRepository（离屏预览/探针）也要能暂停，别半套接线。
                val hybrid = if (switchable == null) cnHybridOf(repo) else null
                if (switchable == null && hybrid == null) {
                    com.ceres.data.diag.RuntimeLog.warn(
                        "lifecycle",
                        "预取生命周期未接线：state.repo 既不是 SwitchableRepository 也解不出 " +
                            "HybridRepository（" + repo.javaClass.simpleName + "）",
                    )
                }
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    when (event) {
                        androidx.lifecycle.Lifecycle.Event.ON_STOP ->
                            switchable?.pausePrefetch() ?: hybrid?.pausePrefetch()
                        androidx.lifecycle.Lifecycle.Event.ON_START ->
                            switchable?.resumePrefetch() ?: hybrid?.resumePrefetch()
                        else -> {}
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            // 保温巡检：App 在前台时每 N 秒把「自选前 20 只 + 当前个股」刷一遍，

            // 参数读 DisplayPrefs，设置页改了立刻生效（LaunchedEffect 的 key 带上它）。
            val patrolOn = DisplayPrefs.prefetchPatrolEnabled
            val patrolSec = DisplayPrefs.prefetchPatrolSeconds
            LaunchedEffect(state.repo, patrolOn, patrolSec) {
                val hybrid = cnHybridOf(state.repo) ?: return@LaunchedEffect
                if (!patrolOn) {
                    hybrid.stopPatrol()
                    return@LaunchedEffect
                }

                com.ceres.data.perf.StartupSignal.awaitSplashDone()
                hybrid.startPatrol(
                    intervalMs = patrolSec * 1000L,
                    watchlist = { state.watchlist },
                    focus = {
                        (state.stack.lastOrNull() as? com.ceres.ui.Route.Stock)?.secid
                    },
                )
            }


            // App 存活期间在后台把简报备好 —— 启动即查 kv（NewsBrief.FRESH_MS=90 分钟新鲜度），
            // 没有新鲜的立刻静默生成一份；已有新鲜的睡到过期再换。失败静默（RETRY_MS=10 分钟后再试），

            // 市场时也照样备着，切回 A 股就有）。与页面自动生成共用 NewsBrief.genLock，不会重复发请求。
            LaunchedEffect(state.repo, DisplayPrefs.analysisUseLlm) {
                if (!DisplayPrefs.analysisUseLlm) return@LaunchedEffect

                com.ceres.data.perf.StartupSignal.awaitSplashDone()
                val cnRepo = (state.repo as? SwitchableRepository)?.repoFor(MarketMode.CN) ?: state.repo
                while (true) {
                    val remain = NewsBrief.freshRemainingMs(NewsBrief.stored(), System.currentTimeMillis())
                    val waitMs = if (remain > 0L) {
                        remain + 1_000L
                    } else {
                        val res = runCatching {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                NewsBrief.ensureFresh(cnRepo, atMs = System.currentTimeMillis())
                            }
                        }
                        res.onSuccess { r ->
                            if (r == null) {
                                android.util.Log.i("NewsBg", "已有新鲜简报（后台/页面刚生成）→ 跳过")
                            } else if (r.ok) {
                                android.util.Log.i("NewsBg", "后台静默生成成功 · ${r.model} · ${r.text.length}字")
                            } else {
                                android.util.Log.w("NewsBg", "后台静默生成失败：${r.error}")
                            }
                        }.onFailure { android.util.Log.w("NewsBg", "后台静默更新异常", it) }
                        val left = NewsBrief.freshRemainingMs(NewsBrief.stored(), System.currentTimeMillis())
                        if (left > 0L) left + 1_000L else NewsBrief.RETRY_MS
                    }
                    delay(waitMs.coerceAtLeast(5_000L))
                }
            }
            // 开屏背景的热力图上色：用**本地库上次快照**的涨跌幅（自选 + 当前市场指数），
            // 不伪造任何数据 —— 首次安装/清缓存时 list 为空，开屏退回不表达涨跌的装饰块。
            // cachedQuotes 是同步的（内存镜像 → 磁盘索引），所以不会拖慢首帧。
            // key 里带 marketMode（B7 同型）：开屏浮层活着的那一两秒里切了市场，热力图要跟着换；
            // 加 key 只是重算一次同步的本地库快照（cachedQuotes 无网络、无索引），代价可忽略。
            val heatPcts = remember(DisplayPrefs.marketMode) {
                runCatching {
                    val mode = com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode)
                    val ids = (state.watchlist + mode.indices.map { it.secid }).distinct()
                    state.repo.cachedQuotes(ids).take(24).map { it.pct }
                }.getOrDefault(emptyList())
            }
            // 开屏浮层：盖在内容之上，内容照常先组合（后台渲染完再淡出），1.5s 起可见
            SplashHost(
                heatPcts = heatPcts,
                isReady = { com.ceres.data.perf.StartupSignal.isReady },
                content = {
                    CeresRoot(
                        state = state,
                        authorAvatar = remember { loadAuthorAvatar(applicationContext) },
                    )
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()

        applyNetPreferences()
        (application as? CeresApp)?.requestSecurityStatus()

        // 否则那行状态会一直停在离开前的样子。回调未注册时是空操作。
        com.ceres.ui.data.AlertNotify.notifyPermissionChanged()
    }


    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == AlertNotifications.REQ_CODE) {
            com.ceres.ui.data.AlertNotify.notifyPermissionChanged()
        }
    }

    override fun onDestroy() {
        // 与 onCreate 的 registerNetworkWatch() 配平：Activity 销毁必须摘掉回调，
        // 否则 ConnectivityManager 持有回调 → 持有 Activity → 泄漏（且回调会打到已销毁的实例上）。
        unregisterNetworkWatch()
        super.onDestroy()
    }

    /** 供 ConnectivityManager 回调用的活仓库引用（由 setContent 的 SideEffect 写入）。 */
    @Volatile
    private var activeNetRepo: com.ceres.data.MarketRepository? = null

    /**
     * 「通知点进来要打开哪只票的预警」。**必须是可观察的 Compose 状态**：
     * 以前是 companion 的 `@Volatile` 字段，组合里的消费点是 `LaunchedEffect(Unit)`（只跑首帧
     * 一次）—— App 存活时从通知栏再点一条，`onNewIntent` 写了字段却没人消费：页面不跳、
     * 目标票不设（接线审查 P2-2）。改成 state 之后，`LaunchedEffect(value)` 会随新通知重启。
     * 消费后置回 null，所以**同一个标的的重复通知也还能再触发一次**。
     */
    private val pendingAlertOpen =
        androidx.compose.runtime.mutableStateOf<Pair<String, String>?>(null)

    /** [pendingAlertOpen] 是否已经被组合消费过（防止重建后把看过的那条通知再弹一次）。 */
    private var alertJumpConsumed = false


    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            syncMetered()
            notifyNetworkChanged()
        }
        override fun onCapabilitiesChanged(
            network: android.net.Network,
            caps: android.net.NetworkCapabilities,
        ) = syncMetered()
        override fun onLost(network: android.net.Network) = syncMetered()
    }

    private fun syncMetered() {
        com.ceres.data.perf.NetPrefs.isMetered = isMeteredNetwork()
    }

    /** 网络恢复/切换：让活仓库清调度冷却并重置通达信连接（见 HybridRepository.onNetworkChanged）。 */
    private fun notifyNetworkChanged() {
        val repo = activeNetRepo ?: return
        runCatching {
            when (repo) {
                is com.ceres.data.SwitchableRepository -> repo.onNetworkChanged()
                is com.ceres.data.HybridRepository -> repo.onNetworkChanged()
            }
        }
    }

    private fun registerNetworkWatch() {
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(networkCallback)
        }
    }

    private fun unregisterNetworkWatch() {
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        }
    }


    private fun applyNetPreferences() {
        runCatching {
            com.ceres.data.perf.NetPrefs.apply(
                timeoutSec = DisplayPrefs.timeoutSec,
                retryCount = DisplayPrefs.retryCount,
                parallelLimit = DisplayPrefs.parallelLimit,
                wifiOnlyHeavy = DisplayPrefs.wifiOnlyHeavy,
            )
            // 计费网络标记由 app 层注入：数据层不许引 android API，但它要据此决定
            // 「仅 Wi-Fi 重活」是否跳过 K 线/资讯/财报这些大流量接口。
            com.ceres.data.perf.NetPrefs.isMetered = isMeteredNetwork()
        }
    }


    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        alertTargetOf(intent)?.let {
            // 新的一条待办：重新打开"未消费"标记，重建时还能把它捡回来。
            alertJumpConsumed = false
            pendingAlertOpen.value = it
        }
    }


    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_ALERT_CONSUMED, alertJumpConsumed)
        super.onSaveInstanceState(outState)
    }

    /** 当前是否在计费网络（移动数据）。未知时按"不计费"处理 —— 宁可多取，不要空屏。 */
    private fun isMeteredNetwork(): Boolean = runCatching {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        cm.isActiveNetworkMetered
    }.getOrDefault(false)

    companion object {
        /** 保存 [alertJumpConsumed] 的 key（Activity 重建时要靠它区分"看过"与"没来得及看"）。 */
        private const val KEY_ALERT_CONSUMED = "ceres.alertOpenConsumed"

        /** 从 intent 里取 `(secid, 显示名)`；不是通知点进来的就返回 null。 */
        private fun alertTargetOf(intent: android.content.Intent?): Pair<String, String>? {
            val secid = intent?.getStringExtra(AlertNotifications.EXTRA_ALERT_SECID) ?: return null
            if (secid.isBlank()) return null
            val name = intent.getStringExtra(AlertNotifications.EXTRA_ALERT_NAME).orEmpty()
            return secid to name
        }
    }
}

/**
 * 关于页的作者头像：assets/author.jpg（原图 640×640，这里已经预缩到 256×256，8KB）。
 * 解码失败就返回 null，关于页会退回纯文字行，不会崩也不会露空框。
 */
private fun loadAuthorAvatar(context: android.content.Context): ImageBitmap? = runCatching {
    context.assets.open("author.jpg").use { stream ->
        BitmapFactory.decodeStream(stream)?.asImageBitmap()
    }
}.getOrNull()

/**
 * 当前市场（CN/HK/US/FUT）的**读取器**，不是快照：每次调用都重新读偏好。
 *
 * 放在顶层而不是写成 `remember { { … } }` 的嵌套 lambda，是为了让「无 key `remember {}` 里
 * 读偏好」这类缺陷（B7）在扫描里能干净地归零：偏好必须在**被调用时**读，而不是在组合时读。
 */
private val marketModeProvider: () -> com.ceres.data.MarketMode = {
    com.ceres.data.MarketMode.fromKey(DisplayPrefs.marketMode)
}

/**
 * App 实际在跑预取/保温巡检的那个仓库（A 股腿）。
 *
 * **必须解包一次**：`state.repo` 是 `SwitchableRepository` 包装层（见 MainActivity 里的构造），
 * 直接 `as? HybridRepository` 恒为 null —— 那正是"退后台不停预取"的老根因（接线审查 P2-1）。
 * 已经在用 `HybridRepository` 的场合（离屏预览 / 探针直接构造）则原样返回。
 *
 * 与 `MarketRepository` 的 `cacheAdmin.perfReports` 同一个口径：
 * `SwitchableRepository` 的注释明写「不许 `as? HybridRepository`」，先 `repoFor(CN)` 再 cast。
 */
private fun cnHybridOf(
    repo: com.ceres.data.MarketRepository,
): com.ceres.data.HybridRepository? {
    val cn = (repo as? com.ceres.data.SwitchableRepository)
        ?.repoFor(com.ceres.data.MarketMode.CN)
        ?: repo
    return cn as? com.ceres.data.HybridRepository
}
