package com.ceres.data.risk

import com.ceres.data.RiskLevel

/**
 * 公告风险分类：**纯函数**，输入一批公告标题，输出一档风险等级与命中的关键词。
 *
 * ## 为什么放在数据层而不是 UI
 *
 * 短线档的一票否决要读它（`ShortPool` 的 `announceVeto`），筛选条件的 `ScreenFilter.risk`
 * 要读它，以后公告雷达页也要读它。三处各写一份词典的下场是同一只票在三个页面拿到三个
 * 风险等级——这和 1.9.34 那次"短线档与池子各写一套资金刻度"是同一个病。
 * 所以词典与匹配规则只有这一份，UI 只消费 [AnnounceRisk.level]。
 *
 * ## 为什么关键词表要逐字照上游
 *
 * 对照 `Big-A-chovy` 的 `rule_config.py` → `risk.announcement`，这张表是作者用真实
 * 公告标题反复调过的（比如「限售股上市流通」和「解禁」并列，是因为前者出现在正式
 * 标题里、后者出现在改版后的短标题里）。我们抄阈值一律照抄，不自己发明更"聪明"的词。
 *
 * ## 三条判读规则（和上游逐条对应）
 *
 * 1. **硬风险词 + 解除/否定标记 → UNKNOWN（fail-closed）**。标题里既有「减持」又有
 *    「终止减持」，光看词表会说"有减持"，光看否定词会说"没问题"。读不懂就不放行，
 *    记成 UNKNOWN（界面显示"待核验"），而不是猜成 CLEAN 或 AVOID。
 * 2. **硬风险词 → AVOID**；**观察词 → WATCH**；**忽略词（分红/决议/法律意见书）→ CLEAN**；
 *    都没命中 → CLEAN。
 * 3. **拿不到公告 ≠ 没有风险**。`announcements()` 失败时这里返回 [AnnounceRisk.level]
 *    为 UNKNOWN 并带 `note` 说清原因——**不许**因为"没查到"就判 CLEAN。
 */

/** 一条公告的风险判定结果。 */
data class AnnounceRisk(
    /** 风险档。UNKNOWN = 没拿到或读不懂（**不是**"没风险"）。 */
    val level: RiskLevel,
    /** 命中的关键词（按严重程度取最靠前的几个，用于界面原样展示）。 */
    val keywords: List<String> = emptyList(),
    /** 作为证据的原始标题（最多 3 条，与上游 `announcement_titles` 同口径）。 */
    val titles: List<String> = emptyList(),
    /** 为什么是这个等级；CLEAN 且真读过公告时为 null。 */
    val note: String? = null,
    /** 这一轮到底读了几条公告（0 = 没读到，区别于"读了 N 条都干净"）。 */
    val scanned: Int = 0,
) {
    /** 是否触发一票否决（只有 AVOID 与 UNKNOWN 是否决；WATCH 只降级）。 */
    val vetoes: Boolean get() = level == RiskLevel.AVOID || level == RiskLevel.UNKNOWN

    /**
     * 给短线档用的标签串。
     *
     * **必须在这里做映射**，不能让 UI 自己 `level.name.lowercase()`：`RiskLevel.WATCH` 小写是
     * `watch`，而 `ShortRules.ANNOUNCE_WATCH` 是 `watch_risk` —— 两者对不上时观察档会被静默
     * 升级成"未命中任何标签"，也就是"风险被洗成干净"。映射只有这一份，UI 只读 [tag]。
     */
    val tag: String
        get() = when (level) {
            RiskLevel.CLEAN -> "clean"
            RiskLevel.WATCH -> "watch_risk"
            RiskLevel.AVOID -> "avoid"
            RiskLevel.UNKNOWN -> "unknown"
        }
}

/**
 * 公告风险词典与判定。
 *
 * 关键词来源：`Big-A-chovy/rule_config.py` 的 `risk.announcement`（2026-09 版本），
 * 逐条照抄。新增词必须同时改 [hardKey], [watchKey], [ignoreKey] 三张表和本段注释的出处。
 */
object AnnouncePolicy {

    /** 硬风险：命中即 AVOID（与上游 `hard_keywords` 逐字一致）。 */
    private val hard: List<String> = listOf(
        "减持", "被动减持", "清仓式减持", "监管函", "问询函", "关注函", "警示函",
        "立案", "调查", "行政处罚", "纪律处分", "公开谴责", "退市风险", "其他风险警示",
        "业绩预亏", "业绩亏损", "业绩预损", "业绩下修", "业绩修正", "大幅下降", "计提减值", "商誉减值",
        "限售股上市流通", "解除限售", "解禁", "股份冻结", "司法冻结", "诉讼", "仲裁",
        "债务逾期", "担保逾期", "资金占用", "无法表示意见", "保留意见", "停牌核查",
    )

    /** 观察词：命中即 WATCH（只降级不否决）。 */
    private val watch: List<String> = listOf(
        "质押", "担保", "关联交易", "业绩快报", "业绩预告", "更正公告", "补充公告",
        "高管辞职", "董事辞职", "会计政策变更", "审计机构", "股东大会延期",
    )

    /**
     * 忽略词：文档类型/例行披露，命中不判风险。
     *
     * 注意它们**不能抵消硬风险**——上游的顺序是先判硬风险再看忽略词，反过来会出现
     * 「关于减持计划的股东大会决议」被判成 CLEAN。
     */
    private val ignore: List<String> = listOf(
        "权益分派", "分红", "法律意见书", "独立意见", "任职资格核准", "股东大会决议",
    )

    /** 解除/否定标记：与硬风险词同时出现 → 读不懂 → UNKNOWN（fail-closed）。 */
    private val resolution: List<String> = listOf(
        "解除", "解冻", "撤销", "终止", "不再", "不存在", "未发生", "未涉及", "不涉及",
    )

    /** 硬风险词命中数（供测试与文档核对，不参与判定）。 */
    fun hardKeyCount(): Int = hard.size

    fun watchKeyCount(): Int = watch.size

    fun ignoreKeyCount(): Int = ignore.size

    /**
     * 分类一批标题。**顺序与上游 `classify_announcement_titles` 一致**：
     * 先看"硬风险 + 否定标记"，再看硬风险，再看观察词，最后才看忽略词。
     */
    fun classify(titles: List<String>): AnnounceRisk {
        val clean = titles.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) {
            return AnnounceRisk(
                level = RiskLevel.UNKNOWN,
                note = "这一轮没有读到公告（不是「没有风险」，是没查到）",
                scanned = 0,
            )
        }
        var hardHits = mutableListOf<String>()
        var hardReview = mutableListOf<String>()
        var watchHits = mutableListOf<String>()
        var ignored = 0
        for (t in clean) {
            val hard = hard.firstOrNull { it in t }
            val hasResolution = resolution.any { it in t }
            when {
                hard != null && hasResolution -> hardReview += hard
                hard != null -> hardHits += hard
                watch.any { it in t } -> watchHits += watch.first { it in t }
                ignore.any { it in t } -> ignored++
            }
        }
        val titles3 = clean.take(3)
        return when {
            hardHits.isNotEmpty() -> AnnounceRisk(
                level = RiskLevel.AVOID,
                keywords = hardHits.distinct(),
                titles = titles3,
                note = "命中硬风险词：「${hardHits.first()}」",
                scanned = clean.size,
            )
            hardReview.isNotEmpty() -> AnnounceRisk(
                level = RiskLevel.UNKNOWN,
                keywords = hardReview.distinct(),
                titles = titles3,
                note = "标题同时含「${hardReview.first()}」与解除/否定词，读不懂原文，按待核验处理",
                scanned = clean.size,
            )
            watchHits.isNotEmpty() -> AnnounceRisk(
                level = RiskLevel.WATCH,
                keywords = watchHits.distinct(),
                titles = titles3,
                note = "命中关注词「${watchHits.first()}」（降级不否决）",
                scanned = clean.size,
            )
            else -> AnnounceRisk(
                level = RiskLevel.CLEAN,
                keywords = emptyList(),
                titles = titles3,
                // 真读到了、确实没有风险词，才给 CLEAN；ignored 只用于解释"为什么这也算干净"。
                note = if (ignored > 0) "读了 ${clean.size} 条，只有例行披露（分红/决议类）" else null,
                scanned = clean.size,
            )
        }
    }

    /** 取数失败时的结果：**不许**把"没查到"折叠成 CLEAN。 */
    fun unavailable(reason: String): AnnounceRisk =
        AnnounceRisk(level = RiskLevel.UNKNOWN, note = reason, scanned = 0)
}
