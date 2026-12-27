package com.ceres.ui.quant


enum class QuantMode(
    val label: String,
    val hold: String,
    val factors: String,
    val chartLabel: String,
    val universe: String,
) {
    LONG(
        label = "长线",
        hold = "3–12 个月",
        factors = "估值 / 质量 / 股息 / 成长",
        chartLabel = "月线 / 周线",
        // 不许写「全市场」：真实覆盖面是本地日线库覆盖到的票（约 5500 只、随库更新漂移），
        // 而盘中那条腿（screenCandidates）是沿单轴翻页取样。
        // （2026-12-04 起翻页上限 40→70 页 = 5600 只，覆盖全市场；但"沿轴取样"这个性质没变
        //  —— 有稀有轴时翻到边界就停，那仍是精确结果；无稀有轴时只取 3 页兜底，
        //   所以这条注释保留"别写全市场"的结论，只把过期的 3200 数字去掉。）
        universe = "A 股（日线库覆盖）",
    ),
    MID(
        label = "中线",
        hold = "1–3 个月",
        factors = "趋势结构 / 相对强度 / 板块共振",
        chartLabel = "日线",
        universe = "A 股（日线库覆盖）",
    ),
    SHORT(
        label = "短线",
        hold = "1–5 个交易日",
        factors = "主力净占比 / 5 分钟增量 / 承接",
        chartLabel = "60 分钟 / 分时",
        universe = "A 股（盘中取样）",
    ),


    PICK(
        label = "精选",
        hold = "按策略条件",
        factors = "策略条件 / 基本面 / 形态 / 量能",
        chartLabel = "日线",
        universe = "A 股（日线库覆盖）",
    ),
    ;

    /** 精选档的展示口径：见 [PICK] 注释。 */
    val isStrategyTier: Boolean get() = this == PICK


    val factorsReady: Boolean get() = this == SHORT || this == LONG || this == PICK

    companion object {
        /** 大小写都认（路由/预览键里常写成小写）。 */
        fun of(raw: String?): QuantMode? =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.label == raw }
    }
}
