package com.ceres.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material.icons.filled.TrendingDown
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Numbers
import androidx.compose.material.icons.filled.Opacity
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Api
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Mood
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.ceres.ui.data.LocalDbHosts
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import com.ceres.data.MarketMode
import com.ceres.data.perf.Pools
import com.ceres.ui.AppState
import com.ceres.ui.Route
import com.ceres.data.SourceAdmin
import com.ceres.data.perf.DayPolicy
import com.ceres.ui.component.NumText
import com.ceres.ui.component.OsCard
import com.ceres.ui.analysis.AnalysisDepth
import com.ceres.ui.analysis.AnalysisScope
import com.ceres.ui.analysis.AnalysisSettings
import com.ceres.ui.analysis.FreeLlmCatalog
import com.ceres.ui.analysis.LlmRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.ceres.ui.component.SegmentedRow
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.Pal
import kotlin.math.roundToInt
import com.ceres.data.perf.RuntimeLog
import com.ceres.ui.theme.OsShapes
import com.ceres.ui.theme.OsMetrics

/**
 * 设置 — 分组式全屏 push 页（对标 neri-02-settings-subpage：极简顶栏 + 成组白卡）。
 *
 * 所有可持久化的状态都只活在 [DisplayPrefs] 里，本文件不持有任何 true source of truth：
 * 读 = 直接从 `DisplayPrefs.x` 读（Compose state，改了自动重组），写 = 赋值后立刻 `save()`。
 * 主题/涨跌配色这类同时被 [AppState] 驱动的字段在两个地方都写一次，是因为 AppTheme 目前
 * 读的是 AppState —— 等 App.kt 改成读 DisplayPrefs 之后这两行可以删掉。
 */

// ---- 值域：屏幕里只认这三个表，避免各处写死 ----

/** 自选/行情刷新：0 = 手动。 */

// 值域仍写在 `PrefSpecs`（quoteRefresh 0..60 / detailRefresh 0..60 / boardRefresh 0..300），
// 读盘的时候照样夹取，旧备份里存的档位也不会被吃掉。

/**
 * 副图指标，与 `DisplayPrefs.subIndicator` 的取值**必须完全一致**（`PrefSpecs` 的白名单是唯一真相）。
 *
 * 漏一个的后果不是"少个选项"，而是「存得进去、界面不高亮」：ATR 早就在
 * `ui/src/main/kotlin/com/ceres/ui/indicator/Indicators.kt` 的枚举里，但这里没列，
 * 于是从别处（旧备份/个股页）设成 ATR 后，这一行会显示成"一个都没选"。由
 * `settingsUiOptions()` + `PrefRoundTripProbe` 的「UI 选项集 == PrefSpecs.options」挡住回退。
 */
private val SubIndicators = listOf("MACD", "KDJ", "RSI", "VOL", "OBV", "DMI", "WR", "CCI", "ATR")

/** 主图叠加：存 "MA" / "BOLL" / "NONE"，显示 MA / BOLL / 无。 */
private val MainOverlays = listOf("MA" to "MA", "BOLL" to "BOLL", "NONE" to "无")

private const val UiScaleMin = 0.85f
private const val UiScaleMax = 1.25f
private const val ScaleStep = 0.05f

/** 0.85~1.25 每档 0.05 → 8 个档间 → 9 个落点。 */
private const val ScaleIntervals = 8

private fun refreshLabel(seconds: Int): String = if (seconds == 0) "关闭" else "$seconds 秒"

// ---- 1.3.0 新增选项的值域（字符串值一一对应 DisplayPrefs 的持久化键值） ----

private val PriceDigitsOptions = listOf(2 to "2 位", 3 to "3 位")
private val PctDigitsOptions = listOf(1 to "1 位", 2 to "2 位")
private val NumberUnitOptions = listOf("CN" to "万 / 亿", "FULL" to "全数字")
private val SortOptions = listOf("MANUAL" to "手动", "PCT" to "涨幅", "PCT_ASC" to "跌幅", "AMOUNT" to "成交额")
private val RowDensityOptions = listOf("TIGHT" to "紧凑", "NORMAL" to "标准", "LOOSE" to "宽松")
// 档名**不许提颜色**：颜色由下面「涨跌配色」的 upIsRed 决定，档名只描述画法。

// （UI 审计 UI-B-012，P0 偏名称）。
private val CandleOptions = listOf("SOLID" to "实心", "HOLLOW" to "空心", "LINE" to "收盘线")
private val GridOptions = listOf(0f to "关闭", 0.10f to "淡", 0.20f to "标准")

private val PeriodOptions = listOf(
    "MINUTE" to "分时",
    "FIVE_DAY" to "五日",
    "DAY" to "日K",
    "WEEK" to "周K",
    "MONTH" to "月K",
    "MIN60" to "60分",
    "MIN30" to "30分",
)

/** 周期枚举名 → 界面名（`defaultPeriod` 存的是枚举名）。 */
private fun PeriodTitle(key: String): String = PeriodOptions.firstOrNull { it.first == key }?.second ?: key


fun settingsUiOptions(key: String): List<String>? = when (key) {
    "subIndicator" -> SubIndicators
    "mainOverlay" -> MainOverlays.map { it.first }
    "defaultPeriod" -> PeriodOptions.map { it.first }
    "candleStyle" -> CandleOptions.map { it.first }
    "numberUnit" -> NumberUnitOptions.map { it.first }
    "sortMode" -> SortOptions.map { it.first }
    "rowDensity" -> RowDensityOptions.map { it.first }
    "factorRank" -> FactorRankOptions.map { it.first }
    "materialLevel" -> MaterialLevelOptions.map { it.first }
    "motionLevel" -> MotionLevelOptions.map { it.first }
    "analysisScope" -> AnalysisScopeOptions.map { it.name }
    "analysisDepth" -> AnalysisDepthOptions.map { it.name }
    "analysisLlmSource" -> LlmSourceOptions
    "fontWeight" -> FontWeightOptions.map { it.first }
    "localDbYears" -> LocalDbYearsOptions.map { it.first.toString() }
    else -> null
}
private val PageSizeOptions = listOf(30, 60, 120)

// 值固定成出厂档（超时 5 秒 / 重试 1 次 / 并行 4 / 仅 Wi-Fi 关 / 巡检 15 秒）。
// `manualRefresh` 的取值说明仍留在 `PrefSpecs`（旧备份与预览前缀 `fab-`/`notop-` 还认它）。

// ---- 1.3.0 谷神星：市场 / 字体 / 三项目分析 ----

/** 市场模式。存的是代号（CN/HK/US/FUT），Lead 之后接 data 层 MarketMode 枚举时键名不变。 */
private val MarketOptions = listOf("CN" to "A股", "HK" to "港股", "US" to "美股", "FUT" to "期货")
private val MarketLabels = MarketOptions.toMap()


private val FontWeightOptions = listOf(
    "LIGHT" to "细", "REGULAR" to "常规", "BOLD" to "粗",
)
private val FontWeightLabels = FontWeightOptions.toMap()

/**
 * 预览行用的字重。必须和 `Fonts.kt` 的 `weightStep()` 对齐：MiSans 只内嵌
 * Normal/Medium/SemiBold/Bold 四档，请求 300/800 这类没有字形的档位 Compose 会回落系统字体。
 * 所以这里以 Medium 为基准做 ±1 档演示（细=Normal、常规=Medium、粗=SemiBold），与 `weightStep` 对齐。
 */
private fun osWeight(key: String): FontWeight = when (key) {
    "LIGHT" -> FontWeight.Normal
    "REGULAR" -> FontWeight.Medium
    "BOLD" -> FontWeight.SemiBold
    else -> FontWeight.Medium
}

private val SortLabels = SortOptions.toMap()
private val RowDensityLabels = RowDensityOptions.toMap()

/** 支撑阻力：小数存整数放大 10/100 倍，界面显示成 ATR 倍数（原项目 merge_atr=0.8 / bin_atr=0.25）。 */
private val SRBinOptions = listOf(15 to "精细", 25 to "标准", 50 to "粗糙")
private val TouchOptions = listOf(2, 3, 5)
private val HalfLifeOptions = listOf(0 to "无", 60 to "60 根", 120 to "120 根")
private val LevelOptions = listOf(2, 3, 5)

/** 因子：四组与 quant 的 FactorLab 一一对应（trend / reversal / volatility / volume） */
private val FactorSetOptions = listOf(
    "TREND" to "趋势",
    "REVERSAL" to "反转",
    "VOLATILITY" to "波动",
    "VOLUME" to "量能",
)
private val FactorWindowOptions = listOf(20, 60, 120, 250)
private val FactorRankOptions = listOf("SCORE" to "综合评分", "STRENGTH" to "因子强度", "PCT" to "涨幅")
private val IcGateOptions = listOf(1 to "0.01", 2 to "0.02", 5 to "0.05")


private val SensitivityOptions = listOf(1 to "低", 2 to "中", 3 to "高")
private val SurgeOptions = listOf(12 to "1.2×", 15 to "1.5×", 20 to "2.0×")
private val ShrinkOptions = listOf(5 to "0.5×", 7 to "0.7×", 8 to "0.8×")
private val StructWindowOptions = listOf(20, 40, 60)

/** 设置首页的五个二级目录。 */
enum class SettingsView(val title: String, val tagline: String) {
    HOME("设置", ""),

    DISPLAY("显示与主题", "比例 · 字号 · 材质 · 主题 · 行情 · 字体"),


    // 这一页只剩数据源与今日策略，所以标题也从「数据与刷新」正名为「数据」。
    // 副标题只写这一页**真有**的东西（UI 审计 UI-B-004）：原写「数据源 · 今日策略」，
    // 但 DATA 只装「数据源」一组，`DayPolicy` 的策略摘要只在导出文本里出现（`SettingsPerf.kt`），

    DATA("数据", "数据源 · 腿表 / 冷却 / 命中率"),
    CHART("图表与分析", "图表 · 自选 · AI 分析 · 支撑阻力 / 因子 / 趋势"),

    // —— 与「高级设置」「数据」同级的顶层入口；页面只装「大模型」这一组。
    LLM("大模型开关", "总开关 · 模型来源 · 自定义端点"),
    ADVANCED("高级设置", "性能与内存 · 备份与恢复 · 本地数据库 · 存储 · 维护"),
    ABOUT("关于", "版本 · 数据源 · 开源许可"),
}

/**
 * 每个二级页装哪些组。
 *
 * **组名必须与 [SettingsSectionTitles] 完全一致**：它同时是 `Route.Settings(setOf("数据源"))`、
 * 预览键（`sources-settings`）与 `isOpen()` 的键，改名会一次性断掉所有旧链接。
 */
private val SettingsViewGroups: Map<SettingsView, List<String>> = mapOf(

    // 各自跟着同类走。组名一个都没改，所以旧深链 Route.Settings(setOf("行情")) 仍然能落到正确的页。
    SettingsView.DISPLAY to listOf("显示", "外观材质", "主题", "行情", "字体"),
    SettingsView.DATA to listOf("数据源"),
    SettingsView.CHART to listOf("图表", "自选", "AI 分析", "分析"),
    SettingsView.LLM to listOf("大模型"),
    SettingsView.ADVANCED to listOf("性能与内存", "备份", "本地数据库", "存储"),
    SettingsView.ABOUT to listOf("关于"),
)

/**
 * 全部组名（顺序 = 二级页内的渲染顺序来源）。对外暴露是为了让
 * `tools/smoke/.../SettingsDeepLinkProbe.kt` 能真的遍历一遍，而不是手抄一份名单。
 */
fun settingsGroupTitles(): List<String> = SettingsSectionTitles

/** 某个二级页装的组。 */
fun settingsGroupsOf(view: SettingsView): List<String> = SettingsViewGroups[view].orEmpty()

/**
 * 复刻「旧深链只带组名 → 反推二级页」这段逻辑，供 [SettingsScreen] 与探针共用一份实现。
 *
 * 搬组（行情去 DISPLAY、存储/本地库去 ADVANCED）之后，`Route.Settings(setOf("行情"))`
 * 必须仍然落到正确的页 —— 这条规则只能有一个实现，否则探针验的和线上跑的不是同一段代码。
 */
fun resolveSettingsPage(view: SettingsView, open: Set<String>): SettingsView =
    if (view == SettingsView.HOME && open.isNotEmpty()) {
        settingsViewOfGroup(open.first()) ?: SettingsView.HOME
    } else {
        view
    }

/** 组名 → 它所在的二级页。旧链接只带组名，靠它反推出该进哪一页。 */
fun settingsViewOfGroup(title: String): SettingsView? {
    val hits = SettingsViewGroups.entries.filter { title in it.value }
    // fail loud：一个组出现在两页里，谁先到谁赢会变成"看运气"的分组，宁可直接崩
    require(hits.size <= 1) {
        "组「$title」同时出现在 " + hits.map { it.key.name } + " 里，无法决定进哪一页"
    }
    return hits.firstOrNull()?.key
}


private fun checkGroupCoverage() {
    val mapped = SettingsViewGroups.values.flatten()
    require(mapped.size == mapped.toSet().size) { "SettingsViewGroups 里有重复组名：${mapped.groupBy { it }.filterValues { it.size > 1 }.keys}" }
    val unknown = mapped.filter { it !in SettingsSectionTitles }
    require(unknown.isEmpty()) { "SettingsViewGroups 里有不存在的组名：$unknown" }
    val missing = SettingsSectionTitles.filter { it !in mapped }
    require(missing.isEmpty()) { "这些组没有归到任何二级页：$missing" }
}

/** 设置页顶栏 + 五个二级目录。返回按钮走 [AppState.back]。 */
@Composable
fun SettingsScreen(
    state: AppState,
    view: SettingsView = SettingsView.HOME,
    initiallyOpen: Set<String> = emptySet(),
) {
    // 旧链接（`Route.Settings(setOf("数据源"))` / 预览键 `sources-settings`）只带组名：
    // 反推出二级页并把该组展开，这样几十个老调用点一个都不用改。
    val page = resolveSettingsPage(view, initiallyOpen)

    // 分组表自检（加组忘了归页会在这里炸，而不是静默变成"消失的设置"）
    checkGroupCoverage()

    Column(Modifier.widthIn(max = OsMetrics.contentMaxWidth).fillMaxSize().statusBarsPadding()) {
        // ── 极简顶栏：只有返回箭头 + 标题，不画分割线、不铺底色（neri-02 的做法）
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { state.back() }) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "返回", modifier = Modifier.size(22.dp))
            }
            Text(
                if (page == SettingsView.HOME) "设置" else page.title,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
            )
        }

        // 预览/未注入 PrefsStore 时给 WebDAV 四个输入框填示例值，否则截图里是四个空框看不出控件长相
        // pref-sync-ok: 预览/未注入 PrefsStore 时的一次性 bootstrap（填示例值，不是可视偏好）
        LaunchedEffect(Unit) {
            if (DisplayPrefs.store == null && DisplayPrefs.webdavUrl.isBlank()) {
                DisplayPrefs.webdavUrl = "https://dav.jianguoyun.com/dav/"
                DisplayPrefs.webdavUser = "ceres@example.com"
                DisplayPrefs.webdavPassword = "app-password"
                DisplayPrefs.webdavPath = "ceres/"
            }
        }

        if (page == SettingsView.HOME) {
            SettingsHome(state)
        } else {
            SettingsPageBody(state, page, initiallyOpen)
        }
    }
}

/** 设置首页：五张入口卡（外观 / 数据 / 图表 / 高级 / 关于），点进去才是具体设置。 */
@Composable
private fun SettingsHome(state: AppState) {
    val entries = listOf(
        SettingsEntry(
            view = SettingsView.DISPLAY,
            icon = Icons.Filled.Palette,
            tint = Color(0xFF7C6BF0),
            title = "显示与主题",
            // materialDiagnosticShort() 自己已经带「94%」和动效/不透明，别再拼一次
            summary = "材质 ${materialDiagnosticShort()}",
        ),
        SettingsEntry(
            view = SettingsView.DATA,
            icon = Icons.Filled.Api,
            tint = Color(0xFF3B82F6),
            title = "数据",
            // 「通达信首选」只在 A 股成立；港/美首腿是 tencent（data/perf/DayPolicy.kt:290/303）。

            summary = "报价首选 ${preferredQuoteSource()} · 数据源与命中率",
        ),
        SettingsEntry(
            view = SettingsView.CHART,
            icon = Icons.Filled.CandlestickChart,
            tint = Color(0xFFF59E0B),
            title = "图表与分析",
            summary = "${PeriodTitle(DisplayPrefs.defaultPeriod)} · 副图 ${DisplayPrefs.subIndicator}",
        ),
        SettingsEntry(
            view = SettingsView.LLM,
            icon = Icons.Filled.SmartToy,
            tint = Color(0xFF0EA5E9),
            title = "大模型开关",
            summary = llmSwitchSummary(),
        ),
        SettingsEntry(
            view = SettingsView.ADVANCED,
            icon = Icons.Filled.Tune,
            tint = Color(0xFF8B5CF6),
            title = "高级设置",

            summary = "性能 · 备份与恢复",
        ),
        SettingsEntry(
            view = SettingsView.ABOUT,
            icon = Icons.Filled.Info,
            tint = Color(0xFF6B7280),
            title = "关于",
            summary = "$APP_VERSION（谷神星 Ceres）",
        ),
    )
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(entries) { entry -> SettingsEntryCard(entry) { state.push(Route.Settings(view = entry.view)) } }
        item {
            Text(

                "改动即时生效并自动保存；每一页只显示和它相关的设置项。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                modifier = Modifier.padding(start = 6.dp, top = 8.dp),
            )
        }
    }
}

private class SettingsEntry(
    val view: SettingsView,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tint: Color,
    val title: String,
    val summary: String,
)

@Composable
private fun SettingsEntryCard(entry: SettingsEntry, onClick: () -> Unit) {
    GroupCard(onClick = onClick) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconWell(entry.icon, entry.tint)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(entry.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    entry.summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                "›",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            )
        }
    }
}

/** 二级页正文：只渲染本页的组，默认全部展开（一页最多 6 组，不必再折叠十几屏）。 */
@Composable
private fun SettingsPageBody(state: AppState, page: SettingsView, initiallyOpen: Set<String>) {
    val groups = SettingsViewGroups[page].orEmpty()
    val openMap = remember { mutableStateMapOf<String, Boolean>() }
    // 预览定格（initiallyOpen 非空）时只展开被点名的组，其余收起；真机进页面默认全展开。
    fun isOpen(title: String): Boolean = openMap[title] ?: (initiallyOpen.isEmpty() || title in initiallyOpen)
    fun toggle(title: String) { openMap[title] = !isOpen(title) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 96.dp),
    ) {
        if (page.tagline.isNotEmpty()) {
            item {
                Text(
                    page.tagline,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp, top = 2.dp, bottom = 6.dp),
                )
            }
        }
        items(groups, key = { it }) { title ->
            SettingsSectionBody(state, title, isOpen(title)) { toggle(title) }
        }

        if (page == SettingsView.ADVANCED) {
            item { MaintenanceCard(state) }
        }
    }
}


@Composable
private fun MaintenanceCard(state: AppState) {
    val scheme = MaterialTheme.colorScheme
    var cleared by remember { mutableStateOf(false) }
    var resetted by remember { mutableStateOf(false) }
    var freed by remember { mutableLongStateOf(0L) }
    // 清失败的原文（null = 没失败/还没点）。与 `cleared` 分开：成功与失败不能再写成同一句
    // （UI 审计 UI-B-019）。
    var clearFail by remember { mutableStateOf<String?>(null) }
    // 「恢复默认设置」真正会动到的范围：**按偏好表现算**，不写死在文案里。
    // 旧文案只列 7 类，实测 82 键 / 15 组 —— 自选排序、缓存上限、数据源/刷新/性能都会被改掉（r5d-02）。
    val resetScope = remember { DisplayPrefs.prefSpecsResetScope() }
    Spacer(Modifier.height(18.dp))
    Text(
        "维护",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 6.dp, bottom = 8.dp),
    )
    GroupCard {
        ActionRow(
            icon = Icons.Filled.Delete,
            title = "清空缓存",
            subtitle = when {
                clearFail != null -> clearFail!!
                freed > 0 -> "已释放 " + formatBytes(freed) + "，下次刷新重新拉取"
                cleared -> "已清空（本次没有可释放的字节），下次刷新重新拉取"
                else -> "清掉内存与磁盘里的行情快照 / K 线 / 资讯"
            },
            tint = Color(0xFFE9A23B),
        ) {
            val r = clearCache(state.repo)   // 只清一次：字节数与失败原因都从这一次回执里取
            clearFail = r.failure
            // 失败时**不许**把「已清空」点亮：原来不看返回值，异常/无缓存层也点亮
            cleared = r.ok
            freed = r.freedBytes
            resetted = false
        }
        Hairline()
        ActionRow(
            icon = Icons.Filled.RestartAlt,
            // r3d-11：原来叫「重置**所有**设置」却两处不实 —— ①它其实动了 13 个组的键
            // （显示/字体/主题/材质/图表/行情配色/分析/AI 分析/自选/存储/性能…），标题只列了五项；
            // ②同时又不碰市场、免责声明、全部凭据、WebDAV 与本地库档位（那些是 resetToDefault=false），

            title = "恢复默认设置",
            // 只留两半必须说的：**会动多少**（现算的数）+ **不会动什么**（四类身份级状态）。
            // 不枚举组名：枚举必然写不全（旧文案只列 7 类 / 实测 13 组），且长到两行也看不完（r5d-01/02）。
            subtitle = if (resetted) {
                // 「不会动」清单必须含**自定义大模型端点与模型名**（UI 审计 UI-B-030）：

                "已恢复 ${resetScope.keys} 项（${resetScope.groups.size} 组）设置；" +
                    "市场 / 凭据 / WebDAV / 本地库档位 / 自定义大模型端点与模型名没动"
            } else {
                "会把 ${resetScope.keys} 项（${resetScope.groups.size} 组）拨回默认值；" +
                    "市场 / 凭据 / WebDAV / 本地库档位 / 自定义大模型端点与模型名不动"
            },
            tint = scheme.error,
            // r5d-01：这一行的关键恰恰是被截掉的那半句（"不会动什么"），给 2 行让它可见
            subtitleMaxLines = 2,
        ) {
            DisplayPrefs.reset()
            // reset() 已含 darkMode/upIsRed；这行把 AppState 侧对齐一次，保持单一来源
            state.upIsRed = DisplayPrefs.upIsRed
            resetted = true
            cleared = false
        }
    }
}

/** 组名 → 组内容。组名与 [SettingsSectionTitles] 一一对应，搬页时只改 [SettingsViewGroups]。 */
@Composable
private fun SettingsSectionBody(
    state: AppState,
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    when (title) {
        "显示" -> CollapsibleSection(
            "显示", expanded, onToggle,
            summary = "${(DisplayPrefs.uiScale * 100).roundToInt()}% · 字 ${(DisplayPrefs.fontScale * 100).roundToInt()}% · ${if (DisplayPrefs.compact) "紧凑" else "标准"}",
        ) { DisplayGroup(state) }
        "外观材质" -> CollapsibleSection("外观材质", expanded, onToggle, summary = materialDiagnostic()) { MaterialGroup() }
        "主题" -> CollapsibleSection(
            "主题", expanded, onToggle,
            summary = "${brightnessStage(DisplayPrefs.themeBrightness)} · 对比 ${contrastStage(DisplayPrefs.themeContrast)} · ${DisplayPrefs.hex(DisplayPrefs.seedColor)}",
        ) { ThemeGroup() }
        "行情" -> CollapsibleSection(
            "行情", expanded, onToggle,
            summary = "${MarketLabels[DisplayPrefs.marketMode] ?: "A股"} · 涨跌幅 ${DisplayPrefs.pctDigits} 位",
        ) { QuoteGroup(state) }
        "自选" -> CollapsibleSection(
            "自选", expanded, onToggle,
            summary = "${SortLabels[DisplayPrefs.sortMode] ?: "涨幅"} · ${RowDensityLabels[DisplayPrefs.rowDensity] ?: "标准"}",
        ) { WatchGroup() }
        "图表" -> CollapsibleSection(
            "图表", expanded, onToggle,
            summary = "${DisplayPrefs.subIndicator} · ${if (DisplayPrefs.crosshair) "十字光标" else "无光标"}",
        ) { ChartGroup() }
        "字体" -> CollapsibleSection(
            "字体", expanded, onToggle,
            summary = "${FontWeightLabels[DisplayPrefs.fontWeight] ?: "常规"}${if (DisplayPrefs.tabularDigits) " · 等宽" else ""}",
        ) { FontGroup() }
        "数据源" -> SourceSection(state, expanded, onToggle)
        "分析" -> CollapsibleSection(
            "分析", expanded, onToggle,
            summary = "支撑阻力 ${DisplayPrefs.srLevels} 条 · 因子 ${DisplayPrefs.factorSets.split(',').size} 集",
        ) { AnalysisGroup() }
        "AI 分析" -> AnalysisTeamSection(state, expanded, onToggle)
        "大模型" -> LlmSection(expanded, onToggle)
        "存储" -> StorageSection(state, expanded, onToggle)
        "本地数据库" -> LocalDbSection(expanded, onToggle)
        "备份" -> BackupSection(expanded, onToggle)
        "性能与内存" -> PerfSection(state, expanded, onToggle)
        "关于" -> CollapsibleSection("关于", expanded, onToggle, summary = "$APP_VERSION（谷神星 Ceres）") { AboutGroup(state) }
        // 兜底（P2）：`SettingsSectionTitles` 里加了组、这里漏了分支时，`when` 会把那个组
        // **渲染成一片空白**（折叠头都不出），而 `checkGroupCoverage()` 只对账"标题 ⇄ 分页"，
        // 对账不到分支 —— 于是"新加的设置项整块消失"可以静默上线（1.9.5x 的「市场」组就差点这样）。

        // （导出的诊断日志里有据可查）。宁可露一句丑话，也不要留白让人以为"这组本来就没有"。
        else -> UnhandledSection(title, expanded, onToggle)
    }
}


@Composable
private fun UnhandledSection(title: String, expanded: Boolean, onToggle: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    LaunchedEffect(title) {

        com.ceres.data.diag.RuntimeLog.warn(
            "settings",
            "设置分组「$title」没有内容分支（SettingsSectionBody 的 when 漏了它）",
        )
    }
    CollapsibleSection(
        title,
        expanded,
        onToggle,
        summary = "内部错误：没有内容分支",
        trailing = { Text("!", style = MaterialTheme.typography.labelLarge, color = cs.error) },
    ) {
        Text(
            "设置分组「$title」在标题表里存在，但页面里没有渲染它的分支。\n" +
                "这是程序缺陷（不是你的设置出了问题）：该组的选项现在无法显示，请在反馈里带上这个组名。",
            style = MaterialTheme.typography.bodySmall,
            color = cs.error,
        )
    }
}

// ── 1.7.0 审计：只有 UI、还没有消费者的设置项。接线后从这里删，提示条自动消失。 ─────────────

private val PendingQuote = emptyList<String>()   // 1.7.0 已由 Lead 在 QuoteRow + data 侧 limitState 接上
private val PendingWatch = emptyList<String>()   // 1.7.0 已由 Lead 在 QuoteRow / WatchlistScreen 接上
private val PendingChart = emptyList<String>()   // 1.7.0 charts 已接（KLineChart + StockScreen）
private val PendingRefresh = emptyList<String>()   // 1.7.0 已接：个股刷新/手动刷新（charts、Lead）、网络四键（perf NetPrefs）
private val PendingAnalysis = emptyList<String>()   // 1.7.0 quant 已接（QuantScreen + FactorLab.factorIc）
// 2026-12-04：`parallelCompute` 已确认是**活的**——
// `DisplayPrefs.parallelCompute` → `ComputePipeline.enabled` → `FactorLab.factorRankBatch`
// 与 `IndicatorPipeline.mapAsyncBlocking` 两条生产路径都读它（`Pools.kt:503` 还会据此
// 在界面上如实列出"并行计算 开/关"）。原来那句「管线本身还没切过去」是 1.7.0 的旧状态，

// 2.1：13 个 analysis* 键已接进引擎（ui/analysis/AnalysisSettings 统一映射 →
// DefaultAnalysisEngine 的批量上限与 LlmPolisher、AnalysisScreen 的初始档位、AnalysisHistory 的容量），
// 提示条据此清空。以后再有「界面有入口、无人读」的键，往这里加。
private val PendingAnalysisTeam = emptyList<String>()
// 1.9：三个键已进 DisplayPrefs 与备份，渲染侧（Glass.kt / OsCard / 底部栏 / Motion.kt）由 Lead 接。
private val PendingMaterial = emptyList<String>()

/** 锚点条与折叠顺序的唯一来源；index 同时是 LazyColumn 的 item 下标（每组正好一个 item）。 */
private val SettingsSectionTitles = listOf(
    "显示", "外观材质", "主题", "行情", "自选", "图表", "字体", "数据源", "分析", "AI 分析", "大模型",
    "存储", "本地数据库", "备份", "性能与内存", "关于",
)

/**
 * 折叠分组外壳：一行标题 + 可选的「收起时的当前值摘要」+ 右侧动作/箭头，点标题整行切换。
 * 默认展开前两组，其余收起——17 组平铺要滑十几屏，折叠后总览一屏可见。
 */
@Composable
internal fun CollapsibleSection(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    summary: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(OsShapes.chip)
            .clickable { onToggle() }
            .padding(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        if (summary != null && !expanded) {
            Spacer(Modifier.width(8.dp))
            Text(
                summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (trailing != null) {
            trailing()
            Spacer(Modifier.width(4.dp))
        }
        Icon(
            Icons.Filled.ExpandMore,
            contentDescription = if (expanded) "收起" else "展开",
            modifier = Modifier.size(18.dp).rotate(if (expanded) 180f else 0f),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (expanded) {
        content()
        Spacer(Modifier.height(6.dp))
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 1. 显示
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun DisplayGroup(state: AppState) {
    val pal = Pal.current
    GroupCard {
        ScaleSliderRow(
            icon = Icons.Filled.Tune,
            title = "显示比例",
            subtitle = "整体尺寸，所有页面一起缩放",
            tint = pal.accent,
            value = DisplayPrefs.uiScale,
            valueText = String.format(Locale.US, "%.2f×", DisplayPrefs.uiScale),
        ) {
            DisplayPrefs.uiScale = it
            DisplayPrefs.save()
        }
        Hairline()
        ScaleSliderRow(
            icon = Icons.Filled.TextFields,
            title = "字号",
            subtitle = "只放大文字，不动控件尺寸",
            tint = Color(0xFF7C6BF0),
            value = DisplayPrefs.fontScale,
            valueText = "${(DisplayPrefs.fontScale * 100).roundToInt()}%",
        ) {
            DisplayPrefs.fontScale = it
            DisplayPrefs.save()
        }
        Hairline()
        SampleRow()
        Hairline()
        SwitchRow(
            icon = Icons.Filled.List,
            title = "紧凑排版",
            subtitle = "收窄行高与卡片留白，同屏多看几行",
            tint = Color(0xFF3FB6C8),
            checked = DisplayPrefs.compact,
        ) {
            DisplayPrefs.compact = it
            DisplayPrefs.save()
        }
        Hairline()
        // 三态（2026-12-01）：跟随系统 / 浅色 / 深色。用 SegmentedRow 而不是开关 ——
        // 开关只有两态，"跟随系统"这一档放不进去，而它恰恰是最多人要的默认值。
        ChoiceBlock(
            icon = Icons.Filled.DarkMode,
            title = "外观",
            subtitle = when (DisplayPrefs.darkMode.uppercase()) {
                "DARK" -> "深色（夜间看盘更省电，配色按深色重新校对过）"
                // 三个副标题都要说"选它会发生什么"，不能两个有一句、一个只有一个字
                //（出图实测：只写「浅色」时下面那排按钮看着像没解释的裸控件）。
                "LIGHT" -> "浅色（白天户外更清楚）"
                else -> "跟随系统（系统切到深色时整屏跟着变）"
            },
            tint = Color(0xFF7C6BF0),
        ) {
            SegmentedRow(
                options = listOf("SYSTEM", "LIGHT", "DARK"),
                selected = DisplayPrefs.darkMode.uppercase(),
                label = { when (it) { "SYSTEM" -> "跟随系统"; "LIGHT" -> "浅色"; else -> "深色" } },
                onSelect = {
                    DisplayPrefs.darkMode = it
                    // AppTheme 已改读 `DisplayPrefs.isDark()`（组合内实时求值），
                    // 不再需要把值抄进 AppState —— 那两行同步是两态时代的遗留。
                    DisplayPrefs.save()
                },
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 1a. 主题（明暗 / 对比度 / 主色）
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 预设主色：ARGV 主色，取自各家的品牌蓝/青/紫/绿/橙/玫红，覆盖「冷一点/暖一点」的直觉需求。 */
// 候选表在 DisplayPrefs.seedOptions（单一来源）：红/绿留给涨跌语义，候选里只留蓝靛青紫品红橙。

/** 明暗偏移的三段读法（0 更暗、50 原样、100 更亮）。摘要行与滑杆副标题共用。 */
private fun brightnessStage(v: Int): String = when {
    v <= 20 -> "更暗"
    v >= 80 -> "更亮"
    v == 50 -> "原样"
    v < 50 -> "偏暗"
    else -> "偏亮"
}

/** 对比度三段读法。 */
private fun contrastStage(v: Int): String = when {
    v <= 20 -> "柔和"
    v >= 80 -> "强烈"
    v == 50 -> "标准"
    v < 50 -> "偏柔"
    else -> "偏强"
}

/**
 * 主题组：只写三个原始档位（明暗 / 对比度 / 主色），派生颜色由 designscout 的 DesignTokens
 * 统一算。这里刻意不放"预览卡片"——整页就是预览，颜色一改整页立刻变。
 */
@Composable
private fun ThemeGroup() {
    val pal = Pal.current
    GroupCard {
        ThemeSliderRow(
            icon = Icons.Filled.DarkMode,
            title = "明暗",
            subtitle = "整张色板一起调，中点=设计稿原样",
            tint = Color(0xFF7C6BF0),
            value = DisplayPrefs.themeBrightness,
            caption = brightnessStage(DisplayPrefs.themeBrightness),
            startLabel = "更暗",
            endLabel = "更亮",
        ) {
            DisplayPrefs.themeBrightness = it
            DisplayPrefs.save()
        }
        Hairline()
        ThemeSliderRow(
            icon = Icons.Filled.Contrast,
            title = "对比度",
            subtitle = "文字与底色的分离度，弱视调到强烈更容易读",
            tint = Color(0xFF3B82F6),
            value = DisplayPrefs.themeContrast,
            caption = contrastStage(DisplayPrefs.themeContrast),
            startLabel = "柔和",
            endLabel = "强烈",
        ) {
            DisplayPrefs.themeContrast = it
            DisplayPrefs.save()
        }
        Hairline()
        RowScaffold(
            icon = Icons.Filled.Palette,
            title = "主色",
            subtitle = "强调色与容器底色",
            tint = Color(0xFFC2410C),
            trailing = {
                NumText(DisplayPrefs.hex(DisplayPrefs.seedColor), MaterialTheme.colorScheme.onSurfaceVariant, 12.sp, FontWeight.Medium)
            },
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DisplayPrefs.seedOptions.forEach { option ->
                    SeedSwatch(
                        color = option.argb,
                        label = option.label,
                        selected = DisplayPrefs.seedColor == option.argb,
                    ) {
                        DisplayPrefs.seedColor = option.argb
                        DisplayPrefs.save()
                    }
                }
                // 非候选色（旧版本或备份带进来的）补一个点，否则当前色在界面上没有落点
                if (DisplayPrefs.seedOptions.none { it.argb == DisplayPrefs.seedColor }) {
                    SeedSwatch(
                        color = DisplayPrefs.seedColor,
                        label = "当前",
                        selected = true,
                    ) {}
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "主色只换强调色与容器；红绿被涨跌语义占着，候选里没有。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                // 「默认」胶囊底（绘制期读，避免页面层 `.background(`）
                val chipFill = MaterialTheme.colorScheme.surfaceContainerHigh
                Text(
                    "默认",
                    style = MaterialTheme.typography.labelMedium,
                    color = pal.accent,
                    modifier = Modifier
                        .clip(OsShapes.pill)
                        // 底色走 drawBehind 而不是 `.background(...)`：页面层不许自己刷底色（arch-check 门），
                        // 画笔在绘制期取，圆角仍取 OsShapes.pill —— 不新增圆角字面量。
                        .drawBehind {
                            drawRoundRect(
                                color = chipFill,
                                cornerRadius = CornerRadius(size.height / 2f),
                            )
                        }
                        .clickable {
                            DisplayPrefs.seedColor = DisplayPrefs.seedOptions.first().argb
                            DisplayPrefs.save()
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** 带两端文字的滑杆行：0..100，步进 5（intervals=20 恰好落在 5 的整数倍上）。 */
@Composable
private fun ThemeSliderRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    value: Int,
    caption: String,
    startLabel: String,
    endLabel: String,
    onChange: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        RowScaffold(icon = icon, title = title, subtitle = subtitle, tint = tint, trailing = {
            NumText("$value · $caption", MaterialTheme.colorScheme.primary, 13.sp, FontWeight.SemiBold)
        })
        SlimSlider(
            value = value.toFloat(),
            range = 0f..100f,
            intervals = 20,
            onChange = { onChange(it.roundToInt()) },
            modifier = Modifier.fillMaxWidth().padding(start = 52.dp, end = 14.dp),
        )
        Row(Modifier.fillMaxWidth().padding(start = 52.dp, end = 14.dp, bottom = 8.dp)) {
            Text(startLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(endLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 28dp 圆点色板：选中时外面套一圈 2dp 描边（不用 emoji，也不靠阴影区分）。 */
@Composable
private fun SeedSwatch(color: Long, label: String, selected: Boolean, onClick: () -> Unit) {
    val ring = MaterialTheme.colorScheme.onSurface
    val hairline = MaterialTheme.colorScheme.outlineVariant
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            // 选中环用 drawBehind 画圆（页面层不刷 `.background(`）
            .drawBehind {
                if (selected) drawCircle(ring, radius = size.minDimension / 2f)
            }
            .clickable { onClick() }
            // 内容描述给无障碍/截图核对用：色点本身没有文字
            .semanticsLabel(label),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(if (selected) 20.dp else 28.dp)
                .clip(CircleShape)
                .drawBehind { drawCircle(Color(color), radius = size.minDimension / 2f) }
                .border(if (selected) 0.dp else 0.8.dp, hairline, CircleShape),
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 1b. 行情（报价口径）
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun QuoteGroup(state: AppState) {
    val pal = Pal.current
    GroupCard {
        ChoiceBlock(
            icon = Icons.Filled.Palette,
            title = "涨跌配色",
            subtitle = if (DisplayPrefs.upIsRed) "红涨绿跌（A 股习惯）" else "绿涨红跌（国际习惯）",
            tint = pal.up,
        ) {
            SegmentedRow(
                options = listOf(true, false),
                selected = DisplayPrefs.upIsRed,
                label = { if (it) "红涨绿跌" else "绿涨红跌" },
                onSelect = {
                    DisplayPrefs.upIsRed = it
                    state.upIsRed = it
                    DisplayPrefs.save()
                },
            )
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Bolt,
            title = "涨跌停高亮",
            subtitle = "涨停 / 跌停价加底色，涨幅榜一眼看出封板",
            tint = pal.up,
            checked = DisplayPrefs.limitHighlight,
        ) {
            DisplayPrefs.limitHighlight = it
            DisplayPrefs.save()
        }
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.Numbers,
            title = "价格位数",
            options = PriceDigitsOptions.map { it.first },
            selected = DisplayPrefs.priceDigits,
            label = { d -> PriceDigitsOptions.firstOrNull { it.first == d }?.second ?: "$d 位" },
            tint = Color(0xFF3B82F6),
            onSelect = {
                DisplayPrefs.priceDigits = it
                DisplayPrefs.save()
            },
        )
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.Tune,
            title = "涨跌幅位数",
            options = PctDigitsOptions.map { it.first },
            selected = DisplayPrefs.pctDigits,
            label = { d -> PctDigitsOptions.first { it.first == d }.second },
            tint = Color(0xFFF59E0B),
            onSelect = {
                DisplayPrefs.pctDigits = it
                DisplayPrefs.save()
            },
        )
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.Sort,
            title = "大数字单位",
            options = NumberUnitOptions.map { it.first },
            selected = DisplayPrefs.numberUnit,
            label = { v ->
                NumberUnitOptions.firstOrNull { it.first == v }?.second ?: v
            },
            tint = Color(0xFF2DD4BF),
            onSelect = {
                DisplayPrefs.numberUnit = it
                DisplayPrefs.save()
            },
        )
    }

    PendingRow(PendingQuote, "这些开关只是偏好记录，接线前改了没有可见变化。")

}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 1c. 自选列表
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun WatchGroup() {
    val pal = Pal.current
    GroupCard {
        InlineChoiceRow(
            icon = Icons.Filled.Sort,
            title = "默认排序",
            options = SortOptions.map { it.first },
            selected = DisplayPrefs.sortMode,
            label = { v -> SortOptions.firstOrNull { it.first == v }?.second ?: v },
            tint = pal.accent,
            onSelect = {
                DisplayPrefs.sortMode = it
                DisplayPrefs.save()
            },
        )
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Timeline,
            title = "迷你走势",
            subtitle = "行内画当日分时 sparkline",
            tint = Color(0xFF3FB6C8),
            checked = DisplayPrefs.showSparkline,
        ) {
            DisplayPrefs.showSparkline = it
            DisplayPrefs.save()
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.List,
            title = "成交额列",
            subtitle = "行内显示成交额（单位跟随「大数字单位」）",
            tint = Color(0xFFF59E0B),
            checked = DisplayPrefs.showAmountCol,
        ) {
            DisplayPrefs.showAmountCol = it
            DisplayPrefs.save()
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.List,
            title = "换手率列",
            subtitle = "行内显示换手率，窄屏会挤掉 sparkline",
            tint = Color(0xFFB56BE8),
            checked = DisplayPrefs.showTurnover,
        ) {
            DisplayPrefs.showTurnover = it
            DisplayPrefs.save()
        }
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.Tune,
            title = "行高",
            options = RowDensityOptions.map { it.first },
            selected = DisplayPrefs.rowDensity,
            label = { v -> RowDensityOptions.firstOrNull { it.first == v }?.second ?: v },
            tint = Color(0xFF9CA3AF),
            onSelect = {
                DisplayPrefs.rowDensity = it
                DisplayPrefs.save()
            },
        )
    }

    PendingRow(PendingWatch, "自选列表当前写死：走势常开、成交额与换手率常显。")

}

/** 实时预览：字号/比例两个滑杆一拖，这一行立刻变形 —— 不用退出去看别的页面。 */
@Composable
private fun SampleRow() {
    val pal = Pal.current
    // 比例同时压字号，才能在一行里演示两个滑杆的叠加效果
    val s = DisplayPrefs.uiScale * DisplayPrefs.fontScale
    val previewFill = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
    Column(
        Modifier
            .fillMaxWidth()
            // 预览块的淡底：先按令牌圆角裁剪，再用 drawBehind 填一块矩形 —— 等价于 `.background(颜色, 形状)`
            // 但不碰 arch-check 的门（页面层不许刷 `.background(`），也没有任何圆角/颜色字面量。
            // 颜色取 surfaceContainerHighest 的 55%：浅色下压出来约 #E7EAEE，与卡片白底有可见边界，
            // 又不像 surfaceVariant 那样抢走预览文字的对比度。
            .clip(OsShapes.control)
            .drawBehind { drawRect(previewFill) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            "实时预览",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "贵州茅台",
                    fontSize = (15f * s).sp,
                    lineHeight = (20f * s).sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                Text(
                    "600519 · 沪A",
                    fontSize = (11f * s).sp,
                    lineHeight = (15f * s).sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                NumText("1,680.00", pal.up, (16f * s).sp, FontWeight.SemiBold)
                Spacer(Modifier.height(1.dp))
                NumText("+2.31%", pal.up, (12f * s).sp, FontWeight.SemiBold)
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 2. 刷新与网络
// ─────────────────────────────────────────────────────────────────────────────────────────────


@Composable
private fun LegMatrixBlock() {
    var tick by remember { mutableStateOf(0) }
    val groups = remember(tick) { runCatching { SourceAdmin.legs() }.getOrDefault(emptyList()) }
    val overview = remember(tick) { runCatching { SourceAdmin.overviewLine() }.getOrDefault("") }
    val scheme = MaterialTheme.colorScheme

    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text(
            overview,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "按数据集看每条腿：成功率 / 平均延迟 / 冷却或最近一次被拒的原因（全部读自数据层桶统计）",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            // 动作名必须说自己读的是哪一块（UI 审计 UI-B-102）
            "重读腿表统计",
            style = MaterialTheme.typography.labelSmall,
            color = pal_accent(),
            modifier = Modifier.clickable { tick++ },
        )
    }
    if (groups.isEmpty()) {
        Text(

            // 原来写「数据层还没有数据集计划（`DayPolicy` 未体检）」，`DayPolicy` 是内部类名。
            "数据层这一轮还没给出数据集计划（体检完成后会自动出现，不用手动刷新）",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
        return
    }
    groups.forEachIndexed { index, dataset ->
        if (index > 0) Hairline()
        LegDatasetBlock(dataset)
    }
}

@Composable
private fun LegDatasetBlock(dataset: SourceAdmin.DatasetLegs) {
    val scheme = MaterialTheme.colorScheme
    val usable = dataset.legs.count { it.usable }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                dataset.datasetLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            NumText(
                text = "$usable/${dataset.legs.size} 可用",
                color = if (usable == dataset.legs.size) OkGreen else if (usable == 0) WarnAmber else scheme.onSurface,
                size = 12.sp,
                weight = FontWeight.SemiBold,
            )
        }
        dataset.legs.forEach { leg ->
            Spacer(Modifier.height(6.dp))
            LegLine(leg)
        }
    }
}

@Composable
private fun LegLine(leg: SourceAdmin.LegInfo) {
    val scheme = MaterialTheme.colorScheme
    // 灯：可用绿、不可用琥珀（不是红 —— 冷却/配额用尽是"暂时"，不是故障，红色会被当成坏源）
    val dot = if (leg.usable) OkGreen else WarnAmber
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(6.dp)
                    .drawBehind { drawCircle(dot, radius = size.minDimension / 2f) },
            )
            Spacer(Modifier.width(8.dp))
            Text(
                leg.label,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    if (leg.samples == 0) append("未测") else append("今日 ${(leg.successRate * 100).roundToInt()}%")
                    if (leg.avgMs > 0) append(" · ${leg.avgMs}ms")
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (leg.samples == 0) scheme.onSurfaceVariant else scheme.onSurface,
                maxLines = 1,
            )
        }
        // 第二行只在有话说时出现：官方给的原因文本已经中文化，UI 只截断不改写
        val note = leg.usableReason ?: leg.rejectReason
        if (note != null) {
            Text(
                note,
                style = MaterialTheme.typography.labelSmall,
                color = if (leg.usable) scheme.onSurfaceVariant else WarnAmber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 14.dp),
            )
        }
    }
}

/** 语义色：成功绿 / 警告琥珀 —— 不跟涨跌配色走（A 股下"涨"是红，用来表示"通了"会误读）。 */
private val OkGreen = Color(0xFF22C55E)
internal val WarnAmber = Color(0xFFE9A23B)

@Composable
private fun pal_accent(): Color = Pal.current.accent


//
// 撤掉的是**控件**不是落盘键：`quoteRefresh`/`detailRefresh`/`boardRefresh`/`prefetch`/
// `prefetchPatrol*`/`manualRefresh`/`timeoutSec`/`retryCount`/`parallelLimit`/`wifiOnlyHeavy`
// 十个键在 `PrefSpecs` 里标了 `locked = true`，照旧读盘、照旧进备份、`reset()` 照旧能拨回出厂值，
// 各消费点（行情/个股/榜单的轮询、`MainActivity.applyNetPreferences()`）一个没动。


// 想知道每路多久刷一次，诊断导出里的 `[PREF]` 段仍逐条打印。

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 3. 图表
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun ChartGroup() {
    GroupCard {
        ChoiceBlock(
            icon = Icons.Filled.ShowChart,
            title = "默认副图指标",
            subtitle = "K 线页下方指标区默认显示哪个",
            tint = Color(0xFFB56BE8),
            valueText = DisplayPrefs.subIndicator,
        ) {
            // 8 个指标一行放不下，拆两行各 4 个（等高，视觉上仍是一块）
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SegmentedRow(
                    options = SubIndicators.take(4),
                    selected = DisplayPrefs.subIndicator,
                    label = { it },
                    compact = true,
                    onSelect = {
                        DisplayPrefs.subIndicator = it
                        DisplayPrefs.save()
                    },
                )
                SegmentedRow(
                    options = SubIndicators.drop(4),
                    selected = DisplayPrefs.subIndicator,
                    label = { it },
                    compact = true,
                    onSelect = {
                        DisplayPrefs.subIndicator = it
                        DisplayPrefs.save()
                    },
                )
            }
        }
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.Timeline,
            title = "主图叠加",
            options = MainOverlays.map { it.second },
            selected = MainOverlays.firstOrNull { it.first == DisplayPrefs.mainOverlay }?.second ?: "MA",
            label = { it },
            tint = Color(0xFFE9A23B),
            onSelect = { label ->
                DisplayPrefs.mainOverlay = MainOverlays.first { it.second == label }.first
                DisplayPrefs.save()
            },
        )
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.CandlestickChart,
            title = "蜡烛样式",
            options = CandleOptions.map { it.first },
            selected = DisplayPrefs.candleStyle,
            label = { v -> CandleOptions.firstOrNull { it.first == v }?.second ?: v },
            tint = Color(0xFFEF4444),
            onSelect = {
                DisplayPrefs.candleStyle = it
                DisplayPrefs.save()
            },
        )
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.GridOn,
            title = "网格线",
            options = GridOptions.map { it.first },
            selected = DisplayPrefs.chartGridAlpha,
            label = { v -> GridOptions.firstOrNull { it.first == v }?.second ?: "$v" },
            tint = Color(0xFF9CA3AF),
            onSelect = {
                DisplayPrefs.chartGridAlpha = it
                DisplayPrefs.save()
            },
        )
        Hairline()
        // 7 个档位塞不进行内（`InlineChoiceRow` 内容区约 290dp，7 个胶囊会溢出被裁）：
        // 改成整宽分段行（内部可横向滚动），当前值同时写在右侧，避免"选中项在屏幕外"看不见。
        ChoiceBlock(
            icon = Icons.Filled.Schedule,
            title = "默认周期",
            subtitle = "个股页 K 线默认打开哪个周期",
            tint = Color(0xFF3B82F6),
            valueText = PeriodTitle(DisplayPrefs.defaultPeriod),
        ) {
            SegmentedRow(
                options = PeriodOptions.map { it.first },
                selected = DisplayPrefs.defaultPeriod,
                label = { v -> PeriodOptions.firstOrNull { it.first == v }?.second ?: v },
                compact = true,
                onSelect = {
                    DisplayPrefs.defaultPeriod = it
                    DisplayPrefs.save()
                },
            )
        }
        Hairline()
        InlineChoiceRow(
            icon = Icons.Filled.List,
            title = "每页根数",
            options = PageSizeOptions,
            selected = DisplayPrefs.klinePageSize,
            label = { "$it" },
            tint = Color(0xFF2DD4BF),
            onSelect = {
                DisplayPrefs.klinePageSize = it
                DisplayPrefs.save()
            },
        )
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Bolt,
            title = "九转序列",
            subtitle = "K 线图上默认显示 TD 九转（1~9）",
            tint = Color(0xFFB56BE8),
            checked = DisplayPrefs.showTd,
        ) {
            DisplayPrefs.showTd = it
            DisplayPrefs.save()
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Tune,
            title = "十字光标",
            subtitle = "长按图表显示十字线与对应价格/时间",
            tint = Color(0xFF3B82F6),
            checked = DisplayPrefs.crosshair,
        ) {
            DisplayPrefs.crosshair = it
            DisplayPrefs.save()
        }
    }

    PendingRow(PendingChart, "K 线当前固定网格 / 实心蜡烛 / 日 K / 无十字光标。")

}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 3b. 数据源（延迟探测）
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 面板行序固定：通达信 → 东方财富 → 腾讯财经 → 新浪财经 → 同花顺 → 财联社。 */

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 6. 市场模式
// ─────────────────────────────────────────────────────────────────────────────────────────────


//
// 旧位置留一条方向说明而不是留白：真正能改市场的地方只有一个 —— 「我的」页的市场区
// （`ProfileScreen` 的 `state.setMarket(key, navigate = false)`），设置页不再有第二个入口。
// 旧深链 `Route.Settings(setOf("市场"))` 现在落到「数据与刷新」页（组已从页表移除，
// `SettingsDeepLinkProbe` 会把它判成"不存在的组"而拒绝打开该组，不会崩）。

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 7. 字体
// ─────────────────────────────────────────────────────────────────────────────────────────────


@Composable
private fun FontGroup() {
    val pal = Pal.current
    GroupCard {
        ChoiceBlock(
            icon = Icons.Filled.TextFields,
            title = "字重",
            subtitle = "细/常规/粗各差一档；即时生效",
            tint = pal.accent,
            valueText = FontWeightLabels[DisplayPrefs.fontWeight] ?: "常规",
        ) {
            SegmentedRow(
                options = FontWeightOptions.map { it.first },
                selected = DisplayPrefs.fontWeight,
                label = { FontWeightLabels[it] ?: it },
                compact = true,
                onSelect = {
                    DisplayPrefs.fontWeight = it
                    DisplayPrefs.save()
                },
            )
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Pin,
            title = "数字等宽",
            subtitle = "开启后价格列按同一字宽排，跳数时不左右抖",
            tint = pal.accent,
            checked = DisplayPrefs.tabularDigits,
        ) {
            DisplayPrefs.tabularDigits = it
            DisplayPrefs.save()
        }
        Hairline()
        FontSample(
            weight = osWeight(DisplayPrefs.fontWeight),
            tabular = DisplayPrefs.tabularDigits,
        )
    }
}

/** 字体实时预览：同一行同时体现字重与等宽效果。 */
@Composable
private fun FontSample(weight: FontWeight, tabular: Boolean) {
    val base = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = if (tabular) "tnum" else null)
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(
            "实时预览",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("1,680.00", style = base, fontWeight = weight, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.width(10.dp))
            Text("+2.31%", style = base, fontWeight = weight, color = Pal.current.up)
            Spacer(Modifier.width(10.dp))
            // 第三段最长的串给 weight(1f) + 不换行截断：125% 字号下三段并排会把卡片撑破
            // （UI 审计 UI-B-033）。前两段短、固定；只有它退让。
            Text(
                "111.11 / 999,999.99",
                style = base.copy(fontSize = MaterialTheme.typography.bodyMedium.fontSize),
                fontWeight = weight,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 8. 分析（支撑阻力 / 因子 / 趋势）
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * 三个分析项目的参数。默认值照搬各项目自带的默认，改坏可以逐张卡「恢复默认」，
 * 也可以在存储组里整页重置（DisplayPrefs.reset() 已含这些键）。
 */
@Composable
private fun AnalysisGroup() {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SupportResistanceCard()
        FactorCard()
        TrendCard()
    }

    PendingRow(PendingAnalysis, "算法已算出来，渲染层还没读这几个开关。")

}

@Composable
private fun SupportResistanceCard() {
    val pal = Pal.current
    Column {
        SectionCaption("支撑阻力", "从 K 线高低点聚类出关键价位")
        GroupCard {
            SwitchRow(
                icon = Icons.Filled.Timeline,
                title = "启用支撑阻力",
                subtitle = "关掉后不发结构分析请求，个股页也不画线",
                tint = pal.accent,
                checked = DisplayPrefs.srEnabled,
            ) {
                DisplayPrefs.srEnabled = it
                DisplayPrefs.save()
            }
            if (!DisplayPrefs.srEnabled) {
                DisabledHint("已关闭：下列参数保留生效前的取值，重新打开即恢复。")
            } else {
                // 「聚类容差」(srTolerance) 当前算法是单周期密度剖面、没有多周期聚类，
                // 调了不生效，所以不出这一行；键保留在 DisplayPrefs 里等算法补上再放回来。
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.TouchApp,
                    title = "最小触碰",
                    tint = pal.accent,
                    options = TouchOptions,
                    selected = DisplayPrefs.srMinTouches,
                    label = { "$it 次" },
                    onSelect = {
                        DisplayPrefs.srMinTouches = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.HourglassEmpty,
                    title = "衰减半衰期",
                    tint = pal.accent,
                    options = HalfLifeOptions.map { it.first },
                    selected = DisplayPrefs.srHalfLife,
                    label = { v -> HalfLifeOptions.firstOrNull { it.first == v }?.second ?: "$v" },
                    onSelect = {
                        DisplayPrefs.srHalfLife = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.Layers,
                    title = "每侧条数",
                    tint = pal.accent,
                    options = LevelOptions,
                    selected = DisplayPrefs.srLevels,
                    label = { "$it 条" },
                    onSelect = {
                        DisplayPrefs.srLevels = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.GridOn,
                    title = "箱宽",
                    tint = pal.accent,
                    options = SRBinOptions.map { it.first },
                    selected = DisplayPrefs.srBinWidth,
                    label = { v -> SRBinOptions.firstOrNull { it.first == v }?.second ?: "$v" },
                    onSelect = {
                        DisplayPrefs.srBinWidth = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                SwitchRow(
                    icon = Icons.Filled.BarChart,
                    title = "成交量加权",
                    subtitle = "关掉按停留时间计权",
                    tint = pal.accent,
                    checked = DisplayPrefs.srVolumeWeighted,
                ) {
                    DisplayPrefs.srVolumeWeighted = it
                    DisplayPrefs.save()
                }
                ResetLink {
                    DisplayPrefs.srBinWidth = 25
                    DisplayPrefs.srMinTouches = 2
                    DisplayPrefs.srHalfLife = 60
                    DisplayPrefs.srLevels = 3
                    DisplayPrefs.srVolumeWeighted = true
                    DisplayPrefs.save()
                }
            }
        }
    }
}

@Composable
private fun FactorCard() {
    val pal = Pal.current
    val active = DisplayPrefs.factorSets.split(',').filter { it.isNotBlank() }.toSet()
    Column {
        SectionCaption("因子", "多因子打分与榜单口径")
        GroupCard {
            SwitchRow(
                icon = Icons.Filled.Widgets,
                title = "启用因子打分",
                subtitle = "关掉后因子榜置灰、不再请求因子接口",
                tint = pal.accent,
                checked = DisplayPrefs.factorEnabled,
            ) {
                DisplayPrefs.factorEnabled = it
                DisplayPrefs.save()
            }
            if (!DisplayPrefs.factorEnabled) {
                DisabledHint("已关闭：下列参数保留生效前的取值，重新打开即恢复。")
            } else {
                Hairline()
                RowScaffold(
                    icon = Icons.Filled.GridView,
                    title = "因子集",
                    subtitle = "至少留一组；勾掉的组不参与打分",
                    tint = pal.accent,
                    trailing = {},
                ) {
                    MultiChipRow(
                        options = FactorSetOptions,
                        selected = active,
                        onToggle = { value ->
                            val next = if (value in active) active - value else active + value
                            // 全取消等于没有因子可用，保留最后一项不动
                            if (next.isNotEmpty()) {
                                DisplayPrefs.factorSets = FactorSetOptions.map { it.first }
                                    .filter { it in next }
                                    .joinToString(",")
                                DisplayPrefs.save()
                            }
                        },
                    )
                }
                Hairline()
                // 4 档带单位会顶出卡宽，所以单位放副标题 + 右侧当前值，选项只留数字
                ChoiceBlock(
                    icon = Icons.Filled.DateRange,
                    title = "回看窗口",
                    subtitle = "单位：K 线根数（日线即交易日）",
                    tint = pal.accent,
                    valueText = "${DisplayPrefs.factorWindow} 根",
                ) {
                    SegmentedRow(
                        options = FactorWindowOptions,
                        selected = DisplayPrefs.factorWindow,
                        label = { "$it" },
                        compact = true,
                        onSelect = {
                            DisplayPrefs.factorWindow = it
                            DisplayPrefs.save()
                        },
                    )
                }
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.Sort,
                    title = "排序口径",
                    tint = pal.accent,
                    options = FactorRankOptions.map { it.first },
                    selected = DisplayPrefs.factorRank,
                    label = { v -> FactorRankOptions.firstOrNull { it.first == v }?.second ?: v },
                    onSelect = {
                        DisplayPrefs.factorRank = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.FilterAlt,
                    title = "IC 门限",
                    tint = pal.accent,
                    options = IcGateOptions.map { it.first },
                    selected = DisplayPrefs.factorIcGate,
                    label = { v -> IcGateOptions.firstOrNull { it.first == v }?.second ?: "0.0$v" },
                    onSelect = {
                        DisplayPrefs.factorIcGate = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                SwitchRow(
                    icon = Icons.Filled.Visibility,
                    title = "显示弱因子",
                    subtitle = "|IC| 低于阈值的也列出，默认只给强因子",
                    tint = pal.accent,
                    checked = DisplayPrefs.showWeakFactors,
                ) {
                    DisplayPrefs.showWeakFactors = it
                    DisplayPrefs.save()
                }
                Hairline()
                ScaleSliderRow(
                    icon = Icons.Filled.FilterAlt,
                    title = "弱因子阈值",
                    subtitle = "低于该值的算弱因子，需开上一项才可见",
                    tint = pal.accent,
                    value = DisplayPrefs.factorWeakPct.toFloat(),
                    valueText = "${DisplayPrefs.factorWeakPct}%",
                    range = 10f..40f,
                    intervals = 6,
                ) {
                    DisplayPrefs.factorWeakPct = it.roundToInt()
                    DisplayPrefs.save()
                }
                ResetLink {
                    DisplayPrefs.factorSets = DisplayPrefs.FactorIds.joinToString(",")
                    DisplayPrefs.factorWindow = 60
                    DisplayPrefs.factorRank = "SCORE"
                    DisplayPrefs.factorIcGate = 2
                    DisplayPrefs.showWeakFactors = false
                    DisplayPrefs.factorWeakPct = 20
                    DisplayPrefs.save()
                }
            }
        }
    }
}

@Composable
private fun TrendCard() {
    val pal = Pal.current
    Column {
        SectionCaption("趋势分析", "PA_Agent：五信号投票与量价结构")
        GroupCard {
            SwitchRow(
                icon = Icons.Filled.ShowChart,
                title = "启用趋势分析",
                subtitle = "关掉后个股页不显示多空结构与风险提示",
                tint = pal.accent,
                checked = DisplayPrefs.paEnabled,
            ) {
                DisplayPrefs.paEnabled = it
                DisplayPrefs.save()
            }
            if (!DisplayPrefs.paEnabled) {
                DisabledHint("已关闭：下列参数保留生效前的取值，重新打开即恢复。")
            } else {
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.ShowChart,
                    title = "结构灵敏度",
                    tint = pal.accent,
                    options = SensitivityOptions.map { it.first },
                    selected = DisplayPrefs.paSensitivity,
                    label = { v -> SensitivityOptions.firstOrNull { it.first == v }?.second ?: "$v" },
                    onSelect = {
                        DisplayPrefs.paSensitivity = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.TrendingUp,
                    title = "放量阈值",
                    tint = pal.accent,
                    options = SurgeOptions.map { it.first },
                    selected = DisplayPrefs.paVolumeSurge,
                    label = { v -> SurgeOptions.firstOrNull { it.first == v }?.second ?: "${v / 10f}×" },
                    onSelect = {
                        DisplayPrefs.paVolumeSurge = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.TrendingDown,
                    title = "缩量阈值",
                    tint = pal.accent,
                    options = ShrinkOptions.map { it.first },
                    selected = DisplayPrefs.paVolumeShrink,
                    label = { v -> ShrinkOptions.firstOrNull { it.first == v }?.second ?: "${v / 10f}×" },
                    onSelect = {
                        DisplayPrefs.paVolumeShrink = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                InlineChoiceRow(
                    icon = Icons.Filled.Straighten,
                    title = "结构窗口",
                    tint = pal.accent,
                    options = StructWindowOptions,
                    selected = DisplayPrefs.paStructWindow,
                    label = { "$it 根" },
                    onSelect = {
                        DisplayPrefs.paStructWindow = it
                        DisplayPrefs.save()
                    },
                )
                Hairline()
                SwitchRow(
                    icon = Icons.Filled.Warning,
                    title = "风险提示",
                    subtitle = "结构破坏、放量滞涨时在个股页置顶提醒",
                    tint = pal.accent,
                    checked = DisplayPrefs.paRiskHint,
                ) {
                    DisplayPrefs.paRiskHint = it
                    DisplayPrefs.save()
                }
                ResetLink {
                    DisplayPrefs.paSensitivity = 2
                    DisplayPrefs.paVolumeSurge = 15
                    DisplayPrefs.paVolumeShrink = 7
                    DisplayPrefs.paStructWindow = 40
                    DisplayPrefs.paRiskHint = true
                    DisplayPrefs.save()
                }
            }
        }
    }
}

/** 总开关关掉时顶替整块参数：说明参数没丢，只是不生效。 */
@Composable
private fun DisabledHint(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 14.dp, top = 2.dp, bottom = 12.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 卡外的小节标题：比折叠组的标题轻一档，用来在「分析」里分出三张卡。 */
// ─────────────────────────────────────────────────────────────────────────────────────────────
// 1.9 外观材质（亚克力 / 背景模糊）
//
// 设计底线：**不吃性能**。默认 SUBTLE 只有半透明 + 顶部高光，一行 shader 都不跑。
// **到 STRONG 也不做真实背景模糊**：`Glass.kt` 全档 `blurRadius = 0.dp`，全库也没有
// `Modifier.blur` 调用点（Compose 模糊不了"身后内容"，真要做是每帧离屏渲染，见 `Glass.kt:78-85`）。


// 每个键的消费者：Glass.kt（材质渲染）、OsCard（卡片底）、底部栏（压在内容上的那层）、Motion.kt（动效）。
// ─────────────────────────────────────────────────────────────────────────────────────────────

private val MaterialLevelOptions = listOf("OFF" to "关", "SUBTLE" to "轻", "STRONG" to "强")
private val MotionLevelOptions = listOf("FULL" to "完整", "REDUCED" to "精简")

private fun materialLabel(key: String): String =
    MaterialLevelOptions.firstOrNull { it.first == key }?.second ?: "轻"

/** 每档的代价必须写在副标题里：说"更耗电"比说"更强的材质"诚实。 */
private fun materialCost(key: String): String = when (key.uppercase()) {
    "OFF" -> "关：与旧版逐像素一致，纯不透明、无高光"
    // 全档 `blurRadius = 0`、全库无 `Modifier.blur` 调用点（`Glass.kt:78-85` 自己写了原因：
    // Compose 模糊不了"身后内容"，数据密集界面上真模糊还会压垮数字可读性）。
    // 文案不许再宣称系统模糊，只承诺它真实做的事：更透 + 更重描边/阴影（r3d-03）。
    "STRONG" -> "强：悬浮层更透（背景透出更多）+ 更重的描边与投影，透明度与耗电都高于「轻」；不做真实背景模糊"
    else -> "轻：仅半透明与顶部高光，无模糊 —— 几乎零额外开销"
}

private fun motionLabel(key: String): String =
    MotionLevelOptions.firstOrNull { it.first == key }?.second ?: "完整"

/** 折叠头的只读摘要 = 组内那一行诊断的同一句话，两处口径永远一致。 */
/**
 * 折行版的诊断（给 [InfoRow] 用）：`InfoRow` 里标题是 `weight(1f)`、值是单行定宽，
 * 全长串（「材质 轻 · 透明开 · 不透明度 94% · 动效 完整」）会把标题挤成「当前 / 生效」两行。
 * 折叠头摘要仍用全长串 —— 那里有整行宽度。
 */
private fun materialDiagnosticShort(): String =
    // 三个裸值（轻 · 94% · 完整）读者无法判断各自是什么（UI 审计 UI-B-006）：
    // 94% 是"不透明度上限"；第三槽以前在透明开关后换成「不透明」，同一槽位两种含义。
    // 现在每个值都带标签，第三槽恒为"动效"。
    "材质${materialLabel(DisplayPrefs.materialLevel)}" +
        " · 不透明度上限 ${DisplayPrefs.glassAlpha}%" +
        " · 动效${if (DisplayPrefs.reduceTransparency) "（不透明白底）" else motionLabel(DisplayPrefs.motionLevel)}"

private fun materialDiagnostic(): String =
    // 写「上限」不是抠字眼：`Glass.kt` 的公式是 `α = min(档位默认, glassAlpha/100)`，
    // 强档本身只有 86% 时把 94 读成"实际不透明度"就错了。
    "材质 ${materialLabel(DisplayPrefs.materialLevel)} · 透明${if (DisplayPrefs.reduceTransparency) "关" else "开"} · " +
        "不透明度上限 ${DisplayPrefs.glassAlpha}% · 动效 ${motionLabel(DisplayPrefs.motionLevel)}"

@Composable
private fun MaterialGroup() {
    val pal = Pal.current
    val level = DisplayPrefs.materialLevel.uppercase()
    val reduced = DisplayPrefs.reduceTransparency
    // 预览器不注入宿主 → null 按"有马达"处理，样张里的文案才是真机会看到的默认形态
    val hasVibrator = com.ceres.ui.data.Haptics.currentHost?.hasVibrator ?: true

    GroupCard {
        ChoiceBlock(
            icon = Icons.Filled.Layers,
            title = "材质强度",
            subtitle = materialCost(level),
            tint = pal.accent,
            valueText = materialLabel(level),
        ) {
            SegmentedRow(
                options = MaterialLevelOptions.map { it.first },
                selected = level,
                label = { materialLabel(it) },
                onSelect = {
                    DisplayPrefs.materialLevel = it
                    DisplayPrefs.save()
                },
            )
        }
        Hairline()
        // 连续透明度滑块：档位决定投影/描边与 α 上限，滑块只负责"往下更透"。
        // 关档时灰掉 —— 那时材质层退化成不透明基线，滑块留着可拖反而误导。
        //
        // 文案口径（Lead 2026-11-26 定，范围与优先级归 designscout，本页只读写值）：
        // 这是**上限**语义 —— α = min(档位默认, 本值/100)，所以本值调高不会让已经更透的档位变实。
        // 因此不许写"越透明越好"这类绝对句，只能写"最多可到 X%"。
        ScaleSliderRow(
            icon = Icons.Filled.Opacity,
            title = "材质透明度上限",
            subtitle = when {
                level == "OFF" -> "材质已关闭：本上限只在轻 / 强档生效"
                reduced -> "「减少透明」开着，它覆盖本上限（当前按不透明渲染）"
                else -> "最多可到 ${DisplayPrefs.glassAlpha}%：档位本身更透时按档位走"
            },
            tint = pal.accent,
            value = DisplayPrefs.glassAlpha.toFloat(),
            valueText = "${DisplayPrefs.glassAlpha}%",
            range = 65f..100f,
            intervals = 7,
            enabled = level != "OFF" && !reduced,
        ) {
            DisplayPrefs.glassAlpha = it.roundToInt()
            DisplayPrefs.save()
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.VerifiedUser,
            title = "减少透明",
            subtitle = "半透明退化为不透明卡片；覆盖上面的档位",
            tint = Color(0xFF22C55E),
            checked = reduced,
        ) {
            DisplayPrefs.reduceTransparency = it
            DisplayPrefs.save()
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Cloud,
            title = "背景云雾",
            subtitle = "极浅的固定云雾底，深色浅色都有；与材质档互不影响",
            tint = Color(0xFF0EA5E9),
            checked = DisplayPrefs.cloudBackground,
        ) {
            DisplayPrefs.cloudBackground = it
            DisplayPrefs.save()
        }
        Hairline()
        SwitchRow(
            icon = Icons.Filled.Vibration,
            title = "触感反馈",
            subtitle = if (hasVibrator)
                "轻点/滚动/拖拽/到边界各有一次短振；关掉就完全不振"
            else "这台设备没有振动马达（或系统未开放），开关不影响任何东西",
            tint = Color(0xFF8B5CF6),
            checked = DisplayPrefs.hapticFeedback,
        ) {
            DisplayPrefs.hapticFeedback = it
            // 这里**不再**手工同步 `Haptics.enabled`：触感是事件读取类，真值由 provider
            // （`theme/RuntimePrefsSync.kt` 里的 `HAPTICS_PROVIDER`）在每次 fire 时求值，
            // 所以下面那句 confirm 读到的已经是新值。手工同步正是 12-25「开关关不掉/不震」

            DisplayPrefs.save()

            if (it) com.ceres.ui.data.Haptics.confirm()
        }
        Hairline()
        ChoiceBlock(
            icon = Icons.Filled.Bolt,
            title = "动效强度",
            subtitle = if (DisplayPrefs.motionLevel == "REDUCED")
                "精简：关掉入场错峰与呼吸动画，切页更直接"
            else "完整：入场错峰、呼吸与按压回弹都保留",
            tint = Color(0xFFF59E0B),
            valueText = motionLabel(DisplayPrefs.motionLevel),
        ) {
            SegmentedRow(
                options = MotionLevelOptions.map { it.first },
                selected = DisplayPrefs.motionLevel.uppercase(),
                label = { motionLabel(it) },
                onSelect = {
                    DisplayPrefs.motionLevel = it
                    DisplayPrefs.save()
                },
            )
        }
        Hairline()
        // 只读诊断：当前真正生效的那一套（三个键叠出来的结果），排查"我改了怎么没变"时第一眼就看这里
        InfoRow(
            Icons.Filled.EditNote,
            "当前生效",
            materialDiagnosticShort(),
            pal.accent,
        )
    }



    PendingRow(PendingMaterial, "材质与动效的渲染侧还没接上：开关会保存，但下一版才看得出效果。")
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 8.0 AI 分析团队（契约：ui/analysis/AnalysisModels.kt；消费者：AnalysisScreen / DefaultAnalysisEngine）
//
// 默认值一律「开箱即用」：不改任何一项也能直接点「开始分析」——不勾消息面（要多拉资讯）、
// 不开大模型（不联网不烧 token）。
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * 设置页「默认分析范围」的可选值。
 *
 * **排除 QUANT**（2026-12-10，T-022）：量化归纳档的标的必须由量化结果页把命中带进来，
 * 在设置里把它设成默认等于"每次进分析页都是空列表 + 按钮点不动"。
 * 它只作为**页面内的临时范围**出现（`AnalysisScreen` 的分段选择器仍是五档）。
 * 白名单（`PrefSpecs` 的 `analysisScope` options）与之一致，`PrefRoundTripProbe` 会盯这条。
 */
private val AnalysisScopeOptions: List<AnalysisScope> =
    AnalysisScope.entries.filter { it != AnalysisScope.QUANT }
private val AnalysisDepthOptions: List<AnalysisDepth> = AnalysisDepth.values().toList()
private val MaxTargetsOptions = listOf(6, 12, 20, 30)
private val KeepHistoryOptions = listOf(0, 5, 10, 20)

/** 大模型来源（与 PrefSpecs 的 analysisLlmSource options 一致）：内置免费 / 自定义端点。 */
private val LlmSourceOptions = listOf("FREE", "CUSTOM")

/** 目录更新时间戳格式（与报告时间同口径）。 */
private val CatalogClockFormat = SimpleDateFormat("MM-dd HH:mm", Locale.US)
private fun catalogTime(ms: Long): String = if (ms <= 0L) "—" else CatalogClockFormat.format(Date(ms))

/** 存的字符串 → 枚举；手改过备份或旧版本残留时回落到 [fallback]。 */
private fun scopeOf(key: String): AnalysisScope =
    AnalysisScope.values().firstOrNull { it.name == key } ?: AnalysisScope.STOCK

private fun depthOf(key: String): AnalysisDepth =
    AnalysisDepth.values().firstOrNull { it.name == key } ?: AnalysisDepth.STANDARD

/**
 * 分段按钮上的短标签。枚举里的 `label` 是「个股分析 / 自选股分析 / 板块分析 / 行情分析」，
 * 四个并排会比一屏宽（会裁掉第四档半个字），所以药丸上用两字版，完整名字与含义靠标题行的
 * `valueText` + 副标题 `hint` 表达。
 */
private fun scopeShort(scope: AnalysisScope): String = when (scope) {
    AnalysisScope.STOCK -> "个股"
    AnalysisScope.WATCHLIST -> "自选"
    AnalysisScope.BOARD -> "板块"
    AnalysisScope.MARKET -> "大盘"
    // 第五档只在量化结果页作为默认范围出现（设置页默认范围里不推荐选它：
    // 它要"从量化页带命中进来"，在别处选它等于空跑）
    AnalysisScope.QUANT -> "量化"
}

/** 「大模型开关」当前状态的一行摘要（设置首页入口卡 / 我的页入口 / 「大模型」组折叠头 / AI 分析页跳转行共用）。 */
internal fun llmSwitchSummary(): String = when {
    !DisplayPrefs.analysisUseLlm -> "已关闭 · 只用本地规则"
    AnalysisSettings.llmRoute() == null -> "已开启 · 大模型（未填端点）"
    DisplayPrefs.analysisLlmSource == "CUSTOM" -> "已开启 · 自定义端点"
    else -> "已开启 · 内置免费模型"
}

/** 收起时的一行摘要：范围 · 深度 · 开了几位分析师 · 是否联网。 */
private fun analysisSummary(): String {
    val len = listOf(
        DisplayPrefs.analysisWithTechnical,
        DisplayPrefs.analysisWithCapital,
        DisplayPrefs.analysisWithSentiment,
        DisplayPrefs.analysisWithFundamental,
        DisplayPrefs.analysisWithNews,
    ).count { it }
    val depth = depthOf(DisplayPrefs.analysisDepth)
    val llmText = when {
        !DisplayPrefs.analysisUseLlm -> " · 本地规则"
        AnalysisSettings.llmRoute() == null -> " · 大模型（未填端点）"
        DisplayPrefs.analysisLlmSource == "CUSTOM" -> " · 大模型"
        else -> " · 免费大模型"
    }
    return "${scopeOf(DisplayPrefs.analysisScope).label} · ${depth.label} ${depth.debateRounds} 轮 · ${len} 位分析师" + llmText
}

@Composable
private fun AnalysisTeamSection(state: AppState, expanded: Boolean, onToggle: () -> Unit) {
    CollapsibleSection("AI 分析团队", expanded, onToggle, summary = analysisSummary()) {

        val pal = Pal.current
        val depth = depthOf(DisplayPrefs.analysisDepth)

        // 说明卡：先说清「是什么、默认不花钱」——这组设置最容易被误解成"要配 API 才能用"
        GroupCard {
            NoticeBlock(
                icon = Icons.Filled.Groups,
                title = "本地规则引擎，5 位分析师并行",
                body = "技术面 / 资金面 / 情绪面 / 基本面 / 消息面各出一份证据与打分 → 多空结构化辩论 → 风控复核 → 组合经理给结论。" +
                    "结论完全由你自己的行情数据推出来。联网只发生在两处：①拉行情/K线/财报/盘口/资讯" +
                    "（命中缓存时不发请求）；②大模型开关打开时调用模型（设置 → 大模型开关）。关掉大模型 ≠ 断网可用。",
                tint = pal.accent,
            )
            Hairline()
            NoticeBlock(
                icon = Icons.Filled.VerifiedUser,
                title = "大模型：润色 + 消息面简报",
                body = "在「设置 → 大模型开关」里开关并选来源（内置免费模型免 Key，或自己的端点）。" +
                    "它只把已有证据改写成通顺中文、把当日要闻压成简报，不产生新数字；关掉后 AI 分析仍可只用本地规则。",
                tint = Color(0xFF0EA5E9),
            )
        }

        Spacer(Modifier.height(14.dp))
        SectionCaption("默认分析类型", "点「开始分析」时预选的那一档，随时可改")

        GroupCard {
            // 四个选项带「分析」二字（个股分析/自选股分析/板块分析/行情分析），一行塞不下会被裁掉半个——
            // 用 ChoiceBlock 换到下一排，顺便把这一档的含义写出来。
            ChoiceBlock(
                icon = Icons.Filled.SmartToy,
                title = "分析类型",
                subtitle = scopeOf(DisplayPrefs.analysisScope).hint,
                tint = pal.accent,
                valueText = scopeOf(DisplayPrefs.analysisScope).label,
            ) {
                SegmentedRow(
                    options = AnalysisScopeOptions,
                    selected = scopeOf(DisplayPrefs.analysisScope),
                    label = { scopeShort(it) },
                    onSelect = {
                        DisplayPrefs.analysisScope = it.name
                        DisplayPrefs.save()
                    },
                )
            }
            Hairline()
            // 深度要写清楚轮数与证据条数，一行塞不下，用 ChoiceBlock 换到下一排
            ChoiceBlock(
                icon = Icons.Filled.Psychology,
                title = "分析深度",
                subtitle = "${depth.label}：辩论 ${depth.debateRounds} 轮 · 最多 ${depth.maxEvidence} 条证据",
                tint = Color(0xFF8B5CF6),
                valueText = depth.label,
            ) {
                SegmentedRow(
                    options = AnalysisDepthOptions,
                    selected = depth,
                    label = { it.label },
                    onSelect = {
                        DisplayPrefs.analysisDepth = it.name
                        DisplayPrefs.save()
                    },
                )
            }
            Hairline()
            SwitchRow(
                icon = Icons.Filled.Language,
                title = "结合当日市场情绪",
                subtitle = "指数涨跌、涨跌家数、涨停数进环境段",
                tint = Color(0xFFF59E0B),
                checked = DisplayPrefs.analysisWithMarketContext,
            ) {
                DisplayPrefs.analysisWithMarketContext = it
                DisplayPrefs.save()
            }
            Hairline()
            ActionRow(
                icon = Icons.Filled.SmartToy,
                title = "大模型开关",
                subtitle = llmSwitchSummary() + " · 点这里去开关 / 选来源",
                tint = Color(0xFF0EA5E9),
            ) { state.push(Route.Settings(view = SettingsView.LLM)) }
        }

        Spacer(Modifier.height(14.dp))
        SectionCaption("分析师团队", "关掉的席位不参与辩论，结论里也不会出现它的依据")

        GroupCard {
            SwitchRow(
                icon = Icons.Filled.CandlestickChart,
                title = "技术面",
                subtitle = "均线结构、量价配合、形态与超买超卖",
                tint = pal.up,
                checked = DisplayPrefs.analysisWithTechnical,
            ) { DisplayPrefs.analysisWithTechnical = it; DisplayPrefs.save() }
            Hairline()
            SwitchRow(
                icon = Icons.Filled.AccountBalanceWallet,
                title = "资金面",
                subtitle = "主力净流入、大单占比、五档挂单压力",
                tint = Color(0xFF3B82F6),
                checked = DisplayPrefs.analysisWithCapital,
            ) { DisplayPrefs.analysisWithCapital = it; DisplayPrefs.save() }
            Hairline()
            SwitchRow(
                icon = Icons.Filled.Mood,
                title = "情绪面",
                subtitle = "换手与量比、涨跌停氛围、板块轮动位置",
                tint = Color(0xFFF59E0B),
                checked = DisplayPrefs.analysisWithSentiment,
            ) { DisplayPrefs.analysisWithSentiment = it; DisplayPrefs.save() }
            Hairline()
            SwitchRow(
                icon = Icons.Filled.Insights,
                title = "基本面",
                subtitle = "估值分位、盈利能力与成长质量",
                tint = Color(0xFF2DD4BF),
                checked = DisplayPrefs.analysisWithFundamental,
            ) { DisplayPrefs.analysisWithFundamental = it; DisplayPrefs.save() }
            Hairline()
            SwitchRow(
                icon = Icons.Filled.Article,
                title = "消息面",
                subtitle = "公告与资讯摘要；额外拉一次资讯接口，较慢",
                tint = Color(0xFF8B5CF6),
                checked = DisplayPrefs.analysisWithNews,
            ) { DisplayPrefs.analysisWithNews = it; DisplayPrefs.save() }
        }

        Spacer(Modifier.height(14.dp))
        SectionCaption("批量与历史", "自选 / 板块一次分析几只、本地留几次结果")

        GroupCard {
            InlineChoiceRow(
                icon = Icons.Filled.GridView,
                title = "一次最多",
                options = MaxTargetsOptions,
                selected = DisplayPrefs.analysisMaxTargets,
                label = { if (it == 0) "0 只" else "$it 只" },
                tint = Color(0xFF3B82F6),
            ) {
                DisplayPrefs.analysisMaxTargets = it
                DisplayPrefs.save()
            }
            Hairline()
            InlineChoiceRow(
                icon = Icons.Filled.History,
                title = "保留历史",
                options = KeepHistoryOptions,
                selected = DisplayPrefs.analysisKeepHistory,
                label = { if (it == 0) "不留" else "$it 次" },
                tint = Color(0xFF9CA3AF),
            ) {
                DisplayPrefs.analysisKeepHistory = it
                DisplayPrefs.save()
            }
            ResetLink {
                DisplayPrefs.analysisScope = "STOCK"
                DisplayPrefs.analysisDepth = "STANDARD"
                DisplayPrefs.analysisWithTechnical = true
                DisplayPrefs.analysisWithCapital = true
                DisplayPrefs.analysisWithSentiment = true
                DisplayPrefs.analysisWithFundamental = true
                DisplayPrefs.analysisWithNews = false
                DisplayPrefs.analysisWithMarketContext = true
                DisplayPrefs.analysisMaxTargets = 12
                DisplayPrefs.analysisKeepHistory = 10
                DisplayPrefs.save()
            }
        }

    }
}


@Composable
private fun LlmSection(expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current
    val useLlm = DisplayPrefs.analysisUseLlm
    val llmSource = DisplayPrefs.analysisLlmSource
    val catalogScope = rememberCoroutineScope()
    var catalogTick by remember { mutableIntStateOf(0) }
    var catalogBusy by remember { mutableStateOf(false) }
    var catalogMsg by remember { mutableStateOf("") }
    val catalogStatus = remember(catalogTick) { FreeLlmCatalog.status() }

    // 打开设置页且选了内置免费：如果到了 12h 检查窗口就顺手查一次（App 启动时也查）。
    LaunchedEffect(useLlm, llmSource) {
        if (useLlm && llmSource != "CUSTOM") {
            val r = withContext(Dispatchers.IO) { FreeLlmCatalog.refreshIfDue() }
            if (r.changed) catalogMsg = r.message
            catalogTick++
        }
    }

    CollapsibleSection("大模型", expanded, onToggle, summary = llmSwitchSummary()) {
        GroupCard {
            NoticeBlock(
                icon = Icons.Filled.SmartToy,
                title = "大模型开关 · 总开关",
                body = "开启后：「AI 分析团队」的结论句润色与发现页「AI 消息面分析」简报走大模型；" +
                    "关掉后 AI 分析只用本地规则、发现页不显示简报。默认开启，内置免费模型免 Key。",
                tint = Color(0xFF0EA5E9),
            )
            Hairline()
            SwitchRow(
                icon = Icons.Filled.AutoAwesome,
                title = "大模型开关",
                subtitle = "润色 + 消息面简报的总开关；只改写人话、不产生新数字",
                tint = Color(0xFF0EA5E9),
                checked = useLlm,
            ) {
                DisplayPrefs.analysisUseLlm = it
                DisplayPrefs.save()
            }
        }

        // 来源选择 + 三行输入只在总开关打开时出现：关着还摆着空框，会让人以为"不填就是没配好"
        if (useLlm) {
            Spacer(Modifier.height(14.dp))
            SectionCaption("大模型来源", "内置免费模型免 Key 直接用；自定义端点填自己的 OpenAI 兼容接口")
            GroupCard {
                ChoiceBlock(
                    icon = Icons.Filled.AutoAwesome,
                    title = "模型来源",
                    subtitle = if (llmSource == "CUSTOM") "用下面填的端点、模型名与密钥"
                    else "免 Key 直连免费模型；模型目录每 12 小时自动更新",
                    tint = Color(0xFF0EA5E9),
                    valueText = if (llmSource == "CUSTOM") "自定义端点" else "内置免费",
                ) {
                    SegmentedRow(
                        options = LlmSourceOptions,
                        selected = llmSource,
                        label = { if (it == "CUSTOM") "自定义端点" else "内置免费" },
                        onSelect = {
                            DisplayPrefs.analysisLlmSource = it
                            DisplayPrefs.save()
                            catalogMsg = ""
                            catalogTick++
                        },
                    )
                }
                if (llmSource == "CUSTOM") {
                    Hairline()
                    // 「明文」说反了（R1-D d-4）：`analysisLlmApiKey` 属 `PrefSpecs.secretKeys`，
                    // 落盘走 `KeyCrypto.seal`（磁盘上是 `enc:v1:` 的 AES-256-GCM 密文，见 `DisplayPrefs.kt:629`、

                    EditRow(
                        Icons.Filled.Api,
                        "端点 URL",
                        DisplayPrefs.analysisLlmEndpoint,
                        "https://api.openai.com/v1/chat/completions",
                    ) { DisplayPrefs.analysisLlmEndpoint = it; DisplayPrefs.save() }
                    Hairline()
                    EditRow(
                        Icons.Filled.Memory,
                        "模型名",
                        DisplayPrefs.analysisLlmModel,
                        "gpt-4o-mini / qwen-plus / 留空用端点默认",
                    ) { DisplayPrefs.analysisLlmModel = it; DisplayPrefs.save() }
                    Hairline()
                    EditRow(
                        Icons.Filled.Key,
                        "API Key",
                        DisplayPrefs.analysisLlmApiKey,
                        "sk-...",
                        password = true,
                    ) { DisplayPrefs.analysisLlmApiKey = it; DisplayPrefs.save() }
                    Hairline()
                    InfoRow(Icons.Filled.VerifiedUser, "存储方式", "密文（AES-256-GCM），仅本机；不落备份", Color(0xFFF59E0B))
                }
            }
            if (llmSource != "CUSTOM") {
                Spacer(Modifier.height(14.dp))
                SectionCaption("内置免费模型", "目录来自 freellmapi（api.freellmapi.co）；免 Key 直连 Kilo / OVH，按评分选、失败自动换模型")
                GroupCard {
                    InfoRow(
                        Icons.Filled.Cloud,
                        "目录版本",
                        // 「N 个可用模型」与下一行「全部冷却 · 一个都不可用」同屏互否（UI 审计 UI-B-020）：
                        // 这个数是**目录里有几条**，不是"此刻可用几条"。措辞改掉，可用数交给路由状态那行。
                        "${catalogStatus.version} · 目录 ${catalogStatus.modelCount} 个模型",
                        Color(0xFF0EA5E9),
                    )
                    Hairline()

                    // 不是在冷却里就是被平台熔断挡住。只显示数量与最早解冻秒数，不显示分数细节。
                    run {
                        val routeLine = remember(catalogTick) {
                            val models = FreeLlmCatalog.candidates()
                            val usable = models.count { LlmRouter.coolingRemaining(it.key) <= 0L }
                            val cooling = models.size - usable
                            val sec = ((LlmRouter.earliestRetryMs(models) + 999L) / 1000L)
                            when {
                                models.isEmpty() -> "—"
                                usable == 0 -> "全部冷却 · $sec 秒后可重试"
                                cooling > 0 -> "可用 $usable 个 · 冷却 $cooling 个"
                                else -> "可用 $usable 个"
                            }
                        }
                        InfoRow(
                            Icons.Filled.Refresh,
                            "路由状态",
                            routeLine,
                            Color(0xFF0EA5E9),
                        )
                        Hairline()
                    }
                    InfoRow(
                        Icons.Filled.History,
                        "最近成功更新",
                        if (catalogStatus.lastSuccessMs > 0) catalogTime(catalogStatus.lastSuccessMs) else "尚未联网更新（用内置列表）",
                        Color(0xFF0EA5E9),
                    )
                    Hairline()
                    ActionRow(
                        icon = Icons.Filled.Refresh,
                        title = if (catalogBusy) "正在检查更新…" else "检查模型目录更新",
                        subtitle = when {
                            catalogMsg.isNotBlank() -> catalogMsg
                            catalogStatus.lastError.isNotBlank() -> "上次失败：${catalogStatus.lastError}"
                            catalogStatus.lastAttemptMs > 0 -> "上次检查 ${catalogTime(catalogStatus.lastAttemptMs)} · 每 12 小时自动检查"
                            else -> "每 12 小时自动检查；点一下立即检查"
                        },
                        tint = Color(0xFF0EA5E9),
                    ) {
                        if (!catalogBusy) {
                            catalogBusy = true
                            catalogMsg = "正在检查…"
                            catalogScope.launch {
                                val result = withContext(Dispatchers.IO) { FreeLlmCatalog.syncNow() }
                                catalogBusy = false
                                catalogMsg = result.message
                                catalogTick++
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        GroupCard {
            NoticeBlock(
                icon = Icons.Filled.VerifiedUser,
                title = "可随时停止，结果只存本机",
                // 「不上传任何服务器」与「会调用内置免费模型」同屏自相矛盾（UI 审计 UI-B-062，P1）：
                // 前者说的是"报告与历史"，后者说的是"证据与要闻"，读者只会读成一句话。拆成两句事实。
                body = "分析过程随时可以中断；报告与历史只保存在本地存储。" +
                    when {
                        useLlm && llmSource == "CUSTOM" && DisplayPrefs.analysisLlmEndpoint.isNotBlank() ->
                            "已开启大模型：会把你勾选的证据与要闻发到上面那个端点 —— 这是本页唯一的对外发送。"
                        useLlm && llmSource != "CUSTOM" ->
                            "已开启大模型：会把你勾选的证据与要闻发给内置免费模型（第三方免费额度，可能随时变化）—— 这是本页唯一的对外发送。"

                        // 一律取行情/K线/财报/盘口/资讯（各带 1.5–2.5s 截止），缓存未命中就真发请求。

                        else -> "规则在本地跑、分析过程不上传你的任何数据；但行情 / K 线 / 财报 / 盘口 / 资讯仍需联网取数（命中缓存时不发请求）。"
                    },
                tint = pal.accent,
            )
        }
    }
}

@Composable
internal fun SectionCaption(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 单卡「恢复默认」——只回滚这张卡里的键，不动全局。 */
@Composable
private fun ResetLink(onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.RestartAlt,
            contentDescription = null,
            modifier = Modifier.size(13.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(5.dp))
        Text(
            "恢复默认",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 多选胶囊：与 SegmentedRow 视觉一致，但允许同时选中多个。 */
@Composable
private fun MultiChipRow(
    options: List<Pair<String, String>>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
) {
    val pal = Pal.current
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { (value, label) ->
            val active = value in selected
            Surface(
                shape = OsShapes.pill,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = if (active) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                modifier = Modifier.clickable { onToggle(value) },
            ) {
                Text(
                    label,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}






















// enabledOverrides 两段 CSV）原样保留：出厂关闭的源（yfinance / ftshare）靠它不开，



@Composable
private fun PendingRow(items: List<String>, hint: String) {
    if (items.isEmpty()) return
    GroupCard {
        NoticeBlock(
            Icons.Filled.Build,
            "本组 ${items.size} 项参数暂未生效（开发中）",
            items.joinToString(" / ") + "。" + hint,
            Color(0xFFE0A33E),
        )
    }
}

@Composable
internal fun NoticeBlock(icon: ImageVector, title: String, body: String, tint: Color) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
        IconWell(icon, tint)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(2.dp))
            Text(
                body,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 4. 存储
// ─────────────────────────────────────────────────────────────────────────────────────────────


// ─────────────────────────────────────────────────────────────────────────────────────────────
// 5. 本地数据库（K 线离线库）
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 档位：1 年 = 轻档（全 A ≈35.8MB）、5 年 = 标准档（≈183MB）。与 `LocalDbBuilder` 的常量一致。 */
private val LocalDbYearsOptions = listOf(1 to "1 年", 5 to "5 年")

/**
 * 容量写死在文案里只作展示：真值是 `LocalDb.DEFAULT_QUOTA_BYTES`（500MB，USER 层，`CapacityLedger` 不淘汰它）。
 * 为什么不在 UI 里读那个常量：跨模块引用会让人以为改这里能改配额，而配额只认库里的 `meta.json`。
 */
private const val LOCALDB_QUOTA_TEXT = "500MB · 用户数据不参与淘汰"


private const val LOCALDB_SPEC_TEXT =
    "体积口径：1 年约 6.2KB/只（全 A 约 36MB）、5 年约 183MB。"

/**
 * 「当前速率」一行的文案。来源必须是 `Progress.ratePerSec`（builder 的 `rateNow`），
 * 不是我们配的 `DEFAULT_RATE_PER_SEC`。
 *
 * `rate <= 0` 就明说"未测"，**不许回落成默认值** —— 那会把"还没开跑"说成"跑在 8/s"。
 */
internal fun localDbRateText(rate: Double, throttleCount: Int = 0): String = when {
    rate <= 0.0 -> "速率：未测（第一批跑完才有数）"
    throttleCount > 0 -> "当前 %.1f 只/秒（撞墙后已自动降速 %d 次）".format(rate, throttleCount)
    else -> "当前 %.1f 只/秒（未撞墙）".format(rate)
}

@Composable
private fun LocalDbSection(expanded: Boolean, onToggle: () -> Unit) {
    val pal = Pal.current
    val host = LocalDbHosts.current
    val session = host.session
    var statsTick by remember { mutableIntStateOf(0) }
    var showFailures by remember { mutableStateOf(false) }
    // 清空本地库：先二次确认（不可撤销），回执留在副标题上。
    var confirmClear by remember { mutableStateOf(false) }
    var clearNote by remember { mutableStateOf<String?>(null) }


    LaunchedEffect(expanded, statsTick) { if (expanded) host.refreshStats() }

    val stats = session.stats
    val progress = session.progress
    val result = session.result
    val running = session.running

    CollapsibleSection(
        title = "本地数据库",
        expanded = expanded,
        onToggle = onToggle,
        summary = when {
            running -> "建立中 ${progress?.percent ?: 0}%"
            stats.built -> "已建库 ${stats.codes} 只 · ${formatBytes(stats.bytes)}"
            else -> stats.reason ?: "尚未建立"
        },
        trailing = if (expanded) {
            {
                Text(
                    "重读库统计",
                    style = MaterialTheme.typography.labelMedium,
                    color = pal.accent,
                    modifier = Modifier
                        .clip(OsShapes.pill)
                        .clickable { statsTick++ }
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        } else null,
    ) {
        GroupCard {
            // ── 概览：只放会变的数（只数 / 体积），读不到就写原因，不写 0 ──
            RowScaffold(
                icon = Icons.Filled.Storage,
                // 运行中这两个数来自**索引里已有的**（含上次建的），下方进度是本轮写入 —
                // 不标来源就变成「已建 4126 只」与「进度 2248/5620」同屏互否（UI 审计 UI-B-091）。
                title = if (running) "已建库（含上次）" else "已建库",
                subtitle = when {
                    stats.built -> listOfNotNull(
                        stats.dataset,
                        stats.lastDay?.let { "最新 $it" },
                        "本轮进度见下".takeIf { running },
                    ).joinToString(" · ")
                    else -> "还没有离线 K 线；建好之后断网也能看日线"
                },
                tint = Color(0xFF3B82F6),
                trailing = {
                    Text(
                        if (stats.built) "${stats.codes} 只 · ${formatBytes(stats.bytes)}"
                        else (stats.reason ?: "尚未建立"),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (stats.built) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (stats.built) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                },
            )
            Hairline()
            InfoRow(
                icon = Icons.Filled.Memory,
                title = "容量",
                value = LOCALDB_QUOTA_TEXT,
                tint = Color(0xFF8B5CF6),
            )
            Hairline()
            // ── 档位：跑起来之后置灰不给改（改了就是换数据集，续传判据全废）──
            InlineChoiceRow(
                icon = Icons.Filled.DateRange,
                title = "建库档位",
                options = LocalDbYearsOptions.map { it.first },
                selected = DisplayPrefs.localDbYears,
                label = { y -> LocalDbYearsOptions.first { it.first == y }.second },
                tint = Color(0xFF14B8A6),
                enabled = !running,
                onSelect = {
                    DisplayPrefs.localDbYears = it
                    DisplayPrefs.save()
                },
            )
            if (running) {
                // 禁用态原本只靠底色，几乎分不出"已选"和"不可点"（UI 审计 UI-B-101）：
                // ①透明度抬到 0.6（还是明显灰），②把**当前档位写进提示**，靠文字而不是亮度表达状态。
                val curLabel = LocalDbYearsOptions.firstOrNull { it.first == DisplayPrefs.localDbYears }?.second ?: "—"
                DisabledHint(
                    "运行中不可改档位（当前 ${'$'}curLabel${'$'}）" +
                        "：1 年与 5 年是两个数据集，中途换等于本轮白跑。",
                )
            }
            Hairline()
            // ── 动作 ──
            val bad = host.unavailableReason()
            if (running) {
                ActionRow(
                    icon = Icons.Filled.Stop,
                    title = "取消",
                    subtitle = if (session.cancelRequested) "已请求取消：当前批次落盘后停止"
                    else "当前批次跑完并落盘即停，已建好的部分保留",
                    tint = MaterialTheme.colorScheme.error,
                ) { host.cancel() }
            } else {
                ActionRow(
                    icon = Icons.Filled.PlayArrow,
                    title = "开始建立",

                    // 不写清就会被当成"和腿表一样只是看看"（lead 裁定：保持现状 + 标注）。
                    subtitle = bad ?: when {
                        // 副标题只有一行（约 24 个汉字），所以把"会联网"放最前面：它是这一行最该被看到的信息
                        session.cancelRequested -> "会联网续建；已建好的部分保留"
                        stats.built -> "会联网补齐缺失交易日（已存在的不重拉）"
                        else -> "会联网拉 K 线（只在你点的时候跑）；建好断网也能看"
                    },
                    tint = if (bad != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                ) { host.start() }
            }
            // ── 进度 / 结果 / 失败面 ──
            if (running) {
                val done = progress?.done ?: 0
                val total = if ((progress?.total ?: 0) > 0) progress!!.total else session.planned
                val pct = if (total > 0) done * 100 / total else 0
                MonoBlock(
                    buildString {
                        append("进度 ").append(done).append(" / ").append(total)
                        append("（").append(pct).append("%）")
                        append('\n')
                        append("已写 ").append(formatBytes(progress?.bytes ?: 0L))
                        progress?.let {
                            append(" · 跳过 ").append(it.skipped).append(" · 补 ").append(it.fetched)
                        }
                        append('\n')
                        append("ETA ").append(etaText(progress?.etaMs ?: 0L))
                        append('\n')
                        // 速率来自 builder 实测（见 LOCALDB_SPEC_TEXT 上方的注释）：不写死 8/s
                        append(localDbRateText(progress?.ratePerSec ?: 0.0))
                        val err = progress?.lastError
                        if (!err.isNullOrBlank()) append('\n').append("末次错误 ").append(err)
                    },
                )
            } else if (result != null) {
                val r = result
                MonoBlock(
                    buildString {
                        append(if (r.cancelled) "已取消" else "已完成")
                        append(" · 共 ").append(r.total).append(" 只")
                        append(" · 写入 ").append(r.fetched).append(" 只")
                        append('\n')
                        append("体积 ").append(formatBytes(r.bytes))
                        append("（本轮 +").append(formatBytes(r.bytesDelta.coerceAtLeast(0L))).append("）")
                        append('\n')
                        append("跳过 ").append(r.skipped).append(" · K 线 ").append(r.barsWritten).append(" 根")
                        append(" · 耗时 ").append(durationText(r.elapsedMs))
                        append('\n')
                        append("结束于 ").append(clockText(session.finishedAtMs))
                        if (session.stats.built) {
                            append('\n').append("索引现状 ").append(session.stats.codes).append(" 只 · ")
                                .append(formatBytes(session.stats.bytes))
                        }
                    },
                )
            }
            // 起跑前的失败（代码表拉不到、目录不可写）与「最近一次错误」是两回事，分开显示。
            val startError = session.startError
            val lastError = progress?.lastError
            if (!startError.isNullOrBlank() || !lastError.isNullOrBlank()) {
                // 「第 N 次尝试 + 时刻」不是装饰：起跑失败若每次都是同一句原因，屏上逐字不变，

                NoticeBlock(
                    Icons.Filled.Warning,
                    if (session.attempt > 0)
                        "开始失败 · 第 ${session.attempt} 次（${clockText(session.lastAttemptAtMs)}）"
                    else "开始失败",
                    startError ?: lastError!!,
                    BackupFailColor,
                )
                ActionRow(
                    icon = Icons.Filled.RestartAlt,
                    title = "重试",
                    subtitle = if (running)
                        "正在建立中，不重开批次（已记 ${session.ignoredClicks} 次被忽略的点击）"
                    else "重新拉代码表并从头开始（已建好的不重拉）",
                    tint = BackupFailColor,
                ) { host.start() }
            }
            val failures = session.failures
            if (failures.isNotEmpty()) {
                Hairline()
                RowScaffold(
                    icon = Icons.Filled.Warning,
                    title = "${failures.size} 只失败",
                    subtitle = if (showFailures) "点一下收起" else "点一下看是哪几只",
                    tint = BackupFailColor,
                    trailing = {
                        Text(
                            if (showFailures) "收起" else "展开",
                            style = MaterialTheme.typography.labelMedium,
                            color = pal.accent,
                            modifier = Modifier
                                .clip(OsShapes.pill)
                                .clickable { showFailures = !showFailures }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    },
                )
                if (showFailures) {
                    MonoBlock(
                        failures.take(3).joinToString("\n") { f ->
                            "${f.secid} · ${f.reason}（${f.action.name.lowercase()}）"
                        } + if (failures.size > 3) "\n…另有 ${failures.size - 3} 只" else "",
                    )
                }
            }
            // ── 清空本地库（独立入口）────────────────────────────────────────
            // 为什么不能靠「清空缓存」：数据层把 localdb 注册成 Policy.USER（500MB），


            if (stats.built) {
                Hairline()
                if (host.canClearDatabase) {
                    ActionRow(
                        icon = Icons.Filled.Delete,
                        title = "清空本地库",
                        subtitle = clearNote
                            ?: "占用 ${formatBytes(stats.bytes)} · 清掉后首次看图会重新拉 K 线",
                        tint = BackupFailColor,
                    ) { confirmClear = true }
                } else {
                    // 接口还没到就**不画行尾箭头**：带 "›" 的只读行看起来仍可点，
                    // 那正是 Lead 说的"假按钮比没按钮更坏"。这里用 RowScaffold 画成纯信息行。
                    RowScaffold(
                        icon = Icons.Filled.Delete,
                        title = "清空本地库",
                        subtitle = "占用 ${formatBytes(stats.bytes)} · 需要数据层的清空接口（当前未提供）",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        trailing = {},
                    )
                }
                if (confirmClear) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 56.dp, end = 14.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "清掉后首次看图要重新联网拉，确认？",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "取消",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(OsShapes.pill)
                                .clickable { confirmClear = false }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                        Text(
                            "确认清空",
                            style = MaterialTheme.typography.labelMedium,
                            color = BackupFailColor,
                            modifier = Modifier
                                .clip(OsShapes.pill)
                                .clickable {
                                    confirmClear = false
                                    clearNote = "正在清空…"
                                    host.clearDatabase { outcome ->
                                        clearNote = if (outcome.ok) {
                                            "已释放 ${formatBytes(outcome.freedBytes)} · 库里已无 K 线"
                                        } else {
                                            "清空失败：${outcome.message}"
                                        }
                                        statsTick++
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            if (session.provenance != "真机数据") {
                MonoBlock("⚠ 预览构造：以上数字是离屏样张的定值，不是本机实测。")
            }
            MonoBlock(LOCALDB_SPEC_TEXT)
        }
        Spacer(Modifier.height(18.dp))
    }
}

private fun etaText(ms: Long): String = when {
    ms <= 0L -> "—"
    ms < 60_000L -> "~${(ms / 1000L).coerceAtLeast(1L)} 秒"
    else -> "~${ms / 60_000L} 分"
}

private fun durationText(ms: Long): String {
    if (ms <= 0L) return "—"
    val total = ms / 1000L
    val m = total / 60
    val sec = total % 60
    return if (m > 0) "$m 分 $sec 秒" else "$sec 秒"
}

private fun clockText(ms: Long): String {
    if (ms <= 0L) return "—"
    // R9-TZ：未设时区 = 设备时区；缓存刷新时刻必须与行情页同一个钟。
    return com.ceres.data.clock.MarketClock.hhmmssOf(ms)
}



/** 缓存统计的一次性快照。 */

internal class CacheSnapshot(
    val source: String,
    val reason: String?,
    val memUsed: String? = null,
    val memCap: String? = null,
    val entries: Int? = null,
    val diskUsed: String? = null,
    val diskCap: String? = null,
    val diskFiles: Int? = null,
    val hits: Int? = null,
    val misses: Int? = null,
    val staleHits: Int? = null,
    val diskHits: Int? = null,
    val hitRate: String? = null,
    val raw: String = "",
) {
    val available: Boolean get() = reason == null

    /** 折叠头与卡内副标题共用的一行字：有数字就报数字，没有就带原因，不再出现「暂无缓存」。 */
    val summaryText: String
        get() = if (!available) {
            "统计不可用（$reason）"
        } else {
            buildString {
                append(memUsed).append(" / ").append(memCap)
                entries?.let { append(" · ").append(it).append(" 条") }
            }
        }

    /** 等宽块：列对齐才看得出内存/磁盘/命中三组数各自的变化。 */
    val detailLines: String
        get() = if (!available) {
            "统计不可用\n原因  $reason\n来源  $source"
        } else {
            buildString {
                append("内存  ").append(memUsed).append(" / ").append(memCap)
                entries?.let { append("（").append(it).append(" 条）") }
                append('\n')
                append("磁盘  ").append(diskUsed ?: "—").append(" / ").append(diskCap ?: "—")
                diskFiles?.let { append("（").append(it).append(" 个文件）") }
                append('\n')
                // 缺字段给「—」不给 0（UI 审计 UI-B-021）：数据层没报命中数时，
                // 印「命中 0 · 未命中 0」等于断言"一次都没命中过"，那是编出来的事实。
                append("命中  ").append(hits?.toString() ?: "—")
                    .append(" · 未命中 ").append(misses?.toString() ?: "—")
                staleHits?.let { append(" · 陈旧 ").append(it) }
                diskHits?.let { append(" · 磁盘 ").append(it) }
                hitRate?.let { append(" · 命中率 ").append(it) }
                append('\n')
                append("来源  ").append(source)
            }
        }
}






// ─────────────────────────────────────────────────────────────────────────────────────────────
// 4b. 备份与恢复（本地文件 + WebDAV）
// ─────────────────────────────────────────────────────────────────────────────────────────────

internal val BackupFailColor = Color(0xFFEF4444)





// ─────────────────────────────────────────────────────────────────────────────────────────────
// 4c. 性能与内存（perf 的报告串，只读）
// ─────────────────────────────────────────────────────────────────────────────────────────────






/** 等宽小字块：perf 报告是「列对齐才有信息量」的文本，比例字体读不出差异。 */
@Composable
internal fun MonoBlock(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        lineHeight = 16.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .padding(bottom = 12.dp)
            .clip(OsShapes.thumb)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f))
            .padding(10.dp),
    )
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 5. 关于
// ─────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun AboutGroup(state: AppState) {
    val pal = Pal.current
    GroupCard {
        ActionRow(
            icon = Icons.Filled.Info,
            title = "关于本应用",
            subtitle = "版本 · 数据源 · 开源许可",
            tint = pal.accent,
        ) { state.push(Route.About) }
        Hairline()
        // 2026-12-04 起构建号可以印了：`APP_VERSION_CODE` 由 Gradle 从 version.properties 生成，
        // 与 APK 的 versionCode 同源（以前 `ui/` 拿不到真实值，写死一个数——原来印 55、实际早已 71/72
        // ——就是界面在说谎，所以当时选择不展示）。

        InfoRow(
            Icons.Filled.Info,
            "版本",
            "$APP_VERSION · 构建 $APP_VERSION_CODE · 谷神星 Ceres",
            pal.accent,
        )
        Hairline()
        InfoRow(Icons.Filled.Cloud, "行情数据源", "通达信 / 东方财富 / 腾讯 / 新浪", Color(0xFF3B82F6))
        Hairline()
        InfoRow(Icons.Outlined.Language, "资讯详情", "内置浏览器（WebView）", pal.accent)
        Hairline()
        InfoRow(Icons.Filled.Description, "开源许可", "AGPL-3.0", Color(0xFF9CA3AF))
    }
    Spacer(Modifier.height(14.dp))
    Text(
        "行情来自上述公开接口，仅供研究，不构成投资建议。\n开源许可 AGPL-3.0 · 本项目完全开源。",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
    )
    Spacer(Modifier.height(8.dp))
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// 行 / 组 骨架
// ─────────────────────────────────────────────────────────────────────────────────────────────

/** 20dp 圆角成组卡：padding 交给每行自己，卡内行与行之间共用一个发丝线。 */
@Composable
internal fun GroupCard(onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    OsCard(modifier = Modifier.fillMaxWidth(), padding = 0.dp, onClick = onClick) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
private fun Hairline() {
    HorizontalDivider(
        thickness = 0.6.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f),
    )
}

/** 32dp 圆角图标井（对标 neri 设置行 40dp，金融页收一档给标题让位）。 */
@Composable
internal fun IconWell(icon: ImageVector, tint: Color) {
    Box(
        Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(tint.copy(alpha = 0.18f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(17.dp), tint = tint)
    }
}

/** 单行：图标 + 标题/副标题 + 右侧控件。 */
@Composable
internal fun RowScaffold(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    tint: Color,
    trailing: @Composable (() -> Unit)?,
    /** 整行可点（UI 审计 UI-B-031）：开关行以前只有右侧 Switch 是热区，点标题没反应。
     *  **必须排在 content 之前**：`content` 是尾随 lambda，放最后才不会被 rowOnClick 抢走。 */
    rowOnClick: (() -> Unit)? = null,
    content: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .then(if (rowOnClick != null) Modifier.clickable(onClick = rowOnClick) else Modifier)
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconWell(icon, tint)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(10.dp))
                trailing()
            }
        }
        if (content != null) {
            Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 14.dp, bottom = 12.dp)) { content() }
        }
    }
}

/**
 * 单行「标题 + 右侧分段」——系统设置页那种一行一档的密度。
 * 标题列固定 70dp，所有行的药丸从同一条 x 起排，扫视时不会参差。
 * 只放 ≤4 个短选项；选项多或标签长时用 [ChoiceBlock] 换行到下一排。
 */
@Composable
internal fun <T> InlineChoiceRow(
    icon: ImageVector,
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    tint: Color,
    /** 置灰并吞掉点击（建库运行中改档位 = 换数据集，比"点了没反应"更容易误解，所以灰得明显）。 */
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconWell(icon, tint)
        Spacer(Modifier.width(12.dp))
        Text(
            title,
            // 固定 70dp + 单行省略：125% 字号时四字标题被截（UI 审计 UI-B-032）。
            // 改成"最小 70dp、可长到 96dp"，并允许两行 —— 窄屏/大字号都不丢标题。
            modifier = Modifier.widthIn(min = 70.dp, max = 96.dp),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(10.dp))
        // 0.45 时"已选"和"不可点"在浅色下几乎同色（UI 审计 UI-B-101）→ 0.6 仍明显是灰态
        Box(Modifier.weight(1f).alpha(if (enabled) 1f else 0.6f)) {
            val handle: (T) -> Unit = if (enabled) onSelect else ({})
            SegmentedRow(options, selected, label, handle, compact = true)
        }
    }
}

@Composable
internal fun SwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val pal = Pal.current
    RowScaffold(
        icon = icon,
        title = title,
        subtitle = subtitle,
        tint = tint,
        rowOnClick = { onChange(!checked) },
        trailing = {
            Switch(
                checked = checked,
                // 行点击已经负责切换；Switch 自己不再接受点击，否则点开关会触发两次
                onCheckedChange = null,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    uncheckedBorderColor = Color.Transparent,
                ),
            )
        },
    )
}

/** 标题行 + 右侧当前值，下面整行放分段控件。 */
@Composable
private fun ChoiceBlock(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    valueText: String? = null,
    content: @Composable () -> Unit,
) {
    RowScaffold(
        icon = icon,
        title = title,
        subtitle = subtitle,
        tint = tint,
        trailing = valueText?.let {
            {
                Text(
                    it,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        },
        content = content,
    )
}

@Composable
private fun ScaleSliderRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    value: Float,
    valueText: String,
    range: ClosedFloatingPointRange<Float> = UiScaleMin..UiScaleMax,
    intervals: Int = ScaleIntervals,
    enabled: Boolean = true,
    onChange: (Float) -> Unit,
) {
    val tintColor = if (enabled) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    Column(Modifier.fillMaxWidth()) {
        RowScaffold(icon = icon, title = title, subtitle = subtitle, tint = tint, trailing = {
            NumText(valueText, tintColor, 13.sp, FontWeight.SemiBold)
        })
        SlimSlider(
            value = value,
            range = range,
            intervals = intervals,
            enabled = enabled,
            onChange = onChange,
            modifier = Modifier.fillMaxWidth().padding(start = 52.dp, end = 14.dp),
        )
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * 28dp 高的自绘滑杆。Material3 的 [Slider] 自带 48dp 最小触摸高度 + 一圈内边距，
 * 两个滑杆叠起来比系统设置页松一档；设置页要的是密度，所以自己画轨道（拖动/点按都支持，
 * 拖动按 [intervals] 吸附到档位）。触摸热区仍是整行 28dp × 全宽，比拇指大得多。
 */
@Composable
private fun SlimSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    intervals: Int,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val disabledThumb = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val active = if (enabled) MaterialTheme.colorScheme.primary else disabledThumb
    val inactive = MaterialTheme.colorScheme.surfaceContainerHighest
    val tickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    val thumbCore = active
    val thumbRing = MaterialTheme.colorScheme.surfaceContainerLow
    val span = range.endInclusive - range.start
    val padDp = 8.dp

    fun emit(x: Float, w: Float, padPx: Float) {
        val usable = w - padPx * 2f
        if (usable <= 0f) return
        val frac = ((x - padPx) / usable).coerceIn(0f, 1f)
        val raw = range.start + frac * span
        val step = span / intervals
        val snapped = (range.start + ((raw - range.start) / step).roundToInt() * step)
            .coerceIn(range.start, range.endInclusive)
        onChange(snapped)
    }

    Canvas(
        modifier
            .height(28.dp)
            .pointerInput(range, intervals, enabled) {
                if (!enabled) return@pointerInput
                val padPx = padDp.toPx()
                detectTapGestures { off -> emit(off.x, size.width.toFloat(), padPx) }
            }
            .pointerInput(range, intervals, enabled) {
                if (!enabled) return@pointerInput
                val padPx = padDp.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { off -> emit(off.x, size.width.toFloat(), padPx) },
                    onHorizontalDrag = { change, _ ->
                        emit(change.position.x, size.width.toFloat(), padPx)
                    },
                )
            },
    ) {
        val pad = padDp.toPx()
        val x0 = pad
        val x1 = size.width - pad
        val cy = size.height / 2f
        val h = 5.dp.toPx()
        val corner = CornerRadius(h / 2f)
        drawRoundRect(
            color = inactive,
            topLeft = Offset(x0, cy - h / 2f),
            size = Size(x1 - x0, h),
            cornerRadius = corner,
        )
        val frac = ((value - range.start) / span).coerceIn(0f, 1f)
        val cx = x0 + (x1 - x0) * frac
        drawRoundRect(
            color = active,
            topLeft = Offset(x0, cy - h / 2f),
            size = Size((cx - x0).coerceAtLeast(0f), h),
            cornerRadius = corner,
        )
        // 档位刻度只在未走过的轨道上出现，避免滑块附近长出一排灰点
        val tickRadius = 1.3.dp.toPx()
        for (i in 0..intervals) {
            val tx = x0 + (x1 - x0) * i / intervals
            if (tx > cx + 6.dp.toPx()) {
                drawCircle(
                    color = tickColor,
                    radius = tickRadius,
                    center = Offset(tx, cy),
                )
            }
        }
        // 卡片色环 + primary 芯：浅色主题里白拇指会糊在 #E9EBEF 轨道上，深色里 primary 芯又
        // 会和同色的已走过轨道粘连，所以拇指必须是「环 + 芯」两层
        drawCircle(color = thumbRing, radius = 8.5.dp.toPx(), center = Offset(cx, cy))
        drawCircle(color = thumbCore, radius = 6.dp.toPx(), center = Offset(cx, cy))
    }
}

/** 可点行（清空缓存 / 重置）：右侧一枚 chevron，整行点击。 */
@Composable
internal fun ActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    /** 副标题最多几行。默认 1 行保持既有行高；「恢复默认设置」给 2 行，否则"不会动什么"被省略号吃掉（r5d-01）。 */
    subtitleMaxLines: Int = 1,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }.padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconWell(icon, tint)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = tint)

            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = subtitleMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 只读信息行：标题 + 右侧值，不响应点击。 */
@Composable
internal fun InfoRow(
    icon: ImageVector,
    title: String,
    value: String,
    tint: Color,
    /** 传了就整行可点（用于"点开才露实现细节"这类折叠，默认不可点）。 */
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        IconWell(icon, tint)
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** 无文字的控件（色点）也要有内容描述，否则无障碍念不出来、也没法在截图里自证是哪个颜色。 */
private fun Modifier.semanticsLabel(text: String): Modifier = this.semantics { contentDescription = text }

/**
 * 当前市场的报价首腿人话名（纯函数，探针可断言）：A 股 = 通达信，港/美 = 腾讯。
 *
 * 依据 `DayPolicy.candidatesFor(Dataset.QUOTES, market).firstOrNull()`；取不到就返回「未知」
 * —— 不编名字。这样设置首页的"首选"永远与数据层真实表一致（UI 审计 UI-B-028）。
 */
fun preferredQuoteSource(market: com.ceres.data.MarketMode = marketNow()): String =
    runCatching {
        com.ceres.data.perf.DayPolicy
            .candidatesFor(com.ceres.data.perf.DayPolicy.Dataset.QUOTES, market)
            .firstOrNull()
    }.getOrNull()?.let(::sourceHumanName) ?: "未知"

/** `DisplayPrefs.marketMode` 是字符串键（"CN"/"HK"/"US"），转成数据层枚举；认不出按 A 股。 */
private fun marketNow(): com.ceres.data.MarketMode =
    runCatching { com.ceres.data.MarketMode.valueOf(DisplayPrefs.marketMode) }
        .getOrNull() ?: com.ceres.data.MarketMode.CN

/** 腿 id → 人话名（只覆盖报价常用腿，认不出就原样返回）。 */
fun sourceHumanName(id: String): String = when {
    id.contains("tdx") || id == "tdx" -> "通达信"
    id.contains("tencent") -> "腾讯"
    id.contains("em") -> "东方财富"
    id.contains("sina") -> "新浪"
    else -> id
}
