package com.ceres.ui.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ceres.data.localdb.BarsFreshness
import com.ceres.data.localdb.LocalDbBuilder
import com.ceres.data.localdb.LocalDbService
import com.ceres.data.localdb.LocalDbStats as DataLocalDbStats
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.ceres.data.Result
import com.ceres.ui.theme.DisplayPrefs

/**
 * 本地数据库（K 线离线库）在设置页的接线点。
 *
 * **这一层只做转发**：真正的建库装配（TDX 客户端、代码表缓存、限速、批大小、decimal）
 * 全在数据层 [LocalDbService] 里。P0-3 之前这里是"UI 自己 new 行情客户端 + `LocalDbBuilder`"，
 * 与探针 `tools/smoke/.../BuildDbProbe.kt` 各写一份参数，`./tools/arch-check.sh` 的
 * 「ui 不许自己建数据客户端」就是拦这个。
 *
 * 为什么还留这一层：建库器需要**一个可写的根目录**（`filesDir`），而 `ui/` 里禁止碰 `android.*`，
 * 拿不到 `Context`。所以沿用备份那条既有路子（`BackupHost` / `AndroidBackupHost`）：
 * UI 只认这个接口，谁能提供目录谁来实现（`app/` 的 `installLocalDb`）。
 *
 * 预览器与探针用 [HeadlessLocalDbHost]（根目录走 `java.io.tmpdir`），
 * 真机若由宿主注入了带 `filesDir` 的实现，就自动换成那个 —— 见 [LocalDbHosts]。
 */
interface LocalDbHost {

    /** 运行态。**不放在 composition 里**：离开设置页再回来，进度还在，任务也没断。 */
    val session: LocalDbSession

    /**
     * 本地日线（只读）：给"派生矩阵没覆盖的票"现算派生量。
     *
     * 默认实现返回空 = 未接入 —— 与 [barsFor] 的真需求一致：拿不到本地库时这条优化就不发生，
     * 页面照旧把那些票记成"未参与判定"，**不许**假装算过。
     */
    fun barsFor(secids: List<String>): Map<String, com.ceres.data.localdb.LocalDb.ReadResult> = emptyMap()

    /** 建库器不可用的原因（null = 可用）。比如没接存储、目录不可写。 */
    fun unavailableReason(): String?

    /** 重新读索引，把结果写进 [session] 并返回（读不到不是异常，是 `reason`）。 */
    fun refreshStats(): LocalDbStats

    /**
     * 开始建库。档位的**默认值就在这里读** `DisplayPrefs.localDbYears` ——
     * 界面传参时会显式给，但"没传用什么"这件事属于建库器，不属于按钮。
     */
    fun start(years: Int = DisplayPrefs.localDbYears)

    /** 请求取消并停用自动维护；收尾期间不允许重新开始。 */
    fun cancel()


    fun clearDatabase(onResult: (ClearOutcome) -> Unit) {
        onResult(ClearOutcome(ok = false, freedBytes = 0L, message = "数据层暂未提供清空接口"))
    }

    /**
     * 这个 host 到底能不能清。
     *
     * 为什么要单独一个只读标记：设置页**不许画"点了没反应"的按钮**（Lead 裁决 2026-11-26），
     * 所以按钮的存废必须在渲染时就能判定，不能靠"点下去看看返回什么"。
     * 数据层的 `LocalDbService.clear()` 落地后，把它翻成 true 即可，界面无需改动。
     */
    open val canClearDatabase: Boolean get() = false
}

/** 清空本地库的结果。[freedBytes] 只用于回执文案，0 且 ok=true 表示本来就是空的。 */
data class ClearOutcome(val ok: Boolean, val freedBytes: Long, val message: String)

/**
 * [LocalDbStats] 的真身在数据层（`data/localdb/LocalDbService.kt`）——它由 [LocalDbService.stats] 产出，
 * UI 只读不造。这里留个别名，UI 侧既有引用（`LocalDbStats(...)`）不用改。
 */
typealias LocalDbStats = DataLocalDbStats

/** 建库运行态。字段是 Compose state，设置页直接读；由 host 持有，不随组合销毁。 */
/** 一次「开始 / 重试」点击的结局（纯判定，探针直接断言，见 `UIFixBP0Probe`）。 */
enum class StartDecision {
    /** 已经在跑：这次点击**不重开批次**，但要留下"被忽略"的痕迹。 */
    ALREADY_RUNNING,

    /** 起跑前就不可用（代码表拉不到 / 目录不可写）：把原因写进 `startError`。 */
    UNAVAILABLE,

    /** 真正开跑。 */
    START,
}


fun startDecision(running: Boolean, unavailableReason: String?): StartDecision = when {
    running -> StartDecision.ALREADY_RUNNING
    unavailableReason != null -> StartDecision.UNAVAILABLE
    else -> StartDecision.START
}

class LocalDbSession {
    var running by mutableStateOf(false)
        internal set

    /** 最近一次进度回调（真 `Progress`，没有进度时为 null）。 */
    var progress by mutableStateOf<LocalDbBuilder.Progress?>(null)
        internal set

    /** 最近一次跑完的结果；手动取消时 `result.cancelled == true`。 */
    var result by mutableStateOf<LocalDbBuilder.BuildResult?>(null)
        internal set

    /** 结果产生的时间戳（epoch ms），0 = 没跑过。 */
    var finishedAtMs by mutableStateOf(0L)
        internal set

    /** 开始这一轮时的档位（年），结果卡片要按它写「1 年 / 5 年」。 */
    var startedYears by mutableStateOf(1)
        internal set

    /** 这一轮计划建多少只（首帧就有分母，不用等第一次进度回调）。 */
    var planned by mutableStateOf(0)
        internal set

    /** 现状（索引真数）。 */
    var stats by mutableStateOf(LocalDbStats(reason = "正在读取索引…"))
        internal set

    var clearing by mutableStateOf(false)
        internal set
    var autoEnabled by mutableStateOf(true)
        internal set
    var autoError by mutableStateOf<String?>(null)
        internal set
    val busy: Boolean get() = running || stats.maintaining || cancelRequested || clearing

    /** 这一轮开跑前的失败原因（比如代码表拉不到）。 */
    var startError by mutableStateOf<String?>(null)
        internal set


    var attempt by mutableStateOf(0)
        internal set

    /** 最近一次点击「开始/重试」的时刻（epoch ms），0 = 没点过。 */
    var lastAttemptAtMs by mutableStateOf(0L)
        internal set

    /** 因为"已经在跑"被忽略的点击次数（用来把"点了没反应"变成可见计数）。 */
    var ignoredClicks by mutableStateOf(0)
        internal set

    /** 已请求取消，等待数据侧收尾。 */
    var cancelRequested by mutableStateOf(false)
        internal set

    /** 本进程内的库操作说明（「真机数据」/「预览构造」）。 */
    var provenance by mutableStateOf("真机数据")
        internal set

    val failures: List<LocalDbBuilder.Failure>
        get() = result?.failed ?: progress?.failures ?: emptyList()
}

/** 全局唯一入口。宿主（`app/`）可以替换成带 `filesDir` 的实现。 */
object LocalDbHosts {

    @Volatile
    private var installed: LocalDbHost? = null

    /** 兜底实现：根目录取 `ceres.localdb.dir` 系统属性，否则 `java.io.tmpdir/ceres-localdb`。 */
    private val headless: LocalDbHost by lazy { HeadlessLocalDbHost(defaultRoot()) }

    /**
     * 离屏定格用：`CERES_LOCALDB_PREVIEW=running|done` 环境变量（或同名系统属性）会让设置页
     * 装上 [DemoLocalDbHost]。用环境变量而不是路由别名，是因为预览器只把名字传成一条 `Route`，
     * 传不进"定格哪一帧"；而 shell 里 `VAR=1 ./tools/shot.sh …` 最省事。
     *
     * 真机上没人设它 → 永远是 null，走的还是真建库器。
     */
    private val previewStage: String? =
        System.getenv("CERES_LOCALDB_PREVIEW")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("ceres.localdb.preview")?.takeIf { it.isNotBlank() }

    private val demo: LocalDbHost? by lazy { previewStage?.let { DemoLocalDbHost(it) } }

    val current: LocalDbHost get() = installed ?: demo ?: headless

    fun install(host: LocalDbHost?) {
        installed = host
    }


    fun installPreview(stage: String) {
        installed = DemoLocalDbHost(stage)
    }
}

/**
 * 默认根目录：与 `RepoCache.defaultCacheDir()` 同一套办法（`java.io.tmpdir`），
 * 真机上是应用私有缓存目录，桌面预览上是 `/tmp`；`ceres.localdb.dir` 可覆盖（探针用）。
 */
fun defaultLocalDbRoot(): File? = defaultRoot()

private fun defaultRoot(): File? = try {
    val override = System.getProperty("ceres.localdb.dir")?.takeIf { it.isNotBlank() }
    val tmp = System.getProperty("java.io.tmpdir")
    when {
        override != null -> File(override)
        tmp.isNullOrBlank() -> File("ceres-localdb")
        else -> File(tmp, "ceres-localdb")
    }
} catch (t: Throwable) {
    null
}

/**
 * 默认实现：**只做转发**。装配（行情客户端 + 代码表 + `LocalDbBuilder`）全在 [LocalDbService]。
 *
 * 参数（超时 3s、限速 8 只/s、100 只/批）一处定义在数据层，探针与真机共用同一份。
 */
class HeadlessLocalDbHost(
    root: File?,
    private val onAutoChange: (Boolean) -> Unit = {},
    autoEnabled: () -> Boolean = { true },
) : LocalDbHost {

    private val service = LocalDbService.fromContextFilesDir(root)

    override val session = LocalDbSession().also { it.autoEnabled = autoEnabled() }

    /** 先持久化再操作。保存失败时尤其不能先删库，否则下次启动会自动重建。 */
    private fun setAuto(enabled: Boolean): Boolean = try {
        onAutoChange(enabled)
        session.autoEnabled = enabled
        session.autoError = null
        true
    } catch (e: Exception) {
        session.autoError = e.message ?: "自动维护开关保存失败"
        false
    }

    override fun barsFor(secids: List<String>): Map<String, com.ceres.data.localdb.LocalDb.ReadResult> =
        service.barsFor(secids)

    override fun unavailableReason(): String? = service.unavailableReason()

    @Synchronized
    override fun refreshStats(): LocalDbStats {
        val s = try {
            service.stats()
        } catch (e: Exception) {
            LocalDbStats(reason = "读取本地库失败：${e.message ?: e.javaClass.simpleName}")
        }
        session.stats = s
        if (!s.maintaining && !session.running && !service.isRunning()) session.cancelRequested = false
        return s
    }

    override fun start(years: Int) {
        // 先记账：任何一次点击都要留下痕迹（见 `LocalDbSession.attempt` 的注释）。
        session.attempt += 1
        session.lastAttemptAtMs = System.currentTimeMillis()
        val bad = service.unavailableReason()
        when (startDecision(session.busy || service.isRunning(), bad)) {
            StartDecision.ALREADY_RUNNING -> {
                // 运行中不重开批次，但把"这次点击被忽略"写下来：设置页能显示它，
                // 不会出现"点了没反应"（attempt 已在上面 +1）。
                session.ignoredClicks += 1
                clearScope.launch { refreshStats() }
                return
            }
            StartDecision.UNAVAILABLE -> {
                // 原因写进 startError，同时**换一个不同的字符串**让屏上变化可见
                session.startError = if (session.attempt > 1) "$bad（第 ${session.attempt} 次尝试仍失败）" else bad
                return
            }
            StartDecision.START -> Unit
        }
        if (!setAuto(true)) return
        session.running = true
        session.cancelRequested = false
        session.startError = null
        session.progress = null
        session.result = null
        session.finishedAtMs = 0L
        session.startedYears = years
        session.planned = 0
        val job = service.start(years) { p ->
            // 回调在数据层后台线程上；Compose state 的写入是快照安全的，设置页下一帧就读到。
            session.progress = p
            if (session.planned == 0 && service.planned > 0) session.planned = service.planned
        }
        job.invokeOnCompletion {
            session.result = service.lastResult
            service.lastError?.let { session.startError = it }
            session.cancelRequested = false
            session.finishedAtMs = System.currentTimeMillis()
            clearScope.launch {
                try { refreshStats() } finally { session.running = false }
            }
        }
    }

    // 清空本地库：数据层是 suspend（要等批次边界），这里挂在自己的 scope 上，

    private val clearScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val canClearDatabase: Boolean get() = true

    override fun clearDatabase(onResult: (ClearOutcome) -> Unit) {
        if (session.clearing) {
            onResult(ClearOutcome(ok = false, freedBytes = 0L, message = "正在清空，请稍候"))
            return
        }
        if (!setAuto(false)) {
            onResult(ClearOutcome(false, 0L, session.autoError ?: "未能暂停自动维护"))
            return
        }
        session.clearing = true
        clearScope.launch {
            val outcome = when (val r = service.clear()) {
                is Result.Ok -> {
                    session.result = null
                    session.progress = null
                    session.startError = null
                    session.finishedAtMs = 0L
                    session.planned = 0
                    ClearOutcome(ok = true, freedBytes = r.value, message = "已清空")
                }
                is Result.Err -> ClearOutcome(ok = false, freedBytes = 0L, message = r.message)
            }
            refreshStats()
            session.clearing = false
            onResult(outcome)
        }
    }

    override fun cancel() {
        if (!setAuto(false)) return
        session.cancelRequested = true
        service.cancel()
        clearScope.launch { refreshStats() }
    }
}

/**
 * 离屏定格的演示 host：`localdb-running` 显示 40% 进度，`localdb-done` 显示完成结果。
 * 只用真 `Progress`/`BuildResult` 结构，界面打「预览构造」标签，真机不装它。
 */
class DemoLocalDbHost(private val stage: String) : LocalDbHost {

    /**
     * 预览里把清空口径画成"可用"：真机已经有 `LocalDbService.clear()`，样张该显示可点的行
     * （离屏渲染点不了按钮，所以这条路径只影响样张外观，不会真的删任何东西）。
     */
    override val canClearDatabase: Boolean get() = true

    override fun clearDatabase(onResult: (ClearOutcome) -> Unit) {
        // 样张要自洽：真机清空后会 `refreshStats()`（占用归零、`lastDay` 变空），
        // 预览里不跟着改就会出现「提示已清空，可概览还写着 26.3 MB」这种自打脸画面。
        val freed = session.stats.bytes
        session.stats = LocalDbStats(reason = "尚未建立")
        session.autoEnabled = false
        session.running = false
        session.progress = null
        session.result = null
        onResult(ClearOutcome(ok = true, freedBytes = freed, message = "已清空（预览构造，未真的删）"))
    }

    override val session = LocalDbSession().apply {
        provenance = "预览构造"
        startedYears = 1
        planned = 5620
        stats = LocalDbStats(
            dataset = "bars-day-all-raw",
            codes = 4126,
            bytes = 26_342_912L,
            lastDay = "2026-12-16",
            targetDay = "2026-12-16", universe = planned, current = 2246,
            exempt = 0, failed = 2, unknown = 0,
        )
    }

    override fun unavailableReason(): String? = null

    override fun refreshStats(): LocalDbStats = session.stats

    override fun start(years: Int) = Unit

    override fun cancel() = Unit

    init {
        val failures = listOf(
            LocalDbBuilder.Failure("1.688981", "连接超时（3000ms）", BarsFreshness.Action.FULL_RELOAD),
            LocalDbBuilder.Failure("0.300750", "服务器返回空数据", BarsFreshness.Action.FULL_RELOAD),
        )
        when (stage) {
            "idle" -> session.stats = LocalDbStats(reason = "尚未建立")
            "paused" -> session.autoEnabled = false
            "maintaining" -> session.stats = session.stats.copy(
                maintaining = true, maintenanceNote = "正在补齐日线 · 已处理 2248/5620 只",
            )
            "error" -> session.stats = session.stats.copy(maintenanceNote = "代码表拉取失败：连接超时")
            "running" -> {
                session.running = true
                session.progress = LocalDbBuilder.Progress(
                    done = 2248,
                    total = 5620,
                    bytes = session.stats.bytes,
                    etaMs = 7 * 60_000L,
                    lastError = failures.last().reason,
                    skipped = 1980,
                    fetched = 266,
                    failures = failures,
                    cancelledAt = -1,
                    ratePerSec = 7.2,
                )
            }
            "done" -> {
                session.result = LocalDbBuilder.BuildResult(
                    total = 5620,
                    done = 5620,
                    skipped = 5330,
                    fetched = 286,
                    barsWritten = 69_784,
                    bytes = 36_700_160L,
                    bytesDelta = 1_824_000L,
                    failed = failures,
                    exempt = listOf("预览豁免"),
                    unknown = listOf("预览待核实"),
                    cancelled = false,
                    elapsedMs = 11 * 60_000L + 24_000L,
                )
                session.finishedAtMs = 1_797_408_000_000L
                session.stats = LocalDbStats(
                    dataset = "bars-day-all-raw",
                    codes = 5620,
                    bytes = 36_700_160L,
                    lastDay = "2026-12-16",
                    targetDay = "2026-12-16", universe = 5620, current = 5616,
                    exempt = 1, failed = 2, unknown = 1,
                )
            }
        }
    }
}
