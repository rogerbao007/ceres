package com.ceres.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import com.ceres.ui.theme.Pal
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ceres.data.MarketMode
import com.ceres.data.MarketRepository
import com.ceres.ui.data.DebouncedWatchlistWriter
import com.ceres.ui.data.MockData
import com.ceres.ui.data.MockRepository
import com.ceres.ui.data.WatchlistBook
import com.ceres.ui.data.WatchlistStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import com.ceres.ui.screen.AlertsScreen
import com.ceres.ui.screen.QuantOnePage
import com.ceres.ui.screen.PoolScreen
import com.ceres.ui.screen.SettingsScreen
import com.ceres.ui.screen.SettingsView
import com.ceres.ui.screen.HithinkLoginScreen
import com.ceres.ui.screen.KeyedSourceLoginScreen
import com.ceres.ui.screen.KeyedSourcesScreen
import com.ceres.ui.screen.LimitUpScreen
import com.ceres.ui.screen.TushareLoginScreen
import com.ceres.ui.screen.BoardScreen
import com.ceres.ui.screen.ChartPeriod
import com.ceres.ui.screen.DiscoverScreen
import com.ceres.ui.screen.FundScreen
import com.ceres.ui.screen.MarketScreen
import com.ceres.ui.screen.ChartFullScreen
import com.ceres.ui.screen.MetricsScreen
import com.ceres.ui.screen.ProfileScreen
import com.ceres.ui.screen.SearchScreen
import com.ceres.ui.screen.AboutScreen
import com.ceres.ui.screen.BoardsScreen
import com.ceres.ui.screen.BondDetailScreen
import com.ceres.ui.screen.BondScreen
import com.ceres.ui.screen.HeatmapScreen
import com.ceres.ui.screen.NewsScreen
import com.ceres.ui.screen.StockScreen
import com.ceres.ui.screen.WatchlistScreen
import com.ceres.ui.theme.AppTheme
import com.ceres.ui.theme.glassSurface
import com.ceres.ui.component.dockPlate
import com.ceres.ui.theme.pressScale
import com.ceres.ui.theme.DisplayPrefs
import com.ceres.ui.theme.RuntimePrefsSync
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import com.ceres.ui.theme.OsShapes

/** Destinations. Tabs are roots; Stock/Search are pushed on top of a tab. */
private val SUB_INDICATORS = setOf("macd", "kdj", "rsi", "vol", "obv", "dmi", "wr", "cci", "atr")

/** 双池交集屏的策略 id（`Route.Quant(strategy = DUAL_POOL_KEY)`）。 */
const val DUAL_POOL_KEY = "dual-pool"

sealed class Route {
    data object Watchlist : Route()
    data object Market : Route()
    data object Discover : Route()
    data object Alerts : Route()

    data class Quant(
        val mode: com.ceres.ui.quant.QuantMode = com.ceres.ui.quant.QuantMode.SHORT,
        val strategy: String? = null,
        val panel: Boolean = false,
        val hub: Boolean = true,
        val startFactor: Boolean = false,
    ) : Route()

    data class Pools(val kind: String = "watch") : Route()
    /** open = 进页时要展开的分组名（ProfileScreen 的「外观材质」直达用；预览别名也走同一字段）。 */
    data class Settings(
        val open: Set<String> = emptySet(),
        val view: SettingsView = SettingsView.HOME,
    ) : Route()
    /**
     * 基金（第三方基金数据）二级页。
     *
     * 数据层在 `data/.../fund/`（`FundRepository`，与行情仓库**完全隔离**：
     * 独立缓冲目录 `fund/`、不实现 `MarketRepository`、基金代码不进自选的键空间）。
     * 页面是 [com.ceres.ui.screen.FundScreen]：热门基金列表 → 详情（净值/区间收益/
     * 单位净值走势/今日估值/前十大重仓/评价标签）。
     */
    data class Fund(val code: String? = null) : Route()
    data object About : Route()


    data object TushareLogin : Route()

    /**
     * 同花顺官方 API（fuyao.aicubes.cn）的 Key 校验二级页（设置 → 数据源 → 同花顺官方 API）。
     *
     * 与 [TushareLogin] 并列而**不合并**：两家厂商错误码与权限模型不同，
     * 合页会让"我在填谁家的 Key"变成阅读理解。
     */
    data object HithinkLogin : Route()


    data class KeyedSourceKey(val id: String) : Route()


    data object KeyedSources : Route()
    data object Heatmap : Route()

    /**
     * 涨停与龙虎（同花顺特色数据）：连板天梯 + 龙虎榜。
     *
     * 为什么要有这一页：两个数据方法 2026-11-29 之前写好了却**没有任何界面入口**，
     * 而关于页的发版说明早就在宣传"龙虎榜"。没有入口的功能等于不存在，
     * 所以接线之后必须给它一个能被点到的位置（行情页榜单段右上角）。
     */
    data class LimitUp(val tab: String? = null) : Route()
    data object Profile : Route()
    data object Search : Route()
    data class Stock(
        val secid: String,
        val name: String,
        val period: ChartPeriod = ChartPeriod.MINUTE,
        /**
         * 预览定格参数：双指缩放/拖动是运行时手势，离屏渲染点不了屏，所以把窗口状态直接喂进来，
         * 好把「缩放后」「平移到左侧」「还能加载更多」三种画面截出来核校。真机一律走默认值。
         */
        val previewVisibleBars: Int? = null,
        val previewPan: Float = 0f,
        val previewHasMore: Boolean = false,
        val previewShowTd: Boolean? = null,
        /** 预览定格十字光标：长按是手势，离屏渲染点不了，这里直接给索引 */
        val previewCrosshairIndex: Int? = null,
    ) : Route()
    data class Board(val code: String, val name: String) : Route()

    /** 转债池：可转债列表（列表内点行进详情，详情由 BondScreen 自己管）。 */
    /**
     * 板块列表（大类 → 该类的板块列表 → 板块详情）。
     *
     * [kind] 是 "industry"/"concept"/"region"（可空=行业），[query] 只在桌面预览里用：
     * 预览没法打字，靠它把搜索结果定格下来。
     */
    data class Boards(val kind: String? = null, val query: String? = null, val group: String? = null) : Route()

    data object Bond : Route()

    /** 单只转债详情（从转债列表点进去，或从别处深链过来）。 */
    data class BondDetail(val code: String, val name: String = "") : Route()

    /** 资讯详情：内嵌 WebView 读原文（无链接时显示空态），相关资讯可继续往下点。 */
    data class News(
        val url: String,
        val title: String,
        val source: String,
        val time: String,
        val stockName: String? = null,
        val related: List<com.ceres.data.NewsItem> = emptyList(),
    ) : Route()

    /** 关键指标二级页（估值/财务/财报分析）：从个股页「关键指标」卡点进来。 */
    data class Metrics(val secid: String, val name: String) : Route()

    /** 图表全屏页（横屏优先）：从个股页图表右上角按钮进入，周期跟着当前 tab 走。 */
    data class ChartFull(
        val secid: String,
        val name: String,
        val period: ChartPeriod = ChartPeriod.DAY,
    ) : Route()


    data class Analysis(
        val autoStart: Boolean = false,
        val secid: String? = null,
        val name: String? = null,
        val scope: com.ceres.ui.analysis.AnalysisScope? = null,

        val boardCode: String? = null,
        val boardName: String? = null,
        /** 预览用：进页面就摊开板块选择器（离屏样张要拍到面板态）。生产恒 false。 */
        val openPicker: Boolean = false,

        val quantSecids: List<String> = emptyList(),
        /**
         * 同一批命中的"来路"（规则分 / 策略标签 / 名次 / 筛选快照时间，R12-P4）。
         *
         * 与 [quantSecids] 两路兼容：老调用方只给 secids（行为完全照旧，报告不写量化来源）；
         * 新调用方（量化单页）给本字段，报告就能说清"为什么是这 12 只、分是谁给的、快照何时"。
         * 顺序即名次，本路由**不做任何重排**。
         */
        val quantHits: List<com.ceres.ui.analysis.QuantHit> = emptyList(),
        /**
         * 池内命中总数（阈值前的原始命中数，调用方给 `one.hits.size`）。
         *
         * 0 = 调用方没给：报告就只写「本轮分析前 12 只」，**不编一个总数**
         * （与 `snapshotAt = 0 → 不写时间` 同一条原则：没有的数不出现，而不是拿 0 顶上）。
         */
        val quantTotalHits: Int = 0,
    ) : Route()
}

/** 市场模式的四个取值（与 DisplayPrefs.marketMode 的字符串一一对应）。 */
object Markets {
    const val CN = "CN"
    const val HK = "HK"
    const val US = "US"
    const val FUT = "FUT"

    val all = listOf(CN, HK, US, FUT)


    fun subtitle(key: String): String = when (key) {
        HK -> "港股 · 延时行情，无五档与资金流"
        US -> "美股 · 延时行情，无五档与资金流"
        FUT -> "期货 · 主力连续合约，行情来自新浪/东财"
        // 与本页抬头「沪深京 A 股」同一口径：北交所（京）也是 A 股通道的一部分，
        // 写「沪深 A 股」会让人以为京市不在覆盖范围（2026-12-27 文案审计）。
        else -> "沪深京 A 股 · 全功能（五档、资金流、转债池）"
    }

    fun label(key: String): String = MarketMode.fromKey(key).label

    /**
     * 每个市场的初始自选：没存过就从这个开始，保证首屏不是空列表。
     * **单一事实源在 data 层** `MarketMode.defaultWatchlist`（perf 维护），这里只做 String→枚举的翻译，
     * 免得 UI 与数据源两处 secid 不一致（第一版就出现过 106.BABA 这种数据层不认的码）。
     */
    fun defaults(key: String): List<String> =
        MarketMode.fromKey(key).defaultWatchlist.map { it.secid }

}


private fun tabsFor(state: AppState): List<Pair<Route, String>> = buildList {
    add(Route.Watchlist to "自选")
    add(Route.Market to "行情")
    // `state.market` 是 Compose state（getter 里读 DisplayPrefs），所以这里会订阅市场切换。
    // 判据不再写 `== Markets.CN`：与「我的」页入口、路由兜底页统一读 `Capabilities.marketHasCnOnly`，
    // 免得再出现"底栏藏了、我的页还露着"的两个真相（UI 审计 B-052/B-053）。
    if (marketHasCnOnly(state.market)) add(Route.Quant() to "量化")
    add(Route.Discover to "发现")
    add(Route.Profile to "我的")
}

/** 底栏是否还有「量化」这一项（未适配的市场没有）。 */
private fun hasQuantTab(state: AppState): Boolean = marketHasCnOnly(state.market)

/**
 * App-wide state. Deliberately free of android.* so the exact same object drives the offscreen
 * Compose-Desktop renderer used for visual QA.
 */
/**
 * 预览专用：设置页要默认展开的分组名。真机恒为空。
 */
internal var previewOpenGroups: Set<String> = emptySet()

/** 预览：分析历史面板是否直接摊开（`history-analysis` 前缀）。生产恒 false。 */
internal var previewHistoryOpen: Boolean = false

/** 预览：池子页的样例 secid（生产恒 null，走真实 `PoolStore`）。 */
internal var previewPoolSecids: List<String>? = null

/**
 * 预览专用：自选页手动排序的定格态。`drag-4` → 第 4 行长按抬起；`drag-4-3` → 抬起后再上移 3 行。
 * 真机恒为 null / 0（长按拖动是运行时手势，离屏渲染点不了屏）。
 */
private var previewDragIndex: Int? = null
private var previewDragShift: Int = 0

/**
 * 预览专用：个股页标题栏横滑热区描边。`debug-` 前缀打开。
 * 热区是"看不见的交互"，离屏渲染不描出来就没法核校"改到哪了、有多大"。
 */
private var previewHotzone: Boolean = false


private var previewTradesOpen: Boolean = false

/**
 * 全屏画线预置（`draw-h`/`draw-t`/`draw-x` 前缀写入）：`h` 水平线、`t` 趋势线、`x` 文字标注。
 * 与 [previewTradesOpen] 一样是文件级"预览开关"——`previewState` 与 dispatch 不在同一作用域，
 * 只能靠它传递（离屏渲染点不出长按/落点手势）。
 */
private var previewDrawKind: String? = null



private var previewFundCode: String? = null


private var previewSearchQuery: String = ""

/** 上一次切市场的时间戳，用于连点保护（见 `AppState.setMarket`）。 */
private var lastMarketSwitchAt: Long = 0L

class AppState(
    // 构造参数名保持 repo：外部（MainActivity / 预览器 / 冒烟测试）都用 `AppState(repo = ...)` 注入，
    // 而 `state.repo` 这个属性要随市场切换变，所以参数存到 baseRepo，属性改写成 getter。
    // **没有默认值，故意的**：以前默认 `MockRepository()`，任何漏传的调用点都会静默显示假行情

    repo: MarketRepository,
    /**
     * 初始自选（仅预览器用）。真机从本地存储读；离屏渲染切到港股/美股时没有"上一次的桶"，
     * 不传这个参数就会把 A 股自选挂在美股行情下 —— 截图里茅台旁边是标普 500，一眼假。
     */
    initialWatchlist: List<String>? = null,
) {
    private val baseRepo: MarketRepository = repo
    /**
     * 当前市场（CN/HK/US/FUT）。改它要连带换数据源与自选列表，所以统一走 [setMarket]。
     *
     * 为什么 getter 里要「读一下」DisplayPrefs.marketMode：DisplayPrefs 是 Compose state，
     * 读它会让调用方（各屏幕的 rememberData）订阅变化，切市场后自动重新取数，不用手动刷新。
     */
    val market: String
        get() {
            DisplayPrefs.marketMode
            return DisplayPrefs.marketMode
        }

    val repo: MarketRepository get() {
        // 同上：这里读 market 让订阅成立。真正的多市场数据源由 data 层 SwitchableRepository 提供
        // （MainActivity 注入），UI 不需要知道细节。
        val m = market
        return if (m == Markets.CN) baseRepo else baseRepo
    }

    /**
     * 切市场：先落盘当前市场的自选本 → 换 mode → 载入目标市场的自选本 → 回到自选页。
     * 自选本按市场分键存（`watchlist.cn.v2` 等），所以进程重启也不会串市场。
     */

    fun setMarket(key: String, navigate: Boolean = true) {
        val target = if (key in Markets.all) key else Markets.CN
        if (target == market) return
        // 连点/连切保护：每次切市场都会让新市场那一套页面进首帧取数 + 预取，

        // 500ms 内的第二次切换直接忽略——四档之间来回划动本来就不是要"看四个市场"。
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastMarketSwitchAt < 500L) return
        lastMarketSwitchAt = nowMs
        WatchlistStorage.save(MarketMode.fromKey(market), book)
        // 切市场：上一个市场的保活速记不能拿来当新市场的首帧
        com.ceres.ui.component.PageRetain.clear()
        DisplayPrefs.marketMode = target
        DisplayPrefs.save()
        // 池子跟自选一样按市场隔离（1.9.48）：切市场要把池子的键前缀一起切，

        com.ceres.ui.quant.PoolStore.market = MarketMode.fromKey(target)
        book = WatchlistStorage.load(MarketMode.fromKey(target))
        category = null
        syncWatchlist()
        // 切到没有 A 股能力的市场时，把返回栈里的 A 股专属页面清掉（UI 审计 B-053 的修法）：
        // `navigate = false` 的调用点（「我的」页的市场区，`ProfileScreen.kt:181`）原来不清栈，
        // 于是"在量化页里点我的 → 切美股 → 返回"会落回量化页，而那一屏每个判据都是 A 股口径。

        stripUnavailable(stack, target).let { kept ->
            if (kept.size != stack.size || kept.zip(stack).any { (a, b) -> a != b }) {
                stack.clear()
                stack.addAll(kept)
            }
        }


        if (navigate) tab(Route.Watchlist)
    }

    // 显示偏好统一放在 DisplayPrefs（设置页要改它，且要跨启动保留）；这里的属性是兼容别名
    var upIsRed: Boolean
        get() = DisplayPrefs.upIsRed
        set(v) { DisplayPrefs.upIsRed = v; DisplayPrefs.save() }

    var darkTheme: Boolean
        get() = DisplayPrefs.darkTheme
        set(v) { DisplayPrefs.darkTheme = v; DisplayPrefs.save() }

    var autoRefresh: Boolean
        get() = DisplayPrefs.quoteRefreshSeconds > 0
        set(v) { DisplayPrefs.quoteRefreshSeconds = if (v) 5 else 0; DisplayPrefs.save() }

    val stack = mutableStateListOf<Route>(Route.Watchlist)

    /**
     * 自选本：**按市场分键 + 二级分类**（1.5.0）。
     *
     * `watchlist` 依旧是 UI 直接用的扁列表（当前分类或全部分类），因为自选页、搜索页、
     * 预警页都按 `List<String>` 取行情；分类是它的上层结构，改完分类立刻重建扁列表，
     * 保证"页签切了、行也跟着变"。
     */
    var book by mutableStateOf(
        initialWatchlist?.let { WatchlistBook.single(it) }
            ?: WatchlistStorage.load(MarketMode.fromKey(DisplayPrefs.marketMode)),
    )
        private set


    fun replaceWatchlistForPreview(secids: List<String>) {
        book = WatchlistBook.single(secids)
        category = null
        syncWatchlist()
    }

    /**
     * 从存储重读自选本（备份恢复 / WebDAV 拉回之后）。
     *
     * 与 [replaceWatchlistForPreview] 的区别：这条**保留分类结构**（预览那条会压成单分类），
     * 所以带分类的备份恢复后页签还在。分类选中态清空，因为备份里的分类名可能与当前不同。
     */
    fun reloadWatchlistFromStore() {
        // 恢复可能把 `marketMode` 一起换掉（备份里带这个键）。池子的键前缀必须跟着切 ——
        // `PoolStore.market` 只在 setMarket() 和本类 init 里对齐过，恢复走的是另一条路径，
        // 不补这一行就会出现"自选已经切到港股，量化池还在读 A 股的键"（1.9.48 分市场那次的同型漏口）。
        com.ceres.ui.quant.PoolStore.market = MarketMode.fromKey(DisplayPrefs.marketMode)
        com.ceres.ui.component.PageRetain.clear()
        book = WatchlistStorage.load(MarketMode.fromKey(DisplayPrefs.marketMode))
        category = null
        syncWatchlist()
    }

    init { WatchlistStorage.onExternalWrite = { reloadWatchlistFromStore() } }


    fun reloadAlertsFromStore() {
        val fresh = AlertStorage.load()
        alerts.clear()
        alerts.addAll(fresh)
    }

    /** 当前选中的分类；null = 全部（跨分类合并，去重保序）。 */
    var category by mutableStateOf<String?>(null)
        private set

    val categories: List<String> get() = book.categories.keys.toList()

    /** 当前视图的 secid 列表（按分类顺序 + 分类内顺序）。 */
    val watchlist = mutableStateListOf<String>()

    init {
        // 新 AppState（新进程/新预览实例）不带上一轮的页面保活速记
        com.ceres.ui.component.PageRetain.clear()
        syncWatchlist()
        // 进程启动时把池子的市场前缀对齐到当前市场（`PoolStore.market` 默认 CN，

        com.ceres.ui.quant.PoolStore.market = MarketMode.fromKey(market)
    }

    private fun syncWatchlist() {
        watchlist.clear()
        val cat = category
        watchlist.addAll(if (cat == null) book.flat else book.of(cat))
    }

    /** 重建 book 并同步扁列表（所有分类操作都走这里，避免两处状态不一致）。 */
    private fun applyBook(next: WatchlistBook) {
        book = next
        WatchlistStorage.save(MarketMode.fromKey(market), next)
        syncWatchlist()
    }

    // ---------------------------------------------------------------- 分类操作
    fun selectCategory(name: String?) {
        category = name?.takeIf { book.categories.containsKey(it) }
        syncWatchlist()
    }

    /** 新建分类；重名/空名/超上限时返回 false（不静默合并，避免误并票）。 */
    fun addCategory(name: String): Boolean {
        val before = book.categories.keys.size
        val next = WatchlistStorage.addCategory(MarketMode.fromKey(market), name)
        if (next.categories.keys.size == before) return false
        applyBook(next)
        return true
    }

    fun renameCategory(from: String, to: String): Boolean {
        val next = WatchlistStorage.renameCategory(MarketMode.fromKey(market), from, to)
        if (next.categories.keys == book.categories.keys) return false
        // 用**存储层实际写下的名字**同步选中态，而不是对话框原文：
        // `cleanName()` 会把半角 `|` 换成全角 `｜`（否则 `分类|票` 编码会歧义），
        // 直接把 `to` 塞进 `category` 会指向一个不存在的键 → `book.of(cat)` 返回空列表

        if (category == from) category = WatchlistStorage.cleanName(to)
        applyBook(next)
        return true
    }

    fun removeCategory(name: String): Boolean {
        val next = WatchlistStorage.removeCategory(MarketMode.fromKey(market), name)
        if (next.categories.keys.size == book.categories.keys.size) return false
        if (category == name) category = null
        applyBook(next)
        return true
    }

    /** 把一只票在分类之间搬（拖拽归类的落点）。 */
    fun moveToCategory(secid: String, from: String, to: String): Boolean {
        val next = WatchlistStorage.moveSecid(MarketMode.fromKey(market), secid, from, to)
        val moved = next.categories[to]?.contains(secid) == true && next.categories[from]?.contains(secid) != true
        if (!moved) return false
        applyBook(next)
        return true
    }

    /** 预览/重置用：把当前市场的自选本恢复成出厂默认。 */
    fun useDefaultWatchlist() {
        book = WatchlistBook.single(Markets.defaults(market))
        category = null
        syncWatchlist()
    }

    // 自选落盘防抖用的作用域。宿主（MainActivity）在 onDestroy 里调 [release] 收尾，
    // 否则离屏预览连续渲染多个场景时会攒下一串永不结束的 debounce 协程（buildsmith P2）。
    private val watchlistScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 释放所有由 AppState 持有的协程（预览模块每渲一张会新建一个 state；真机仅在销毁时调）。 */
    fun release() {
        runCatching { watchlistScope.cancel() }
        analysisEngine?.cancel()
    }

    /** 防抖 300ms 落盘：拖动排序时每帧都会触发，攒起来只写最后一次。 */
    private val watchlistWriter = DebouncedWatchlistWriter(watchlistScope)

    /**
     * 预警列表。真机从 [AlertStorage] 载入（SharedPreferences，进程重启还在）；
     * 预览器由 `previewState` 显式塞样例（空态样张塞空列表）。
     */
    val alerts = mutableStateListOf<PriceAlert>().apply {
        addAll(AlertStorage.load())
        // 外部整份写入（备份恢复）后重读 —— 在 init 里挂，和上方 `WatchlistStorage.onExternalWrite` 同口径
        AlertStorage.onExternalWrite = { reloadAlertsFromStore() }
    }


    var notice: String? by androidx.compose.runtime.mutableStateOf(null)

    /**
     * 预览专用：把回执浮条钉住不自动消失（离屏渲染抓不到 2.6 秒的窗口）。
     * 正常使用恒为 false，不走加载/保存。
     */
    var pinNotice: Boolean = false

    /** 主动发一条回执（同文案连发不叠加，只续时间）。 */
    fun say(text: String) {
        notice = text
    }

    fun clearNotice(text: String) {
        if (notice == text) notice = null
    }

    /**
     * 「为这只票新建预警」的待办目标：个股页点「预警」时写这里，预警页读到就自动摊开编辑器。
     * 放在 state 而不是路由参数里，是为了不改 `Route.Alerts`（那会让三个调用点全跟着改）。
     */
    // 带**现价**：个股页手上就有，预警页只拿 secid/名字时 `byId` 里没有这只票 → 阈值种子 0
    // → 保存按钮灰、也没有提示（R4 C-13）。这里的 0.0 = 上游没给价，预警页会退回"手填"。
    // 必须是可观察状态：`AlertsScreen` 用 `LaunchedEffect(state.pendingAlertTarget)` 消费它，
    // 而"人已经在预警页时再点一条通知"走的是 `push(Route.Alerts)` —— 栈不变不重组，

    var pendingAlertTarget by mutableStateOf<Triple<String, String, Double>?>(null)

    /**
     * 新增/覆盖一条预警（同 id 覆盖），立刻落盘。**返回是否真的写进去了。**
     *
     * 上限 [MAX_ALERTS] 只拦"新增"：覆盖同一条（编辑已有预警）不该被条数挡住。
     * 口径是 `activeAlertCount()`（启用中且未触发），停用/已触发的条目不占位。
     */
    fun addAlert(alert: PriceAlert): Boolean {
        val i = alerts.indexOfFirst { it.id == alert.id }
        if (i < 0 && alerts.activeAlertCount() >= MAX_ALERTS) {
            say("预警已满 $MAX_ALERTS 条，先删几条再建")
            return false
        }
        if (i >= 0) alerts[i] = alert else alerts.add(alert)
        persistAlerts()
        return true
    }

    fun removeAlert(id: String) {
        if (alerts.removeAll { it.id == id }) persistAlerts()
    }

    fun setAlertEnabled(id: String, on: Boolean) {
        val i = alerts.indexOfFirst { it.id == id }
        if (i < 0) return
        alerts[i] = alerts[i].copy(enabled = on)
        persistAlerts()
    }

    /** 已触发的预警"重新启用"：清掉触发痕迹，能再报一次。 */
    fun rearmAlert(id: String, nowMs: Long): Boolean {
        val i = alerts.indexOfFirst { it.id == id }
        if (i < 0) return false
        // 「重新启用」也是"新增一条在跑的预警"，要与新建共用同一个上限，否则
        // 触发过的条目可以无限复活，条数上限形同虚设。
        if (alerts.activeAlertCount() >= MAX_ALERTS) {
            say("预警已满 $MAX_ALERTS 条，先删几条再启用")
            return false
        }
        alerts[i] = AlertEngine.rearm(alerts[i], nowMs)
        persistAlerts()
        return true
    }

    /**
     * 把一轮判定结果写回列表并落盘。返回本次新触发的条数（页面拿它决定要不要弹提示）。
     * 判定器保证同一条只出现一次（命中后自动停用），所以这里不需要再做去重。
     */
    fun applyAlertFirings(firings: List<AlertFiring>): Int {
        // 后台 Worker（另一进程）可能已经把这批里的某几条标成"已触发"并落盘，而内存里还是旧副本；
        // 先并入盘上的触发痕迹再 apply，否则下面的 persist 会把那几条规定覆盖回"未触发"→ 重复通知。
        val before = AlertStorage.mergeFired(alerts.toList(), AlertStorage.load())
        if (firings.isEmpty()) {
            if (before !== alerts.toList() && before != alerts.toList()) {
                alerts.clear(); alerts.addAll(before); persistAlerts()
            }
            return 0
        }
        val next = AlertEngine.apply(before, firings)
        alerts.clear()
        alerts.addAll(next)
        persistAlerts()
        return firings.size
    }

    fun persistAlerts() = AlertStorage.save(alerts.toList())

    // ─────────────────────────────────────── AI 分析团队：分析列表与执行器

    val analysisList = mutableStateListOf<String>()

    /**
     * 分析执行器由宿主注入：Android 侧注入 `DefaultAnalysisEngine`（真数据 + 可取消），
     * 离屏预览注入 `PreviewAnalysisEngine`（固定样例，见 `analysis/PreviewEngine.kt`）。
     * 放在这里而不是 Composable 里 new，是为了让「点开始分析才创建、跑完即停」这件事
     * 只发生一次：页面重组不该重造引擎。
     */
    var analysisEngine: com.ceres.ui.analysis.AnalysisEngine? = null

    fun addToAnalysis(secid: String) {
        val id = secid.trim()
        if (id.isEmpty()) return
        analysisList.remove(id)
        analysisList.add(0, id)
    }

    fun removeFromAnalysis(secid: String) {
        analysisList.remove(secid)
    }

    fun isInAnalysis(secid: String): Boolean = secid in analysisList

    /** 个股页「分析」按钮：加入列表 + 直接进分析页并自动开跑。 */
    fun analyzeStock(secid: String, name: String) {
        addToAnalysis(secid)
        push(
            Route.Analysis(
                autoStart = true,
                secid = secid,
                name = name,
                scope = com.ceres.ui.analysis.AnalysisScope.STOCK,
            ),
        )
    }

    /** 板块详情页「分析」按钮：直接进分析页、按 BOARD 档自动开跑。 */
    fun analyzeBoard(code: String, name: String) {
        push(
            Route.Analysis(
                autoStart = true,
                scope = com.ceres.ui.analysis.AnalysisScope.BOARD,
                boardCode = code,
                boardName = name,
            ),
        )
    }

    val current: Route get() = stack.last()
    /** 当前是否停在某个 tab 根部（底栏显隐的判据）。量化在非 A 股时不存在，见 [tabsFor]。 */
    val isTabRoot: Boolean get() = current in tabsFor(this).map { it.first }

    fun tab(route: Route) {
        if (stack.size == 1 && stack[0] == route) return
        stack.clear()
        stack.add(route)
    }

    fun push(route: Route) {
        if (stack.last() != route) stack.add(route)
    }

    /** Returns true when the back press was consumed by in-app navigation. */
    fun back(): Boolean {
        if (stack.size > 1) {
            stack.removeAt(stack.lastIndex)
            return true
        }
        return false
    }


    var backInterceptor: (() -> Boolean)? = null

    /** 系统返回键入口：先给当前页面机会处理，再走路由栈。返回 false 表示已到根部。 */
    fun handleBack(): Boolean = backInterceptor?.invoke()?.takeIf { it } ?: back()

    /**
     * 加/删自选：**乐观更新**——先改内存（界面立刻响应），再防抖落盘，不等 IO。
     * 新加的票放进「当前分类」，没有选中分类时放进第一个分类。
     */
    fun toggleWatch(secid: String) {
        if (secid in watchlist) removeWatch(secid) else addWatch(secid)
    }


    fun addWatch(secid: String, to: String? = null) {
        val id = secid.trim()
        if (id.isEmpty() || id in watchlist) return


        // 搜索已经在数据层按 scope 过滤（`SearchScope.A_SHARE` 等），但"加自选"还有几条**不经过搜索**的路径
        // ——个股页星标、转债池/基金页、深链 `openSecurity`、板块成分股长按。只要有一条漏了，港美股就会

        // 所以这里做**最后一道闸**：按 secid 判市场，与本市场不一致就不加，并说清怎么加。
        val home = com.ceres.data.Markets.marketOf(id)
        val here = MarketMode.fromKey(market)
        if (home != here) {
            say("这是${home.label}的标的，切到「${home.label}」才能加进那边的自选")
            return
        }
        val target = to?.takeIf { it in book.categories }
            ?: category
            ?: book.categories.keys.firstOrNull()
            ?: WatchlistStorage.DEFAULT_CATEGORY
        // 上游对星标自选与命名列表都有硬上限并回文案（watchlist.actions.ts 的 MAX_WATCHLIST=50、
        // watchlist-lists 的 MAX_LIST_SYMBOLS=50）。我们单组 500 只的量级不一样，但"满了要有话说"同理：
        // 以前这里不判上限，超过 500 只照样往列表里塞，页签计数与行情批量都会跟着涨。
        val current = book.categories[target].orEmpty().size
        if (current >= WatchlistStorage.MAX_ITEMS) {
            say("「$target」已满 ${WatchlistStorage.MAX_ITEMS} 只，先删几只再加")
            return
        }
        val next = LinkedHashMap(book.categories)
        next[target] = (next[target] ?: emptyList()) + id
        applyBook(WatchlistBook(next))

        // 目标分组就是当前分组时省略"切到该分组"的暗示，只报事实。
        say("已加入「$target」")
    }

    /** 供"加的时候就选分组"的入口调用（分组选择 UI 在 charts 的页里，这里只提供落点）。 */
    fun addWatchTo(secid: String, group: String): Boolean {
        val before = watchlist.size
        addWatch(secid, to = group)
        return watchlist.size > before
    }

    fun removeWatch(secid: String) {
        if (secid !in book.flat) return
        val next = LinkedHashMap<String, List<String>>()
        book.categories.forEach { (k, v) -> next[k] = v.filterNot { it == secid } }
        applyBook(WatchlistBook(next))
    }

    /** 手动拖动排序：只在选中分类时有意义（"全部"是跨分类视图，顺序由分类决定）。 */
    fun moveWatch(from: Int, to: Int) {
        val cat = category ?: return
        if (from == to || from !in watchlist.indices || to !in watchlist.indices) return
        val ordered = watchlist.toMutableList().apply { add(to, removeAt(from)) }
        applyBook(WatchlistStorage.reorder(MarketMode.fromKey(market), cat, ordered))
    }

    /**
     * 手动拖动排序（按 secid 定位，落位用）。
     *
     * 为什么不直接用下标：列表里显示的行来自 `quotes`，某只票这一轮没取到行情就不会出现行，
     * 于是「第 i 行」与 `watchlist[i]` 会错位，按下标移动会把别的票挪走。
     * 这里改成"把 [secid] 挪到 [beforeSecid] 之前（null = 挪到末尾）"，行序与真实自选顺序解耦。
     */
    fun moveWatchTo(secid: String, beforeSecid: String?) {
        val cat = category ?: return
        // 以**内存里的 book** 为基准，而不是 `WatchlistStorage.reorder()`（那个会先 `load()` 读盘）。
        // 落盘是 300ms 防抖的：连续两次拖动时，第二次从盘上读到的是上一次还没写下去的顺序，
        // 表现就是"拖了但弹回去一半"。这里直接改内存顺序，落盘交给 applyBook 自己的防抖写入。
        val current = book.categories[cat] ?: return
        val ordered = WatchlistStorage.moved(current, secid, beforeSecid)
        if (ordered == current) return
        val next = LinkedHashMap(book.categories)
        next[cat] = ordered
        applyBook(WatchlistBook(next))
    }

    /** 整表替换（导入/批量编辑）：写进当前分类。 */
    fun setWatchlist(secids: List<String>) {
        val clean = WatchlistStorage.normalize(secids)
        val target = category ?: book.categories.keys.firstOrNull() ?: WatchlistStorage.DEFAULT_CATEGORY
        val next = LinkedHashMap(book.categories)
        next[target] = clean
        applyBook(WatchlistBook(next))
    }

    /** 立刻落盘（onStop / 切页 / 需要马上读回时用），不等 300ms 防抖。 */
    fun flushWatchlist() {
        WatchlistStorage.save(MarketMode.fromKey(market), book)
    }


    var siblings by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set

    /**
     * 预览专用：直接注入兄弟列表。
     *
     * 为什么需要单独一个口子：离屏渲染走的是 `previewState()` → 直接 `stack.add(Route.Stock(...))`，
     * 没经过 [openSecurity]，所以 `siblings` 是空的 —— 标题栏横滑热区在样张里永远"不生效"，
     * 而热区正是这一轮要给人看的东西。真机侧拿不到这个口子的写权限（`private set` 仍生效）。
     */
    internal fun previewSetSiblings(list: List<Pair<String, String>>) {
        siblings = list.filter { it.first.isNotBlank() }
    }

    fun openSecurity(
        secid: String,
        name: String,
        siblings: List<Pair<String, String>>? = null,
        period: ChartPeriod = ChartPeriod.MINUTE,
    ) {

        // 点进去还是股票界面（没有分时/报价取不到）。这里按 data 层品种口径分发到各自模块的
        // **现成**二级页：转债 → BondDetailScreen（同转债池点行进去的那一页，带溢价率/条款/正股），
        // 基金 → FundScreen(initialCode)（净值/区间收益/持仓/评价）。判定只认
        // `Markets.kindOf`（与搜索/市场标签同源），不另写前缀表；指数/股票/港股/美股口径不变。
        val kind = com.ceres.data.Markets.kindOf(secid)
        if (kind == com.ceres.data.SecurityKind.BOND) {
            push(Route.BondDetail(secid.substringAfter('.'), name))
            return
        }
        if (kind == com.ceres.data.SecurityKind.FUND) {
            push(Route.Fund(secid.substringAfter('.')))
            return
        }
        // 名字只在**这一个口子**修（R11）：自选行/榜单/搜索结果各自传进来的 `name` 可能是源侧
        // 按显示宽度截断的「XD贵州茅」，同一条票还会有「XD贵州茅」这种当天临时名。
        // 由 NameArchive 统一换成"归档里更全的那个"——拿不到全名就原样保留，绝不杜撰。
        com.ceres.ui.data.NameArchive.observe(secid, name)
        val shown = com.ceres.ui.data.NameArchive.resolve(secid, name) ?: name
        this.siblings = siblings.orEmpty().filter { it.first.isNotBlank() }
            .map { (id, n) -> id to (com.ceres.ui.data.NameArchive.resolve(id, n) ?: n) }
        push(Route.Stock(secid, shown, period))
        // 图表预取：进页面前先把这只票的分时 + 当前周期 K 线塞进缓存（点进去直接有线，不是先空图）。

        prefetchChartsFor(secid, period)
    }

    /** 进入个股时预热图表：目标票按当前周期，列表里相邻上下各一只。 */
    private fun prefetchChartsFor(secid: String, period: ChartPeriod) {
        val idx = siblings.indexOfFirst { it.first == secid }
        val around = if (idx < 0) emptyList() else listOfNotNull(
            siblings.getOrNull(idx - 1)?.first,
            siblings.getOrNull(idx + 1)?.first,
        )
        runCatching { repo.prefetchCharts(secid, period.klt, around) }
    }

    /** 滑到列表中的第 [index] 只（首尾不循环，越界忽略）。 */
    fun swipeTo(index: Int): Boolean {
        val target = siblings.getOrNull(index) ?: return false
        val cur = current
        if (cur !is Route.Stock) return false
        if (target.first == cur.secid) return false
        stack[stack.lastIndex] = Route.Stock(target.first, target.second, cur.period)
        prefetchChartsFor(target.first, cur.period)
        return true
    }

    fun indexOfSibling(secid: String): Int = siblings.indexOfFirst { it.first == secid }

    /** 当前票在列表里的左邻/右邻（没有就返回 null，UI 用来决定是否显示越界提示）。 */
    fun siblingNeighbor(delta: Int): Pair<String, String>? = siblings.getOrNull(indexOfSibling(currentSecid()) + delta)

    private fun currentSecid(): String = (current as? Route.Stock)?.secid.orEmpty()
    fun isWatching(secid: String) = secid in watchlist
}

@Composable
fun App(state: AppState, authorAvatar: androidx.compose.ui.graphics.ImageBitmap? = null) {
    // 启动预取的开关必须在**组合期**读：读在 effect 体里不会被追踪，改了偏好这一轮也不会重跑
    // （`tools/pref_sync_check.py` 的 body-read 规则判红）。
    val prefetchOnStartNow = DisplayPrefs.prefetchOnStart
    val quantPreheatOnStartNow = DisplayPrefs.quantPreheatOnStart

    LaunchedEffect(state.repo) {
        if (prefetchOnStartNow) {

            // 全市场扫描预热已改为仓库内部排到开屏撤下后的后台（不新增契约方法）。
            runCatching { state.repo.warmup(state.watchlist) }
        }

        // 必须是**真正的全市场快照（含财务）**，不是 `warmup()` 里的 `warmScreen()`（那只落 11 列行情，
        // 没有估值列 → 本地判据判 PE/市值恒 0）。真正的建库入口是 `QuantWarmup`（它绑在仓库 init 里）。
        if (quantPreheatOnStartNow) {
            // R10-B r10-02：首帧之后再起，而且要**让开冷启窗口**。
            // 改前它是"和首帧同时起"：8 条扫描连接把 8 核吃到 ~420%，main 只剩 34.6%，
            // 冷启 5.05s 里后 3.5s 都是"首屏已在画、但一动就卡"。3.5s 是实测中位：

            // 2026-12-23：量化预热也是重活 —— 等开屏撤下后再让位 3.5s
            com.ceres.data.perf.StartupSignal.awaitSplashDone()
            kotlinx.coroutines.delay(3_500)
            com.ceres.data.perf.StartupSignal.mark("quantPreheat.kick")
            runCatching { com.ceres.data.screen.QuantWarmup.kickRefresh() }
        }
    }
    // 磁盘配额：偏好是**意图**，`CacheAdmin` 里的 quotaAuto 只活在进程内，所以每次启动按偏好重新施加一次。
    // 只走 `state.repo.cacheAdmin` 契约（不 new 仓库、不碰 Cache 类型），与设置页那一排胶囊同一个口径。
    // R10-B r10-09：**未修**（评审 2026-12-22 第 3 点）。
    // 我原先的写法是"进程级 `quotaApplied` 去重"，但冷启是**新进程**、那个 var 恒为 null →
    // 每次启动照样 `setQuota` 一次，等于空操作。真要修必须把 `(auto, bytes)` 持久化进
    // `CacheAdmin` 自己的盘上元数据（启动值相同就跳过），那是 `Cache`/`CacheAdmin` 的改动，
    // 不在本轮可写范围（属另一路）。这里保持主线原状，不假装修过。
    // 组合期先读成局部值再进 LaunchedEffect：lambda 体里读偏好不会被组合追踪
    // （同 `RuntimePrefsSync` 的理由），`tools/pref_sync_check.py` 的 `body-read` 规则也判红。
    val quotaAutoNow = DisplayPrefs.cacheQuotaAuto
    val quotaBytesNow = DisplayPrefs.cacheQuotaBytes
    LaunchedEffect(state.repo, quotaAutoNow, quotaBytesNow) {
        val admin = state.repo.cacheAdmin ?: return@LaunchedEffect
        runCatching {
            if (quotaAutoNow) {
                admin.setQuotaAuto(true)
            } else {
                admin.setQuotaBytes(quotaBytesNow)
            }
        }
    }
    // 三态深色（2026-12-01）：`SYSTEM` 档在组合里实时读系统配置，系统换肤时整屏跟着变；

    AppTheme(darkTheme = DisplayPrefs.isDark(), upIsRed = state.upIsRed) {
        // 运行时偏好 → 进程级单例的**唯一**同步点。规则、两种接线（绘制期/事件期）与

        // 静态门 `tools/pref_sync_check.py` 会挡住别处再手写一份（2026-12-25 触感/云雾两个开关
        // 关不掉的根因就是这里被写了两份、漏了一份）。
        RuntimePrefsSync()
        // 首次安装的免责声明：确认过一次就不再弹（存档在 DisplayPrefs.disclaimerAccepted，
        // 且不参与 reset() —— 恢复默认设置不该重新弹一遍）。
        if (!DisplayPrefs.disclaimerAccepted) {
            DisclaimerDialog(onAccept = {
                DisplayPrefs.disclaimerAccepted = true
                DisplayPrefs.save()
            })
        }
        val showBar = state.isTabRoot
        // 云雾底只画一层：`OsTheme`（theme/DesignTokens.kt）已经在根上挂了
        // `Box(background){ CloudBackdrop(); content }`，这里再挂一次 `.cloudBackdrop()`
        // 会把同一张底色 + 同一张云位图原样再刷一遍 —— 逐像素等价，纯白画。
        // 实测（软件光栅 1080×2400）：多这一层 +45.0ms/帧，页内容本身只有 +7.2ms

        // 另外：**永远不要**用裸 `drawImage` 铺满整屏 —— 那才是 1.9.9 那轮 +45 ms 的真正机制

        Box(Modifier.fillMaxSize()) {
            // 页面内容**占满全屏**、不再为底栏预留底部（原来是 `Scaffold(bottomBar = …)` 槽 + 内容
            // `.padding(bottom = insets)` 两层叠着留白，让内容在 68dp 处就截断，dock 半透明透出来的

            // 底部留白改由**各 tab 根页自己的 `contentPadding`** 承担（自选 96/168、行情 90、
            // 发现 92、预警 92、量化 96、我的 112dp），于是中间行从 dock 底下穿过去、最后一行仍能完整滚出。

            // contentPadding」——底色本来就由 `OsTheme` 根 Box 的云雾底提供，内容也自己占满全屏，
            // 这两件事外壳其实都不做。以前写成 `{ _ ->` 或干脆省略参数，lint 都判
            // UnusedMaterial3ScaffoldPaddingParameter（省略参数仍有隐式 `it`）；删掉外壳才是干净写法，
            // 不是把规则关掉。`ResponsiveFrame` 从父 Box 拿到的约束与改动前一致（Surface 那层只加
            // 透明底，不改变约束），所以布局逐像素不变。

            // 手机（393dp）上 `maxWidth` = 393，拿不到上限 → 与今天逐像素一致（零回归）；
            // 平板/桌面窗口上则把内容收进 `LayoutPlan.contentMaxWidth` 并居中，不再"手机单列铺满"。
            // 页面内部的**实质多列**（图+盘口、指数卡定宽、自选两列）由各页读同一个 `LayoutPlan`。
            com.ceres.ui.component.ResponsiveFrame(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {

                // 入口已经在底栏/我的页隐藏、切市场也清了栈，但恢复/旧栈/以后新增的深链仍可能落到
                // A 股专属页面。这一道 `if` 是**最后一道保险**：只要路由依赖 A 股能力且当前不是 CN，
                // 就统一渲染兜底页（`CnOnlyUnavailable`），而不是让整套 A 股判据在美股下继续可点。
                val gate = routeCnOnly(state.current)
                val gateShown = gate != null && !marketHasCnOnly(state.market)

                // 切 tab 不销毁页面（保滚动/筛选/展开态，也不再重建整棵组合树）；隐藏的 tab 不测量不绘制，
                // 它的取数循环靠 `LocalPageGate` 停住（见 component/PageRetain.kt）。
                // A-13b：tabsFor 只读 state.market（CN 才有「量化」）——每次重组新建 List 没有意义，
                // 且每次都是新引用会让下游记住 key 的调用全部失效。按 market 记住（切换市场才重建）。
                val tabsMarket = state.market
                val tabsNow = remember(tabsMarket) { tabsFor(state).map { it.first } }
                val currentTab = tabsNow.firstOrNull { it == state.current }
                val visitedTabs = remember { androidx.compose.runtime.mutableStateListOf<Route>() }
                androidx.compose.runtime.SideEffect {
                    if (currentTab != null && currentTab !in visitedTabs) visitedTabs.add(currentTab)
                    if (visitedTabs.any { it !in tabsNow }) visitedTabs.retainAll(tabsNow.toSet())
                }
                // A-02：Route.Stock 单槽保活（LRU=1）。非 tab 路由里**只保个股页** —— 从个股页进
                // 指标 / 全屏图 / 资讯 / 设置再返回，不丢 remember（列表位置、周期/指标、图表包、滚动位置）。
                // 白名单之外的路由不保活：ChartFull 有 drawings/画线态、Bond 有 backInterceptor
                // （隐藏着会抢系统返回）、Settings/Analysis/Metrics 都是重组合页面。
                // 内存：单槽只多留一只票的组合树 + remember（估 ≤2.0MB，未实测）；回 tab 根/清栈即释放；
                // 同槽换票（左右滑切票）时 key 变化 → 旧槽整棵销毁重建。
                val stockKeep = remember { mutableStateOf<Route.Stock?>(null) }
                val currentRoute = state.current
                val keptStock: Route.Stock? = when {
                    currentTab != null -> null
                    currentRoute is Route.Stock -> currentRoute
                    else -> stockKeep.value
                }
                androidx.compose.runtime.SideEffect {
                    stockKeep.value = when {
                        currentTab != null -> null
                        currentRoute is Route.Stock -> currentRoute
                        else -> stockKeep.value
                    }
                }
                val renderRoute: @Composable (Route) -> Unit = { r ->
                    when (r) {
                    Route.Watchlist -> WatchlistScreen(state, previewDragIndex, previewDragShift)
                    Route.Market -> MarketScreen(state)
                    Route.Discover -> DiscoverScreen(state)
                    Route.Alerts -> AlertsScreen(state)

                    // 结果）现在都渲染**同一张单页**，只按 `mode`/`strategy`/`panel` 定位初始态。
                    // 为什么保留旧深链：`quant-long`/`quant-panel`/`quant-result` 这些键还在
                    // 出图脚本与探针里用，删掉会变成 404；它们在单页上只是"进页时的初始选择"。
                    is Route.Quant -> if (r.strategy == DUAL_POOL_KEY) {


                        com.ceres.ui.screen.QuantDualPoolScreen(state)
                    } else {
                        QuantOnePage(state, r.mode, r.strategy, panelHint = r.panel)
                    }
                    is Route.LimitUp -> LimitUpScreen(state, r.tab)
                    is Route.Pools -> PoolScreen(
                        state,
                        initialKind = if (r.kind == "next") com.ceres.ui.quant.PoolKind.NEXT
                        else com.ceres.ui.quant.PoolKind.WATCH,
                        previewSecids = previewPoolSecids,
                    )
                    is Route.Settings -> SettingsScreen(
                        state,
                        view = r.view,
                        // 预览专用：previewState 里 settings-perf 之类的名字把某一组直接展开，
                        // 否则离屏截图只能看到两组折叠头，"设置页里到底有没有这块"无法核校。
                        // 真机侧也有一处用途：我的页「外观材质」那一行点进来直接展开该组。
                        // A-01：参数对象 remember(route)（每次重组新建 Set 会让 SettingsScreen 无法跳过）
                        initiallyOpen = remember(r, previewOpenGroups) { previewOpenGroups + r.open },
                    )
                    is Route.Fund -> FundScreen(state, r.code ?: previewFundCode)
                    Route.About -> AboutScreen(state, authorAvatar)
                    Route.TushareLogin -> TushareLoginScreen(state)
                    Route.HithinkLogin -> HithinkLoginScreen(state)
                    Route.KeyedSources -> KeyedSourcesScreen(state)
                    is Route.KeyedSourceKey -> {
                        // 表里没有这个 id（数据层没接 / 源下线）就退回设置页，别留白屏
                        val spec = com.ceres.ui.data.KeyedSourceHosts.current
                            ?.specs()?.firstOrNull { it.id == r.id }
                        if (spec != null) KeyedSourceLoginScreen(state, spec) else SettingsScreen(state)
                    }
                    Route.Heatmap -> HeatmapScreen(state) { state.back() }
                    Route.Profile -> ProfileScreen(state)
                    Route.Search -> SearchScreen(state, previewSearchQuery)
                    Route.Bond -> BondScreen(state)
                    is Route.Boards -> BoardsScreen(state, r.kind, r.query, r.group, onBack = { state.back() })
                    is Route.BondDetail -> BondDetailScreen(state, r.code, r.name, onBack = { state.back() })
                    is Route.Metrics -> MetricsScreen(state, r.secid, r.name)
                    is Route.Analysis -> {
                        // 引擎由宿主注入（Android = DefaultAnalysisEngine，预览 = PreviewAnalysisEngine）。

                        val engine = state.analysisEngine
                        if (engine == null) {
                            com.ceres.ui.screen.AnalysisUnavailable(state) { state.back() }
                        } else {
                            com.ceres.ui.screen.AnalysisScreen(
                                state = state,
                                engine = engine,
                                onBack = { state.back() },
                                autoStart = r.autoStart,
                                focusSecid = r.secid,
                                focusName = r.name,
                                initialScope = r.scope,
                                // 两路兼容：新载荷优先（顺序即名次），旧入口只给 secids 时照旧。
                                // A-01：参数列表 remember(route)，不再每次重组新建 List
                                initialTargets = remember(r.quantHits, r.quantSecids) {
                                    r.quantHits.map { it.secid }.ifEmpty { r.quantSecids }
                                },
                                initialHits = r.quantHits,
                                initialTotalHits = r.quantTotalHits,
                                focusBoard = r.boardCode?.let { code -> code to (r.boardName ?: "") },
                                initialPickerOpen = r.openPicker,
                                initialHistoryOpen = previewHistoryOpen,
                            )
                        }
                    }
                    is Route.ChartFull -> ChartFullScreen(
                        state = state,
                        secid = r.secid,
                        name = r.name,
                        initialPeriod = r.period,
                        onBack = { state.back() },
                        previewDrawKind = previewDrawKind,
                    )
                    is Route.News -> NewsScreen(
                        url = r.url,
                        title = r.title,
                        source = r.source,
                        timeText = r.time,
                        stockName = r.stockName,
                        related = r.related,
                        // 正文走结构化抽取（datascout 的 NewsArticleFetcher）：列表阶段已预取
                        // 前 3 条，所以点进去 0ms 出字，不出现 WebView 的加载过程。
                        loadArticle = { url -> state.repo.article(url) },
                        onBack = { state.back() },
                        // 交给 app 模块注入的实现（Intent.ACTION_VIEW）。没注入时是 null，

                        onOpenExternal = com.ceres.ui.data.ExternalLinks.handler,
                        onOpenRelated = { item ->
                            state.push(
                                Route.News(
                                    url = item.url,
                                    title = item.title,
                                    source = item.source,
                                    time = item.time,
                                    stockName = r.stockName,
                                    related = r.related.filter { it.id != item.id },
                                ),
                            )
                        },
                    )
                    is Route.Stock -> StockScreen(
                        state = state,
                        secid = r.secid,
                        name = r.name,
                        initialPeriod = r.period,
                        previewVisibleBars = r.previewVisibleBars,
                        previewPan = r.previewPan,
                        previewHasMore = r.previewHasMore,
                        previewShowTd = r.previewShowTd,
                        previewCrosshairIndex = r.previewCrosshairIndex,
                        // 标题栏横滑热区描边：`debug-` 前缀打开（真机恒 false）
                        previewHotzone = previewHotzone,
                        previewTradesOpen = previewTradesOpen,
                        // 左右滑动切票：列表来源由 openSecurity() 记录（自选/板块/榜单/量化结果）
                        siblings = state.siblings,
                        onSwipeTo = { idx -> state.swipeTo(idx) },
                        onEdgeBounce = { _ -> },
                    )
                    is Route.Board -> BoardScreen(state, r.code, r.name)
                    }
                }
                visitedTabs.forEach { tab ->
                    if (tab in tabsNow) {
                        androidx.compose.runtime.key(tab) {
                            com.ceres.ui.component.TabKeepAlive(active = !gateShown && tab == currentTab) {
                                renderRoute(tab)
                            }
                        }
                    }
                }
                if (gateShown) {
                    com.ceres.ui.screen.CnOnlyUnavailable(state, gate!!) { state.back() }
                } else if (currentTab == null) {
                    // A-02：个股单槽（上面压着 Metrics/ChartFull/资讯/设置时隐藏：active=false → 取数挂起、
                    // 不测量不绘制；回页置 active=true 恢复，rememberDataState 的旧值由 stale 标陈旧）
                    keptStock?.let { kept ->
                        androidx.compose.runtime.key(kept) {
                            com.ceres.ui.component.TabKeepAlive(active = currentRoute == kept) {
                                renderRoute(kept)
                            }
                        }
                    }
                    if (currentRoute != keptStock) renderRoute(currentRoute)
                }
            }
            } // ResponsiveFrame（大屏限宽/居中的闭括号）
            // dock 叠在内容之上（Box 的后面 = z 序更高）：它只是"浮"在列表上，不再占据布局空间。
            // 非 tab 根页（详情/设置/搜索…）showBar=false，不占位也不留白。
            //
            // 注意这里**没有**全宽压暗带：压暗被移进 dock 自己的圆角形状里（见 OsBottomBar），

            // 药丸两侧因此能看见整行原样滑过 —— 那才是"浮在上面"的证据。
            AnimatedVisibility(
                visible = showBar,
                modifier = Modifier.align(Alignment.BottomCenter),
            ) { OsBottomBar(state) }
            // 一次性回执浮条（"自选已满""预警已满"这类被拒绝的原因）。
            // 垫在 dock 上方 12dp，2.6 秒自动消失；点一下也消失。没有回执时这块不占位。
            val noticeText = state.notice
            if (noticeText != null) {
                androidx.compose.runtime.LaunchedEffect(noticeText) {
                    if (state.pinNotice) return@LaunchedEffect
                    kotlinx.coroutines.delay(2600)
                    state.clearNotice(noticeText)
                }
                androidx.compose.material3.Surface(
                    color = com.ceres.ui.theme.paletteFor(DisplayPrefs.isDark(), state.upIsRed).heroSurface,
                    shape = OsShapes.small,
                    shadowElevation = 8.dp,
                    // 描一道极细边：浅色下浮条是白底压在 #ECEEF1 列表上，
                    // 只靠阴影边界会糊；深色下也同样给个轮廓（α 很低，不抢注意力）。
                    border = androidx.compose.foundation.BorderStroke(
                        0.8.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    ),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        // 与 dock 同一条宽度上限：横屏下浮条撑满一整行会看着像"第二条底栏"，
                        // 而且它本来就是贴着 dock 的，宽度跟着 dock 才像一套。
                        .widthIn(max = com.ceres.ui.theme.OsMetrics.dockMaxWidth)
                        .padding(horizontal = 24.dp)
                        .padding(bottom = if (showBar) DockHeight + DockMargin + 12.dp else 28.dp)
                        .clickable { state.clearNotice(noticeText) },
                ) {
                    androidx.compose.material3.Text(
                        text = noticeText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

/** 悬浮 dock 的高度（不含左右/底部留边）。见 [OsBottomBar] 的成本说明。 */
private val DockHeight = 56.dp
private val DockMargin = 12.dp
/** capsule 化（1.9.13）：半径 = 高度的一半，两端是真半圆；推导而非写死，改高度不会动歪。 */
private val DockRadius = DockHeight / 2



private val DockShape = RoundedCornerShape(DockRadius)

/** 五个 tab 的图标（dock 与 OFF 档的旧底栏共用，避免两条路径各写一份 `when`）。 */
private fun dockIcon(route: Route) = when (route) {
    Route.Watchlist -> Icons.Filled.Star
    Route.Market -> Icons.Filled.List
    Route.Discover -> Icons.Filled.Search
    Route.Alerts -> Icons.Filled.Notifications
    is Route.Quant -> Icons.Filled.Insights
    else -> Icons.Filled.Person
}


@Composable
private fun OsBottomBar(state: AppState) {
    val pal = com.ceres.ui.theme.Pal.current
    val level = com.ceres.ui.component.effectiveMaterialLevel()
    // 选中态药丸要压在不透明 fill 上（skiko 半透明 drawRoundRect 会画成实色的老坑），
    // 所以直接拿材质位合成好的 fill 当底，而不是 accent.copy(alpha) 直接铺。
    // OFF = 材质层关闭 → 退回 1.8.0 的满宽 NavigationBar（不透明、直角、无阴影）。
    // 为什么不是"悬浮 dock 只是不透明"：那样在深色下 OFF 与 SUBTLE 的底只差 1/255，投影在近黑底上
    // 也看不见 —— 实测 `shots/dock-off.png` 与 `shots/dock-dark.png` 几乎无法区分，开关看起来是坏的。

    if (level == com.ceres.ui.theme.MaterialLevel.OFF) {
        // 与悬浮 dock 同一条宽度上限：关掉材质不该顺带把布局也换掉
        // （否则横屏下"关材质"会突然从药丸变成一条撑满的底栏，看起来像另一个 bug）。
        Column(Modifier.widthIn(max = com.ceres.ui.theme.OsMetrics.dockMaxWidth).fillMaxWidth()) {
            HorizontalDivider(
                thickness = 0.6.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
            )
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 0.dp,
                modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            ) {
                tabsFor(state).forEach { (route, label) ->
                    NavigationBarItem(
                        selected = state.current == route,
                        onClick = {
                            if (state.current != route) com.ceres.ui.data.Haptics.click()
                            state.tab(route)
                        },
                        icon = { Icon(dockIcon(route), contentDescription = label) },
                        label = { Text(label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = pal.accent,
                            selectedTextColor = pal.accent,
                            indicatorColor = pal.accent.copy(alpha = 0.14f),
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                }
            }
        }
        return
    }
    // dock 现在是真半透明（fillAlpha < 1）。选中态药丸要压成**实色**再铺，
    // 否则药丸自己也是半透明 → 与 dock 叠出第二种透明度，看起来像脏斑。
    // 合成底取「dock fill 压在当前页面底色上」的结果，与 dock 实际呈现的底一致。
    val dockStyle = com.ceres.ui.theme.glassStyle(com.ceres.ui.theme.GlassKind.FloatingBar, level)
    val dockFill = dockStyle.fill
        .copy(alpha = dockStyle.fillAlpha)
        .compositeOver(MaterialTheme.colorScheme.background)
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(
        modifier = Modifier
            .widthIn(max = com.ceres.ui.theme.OsMetrics.dockMaxWidth)
            .fillMaxWidth()
            .padding(start = DockMargin, end = DockMargin, bottom = DockMargin + navBottom),
    ) {
        // 药丸内的压暗渐隐：dock 半透明后，从它底下穿过去的 20sp 行情数字会和 11sp 导航标签
        // 正面相撞（样张里出现过"9.8量化""我的 86"这种像乱码的叠字）。数值对比度测不出
        // "两层同尺寸文字重叠"，所以这里在**药丸自己的圆角形状内**从下往上压暗：
        // 越靠下越接近底色，上半截仍能看出下面有内容在动。画在 glassSurface 之前 = 在 fill 之下。
        // 关键：不越过药丸边界。全宽暗带会重新变成一条"底栏"，把悬浮感抹掉。
        // 底版走预烤位图（`ui/component/DockPlate.kt`）：投影/填充/高光/边框烘进 PNG，运行时只剩
        // 一次 drawImage；压暗层仍在实时层（颜色跟随主题）。拿不到位图会自动退回 glassSurface。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(DockHeight)
                .dockPlate(level, DockShape, DockRadius)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabsFor(state).forEach { (route, label) ->
                val selected = state.current == route
                val tint = if (selected) pal.accent else MaterialTheme.colorScheme.onSurfaceVariant
                val source = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(vertical = 4.dp)
                        .clip(OsShapes.pill)  // capsule：选中胶囊自身半高，随行高自适应
                        .background(
                            if (selected) pal.accent.copy(alpha = 0.14f).compositeOver(dockFill)
                            else Color.Transparent,
                        )
                        .pressScale(source)
                        .clickable(
                            interactionSource = source,
                            indication = null,
                            onClick = {
                                // 触感：切 tab 是"轻点"级别。**只在真的换了页时震**——重复点当前 tab

                                if (state.current != route) com.ceres.ui.data.Haptics.click()
                                state.tab(route)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = dockIcon(route),
                            contentDescription = label,
                            tint = tint,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.height(2.dp))
                        // maxLines=1 + softWrap=false：dock 比旧底栏窄 24dp，标签绝不能折成两行

                        // 五个中文标签最宽是「我的/自选」两个汉字 = 22sp ≈ 22dp，远未触及截断。
                        Text(
                            text = label,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = tint,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                        )
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────────────────────
// Entry points shared with the Android activity and the offscreen preview renderer.
// ─────────────────────────────────────────────────────────────────────────────────────────────

/**
 * Builds a deterministic [AppState] for a named shot. No LaunchedEffect involved, so the very first
 * rendered frame already shows the right screen.
 */
fun previewState(name: String): AppState {
    // 离屏渲染点不到弹窗上的按钮，预览一律视为已同意免责声明（真机仍会弹）
    DisplayPrefs.disclaimerAccepted = true
    // 离屏世界里没有"系统深色模式"（`isSystemInDarkTheme()` 在 Compose Desktop 恒为 false），
    // 而 `SYSTEM` 是出厂默认 —— 不接管就会让全部样张集体变浅、且 dark/light 两张图画成同一张。
    // 预览按**系统深色**答复，与既有基线（全部深色建的）保持一致；要浅色仍走 `light-` 前缀。
    DisplayPrefs.systemDarkOracle = { true }
    // "live-*" uses the real 东方财富/腾讯/新浪 repository instead of canned data
    val wantsLive = name.lowercase().startsWith("live")
    // 失败态/空态截图开关（前缀必须在最前）：null = 正常。
    // 这两个包装器只服务于"能不能截到失败态"，生产代码路径永远不经过它们。
    val failPrefix = name.lowercase().startsWith("fail-")
    val emptyPrefix = name.lowercase().startsWith("empty-")
    // 市场前缀必须**在 state 之前**生效：mock / live 仓库都在构造时读 `DisplayPrefs.marketMode`，
    // 先建 state 再改市场会截出"A 股数据 + 美股标题"的假画面（`hk-stock`/`us-stock` 一直截到茅台就是这个原因）。
    // 这里只做"提前"，原来的前缀分支仍然保留（幂等：同一个值再写一次）。
    val marketPrefix = listOf("hk" to Markets.HK, "us" to Markets.US, "fut" to Markets.FUT)
        .firstOrNull { name.lowercase().startsWith(it.first + "-") }
    if (marketPrefix != null) DisplayPrefs.marketMode = marketPrefix.second
    val rawRepo: MarketRepository = if (wantsLive) {
        com.ceres.data.SwitchableRepository(
            modeProvider = { MarketMode.fromKey(DisplayPrefs.marketMode) },
        )
    } else {
        // mock 跟着当前市场走：`fut-`/`us-`/`hk-` 前缀切完市场后，样张里就该是期货/美股/港股，
        // 而不是"期货标题 + 上证指数 + 茅台"（无参 mock 曾长期这么骗人）。
        MockRepository { MarketMode.fromKey(DisplayPrefs.marketMode) }
    }
    val state = AppState(
        repo = when {
            failPrefix -> FailingRepository(rawRepo)
            emptyPrefix -> EmptyRepository(rawRepo)
            else -> rawRepo
        },
    )
    // 基金自选样张：离屏渲染没有宿主注入 kv，`FundWatchStorage.load()` 会是空 ——
    // 那样"有自选时的版式"永远截不到（和股票自选当初踩的坑一样），所以这里只填内存。
    if (name.lowercase().contains("fund")) {
        com.ceres.ui.data.FundWatchStorage.seedForPreview(
            listOf(
                com.ceres.ui.data.FundWatch("005827", "易方达蓝筹精选混合", "混合型"),
                com.ceres.ui.data.FundWatch("161725", "招商中证白酒指数A", "股票型"),
            ),
        )
    }
    // 预警样张：真机从本地存储载入，预览器必须显式给，否则样张是空的（"忘了渲染"和"真的没有"
    // 分不开）；`empty-alerts` 要的正是空态，所以空后缀时给空列表。
    if (name.lowercase().contains("alert")) {
        state.alerts.clear()
        if (!emptyPrefix) state.alerts.addAll(sampleAlerts)
        // `alerts-new[?]`：把"新建预警"对话框定格展开。Dialog 在离屏渲染里点不到，
        // 不给这个键就永远没法在截图上看清阈值输入 / 六种类型 / 保存按钮长什么样。
        if (name.lowercase().contains("new")) {
            state.pendingAlertTarget = Triple("600519", "贵州茅台", 0.0)
        }
    }
    // `notice-*`：把一次性回执浮条定格显示。它正常 2.6 秒自动消失，离屏渲染跑帧比这慢，
    // 不钉住就永远抓不到。用来核对"浮条吸附在 dock 上沿、既不遮导航文字也不压最后一行"
    // ——`shots/notice.png` / `shots/light-notice.png`。注意这条**不在** alert 分支里：
    // `notice` 这个名字本身不含 alert，放进去会导致静默不生效（踩过一次）。
    if (name.lowercase().contains("notice")) {
        state.pinNotice = true
        state.say("「默认分组」已满 500 只，先删几只再加")
    }
    // `notice-add`：加自选成功的回执（「已加入「白酒」」）——与"被拒"的回执共用同一个浮条，
    // 只是语义是"成功"。核样张 `shots/notice-add.png`。
    if (name.lowercase().contains("notice-add")) {
        state.pinNotice = true
        state.say("已加入「白酒」")
    }
    // preview-only switches: "light-stock" renders the same screen in the light theme,
    // "greenup-stock" flips the up/down colour convention. Theme correctness is otherwise
    // unverifiable without a device.
    // 确定性：每次截图都从默认偏好开始，再叠加前缀开关（否则上一张的 compact/缩放会串味）
    // 分析历史面板：`history-analysis` 前缀 —— 先把三条样例简报塞进（内存+落盘），再摊开面板。
    if (name.lowercase() == "analysis-history") {
        com.ceres.ui.analysis.AnalysisBriefs.previewSeed(System.currentTimeMillis())
        previewHistoryOpen = true
    }
    // 预览限定：README 量化结果样张要在离屏预算内出现真实命中 → 进页自动跑一次筛选。
    if (name.lowercase().contains("quant-auto")) com.ceres.ui.quant.QuantV2Preview.autoRun = true
    previewOpenGroups = when {
        name.contains("perf") -> setOf("性能与内存")
        name.contains("material") -> setOf("外观材质")
        // 1.9.13 字重档从四档删成三档（「中黑」与「常规」重复），必须能定格出图核校
        name.contains("font") -> setOf("字体")
        // 数据源组重做（仪表板 + Key 源 + 逐源开关）后要能定格出图核校
        name.contains("src") -> setOf("数据源")
        // 调度引擎 ⑤ 的节拍面板：预览进程只渲染 20 帧、走不完一轮轮询，真跑永远是「还没有采样」。
        // 用 `cadence-` 前缀灌一份**标注过的**种子数据，才能核校行布局、退让标与倍率文案。
        name.contains("cadence") -> {
            runCatching { com.ceres.data.perf.Cadence.seedForPreview() }
            setOf("数据源")
        }
        else -> emptySet()
    }
    previewDragIndex = null
    previewDragShift = 0
    previewHotzone = false
    previewTradesOpen = false
    previewFundCode = null
    DisplayPrefs.compact = false
    DisplayPrefs.uiScale = 1.0f
    DisplayPrefs.fontScale = 1.0f
    DisplayPrefs.marketMode = Markets.CN
    var key = name.lowercase()
    // 逐笔展开态是"附加标记"，必须能在任何位置出现（`trades-live-stock`、`live-trades-stock` 都行）。
    // 放进下面的 while 里会被前缀顺序卡住：先吃掉 `trades-` 之后，`live-` 那一步已经走过了，
    // 结果拿到的是 mock 数据（2026-11-25 出图时就是这么发现"块不见了"的）。
    if (key.contains("trades-")) {
        previewTradesOpen = true
        key = key.replace("trades-", "")
    }
    // 全屏 K 线的"已画好"状态也是运行时手势产物（长按/轻点落点），离屏点不出来 →
    // 用 `draw-h`（水平线）/`draw-t`（趋势线）/`draw-x`（文字标注）把预置图形塞进全屏页。
    // 同 `trades-`：必须在前置段剥离，放进 while 里会被 `live-`/`chartfull-` 那几步的顺序吃掉。
    // 热力图缩放态：同 trades-/draw-，必须是"附加标记"（`heatzoom-live-heat`、`live-heatzoom-heat` 都行），
    // 放进下面的 while 里会被前缀顺序吃掉。第一次我写成 `"heatzoom-"` 精确匹配 →
    // `heatzoom-heat` 匹配不上、静默落回默认自选页（样张是自选而不是热力图，2026-11-27 踩过）。
    if (key.contains("heatzoom-")) {
        com.ceres.ui.screen.HeatZoomPreview.scale = 2.4f
        com.ceres.ui.screen.HeatZoomPreview.pan = androidx.compose.ui.geometry.Offset(-70f, -120f)
        key = key.replace("heatzoom-", "")
    } else {
        com.ceres.ui.screen.HeatZoomPreview.scale = 1f
        com.ceres.ui.screen.HeatZoomPreview.pan = androidx.compose.ui.geometry.Offset.Zero
    }
    previewDrawKind = null   // 每次进预览先清空，随后由 draw- 前缀填（顺序不能反）
    if (key.contains("draw-")) {
        previewDrawKind = when {
            key.contains("draw-h") -> "h"
            key.contains("draw-t") -> "t"
            key.contains("draw-x") -> "x"
            else -> null
        }
        key = key.replace(Regex("draw-[htx]-?"), "")
    }
    var guard = 0
    // 前缀可以出现在键的任意位置：`live-v-cn-pools-off-dark` 里的 `off` 也必须生效。
    // 以前只匹配键首，`live-` 一剥就把后面的档位前缀留在中间、永远不被消费，
    // 于是 `live-v-cn-pools-off-dark` 与 `...-strong-dark` 渲出同一张图（sha256 相同，
    // 导致"池子页三档 0 差"这条 B8 被当成真 bug 追了一轮）。这里先把已知前缀挪到最前，
    // 顺序固定，免得 `off`/`reduce` 谁先生效随字符串顺序漂移。
    run {
        val segments = key.split('-').toMutableList()
        val canonical = listOf(
            "live", "light", "green", "compact", "big", "small",
            "subtle", "strong", "reduce", "off", "fail", "empty", "debug",
        )
        // 只把**非末位**的状态词提到句首。末位的状态词是页面键的一部分：
        // `quant-dual-empty` / `analysis-empty` / `src-key-empty` 都是"某一页的空态"，
        // 提到句首剥掉之后剩下的 `quant-dual` / `analysis` / `src-key` 会命中**另一条分支**
        // （2026-12-08 实测：`quant-dual-empty` 与 `quant-dual` 渲出逐像素相同的图，
        //  空态永远截不到；`src-key` 单独更是连路由都命中不到而落到默认页）。
        val picked = canonical.filter { it in segments && it != segments.last() }
        if (picked.isNotEmpty()) {
            picked.forEach { segments.remove(it) }
            val rest = segments.filter { it.isNotEmpty() }.joinToString("-")
            key = picked.joinToString("") { "$it-" } + rest
        }
    }
    var previewVisibleBars: Int? = null
    var previewPan = 0f
    var previewHasMore = false
    var previewCrosshairIndex: Int? = null
    // 横屏全屏图表页：`chartfull-stock-day` / `chartfull-stock` / `chartfull-light-land` 之类。
    // 手势全屏是运行时入口，离屏渲染点不到，只能靠前缀把同一只票直接推进全屏路由。
    var wantsFullScreen = false
    while (guard++ < 6) {
        when {
            key.startsWith("live-") -> key = key.removePrefix("live-")
            key.startsWith("light-") -> {
                state.darkTheme = false
                key = key.removePrefix("light-")
            }
            key.startsWith("green-") -> {
                state.upIsRed = false
                key = key.removePrefix("green-")
            }
            // 紧凑排版 / 显示比例变体：设置页的两个核心滑杆，必须能截图核校
            key.startsWith("compact-") -> {
                DisplayPrefs.compact = true
                key = key.removePrefix("compact-")
            }
            // 材质档位：三档必须都能截到，否则「美化是否降级」这件事无法验收。
            // off- = 逐像素等于 1.8.0 的纯不透明；strong- = 悬浮层强材质；reduce- = 减少透明逃生口。
            // 失败态/空态必须能被截图（audit-e 阶段 1 是靠黑洞代理打死的，代价太高）
            key.startsWith("fail-") -> key = key.removePrefix("fail-")
            key.startsWith("empty-") -> key = key.removePrefix("empty-")
            // 交互热区描边：标题栏横滑、拖动把手这类"看不见的手势"必须能截出来核校，
            // 否则只能靠口述，回归一次瞎一次。
            key.startsWith("debug-") -> {
                previewHotzone = true
                key = key.removePrefix("debug-")
            }
            key.startsWith("off-") -> {
                DisplayPrefs.reduceTransparency = true
                key = key.removePrefix("off-")
            }
            key.startsWith("strong-") -> {
                DisplayPrefs.materialLevel = "STRONG"
                key = key.removePrefix("strong-")
            }
            key.startsWith("subtle-") -> {
                DisplayPrefs.materialLevel = "SUBTLE"
                key = key.removePrefix("subtle-")
            }
            key.startsWith("reduce-") -> {
                DisplayPrefs.reduceTransparency = true
                DisplayPrefs.materialLevel = "STRONG"
                key = key.removePrefix("reduce-")
            }
            key.startsWith("big-") -> {
                DisplayPrefs.uiScale = 1.15f
                DisplayPrefs.fontScale = 1.1f
                key = key.removePrefix("big-")
            }
            key.startsWith("small-") -> {
                DisplayPrefs.uiScale = 0.9f
                key = key.removePrefix("small-")
            }
            // 图表变体：kdj-stock / rsi-stock / vol-stock 切副图，boll-stock / nooverlay-stock 切主图
            key.substringBefore('-') in SUB_INDICATORS && key.contains('-') -> {
                DisplayPrefs.subIndicator = key.substringBefore('-').uppercase()
                key = key.substringAfter('-')
            }
            key.startsWith("boll-") -> {
                DisplayPrefs.mainOverlay = "BOLL"
                key = key.removePrefix("boll-")
            }
            key.startsWith("zoom-") -> {
                previewVisibleBars = 30
                key = key.removePrefix("zoom-")
            }
            key.startsWith("zpan-") -> {
                previewPan = 1f
                key = key.removePrefix("zpan-")
            }
            key.startsWith("more-") -> {
                previewHasMore = true
                key = key.removePrefix("more-")
            }
            // 长按十字光标是运行时手势，离屏渲染点不了屏 → 用前缀定格在第 40 根/第 120 点
            key.startsWith("chartfull-") -> {
                wantsFullScreen = true
                key = key.removePrefix("chartfull-")
            }
            key.startsWith("cross-") -> {
                previewCrosshairIndex = 40
                key = key.removePrefix("cross-")
            }
            // 手动排序的拖起态同样是运行时手势，离屏渲染进不去 → 用前缀定格行号与位移
            key.startsWith("drag-") -> {
                val rest = key.removePrefix("drag-")
                previewDragIndex = rest.substringBefore('-').toIntOrNull()
                previewDragShift = rest.substringAfter('-', "").toIntOrNull() ?: 0
                key = "watchlist"
            }
            key.startsWith("hk-") -> {
                DisplayPrefs.marketMode = Markets.HK
                key = key.removePrefix("hk-")
            }
            key.startsWith("us-") -> {
                DisplayPrefs.marketMode = Markets.US
                key = key.removePrefix("us-")
            }
            key.startsWith("fut-") -> {
                DisplayPrefs.marketMode = Markets.FUT
                key = key.removePrefix("fut-")
            }
            // 涨跌停高亮的廉价验收口：把一只真涨停（药明康德 +9.97%）塞进自选，
            // 否则默认自选里没有封板股，「停」小字永远截不到。
            key.startsWith("limitdemo-") -> {
                state.replaceWatchlistForPreview(
                    listOf("1.603259", "0.000651", "1.601899", "0.002594", "1.600519"),
                )
                key = key.removePrefix("limitdemo-")
            }
            // 手动刷新按钮三档（设置 → 刷新与网络）：TOP 标题右侧 / FAB 右下角 / OFF 不显示。
            // 离屏渲染点不了设置页，用前缀定格，免得三档只测到一档。
            key.startsWith("fab-") -> {
                DisplayPrefs.manualRefresh = "FAB"
                key = key.removePrefix("fab-")
            }
            key.startsWith("notop-") -> {
                DisplayPrefs.manualRefresh = "OFF"
                key = key.removePrefix("notop-")
            }
            key.startsWith("nooverlay-") -> {
                DisplayPrefs.mainOverlay = "NONE"
                key = key.removePrefix("nooverlay-")
            }
            else -> break
        }
    }
    // AI 分析团队：预览用固定样例引擎（真机由 MainActivity 注入 DefaultAnalysisEngine）。
    // `analysis-running` 只播到第 2 段就停，用来定格"正在跑"的那一帧。
    state.analysisEngine = com.ceres.ui.analysis.PreviewAnalysisEngine(
        stopAfterStage = when {
            key.contains("running") -> 2
            key.contains("analyst") -> 1
            else -> null
        },
        failAfterStage = if (key.contains("fail")) 1 else null,
    )
    // 分析列表预置两只，截图里"分析列表"那段才不是空的
    if (key.contains("analysis")) {
        state.addToAnalysis("1.600519")
        state.addToAnalysis("0.300750")
    }

    // 切市场前缀（hk-/us-/fut-）改的是 DisplayPrefs.marketMode，而 state 已经在上面建好了，
    // 那时还读不到目标市场 —— 所以这里补一次自选换桶，否则会出现"A 股自选 + 美股指数"的假画面。
    val modeNow = DisplayPrefs.marketMode
    if (modeNow != Markets.CN) {
        val defaults = Markets.defaults(modeNow)
        if (defaults.isNotEmpty() && state.watchlist != defaults) state.useDefaultWatchlist()
    }

    val period = when {
        key.endsWith("-5day") -> ChartPeriod.FIVE_DAY
        key.endsWith("-60m") -> ChartPeriod.MIN60
        key.endsWith("-30m") -> ChartPeriod.MIN30
        key.endsWith("-day") -> ChartPeriod.DAY
        key.endsWith("-week") -> ChartPeriod.WEEK
        key.endsWith("-month") -> ChartPeriod.MONTH
        else -> ChartPeriod.MINUTE
    }
    // 预览键的周期后缀（`-5day`/`-day`/`-60m`…）在这里剥掉再匹配路由 ——
    // 否则 `stock-5day` 一个分支都不命中（原来就是这样：五日图前缀一直落到默认个股页的「今日分时」，
    // 我先前"五日图横坐标不对"的截图里根本不是五日图）。
    val routeKey = key.replace(Regex("-(5day|60m|30m|day|week|month|min)$"), "")
    val route: Route = when (routeKey) {
        "watchlist", "home" -> Route.Watchlist
        "market", "quotes" -> Route.Market
        "discover", "discover-hot10" -> {
            // 样张要能看见两位数序号那几条 chip：热榜只组合可见项，不滚过去就永远看不到缺陷。
            // key 必须**同时**命中 routeKey（`discover-hot10` 走不到 `discover` 分支的话会落到
            // 默认页 —— 我第一次就是这么渲出一张"自选"截图的）。
            com.ceres.ui.screen.DiscoverPreview.hotFirstVisible =
                if (key.contains("hot10")) 9 else null
            Route.Discover
        }
        "quant", "screen", "screener" -> Route.Quant()
        // 池子页（观察池 / 明日池）：`pools-watch` / `pools-next`，样例标的走 previewPoolSecids
        // 涨停与龙虎（连板天梯 / 龙虎榜）：不加 `live-` 前缀时走预览 Fake 宿主；加 `live-`
        // 则起真仓库、真打同花顺（探针已验有 Key 时出真数），用来核"有数/没 Key"两种画面。
        "limitup", "ladder", "limit-up" -> Route.LimitUp()
        // 龙虎榜单独一格：两个 tab 的行形态不同（天梯是梯队分组、龙虎是净额+上榜理由），
        // 出图核校必须各有一张，否则第二个 tab 永远没人看。
        "dragon", "dragon-list", "limitup-dragon" -> Route.LimitUp(tab = "dragon")
        "pools-watch", "pools-next", "pools" -> {
            previewPoolSecids = listOf("1.600519", "0.300750", "1.601899", "0.002594", "1.688981")
            Route.Pools(if (key == "pools-next") "next" else "watch")
        }
        // 量化四级结构的核校键（长期保留）：档位页 / 面板 / 结果页各一个，
        // 短线面板单独给一个键，用来核「盘中项置灰 + 需要盘中数据」那段（规格 §一/§六）。
        "quant-long" -> Route.Quant(mode = com.ceres.ui.quant.QuantMode.LONG, hub = false)
        "quant-mid" -> Route.Quant(mode = com.ceres.ui.quant.QuantMode.MID, hub = false)
        "quant-short" -> Route.Quant(mode = com.ceres.ui.quant.QuantMode.SHORT, hub = false)
        "quant-panel" -> Route.Quant(mode = com.ceres.ui.quant.QuantMode.SHORT, panel = true, hub = false)
        "quant-panel-short" -> Route.Quant(mode = com.ceres.ui.quant.QuantMode.SHORT, panel = true, hub = false)
        "quant-panel-long" -> Route.Quant(mode = com.ceres.ui.quant.QuantMode.LONG, panel = true, hub = false)
        "quant-result" -> Route.Quant(
            mode = com.ceres.ui.quant.QuantMode.SHORT,
            strategy = "limitup-pullback",
            hub = false,
        )
        "quant-dual", "dual-pool" -> {
            // 出图必须定格有数据的形态：`MockRepository.derivedScan` 默认 Err，
            // 真跑一遍只会得到"趋势侧全部缺依据"的空壳，最该看的行布局反而看不见。
            com.ceres.ui.quant.DualPoolPreview.sample = com.ceres.ui.quant.DualPoolPreview.build()
            Route.Quant(
                mode = com.ceres.ui.quant.QuantMode.SHORT,
                strategy = DUAL_POOL_KEY,
                hub = false,
            )
        }
        "quant-dual-empty" -> {
            // 空态必须显式把样张清掉：`DualPoolPreview.sample` 是进程级 var，
            // 同进程内先渲过 `quant-dual` 就会一直留着，空态便永远截不到。
            com.ceres.ui.quant.DualPoolPreview.sample = null
            Route.Quant(
                mode = com.ceres.ui.quant.QuantMode.SHORT,
                strategy = DUAL_POOL_KEY,
                hub = false,
            )
        }
        "quant-v2" -> {
            // v2 评分列/口径行/AI 分歧行的出图定格：Mock 仓库给不出派生量，
            // 打分为空时界面整段不出现（最该看的布局就看不见），所以灌一份确定性样张。
            com.ceres.ui.quant.QuantV2Preview.enabled = true
            // 策略 id 必须是**真实存在的预设**：之前写 "broad" 并不存在，`byId` 落到自定义策略，
            // 于是权重恒为中线、页面也不是短线档 —— 出图看着正常，实际核校的是错的那一页。
            Route.Quant(
                mode = com.ceres.ui.quant.QuantMode.SHORT,
                strategy = "breakout",
                hub = false,
            )
        }
        "quant-result-short" -> {
            // 出图定格：Mock 仓库的 derivedScan 恒 Err → 打分为空 → 界面上"评分列/口径行"整段不出现。
            // 这里打开样张开关，只为让最该核校的布局能渲出来（真机恒 false）。
            com.ceres.ui.quant.QuantV2Preview.enabled = true
            // 策略 id 必须是**真实存在的预设**：之前写 "broad" 并不存在，`byId` 落到自定义策略，
            // 于是权重恒为中线、页面也不是短线档 —— 出图看着正常，实际核校的是错的那一页。
            Route.Quant(
                mode = com.ceres.ui.quant.QuantMode.SHORT,
                strategy = "breakout",
                hub = false,
            )
        }
        "quant-result-long" -> Route.Quant(
            mode = com.ceres.ui.quant.QuantMode.LONG,
            strategy = "value-blue",
            hub = false,
        )
        // 预览专用：配合 QuantV2Preview.autoRun 自动按长线 value-blue 跑一轮真实筛选（出 README 图）。
        "quant-auto" -> Route.Quant(
            mode = com.ceres.ui.quant.QuantMode.LONG,
            strategy = "value-blue",
            hub = false,
        )

        "quant-factor", "factor", "factors" -> Route.Quant()
        "settings", "prefs", "settings-home", "settings-home-v2", "settings-home-v3" -> Route.Settings()
        "settings-display", "display-settings" -> Route.Settings(view = SettingsView.DISPLAY)
        "settings-data", "data-settings", "settings-data-after" -> Route.Settings(view = SettingsView.DATA)
        // 数据源组（仪表板 + Key 源 + 逐源开关）定格出图
        "src-settings", "settings-src", "srcsettings" -> Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        "settings-keyed", "keyed-sources" -> Route.KeyedSources
        // 命中率散点图：种子版样张。种子走数据层自己的 `SourceScheduler.report/recordWin`，
        // 之后照常读真腿表（不存在第二份 mock 数据）；真机上这个开关恒为 false。
        "diag-scatter", "src-scatter", "settings-scatter" -> {
            com.ceres.ui.data.SourceScatter.previewSeed = true
            Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        }
        // 同一张卡，但**不灌种子**：走真腿表。配 `live-` 前缀用时，预览器起的是真仓库，
        // 冷启动预热会真的打几轮请求，于是这张图上的数字是真数（没有流量时就是 0 条腿有请求记录）。
        "diag-scatter-real", "src-scatter-real" -> Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        // 定格到某一页签的仪表盘（核校"未使用"那一段与腿多的页：报价 5 条、K 线 6 条、外盘 2 条）。
        // 用 `forpreview` 前缀才灌种子，否则走真腿表（真机上这些开关恒为 null/false）。
        "forpreview-scatter-bar" -> {
            com.ceres.ui.data.SourceScatter.previewSeed = true
            com.ceres.ui.data.SourceScatter.previewPage = "BARS"
            Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        }
        // 转债/基金两档（2026-11-30）：这两页的腿全是"计划外"，一份请求记录都没有，
        // 正好用来核校「未使用」那一段和 9 个页签挤不挤。
        // 转债/基金两页：**键名不能用 `bond`/`fund` 这两个词**，否则会被更早的
        // `"bond"`（Route.Bond）与 `"funds"` 分支先吃掉——`forpreview-scatter-bond`
        // 一度被渲成转债列表页就是这个原因（2026-11-30 出图时才发现）。
        "forpreview-scatter-cb" -> {
            com.ceres.ui.data.SourceScatter.previewSeed = true
            com.ceres.ui.data.SourceScatter.previewPage = "BOND"
            Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        }
        "forpreview-scatter-fd" -> {
            com.ceres.ui.data.SourceScatter.previewSeed = true
            com.ceres.ui.data.SourceScatter.previewPage = "FUND"
            Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        }
        "forpreview-scatter-global" -> {
            com.ceres.ui.data.SourceScatter.previewSeed = true
            com.ceres.ui.data.SourceScatter.previewPage = "GLOBAL"
            Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        }
        // 调度引擎 ⑤ 的节拍面板：种子数据只在这一条预览路径里灌（`Cadence.seedForPreview()`），
        // 真机恒空 —— 因为它是"跑了几轮轮询"的统计，而离屏只渲染 20 帧。
        "diag-cadence", "cadence-settings", "settings-cadence" -> {
            runCatching { com.ceres.data.perf.Cadence.seedForPreview() }
            Route.Settings(setOf("数据源"), view = SettingsView.DATA)
        }
        "settings-chart", "chart-settings" -> Route.Settings(view = SettingsView.CHART)
        "settings-llm", "llm-settings" -> Route.Settings(view = SettingsView.LLM)
        "settings-advanced", "advanced-settings", "settings-advanced-v3" -> Route.Settings(view = SettingsView.ADVANCED)
        // 1.9.8 搬组后的首屏样张（行情去显示与主题、存储/本地库去高级设置）
        "settings-display-v3" -> Route.Settings(view = SettingsView.DISPLAY)
        "settings-about", "about-settings" -> Route.Settings(view = SettingsView.ABOUT)
        // 展开态样张：离屏点不了折叠头，只能靠别名把分组定格成展开
        "perf-settings", "settings-perf", "perfsettings" -> Route.Settings(setOf("性能与内存"))
        "material-settings", "settings-material" -> Route.Settings(setOf("外观材质"))
        "font-settings", "settings-font" -> Route.Settings(setOf("字体"))
        "storage-settings", "settings-storage", "perf-storage" -> Route.Settings(setOf("存储"))
        // 本地库预览：使用真组件和定格的会话，不读写磁盘。
        "localdb-settings", "settings-localdb" -> Route.Settings(setOf("本地数据库"))
        "localdb-idle", "localdb-running", "localdb-done", "localdb-maintaining", "localdb-error", "localdb-paused" -> {
            com.ceres.ui.data.LocalDbHosts.installPreview(routeKey.substringAfterLast('-'))
            Route.Settings(setOf("本地数据库"))
        }
        "profile-localdb-running", "profile-localdb-maintaining", "profile-localdb-error", "profile-localdb-paused" -> {
            com.ceres.ui.data.LocalDbHosts.installPreview(routeKey.substringAfterLast('-'))
            Route.Profile
        }
        "about" -> Route.About
        // 设置页分组直达（离屏要看到"源清单 / 今日策略"这些只在组内才渲染的块）
        "sources-settings", "source-settings" -> Route.Settings(setOf("数据源"))
        "refresh-settings", "policy-settings" -> Route.Settings(setOf("刷新"))
        // tushare 登录页：login = 未配置态；ok / err 是两种校验结果的定格（Fake 宿主，不发请求）
        "tushare-login", "tushare" -> Route.TushareLogin
        "tushare-ok" -> {
            com.ceres.ui.data.TushareHosts.installPreview("ok")
            Route.TushareLogin
        }
        "tushare-err" -> {
            com.ceres.ui.data.TushareHosts.installPreview("err")
            Route.TushareLogin
        }
        // 通用 Key 页：空态 / 已配置态（Fake 宿主，spec 表也是预览专用的）
        "src-key-finnhub", "src-key-empty" -> {
            com.ceres.ui.data.KeyedSourceHosts.installPreview("empty")
            Route.KeyedSourceKey("finnhub")
        }
        "src-key-ftshare", "src-key-filled" -> {
            com.ceres.ui.data.KeyedSourceHosts.installPreview("filled", filledId = "ftshare")
            Route.KeyedSourceKey("ftshare")
        }
        // 同花顺官方 API 的 Key 页：login = 未配置 / filled = 已填 Key 且已授权（Fake 宿主）
        "hithink-settings", "hithink", "hithink-login" -> {
            com.ceres.ui.data.HithinkHosts.installPreview("nokey")
            Route.HithinkLogin
        }
        "hithink-filled", "hithink-ok" -> {
            com.ceres.ui.data.HithinkHosts.installPreview("ok")
            Route.HithinkLogin
        }
        "hithink-limited" -> {
            com.ceres.ui.data.HithinkHosts.installPreview("limited")
            Route.HithinkLogin
        }
        "hithink-err" -> {
            com.ceres.ui.data.HithinkHosts.installPreview("err-unauth")
            Route.HithinkLogin
        }
        // 港美指标页：市值/成交额是原币种，要能单独截出来核校。
        // 注意键名不能以 `us-`/`hk-` 开头 —— 那两个是市场前缀，会在前面被剥掉，
        // 剩下 `metrics` 落到下面那条硬编码 600519 的分支（实测出过图里是茅台）。
        "metrics-us", "usmetrics" -> Route.Metrics("105.AAPL", "苹果")
        "metrics-hk", "hkmetrics" -> Route.Metrics("116.00700", "腾讯控股")
        "us-metrics" -> Route.Metrics("105.AAPL", "苹果")
        "hk-metrics" -> Route.Metrics("116.00700", "腾讯控股")
        // 市场前缀（`us-`/`hk-`）已在上面被剥掉，但 marketMode 已被设好 —— 所以这一支必须
        // 跟着 marketMode 选标的，否则 `us-metrics` 会渲染成「贵州茅台 + 涨停价」（港美没有涨跌停）。
        "metrics", "indicators", "financials" -> when (DisplayPrefs.marketMode) {
            Markets.US -> Route.Metrics("105.AAPL", "苹果")
            Markets.HK -> Route.Metrics("116.00700", "腾讯控股")
            else -> if (wantsLive) Route.Metrics("1.600519", "贵州茅台")
            else {
                val q = MockData.stocks.first()
                Route.Metrics(q.secid, q.name)
            }
        }
        "heat", "heatmap" -> Route.Heatmap
        "index", "indexes" -> Route.Stock("1.000001", "上证指数")
        "index2" -> Route.Stock("0.399001", "深证成指")
        "bond", "bonds", "convertible" -> Route.Bond
        // 自选「取不到行情」的验收键（长期保留）：塞一只不存在的代码 + 一只本市场取不到的港股。

        // 板块三档层级（长期保留）：大类页 / 某类列表 / 搜索结果（含落在「其他」里的板块）
        "boards-industry" -> Route.Boards("industry")
        "boards-concept" -> Route.Boards("concept")
        "boards-search" -> Route.Boards("industry", query = "电子")
        "boards-group" -> Route.Boards("industry", group = "科技")
        "watchlist-missing" -> {
            // 只留两只取不到的票，好让"缺失行"出现在首屏（正常自选里它们排在列表末尾，
            // 1080x2400 的样张滚不到）。数据路径完全真实：仍然是 repo.quotesBatch 判出来的。
            state.watchlist.clear()
            state.watchlist.addAll(listOf("1.999999", "116.00700"))
            Route.Watchlist
        }
        // 转债分档卡的验收键（长期保留）：直接进详情页，看「转债分档」卡的四档 + 缺数据标记。
        // 113050 南银转债末个交易日 2025-07-14（已退市）：拿它当预览样本，详情页会退回首只，
        // 于是样张上的代码与标题对不上。换一只在市转债（佐力转债 123291）。
        "bond-detail" -> Route.BondDetail("123291", "佐力转债")
        "news" -> Route.News(
            url = "https://finance.eastmoney.com/a/202511213000000000.html",
            title = "北向资金今日净买入 38.7 亿元，白酒板块获加仓",
            source = "东方财富",
            time = "11-21 15:02",
            stockName = "贵州茅台",
        )
        // AI 分析团队：`analysis` 出结果页、`analysis-running` 定格运行中、`analysis-empty` 出空态
        // `analysis-history` 直接摊开简报列表（**跨启动**），用于出图核校落盘是否生效
        // 这一组**必须单独一条 arm**：它们以前和下面板块那一组共用 body（scope=BOARD, autoStart=false），
        // 于是注释宣称的"analysis 出结果页"从未存在、`analysis` 与 `analysis-deep` 两轮字节完全相同（r5s-06）。
        "analysis", "analysis-running", "analysis-empty", "analysis-fail", "analysis-deep",
        "analysis-history" -> Route.Analysis(
            // `analysis-history` 不自动跑（历史面板本来就是"先看旧简报"）
            autoStart = key != "analysis-history",
            scope = com.ceres.ui.analysis.AnalysisScope.STOCK,
        )
        // 板块详情 → 「AI 分析这个板块」的落点样张（§二）。

        //   analysis-board        未选、面板关闭 → 应显示「未选择板块（点这里挑一个）」
        //   analysis-board-picker 面板展开态 → 大类 chip + 板块列表
        //   analysis-board-focus  从板块详情页带入的预选（90.BK0475 半导体不在默认大类首屏）
        "analysis-board", "analysis-board-picker", "analysis-board-focus" -> {
            Route.Analysis(
                autoStart = false,
                scope = com.ceres.ui.analysis.AnalysisScope.BOARD,
                boardCode = if (key == "analysis-board-focus") "90.BK0475" else null,
                boardName = if (key == "analysis-board-focus") "半导体" else null,
                openPicker = key == "analysis-board-picker",
            )
        }
        "board-ai" -> Route.Analysis(
            autoStart = false,
            scope = com.ceres.ui.analysis.AnalysisScope.BOARD,
            boardCode = "90.BK0475",
            boardName = "半导体",
        )
        "ai", "agents" -> Route.Analysis(
            autoStart = key != "analysis-empty",
            secid = "1.600519",
            name = "贵州茅台",
            scope = com.ceres.ui.analysis.AnalysisScope.STOCK,
        )
        // 批量上限的三档回归样张（**长期保留**：每次改「本次分析…」那句范围文案都靠它们验收）。
        //   analysis-cap / analysis-over → 自选 24 只（CN 默认）、上限压到 10 → 触发超限文案
        //   analysis-uncap              → 上限抬到 30（≥ 自选数）→ 触发「全部 N 只」原句
        // 只在这三个 key 下改 `analysisMaxTargets`（进程内设置，不落盘），生产路径不经过这里。
        "analysis-cap", "analysis-over", "analysis-uncap" -> {
            DisplayPrefs.analysisMaxTargets = if (key == "analysis-uncap") 30 else 10
            Route.Analysis(
                autoStart = false,
                scope = com.ceres.ui.analysis.AnalysisScope.WATCHLIST,
            )
        }
        // 个股分析 + 目标列表为空：验收 `targetList.isEmpty()` 那句「列表是空的。从自选里点一只加进来…」
        "analysis-stock-empty" -> {
            state.analysisList.clear()
            Route.Analysis(
                autoStart = false,
                scope = com.ceres.ui.analysis.AnalysisScope.STOCK,
            )
        }
        "alerts", "alert", "alerts-new", "alert-new" -> {
            // `alert(s)-new` 让新建弹窗直接开着出图（弹窗里的搜索框只有这样才能核校）
            com.ceres.ui.screen.AlertEditorPreview.open =
                key.startsWith("alerts-new") || key.startsWith("alert-new")
            // 出图时预填"茅台"，让搜索列表真的出现在样张里（否则只能核校到输入框）
            com.ceres.ui.screen.AlertEditorPreview.query =
                if (key.startsWith("alerts-new") || key.startsWith("alert-new")) "茅台" else ""
            Route.Alerts
        }
        "profile", "me", "profile-v2", "profile-market", "me-market", "profile-v3" -> Route.Profile
        "fund" -> Route.Fund()
        "fund-detail" -> {
            previewFundCode = "161725"
            Route.Fund("161725")
        }
        "search" -> {
            previewSearchQuery = ""
            Route.Search
        }
        // 搜索基金样张：东财 suggest 会返回 `SecurityTypeName=基金` 的场外基金（`150.<code>`）与场内 LOF，
        // 以前点进去落到行情页只显示"取不到"；现在按 market=="基金" 直接进基金详情。
        "search-fund", "live-search-fund" -> {
            previewSearchQuery = "白酒"
            Route.Search
        }
        // 名前缀必须是 code 的真名：曾经写成 Route.Board("BK0475", "证券")，而 BK0475 是「半导体」
        // （MockData.kt:117），于是样张抬头写「证券」、下面却列着 通富微电/北方华创/中芯国际 八只半导体股。
        // 判据：Route.Board 的 (code, name) 必须能在 MockData.boards / concepts 里成对查到。
        "board" -> if (wantsLive) Route.Board("new_jrhy", "金融行业") else Route.Board("BK0475", "半导体")
        "stock", "detail" -> {
            // 市场前缀（`hk-`/`us-`/`fut-`）已经在上文改成目标市场，这里必须跟着换标的：
            // 原来写死 `MockData.stocks.first()`（茅台），于是 `us-stock` 永远截到 A 股页面，
            // 港美币种脚注这类"只有港美才有"的元素一张图都出不来。
            val pick = when (DisplayPrefs.marketMode) {
                Markets.US -> "105.AAPL" to "苹果"
                Markets.HK -> "116.00700" to "腾讯控股"
                // 期货此前**没有这一支**，于是 `live-fut-stock` 实际截到的是 A 股默认标的（600519）——
                // 2026-11-25 期货轮值里我因此对着"茅台页"读了半天期货口径，白折腾一轮。
                // 缺这一支时，任何"期货个股页"的视觉核校都不可能成立。
                Markets.FUT -> "113.rbm" to "螺纹钢主力"
                else -> null
            }
            val mock = if (pick == null && !wantsLive) MockData.stocks.first() else null
            Route.Stock(
                secid = pick?.first ?: mock?.secid ?: "1.600519",
                name = pick?.second ?: mock?.name ?: "贵州茅台",
                period = period,
                previewVisibleBars = previewVisibleBars,
                previewPan = previewPan,
                previewHasMore = previewHasMore,
                previewCrosshairIndex = previewCrosshairIndex,
            )
        }
        "stock2" -> {
            if (wantsLive) Route.Stock("0.300750", "宁德时代", period, previewVisibleBars, previewPan, previewHasMore, null, previewCrosshairIndex) else {
                val q = MockData.stocks[4]
                Route.Stock(q.secid, q.name, period, previewVisibleBars, previewPan, previewHasMore, null, previewCrosshairIndex)
            }
        }
        else -> when {
            key.startsWith("stock") -> {
                if (wantsLive) Route.Stock("1.600519", "贵州茅台", period, previewVisibleBars, previewPan, previewHasMore, null, previewCrosshairIndex) else {
                    val q = MockData.stocks.first()
                    Route.Stock(q.secid, q.name, period, previewVisibleBars, previewPan, previewHasMore, null, previewCrosshairIndex)
                }
            }
            else -> Route.Watchlist
        }
    }
    state.stack.clear()
    // 全屏图表页直接从个股路由派生：secid/name/period 与个股页完全一致，
    // 这样截出来的全屏图和个股页的图必然同一份数据。
    val finalRoute = if (wantsFullScreen && route is Route.Stock) {
        Route.ChartFull(route.secid, route.name, route.period)
    } else {
        route
    }
    state.stack.add(finalRoute)
    // 个股页样张补一份兄弟列表：否则标题栏横滑热区在截图里恒为"无兄弟列表"状态，
    // 手势改了等于没改（`stk-titlebar-gesture.png` 的第一版就是这么骗过眼睛的）。
    (finalRoute as? Route.Stock)?.let { r ->
        val demo = listOf(
            "1.600519" to "贵州茅台",
            "0.300750" to "宁德时代",
            "0.000858" to "五粮液",
        )
        state.previewSetSiblings((demo.filter { it.first != r.secid }).let { list ->
            // 当前票放在中间：热区图要看得到"上一只 / 下一只"两种方向的提示
            listOf(list[0], r.secid to r.name, list[1])
        })
    }
    return state
}


private var dataHostsBound = false

private fun bindDataHostsOnce() {
    if (dataHostsBound) return
    dataHostsBound = true
    runCatching {
        // 覆盖语义在数据层算完（`SourceAdmin.install`）：ui 只提供两段偏好原文，
        // 不许直接碰 `data.gate.*`（arch-check 第 3 条）。

        // 这条线的唯一注入点就在这里 —— 删掉它，设置里的源开关会变成"只写不读"。
        com.ceres.data.SourceAdmin.install(
            disabledCsv = { DisplayPrefs.disabledSources },
            enabledCsv = { DisplayPrefs.enabledOverrides },
        )
    }
    runCatching {
        // 通用 Key 页（finnhub / tiingo / twelvedata / ftshare …）：数据层出源表与检查，
        // ui 侧只做形状翻译（见 `DataKeyedSourceHost`）。预览已装 Demo 时不覆盖。
        if (!com.ceres.ui.data.KeyedSourceHosts.isPreview) {
            com.ceres.ui.data.KeyedSourceHosts.install(com.ceres.ui.data.DataKeyedSourceHost)
        }
    }
    runCatching {
        // 同花顺官方 API：Key 从偏好来（数据层不认识 ui 的 DisplayPrefs），校验走它自己的 checkKey
        // —— 那边**只发一次**最便宜的请求，不会顺手把四个数据集全烧一遍。
        if (!com.ceres.ui.data.HithinkHosts.isPreview) {
            com.ceres.data.hithink.HithinkClient.bind { DisplayPrefs.hithinkApiKey }
            com.ceres.ui.data.HithinkHosts.install(object : com.ceres.ui.data.HithinkHost {
                override suspend fun check(key: String): com.ceres.ui.data.HithinkCheck {
                    val r = com.ceres.data.hithink.HithinkCapabilities.checkKey(key)
                    return com.ceres.ui.data.HithinkCheck(
                        ok = r.ok,
                        message = r.message,
                        // 数据层给的是字符串错误码，这里按 ui 自己的枚举解析（两家各自演进）
                        caps = com.ceres.ui.data.HithinkCaps.decode(r.capsPref),
                        error = com.ceres.ui.data.HithinkErrors.parse(r.error),
                        requestId = r.requestId,
                    )
                }

                override suspend fun diagnose(): String =
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { com.ceres.data.hithink.HithinkDiagnostics.diagnose() }
                            .getOrElse { "体检失败：${it.javaClass.simpleName}: ${it.message}" }
                    }
            })
        }
    }
    runCatching {
        // tushare 令牌的唯一注入点（TradeCalCache 注释里写的约定）：日历缓存与 TushareEnrich
        // 都经 `TradeCalCache.token()` 读它。以前这里漏了 bind → 生产里 token() 恒 null，
        // tushare 的交易日历与 PE/股息率补字段全链永不生效（只有探针里 bind 过）。
        com.ceres.data.tushare.TradeCalCache.bind { DisplayPrefs.tushareToken }
    }
    runCatching {
        if (!com.ceres.ui.data.TushareHosts.isPreview) {
            com.ceres.ui.data.TushareHosts.install(object : com.ceres.ui.data.TushareHost {
                override suspend fun check(token: String): com.ceres.ui.data.TushareCheck {
                    // 校验 + 能力体检：只探 daily（其余记 UNTESTED，首次真实使用由 lazyNote 写回），
                    // 结果落 caps.json。以前这里只调 checkToken → 能力表永远不存在 →
                    // `tushareOk()/tushareOverseasOk()` 恒 false，tushare 的日线腿永不生效。
                    val report = runCatching {
                        com.ceres.data.tushare.TushareCapabilities.probe(token)
                    }.getOrNull()
                    if (report == null) {
                        val r = com.ceres.data.tushare.TushareClient.checkToken(token)
                        return com.ceres.ui.data.TushareCheck(r.ok, r.message)
                    }
                    fun uiState(st: com.ceres.data.tushare.TushareCapabilities.State) =
                        when (st) {
                            com.ceres.data.tushare.TushareCapabilities.State.OK -> com.ceres.ui.data.CapState.USABLE
                            com.ceres.data.tushare.TushareCapabilities.State.NO_PERMISSION,
                            com.ceres.data.tushare.TushareCapabilities.State.INVALID_TOKEN -> com.ceres.ui.data.CapState.DENIED
                            com.ceres.data.tushare.TushareCapabilities.State.UNTESTED -> com.ceres.ui.data.CapState.UNTESTED
                            else -> com.ceres.ui.data.CapState.LIMITED
                        }
                    val daily = report.caps.firstOrNull { it.api == "daily" }
                    val ok = daily?.state == com.ceres.data.tushare.TushareCapabilities.State.OK
                    val msg = if (ok) "校验通过：daily 可用（其余接口首次使用时自动记录）"
                    else daily?.note?.ifBlank { null } ?: "token 校验失败"
                    val capsUi = report.caps.map {
                        com.ceres.ui.data.CapRow(
                            it.api,
                            com.ceres.ui.data.TushareCaps.labelOf(it.api),
                            uiState(it.state),
                            it.note,
                        )
                    }
                    return com.ceres.ui.data.TushareCheck(ok, msg, capsUi)
                }
            })
        }
    }
}

/** Dispatch used by preview/Main.kt: `ScreenContent("market")`. */
@Composable
fun ScreenContent(name: String, authorAvatar: androidx.compose.ui.graphics.ImageBitmap? = null) {
    bindDataHostsOnce()
    App(remember(name) { previewState(name) }, authorAvatar)
}

/** Android entry point. Pass the activity-owned [state] so the activity can intercept back presses. */
@Composable
fun CeresRoot(
    state: AppState,
    modifier: Modifier = Modifier,
    authorAvatar: androidx.compose.ui.graphics.ImageBitmap? = null,
) {
    bindDataHostsOnce()
    // B13：UI 侧的计算型缓存持有者（A-03 布局缓存、A-04 派生行统计）与 D-1 保留名单
    // （自选 + 焦点页 + 邻居 + 量化窗口）注册进 MemoryBudget；离开组合时撤掉，避免悬空 provider。
    DisposableEffect(state) {
        com.ceres.ui.perf.UiMemoryHolders.install(state)
        onDispose { com.ceres.ui.perf.UiMemoryHolders.uninstall() }
    }
    // 池子日常维护（过期 / 收盘结转 / 次日复核）：以前这三件事分别"零调用"或"只在启动且当时已收盘
    // 才跑一次"，结果过期标记永不出现、复核从没发生、当晚没开 App 就整天不结转（1.9.34 修）。
    //
    // 做法：**每 60 秒跑一轮**（分钟级足够，全是本地存储 + 一次可选行情请求），去重靠落盘的
    //                       `quant.pools.v1.settled`（按"最近一个已收盘交易日"）与
    //                       `quant.pools.v1.reviewedOn`（按"今天的复核已做过"）。
    // 为什么用轮询而不是生命周期钩子：离屏渲染/后台恢复都没有可靠的 `onResume`，
    // 而维护是幂等的——多跑一次没有任何副作用。
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            runCatching {
                val clock = com.ceres.data.clock.MarketClock.now()
                val plan = com.ceres.ui.quant.PoolMaintenance.plan(clock)
                val quotes: Map<String, com.ceres.data.Quote> =
                    if (plan.reviewSecids.isEmpty()) emptyMap() else
                        (state.repo.quotes(plan.reviewSecids) as? com.ceres.data.Result.Ok)?.value
                            .orEmpty().associateBy { it.secid }
                com.ceres.ui.quant.PoolMaintenance.apply(clock, quotes)
            }
            kotlinx.coroutines.delay(60_000L)
        }
    }
    // 触感不再在这里同步：它已改走 provider（`theme/RuntimePrefsSync.kt` 的 `HAPTICS_PROVIDER`），
    // 由 `App()` 里那唯一一次 `RuntimePrefsSync()` 装上。
    // 为什么不用"每帧把值推给 Haptics"这条更朴素的写法：它需要**两个**同步点（这里一处、
    // AppTheme 里一处），任何一处漏改就会停在旧值 —— 2026-12-25 的"开关关不掉"就是这么来的；
    // 而 provider 只装一次、读时求值，不存在"拷得及时不及时"。
    // 分层也没破：闭包在 theme 里构造、以值的形式传给 `ui.data`，`ui/data` 不 import theme。
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        App(state, authorAvatar)
    }
}

/** Legacy name kept so older call sites keep compiling. */
@Composable
fun CeresTheme(content: @Composable () -> Unit) = AppTheme(content = content)


@Composable
private fun DisclaimerDialog(onAccept: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val pal = Pal.current
    AlertDialog(
        onDismissRequest = { },
        containerColor = cs.surfaceContainerHigh,
        shape = OsShapes.dialog,
        icon = { Icon(Icons.Outlined.VerifiedUser, null, tint = pal.accent) },
        title = {
            Text("使用前请阅读", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                DisclaimerLine("行情与财务数据来自第三方公开接口（通达信、东方财富、腾讯、新浪、同花顺、财联社等），可能存在延迟、缺漏或错误，仅供学习与研究参考。")
                DisclaimerLine("本应用不构成任何投资建议，不代客理财，不接入任何交易账户，也不提供买卖信号。据此操作，风险自负。")
                DisclaimerLine("九转、支撑阻力、技术指标与因子评分都是对历史行情的规则化统计，不代表未来走势，也不保证收益。")
                DisclaimerLine("可转债、期货、港股、美股等品种的规则与风险差异很大，请自行确认适当性与自身风险承受能力。")
            }
        },
        confirmButton = {
            TextButton(onClick = onAccept) {
                Text("我已阅读并同意", color = pal.accent, fontWeight = FontWeight.Medium)
            }
        },
    )
}

@Composable
private fun DisclaimerLine(text: String) {
    Row(Modifier.padding(bottom = 10.dp)) {
        Text("·", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 19.sp,
        )
    }
}


// ─────────────────────────────────────────────────────────────────────────────────────────────
// 预览专用仓库包装（只服务截图：失败态 / 空态）
//
// 为什么需要：审计里"失败态"是靠黑洞代理（`-Dhttp.proxyPort=9`）打死的，代价是一个独立 JVM
// 加 `--no-daemon`。既然 UI 有失败态和空态，就必须能稳定截到，否则改一次回归一次。
// `by inner` 委托保证没列出的方法仍走正常数据，避免"整个页面全灭看不出是哪一块坏了"。
// ─────────────────────────────────────────────────────────────────────────────────────────────

private class FailingRepository(private val inner: com.ceres.data.MarketRepository) :
    com.ceres.data.MarketRepository by inner {
    /**
     * 失败态样张的**原因必须点名是哪一块**（2026-12-16 出图实测）：原来所有覆写共用一句
     * "数据源故意失败"，于是自选页上"指数条失败"和"行报价失败"两块印出**一模一样的横幅**，
     * 读起来像同一个错误被画了两遍，没人能判断是哪一段坏了。
     */
    private fun err(block: String): com.ceres.data.Result<Nothing> =
        com.ceres.data.Result.Err("（预览）$block 故意失败，用于核校失败态")

    override suspend fun indices(): com.ceres.data.Result<List<com.ceres.data.Quote>> = err("指数条")
    override suspend fun quotes(secids: List<String>): com.ceres.data.Result<List<com.ceres.data.Quote>> = err("逐只报价")
    // **必须覆写 `quotesBatch`**（2026-12-16 夜间排查 night-a1 抓到的假样张）：自选页走的是
    // `WatchlistScreen.kt:264` 的 `repo.quotesBatch(watchIds)`，不是 `quotes()`；只覆写后者时
    // 横幅说"取不到数据"，行里照样印真价格 —— 这张"失败态样张"从来就没验过失败态。
    override suspend fun quotesBatch(secids: List<String>): com.ceres.data.Result<com.ceres.data.QuoteBatch> = err("自选批量报价")
    override suspend fun search(query: String, scope: com.ceres.data.SearchScope): com.ceres.data.Result<List<com.ceres.data.SearchHit>> = err("搜索")
    override suspend fun hotSearch(): com.ceres.data.Result<List<com.ceres.data.SearchHit>> = err("热门搜索")
    override suspend fun trends(secid: String, days: Int): com.ceres.data.Result<List<com.ceres.data.TrendPoint>> = err("分时")
    override suspend fun bars(secid: String, limit: Int, klt: Int): com.ceres.data.Result<List<com.ceres.data.Bar>> = err("K线")
    override suspend fun boards(kind: com.ceres.data.BoardKind, limit: Int): com.ceres.data.Result<List<com.ceres.data.Board>> = err("板块")
    override suspend fun rank(kind: com.ceres.data.RankKind, limit: Int): com.ceres.data.Result<List<com.ceres.data.Quote>> = err("榜单")
    override suspend fun constituents(boardCode: String, limit: Int): com.ceres.data.Result<List<com.ceres.data.Quote>> = err("成分股")
    override suspend fun news(secid: String?, limit: Int): com.ceres.data.Result<List<com.ceres.data.NewsItem>> = err("资讯")
    override suspend fun breadth(): com.ceres.data.Result<com.ceres.data.Breadth> = err("涨跌家数")
    override suspend fun detail(secid: String): com.ceres.data.Result<com.ceres.data.StockDetail> = err("详情")
}

private class EmptyRepository(private val inner: com.ceres.data.MarketRepository) :
    com.ceres.data.MarketRepository by inner {
    override suspend fun quotes(secids: List<String>): com.ceres.data.Result<List<com.ceres.data.Quote>> =
        com.ceres.data.Result.Ok(emptyList())

    /** 同 `FailingRepository`：自选页走 `quotesBatch`，不覆写它这张"空样张"也是假的。 */
    override suspend fun quotesBatch(secids: List<String>): com.ceres.data.Result<com.ceres.data.QuoteBatch> =
        com.ceres.data.Result.Ok(com.ceres.data.QuoteBatch(emptyList(), emptyList()))

    override suspend fun rank(kind: com.ceres.data.RankKind, limit: Int): com.ceres.data.Result<List<com.ceres.data.Quote>> =
        com.ceres.data.Result.Ok(emptyList())

    override suspend fun constituents(boardCode: String, limit: Int): com.ceres.data.Result<List<com.ceres.data.Quote>> =
        com.ceres.data.Result.Ok(emptyList())

    override suspend fun news(secid: String?, limit: Int): com.ceres.data.Result<List<com.ceres.data.NewsItem>> =
        com.ceres.data.Result.Ok(emptyList())
}
