package com.ceres.ui.theme

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.ceres.data.units.FastDouble

/**
 * 显示偏好（设置页读写）。放在 ui/ 而不是 Android 侧，是因为桌面预览器要复用同一份 UI：
 * 预览器不注入 [PrefsStore]，改动只活在内存里；Android 侧在 MainActivity 里注入
 * SharedPreferences 实现，于是设置能跨启动保留。
 *
 * 所有字段都是 Compose state —— 改了立刻重组，不需要重启。
 */

private val unreadableSecrets: MutableSet<String> =
    java.util.concurrent.ConcurrentHashMap.newKeySet()

/**
 * 装载时被**改写过形态**的键（例如 `darkTheme` 从旧布尔 `true` 迁成 `DARK`）。
 *
 * 为什么要记：`load()` 期间不写盘（装载期落盘会把半装状态推给磁盘），
 * 迁移结果必须等第一次 `save()` 或 `load()` 末尾的补写才落下去 —— 不记就永远不会写，
 * 下次启动又迁一遍（无害，但"磁盘上到底是什么"说不清）。
 */
private val migratedKeys: MutableSet<String> =
    java.util.concurrent.ConcurrentHashMap.newKeySet()

object DisplayPrefs {
    /** 因子组代号白名单——写进 factorSets 的只允许这些，改一处就够。 */
    val FactorIds = listOf("TREND", "REVERSAL", "VOLATILITY", "VOLUME")

    /** 全局显示比例（dp 缩放）：0.85 更密，1.25 更大。影响所有尺寸，等价于系统「显示大小」。 */
    var uiScale by mutableStateOf(1.0f)

    /** 字号缩放：只影响文字，不影响控件尺寸（1.0 = 设计稿）。 */
    var fontScale by mutableStateOf(1.0f)

    /** 紧凑排版：列表行、卡片内边距、块间距整体收窄，信息密度对齐同花顺。 */
    var compact by mutableStateOf(false)


    var darkMode by mutableStateOf("SYSTEM")

    /**
     * "系统当前是不是深色"的**可替换答复**。
     *
     * 为什么必须有这一层：`isSystemInDarkTheme()` 在 Compose Desktop / 离屏渲染里**恒为 false**
     * （那里没有 uiMode）。而 `SYSTEM` 现在是出厂默认值 —— 不接管的话，全部离屏样张会
     * 在第一次求值时就集体变浅（2026-12-01 实测：settings/about 两张基线 99.8% 全变），
     * 而"浅色主题"这个新功能本身反而看不出到底改了什么（dark 与 light 两张图逐字节相同）。
     * 预览器与探针把它设成 `{ true }`；真机不设，走真实系统值。
     */
    var systemDarkOracle: (() -> Boolean)? = null

    /**
     * 此刻实际是不是深色。`SYSTEM` 时读系统答复（见 [systemDarkOracle]）。
     *
     * 注意这是 `@Composable`：调用点必须在组合里（`AppTheme` 的入参就是这么来的）。
     * 非组合上下文（例如纯 Kotlin 的 palette 计算）请用 [isDarkStatic]。
     */
    @androidx.compose.runtime.Composable
    @androidx.compose.runtime.ReadOnlyComposable
    fun isDark(): Boolean = when (darkMode.uppercase()) {
        "DARK" -> true
        "LIGHT" -> false
        else -> {
            // 组合内读取：系统换肤（uiMode 变化）会触发重组，不需要重启 App
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val oracle = systemDarkOracle
            if (oracle == null) systemDark else oracle.invoke()
        }
    }

    /**
     * 兼容别名的**唯一实现**：`state.darkTheme` / 预览注入都落在这里。
     * 语义是"强制指定"，所以写 `true` 就是 `DARK`、写 `false` 就是 `LIGHT`；
     * 要回到跟随系统请调 [followSystem]。
     */
    var darkTheme: Boolean
        get() = isDarkStatic()
        set(v) { darkMode = if (v) "DARK" else "LIGHT" }

    /** 回到"跟随系统"。设置页三态里最上面那一档。 */
    fun followSystem() { darkMode = "SYSTEM" }

    /**
     * 非组合上下文的取值（预览 / 探针 / 纯 Kotlin）。
     * `SYSTEM` 在离屏渲染里没有"系统"可问，按**深色**算 —— 这与预览的全套基线一致
     * （`shots/baseline/` 下那批样张全是深色建的），否则所有样张会在第一次调用时集体变色。
     * 真机上一切 UI 都走 [isDark]，不会走到这里。
     */
    fun isDarkStatic(): Boolean = when (darkMode.uppercase()) {
        "DARK" -> true
        "LIGHT" -> false
        else -> systemDarkOracle?.invoke() ?: true
    }

    /** 涨红跌绿。 */
    var upIsRed by mutableStateOf(true)

    // ── 外观材质（1.9）：亚克力 / 背景模糊的三档总控 ─────────────────────────
    //
    // 红线是「不吃性能」：默认 SUBTLE 只用半透明 + 高光，一行 shader 都不跑；


    /**
     * 材质强度：`OFF` = 与旧版逐像素一致（纯不透明）、`SUBTLE` = 仅半透明与高光、无模糊、
     * `STRONG` = 悬浮层使用系统模糊（Android 12+，更耗电）。键 materialLevel。
     */
    var materialLevel by mutableStateOf("SUBTLE")

    /**
     * 减少透明（可读性优先）：开着时所有半透明材质退化为不透明卡片，**覆盖** [materialLevel]。
     * 这是无障碍逃生口，也是"怕看不清"时的开关。键 reduceTransparency。
     */
    var reduceTransparency by mutableStateOf(false)


    var hapticFeedback by mutableStateOf(true)

    /** 供 [com.ceres.ui.data.Haptics] 实时读取（开关一改立刻生效，不需要重建）。 */


    var cloudBackground by mutableStateOf(true)

    /**
     * 动效强度：`FULL` = 完整（入场错峰、呼吸动画）、`REDUCED` = 精简（关掉错峰与呼吸）。
     * 对应系统的 Reduce Motion。键 motionLevel。
     */
    var motionLevel by mutableStateOf("FULL")

    /**
     * 材质不透明度（%），作用于悬浮层 / 粘条 / 卡片底。**档位设上限、滑块只往下调**：
     * 实际 α = min(档位默认 α, glassAlpha/100) —— 所以默认 94 时轻档仍是 94%、强档仍是 86%，
     * 升级过来观感与 1.9 之前逐像素一致；往下拖才会更透。
     *
     * 下限 65% 不是审美，是轴标签 11sp 的可读性下限：浅色悬浮层底色由纯白 (#FFFFFF) 向页面底
     * (#ECEEF1) 合成，α=0.55 时 `pal.axis` 只有 3.00:1（卡在边缘），α=0.65 有 3.05:1，
     * 再往下就破 3:1。键 glassAlpha。
     */
    var glassAlpha by mutableStateOf(94)

    /** 自选/行情页行情刷新间隔（秒）；0 = 只手动刷新。 */
    var quoteRefreshSeconds by mutableStateOf(3)

    /** 个股页（分时/五档）刷新间隔（秒）；0 = 不自动刷新。 */
    var detailRefreshSeconds by mutableStateOf(2)

    /** 榜单/板块刷新间隔（秒）。 */
    var boardRefreshSeconds by mutableStateOf(10)

    /** 是否在启动时预取（暖缓存）：影响首屏等待时间。 */
    var prefetchOnStart by mutableStateOf(true)

    /** R12：量化全市场快照启动预热（独立开关，默认开；关掉则进量化页才扫）。键 quantPreheat。 */
    var quantPreheatOnStart by mutableStateOf(true)

    /** R12：量化评分阈值（0–100，步进 5）：结果列表只显示评分 ≥ 阈值。键 quantScoreThreshold。 */
    var quantScoreThreshold by mutableStateOf(60)

    /**
     * 首次安装的免责声明是否已确认。**不进 reset()** —— 恢复默认设置不该把免责声明重新弹一遍。
     */
    var disclaimerAccepted by mutableStateOf(false)

    /** 图表默认副图指标：MACD / KDJ / RSI / VOL / OBV / DMI / WR / CCI。 */
    var subIndicator by mutableStateOf("MACD")

    /** K 线主图叠加：MA / BOLL / NONE。 */
    var mainOverlay by mutableStateOf("MA")

    // ── 行情（报价展示口径） ────────────────────────────────────────────────

    /** 涨跌停价高亮：涨停红底/跌停绿底，涨幅榜里一眼看出封板。键 limitHighlight。 */
    var limitHighlight by mutableStateOf(true)

    /** 价格保留位数（「整数位对齐」）：2 位=常规，3 位=债券/基金净值需要。键 priceDigits。 */
    var priceDigits by mutableStateOf(2)

    /** 涨跌幅保留位数：1/2。键 pctDigits。 */
    var pctDigits by mutableStateOf(2)

    /** 大数字单位：CN=万/亿（成交额、市值），FULL=全数字。键 numberUnit。 */
    var numberUnit by mutableStateOf("CN")

    // ── 自选列表 ────────────────────────────────────────────────────────

    /** 自选默认排序：MANUAL=手动、PCT=涨幅、PCT_ASC=跌幅、AMOUNT=成交额。键 sortMode。 */
    var sortMode by mutableStateOf("PCT")

    /** 自选行内迷你走势（sparkline）。键 showSparkline。 */
    var showSparkline by mutableStateOf(true)

    /** 自选行显示成交额列。键 showAmountCol。 */
    var showAmountCol by mutableStateOf(true)

    /** 自选行显示换手率列。键 showTurnover。 */
    var showTurnover by mutableStateOf(false)

    /** 列表行高：TIGHT=紧凑、NORMAL=标准、LOOSE=宽松（与全局 compact 叠加）。键 rowDensity。 */
    var rowDensity by mutableStateOf("NORMAL")

    // ── 图表 ───────────────────────────────────────────────────────────

    /** 网格线透明度（0=关闭、0.10=淡、0.20=标准）。键 chartGridAlpha。 */
    var chartGridAlpha by mutableStateOf(0.10f)

    /** 蜡烛样式：SOLID=红涨绿跌实心、HOLLOW=空心、LINE=收盘线。键 candleStyle。 */
    var candleStyle by mutableStateOf("SOLID")

    /** 个股页默认周期：取 ChartPeriod 枚举名（MINUTE/FIVE_DAY/DAY/WEEK/MONTH/MIN60/MIN30）。键 defaultPeriod。 */
    var defaultPeriod by mutableStateOf("MINUTE")


    var showTd by mutableStateOf(true)

    /** 十字光标（长按/拖动显示十字线）。键 crosshair。 */
    var crosshair by mutableStateOf(true)

    /** 每次「加载更多」拉的 K 线根数：30/60/120。键 klinePageSize。 */
    var klinePageSize by mutableStateOf(60)

    // ── 刷新与网络 ────────────────────────────────────────────────────────

    /** 手动刷新按钮位置：TOP=顶栏、FAB=悬浮、OFF=关闭（只留下一键刷新）。键 manualRefresh。 */
    var manualRefresh by mutableStateOf("TOP")

    /** 单请求超时秒数：3/5/10。键 timeoutSec。 */
    var timeoutSec by mutableStateOf(5)

    /** 失败重试次数：0/1/2。键 retryCount。 */
    var retryCount by mutableStateOf(1)


    var parallelLimit by mutableStateOf(4)

    /** 仅 Wi-Fi 下做大流量请求（全市场筛选、批量 K 线）。键 wifiOnlyHeavy。 */
    var wifiOnlyHeavy by mutableStateOf(false)

    // ── 市场模式 ────────────────────────────────────────────────────────

    /**
     * 当前市场：CN=A 股、HK=港股、US=美股、FUT=期货。
     * 存字符串而不是枚举，是因为 data 层的 `MarketMode` 由 perf 落，UI 只认这四个代号；
     * Lead 之后统一成枚举时，这里改 getter 即可，键名不变（marketMode）。
     */
    var marketMode by mutableStateOf("CN")

    // ── 字体 ───────────────────────────────────────────────────────────


    var fontWeight by mutableStateOf("REGULAR")

    /** 数字列强制等宽（tabular figures）——K 线轴、列表价格跳数时不会左右抖。键 tabularDigits。 */
    var tabularDigits by mutableStateOf(true)

    // ── 主题（派生逻辑在 designscout 的 DesignTokens；这里只存原始档位） ──────────
    //
    // 三个键都是「0..100 的档位 + 一个 ARGB」，不存算好的颜色：明暗/对比度要让 DesignTokens
    // 统一套到整张色板上，UI 自己算一套会跟它漂移。

    /** 明暗偏移：0=更暗、50=设计稿原样、100=更亮。键 themeBrightness。 */
    var themeBrightness by mutableStateOf(50)

    /** 对比度：0=柔和、50=标准、100=强烈。键 themeContrast。 */
    var themeContrast by mutableStateOf(50)


    var seedColor by mutableStateOf(0xFF1D5FBF)

    // ── 后台保温巡检（HybridRepository.startPatrol） ────────────────────────


    var prefetchPatrolEnabled by mutableStateOf(true)


    var prefetchPatrolSeconds by mutableStateOf(15)

    /**
     * 本地数据库（K 线离线库）的建库档位：1 = 轻档 1 年（全 A ≈35.8MB），5 = 标准档 5 年（≈183MB）。
     *
     * 为什么要记住它而不是每次重问：建库要跑十几分钟，中途取消、下次进来想接着建，
     * 档位一变就等于换了数据集（`bars-day-1` vs `bars-day-5`），续传判据（`BarsFreshness`）全废。
     * 键 localDbYears。
     */
    var localDbYears by mutableStateOf(1)

    // ── 数据源凭据与调度（1.9.8） ────────────────────────────────────────────

    /**
     * tushare 访问令牌。**和 webdav*、analysisLlmApiKey 同处理**：
     * 有意不在 [prefSpecs]（→ 不进备份 JSON）、[reset] 也不清它（清空走 tushare 二级页的二次确认），
     * 日志只打印尾 4 位。键 tushareToken。
     */
    var tushareToken by mutableStateOf("")


    var tushareCaps by mutableStateOf("")

    /**
     * 上次体检时间（epoch millis，0 = 从未体检）。用来在页面上写「12 小时前检查」。
     * 与 [tushareCaps] 同生命周期，同样不进备份。
     */
    var tushareCheckedAt by mutableStateOf(0L)

    /**
     * 同花顺官方 API（fuyao.aicubes.cn）的 `X-api-key`。**与 [tushareToken] 完全同一套规矩**：
     * 不进备份、`reset()` 不清（清空走二级页的二次确认）、日志只留尾 4 位。
     */
    var hithinkApiKey by mutableStateOf("")

    /**
     * Key 源槽位（`key.<sourceId>[.<field>]`）的落盘值。
     *
     * 为什么不给每个源开一个 `var xxxApiKey`：源会一直加（今天 5 条，明天 10 条），
     * 每加一条就要改四处字段/绑定/导出/重置；这里一张表 + 一个 map 就够，
     * `PrefSpecs.keyedSourceKeys` 决定"有哪些槽位"，缺绑定会在 init 里 `require` 崩。
     * 读写的唯一入口是 `com.ceres.data.keys.KeyStore`（在 init 里 bind 过去）。
     */
    var keyedValues by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** KeyStore 写回（只给数据层用；UI 走 KeyedSourceHost 的 save）。 */
    fun putKeyedValue(key: String, value: String) {
        keyedValues = keyedValues + (key to value)
        // 这条路径不经过 Binding（KeyStore 直接调 writer），所以必须自己触发落盘
        autoSave()
    }

    /** 上次体检出来的能力（CSV：`snapshot:USABLE,kline:DENIED`）。派生缓存，同样不进备份。 */
    var hithinkCaps by mutableStateOf("")

    /** 上次体检时间（epoch millis，0 = 从未体检）。 */
    var hithinkCheckedAt by mutableStateOf(0L)


    var keyedCheckLog by mutableStateOf("")


    var enabledOverrides by mutableStateOf("")


    var disabledSources by mutableStateOf("")

    // ── WebDAV（不参与备份导出：密码不该跟着 JSON 到处跑） ───────────────────

    /** WebDAV 服务器根地址（如 https://dav.example.com/remote.php/dav/files/me）。键 webdavUrl。 */
    var webdavUrl by mutableStateOf("")


    var webdavUser by mutableStateOf("")

    /**
     * WebDAV 密码。**AES-256-GCM 密文落盘**（`secretKeys` → `KeyCrypto.seal`，磁盘存 `enc:v1:` 前缀；
     * 未引 androidx.security，1.6 轮的取舍），只在内存里是明文。备份 JSON 里**不含**它。
     */
    var webdavPassword by mutableStateOf("")

    /** 远端目录（相对服根，如 `ceres/`）。键 webdavPath。 */
    var webdavPath by mutableStateOf("ceres/")

    // ── 支撑阻力（三项目：结构分析。口径按 refs/SR 的真实超参，不是拍脑袋） ──────
    //
    // 小数一律存整数放大 10 / 100 倍（8 = 0.8×ATR，25 = 0.25×ATR），消费方自己去掉倍数。
    // 容差用 ATR 倍数而不是百分比：10 元票和 300 元票的百分比容差差一个数量级，ATR 自适应。

    /** 总开关：关掉时不发结构分析请求、个股页也不画线。键 srEnabled。 */
    var srEnabled by mutableStateOf(true)

    /** 聚类容差，**ATR 倍数 ×10**（8 = 0.8×ATR）。原项目 merge_atr=0.8。键 srTolerance。 */
    var srTolerance by mutableStateOf(8)

    /** 箱宽，**ATR 倍数 ×100**（25 = 0.25×ATR）。原项目 bin_atr=0.25。键 srBinWidth。 */
    var srBinWidth by mutableStateOf(25)

    /** 最小触碰次数。原项目 min_touch_events=2。键 srMinTouches。 */
    var srMinTouches by mutableStateOf(2)

    /**
     * 衰减半衰期（根）：0=等权不衰减，60 / 120 根。
     * 原项目 half_life=60，权重 exp(-ln2 * age / halfLife)。键 srHalfLife。
     */
    var srHalfLife by mutableStateOf(60)

    /** 每侧显示条数（共 2×N 条）。原项目 fill_quota_per_side=3。键 srLevels。 */
    var srLevels by mutableStateOf(3)

    /** 成交量加权：关掉改按停留时间计权。原项目 VOLUME_WEIGHTED=True。键 srVolumeWeighted。 */
    var srVolumeWeighted by mutableStateOf(true)

    // ── 因子（三项目：多因子打分） ────────────────────────────────────────────

    /** 总开关：关掉时不跑打分、因子榜置灰。键 factorEnabled。 */
    var factorEnabled by mutableStateOf(true)

    /**
     * 启用的因子集，逗号分隔：TREND/REVERSAL/VOLATILITY/VOLUME（对应 AlphaMaster 的
     * trend/reversal/volatility/volume 四组，quant 的 FactorLab 按组开关）。
     * 键 factorSets。load() 会剔除不认识的代号。
     */
    var factorSets by mutableStateOf("TREND,REVERSAL,VOLATILITY,VOLUME")

    /** 因子回看窗口（K 线根数，日线即交易日）：20/60/120/250。键 factorWindow。 */
    var factorWindow by mutableStateOf(60)

    /** 因子榜排序口径：SCORE=综合评分、STRENGTH=单因子强度、PCT=涨幅。键 factorRank。 */
    var factorRank by mutableStateOf("SCORE")

    /** 显示弱因子（|IC| 低于阈值的也列出来）。键 showWeakFactors。 */
    var showWeakFactors by mutableStateOf(false)

    /** 弱因子阈值（%）：贡献度低于它的算弱因子，10~40。键 factorWeakPct。 */
    var factorWeakPct by mutableStateOf(20)

    /** IC 门限，**×100**（2 = 0.02）：|IC| 低于它的因子不进榜。原项目 IC_GATE_THRESH=0.01。键 factorIcGate。 */
    var factorIcGate by mutableStateOf(2)



    /** 总开关。键 paEnabled。 */
    var paEnabled by mutableStateOf(true)

    /** 多空结构灵敏度：1=低、2=中、3=高，对应投票阈值 ±4 / ±3 / ±2。键 paSensitivity。 */
    var paSensitivity by mutableStateOf(2)

    /**
     * 放量阈值，**×10**（15 = 1.5× 近 20 根均量）。
     * 原项目的"量价一致性"不是百分位，而是放量/缩量倍数，所以这里给倍数而不是百分比。键 paVolumeSurge。
     */
    var paVolumeSurge by mutableStateOf(15)

    /** 缩量阈值，**×10**（7 = 0.7× 近 20 根均量）。键 paVolumeShrink。 */
    var paVolumeShrink by mutableStateOf(7)

    /** 是否在个股页显示风险提示（结构破坏、放量滞涨）。键 paRiskHint。 */
    var paRiskHint by mutableStateOf(true)

    /** 结构窗口（根）：20/40/60。原项目 RECENT_STRUCT_BARS=40。键 paStructWindow。 */
    var paStructWindow by mutableStateOf(40)

    /**
     * 实验：批量计算走多线程并行引擎（`ComputePipeline.enabled`）。
     *
     * 默认**开**：这就是引擎本来的行为；关掉后所有批量计算退回调用线程串行 ——
     * 省电、可预测、不占其他任务的线程，但 3000 只批量打分 46ms → 122ms、指标包 65ms → 185ms。
     * （`ComputePipeline` 内部还有自己的小样本阈值：<2 项或整体 <0.2ms 一律串行，跟这个开关无关。）
     */
    var parallelCompute by mutableStateOf(true)


    var gpuCompute by mutableStateOf(false)

    // ── AI 分析团队（8.0）：契约见 ui/analysis/AnalysisModels.kt ─────────────────
    //
    // 默认值一律按「开箱即用」定：不勾消息面（要多拉一次资讯）、不开 LLM（不联网不烧 token），


    /** 默认分析范围，落 [com.ceres.ui.analysis.AnalysisScope.name]。键 analysisScope。 */
    var analysisScope by mutableStateOf("STOCK")

    /** 默认分析深度，落 [com.ceres.ui.analysis.AnalysisDepth.name]（快速/标准/深度 = 辩论 1/2/3 轮）。键 analysisDepth。 */
    var analysisDepth by mutableStateOf("STANDARD")

    /** 分析师开关：技术面。键 analysisWithTechnical。 */
    var analysisWithTechnical by mutableStateOf(true)

    /** 分析师开关：资金面。键 analysisWithCapital。 */
    var analysisWithCapital by mutableStateOf(true)

    /** 分析师开关：情绪面。键 analysisWithSentiment。 */
    var analysisWithSentiment by mutableStateOf(true)

    /** 分析师开关：基本面。键 analysisWithFundamental。 */
    var analysisWithFundamental by mutableStateOf(true)

    /**
     * 分析师开关：消息面。**默认关** —— 要额外拉一次资讯接口，比其余四位慢一个量级。
     * 键 analysisWithNews。
     */
    var analysisWithNews by mutableStateOf(false)

    /** 结合当日市场情绪（指数涨跌、涨跌家数、涨停数进环境段）。键 analysisWithMarketContext。 */
    var analysisWithMarketContext by mutableStateOf(true)

    /** 一次最多分析几只（自选/板块批量分析上限）：1..30。键 analysisMaxTargets。 */
    var analysisMaxTargets by mutableStateOf(12)


    var analysisUseLlm by mutableStateOf(true)

    /**
     * 大模型来源：`FREE`=内置免费模型（免 Key，目录自动更新）；`CUSTOM`=下面的端点/模型/密钥三格。
     * 键 analysisLlmSource。
     */
    var analysisLlmSource by mutableStateOf("FREE")

    /** 大模型端点（OpenAI 兼容的 chat/completions 完整 URL；仅 CUSTOM 来源用）。空=不联网。键 analysisLlmEndpoint。 */
    var analysisLlmEndpoint by mutableStateOf("")

    /** 大模型模型名（如 gpt-4o-mini）。空=用端点默认。键 analysisLlmModel。 */
    var analysisLlmModel by mutableStateOf("")


    var analysisLlmApiKey by mutableStateOf("")

    /** 本地保留最近 N 次分析结果：0=不保留、5/10/20。键 analysisKeepHistory。 */
    var analysisKeepHistory by mutableStateOf(10)

    /** 磁盘缓存配额（字节），默认 1 GiB。 */
    var cacheQuotaBytes by mutableStateOf(1L shl 30)


    var cacheQuotaAuto by mutableStateOf(true)

    var store: PrefsStore? = null

    private var loaded = false

    // ---- 密度快捷值：屏幕里用这些而不是写死 dp ----

    @Composable
    fun rowPadding(): PaddingValues = if (compact) PaddingValues(horizontal = 14.dp, vertical = 6.dp)
    else PaddingValues(horizontal = 16.dp, vertical = 10.dp)

    val blockGap
        get() = if (compact) 14.dp else 20.dp

    val cardPadding
        get() = if (compact) 12.dp else 16.dp

    // ── 键 ↔ 字段绑定（P0-4）────────────────────────────────────────────────
    //
    // 每个键在这里只占一行：getter + setter。类型 / 默认值 / 夹取范围 / 是否进备份 / 所属分组
    // 全在 `PrefSpecs.all` 那张表里，`load()` / `save()` / `reset()` / `prefSpecs` 都遍历本表生成。
    // 所以"加了字段忘了写 save"从结构上不再可能（已经咬过两次：巡检两键漏 save、reset 拨回市场）；
    // 表里有一条而这里没绑定，类初始化就 require 崩掉，不会静默丢设置。

    private class Binding(
        val spec: PrefMeta,
        val get: () -> String,
        val set: (String) -> Boolean,
    ) {
        /** 凭据类键：落盘密文、内存明文（见 `com.ceres.ui.data.KeyCrypto`）。 */
        val secret: Boolean = PrefSpecs.isSecret(spec.key)

        fun load(s: PrefsStore) {
            val raw = when (spec.kind) {
                PrefKind.BOOL -> s.getBool(spec.key, spec.default as Boolean).toString()
                PrefKind.INT -> s.getInt(spec.key, spec.default as Int).toString()
                PrefKind.FLOAT -> s.getFloat(spec.key, spec.default as Float).toString()
                PrefKind.STRING, PrefKind.ENUM -> s.getString(spec.key, spec.default as String)
            }
            // 凭据：磁盘上是 `enc:v1:…`，这里解成明文交给内存；老版本的明文原样吃下，
            // 迁移由 `load()` 末尾统一回写（不在这里写盘 —— 装载期间不允许落盘）。
            if (!secret) {
                // 旧版把 `darkTheme` 写成布尔（`true`/`false`），现在是 ENUM（SYSTEM/LIGHT/DARK）。
                // 这里做一次性迁移：否则 `en()` 会因为 "true" 不在 options 里而返回 false，

                val v = if (spec.kind == PrefKind.ENUM && spec.key == "darkTheme") {
                    when (raw.trim().lowercase()) {
                        "true", "1" -> "DARK"
                        "false", "0" -> "LIGHT"
                        else -> raw
                    }
                } else raw
                set(v)
                if (v != raw) migratedKeys.add(spec.key)
            } else {
                val plain = com.ceres.ui.data.KeyCrypto.open(raw, spec.key)

                // 记下来让 save() 别把磁盘上的密文覆盖成空。
                if (plain.isEmpty() && raw.isNotEmpty() && com.ceres.ui.data.KeyCrypto.isSealed(raw)) {
                    unreadableSecrets.add(spec.key)

                    // 以前这里完全静默：Key 全空、磁盘密文保住了、`load()` 有 loaded 守卫不再重试，

                    if (com.ceres.ui.data.KeyCipherRegistry.host == null) {
                        com.ceres.data.diag.RuntimeLog.warn(
                            "prefs",
                            "解密宿主未就绪就装载了凭据（${spec.key}）：本次保留密文不解，" +
                                "请确认在 Application.onCreate 里、DisplayPrefs.load() 之前 install(KeyCipher)",
                        )
                    }
                }
                set(plain)
            }
        }

        fun save(s: PrefsStore) {
            when (spec.kind) {
                PrefKind.BOOL -> s.putBool(spec.key, get() == "true")
                PrefKind.INT -> get().toIntOrNull()?.let { s.putInt(spec.key, it) }
                PrefKind.FLOAT -> FastDouble.parseFloat(get())?.let { s.putFloat(spec.key, it) }
                PrefKind.STRING, PrefKind.ENUM -> when {
                    !secret -> s.putString(spec.key, get())

                    get().isEmpty() && spec.key in unreadableSecrets -> Unit
                    // 磁盘上已经是"同一个明文的密文"就不重写：GCM 每次 IV 随机，无脑重写会让
                    // 每次改设置（甚至拖一下滑杆）都把 17 个凭据槽位的密文换个样，白写盘、白耗电。
                    com.ceres.ui.data.KeyCrypto.isSealed(s.getString(spec.key, "")) &&
                        com.ceres.ui.data.KeyCrypto.open(s.getString(spec.key, ""), spec.key) == get() -> Unit
                    else -> {
                        unreadableSecrets.remove(spec.key)

                        s.putString(spec.key, com.ceres.ui.data.KeyCrypto.seal(get()))
                    }
                }
            }
        }

        /** `reset()` 用：写回表里的默认值（默认值的"落盘形态"，例如 seedColor 是 `#1D5FBF`）。 */
        fun reset() {
            set(defaultText(spec))
        }
    }

    private fun defaultText(spec: PrefMeta): String = when (spec.kind) {
        PrefKind.BOOL -> (spec.default as Boolean).toString()
        PrefKind.INT -> (spec.default as Int).toString()
        PrefKind.FLOAT -> (spec.default as Float).toString()
        PrefKind.STRING, PrefKind.ENUM -> spec.default as String
    }

    private fun bind(key: String, kind: PrefKind, get: () -> String, set: (String) -> Boolean): Binding {
        val spec = requireNotNull(PrefSpecs.byKey(key)) {
            "PrefSpecs 表里没有 $key —— 键表与绑定必须双向一致（新增设置项先加表）"
        }
        require(spec.kind == kind) { "PrefSpecs 里 $key 声明为 ${spec.kind}，绑定却按 $kind 处理" }
        // 所有 setter 都过这一层自动落盘：新增设置项/新增入口都不可能漏写盘（详见 [autoSave]）
        return Binding(spec, get) { v ->
            val ok = set(v)
            if (ok) autoSave()
            ok
        }
    }

    private fun bBool(key: String, get: () -> Boolean, set: (Boolean) -> Unit): Binding =
        bind(key, PrefKind.BOOL, { get().toString() }) { v ->
            when (v.lowercase()) {
                "true", "1" -> {
                    set(true)
                    true
                }
                "false", "0" -> {
                    set(false)
                    true
                }
                else -> false
            }
        }

    private fun bInt(key: String, get: () -> Int, set: (Int) -> Unit): Binding =
        bind(key, PrefKind.INT, { get().toString() }) { v ->
            val n = v.trim().toIntOrNull()
            if (n == null) {
                false
            } else {
                val spec = PrefSpecs.byKey(key)!!
                val lo = (spec.min as? Number)?.toInt()
                val hi = (spec.max as? Number)?.toInt()
                set(if (lo != null && hi != null) n.coerceIn(lo, hi) else n)
                true
            }
        }

    private fun bFloat(key: String, get: () -> Float, set: (Float) -> Unit): Binding =
        bind(key, PrefKind.FLOAT, { get().toString() }) { v ->
            val n = FastDouble.parseFloat(v.trim())
            if (n == null) {
                false
            } else {
                val spec = PrefSpecs.byKey(key)!!
                val lo = (spec.min as? Number)?.toFloat()
                val hi = (spec.max as? Number)?.toFloat()
                set(if (lo != null && hi != null) n.coerceIn(lo, hi) else n)
                true
            }
        }

    private fun bStr(key: String, get: () -> String, set: (String) -> Unit): Binding =
        bind(key, PrefKind.STRING, { get() }) { v ->
            set(v)
            true
        }

    /** 白名单型字符串（材质 / 动效强度）：大写归一后只认表里的 `options`。 */
    private fun en(key: String, get: () -> String, set: (String) -> Unit): Binding =
        bind(key, PrefKind.ENUM, { get() }) { v ->
            val n = v.trim().uppercase()
            if (n in (PrefSpecs.byKey(key)?.options.orEmpty())) {
                set(n)
                true
            } else {
                false
            }
        }

    private val bindings: List<Binding> = listOf(
        bFloat("uiScale", { uiScale }) { uiScale = it },
        bFloat("fontScale", { fontScale }) { fontScale = it },
        bBool("compact", { compact }) { compact = it },
        en("darkTheme", { darkMode }) { darkMode = it },
        bBool("upIsRed", { upIsRed }) { upIsRed = it },
        bInt("quoteRefresh", { quoteRefreshSeconds }) { quoteRefreshSeconds = it },
        bInt("detailRefresh", { detailRefreshSeconds }) { detailRefreshSeconds = it },
        bInt("boardRefresh", { boardRefreshSeconds }) { boardRefreshSeconds = it },
        bBool("prefetch", { prefetchOnStart }) { prefetchOnStart = it },
        bBool("quantPreheat", { quantPreheatOnStart }) { quantPreheatOnStart = it },
        bInt("quantScoreThreshold", { quantScoreThreshold }) { quantScoreThreshold = it },
        bBool("prefetchPatrolEnabled", { prefetchPatrolEnabled }) { prefetchPatrolEnabled = it },
        bInt("prefetchPatrolSeconds", { prefetchPatrolSeconds }) { prefetchPatrolSeconds = it },
        bStr("disabledSources", { disabledSources }) { disabledSources = it },
        bStr("enabledOverrides", { enabledOverrides }) { enabledOverrides = it },
        bBool("disclaimerAccepted", { disclaimerAccepted }) { disclaimerAccepted = it },
        en("subIndicator", { subIndicator }) { subIndicator = it },
        en("mainOverlay", { mainOverlay }) { mainOverlay = it },
        bBool("limitHighlight", { limitHighlight }) { limitHighlight = it },
        bInt("priceDigits", { priceDigits }) { priceDigits = it },
        bInt("pctDigits", { pctDigits }) { pctDigits = it },
        en("numberUnit", { numberUnit }) { numberUnit = it },
        en("sortMode", { sortMode }) { sortMode = it },
        bBool("showSparkline", { showSparkline }) { showSparkline = it },
        bBool("showAmountCol", { showAmountCol }) { showAmountCol = it },
        bBool("showTurnover", { showTurnover }) { showTurnover = it },
        en("rowDensity", { rowDensity }) { rowDensity = it },
        bFloat("chartGridAlpha", { chartGridAlpha }) { chartGridAlpha = it },
        en("candleStyle", { candleStyle }) { candleStyle = it },
        en("defaultPeriod", { defaultPeriod }) { defaultPeriod = it },
        bBool("showTd", { showTd }) { showTd = it },
        bBool("crosshair", { crosshair }) { crosshair = it },
        bInt("klinePageSize", { klinePageSize }) { klinePageSize = it },
        en("manualRefresh", { manualRefresh }) { manualRefresh = it },
        bInt("timeoutSec", { timeoutSec }) { timeoutSec = it },
        bInt("retryCount", { retryCount }) { retryCount = it },
        bInt("parallelLimit", { parallelLimit }) { parallelLimit = it },
        bBool("wifiOnlyHeavy", { wifiOnlyHeavy }) { wifiOnlyHeavy = it },
        en("marketMode", { marketMode }) { marketMode = it },
        // 老配置里的 "MEDIUM"（已删除的重复档）必须迁到 REGULAR，否则界面上会出现一个不存在的档位、
        // 且 SegmentedRow 四选一里没有它 → 一个都不高亮。迁移放在读取处，一次性、不写盘也安全。
        bind("fontWeight", PrefKind.STRING, { fontWeight }) { v ->
            // 白名单外的值返回 false（导入备份会把它列进"被拒的键"），不再静默塌成 REGULAR：

            when (v.trim().uppercase()) {
                "MEDIUM" -> {
                    // 已删除的重复档，一次性平移到常规；这是**迁移**，不是不可接受的输入。
                    fontWeight = "REGULAR"
                    true
                }
                "LIGHT", "REGULAR", "BOLD" -> {
                    fontWeight = v.trim().uppercase()
                    true
                }
                else -> false
            }
        },
        bBool("tabularDigits", { tabularDigits }) { tabularDigits = it },
        bInt("themeBrightness", { themeBrightness }) { themeBrightness = it },
        bInt("themeContrast", { themeContrast }) { themeContrast = it },
        bBool("srEnabled", { srEnabled }) { srEnabled = it },
        bInt("srTolerance", { srTolerance }) { srTolerance = it },
        bInt("srBinWidth", { srBinWidth }) { srBinWidth = it },
        bInt("srMinTouches", { srMinTouches }) { srMinTouches = it },
        bInt("srHalfLife", { srHalfLife }) { srHalfLife = it },
        bInt("srLevels", { srLevels }) { srLevels = it },
        bBool("srVolumeWeighted", { srVolumeWeighted }) { srVolumeWeighted = it },
        bBool("factorEnabled", { factorEnabled }) { factorEnabled = it },
        bind("factorSets", PrefKind.STRING, { factorSets }) { v ->
            // 只认白名单里的四个因子集代号；全被过滤掉就回落到全开，免得界面上一个勾都没有。
            val sets = v.split(',').map { it.trim().uppercase() }.filter { it in FactorIds }
            factorSets = sets.joinToString(",").ifEmpty { "TREND,REVERSAL,VOLATILITY,VOLUME" }
            true
        },
        bInt("factorWindow", { factorWindow }) { factorWindow = it },
        en("factorRank", { factorRank }) { factorRank = it },
        bBool("showWeakFactors", { showWeakFactors }) { showWeakFactors = it },
        bInt("factorWeakPct", { factorWeakPct }) { factorWeakPct = it },
        bInt("factorIcGate", { factorIcGate }) { factorIcGate = it },
        bBool("paEnabled", { paEnabled }) { paEnabled = it },
        bInt("paSensitivity", { paSensitivity }) { paSensitivity = it },
        bInt("paVolumeSurge", { paVolumeSurge }) { paVolumeSurge = it },
        bInt("paVolumeShrink", { paVolumeShrink }) { paVolumeShrink = it },
        bBool("paRiskHint", { paRiskHint }) { paRiskHint = it },
        bInt("paStructWindow", { paStructWindow }) { paStructWindow = it },
        bBool("reduceTransparency", { reduceTransparency }) { reduceTransparency = it },
        bBool("hapticFeedback", { hapticFeedback }) { hapticFeedback = it },
        bBool("cloudBackground", { cloudBackground }) { cloudBackground = it },
        bInt("glassAlpha", { glassAlpha }) { glassAlpha = it },
        en("analysisScope", { analysisScope }) { analysisScope = it },
        en("analysisDepth", { analysisDepth }) { analysisDepth = it },
        bBool("analysisWithTechnical", { analysisWithTechnical }) { analysisWithTechnical = it },
        bBool("analysisWithCapital", { analysisWithCapital }) { analysisWithCapital = it },
        bBool("analysisWithSentiment", { analysisWithSentiment }) { analysisWithSentiment = it },
        bBool("analysisWithFundamental", { analysisWithFundamental }) { analysisWithFundamental = it },
        bBool("analysisWithNews", { analysisWithNews }) { analysisWithNews = it },
        bBool("analysisWithMarketContext", { analysisWithMarketContext }) { analysisWithMarketContext = it },
        bInt("analysisMaxTargets", { analysisMaxTargets }) { analysisMaxTargets = it },
        bBool("analysisUseLlm", { analysisUseLlm }) { analysisUseLlm = it },
        en("analysisLlmSource", { analysisLlmSource }) { analysisLlmSource = it },
        bStr("analysisLlmEndpoint", { analysisLlmEndpoint }) { analysisLlmEndpoint = it },
        bStr("analysisLlmModel", { analysisLlmModel }) { analysisLlmModel = it },
        bInt("analysisKeepHistory", { analysisKeepHistory }) { analysisKeepHistory = it },
        bInt("cacheQuotaMb", { (cacheQuotaBytes shr 20).toInt() }) { cacheQuotaBytes = it.toLong() shl 20 },
        bBool("cacheQuotaAuto", { cacheQuotaAuto }) { cacheQuotaAuto = it },
        // 1 年 / 5 年两个数据集，2/3/4 没有对应文件：拒收而不是塌回 1（同上，别制造"导入成功"的假象）。
        bind("localDbYears", PrefKind.INT, { localDbYears.toString() }) { v ->
            when (v.toIntOrNull()) {
                1 -> { localDbYears = 1; true }
                5 -> { localDbYears = 5; true }
                else -> false
            }
        },
        bBool("gpuCompute", { gpuCompute }) {
            gpuCompute = it
        },
        bBool("parallelCompute", { parallelCompute }) {
            parallelCompute = it
            syncComputePipeline()
        },
        bind("seedColor", PrefKind.STRING, { hex(seedColor) }) { v ->
            val parsed = parseHexColor(v)
            // 备份可能来自旧版本/手改过的 JSON：红绿种子一律拒收，让导入报"这些键被拒绝"。
            when {
                parsed == null -> false
                seedConflictsUpDown(parsed) -> false
                else -> {
                    seedColor = parsed
                    true
                }
            }
        },
        en("materialLevel", { materialLevel }) { materialLevel = it },
        en("motionLevel", { motionLevel }) { motionLevel = it },
        // —— 以下 8 个键 inBackup=false（凭据 / 派生缓存）：照样被 save/load/reset 管着，
        //    只是不进备份 JSON、不进 WebDAV；tushareToken 与 webdav 密码在诊断日志里也脱敏。
        bStr("keyedCheckLog", { keyedCheckLog }) { keyedCheckLog = it },
        bStr("hithinkApiKey", { hithinkApiKey }) { hithinkApiKey = it },
        bStr("hithinkCaps", { hithinkCaps }) { hithinkCaps = it },
        bind("hithinkCheckedAt", PrefKind.STRING, { hithinkCheckedAt.toString() }) { v ->
            val n = v.trim().toLongOrNull()
            if (n == null) {
                false
            } else {
                hithinkCheckedAt = n
                true
            }
        },
        bStr("tushareToken", { tushareToken }) { tushareToken = it },
        bStr("tushareCaps", { tushareCaps }) { tushareCaps = it },
        bind("tushareCheckedAt", PrefKind.STRING, { tushareCheckedAt.toString() }) { v ->
            // PrefsStore 没有 putLong（不必为它扩接口）：时间戳按字符串存，读出来自己转
            val n = v.trim().toLongOrNull()
            if (n == null) {
                false
            } else {
                tushareCheckedAt = n
                true
            }
        },
        bStr("analysisLlmApiKey", { analysisLlmApiKey }) { analysisLlmApiKey = it },
        bStr("webdavUrl", { webdavUrl }) { webdavUrl = it },
        bStr("webdavUser", { webdavUser }) { webdavUser = it },
        bStr("webdavPassword", { webdavPassword }) { webdavPassword = it },
        bStr("webdavPath", { webdavPath }) { webdavPath = it },
    )

    /** Key 源槽位的绑定（表驱动；新增源不需要改这个文件） */
    private val keyedBindings: List<Binding> = PrefSpecs.keyedSourceKeys.let { keys ->
        if (keys.isEmpty()) emptyList()
        else keys.map { k -> bStr(k, { keyedValues[k].orEmpty() }) { v -> putKeyedValue(k, v) } }
    }

    private val bindingByKey: Map<String, Binding> = bindings.associateBy { it.spec.key } + keyedBindings.associateBy { it.spec.key }

    /**
     * 是否处于「批量装载」阶段：装载期间不自动落盘（否则启动时会写一百多次），
     * 也不在对象还没构造完时调 [save]（`bindings` 尚未赋值）。
     */
    @Volatile
    private var loading = false

    /** 对象是否已构造完成。[save] 在构造完成前一律空转。 */
    @Volatile
    private var ready = false


    private fun autoSave() {
        if (!ready || loading) return
        save()
    }

    init {
        // 双向一致：表里有、绑定没有 → 直接崩（宁可启动崩，也不要"设置点了不生效"）。
        val missing = PrefSpecs.all.map { it.key }.filter { it !in bindingByKey }
        // Key 源的读写入口在这里接上数据层：`KeyStore` 不依赖 ui（arch-check 有这条），
        // 只能由我们主动注入。没有这一行，设置页填的 Key 数据层读不到（表现为"填了还是不能用"）。
        com.ceres.data.keys.KeyStore.bind(
            read = { slot ->
                keyedValues[slot]?.takeIf { it.isNotEmpty() } ?: legacyCredential(slot)
            },
            write = { slot, v -> putKeyedValue(slot, v) },
        )
        require(missing.isEmpty()) { "PrefSpecs 表里有键但没有绑定：$missing" }
        ready = true
    }


    private fun legacyCredential(slot: String): String? = when (slot) {
        "key.hithink" -> hithinkApiKey.takeIf { it.isNotEmpty() }
        "key.tushare" -> tushareToken.takeIf { it.isNotEmpty() }
        else -> null
    }


    fun reloadSecretsIfUnreadable(): Int {
        val s = store ?: return 0
        if (com.ceres.ui.data.KeyCipherRegistry.host == null) return 0
        val pending = unreadableSecrets.toList().filter { it.isNotEmpty() }
        if (pending.isEmpty()) return 0
        var healed = 0
        loading = true
        (bindings + keyedBindings).forEach { b ->
            if (b.spec.key !in pending) return@forEach
            b.load(s)
            val now = b.get()
            if (now.isNotEmpty()) {
                unreadableSecrets.remove(b.spec.key)
                healed++
            }
        }
        loading = false
        if (healed > 0) {
            com.ceres.data.diag.RuntimeLog.event(
                kind = com.ceres.data.diag.RuntimeLog.Kind.LOCAL,
                api = "prefs",
                detail = "凭据补救：装载时缺解密宿主，装好后重新解出 $healed 条（磁盘密文本来就完好）",
                ms = 0,
            )
        }
        return healed
    }

    fun load() {
        if (loaded) return
        loaded = true
        val s = store ?: return
        // 装载期间不自动落盘：否则 100+ 个键会在启动时各写一次盘
        loading = true
        bindings.forEach { it.load(s) }
        // Key 源槽位（`key.<id>`）必须一起读：它们不在 `bindings` 里（凭据单独一张表驱动），
        // 漏了这一行 Key 就只在内存里活着，重启后设置页显示已配置、数据层却说"未配置"。
        keyedBindings.forEach { it.load(s) }
        loading = false
        migrateSecrets(s)
        // 形态被改写的键（目前只有 darkTheme 的 bool→enum）在这里补写一次：
        // 迁移本身是幂等的（迁完磁盘已是 DARK/LIGHT，下次读到不再命中那个 when），
        // 但不写盘的话"磁盘上到底是什么"就一直说不清，回滚检查也没法复现。
        migratedKeys.forEach { k -> bindings.firstOrNull { it.spec.key == k }?.save(s) }
        migratedKeys.clear()
        syncComputePipeline()
    }

    /**
     * 一次性迁移：把老版本落在磁盘上的**明文**凭据加密回写。
     *
     * 幂等：第二趟读到的已经是 `enc:v1:`，`isSealed` 直接跳过，不会每次启动都重写一遍密文
     * （GCM 的 IV 是随机的，重复写会让磁盘值每次都变，视觉上像"设置一直在变"，还会把
     * 备份/对比工具的 diff 搅乱）。
     */
    private fun migrateSecrets(s: PrefsStore) {
        fun one(b: Binding) {
            if (!b.secret) return
            val plain = b.get()
            if (plain.isEmpty()) return
            val raw = s.getString(b.spec.key, "")
            if (com.ceres.ui.data.KeyCrypto.isSealed(raw)) return
            s.putString(b.spec.key, com.ceres.ui.data.KeyCrypto.seal(plain))
        }
        bindings.forEach(::one)
        keyedBindings.forEach(::one)
    }

    fun save() {
        val s = store ?: return
        bindings.forEach { it.save(s) }

        keyedBindings.forEach { it.save(s) }
    }

    /**
     * 量化评分阈值：**拖动期间只改内存，不写盘**。
     *
     * 为什么单独开一个入口：这个值由量化单页的滑杆驱动，`onValueChange` 每帧都会触发一次；
     * 若在那里直接给公开变量赋值就**绕过了 Binding 的 `autoSave()`**（裸 `mutableStateOf` 赋值不落盘），
     * 于是"拖完阈值杀进程，重启又回 60"（接线审查 P2-3）。反过来，若在每帧回调里调 `save()`，
     * 一次 `save()` 要写 100+ 个键 —— 拖动一秒就等于几百次全表写盘。
     * 所以拆成两步：拖动时走本方法（只改内存），停手后由页面调 [commitQuantScoreThreshold] 写一次。
     *
     * 夹取范围与 `PrefSpecs` 表一致（0..100 步进 5 由滑杆保证），避免备份恢复之外的入口写出界值。
     */
    fun stageQuantScoreThreshold(v: Int) {
        val next = v.coerceIn(0, 100)
        if (next != quantScoreThreshold) quantScoreThreshold = next
    }

    /**
     * 把当前阈值写盘（量化页在"拖动停手 300ms 后 / 离开页面时"各调一次）。
     *
     * 多次调用是安全的：`save()` 写的是当前全部偏好，值没变就写回同一个值。
     */
    fun commitQuantScoreThreshold() {
        save()
    }

    fun reset() {
        // 遍历表：resetToDefault=true 的写回默认值；marketMode / 免责声明 / 凭据类有意不动。
        bindings.forEach { if (it.spec.resetToDefault) it.reset() }
        syncComputePipeline()
        // 一键还原会把这四项拨回默认值，同样不走 setter 的下传路径 —— 漏了这一行，

        syncNetPrefs()
        save()
    }

    // ── 备份导出/导入用的「键 → 字符串」视图 ────────────────────────────────
    //
    // 为什么不用反射、也不在 Backup.kt 里再抄一份键名：抄一份必然漂移（加了字段忘了同步备份），
    // 所以键表只在 PrefSpecs.kt 维护一份，save() 与备份共用同一批名字。

    /** 一个可持久化键：名字 + 类型 + 字符串中转的读写闭包。 */
    class PrefSpec(
        val key: String,
        val type: PrefType,
        val read: () -> String,
        val write: (String) -> Boolean,
    )

    enum class PrefType { STR, INT, FLOAT, BOOL }

    private val PrefKind.legacyType: PrefType
        get() = when (this) {
            PrefKind.BOOL -> PrefType.BOOL
            PrefKind.INT -> PrefType.INT
            PrefKind.FLOAT -> PrefType.FLOAT
            PrefKind.STRING, PrefKind.ENUM -> PrefType.STR
        }

    /**
     * 全部要参与备份的键（= `PrefSpecs.backup`）。**不含**凭据类（tushare token、WebDAV 密码、
     * 大模型 API Key）与派生缓存 —— 那些跟着 JSON 到处跑没有意义，换机重新填。
     */
    /**
     * 「恢复默认设置」真正会动到的范围（键数 + 组名）。文案用它现算，不再写死类别（r5d-02）。
     */
    internal fun prefSpecsResetScope(): PrefSpecs.ResetScope = PrefSpecs.resetScope()

    val prefSpecs: List<PrefSpec> = PrefSpecs.backup.map { meta ->
        val binding = bindingByKey.getValue(meta.key)
        PrefSpec(meta.key, meta.kind.legacyType, binding.get, binding.set)
    }

    /** 当前全部偏好 → `键 to 字符串`。 */
    fun snapshot(): Map<String, String> {
        val out = LinkedHashMap<String, String>(prefSpecs.size)
        prefSpecs.forEach { out[it.key] = it.read() }
        return out
    }

    /**
     * 把一份 `键 to 字符串` 应用到内存（**不落盘**，调用方决定何时 [save]）。
     * @return 被拒绝的键（类型不对/超范围）；空表示全部接受。
     */
    fun applySnapshot(values: Map<String, String>): List<String> {
        val rejected = ArrayList<String>()
        prefSpecs.forEach { spec ->
            val v = values[spec.key] ?: return@forEach
            if (!spec.write(v)) rejected.add(spec.key)
        }
        // 备份恢复 / 快照回灌走的不是 setter，`binding.set` 那层只负责「内存 + 落盘」，

        //  · `parallelCompute = false` → 设置页显示"关"，引擎还在并行算；
        //  · `timeoutSec = 10` → 面板显示 10 秒，HTTP 层还是 5 秒。
        // 而且**没有任何地方会再同步一次**（`load()` 只在启动跑，网络四键另靠 Activity 的

        syncComputePipeline()
        syncNetPrefs()
        return rejected
    }

    /** ARGB → "#RRGGBB"（备份里给人看，也免得 Long 精度在 JSON 里丢）。 */
    fun hex(color: Long): String = String.format("#%06X", color and 0xFFFFFFL)

    /** "#RRGGBB" / "RRGGBB" / "#AARRGGBB" → ARGB Long；解析失败返回 null。 */
    fun parseHexColor(text: String): Long? {
        val t = text.trim().removePrefix("#")
        if (t.length != 6 && t.length != 8) return null
        val v = t.lowercase().toLongOrNull(16) ?: return null
        return if (t.length == 6) 0xFF000000L or v else v
    }

    // ── 种子色候选与红绿语义校验 ──────────────────────────────────────────────────────────
    //

    // 撞语义（尤其在涨跌配色可切换时，同一屏幕上一个红块可能是上涨也可能是主色）。
    // 所以候选集只给 蓝 / 靛 / 青 / 紫 / 品红 / 橙，它们与 up=#E5484D(色相≈357)、down=#1FA97C(≈160)
    // 都拉开。派生仍走 designscout 的 `OsColors.derived(brightness, contrast, seed)`，这里只挑种子。

    /** 一个种子候选：`key` 给无障碍/备份认，`label` 给色点下方的读屏用。 */
    data class SeedOption(val key: String, val label: String, val argb: Long)

    /** 唯一候选表：UI 只遍历它绘制色点，别再在界面文件里另抄一份 hex。 */
    val seedOptions: List<SeedOption> = listOf(
        SeedOption("blue", "蓝", 0xFF1D5FBF),      // = 默认种子，与 OsTuning.DefaultSeed 一致
        SeedOption("indigo", "靛", 0xFF4338CA),
        SeedOption("cyan", "青", 0xFF0E7490),
        SeedOption("violet", "紫", 0xFF6D28D9),
        SeedOption("magenta", "品红", 0xFFBE185D),
        SeedOption("orange", "橙", 0xFFC2410C),
    )

    /** 冲突提示语（拒绝时直接显示这句）。 */
    const val SEED_CONFLICT_HINT: String = "与涨跌色语义冲突，请换成蓝 / 靛 / 青 / 紫 / 品红 / 橙系"

    /**
     * 色相（0..360）。逐字段按 MD 的 HSV 公式算，避免为一处校验引 `android.graphics.Color`
     * （本文件不许出现 android.*）。
     */
    fun hueOf(argb: Long): Float {
        val r = ((argb shr 16) and 0xFF).toFloat() / 255f
        val g = ((argb shr 8) and 0xFF).toFloat() / 255f
        val b = (argb and 0xFF).toFloat() / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        if (d <= 0.0001f) return 0f // 灰阶：无彩色相，不当红绿处理
        val h = when (max) {
            r -> 60f * (((g - b) / d) % 6f)
            g -> 60f * (((b - r) / d) + 2f)
            else -> 60f * (((r - g) / d) + 4f)
        }
        return if (h < 0f) h + 360f else h
    }

    /** 偏好 → 引擎的唯一下传点（`ComputePipeline` 在 data 层，不反向依赖 UI）。 */
    private fun syncComputePipeline() {
        com.ceres.data.perf.ComputePipeline.enabled = parallelCompute
    }

    /**
     * 网络四项（超时/重试/并发/仅 Wi-Fi 重活）→ `NetPrefs` 的下传点。
     *
     * 为什么放在 `ui` 而不是 `app`：`NetPrefs` 在 data 层，ui 已经在用
     * `ComputePipeline`（见上一个方法），这里只是同一模式的第二项，不新增依赖方向。
     * `isMetered`（计费网络标记）仍然只能由 app 层注入，本方法不碰它。
     *
     * 为什么要先比一遍：`NetPrefs.apply` 会重建 `NetGate` 的信号量与 `Pools.netPool` 的
     * 线程池大小 —— 值为空变时调它是纯副作用（正在排队的请求记账会乱）。备份回滚路径
     * 十次有九次四项都没变，所以"变了才灌"。
     */
    private fun syncNetPrefs() {
        val np = com.ceres.data.perf.NetPrefs
        if (np.timeoutSec == timeoutSec && np.retryCount == retryCount &&
            np.parallelLimit == parallelLimit && np.wifiOnlyHeavy == wifiOnlyHeavy
        ) {
            return
        }
        np.apply(
            timeoutSec = timeoutSec,
            retryCount = retryCount,
            parallelLimit = parallelLimit,
            wifiOnlyHeavy = wifiOnlyHeavy,
        )
    }

    /**
     * 是否落在红 / 绿语义区间。
     *
     * 区间为什么不是 [0°,75°]：把红段和绿段直接并起来会把橙色（候选里的 `#C2410C` 色相 ≈ 17.5°）
     * 一起判死，与"橙色必须可选"自相矛盾。按调色板实测重新切：涨 `#E5484D`≈357°、`#B01F1F`≈0°，
     * 跌 `#1FA97C`≈160°。故红段取 [345°,360°]∪[0°,16°)（正红到砖红），绿/黄绿段取 [70°,175°]
     * （不含橄榄黄），中间 16°–70° 留给橙/琥珀。
     */
    fun seedConflictsUpDown(argb: Long): Boolean {
        val h = hueOf(argb)
        val red = h >= 345f || h < 16f
        val green = h >= 70f && h <= 175f
        return red || green
    }

    /** 冲突时返回提示语，否则 null。 */
    fun seedConflictHint(argb: Long): String? = if (seedConflictsUpDown(argb)) SEED_CONFLICT_HINT else null
}

/** 平台侧持久化接口：Android 用 SharedPreferences，预览器不注入。 */
interface PrefsStore {
    fun getString(key: String, def: String): String
    fun getInt(key: String, def: Int): Int
    fun getFloat(key: String, def: Float): Float
    fun getBool(key: String, def: Boolean): Boolean

    fun putString(key: String, value: String)
    fun putInt(key: String, value: Int)
    fun putFloat(key: String, value: Float)
    fun putBool(key: String, value: Boolean)
}
