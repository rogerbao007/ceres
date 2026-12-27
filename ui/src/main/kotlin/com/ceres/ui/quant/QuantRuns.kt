package com.ceres.ui.quant

import com.ceres.ui.data.WatchlistKvStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ceres.ui.data.WatchlistStorage


/** 把筛选条件写成一行人话（历史列表与分享共用；空条件不写，避免满屏默认值）。 */
/**
 * 一次筛选的**条件原文**（历史记录里那行小字）。
 *
 * 2026-12-05 修：原先这里**另写了一套**摘要（只认旧 8 轴 + 板块 + limit），
 * 而同一个 `ScreenFilter` 已经有 `Strategy.kt` 的 `summary()` 在认全部 30 多个轴
 * （含长线的 ROE/股息/现金流、中线的 MA20 斜率/相对强度、v5 十个历史 K 线轴）。
 * 两套实现并存的结果是：落盘的历史里「条件」与真实跑的条件不是一回事——
 * 长线档一条 13 轴的条件，在历史里只剩「PE≤25 · 市值≥100亿 · 距高≤-35%」三条，
 * 剩下 10 条**整批消失**。将来核对"当时到底按什么筛的"时，这份记录是错的。
 *
 * 现在直接转发 `summary()`（唯一实现处），本函数只负责加「取前 N 只」这一句尾。
 */
fun com.ceres.data.ScreenFilter.summaryText(): String {
    val body = summary()
    return body + " · 取前 $limit 只"
}

/**
 * 量化历史的条件摘要口径：**固定 `Locale.ROOT`**（同 `Units` 格式化一节第 3 条）。
 * 这些文本会随 `quant.runs.v1` 落盘并被"按同样条件重跑"比对，de/fr 的逗号小数会写出
 * `PE 0,5~15` 这种永不匹配的条件。
 */
private fun fmtNum(v: Double): String =
    if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", v)

private fun fmtYi(v: Double): String {
    val yi = v / 1e8
    return if (yi == yi.toLong().toDouble()) yi.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", yi)
}

object QuantRuns {

    const val MAX = 20
    const val KEY = "quant.runs.v1"
    private const val SEP = "|"

    /** 一次筛选记录。 */
    data class Run(
        val atMs: Long,
        val modeLabel: String,
        val strategyId: String,
        val strategyLabel: String,
        val filterText: String,
        val hits: Int,
        val shown: Int,
        val fullScan: Boolean,
        val elapsedMs: Long,
    ) {
        fun line(): String = buildString {
            append(AnalysisTime.fmt(atMs)).append(" · ").append(modeLabel).append(" · ").append(strategyLabel)
            append(" · 命中 ").append(hits)
            if (shown in 1 until hits) append("（显示前 ").append(shown).append("）")
            append(if (fullScan) " · 全市场" else " · 取样")
            if (elapsedMs > 0) append(" · ").append(elapsedMs).append("ms")
            if (filterText.isNotBlank()) append("\n").append(filterText)
        }
    }

    private var kv: WatchlistKvStore? = null
    private val memory = ArrayList<Run>()

    /** 外部写入版本号（UI 审计 UI-B-120）：备份恢复后跑批记录要重读，不能留旧值。 */
    var revision by mutableStateOf(0)
        private set

    fun notifyExternalWrite() {
        memory.clear()
        revision++
    }

    fun install(store: WatchlistKvStore?) {
        kv = store
    }

    private fun store(): WatchlistKvStore? = kv ?: WatchlistStorage.kv

    fun record(run: Run) {
        val list = ArrayList(all())
        // 同一策略 10 分钟内重复跑不刷屏：更新**最近一条同策略**记录并把它挪到最前。
        // 以前只比 `list.firstOrNull()`，A→B→A 这种来回切换会留下两条 A（1.9.34 修）。
        val idx = list.indexOfFirst { it.strategyId == run.strategyId && run.atMs - it.atMs < 600_000 }
        if (idx >= 0) {
            list.removeAt(idx)
            list.add(0, run)
        } else {
            list.add(0, run)
        }
        while (list.size > MAX) list.removeAt(list.size - 1)
        save(list)
    }

    fun all(): List<Run> {
        val s = store()
        val raw = if (s != null) runCatching { s.get(KEY) }.getOrNull() else null
        if (raw.isNullOrBlank()) return memory.toList()
        return raw.lineSequence().mapNotNull { decode(it) }.take(MAX).toList()
    }

    fun clear() {
        memory.clear()
        store()?.let { s -> runCatching { s.put(KEY, "") } }
    }

    fun seedForPreview(list: List<Run>) {
        memory.clear(); memory.addAll(list); save(list)
    }

    private fun save(list: List<Run>) {
        memory.clear(); memory.addAll(list)
        val text = list.joinToString("\n") { encode(it) }
        store()?.let { s -> runCatching { s.put(KEY, text) } }
    }

    private fun encode(r: Run): String = listOf(
        r.atMs.toString(), r.modeLabel, r.strategyId, r.strategyLabel,
        r.filterText, r.hits.toString(), r.shown.toString(),
        if (r.fullScan) "1" else "0", r.elapsedMs.toString(),
    ).joinToString(SEP) { it.replace("|", "∣").replace("\n", " ") }

    private fun decode(line: String): Run? {
        val p = line.split('|')
        if (p.size < 9) return null
        return runCatching {
            Run(
                atMs = p[0].toLongOrNull() ?: 0L,
                modeLabel = p[1], strategyId = p[2], strategyLabel = p[3],
                filterText = p[4], hits = p[5].toIntOrNull() ?: 0,
                shown = p[6].toIntOrNull() ?: 0, fullScan = p[7] == "1",
                elapsedMs = p[8].toLongOrNull() ?: 0L,
            )
        }.getOrNull()
    }
}

/** 时间格式化（量化历史与分析简报共用一个，避免两处口径不一致）。 */
internal object AnalysisTime {
    fun fmt(ms: Long): String {
        if (ms <= 0) return "时间未知"
        // R9-TZ：`Calendar.getInstance()` 是设备时区（GMT 真机整页时刻错 8 小时）。
        // 与"现在"的同日比较也必须在市场时区里做，否则"今天"会跨日误判。
        val c = java.util.Calendar.getInstance(com.ceres.data.clock.MarketClock.ZONE).apply { timeInMillis = ms }
        val now = java.util.Calendar.getInstance(com.ceres.data.clock.MarketClock.ZONE)
        val hh = c.get(java.util.Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val mm = c.get(java.util.Calendar.MINUTE).toString().padStart(2, '0')
        val sameDay = c.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
            c.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR)
        if (sameDay) return "今天 $hh:$mm"
        val mo = (c.get(java.util.Calendar.MONTH) + 1).toString().padStart(2, '0')
        val da = c.get(java.util.Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
        return "$mo-$da $hh:$mm"
    }
}
