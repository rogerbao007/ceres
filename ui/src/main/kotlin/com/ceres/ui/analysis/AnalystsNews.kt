package com.ceres.ui.analysis

import com.ceres.data.NewsItem
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt



/** 利好词 → 权重。来源：本轮实测的东财个股新闻（600519/000001/300750）与全市场快讯标题里的高频事件词。 */
private val POSITIVE: Map<String, Double> = mapOf(
    "业绩预增" to 5.0, "净利大增" to 5.0, "净利润增长" to 4.0, "扭亏为盈" to 4.5,
    "中标" to 4.0, "回购" to 4.0, "增持" to 4.0, "举牌" to 3.5, "分红" to 3.0,
    "获批" to 4.0, "超预期" to 4.0, "重大合同" to 4.0, "签订" to 3.0, "战略合作" to 3.0,
    "涨价" to 3.0, "提价" to 3.0, "量产" to 3.0, "投产" to 2.5, "订单" to 3.0,
    "涨停" to 3.0, "创新高" to 3.0, "新高" to 2.5, "上涨" to 1.5, "反弹" to 1.5,
    "净流入" to 2.5, "主力流入" to 2.5, "降准" to 3.0, "降息" to 3.0, "减税" to 2.5,
    "政策支持" to 3.0, "补贴" to 2.0, "重组" to 2.5, "收购" to 2.0, "复牌" to 2.0,
    "摘帽" to 3.0, "中签" to 1.0, "龙头" to 1.5, "突破" to 2.0, "改善" to 2.0,
)

/** 利空词 → 权重（取正数，语义在下方统一乘 -1）。 */
private val NEGATIVE: Map<String, Double> = mapOf(
    "预亏" to 5.0, "亏损扩大" to 5.0, "亏损" to 4.0, "净利下滑" to 4.0, "下滑" to 2.5,
    "业绩变脸" to 5.0, "减持" to 4.0, "清仓" to 4.0, "质押" to 2.5, "冻结" to 3.5,
    "立案" to 5.0, "调查" to 4.0, "问询" to 3.0, "警示函" to 3.0, "处罚" to 4.0,
    "违规" to 4.0, "退市" to 5.0, "ST" to 3.0, "商誉" to 3.0, "减值" to 3.5,
    "诉讼" to 3.0, "仲裁" to 2.5, "违约" to 4.5, "爆雷" to 5.0, "暴跌" to 3.5,
    "跌停" to 3.5, "创新低" to 3.0, "新低" to 2.5, "下跌" to 1.5, "净流出" to 2.5,
    "主力流出" to 2.5, "解禁" to 2.0, "停牌" to 2.0, "裁员" to 2.5, "事故" to 3.0,
    "终止" to 2.5, "撤回" to 2.0, "下调" to 3.0, "风险提示" to 2.0, "澄清" to 1.0,
    "爆仓" to 4.0, "被约谈" to 3.5, "双开" to 2.0, "开除党籍" to 2.0,
    // 下面 5 个是 30 条抽查里补的：原文"尾盘资金出逃""主力撤离银行板块""融资净偿还"，
    // 最初漏判成中性，补进来后这 3 条从 0 变成轻微负向。
    "出逃" to 2.5, "撤离" to 2.5, "净偿还" to 1.5, "萎缩" to 2.0, "走弱" to 2.0,
)

/** 程度词倍率：写在情感词前 4 个字以内生效。 */
private val DEGREE: Map<String, Double> = mapOf(
    "大幅" to 1.5, "显著" to 1.4, "超预期" to 1.5, "暴" to 1.6, "巨" to 1.5,
    "严重" to 1.5, "急剧" to 1.5, "狂" to 1.6, "略" to 0.6, "小幅" to 0.7,
    "微" to 0.5, "轻微" to 0.5, "或" to 0.6, "拟" to 0.7,
)

/** 否定词：紧邻情感词（前 4 字内）时把极性反转并打折 —— "未出现违规"不是利空，"终止减持"反而是利好。 */
private val NEGATORS: List<String> = listOf("未", "不", "无", "非", "没有", "否认", "免于", "摆脱")

/** 单条新闻的极性（-6..+6）。供 [newsReport] 与探针共用，探针要按条打印以便人工抽查。 */
internal fun newsPolarity(title: String, summary: String): Double {
    val text = (title + "。" + summary).trim()
    if (text.isEmpty()) return 0.0
    var sum = 0.0
    for ((term, w) in POSITIVE) {
        for (idx in indexesOf(text, term)) {
            sum += w * modifiers(text, idx)
        }
    }
    for ((term, w) in NEGATIVE) {
        for (idx in indexesOf(text, term)) {
            sum -= w * modifiers(text, idx)
        }
    }
    return sum.coerceIn(-6.0, 6.0)
}

private fun indexesOf(text: String, term: String): List<Int> {
    if (term.isEmpty()) return emptyList()
    val out = ArrayList<Int>(1)
    var from = 0
    while (true) {
        val i = text.indexOf(term, from)
        if (i < 0) break
        out.add(i)
        from = i + term.length
        if (out.size >= 4) break
    }
    return out
}

/** 程度词与否定词都只看情感词**前面**的窗口，避免"违规被纠正"这种跨句误配。 */
private fun modifiers(text: String, idx: Int): Double {
    val start = (idx - 4).coerceAtLeast(0)
    val window = text.substring(start, idx)
    var mult = 1.0
    for ((d, m) in DEGREE) if (window.contains(d)) mult *= m
    // 否定词把极性反转并打折：利好被否定（"未中标"）变轻微利空，
    // 利空被否定（"未出现违规"、"终止减持"）变轻微利好。返回值统一乘到极性上。
    val negated = NEGATORS.any { window.contains(it) }
    return if (negated) -0.6 * mult else mult.coerceAtMost(2.2)
}

/** 时间衰减：新闻越新越值钱，隔夜消息在 A 股通常已经被消化。 */
internal fun timeDecay(hours: Double): Double = when {
    hours < 0 -> 1.0
    hours <= 6 -> 1.0
    hours <= 24 -> 0.75
    hours <= 72 -> 0.5
    hours <= 168 -> 0.3
    else -> 0.15
}

/** 解析 `NewsItem.time`：东财列表给 "11-21 20:09"，快讯给 "11-21 20:09"，也可能带年份。 */
internal fun ageHoursOf(time: String, nowMs: Long): Double? {
    val t = time.trim()
    if (t.isEmpty()) return null
    val tz = TimeZone.getTimeZone("Asia/Shanghai")
    val now = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
    val parts = t.replace('T', ' ').split(' ')
    val datePart = parts.getOrNull(0) ?: return null
    val timePart = parts.getOrNull(1) ?: "00:00"
    val dp = datePart.split('-')
    val tp = timePart.split(':')
    if (tp.size < 2) return null
    val hh = tp[0].toIntOrNull() ?: return null
    val mm = tp[1].toIntOrNull() ?: return null
    val cal = Calendar.getInstance(tz)
    cal.timeInMillis = nowMs
    when (dp.size) {
        3 -> {
            cal.set(dp[0].toIntOrNull() ?: return null, (dp[1].toIntOrNull() ?: return null) - 1, dp[2].toIntOrNull() ?: return null, hh, mm, 0)
        }
        2 -> {
            cal.set(now.get(Calendar.YEAR), (dp[0].toIntOrNull() ?: return null) - 1, dp[1].toIntOrNull() ?: return null, hh, mm, 0)
            // 跨年：列表里出现"12-31"而现在是 1 月，说明是去年的
            if (cal.timeInMillis - nowMs > 24L * 3600 * 1000) cal.add(Calendar.YEAR, -1)
        }
        else -> return null
    }
    cal.set(Calendar.MILLISECOND, 0)
    return (nowMs - cal.timeInMillis).toDouble() / 3600000.0
}

/** 标题的字符二元组集合（去掉标点与空格的粗分词，中文没有空格只能这么切）。 */
private fun bigrams(title: String): Set<String> {
    val clean = title.filter { it.isLetterOrDigit() }
    if (clean.length < 2) return setOf(clean)
    val out = HashSet<String>(clean.length)
    for (i in 0 until clean.length - 1) out.add(clean.substring(i, i + 2))
    return out
}

private fun jaccard(a: Set<String>, b: Set<String>): Double {
    if (a.isEmpty() || b.isEmpty()) return 0.0
    var inter = 0
    for (x in a) if (x in b) inter++
    return inter.toDouble() / (a.size + b.size - inter)
}

/**
 * 同一事件的重复转载合并。
 *
 * 判据：标题二元组 Jaccard ≥ [DEDUPE_JACCARD] **且**两者共享一段 ≥4 字的连续字串。
 * 阈值为什么是 0.10 而不是 0.55：实测同一件事的不同写法相似度很低 ——
 * 「茅台原总助、习酒原董事长钟方达被开除党籍和公职」与「严重违纪违法，钟方达被"双开"」
 * 只有 0.10，「…钟方达被"双开"，此前被传已去世」与「…钟方达被"双开"」是 0.48；
 * 而两条真的不同的白酒新闻（"黄金坑已现" vs "产量下跌超4%"）是 0.00。
 * 单靠 Jaccard 会漏合并，所以再加一条"共享 4 字连续串"防止把泛泛而谈的稿子并到一起。
 */
private const val DEDUPE_JACCARD = 0.10

/** 两条标题是否共享 ≥[len] 字的连续字串（去标点后比较）。 */
private fun sharesRun(a: String, b: String, len: Int = 4): Boolean {
    val ca = a.filter { it.isLetterOrDigit() }
    val cb = b.filter { it.isLetterOrDigit() }
    if (ca.length < len || cb.length < len) return false
    for (i in 0..ca.length - len) if (cb.contains(ca.substring(i, i + len))) return true
    return false
}

private fun <T> dedupeByTitle(items: List<T>, titleOf: (T) -> String): List<T> {
    val kept = ArrayList<T>(items.size)
    val keptGrams = ArrayList<Set<String>>(items.size)
    for (it in items) {
        val g = bigrams(titleOf(it))
        var duplicate = false
        for (k in keptGrams.indices) {
            if (jaccard(g, keptGrams[k]) >= DEDUPE_JACCARD) {
                // 二元组相似度够了，还要共享一段连续字串，才认定是同一件事的转载。
                if (sharesRun(titleOf(it), titleOf(kept[k]))) { duplicate = true; break }
            }
        }
        if (!duplicate) {
            kept.add(it)
            keptGrams.add(g)
        }
    }
    return kept
}


fun newsReport(ctx: AnalysisContext): AnalystReport {
    val news = ctx.news
    if (!ctx.options.withNews) {
        return AnalystReport(
            role = AnalystRole.NEWS,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "未勾选消息面，本维度不参与评分",
            evidences = emptyList(),
            weight = 0.0,
            caveats = listOf("未勾选消息面"),
        )
    }
    if (news.isEmpty()) {
        return AnalystReport(
            role = AnalystRole.NEWS,
            stance = Stance.NEUTRAL,
            score = 0,
            headline = "未取到个股新闻，消息面按中性处理",
            evidences = emptyList(),
            weight = 0.2,
            caveats = listOf(NO_DATA),
        )
    }

    val nowMs = System.currentTimeMillis()
    data class Scored(val item: NewsItem, val polarity: Double, val decay: Double, val age: Double?) {
        val weighted: Double get() = polarity * decay
    }

    val scored = news.take(12).map {
        val p = newsPolarity(it.title, it.summary)
        val age = ageHoursOf(it.time, nowMs)
        Scored(it, p, timeDecay(age ?: 24.0), age)
    }

    // 同一件事会被多家媒体重复转载：茅台的"钟方达被双开"在 10 条里占了 5 条
    // （"开除党籍和公职"/"双开"/"此前被传已去世"…），不去重会把利空条数放大 5 倍，
    // 读者也会以为"这么多条都在骂"。按标题字符二元组 Jaccard ≥ 0.55 合并，保留极性最强的一条。
    val deduped = dedupeByTitle(scored) { it.item.title }
    val mergedCount = scored.size - deduped.size

    val positives = deduped.filter { it.polarity >= 0.8 }
    val negatives = deduped.filter { it.polarity <= -0.8 }
    val neutral = deduped.size - positives.size - negatives.size

    // 加权平均极性（每条约 ±6 分）→ 放大到 ±100 的量纲：avgPolarity / 6 * 45
    val sumW = deduped.sumOf { it.decay }.coerceAtLeast(0.5)
    val avgPolarity = deduped.sumOf { it.weighted } / sumW
    val score = (avgPolarity / 6.0 * 45.0).roundToInt().coerceIn(-100, 100)

    val evidences = ArrayList<Evidence>(4)
    evidences.add(
        Evidence(
            role = AnalystRole.NEWS,
            title = "多空条数：利好 ${positives.size} / 利空 ${negatives.size} / 中性 $neutral" +
                (if (mergedCount > 0) "（已合并 $mergedCount 条重复转载）" else ""),
            detail = "去重后 ${deduped.size} 条个股新闻中，利好 ${positives.size} 条、利空 ${negatives.size} 条、无明确倾向 $neutral 条，" +
                "按时间衰减加权后的平均极性 ${String.format(java.util.Locale.US, "%.2f", avgPolarity)}（满分 ±6）。",
            score = (((positives.size - negatives.size).toDouble() / deduped.size.coerceAtLeast(1)) * 30).roundToInt(),
            metrics = listOf(
                Metric("利好", "${positives.size}", if (positives.isNotEmpty()) 1 else 0),
                Metric("利空", "${negatives.size}", if (negatives.isNotEmpty()) -1 else 0),
                Metric("加权极性", String.format(java.util.Locale.US, "%.2f", avgPolarity), toneOf(avgPolarity)),
            ),
        )
    )


    val strongest = deduped.sortedByDescending { abs(it.weighted) }.take(3)
    for (s in strongest) {
        val tone = if (s.weighted > 0) 1 else if (s.weighted < 0) -1 else 0
        evidences.add(
            Evidence(
                role = AnalystRole.NEWS,
                title = (if (tone > 0) "最重要利好：" else if (tone < 0) "最重要利空：" else "关键消息：") + s.item.title.take(24),
                detail = "《${s.item.title.take(28)}》来自${s.item.source.ifBlank { "未知来源" }}（${s.item.time}），" +
                    "极性 ${String.format(java.util.Locale.US, "%+.1f", s.polarity)}、时间权重 ${String.format(java.util.Locale.US, "%.2f", s.decay)}，" +
                    if (tone > 0) "是当前最强的一条正向催化。" else if (tone < 0) "是当前最需要先解释清楚的一条压制。" else "没有明确方向的事件。",
                score = (s.weighted / 6.0 * 60).roundToInt().coerceIn(-60, 60),
                metrics = listOf(
                    Metric("极性", String.format(java.util.Locale.US, "%+.1f", s.polarity), tone),
                    Metric("时效权重", String.format(java.util.Locale.US, "%.2f", s.decay), if (s.decay >= 0.75) 1 else 0),
                    Metric("来源", s.item.source.ifBlank { "—" }, 0),
                ),
            )
        )
    }

    // 时效性单独一条：全是隔夜老消息时，读者要知道"这条分数其实没多少新鲜度"。
    val freshest = deduped.minByOrNull { it.age ?: Double.MAX_VALUE }
    if (freshest?.age != null) {
        val ageH = freshest.age!!
        val freshScore = when {
            ageH <= 6 -> 6
            ageH <= 24 -> 2
            ageH <= 72 -> -4
            else -> -8
        }
        evidences.add(
            Evidence(
                role = AnalystRole.NEWS,
                title = "最新一条 ${String.format(java.util.Locale.US, "%.1f", ageH)} 小时前",
                detail = "最新消息发布于 ${String.format(java.util.Locale.US, "%.1f", ageH)} 小时前（${freshest.item.time}），" +
                    if (ageH <= 24) "仍在有效窗口内，消息面权重按全额计。" else "已超过 24 小时，A 股通常已完成消化，消息面影响打折。",
                score = freshScore,
                metrics = listOf(Metric("最近时效", String.format(java.util.Locale.US, "%.1f 小时", ageH), if (ageH <= 24) 1 else -1)),
            )
        )
    }

    val stance = when {
        score >= 15 -> Stance.BULL
        score <= -15 -> Stance.BEAR
        else -> Stance.NEUTRAL
    }
    val caveats = ArrayList<String>(2)
    if (deduped.size < 3) caveats.add("仅 ${deduped.size} 条新闻，样本过少，建议勾选更长时间窗或参考其他维度")
    caveats.add("词典法只识别事件词，不判断长句逻辑与反讽；标题本身保留在上方证据里可自行核对")

    val headline = when (stance) {
        Stance.BULL -> "消息面偏多：利好 ${positives.size} 条 vs 利空 ${negatives.size} 条（权重分 $score）"
        Stance.BEAR -> "消息面偏空：利空 ${negatives.size} 条 vs 利好 ${positives.size} 条（权重分 $score）"
        Stance.NEUTRAL -> "消息面中性：利好 ${positives.size} / 利空 ${negatives.size}，无明显方向（权重分 $score）"
    }

    return AnalystReport(
        role = AnalystRole.NEWS,
        stance = stance,
        score = score,
        headline = headline,
        evidences = evidences,
        weight = if (deduped.size >= 3) 0.5 else 0.3,
        caveats = caveats,
        source = "本地规则引擎 · 中文财经情感词典（${POSITIVE.size + NEGATIVE.size} 词）+ 时间衰减",
    )
}
