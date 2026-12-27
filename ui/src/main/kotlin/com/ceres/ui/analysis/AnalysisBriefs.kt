package com.ceres.ui.analysis

import com.ceres.ui.data.WatchlistKvStore
import com.ceres.ui.data.WatchlistStorage


object AnalysisBriefs {

    /** 最多留这么多条（设置里「保留历史」上限 30，这里再兜一道，防止旧版本写脏）。 */
    const val MAX = 30

    const val KEY = "analysis.briefs.v1"


    data class Brief(
        val id: String,
        val atMs: Long,
        val scopeLabel: String,
        val depthLabel: String,
        val action: String,
        val confidence: Int,
        val headline: String,
        val analystLines: List<String>,
        val targetLines: List<String>,
        val elapsedMs: Long,
    ) {
        /** 详情页/分享用的纯文本（也能直接贴给 AI 看）。 */
        fun toText(): String = buildString {
            appendLine("$scopeLabel · $depthLabel")
            appendLine(fmtTime(atMs) + if (elapsedMs > 0) " · 耗时 ${elapsedMs / 1000.0}s" else "")
            appendLine()
            appendLine("结论：$action" + if (confidence > 0) "（信心 $confidence/100）" else "")
            if (headline.isNotBlank()) appendLine(headline)
            if (analystLines.isNotEmpty()) {
                appendLine()
                appendLine("分析师：")
                analystLines.forEach { appendLine("· $it") }
            }
            if (targetLines.isNotEmpty()) {
                appendLine()
                appendLine("逐标的：")
                targetLines.forEach { appendLine("· $it") }
            }
        }
    }

    private var kv: WatchlistKvStore? = null

    /** 没有 kv（桌面预览/单元测试）时的内存兜底，保证同一套代码两条路都能用。 */
    private val memory = ArrayList<Brief>()

    fun install(store: WatchlistKvStore?) {
        kv = store
    }

    private fun store(): WatchlistKvStore? = kv ?: WatchlistStorage.kv

    /** 从完整报告抽一条简报（字段缺失就用空串/0，不编）。 */
    fun of(report: AnalysisReport): Brief {
        val d = report.decision
        val action = d?.rating?.label ?: "无结论"
        val head = d?.summary?.trim().orEmpty()
            .ifBlank { report.trade?.reasoning?.trim().orEmpty() }
            .ifBlank { report.plan?.rationale?.trim().orEmpty() }
        val req = report.request
        return Brief(
            id = report.id,
            atMs = report.createdAtMs,
            scopeLabel = scopeText(req),
            depthLabel = req.options.depth.label,
            action = action,
            confidence = d?.confidence ?: 0,
            headline = head.take(220),
            analystLines = report.analysts.take(6).map { a ->
                "${a.role.label}：${a.stance.label} ${a.score} — ${a.headline.trim().take(60)}"
            },
            targetLines = report.perTarget.take(12).map { t ->
                "${t.name} → ${t.decision.rating.label}" +
                    if (t.decision.confidence > 0) "（信心 ${t.decision.confidence}）" else ""
            },
            elapsedMs = report.elapsedMs,
        )
    }

    /** 范围文案：板块分析带上板块名，个股/自选带只数（都不编数字）。 */
    private fun scopeText(req: AnalysisRequest): String = when (req.scope) {
        AnalysisScope.BOARD -> req.boardName?.takeIf { it.isNotBlank() }?.let { "板块 · $it" } ?: "板块分析"
        AnalysisScope.STOCK -> "个股 · " + req.secids.size + " 只"
        AnalysisScope.WATCHLIST -> "自选 · " + req.secids.size + " 只"
        AnalysisScope.MARKET -> "行情"
        // 与自选档形状相同（都是"一批标的"），文案分开写是为了让历史面板能看出这批从哪来
        AnalysisScope.QUANT -> "量化 · " + req.secids.size + " 只"
    }


    fun add(brief: Brief, cap: Int) {
        if (cap <= 0) {
            clear()
            return
        }
        val list = ArrayList(all())
        list.removeAll { it.id == brief.id }
        list.add(0, brief)
        while (list.size > cap.coerceAtMost(MAX)) list.removeAt(list.size - 1)
        save(list)
    }

    fun all(): List<Brief> {
        val s = store()
        // 没有 store（桌面预览/探针）才回落到内存。**有 store 但读回空就是真的空**——
        // 以前这里也回落到 memory，于是"只写了内存没落盘"这件事被内存副本掩盖，
        // 探针读到 45 条却一条都不在盘上（PersistProbe 的反向断言正是为抓这个）。
        if (s == null) return memory.toList()
        val raw = runCatching { s.get(KEY) }.getOrNull()
        if (raw.isNullOrBlank()) return emptyList()
        val out = raw.lineSequence().mapNotNull { decode(it) }.take(MAX).toList()
        return out
    }

    fun get(id: String): Brief? = all().firstOrNull { it.id == id }

    fun remove(id: String) = save(all().filterNot { it.id == id })

    fun clear() {
        memory.clear()
        store()?.let { s -> runCatching { s.put(KEY, "") } }
    }

    /** 预览用：三条样例（**明确标"预览样例"**，不会被误当成真实分析过）。 */
    fun previewSeed(nowMs: Long) {
        val t = nowMs
        seedForPreview(
            listOf(
                Brief(
                    id = "preview-1", atMs = t, scopeLabel = "个股 · 1 只", depthLabel = "标准",
                    action = "买入", confidence = 62,
                    headline = "（预览样例）缩量回踩 20 日均线后放量，主力资金三日净流入 2.4 亿，量价配合成立。",
                    analystLines = listOf("技术面：偏多 38 — 站回 MA20 且 MACD 金叉", "资金面：偏多 45 — 主力净占比 6.8%"),
                    targetLines = listOf("贵州茅台 → 买入（信心 62）"), elapsedMs = 1580,
                ),
                Brief(
                    id = "preview-2", atMs = t - 3_600_000L, scopeLabel = "板块 · 半导体", depthLabel = "深度",
                    action = "观望", confidence = 41,
                    headline = "（预览样例）板块资金分歧：龙头净流入、二线持续净流出，指数上行但宽度不足。",
                    analystLines = listOf("技术面：偏多 30 — 板块指数新高", "资金面：中性 2 — 龙头与二线背离"),
                    targetLines = listOf("中芯国际 → 增持（信心 55）", "北方华创 → 观望（信心 40）"),
                    elapsedMs = 4320,
                ),
                Brief(
                    id = "preview-3", atMs = t - 86_400_000L, scopeLabel = "自选 · 24 只", depthLabel = "快速",
                    action = "观望", confidence = 33,
                    headline = "（预览样例）自选整体中性偏弱：7 只多头、5 只空头、12 只中性。",
                    analystLines = listOf("技术面：中性 3 — 均线纠缠", "资金面：偏空 -12 — 主力连续净流出"),
                    targetLines = listOf("宁德时代 → 增持（信心 58）", "中国平安 → 减持（信心 47）"),
                    elapsedMs = 920,
                ),
            )
        )
    }

    /** 预览/探针用：直接塞内存表（不落盘）。 */
    fun seedForPreview(list: List<Brief>) {
        memory.clear()
        memory.addAll(list)
        // 有 kv 时也写进去，保证从预览进来看的是同一份
        if (store() != null) save(list)
    }

    // ------------------------------------------------------------------ 编解码

    private const val SEP = "\\|"
    private const val LF = "\\n"

    private fun save(list: List<Brief>) {
        memory.clear()
        memory.addAll(list)
        val text = list.joinToString("\n") { encode(it) }
        store()?.let { s -> runCatching { s.put(KEY, text) } }
    }

    private fun encode(b: Brief): String = listOf(
        b.id, b.atMs.toString(), b.scopeLabel, b.depthLabel, b.action,
        b.confidence.toString(), b.headline,
        b.analystLines.joinToString("\u0001"), b.targetLines.joinToString("\u0001"),
        b.elapsedMs.toString(),
    ).joinToString("|") { esc(it) }

    private fun decode(line: String): Brief? {
        val p = line.split('|').map { unesc(it) }
        if (p.size < 10) return null
        return runCatching {
            Brief(
                id = p[0], atMs = p[1].toLongOrNull() ?: 0L,
                scopeLabel = p[2], depthLabel = p[3], action = p[4],
                confidence = p[5].toIntOrNull() ?: 0, headline = p[6],
                analystLines = p[7].split("\u0001").filter { it.isNotBlank() },
                targetLines = p[8].split("\u0001").filter { it.isNotBlank() },
                elapsedMs = p[9].toLongOrNull() ?: 0L,
            )
        }.getOrNull()
    }

    // 只清洗真正会破坏结构的两类字符：字段分隔符 `|` 与换行。
    // **不要**动 \u0001 —— 它同行内多条用的分隔符，清掉就等于把分析师/逐标的列表压成一条
    // （探针 [FAIL] 简报 分析师行未丢 就是踩在这里）。
    private fun esc(s: String) = s.replace("|", "∣").replace("\n", " ")

    private fun unesc(s: String) = s

    internal fun fmtTime(ms: Long): String {
        if (ms <= 0) return "时间未知"
        // R9-TZ：设备时区 → GMT 真机整页时刻错 8 小时；同日判断也会跨日误判。
        val cal = java.util.Calendar.getInstance(com.ceres.data.clock.MarketClock.ZONE).apply { timeInMillis = ms }
        val now = java.util.Calendar.getInstance(com.ceres.data.clock.MarketClock.ZONE)
        val sameDay = cal.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
            cal.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
        val hh = cal.get(java.util.Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val mm = cal.get(java.util.Calendar.MINUTE).toString().padStart(2, '0')
        if (sameDay) return "今天 $hh:$mm"
        val mo = (cal.get(java.util.Calendar.MONTH) + 1).toString().padStart(2, '0')
        val da = cal.get(java.util.Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
        return "$mo-$da $hh:$mm"
    }
}
