package com.ceres.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.ceres.data.HybridRepository
import com.ceres.data.MarketRepository
import com.ceres.data.SwitchableRepository
import com.ceres.data.perf.Pools
import com.ceres.ui.AppState
import com.ceres.data.SourceAdmin
import com.ceres.data.perf.DayPolicy
import com.ceres.data.perf.Cadence
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.ceres.data.perf.RuntimeLog
import com.ceres.ui.theme.OsShapes
import androidx.compose.material3.HorizontalDivider

// 由 SettingsScreen.kt 拆出（同 package internal 可见，行为不变）。


@Composable
internal fun ComputeGroup() {
    val pal = Pal.current
    var caps by remember { mutableStateOf<com.ceres.ui.perf.DeviceCaps.Info?>(null) }
    var showCaps by remember { mutableStateOf(false) }

    GroupCard {
        SwitchRow(
            icon = Icons.Filled.Bolt,
            title = "并行计算（多线程）",
            subtitle = "批量打分与指标包走固定线程池；关闭后改单线程，省电但慢约 5–10 倍",
            checked = DisplayPrefs.parallelCompute,
            tint = pal.accent,
        ) {
            DisplayPrefs.parallelCompute = it
            DisplayPrefs.save()
        }
        Hairline()

        // 默认关不是保守，是可测的——5585 行下 GPU 0.173ms vs CPU 0.082ms。
        // 副标题给的数字必须是**探测出来的真值**，不能写死。
        //
        // ★ 2026-12-05 修闪退：原来这里是 `remember { GpuCompute.status }` —— 即在 **Compose 组合线程**
        // 里直接做"dlopen 9 条候选路径 + dlsym 21 个符号 + 枚举平台设备 + JIT 编译内核"。

        // 现在：组合期只读**已缓存**的探测结果；真探测在 IO 线程跑一次，探完再刷新界面。
        var gpu by remember { mutableStateOf(com.ceres.ui.perf.GpuCompute.cached) }
        LaunchedEffect(Unit) {
            if (gpu == null) {
                withContext(Dispatchers.IO) { com.ceres.ui.perf.GpuCompute.probeBlocking() }
                gpu = com.ceres.ui.perf.GpuCompute.cached
            }
        }
        // 探测尚未完成时不许冒充"不可用"（那会把"还没测"说成"这台机器不行"）。
        val gpuReady = gpu != null
        val gpuAvail = gpu?.available == true
        val gpuDetail = gpu?.detail ?: "正在后台探测厂商 OpenCL 驱动…"
        SwitchRow(
            icon = Icons.Filled.DeveloperBoard,
            title = "GPU 计算（OpenCL）",
            subtitle = if (gpuAvail) {
                "已探测到：" + gpuDetail.take(60) + "｜开启后每次量化扫描都会走 GPU｜" +
                    com.ceres.ui.perf.GpuCompute.counters.summary()
            } else if (!gpuReady) {
                gpuDetail
            } else {
                "不可用：" + gpuDetail.take(120)
            },
            tint = pal.accent,

            checked = DisplayPrefs.gpuCompute && gpuAvail,
        ) {
            DisplayPrefs.gpuCompute = it
            DisplayPrefs.save()
        }
        Hairline()
        // 量化成品记忆的**生产侧计数器**（2026-12-13）：能不能"点进去不重扫"，
        // 看这两个数就够了——命中在涨说明成品被复用，未命中一直涨说明条件在变（正常）
        // 或记忆没生效（异常）。与 GPU 那行同一个口径：给数，不给感觉。
        Text(
            com.ceres.ui.quant.QuantMemo.line() + "｜条件/排序/市场变了才重算",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        )
        Hairline()
        ActionRow(
            icon = Icons.Filled.Memory,
            title = "设备算力探测",
            subtitle = if (showCaps) "点一下收起" else "看清 CPU 核数 / GPU 型号 / 是否具备 NNAPI 运行时",
            tint = Color(0xFF3B82F6),
        ) {
            if (!showCaps) caps = runCatching { com.ceres.ui.perf.DeviceCaps.probe() }.getOrNull()
            showCaps = !showCaps
        }
        caps?.let { info ->
            if (showCaps) {
                Text(
                    info.report,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                )
                Text(
                    "GPU 计算走的是厂商 libOpenCL（dlopen，不链接，所以找不到也只是「不可用」不会崩）。"
                        + "NPU 仍不可用：Hexagon/APU 只能经 NNAPI 或厂商 SDK，本项目不引入 ML 依赖。"
                        + "证据与实测数字见 docs/gpu-opencl-vulkan.md。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 12.dp),
                )
            }
        }
    }

}

/**
 * perf 报告：**只走契约**。
 *
 * 以前这里是 `(repo is SwitchableRepository) … as? HybridRepository` 再逐个问
 * `memoryReport()/residentReport()/patrolReport()` —— 违反 arch R6（UI 不许认识具体仓库），
 * 而且"哪些计数存在"这种 know-how 被搬进了 UI。现在数据层给一段
 * `CacheAdmin.perfReports()`，UI 只渲染文本。
 *
 * 线程池与池上限仍读 `Pools`：那是**进程级**真值（与数据源无关），Mock/港美腿也成立。
 */
internal fun readPerfReports(repo: MarketRepository): PerfReports = PerfReports(
    reports = runCatching { repo.cacheAdmin?.perfReports() }.getOrNull()?.trim().orEmpty(),
    threads = runCatching { Pools.report() }.getOrNull()?.trim().orEmpty(),
    pools = runCatching { Pools.summaryLine() }.getOrNull()?.trim().orEmpty(),
)

@Composable
internal fun PerfSection(state: AppState, expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current
    var perfTick by remember { mutableIntStateOf(0) }
    // 只在这里读一次：报告是瞬时快照，不进 remember 缓存，点「刷新」才重取
    val reports = remember(perfTick) { readPerfReports(state.repo) }
    // 内存 RSS / 800MB 目标 + 预取队列（perf 提供口径：`HybridRepository.cacheAdminLine()`）。
    // 拿不到就整行不显示 —— 预览用的 Mock 没有这些计数，显示 "0 MB" 才是骗人的。
    val memLine = remember(perfTick) {
        runCatching { state.repo.cacheAdmin?.memoryLine() }.getOrNull()?.takeIf { it.isNotBlank() }
    }
    // 诊断日志三件：开关、慢请求阈值、"导出的那一段文本"。
    // 开关状态直接映射 RuntimeLog.enabled（默认 false）；导出按钮点一次生成一次，不自动刷新。
    var logOn by remember { mutableStateOf(com.ceres.data.perf.RuntimeLog.enabled) }
    var slowMs by remember { mutableIntStateOf(com.ceres.data.perf.RuntimeLog.slowMs.toInt()) }
    var logDump by remember { mutableStateOf("") }
    // 复制回执（"已复制 27 行 / 12.4 KB"）。Android 13+ 复制后系统自己会弹提示，我们只在页内回报，
    // 不再叠 Snackbar —— 叠了就是两条提示刷屏。
    var logCopied by remember { mutableStateOf("") }
    var logSaved by remember { mutableStateOf("") }
    var derivedRebuildMsg by remember { mutableStateOf("") }
    val diagScope = rememberCoroutineScope()
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current

    CollapsibleSection(
        title = "性能与内存",
        expanded = expanded,
        onToggle = onToggle,
        summary = reports.headline,
        trailing = {
            Text(
                // 三个区块曾共用同一个动作名「重读统计」（UI 审计 UI-B-102），点哪个都不知道读的是什么
                "重读性能统计",
                style = MaterialTheme.typography.labelMedium,
                color = pal.accent,
                modifier = Modifier
                    .clip(OsShapes.pill)
                    .clickable { perfTick++ }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        },
    ) {
        if (reports.isEmpty) {
            GroupCard {
                NoticeBlock(
                    Icons.Filled.Info,
                    "没有性能报告",
                    // 口径（lead M3）：不写"某市场不提供"，只写"这次没取到" —— 数据源换了就有了
                    "本次没有取到性能统计：模拟数据与港美股腿没有 perf 采样（不是被开关关掉了）。",
                    Color(0xFF9CA3AF),
                )
            }
        } else {

            // 只有实时腿（HybridRepository）给得出，拿不到时整块不画。
            if (memLine != null) {
                GroupCard {
                    PerfBlockHead(
                        Icons.Filled.Memory,
                        "内存与预取",
                        "超 600MB 淘汰缓存、720MB 停预取、800MB 清内存缓存（磁盘不动）",
                        pal.accent,
                    )
                    MonoBlock(memLine)
                }
                Spacer(Modifier.height(12.dp))
            }
            if (reports.reports.isNotEmpty()) {
                PerfCard(
                    Icons.Filled.Memory,
                    "性能报告",
                    "内存预算 · 常驻镜像 · 预取巡检（数据层口径，UI 不重算）",
                    pal.accent,
                    reports.reports,
                )
            }
            if (reports.threads.isNotEmpty() || reports.pools.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                GroupCard {
                    if (reports.threads.isNotEmpty()) {
                        // 池数量必须数出来（UI 审计 UI-B-063）：写死"四个"而正文列了五个

                        PerfBlockHead(
                            Icons.Filled.Bolt,
                            "线程池",
                            "${poolCount(reports.threads)} 个 os-* 池的活跃/队列/完成数",
                            Color(0xFF2DD4BF),
                        )
                        MonoBlock(reports.threads)
                    }
                    if (reports.threads.isNotEmpty() && reports.pools.isNotEmpty()) Hairline()
                    if (reports.pools.isNotEmpty()) {
                        PerfBlockHead(Icons.Filled.Memory, "池上限", "按阻塞形态切池，不是全用 IO 池", Color(0xFF2DD4BF))
                        MonoBlock(reports.pools)
                    }
                }
            }
            // 算力与并行（原「实验」组，2026-12-04 并进来）：多线程是真开关，

            Spacer(Modifier.height(12.dp))
            ComputeGroup()

            Spacer(Modifier.height(12.dp))
            GroupCard {
                PerfBlockHead(
                    Icons.Filled.Article,
                    "诊断日志",
                    "网络 / 缓存 / 磁盘 / 解析分类计时；关着时零开销",
                    Color(0xFF8B5CF6),
                )
                Hairline()
                SwitchRow(
                    icon = Icons.Filled.Article,
                    title = "记录运行时日志",
                    subtitle = "环形缓冲 4000 条（约 200KB）；关闭后只在热路径多一次布尔判断",
                    tint = Color(0xFF8B5CF6),
                    checked = logOn,
                    onChange = {
                        logOn = it
                        com.ceres.data.perf.RuntimeLog.enabled = it
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.Schedule,
                    title = "慢请求阈值",
                    options = listOf(250, 500, 1000),
                    selected = slowMs,
                    label = { "${it}ms" },
                    tint = Color(0xFF8B5CF6),
                    onSelect = {
                        slowMs = it
                        com.ceres.data.perf.RuntimeLog.slowMs = it.toLong()
                    },
                )
                Hairline()
                ActionRow(
                    icon = Icons.Filled.ContentCopy,
                    title = if (logOn) "导出日志到剪贴板" else "导出日志（先打开记录）",
                    subtitle = when {
                        !logOn -> "关闭状态下没有记录可导出"
                        logCopied.isNotEmpty() -> logCopied
                        else -> "版本 · 机型 · 开关与阈值 · 逐行耗时"
                    },
                    tint = if (logOn) {
                        if (logCopied.isNotEmpty()) Color(0xFF22C55E) else pal.accent
                    } else Color(0xFF9CA3AF),
                    onClick = {
                        if (!logOn) return@ActionRow
                        val body = buildDiagnosticExport(logOn, slowMs)
                        logDump = body
                        val copied = runCatching {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(body))
                            true
                        }.getOrDefault(false)

                        val noHits = runCatching { com.ceres.data.perf.IOAudit.snapshot().isEmpty() }.getOrDefault(false)
                        logCopied = if (copied) {
                            if (noHits) {
                                "已复制头部信息（本次还没有记录，刷新几屏再导）"
                            } else "已复制 ${body.count { it == '\n' } + 1} 行 / ${formatKb(body.toByteArray(Charsets.UTF_8).size)} —— 直接粘贴发给开发者"
                        } else {
                            "复制失败：已改为页内预览（长按下方文字手动复制）"
                        }
                    },
                )
                Hairline()

                // 派生矩阵重建（GPU 路径），日志里才采得到 gpu-matrix 事件；矩阵已存在时普通筛选不会重建。
                ActionRow(
                    icon = Icons.Filled.Memory,
                    title = "重建派生矩阵（GPU 自检）",
                    subtitle = derivedRebuildMsg.ifEmpty { "强制重建一次全市场派生矩阵；GPU 回退/失败原因会写进下面的导出日志" },
                    tint = if (derivedRebuildMsg.isNotEmpty()) Color(0xFF22C55E) else pal.accent,
                    onClick = {
                        if (derivedRebuildMsg.startsWith("正在")) return@ActionRow
                        derivedRebuildMsg = "正在提交…"
                        diagScope.launch {
                            val r = state.repo.derivedRebuild()
                            derivedRebuildMsg = when (r) {
                                is com.ceres.data.Result.Ok -> "已提交：${r.value}（等约 10–30 秒后导出日志）"
                                is com.ceres.data.Result.Err -> "失败：${r.message}"
                            }
                        }
                    },
                )
            }
            if (logOn) {
                Hairline()


                ActionRow(
                    icon = Icons.Filled.Download,
                    title = "导出为文件（.txt）",
                    subtitle = if (logSaved.isNotEmpty()) logSaved else "系统会弹出保存位置：下载 / 文档 / U 盘任选",
                    tint = if (logSaved.isNotEmpty()) Color(0xFF22C55E) else pal.accent,
                    onClick = {
                        val body = buildDiagnosticExport(logOn, slowMs)
                        val name = "ceres-diag-" + com.ceres.data.clock.MarketClock.now().date + ".txt"


                        val hostMissing = com.ceres.ui.data.FileSaveRegistry.host == null
                        val ok = com.ceres.ui.data.FileSaveRegistry.save(name, body)
                        logSaved = if (ok) {
                            "已拉起保存（选目录后写入 $name）"
                        } else {
                            runCatching { clipboard.setText(androidx.compose.ui.text.AnnotatedString(body)) }
                            if (hostMissing) {
                                "没有可用的系统保存器，已改为复制到剪贴板"
                            } else {
                                "保存被取消，已改为复制到剪贴板"
                            }
                        }
                    },
                )
            }
            if (logDump.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                GroupCard {
                    PerfBlockHead(
                        Icons.Filled.Description, "日志预览",
                        "已同时放进剪贴板；下面只是首几行，完整内容粘贴出来即可",
                        Color(0xFF8B5CF6),
                    )
                    MonoBlock(logDump.take(1600))
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "数字来自数据层 CacheAdmin.perfReports()（MemoryBudget / ResidentMirror / 巡检）与进程级 Pools，全部只读；UI 不重算。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            )
        }
    }
}

/**
 * 给回传给开发者的那份文本加头：版本 / 导出时间 / 开关与阈值，再接 [com.ceres.data.perf.RuntimeLog.dump]。
 *
 * 为什么头写在 UI 侧而不是 RuntimeLog 里：`data/` 拿不到 `APP_VERSION`，而这份头的唯一用途
 * 就是让开发者一眼看出"这是哪个版本的哪一轮"。
 */
internal fun buildDiagnosticExport(logOn: Boolean, slowMs: Int): String = buildString(2048) {
    appendLine("=== 开市 · 诊断日志（设置页导出）===")
    appendLine("版本：$APP_VERSION")
    appendLine("导出时间：" + java.time.LocalDateTime.now().toString().replace('T', ' ').take(19))
    appendLine("开关：记录=$logOn · 慢请求阈值=${slowMs}ms")
    // 凭据是密文落盘的，但"这台机器到底有没有真加密"决定了一条 Key 解不开时该怎么解释

    appendLine(com.ceres.ui.data.KeyCrypto.diagnosticLine())

    runCatching { appendLine("节拍：" + com.ceres.data.perf.Cadence.summaryLine()) }
    appendLine("说明：把下面全文粘贴回给我们即可，不含任何账号密码。")
    appendLine()
    append(com.ceres.data.perf.RuntimeLog.dump())
    // 界面上撤掉的「数据集 × 腿」与「请求上下文」原样补在这里：

    //
    // ⚠ 两个 RuntimeLog 别搞混（1.9.x 排查踩过）：`com.ceres.data.perf.RuntimeLog` 是
    // 线程/耗时审计，`page`/`gate`/`leg` 这些结构化事件记在 `com.ceres.data.diag.RuntimeLog`
    // （`Kind.REQ/GATE/LEG`）。上面 `append(dump())` 用的是 perf 那个，所以「页面请求上下文」
    // 必须显式读 diag 那个 —— 否则这一段永远是空的，而空段会让排查的人以为管线没跑。
    appendLine()
    appendLine("=== 页面请求上下文（page · diag.RuntimeLog Kind.REQ）===")
    runCatching {
        val reqs = com.ceres.data.diag.RuntimeLog.recent(
            kind = com.ceres.data.diag.RuntimeLog.Kind.REQ,
            limit = 10,
        ).asReversed()
        if (reqs.isEmpty()) {
            appendLine("（本次没有 page 事件：没有页面调用过 pageBundle，或日志已被清空）")
        } else {
            for (e in reqs) {
                appendLine(
                    "  [" + java.time.LocalDateTime.ofInstant(
                        java.time.Instant.ofEpochMilli(e.ts),
                        // R9-TZ：设备时区 → GMT 真机上性能日志的时刻整片错 8 小时。
                        com.ceres.data.clock.MarketClock.ZONE.toZoneId(),
                    ).toString().substringAfter('T').take(8) + "] page=" + e.api + " " + e.detail +
                        (if (e.ms > 0) " · " + e.ms + "ms" else "") +
                        (if (e.ok) "" else " · ⚠失败"),
                )
            }
        }
    }.onFailure { appendLine("（读取 page 事件失败：" + it.message + "）") }


    // 有没有走 GPU、哪一步失败（compute=null / 抽样不一致哪列 / 抛异常 / 回退 CPU）。
    appendLine()
    appendLine("=== GPU 派生矩阵（gpu-matrix · derived-matrix · diag.RuntimeLog）===")
    runCatching {
        val gc = com.ceres.ui.perf.GpuCompute.cached
        appendLine("GpuCompute.cached：" + (gc?.let { "available=${it.available} · ${it.detail}" } ?: "null（未探测）"))
        appendLine("PanelAccel.lastPath：" + com.ceres.data.localdb.PanelAccel.lastPath)
        // 必须扫全环形缓冲再过滤：只取 recent(400) 会被后续大量 NET 事件挤掉早期的 gpu-matrix 记录，
        // 变成「没构建过」的假结论（2026-12-22 首次实机导出踩到）。
        val gs = com.ceres.data.diag.RuntimeLog.recent(limit = 50_000)
            .filter { it.api == "gpu-matrix" || it.api == "derived-matrix" }
            .take(60)
        if (gs.isEmpty()) {
            appendLine("（本次没有 gpu-matrix 事件：派生矩阵还没构建过，或已存在时不会重建）")
        } else {
            for (e in gs.asReversed()) {
                val hhmmss = java.time.LocalDateTime.ofInstant(
                    java.time.Instant.ofEpochMilli(e.ts),
                    com.ceres.data.clock.MarketClock.ZONE.toZoneId(),
                ).toString().substringAfter('T').take(8)
                appendLine("  [$hhmmss] ${e.kind.name} ${if (e.ok) "ok" else "ERR"} ${e.api} · ${e.detail}" +
                    (if (e.ms > 0) " · ${e.ms}ms" else ""))
            }
        }
    }.onFailure { appendLine("（读取 gpu-matrix 事件失败：" + it.message + "）") }

    // 今日策略：刷新档位到底被"收紧"成了多少，只有 DayPolicy 知道，UI 不复制判断。
    appendLine()
    appendLine("=== 今日刷新策略（refresh · DayPolicy）===")
    runCatching {
        appendLine(com.ceres.data.perf.DayPolicy.summary().take(1600))
    }.onFailure { appendLine("（读取当日策略失败：" + it.message + "）") }

    // 胜出统计：`requests` 是真发出去的、`wins` 是成为最终返回值的，比值就是命中率；
    // `refused` 单独列（自家闸门挡掉的，不算源失败）。这三列是"腿到底有没有被用"的唯一证据。
    appendLine()
    appendLine("=== 数据集 × 腿 · 胜出统计（win / fill）===")
    var legsTotal = 0
    var legsUnusable = 0
    runCatching {
        com.ceres.data.SourceAdmin.legs().forEach { d ->
            appendLine("[" + d.datasetLabel + " · " + d.dataset + "]")
            d.legs.forEach { l ->
                legsTotal++
                if (!l.usable) legsUnusable++
                val rate = if (l.samples <= 0) "未测" else (l.successRate * 100).toInt().toString() + "%(" + l.samples + ")"
                // 三元（win / fill / 命中率）读起来会自相矛盾：4/5 → 100% —— 因为在
                // "同批另一条腿先赢"的那 1 次不算没命中（分母是 5−1=4）。`h=` 就是那个缺口，
                // 不写出来，看日志的人只会以为统计错了。
                val win = if (l.requests <= 0) {
                    "win=0/fill=0"
                } else {
                    "win=" + l.wins + "/fill=" + l.requests +
                        (if (l.hedged > 0) "(h=" + l.hedged + ")" else "") +
                        "/命中率=" + (if (l.hitRate < 0.0) "—" else (l.hitRate * 100).toInt().toString() + "%")
                }
                appendLine(
                    "  - " + l.id + "（" + l.label + "） · " + l.bucket + " · " + win + " · 成功率 " + rate +
                        (if (l.avgMs > 0) " · " + l.avgMs + "ms" else "") +
                        (if (l.refused > 0) " · 被拒 " + l.refused + " 次" else "") +
                        (if (l.transport.isNotBlank()) " · " + l.transport else "") +
                        (if (l.usable) "" else " · 不可用：" + (l.usableReason ?: "未说明")) +
                        (if (l.cooldownMs > 0) " · 冷却 " + (l.cooldownMs / 1000) + "s" else "") +
                        (if (l.rejectReason.isNullOrBlank()) "" else " · 最近失败：" + l.rejectReason),
                )
            }
        }
    }.onFailure { appendLine("（读取腿表失败：" + it.message + "）") }

    // 自检结论：只放**能判真假**的不变量（不打印"看起来还行"），每条失败都点名是哪条。
    // 判据：win<=fill、命中率与 win/fill 自洽、腿表非空、凭据诊断行非空。
    appendLine()
    appendLine("=== 自检结论 ===")
    var pass = 0
    val problems = ArrayList<String>()
    fun expect(name: String, ok: Boolean) {
        if (ok) pass++ else problems.add(name)
    }
    runCatching {
        val groups = com.ceres.data.SourceAdmin.legs()
        expect("腿表非空（SourceAdmin.legs() 可读）", groups.isNotEmpty())
        var winLeFill = true
        var rateConsistent = true
        for (g in groups) {
            for (l in g.legs) {
                if (l.wins > l.requests) winLeFill = false
                // 口径必须与数据层 `SourceAdmin.legOf` 的 `hitRate` 一致：
                //   n <= 0        → -1（没有样本）
                //   n - h <= 0    → 0.0（发了 N 次但一次都没赢，那是 0% 不是"没被调用"）
                //   否则           → wins / (n - h)
                // 旧版自检拿 `wins / requests` 当期望，凡是出现过"被顺位顶掉"的腿都会假红
                // （4/5 报 100% 与 4/5=80% 冲突）——这不是数据错，是自检算错。
                if (l.requests > 0 && l.hitRate >= 0.0) {
                    val denom = l.requests - l.hedged
                    val expected = if (denom <= 0) 0.0 else l.wins.toDouble() / denom.toDouble()
                    if (kotlin.math.abs(expected - l.hitRate) > 0.02) rateConsistent = false
                }
            }
        }
        expect("每条腿 win <= fill（胜出不会多于真请求）", winLeFill)
        expect("命中率与 win/(fill−hedged) 自洽（容差 2%）", rateConsistent)
        expect("凭据诊断行可用", com.ceres.ui.data.KeyCrypto.diagnosticLine().isNotBlank())
    }.onFailure {
        problems.add("读取腿表异常：" + it.message)
    }
    problems.forEach { appendLine("  [FAIL] " + it) }
    appendLine("  腿 " + legsTotal + " 条 · 当前不可用 " + legsUnusable + " 条 · 不变量失败 " + problems.size + " 条")
    appendLine("RESULT pass=" + pass + " fail=" + problems.size)
}

/**
 * 字节数 → "12.4 KB"。日志以 ASCII 为主，按 UTF-8 粗估足够。
 * 口径在 `Units.fmtBytes`（显示层不许自己拼 `String.format`，见 `tools/format_check.py` R1）。
 */
/** [bytes] 是**字节数**，不是字符数（R4 C-18：中文 UTF-8 一字 3 字节，拿字符数当字节会把 KB 数报小一半）。 */
internal fun formatKb(bytes: Int): String =
    com.ceres.data.units.Units.fmtBytes(bytes.toLong())

/** 一张报告卡：标题行 + 等宽正文块。 */
@Composable
internal fun PerfCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    body: String,
) {
    GroupCard {
        PerfBlockHead(icon, title, subtitle, tint)
        MonoBlock(body)
    }
}

@Composable
internal fun PerfBlockHead(icon: ImageVector, title: String, subtitle: String, tint: Color) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconWell(icon, tint)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 0.6dp 分隔线（各文件私有，理由见其它 Settings* 文件同名注释）。 */
@Composable
private fun Hairline() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}

/**
 * perf 的一组报告串。**全部容错**：拿不到就是空串，对应卡片整块不渲染。
 *
 * 为什么允许空：`state.repo` 在生产是 [SwitchableRepository]，A 股腿通常是 [HybridRepository]；
 * 切到港股/美股时腿是 `GlobalRepository`，预览里是 Mock —— 这些都没有 perf 统计，
 * 与其显示「0 / 0」让人误读成"内存没占用"，不如不显示。
 */
internal data class PerfReports(
    /** 数据层一次给全的三段报告（内存预算 / 常驻镜像 / 预取巡检），**不再由 UI 拼**。 */
    val reports: String,
    val threads: String,
    val pools: String,
) {
    val isEmpty: Boolean get() = reports.isEmpty() && threads.isEmpty()

    /** 收起时的一行摘要：优先用第一行「堆上限 …」。 */
    val headline: String
        get() = reports.lineSequence().firstOrNull()?.trim()?.take(28)?.ifEmpty { null }
            ?: "性能报告 / 线程池"
}

/** 线程池块里有几行（`MonoBlock` 的原文是"每个池一行"，空行不算）——口径从数据本身数，不写死。 */
internal fun poolCount(threadsBlock: String): Int =
    threadsBlock.lineSequence().count { it.isNotBlank() && it.contains("os-") }
