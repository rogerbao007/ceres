package com.ceres.ui.data

import com.ceres.data.SourceAdmin

/**
 * 「命中率散点图」的数据形状（设置 → 数据与刷新 → 数据源仪表板）。
 *
 * 一个点 = **一条腿**（源 × 数据集）：同一个源在不同数据集上的表现差得很远
 * （东财 push2 报价还行、榜单常被 WAF 拦），按源合计会把这个差异抹平。
 * 数据来自 `SourceAdmin.legs()` 的每条 `LegInfo`（`requests` 是**累计**真发出去的请求数，
 * 不是 60 秒窗口的 `samples` —— 窗口口径会把长期在用的腿画成 0）。
 *
 * 口径（图上一句话也写着，别只写在代码里）：
 * **命中率 = 成为最终返回值的次数 / 真正发出的请求数**；被限速挡掉的（[refused]）没有发出请求，
 * 不算分母 —— 否则一个被我们自己挡了 300 次的腿会看起来"很差"，其实它一次都没真的失败。
 */
data class ScatterPoint(
    /** 源 id（`tdx`/`hithink`/`em-push2`…）。 */
    val id: String,
    /** 图例分层用；数据取腿自己的 `tier` 枚举名，没标层的落 [ScatterTier.NONE]。 */
    val tier: ScatterTier,
    /** 点的短标签（源名 · 数据集），只有被选中的几个才会真画出来。 */
    val label: String,
    /** 真正发出去的请求数（数据层的 `requests` = 成功 + 失败，**不含拒发**）。 */
    val requests: Int,
    /** 命中率 0..100；`-1` 表示无样本（图上按"未使用"处理，绝不画成 0%）。 */
    val hitRate: Double,
    /** 平均延迟（毫秒），只用来决定点半径的量级。 */
    val avgMs: Long,
    /** 被闸门拒发（限速/冷却/配额）的次数，不算进 [requests]。 */
    val refused: Int,
    /** 数据集 id（`QUOTES`/`TRENDS`/`BARS`/`RANK`/`BOARDS`/`NEWS`），仪表盘按它分页。 */
    val dataset: String = "",
    /** 数据集人话名（「报价」「K线」…），空表示数据层没给。 */
    val datasetLabel: String = "",
    /** 最近一次被拒/不可用的中文原因，**只在点开的详情里出现**（默认界面不露实现细节）。 */
    val reason: String? = null,
    /** 数据层给的「现在为什么不能发」（能发时为 null）—— 与 [reason] 的区别：这是**当前**状态。 */
    val usableReason: String? = null,
    /** 剩余冷却毫秒（0 = 不在冷却）；用来把"限流"与"挂掉"分开。 */
    val cooldownMs: Long = 0L,
    /** 同一源、同一桶还服务哪些数据集（人话名），用于「影响：行情 / 指数」那一行。 */
    val affects: List<String> = emptyList(),
    /** 原因的机器分类，只用来选文案前缀（限流 / 被源拦 / 解析失败 …），不参与排序。 */
    val reasonKind: ScatterReason = ScatterReason.NONE,
    /**
     * 这条腿从哪来（`gate` = 候选表里的腿 / `code` = 绕闸门的代码腿 / `offplan` = 仓库直调、
     * 不进候选表的腿）。掉展开详情里，回答"为什么它没被用到"。
     */
    val origin: String = "gate",
    /** 数据层给的能力差异说明（例如美股日 K 兜底腿"不经矩阵"这类），展开时才显示。 */
    val note: String = "",

    val hedged: Int = 0,
    /** 该赢并赢了的次数（命中率的分子）；与 [hedged] 一起让 UI 能把"N/M"讲成可核对的算式。 */
    val wins: Int = 0,
) {
    /** 有请求记录、可以画进 0–100 纵向刻度的点。 */
    val plottable: Boolean get() = requests > 0 && hitRate >= 0.0

    /** 被我们自己挡掉的比例（0..1）：`refused / (requests + refused)`，两个口径严格互斥。 */
    val refusedRatio: Double
        get() {
            val total = requests + refused
            return if (total <= 0) 0.0 else refused.toDouble() / total
        }

    /** 半径档位：按延迟的量级分三档，**不做动态缩放**（半径表示量级，不是精确值）。 */
    val sizeTier: Int
        get() = when {
            avgMs <= 0L -> 0
            avgMs < 150L -> 1
            avgMs < 600L -> 2
            else -> 3
        }


    val reasonLine: String?
        get() {
            // 只在**真有问题**时才占一行：健康的腿哪怕跨多个数据集也不写一句「影响：…」，
            // 否则每行尾巴都挂一句话，反而看不出哪条真出了事（"影响"只在有原因时才有意义）。
            if (reasonKind == ScatterReason.NONE) return null
            val affected = affectsLine
            val head = when (reasonKind) {
                ScatterReason.NONE -> return null
                ScatterReason.COOLDOWN -> "原因：冷却 ${(cooldownMs / 1000).coerceAtLeast(1)}s"
                ScatterReason.RATE_LIMIT -> "原因：限流"
                ScatterReason.BLOCKED -> "原因：被源拦"
                ScatterReason.PARSE -> "原因：解析失败"
                ScatterReason.NO_KEY -> "原因：未配 Key"
                ScatterReason.DISABLED -> "原因：已停用"
                ScatterReason.FAILED -> "原因：连续失败"
            }
            return listOfNotNull(head, affected).joinToString(" · ")
        }

    /** 「影响：行情 / 指数」；只影响自己数据集时为 null。 */
    val affectsLine: String?
        get() = if (affects.isEmpty()) null else "影响：${affects.joinToString(" / ")}"
}

/**
 * 「这条腿为什么不可用」的机器分类（只用于选文案前缀）。
 *
 * 判据全部来自数据层给的中文串（`usableReason` / `rejectReason`）与冷却毫秒，**UI 不猜**：
 * 猜"429 一定是限流"这类规则写在数据层更合适；这里只做关键词归并，认不出就落 [FAILED]
 * （它至少不是"没事"），并把原文留在 [ScatterPoint.reason] 里供点开查看。
 */
enum class ScatterReason(val label: String) {
    NONE(""),
    COOLDOWN("冷却"),
    RATE_LIMIT("限流"),
    BLOCKED("被源拦"),
    PARSE("解析失败"),
    NO_KEY("未配 Key"),
    DISABLED("已停用"),
    FAILED("连续失败"),
}


enum class ScatterTier(val label: String) {
    /** `T1-L`：本地 socket（tdx），永远第一、不参与竞速。 */
    LOCAL("本地"),


    KEY("Key"),

    /** `T1-H`：HTTP 腿（tencent / sina* / em-*）。 */
    HTTP("HTTP"),

    /** `T2`：备用，只顶一次。 */
    BACKUP("备用"),


    CLIENT("客户端"),

    /** 没有层（数据层给空串，通常是非闸门来源的代码腿）。 */
    NONE("未标层"),
}

/**
 * 散点数据装配：把数据层的腿表翻译成散点。
 *
 * **这里不写死任何数字**：真实数据全部来自 `SourceAdmin.legs()`。
 *
 * 预览器需要一个"满图"的样张，但**不许另立一份 mock 数据**（那会变成第二份真相）：
 * 预览键会把 [previewSeed] 置 true，[points] 然后用数据层自己的
 * `SourceScheduler.report(...)` + `recordWin(...)` 灌一批种子计数，之后走的仍是同一条真路径。
 * 真机上 [previewSeed] 恒为 false（只有 `previewState()` 会开），界面上还会多一行
 * 「预览种子数据」，免得截图被当成真机统计。
 *
 * 四个字段（`requests` / `wins` / `hitRate` / `tier`）由 perf 提供，这里**不做二次统计**，
 * 也不自己判断"哪条是首腿"（那是 `DayPolicy` 的事，别维护第二份真相）。
 */
object SourceScatter {

    /** 预览器专用：为 true 时 [points] 先灌一次种子计数（真机恒 false，只有 `previewState()` 会开）。 */

    val datasetPages: List<Pair<String, String>> = listOf(
        "QUOTES" to "报价",
        "TRENDS" to "分时",
        "BARS" to "K线",
        "RANK" to "榜单",
        "BOARDS" to "板块",
        "NEWS" to "资讯",
        "GLOBAL" to "外盘",

        //（此前集思录与基金三条自有客户端腿在仪表板上无处可显示）。
        "BOND" to "转债",
        "FUND" to "基金",
        // 2026-12-22（R11 审计 P1）：`Dataset.SCREEN("条件选股")` 加档时**只改了枚举**，
        // 这张清单没跟着加，于是 tdx / em-push2 / ths-wencai 三条条件选股腿在仪表盘上整页缺失。
        "SCREEN" to "条件选股",
    )

    var previewSeed: Boolean = false

    /**
     * 预览器专用：仪表盘初始停在哪一页（`null` = 第一页）。真机恒 null。
     *
     * 为什么需要：出图要能核校"未使用那一段"与"某个腿多的页"，而 `segmented` 的选中态
     * 一旦停在第一页，截图就只能看到第一页（此前只能靠手工点）。
     */
    var previewPage: String? = null

    /** 界面据此在图上标「预览种子数据」；真机恒 false。 */
    val seededForPreview: Boolean get() = previewSeed

    fun points(): List<ScatterPoint> {
        if (previewSeed) seedForPreview()
        val groups = runCatching { SourceAdmin.legs() }.getOrNull().orEmpty()
        // 桶（源:类别）→ 它服务的数据集。为什么按桶而不是按源：`us:quotes` 这一个桶同时供

        // 否则只会在报价页等半天、然后去指数页报同一个 bug。
        val bucketDatasets = LinkedHashMap<String, LinkedHashSet<String>>()
        for (group in groups) {
            val short = shortDatasetName(group.datasetLabel)
            for (leg in group.legs) {
                bucketDatasets.getOrPut(leg.bucket) { LinkedHashSet() }
                    .add(short.ifEmpty { group.datasetLabel })
            }
        }
        return groups.flatMap { group ->
            val short = shortDatasetName(group.datasetLabel)
            group.legs.map { leg ->
                val usableReason = leg.usableReason?.takeIf { it.isNotBlank() }
                val rejectReason = leg.rejectReason?.takeIf { it.isNotBlank() }
                ScatterPoint(
                    id = leg.id,
                    tier = tierOf(leg.tier, leg.transport),
                    label = if (short.isEmpty()) shortLabel(leg.label) else "${shortLabel(leg.label)} · $short",
                    requests = leg.requests,
                    // 数据层的 `hitRate` 是 **0..1 的小数**（`wins / (requests − hedged)`，见
                    // `SourceAdmin.legs()` 的 `legOf`：分母要扣掉"同批另一条腿先赢"的批次，
                    // 否则一条按天更新、永远排第二的腿会看起来像"50% 命中"），图上是百分数，
                    // 所以这里 ×100 —— perf 的口头描述写成 0..100，
                    // 按那个直接用会把 4.76% 画成 0.05%（`ScatterProbe` 有断言盯着这一步）。
                    // 分母为 0 时数据层给 -1，原样透传：别把"从没被调用"折成 0%（那是"全失败"）。
                    hitRate = if (leg.hitRate < 0.0) -1.0 else (leg.hitRate * 100.0).coerceIn(0.0, 100.0),
                    avgMs = leg.avgMs,
                    refused = leg.refused,
                    dataset = group.dataset,
                    datasetLabel = short.ifEmpty { group.datasetLabel },
                    reason = rejectReason ?: usableReason,
                    usableReason = usableReason,
                    cooldownMs = leg.cooldownMs,
                    affects = bucketDatasets[leg.bucket].orEmpty()
                        .filter { it != short.ifEmpty { group.datasetLabel } },
                    reasonKind = classifyReason(usableReason, rejectReason, leg.cooldownMs, leg.usable),
                    origin = leg.origin,
                    note = leg.note,
                    hedged = leg.hedged,
                    wins = leg.wins,
                )
            }
        }
    }


    internal fun classifyReason(
        usableReason: String?,
        rejectReason: String?,
        cooldownMs: Long,
        usable: Boolean,
    ): ScatterReason {
        val text = (usableReason.orEmpty() + " " + rejectReason.orEmpty())
        fun has(vararg keys: String) = keys.any { text.contains(it, ignoreCase = true) }
        if (has("停用", "已关闭", "关闭该源")) return ScatterReason.DISABLED
        if (has("未配置", "没有 Key", "未填", "缺 Key")) return ScatterReason.NO_KEY
        if (cooldownMs > 0L) return ScatterReason.COOLDOWN
        if (has("限速", "429", "QPS", "配额", "频率", "太频繁")) return ScatterReason.RATE_LIMIT
        if (has("403", "WAF", "拒绝访问", "被拦", "Forbidden", "RST")) return ScatterReason.BLOCKED
        if (has("解析", "字段", "格式", "parse", "空数组", "rows=0")) return ScatterReason.PARSE
        if (!usable) return ScatterReason.FAILED
        // 能发的时候也可能"最近失败过"：那时只报原因分类，不当成不可用。
        return if (rejectReason != null) ScatterReason.FAILED else ScatterReason.NONE
    }

    /**
     * 分层读数据层两个字段：`transport`（`"tcp"` / `"key"` / `"http"`，来自 `SourceSpec`）
     * 与 `tier`（`KEY` / `PRIMARY` / `BACKUP`；代码腿是空串）。
     *
     * 判定顺序：
     * 1. `tier == BACKUP` → [ScatterTier.BACKUP]（T2 也是 http，但"只顶一次"是该优先表达的性质）；
     * 2. `transport` 决定 T1 内部三档：`tcp` → 本地、`key` → Key、`http` → HTTP；
     * 3. `transport` 缺失时才退到 `tier`（`KEY` → Key、`PRIMARY` → HTTP），不猜具体是哪个源；
     * 4. 都没有 → [ScatterTier.NONE]，**不许**默认成 BACKUP（那会把"没有统计"画成"是备选"）。
     */
    private fun tierOf(tier: String, transport: String = ""): ScatterTier {
        val t = tier.trim().uppercase()
        // 「吃自己的连接」优先于 tier：`pingzhong` 是 BACKUP 同时也是 local-client，
        // 先判 BACKUP 会让同一页上三条基金腿出现两种徽章（「备用」+「客户端」），
        // 而它们**都不经闸门**——徽章的意义是"它在排队吗"，不是"它在第几层"。
        if (transport.trim().lowercase() == "local-client") return ScatterTier.CLIENT
        if (t == "BACKUP") return ScatterTier.BACKUP
        return when (transport.trim().lowercase()) {
            "tcp" -> ScatterTier.LOCAL
            "key" -> ScatterTier.KEY
            "http" -> ScatterTier.HTTP
            "local-client" -> ScatterTier.CLIENT
            else -> when (t) {
                "KEY" -> ScatterTier.KEY
                "PRIMARY" -> ScatterTier.HTTP
                else -> ScatterTier.NONE
            }
        }
    }

    /**
     * 源短名：数据层的 `label` 是给腿表/诊断用的长名（「腾讯行情（qt.gtimg.cn）」、
     * 「东方财富 push2 实时行情（ulist/clist/stock）」），画在散点上会把相邻标签挤爆。
     * 这里只做**截断**，不改写：括号内容删掉，空格后的修饰词也去掉。
     */
    private fun shortLabel(label: String): String = label
        .substringBefore('（')
        .substringBefore('(')
        .takeWhile { it != ' ' }
        .ifBlank { label }

    /** 「报价」「K 线」这种短名；数据层给的是「自选/行情报价」这类长名，点标签放不下。 */
    private fun shortDatasetName(label: String): String = when {
        label.contains("报价") || label.contains("行情") -> "报价"
        label.contains("K 线") || label.contains("K线") -> "K线"
        label.contains("分时") -> "分时"
        label.contains("榜单") || label.contains("排") -> "榜单"
        label.contains("板块") -> "板块"
        label.contains("资讯") || label.contains("新闻") -> "资讯"
        label.contains("外盘") || label.contains("全球") -> "外盘"
        label.contains("选股") || label.contains("扫描") -> "选股"
        else -> ""
    }

    /**
     * 预览种子：**用数据层自己的上报接口**灌计数，之后照常读腿表 —— 口径与真机完全一致。
     *
     * 幂等（只灌一次）：`SourceScheduler.report` 会触发冷却与日志，重复灌会把数字翻倍。
     * 四类形态各来一条，样张要能看出"高命中、低命中、全失败、未使用"。
     */
    private var seeded = false

    private fun seedForPreview() {
        if (seeded) return
        seeded = true
        // 种子逻辑在数据层（`SourceAdmin.seedDemo()`）：限速器计数是数据层私有状态，
        // UI 直接 `SourceScheduler.report/recordWin` 会绕过节流语义（arch-check 有门拦）。
        com.ceres.data.SourceAdmin.seedDemo()
    }

}
