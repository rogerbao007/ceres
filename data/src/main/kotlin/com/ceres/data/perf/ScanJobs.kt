package com.ceres.data.perf

import java.util.concurrent.ConcurrentHashMap


object ScanJobs {

    /** 一槽作业状态（不可变快照，供界面/探针读取）。 */
    data class Job(
        val owner: String,
        val phase: String,
        val done: Int,
        val total: Int,
        val unit: String,
        val startedAt: Long,
    ) {
        /** `全市场快照 12/70 页`（total==0 时只给阶段名：连总数都不知道就别印百分比）。 */
        fun label(): String = if (total > 0) "$phase $done/$total $unit" else phase

        fun fraction(): Float? = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
    }

    /** 旧 API 那一槽的 owner（单槽时代的默认归属）。 */
    const val LEGACY_OWNER = "scan"

    const val MAX_JOBS = 16

    private val slots = ConcurrentHashMap<String, Job>()

    /** 某个 owner 的进度开始/重置（重复 start 就是重开这一槽，别的槽不受影响）。 */
    fun start(owner: String, phase: String, total: Int, unit: String = "页") {
        if (slots.size >= MAX_JOBS && !slots.containsKey(owner)) evictOldest()
        slots[owner] = Job(owner, phase, 0, total, unit, System.currentTimeMillis())
    }

    /** 推进某个 owner 的完成计数（owner 不存在时忽略：没人 start 就不该有莫名其妙的进度）。 */
    fun step(owner: String, done: Int) {
        val cur = slots[owner] ?: return
        slots[owner] = cur.copy(done = done)
    }

    /** 某个 owner 结束（只清自己那一槽）。 */
    fun clear(owner: String) {
        slots.remove(owner)
    }

    fun view(owner: String): Job? = slots[owner]

    /** 所有活跃作业（按 startedAt 升序；诊断/探针用）。 */
    fun active(): List<Job> = slots.values.sortedBy { it.startedAt }

    /**
     * 最近开始的活跃作业（**任何 owner**）。这是 [ScanProgress] 旧字段的语义：
     * "现在在扫什么" 单值视图，供老调用方（界面兜底标签、老探针）继续用。
     */
    fun latest(): Job? = slots.values.maxByOrNull { it.startedAt }

    /** 最近开始的活跃作业，但只认 owner 前缀（量化页只关心自己的两段：`quant.*`）。 */
    fun latestUnder(prefix: String): Job? =
        slots.values.filter { it.owner.startsWith(prefix) }.maxByOrNull { it.startedAt }

    /** 汇总一行（诊断面板：`quant.rows 12/70 页 · quant.finance 3/70 批 · ep.scan 5/40 页`）。 */
    fun summary(): String {
        val a = active()
        return if (a.isEmpty()) "" else a.joinToString(" · ") { it.owner + " " + it.label() }
    }

    fun reset() = slots.clear()

    private fun evictOldest() {
        slots.values.minByOrNull { it.startedAt }?.let { slots.remove(it.owner) }
    }
}
