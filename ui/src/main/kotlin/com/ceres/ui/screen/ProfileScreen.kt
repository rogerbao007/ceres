package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Paid
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Api
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import com.ceres.ui.AppState
import com.ceres.ui.Markets
import com.ceres.ui.Route
import com.ceres.ui.marketHasCnOnly
import com.ceres.data.SourceAdmin
import com.ceres.data.perf.DayPolicy
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.SwapVert
import com.ceres.ui.component.AppMark
import com.ceres.ui.component.NumText
import com.ceres.ui.component.SectionHeader
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.data.LocalDbHosts
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.filled.Speed
import kotlinx.coroutines.launch
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.glassSurface
import com.ceres.ui.theme.OsMetrics


@Composable
fun ProfileScreen(state: AppState) {
    val pal = Pal.current
    LazyColumn(
        Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 112.dp),
    ) {
        item {
            Text("我的", fontSize = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
            Spacer(Modifier.height(14.dp))
        }

        item {

            // 现在压成一行（图标 + 名称 + 版本），自选/预警/分组三个数字挪到「常用」标题右侧 ——

            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(com.ceres.ui.theme.OsShapes.panel)
                    .background(Brush.linearGradient(listOf(pal.heroSurface, MaterialTheme.colorScheme.surfaceContainerLow)))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {

                    // 视觉（热力图底 + 白折线 + 金点），不额外维护一张位图。
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(Color(0xFF0B0C0E)),
                        contentAlignment = Alignment.Center,
                    ) {
                        AppMark(Modifier.size(30.dp), simplified = true)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("谷神星", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        // 版本号与数据源都走实时口径。「4 源自动切换」这句在 1.9.x 已经不准
                        // （`SourceRegistry.ALL` 现在 19 条、报价候选 7 条腿），改成随真实状态变化的两段。
                        Text(
                            "v$APP_VERSION · ${sourceHeadline()} · ${extraSourceHeadline()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        // ── 状态：三行只读真值（数据源 / 缓存与内存 / 本地 K 线库）。


        // 全部只读，不放按钮 —— 「我的」页不放开关是 2.2 轮定下的规矩。
        item {
            // 口径写在**小节标题**上，不挂在卡片标题上（UI 审计 UI-A-013）：
            // 实测「本地 K 线库（A 股）」在 393dp 下会被省略号吃掉成「本地 K 线库（A …」，
            // 一个自报口径的标签自己先被截断，比不标更糟。
            SectionHeader(
                if (DisplayPrefs.marketMode != com.ceres.data.MarketMode.CN.name) "状态 · A 股口径" else "状态",
            )
            SettingsGroup {
                statusRows(state).forEachIndexed { index, row ->
                    if (index > 0) Divider()
                    StatusRow(row)
                }
                Divider()
                ProbeStatusRow(state)
            }
            Spacer(Modifier.height(18.dp))
        }


        // 切换改的是数据源与自选本，属于"我在看哪个市场"这种身份级状态，放在个人页比埋在二级页合适。
        item {
            SectionHeader("市场")
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RowIcon(Icons.Filled.Language, Color(0xFF2E7DFF))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("当前市场", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                marketConsequence(DisplayPrefs.marketMode),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    SegmentedRow(
                        options = MarketKeys,
                        selected = DisplayPrefs.marketMode,
                        label = { Markets.label(it) },
                        compact = true,
                        onSelect = {
                            // 切市场是"整页数据都换了"级别的事：确认档触感，并且只在真的换了才震
                            // （重复点当前市场不该有反馈）。市场切换会重建仓库，震动要在重建前发。
                            if (it != DisplayPrefs.marketMode) com.ceres.ui.data.Haptics.confirm()
                            state.setMarket(it, navigate = false)
                        },
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }

        // ── 常用：只留真正没有别处入口的两项。
        // AI 分析团队已在自选页标题栏、量化策略已在 dock 第三个 tab，

        item {
            SectionHeader("常用") {
                // 自选 / 预警两个数字必须一直在页面上：这是"数据有没有拉回来"的第一眼依据。
                StatPair("自选", "${state.watchlist.size}", "预警", "${state.alerts.count { it.enabled }} / ${state.alerts.size}")
            }
            SettingsGroup {
                frequentEntries(state).forEachIndexed { index, entry ->
                    if (index > 0) Divider()
                    LinkRow(entry.icon, entry.title, entry.value, entry.tint, entry.onClick)
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        // ── 设置：四个二级目录，值给当前状态摘要（点进去才改，这里不放开关）
        item {
            SectionHeader("设置")
            SettingsGroup {
                settingsEntries(state).forEachIndexed { index, entry ->
                    if (index > 0) Divider()
                    LinkRow(entry.icon, entry.title, entry.value, entry.tint, entry.onClick)
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        item {
            SectionHeader("关于")
            SettingsGroup {
                LinkRow(
                    icon = Icons.Filled.Info,
                    title = "关于谷神星",

                    value = "v$APP_VERSION（谷神星）",
                    tint = Color(0xFF6B7280),
                    onClick = { state.push(Route.About) },
                )
                Divider()
                LinkRow(
                    icon = Icons.Filled.Info,
                    title = "开源许可",
                    value = "AGPL-3.0",
                    tint = Color(0xFF9CA3AF),
                    onClick = { state.push(Route.About) },
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                "本应用以 AGPL-3.0 协议开源；行情数据来自公开接口，可能存在延迟或缺失，仅供研究与学习，不构成投资建议。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 市场四档，顺序与 `App.Markets.all` 一致；取值就是 `DisplayPrefs.marketMode` 的字符串。 */
private val MarketKeys = Markets.all


private fun marketConsequence(key: String): String = when (key) {
    Markets.HK, Markets.US -> "一档报价 + 逐笔；资金流要看数据源给不给"
    Markets.FUT -> "主力连续；换手率与股本要看数据源给不给"
    else -> "五档 + 资金流 + 涨跌停"
}

/** 入口行的一行数据（图标 + 标题 + 右侧当前值 + 点击）。加一项 = 往下面的列表里加一条。 */
private class ProfileEntry(
    val icon: ImageVector,
    val title: String,
    val value: String,
    val tint: Color,

    val key: String = "",
    val onClick: () -> Unit,
)

/** 常用：按「未来可扩展」设计，现在两项（预警 / 转债池）。 */
private fun frequentEntries(state: AppState): List<ProfileEntry> {
    val market = state.market
    return listOf(
    ProfileEntry(
        icon = Icons.Filled.Notifications,
        title = "价格预警",
        value = "${state.alerts.count { it.enabled }} 条启用",
        tint = Color(0xFFF59E0B),
    ) { state.push(Route.Alerts) },
    ProfileEntry(
        icon = Icons.Filled.Paid,
        title = "转债池",
        value = "可转债行情 · 溢价率",
        tint = Color(0xFF8B5CF6),
        key = "bond",
    ) { state.push(Route.Bond) },
    // 基金页已上线（`ui/src/main/kotlin/com/ceres/ui/screen/FundScreen.kt`，代码即入口），
    // 值写页面能给出的事实，不写「即将上线」那种会过期的占位话术。
    ProfileEntry(
        icon = Icons.Filled.Savings,
        title = "基金",
        value = "净值 · 估值 · 持仓",
        tint = Color(0xFF0EA5E9),
        key = "fund",
    ) { state.push(Route.Fund()) },
    // 能力过滤放在**列表出口**而不是每项自己 if：以后加 A 股专属入口只写 `key = "…"`，
    // 忘了写才可能漏（漏了有探针 `UiDecisionsProbe` 的入口清单兜底）。
    ).filter { e -> e.key.isEmpty() || marketHasCnOnly(market) }
}

/** 设置：五个二级目录入口，右侧值就是那一页最关键的一眼状态。 */
private fun settingsEntries(state: AppState): List<ProfileEntry> = listOf(
    ProfileEntry(
        icon = Icons.Filled.Palette,
        title = "显示与主题",
        value = "${materialLabel()} · ${DisplayPrefs.glassAlpha}%",
        tint = Color(0xFF7C6BF0),
    ) { state.push(Route.Settings(view = SettingsView.DISPLAY)) },
    ProfileEntry(
        icon = Icons.Filled.Api,
        // 入口名与设置页「数据」（`SettingsScreen.kt:307` 的 `DATA("数据", …)`）对齐（R1-D d-3）。
        title = "数据",

        // 刷新档，设置页注释写「刷新直接隐藏掉」），页面里根本没有刷新控件，等于拿死键当卖点。

        value = runCatching { SourceAdmin.overviewLine() }.getOrElse { "多源自动降级" },
        tint = Color(0xFF3B82F6),
    ) { state.push(Route.Settings(view = SettingsView.DATA)) },
    ProfileEntry(
        icon = Icons.Filled.CandlestickChart,
        title = "图表与分析",
        value = "${periodLabel()} · ${DisplayPrefs.subIndicator}",
        tint = Color(0xFFF59E0B),
    ) { state.push(Route.Settings(view = SettingsView.CHART)) },
    ProfileEntry(
        icon = Icons.Filled.SmartToy,
        title = "大模型开关",

        // 我的页的「设置」入口也同步加上，否则从我的页进设置只能进设置首页再找
        value = llmSwitchSummary(),
        tint = Color(0xFF0EA5E9),
    ) { state.push(Route.Settings(view = SettingsView.LLM)) },
    ProfileEntry(
        icon = Icons.Filled.Tune,
        title = "高级设置",
        // 与设置首页那张卡的摘要保持同一句话：同一个入口两种说法会让人以为点进去是两回事。

        // 点进去还有一个实验页（R1-D S-2）。
        value = "性能 · 备份与恢复",
        tint = Color(0xFF8B5CF6),
    ) { state.push(Route.Settings(view = SettingsView.ADVANCED)) },
)

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 「状态」三行：只读真值，全部现算，不缓存过期结论
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 一行只读状态：标题 + 右侧值（可空）+ 可选的一行灰字补充。 */
private class ProfileStatus(
    val icon: ImageVector,
    val title: String,
    val value: String?,
    val detail: String?,
    val tint: Color,
    /** 有值才可点（现在只有「数据面健康」一条，点了进设置页的腿表）。 */
    val onClick: (() -> Unit)? = null,
)

/**
 * 首腿是谁：`SourceAdmin.legs()` 里每个数据集的第一条腿就是轮转首选（数据层排序，不是我猜的）。
 *
 * 以前这里写死「通达信实时」，而 1.9.x 之后 K 线的 HTTP 首腿是同花顺（配了 Key 时）、
 * TDX 是二进制首腿 —— 写死就等于替数据层撒谎。
 */
private fun sourceHeadline(): String = runCatching {
    val leg = SourceAdmin.legs().firstOrNull { it.dataset == "QUOTES" }?.legs?.firstOrNull()
    if (leg == null || leg.label.isBlank()) {
        "多源自动降级"
    } else {
        // 首腿 = **计划顺序的第一条**，不等于"此刻能用"的那条（R1-D d-6）：它可能正在冷却、
        // 没配 Key（同花顺 K 线）或已被停用。不写状态就会与下一行 detail 的「同花顺 未配 /
        // 今日未体检」同屏打架。
        "报价首腿 ${leg.label}" + if (leg.usable) "" else "（${leg.usableReason ?: "当前不可用"}）"
    }
}.getOrElse { "多源自动降级" }

/** 身份卡第二段：同花顺到底配没配 Key —— 这决定 K 线首腿与估值补字段，不是装饰。 */
private fun extraSourceHeadline(): String =
    // r3d-01：同一台机器上"配没配 Key"必须只有一个结论。这里以前读 `DisplayPrefs.hithinkApiKey`
    // （只看偏好里那一格），而 API Key 页与数据源页走 `KeyStore`（偏好 / HT_KEY 环境变量 /
    // `~/.ceres/hithink.key` 三处 OR）——于是「我的」页说"未配"、隔壁页说"已配置 ****fZfa"。
    // 判据统一交给数据层：`keyStateOf`（`KeyedSourcesScreen.kt` 同一把尺）。
    if (keyStateOf("hithink").configured) "同花顺已配 Key" else "同花顺未配 Key"

/** 源健康的中文单字，和 `DayPolicy.summary()` 的 OK/慢/挂/未测 同一套。 */
private fun healthWord(h: DayPolicy.SourceHealth?): String = when (h?.status) {
    null -> "未测"
    DayPolicy.Status.OK -> if (h.ms > 0) "在线 ${h.ms}ms" else "在线"
    DayPolicy.Status.DEGRADED -> if (h.ms > 0) "慢 ${h.ms}ms" else "慢"
    DayPolicy.Status.DOWN -> "不通"
    DayPolicy.Status.UNKNOWN -> "未测"
}


private fun statusRows(state: AppState): List<ProfileStatus> {
    val rows = ArrayList<ProfileStatus>(4)

    val groups = runCatching { SourceAdmin.legs() }.getOrDefault(emptyList())
    fun legOf(dataset: String): SourceAdmin.LegInfo? =
        groups.firstOrNull { it.dataset == dataset }?.legs?.firstOrNull()

    // 身份卡/状态行只有一行位置：数据层的 label 带括号补充（「同花顺 fuyao（官方 REST，需 API Key）」），
    // 这里只取主名，否则「报价 X · K线 Y」必被省略号吃掉后半截
    fun shortName(label: String): String =
        label.takeWhile { it != ' ' && it != '（' && it != '(' }.ifBlank { label }
    // 状态行同样不许把「计划首腿」说成「现在就用它」（R1-D d-6 第二处）：首腿可能正在冷却 /
    // 没配 Key（K 线首腿恒为需 Key 的同花顺）/ 已停用，而下一行 detail 已经写着「同花顺 未配」，
    // 两行同屏打架。状态一律从 `LegInfo.usable` / `usableReason` 取，UI 不自己判。
    // 三卡（数据源 / 数据面健康 / 本地 K 线库）讲的都是 **A 股腿与 A 股库**（UI 审计 UI-A-013）：

    val cnOnly = DisplayPrefs.marketMode != com.ceres.data.MarketMode.CN.name
    fun legText(dataset: String): String {
        val leg = legOf(dataset) ?: return "—"
        val name = shortName(leg.label)
        if (leg.usable) return name
        val why = leg.usableReason?.let { shortName(it) }.orEmpty()
        return name + "（" + why.ifBlank { "不可用" } + "）"
    }
    val quoteLeg = legText("QUOTES")
    val barsLeg = legText("BARS")
    val tdx = runCatching { DayPolicy.current() }.getOrNull()?.health?.get("tdx")
    val policy = runCatching { DayPolicy.current() }.getOrNull()
    // 同上（r3d-01）：状态行与身份卡必须与 API Key 页同源，否则同屏两套事实。
    val hasKey = keyStateOf("hithink").configured
    rows += ProfileStatus(
        icon = Icons.Filled.Insights,
        title = "数据源",
        value = "报价 $quoteLeg · K线 $barsLeg",
        detail = buildString {
            append("通达信 ").append(healthWord(tdx))
            append(" · 同花顺 ").append(if (hasKey) "已配" else "未配")
            append(" · ").append(
                if (policy == null || policy.probedAt <= 0L) "今日未体检" else "体检 ${policy.probeMs}ms",
            )
        },
        tint = Color(0xFF3B82F6),
    )

    // 数据面健康：一句话说清"哪个数据集现在几条腿能用"。数字与文案都由数据层给

    // 第一眼就该在这里看到是"2/3 腿可用"还是"0/3"。
    val health = runCatching { SourceAdmin.summaryLine(2) }.getOrDefault("")
    if (health.isNotBlank()) {
        rows += ProfileStatus(
            icon = Icons.Filled.SwapVert,
            title = "数据面健康",
            value = null,
            detail = health,
            tint = Color(0xFFE9A23B),
            onClick = {
                state.push(Route.Settings(open = setOf("数据源"), view = SettingsView.DATA))
            },
        )
    }

    runCatching { state.repo.cacheAdmin?.memoryLine() }.getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?.let { line ->
            rows += ProfileStatus(
                icon = Icons.Filled.Memory,
                title = "缓存与内存",
                value = null,
                detail = line,
                tint = Color(0xFF10B981),
            )
        }

    val dbStats = runCatching { LocalDbHosts.current.refreshStats() }.getOrNull()
    val dbReason = runCatching { LocalDbHosts.current.unavailableReason() }.getOrNull()
    rows += ProfileStatus(
        icon = Icons.Filled.MenuBook,
        title = "本地 K 线库",
        value = when {
            dbStats == null -> "读不到"
            dbStats.built -> "已建 ${dbStats.codes} 只 · ${fmtBytes(dbStats.bytes)}"
            else -> "未建立"
        },
        detail = when {
            dbReason != null -> "建库器不可用：$dbReason"
            dbStats?.built == true -> "更新至 ${dbStats.lastDay ?: "—"} · 上限 500MB"
            else -> "高级设置 → 本地数据库 可一键建库"
        },
        tint = Color(0xFF8B5CF6),
    )

    return rows
}

/**
 * 主动测速（契约↔UI 门 2026-11-29 接的线）。
 *
 * `MarketRepository.probeLatency()` 数据层一直覆盖成真探测（`HybridRepository.kt:2554`
 * → `LatencyProbe.probe(force=false)`），但**没有任何界面入口**；设置页还因为
 * `Caller.SETTINGS.readOnly` 明令禁止在那里烧配额（`SettingsScreen.kt:2777-2782` 写着
 * "想主动测速请去「我的 → 数据面健康」"—— 那句话此前指向的是一个不存在的入口，本卡片就是它）。
 *
 * 口径三条：
 *  1. 点一下才真的打网，进页面**不**自动探测（页面静止时零请求）；
 *  2. 结果**只报这一轮真实回来的源**，失败就说失败，不拿自动体检的旧数糊过去；
 *  3. 30s 内复用上一轮（`LatencyProbe.CACHE_MS`）—— 手点的语义是"现在给我一份"，
 *     不是"绕过缓存把六个源全轰一遍"。
 */
@Composable
private fun ProbeStatusRow(state: AppState) {
    var line by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ProfileStatus(
        icon = Icons.Filled.Speed,
        title = "主动测速",
        value = null,
        detail = line ?: if (busy) "测速中…" else "点一下真打一轮（各源往返耗时 · 30s 内复用上一次）",
        tint = Color(0xFF0EA5E9),
        onClick = {
            // 测速可以**反复点**（R4 C-16）：以前 `line == null` 意味着"点一次后永久不可点"，

            // 所以重复点不会把六个源全轰一遍。
            if (!busy) {
                busy = true
                scope.launch {
                    val samples = runCatching { state.repo.probeLatency() }.getOrNull()
                    line = when {
                        // `probeLatency()` 的签名是 `Map` 而不是可空：`runCatching` 失败才是 null。
                        samples == null -> "测速异常：这一轮没跑起来（详情见运行时日志）"
                        samples.isEmpty() -> "测速完成：没有任何源接受探测"
                        // `LatencySample.avgMs/p50Ms == 0` 是"窗口里一次都没成功"，不是"0 毫秒"

                        // 所以这里 0 一律印「—」，并带上失败率，免得被读成"最快的源"。
                        else -> samples.values.sortedWith(compareBy({ it.p50Ms <= 0 }, { it.p50Ms }, { it.name }))
                            .joinToString(" · ") { v ->
                                val ms = if (v.p50Ms > 0) "${v.p50Ms}ms" else "—"
                                val fr = if (v.samples > 0) " 失败${(v.failRate * 100).toInt()}%" else ""
                                "${v.name} $ms$fr"
                            }
                    }
                    busy = false
                }
            }
        },
    )
}

/** 字节 → 人读，与数据侧 `MemoryBudget.fmt` 同一套阈值（KB/MB/GB，一位小数）。 */
private fun fmtBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / 1073741824.0)
    bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
    bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun periodLabel(): String = when (DisplayPrefs.defaultPeriod) {
    "DAY" -> "日K"
    "WEEK" -> "周K"
    "MONTH" -> "月K"
    "FIVE_DAY" -> "五日"
    "MIN60" -> "60分"
    "MIN30" -> "30分"
    else -> "分时"
}

/**
 * 小节标题右侧的「标签 数值 · 标签 数值」小字对。
 *
 * 原来这三个数字是身份卡里的 20sp 大号 MiniStat；身份卡压缩成一行后跟着搬到标题行，
 * 字号降到 13sp —— 但**自选数与预警数不能删**，它们是"数据到底有没有拉回来"的第一眼依据。
 */
@Composable
private fun StatPair(l1: String, v1: String, l2: String, v2: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatCell(l1, v1)
        Text(
            "·",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        StatCell(l2, v2)
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(4.dp))
        NumText(value, MaterialTheme.colorScheme.onSurface, 13.sp, FontWeight.SemiBold, align = TextAlign.Start)
    }
}

@Composable
private fun SettingsGroup(content: @Composable () -> Unit) {
    // 分组卡必须走材质层（designscout 材质绕过清单 P0：这里原来裸 clip+background，
    // 结果"界面材质"开关在这一页的六张分组卡上逐像素 0 差 = 开关等于不存在）。
    // OFF 档保持原样（同样 18dp 圆角、surfaceContainerLow），所以 OFF 像素不变。
    val level = com.ceres.ui.component.effectiveMaterialLevel()
    val shape = com.ceres.ui.theme.OsShapes.panel
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (level == com.ceres.ui.theme.MaterialLevel.OFF)
                    Modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow)
                else
                    Modifier.glassSurface(com.ceres.ui.theme.GlassKind.Card, shape, level)
            )
            .padding(vertical = 2.dp),
    ) { content() }
}

@Composable
private fun Divider() {
    HorizontalDivider(
        Modifier.padding(start = 52.dp),
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}

@Composable
private fun RowIcon(icon: ImageVector, tint: Color) {
    Box(
        Modifier
            .size(32.dp)
            .clip(OsShapes.chip)
            .background(tint.copy(alpha = 0.18f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(17.dp), tint = tint)
    }
}


@Composable
private fun StatusRow(row: ProfileStatus) {
    val base = if (row.onClick != null) Modifier.clickable { row.onClick.invoke() } else Modifier
    Column(base.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowIcon(row.icon, row.tint)
            Spacer(Modifier.width(12.dp))
            Text(
                row.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (row.value != null) {
                Text(
                    row.value,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1.4f),
                    textAlign = TextAlign.End,
                )
            }
        }
        if (row.detail != null) {
            Spacer(Modifier.height(3.dp))
            Text(
                row.detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 44.dp),
            )
        }
    }
}

@Composable
private fun LinkRow(
    icon: ImageVector,
    title: String,
    value: String,
    tint: Color,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = onClick != null) { onClick?.invoke() }.padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowIcon(icon, tint)
        Spacer(Modifier.width(12.dp))
        // 标题永远一行：值一长（比如「v1.9.8（谷神星 Ceres）· 作者 · 更新历史」）原来会把标题挤成
        // 「关于谷 / 神星」两行。标题给权重、值允许省略，宁可省略值也不切标题。
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1.35f),
            textAlign = TextAlign.End,
        )
        if (onClick != null) {
            Spacer(Modifier.width(4.dp))
            Text(
                "›",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            )
        }
    }
}

private fun materialLabel(): String = when (com.ceres.ui.component.effectiveMaterialLevel()) {
    com.ceres.ui.theme.MaterialLevel.OFF -> "关闭 · 纯色"
    com.ceres.ui.theme.MaterialLevel.STRONG -> "贴纸 · 强"
    else -> "贴纸 · 默认"
}
