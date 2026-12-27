package com.ceres.data.perf

import java.io.File


object RuntimeLog {

    /** 全局开关。设置页直接绑这个（写 true/false）。 */
    var enabled: Boolean
        get() = IOAudit.enabled
        set(v) {
            if (v) IOAudit.enable() else IOAudit.disable()
        }

    /** 慢 IO 门槛（毫秒）：超过它即使不在 UI 线程也算一条违规。 */
    var slowMs: Long = 250L


    private const val MAX_MARKS = 200

    /** 额外内容提供者（仓库层自己注册：缓存统计、增量刷新计数、健康矩阵…）。 */
    @Volatile
    private var extra: (() -> String)? = null

    fun attach(provider: () -> String) {
        extra = provider
    }

    fun clear() {
        synchronized(marks) { marks.clear() }
        IOAudit.reset()
    }


    private val marks = ArrayDeque<String>(64)

    fun i(tag: String, message: String) {
        if (!enabled) return
        val line = java.time.LocalTime.now().toString().take(8) + " " + tag + " " + message
        synchronized(marks) {
            if (marks.size >= MAX_MARKS) marks.removeFirst()
            marks.addLast(line)
        }
    }

    fun marksSnapshot(): List<String> = synchronized(marks) { marks.toList() }


    fun dump(): String {
        val sb = StringBuilder(4_096)
        sb.append("=== 开市 · 诊断日志 ===\n")
        sb.append("时间：").append(java.time.LocalDateTime.now()).append('\n')
        sb.append("设备：").append(System.getProperty("os.arch")).append(" · ")
            .append(Runtime.getRuntime().availableProcessors()).append(" 核 · 堆上限 ")
            .append(Runtime.getRuntime().maxMemory() / 1048576).append(" MB\n")
        sb.append("开关：enabled=").append(enabled).append(" · 慢 IO 门槛 ").append(slowMs).append("ms\n\n")

        sb.append("【IO 线程审计】\n")
        sb.append(IOAudit.summary()).append('\n')
        val hits = IOAudit.snapshot()
        if (hits.isEmpty()) {
            sb.append("（还没有记录：开关打开后，下一次刷新就会开始采集）\n")
        } else {
            sb.append("\n按 通道×线程：\n")
            hits.groupBy { it.kind.label to it.thread }
                .entries.sortedByDescending { it.value.size }
                .take(12)
                .forEach { (k, v) ->
                    sb.append("  ").append(k.first.padEnd(5)).append(' ').append(k.second.padEnd(28))
                        .append(v.size.toString().padStart(5)).append(" 次 · 均 ")
                        .append(String.format(java.util.Locale.US, "%.1f", v.sumOf { it.ms } / v.size)).append("ms")
                        .append(if (IOAudit.isUiThread(k.second)) "  ← UI 线程！" else "")
                        .append('\n')
                }
            val bad = hits.filter { it.main || it.ms >= slowMs }
            // 违规按**读写**判（`ioMs`），不再按总时长：真机日志里那条 2,060,938ms（34 分钟）的
            // 腾讯快照，总时长里混了排队与重试，按总时长排名会把真正的读写卡顿挤下去。
            sb.append("\n违规（UI 线程上的 IO，或读写 ≥").append(slowMs).append("ms）：").append(bad.size).append(" 条\n")
            bad.take(20).forEach {
                sb.append("  [").append(if (it.main) "P0" else "P1").append("] ")
                    .append(it.kind.label).append(' ').append(it.label)
                    .append(" · 读写 ").append(String.format(java.util.Locale.US, "%.1f", it.ioMs))
                    .append("ms（排队 ").append(String.format(java.util.Locale.US, "%.1f", it.queueMs))
                    .append(" / 重试 ").append(String.format(java.util.Locale.US, "%.1f", it.retryMs))
                    .append(" / 合计 ").append(String.format(java.util.Locale.US, "%.1f", it.ms)).append("ms）· ")
                    .append(it.thread)
                    .append(if (it.caller.isNotEmpty()) " · 来自 " + it.caller else "")
                    .append('\n')
            }
            // 排队慢这一栏单独列：它说明"不是网络慢，是我们在门口排队"，改法是加并发/改批量，不是换源。
            val queued = com.ceres.data.perf.IOAudit.queueViolations(slowMs.toDouble())
            if (queued.isNotEmpty()) {
                // 「排队」要是可核对的数字：最久等了多久 + 是哪一类数据 + 当时闸门占了几路。
                // 判读：排队大而读写小 = 许可/调度问题（可能死锁）；读写大 = socket 没超时。
                val worst = queued.maxByOrNull { it.queueMs + it.retryMs }!!
                sb.append("\n排队（等许可/重试 ≥").append(slowMs).append("ms、读写本身不慢）：").append(queued.size).append(" 条\n")
                sb.append("  最久 ").append(String.format(java.util.Locale.US, "%.0f", worst.queueMs + worst.retryMs))
                    .append("ms（排队 ").append(String.format(java.util.Locale.US, "%.0f", worst.queueMs))
                    .append(" + 重试 ").append(String.format(java.util.Locale.US, "%.0f", worst.retryMs))
                    .append("）· 数据集 ").append(datasetOf(worst.caller))
                    .append(" · 当时闸门 ").append(runCatching { com.ceres.data.axdata.NetGate.snapshot() }.getOrDefault("-"))
                    .append('\n')
                queued.take(10).forEach {
                    sb.append("  [P1-Q] ").append(datasetOf(it.caller)).append(' ')
                        .append(it.kind.label).append(' ').append(it.label)
                        .append(" · 排队 ").append(String.format(java.util.Locale.US, "%.1f", it.queueMs))
                        .append("ms · 读写 ").append(String.format(java.util.Locale.US, "%.1f", it.ioMs))
                        .append("ms · ").append(it.thread)
                        .append(if (it.caller.isNotEmpty()) " · 来自 " + it.caller else "").append('\n')
                }
            }
            val stuck = com.ceres.data.perf.IOAudit.ioStuck(5_000.0)
            if (stuck.isNotEmpty()) {
                sb.append("\n读写卡死（≥5s，socket 假死/设备休眠/服务端挤牙膏）：").append(stuck.size).append(" 条\n")
                stuck.take(10).forEach {
                    sb.append("  [P1-S] ").append(it.label)
                        .append(" · 读写 ").append(String.format(java.util.Locale.US, "%.0f", it.ioMs)).append("ms · ")
                        .append(it.thread).append(if (it.caller.isNotEmpty()) " · 来自 " + it.caller else "").append('\n')
                }
            }
        }
        val marks = marksSnapshot()
        if (marks.isNotEmpty()) {
            sb.append("\n【运行标记】").append(marks.size).append(" 条（最多 200 条，显示最近 40 条）\n")
            marks.takeLast(40).forEach { sb.append("  ").append(it).append('\n') }
        }
        extra?.let { runCatching { it() }.getOrNull() }?.let {
            sb.append("\n【仓库自述】\n").append(it).append('\n')
        }
        return sb.toString()
    }

    /** 直接把 [dump] 写进文件，返回文件本身（设置页分享用）。 */
    /** `caller`（`HybridRepository.quotes` 这种）→ 人类可读的数据集名。查不到就回"未知"。 */
    private fun datasetOf(caller: String): String {
        val c = caller.substringAfterLast('.', "").lowercase()
        return when {
            c.contains("quotes") || c.contains("quote") -> "行情"
            c.contains("trends") -> "分时"
            c.contains("bars") -> "K线"
            c.contains("boards") -> "板块"
            c.contains("rank") -> "榜单"
            c.contains("news") -> "资讯"
            c.contains("detail") -> "个股详情"
            c.contains("indices") -> "指数"
            c.contains("breadth") -> "市场温度"
            c.contains("search") || c.contains("hot") -> "搜索"
            c.contains("capital") -> "资金流"
            c.contains("bond") -> "转债"
            c.contains("financials") -> "财报"
            else -> if (caller.isEmpty()) "未知" else caller.substringAfterLast('.')
        }
    }

    fun dumpTo(file: File): File {
        file.parentFile?.mkdirs()
        file.writeText(dump(), Charsets.UTF_8)
        return file
    }
}
