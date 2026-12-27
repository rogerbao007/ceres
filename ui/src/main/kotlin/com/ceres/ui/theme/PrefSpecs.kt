package com.ceres.ui.theme


internal enum class PrefKind { BOOL, INT, FLOAT, STRING, ENUM }

internal data class PrefMeta(

    val key: String,
    val kind: PrefKind,
    /** 默认值，类型与 [kind] 对应（ENUM/STRING 用字符串；派生键存"落盘形态"，如 seedColor 存 `#1D5FBF`）。 */
    val default: Any,
    /** 是否进备份 / WebDAV 导出。凭据与派生缓存必须 false。 */
    val inBackup: Boolean = true,
    /** 设置页分组名（与 `SettingsScreen.SettingsSectionTitles` 同名，便于按组核对覆盖率）。 */
    val group: String,
    /** `reset()` 是否把它拨回 [default]。身份级状态（市场）、一次性确认（免责声明）、凭据都不该被重置。 */
    val resetToDefault: Boolean = true,
    /** INT/FLOAT 读回时的夹取上下限（null = 不夹）。 */
    val min: Number? = null,
    val max: Number? = null,
    /** ENUM 的白名单：不在表里的值一律拒收（备份里被手改成 `"BLUR"` 也不会让界面崩）。 */
    val options: List<String> = emptyList(),

    val locked: Boolean = false,
) {
    /** 凭据 / 派生缓存：不进备份、不进 WebDAV。 */
    val isCredential: Boolean get() = !inBackup
}

    internal object PrefSpecs {

    val keyedSourceKeys: List<String> = runCatching {
        com.ceres.data.keys.KeyedSources.prefKeys()
    }.getOrDefault(emptyList())

    /**
     * 落盘要加密的键（AES 密文，见 `com.ceres.ui.data.KeyCrypto`）。
     *
     * 判据只有一条：**这段值一旦泄露就等于别人能用你的额度 / 读你的数据**。
     *  - Key 源槽位（`key.<id>[.<field>]`）全部；
     *  - 同花顺 / tushare 的 Key、大模型 API Key、WebDAV 密码。
     *
     * 刻意**不含**：`hithinkCaps` / `tushareCaps` / `keyedCheckLog`（派生缓存与时间戳）、
     * `webdavUrl` / `webdavUser`（不是秘密，且加密后设置页没法回显给人核对）、
     * `analysisLlmEndpoint` / `analysisLlmModel`（端点与模型名公开可见）。
     */
    val secretKeys: Set<String> = buildSet {
        addAll(keyedSourceKeys)
        add("hithinkApiKey")
        add("tushareToken")
        add("analysisLlmApiKey")
        add("webdavPassword")
    }

    /** 这个键落盘时是否需要加密。`DisplayPrefs` 的 Binding 与探针共用这一处判定。 */
    fun isSecret(key: String): Boolean = key in secretKeys

    private val keyedSourcePrefs: List<PrefMeta> = keyedSourceKeys.map {
        PrefMeta(it, PrefKind.STRING, "", inBackup = false, group = "数据源", resetToDefault = false)
    }

    val all: List<PrefMeta> = listOf(
        PrefMeta("uiScale", PrefKind.FLOAT, 1.0f, group = "显示", min = 0.85f, max = 1.25f),
        PrefMeta("fontScale", PrefKind.FLOAT, 1.0f, group = "显示", min = 0.85f, max = 1.25f),
        PrefMeta("compact", PrefKind.BOOL, false, group = "显示"),


        // `DARK/LIGHT/SYSTEM`，`load()` 里对旧值做迁移（见 DisplayPrefs 的 `darkMode` 注释）。
        PrefMeta("darkTheme", PrefKind.ENUM, "SYSTEM", group = "主题", options = listOf("SYSTEM", "LIGHT", "DARK")),
        PrefMeta("upIsRed", PrefKind.BOOL, true, group = "主题"),



        PrefMeta("quoteRefresh", PrefKind.INT, 3, group = "刷新", min = 0, max = 60, locked = true),
        PrefMeta("detailRefresh", PrefKind.INT, 2, group = "刷新", min = 0, max = 60, locked = true),
        PrefMeta("boardRefresh", PrefKind.INT, 10, group = "刷新", min = 0, max = 300, locked = true),
        PrefMeta("parallelCompute", PrefKind.BOOL, true, group = "性能"),

        PrefMeta("gpuCompute", PrefKind.BOOL, false, group = "性能"),
        // 落盘单位是 MB（字段是字节），默认 1 GiB；64 MB ~ 8 GiB
        PrefMeta("cacheQuotaMb", PrefKind.INT, 1024, group = "存储", min = 64, max = 8192),
        // 自动配额位：默认开（跟磁盘走）。固定档位由 `cacheQuotaMb` 记，两者一起表达"现在哪种在生效"。
        PrefMeta("cacheQuotaAuto", PrefKind.BOOL, true, group = "存储"),
        PrefMeta("prefetch", PrefKind.BOOL, true, group = "刷新", locked = true),
        PrefMeta("prefetchPatrolEnabled", PrefKind.BOOL, true, group = "刷新", locked = true),
        // R12：量化全市场快照启动预热（独立开关，默认开）；量化评分阈值默认 60（滑杆在量化页，不在设置页）。
        PrefMeta("quantPreheat", PrefKind.BOOL, true, group = "刷新", locked = true),
        PrefMeta("quantScoreThreshold", PrefKind.INT, 60, group = "刷新", min = 0, max = 100, locked = true),
        PrefMeta("prefetchPatrolSeconds", PrefKind.INT, 15, group = "刷新", min = 3, max = 300, locked = true),
        // 只有两个数据集（1 年 / 5 年），2/3/4 没有对应文件 ——
        // 绑定层对其它值**拒收**，不再静默塌回 1（否则导入 "3" 会变成"成功但成了 1 年"）。
        // r3d-11：档位一变就等于**换了数据集**（`bars-day-1` vs `bars-day-5`，续传判据


        PrefMeta(
            "localDbYears", PrefKind.INT, 1,
            group = "本地数据库", min = 1, max = 5, options = listOf("1", "5"),
            resetToDefault = false,
        ),
        PrefMeta("disabledSources", PrefKind.STRING, "", group = "数据源"),
        PrefMeta("enabledOverrides", PrefKind.STRING, "", group = "数据源"),
        PrefMeta("disclaimerAccepted", PrefKind.BOOL, false, group = "关于", resetToDefault = false),
        PrefMeta("subIndicator", PrefKind.ENUM, "MACD", group = "图表", options = listOf("MACD", "KDJ", "RSI", "VOL", "OBV", "DMI", "WR", "CCI", "ATR")),
        PrefMeta("mainOverlay", PrefKind.ENUM, "MA", group = "图表", options = listOf("MA", "BOLL", "NONE")),
        PrefMeta("limitHighlight", PrefKind.BOOL, true, group = "行情"),
        PrefMeta("priceDigits", PrefKind.INT, 2, group = "行情", min = 2, max = 3),
        PrefMeta("pctDigits", PrefKind.INT, 2, group = "行情", min = 1, max = 2),
        PrefMeta("numberUnit", PrefKind.ENUM, "CN", group = "行情", options = listOf("CN", "FULL")),
        PrefMeta("sortMode", PrefKind.ENUM, "PCT", group = "自选", options = listOf("MANUAL", "PCT", "PCT_ASC", "AMOUNT")),
        PrefMeta("showSparkline", PrefKind.BOOL, true, group = "自选"),
        PrefMeta("showAmountCol", PrefKind.BOOL, true, group = "自选"),
        PrefMeta("showTurnover", PrefKind.BOOL, false, group = "自选"),
        PrefMeta("rowDensity", PrefKind.ENUM, "NORMAL", group = "自选", options = listOf("TIGHT", "NORMAL", "LOOSE")),
        PrefMeta("chartGridAlpha", PrefKind.FLOAT, 0.10f, group = "图表", min = 0f, max = 0.5f),
        PrefMeta("candleStyle", PrefKind.ENUM, "SOLID", group = "图表", options = listOf("SOLID", "HOLLOW", "LINE")),
        PrefMeta("defaultPeriod", PrefKind.ENUM, "MINUTE", group = "图表", options = listOf("MINUTE", "FIVE_DAY", "DAY", "WEEK", "MONTH", "MIN60", "MIN30")),
        PrefMeta("showTd", PrefKind.BOOL, true, group = "图表"),
        PrefMeta("crosshair", PrefKind.BOOL, true, group = "图表"),
        PrefMeta("klinePageSize", PrefKind.INT, 60, group = "图表", min = 30, max = 240),
        // 手动刷新按钮恒在顶栏（截图里那一行也撤了；三档保留给旧备份与预览前缀 `fab-`/`notop-` 用）
        PrefMeta("manualRefresh", PrefKind.ENUM, "TOP", group = "刷新", options = listOf("TOP", "FAB", "OFF"), locked = true),
        // 网络四键（超时 / 重试 / 并行 / 仅 Wi-Fi）：同属截图里那块，一起撤掉控件。

        PrefMeta("timeoutSec", PrefKind.INT, 5, group = "数据源", min = 1, max = 30, locked = true),
        PrefMeta("retryCount", PrefKind.INT, 1, group = "数据源", min = 0, max = 5, locked = true),
        PrefMeta("parallelLimit", PrefKind.INT, 4, group = "数据源", min = 2, max = 8, locked = true),
        PrefMeta("wifiOnlyHeavy", PrefKind.BOOL, false, group = "数据源", locked = true),
        // 「市场」组整组从设置页撤掉（切换入口只在「我的」页），键本身照旧读盘
        PrefMeta("marketMode", PrefKind.ENUM, "CN", group = "市场", options = listOf("CN", "HK", "US", "FUT"), resetToDefault = false, locked = true),
        // 1.9.13：删掉与「常规」重复的「中黑」档（两者都平移 0 档，切了没变化）。
        // 值域写进表里：绑定层对未知值**拒收**（返回 false → 导入备份时报"这个键被拒"），
        // 而不是静默归一化到默认值 —— 静默归一化会让"导入成功"变成假象。
        // "MEDIUM" 是已删除的重复档，绑定层仍做一次性平移，所以不出现在白名单里。
        PrefMeta("fontWeight", PrefKind.STRING, "REGULAR", group = "字体", options = listOf("LIGHT", "REGULAR", "BOLD")),
        PrefMeta("tabularDigits", PrefKind.BOOL, true, group = "字体"),
        PrefMeta("themeBrightness", PrefKind.INT, 50, group = "主题", min = 0, max = 100),
        PrefMeta("themeContrast", PrefKind.INT, 50, group = "主题", min = 0, max = 100),
        // 落盘形态是 `#RRGGBB`（PrefsStore 没有 putLong）；红绿系会被拒收，见 seedConflictsUpDown
        PrefMeta("seedColor", PrefKind.STRING, "#1D5FBF", group = "主题"),
        PrefMeta("srEnabled", PrefKind.BOOL, true, group = "分析"),
        // 已废弃：当前支撑阻力是单周期密度剖面、没有多周期聚类，键保留只为兼容旧备份（无控件、无读者）。
        PrefMeta("srTolerance", PrefKind.INT, 8, group = "分析", min = 3, max = 30),
        PrefMeta("srBinWidth", PrefKind.INT, 25, group = "分析", min = 10, max = 100),
        PrefMeta("srMinTouches", PrefKind.INT, 2, group = "分析", min = 2, max = 5),
        PrefMeta("srHalfLife", PrefKind.INT, 60, group = "分析", min = 0, max = 240),
        PrefMeta("srLevels", PrefKind.INT, 3, group = "分析", min = 2, max = 5),
        PrefMeta("srVolumeWeighted", PrefKind.BOOL, true, group = "分析"),
        PrefMeta("factorEnabled", PrefKind.BOOL, true, group = "分析"),
        PrefMeta("factorSets", PrefKind.STRING, "TREND,REVERSAL,VOLATILITY,VOLUME", group = "分析"),
        PrefMeta("factorWindow", PrefKind.INT, 60, group = "分析", min = 20, max = 250),
        PrefMeta("factorRank", PrefKind.ENUM, "SCORE", group = "分析", options = listOf("SCORE", "STRENGTH", "PCT")),
        PrefMeta("showWeakFactors", PrefKind.BOOL, false, group = "分析"),
        PrefMeta("factorWeakPct", PrefKind.INT, 20, group = "分析", min = 10, max = 40),
        PrefMeta("factorIcGate", PrefKind.INT, 2, group = "分析", min = 1, max = 10),
        PrefMeta("paEnabled", PrefKind.BOOL, true, group = "分析"),
        PrefMeta("paSensitivity", PrefKind.INT, 2, group = "分析", min = 1, max = 3),
        PrefMeta("paVolumeSurge", PrefKind.INT, 15, group = "分析", min = 10, max = 30),
        PrefMeta("paVolumeShrink", PrefKind.INT, 7, group = "分析", min = 3, max = 10),
        PrefMeta("paRiskHint", PrefKind.BOOL, true, group = "分析"),
        PrefMeta("paStructWindow", PrefKind.INT, 40, group = "分析", min = 20, max = 60),
        PrefMeta("materialLevel", PrefKind.ENUM, "SUBTLE", group = "外观材质", options = listOf("OFF", "SUBTLE", "STRONG")),
        PrefMeta("reduceTransparency", PrefKind.BOOL, false, group = "外观材质"),
        PrefMeta("hapticFeedback", PrefKind.BOOL, true, group = "外观材质"),
        PrefMeta("cloudBackground", PrefKind.BOOL, true, group = "外观材质"),
        PrefMeta("glassAlpha", PrefKind.INT, 94, group = "外观材质", min = 65, max = 100),
        PrefMeta("motionLevel", PrefKind.ENUM, "FULL", group = "外观材质", options = listOf("FULL", "REDUCED")),
        PrefMeta("analysisScope", PrefKind.ENUM, "STOCK", group = "AI 分析", options = listOf("STOCK", "WATCHLIST", "BOARD", "MARKET")),
        PrefMeta("analysisDepth", PrefKind.ENUM, "STANDARD", group = "AI 分析", options = listOf("QUICK", "STANDARD", "DEEP")),
        PrefMeta("analysisWithTechnical", PrefKind.BOOL, true, group = "AI 分析"),
        PrefMeta("analysisWithCapital", PrefKind.BOOL, true, group = "AI 分析"),
        PrefMeta("analysisWithSentiment", PrefKind.BOOL, true, group = "AI 分析"),
        PrefMeta("analysisWithFundamental", PrefKind.BOOL, true, group = "AI 分析"),
        PrefMeta("analysisWithNews", PrefKind.BOOL, false, group = "AI 分析"),
        PrefMeta("analysisWithMarketContext", PrefKind.BOOL, true, group = "AI 分析"),
        PrefMeta("analysisMaxTargets", PrefKind.INT, 12, group = "AI 分析", min = 1, max = 30),


        PrefMeta("analysisUseLlm", PrefKind.BOOL, true, group = "AI 分析"),
        // 大模型来源：FREE=内置免费模型（免 Key，目录自动更新）/ CUSTOM=「大模型开关」页的自定义端点三格。
        PrefMeta("analysisLlmSource", PrefKind.ENUM, "FREE", group = "AI 分析", options = listOf("FREE", "CUSTOM")),
        // 端点常带内网地址 / 自建网关，跨设备导入通常是错的 —— 与 `BackupCollector.excludedKeys`
        // 里的判断保持一致（表说"进备份"而导出时被偷偷丢掉，就是本文档里那类"看着在、其实不在"）。
        PrefMeta("analysisLlmEndpoint", PrefKind.STRING, "", inBackup = false, group = "AI 分析", resetToDefault = false),
        PrefMeta("analysisLlmModel", PrefKind.STRING, "", group = "AI 分析", resetToDefault = false),
        // max 必须与 `AnalysisSettings.MAX_HISTORY`(20) 一致（R4 E-06）：
        // 以前写 50，于是设置页/手改备份都能存 50，实际存盘时被 `coerceIn(0,20)` 悄悄夹回 20 ——

        PrefMeta("analysisKeepHistory", PrefKind.INT, 10, group = "AI 分析", min = 0, max = 20),
        PrefMeta("hithinkApiKey", PrefKind.STRING, "", inBackup = false, group = "数据源", resetToDefault = false),
        PrefMeta("hithinkCaps", PrefKind.STRING, "", inBackup = false, group = "数据源", resetToDefault = false),
        PrefMeta("hithinkCheckedAt", PrefKind.STRING, "0", inBackup = false, group = "数据源", resetToDefault = false),
        PrefMeta("tushareToken", PrefKind.STRING, "", inBackup = false, group = "数据源", resetToDefault = false),
        PrefMeta("tushareCaps", PrefKind.STRING, "", inBackup = false, group = "数据源", resetToDefault = false),
        PrefMeta("tushareCheckedAt", PrefKind.STRING, "0", inBackup = false, group = "数据源", resetToDefault = false),
        PrefMeta("analysisLlmApiKey", PrefKind.STRING, "", inBackup = false, group = "AI 分析", resetToDefault = false),
        PrefMeta("webdavUrl", PrefKind.STRING, "", inBackup = false, group = "备份", resetToDefault = false),
        PrefMeta("webdavUser", PrefKind.STRING, "", inBackup = false, group = "备份", resetToDefault = false),
        PrefMeta("webdavPassword", PrefKind.STRING, "", inBackup = false, group = "备份", resetToDefault = false),
        PrefMeta("webdavPath", PrefKind.STRING, "ceres/", inBackup = false, group = "备份", resetToDefault = false),
        // 「上次什么时候查过 Key、结果如何」——**只记时间戳与成败**，不记回执正文。

        PrefMeta("keyedCheckLog", PrefKind.STRING, "", inBackup = false, group = "数据源", resetToDefault = false),
    ) + keyedSourcePrefs

    fun byKey(key: String): PrefMeta? = byKeyMap[key]

    private val byKeyMap: Map<String, PrefMeta> = all.associateBy { it.key }

    /** 进备份的那些键（顺序 = 备份 JSON 的键顺序）。 */
    val backup: List<PrefMeta> get() = all.filter { it.inBackup }


    class ResetScope(val keys: Int, val groups: List<String>)

    fun resetScope(): ResetScope {
        val eff = all.filter { it.resetToDefault }
        return ResetScope(keys = eff.size, groups = eff.map { it.group }.distinct())
    }

    /** 有凭据类键（不进备份、也不进日志明文）。 */
    val credentials: List<PrefMeta> get() = all.filter { !it.inBackup }

    /** 按设置页分组归类，用于和 `SettingsSectionTitles` 做双向核对。 */
    fun grouped(): Map<String, List<PrefMeta>> = all.groupBy { it.group }


    val lockedKeys: Set<String> get() = all.filter { it.locked }.map { it.key }.toSet()
}
