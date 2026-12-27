package com.ceres.data.perf


object ScanProgress {

    private val job: ScanJobs.Job? get() = ScanJobs.latest()

    /** 现在在扫什么（最近开始的活跃作业）；null = 没有任何作业在跑。 */
    val phase: String? get() = job?.phase

    val done: Int get() = job?.done ?: 0

    val total: Int get() = job?.total ?: 0

    /** 计数单位：翻页扫描是「页」，财务分批是「批」（界面 label 里用，别把批印成页）。 */
    val unit: String get() = job?.unit ?: "页"

    /** 扫描开始（旧签名 = 写到 [ScanJobs.LEGACY_OWNER] 那一槽）。 */
    fun start(phase: String, total: Int, unit: String = "页") {
        ScanJobs.start(ScanJobs.LEGACY_OWNER, phase, total, unit)
    }

    /** 带 owner 的版本：多作业时各写各的槽（量化用 `quant.rows` / `quant.finance`）。 */
    fun start(owner: String, phase: String, total: Int, unit: String = "页") {
        ScanJobs.start(owner, phase, total, unit)
    }

    fun step(pagesDone: Int) = ScanJobs.step(ScanJobs.LEGACY_OWNER, pagesDone)

    /** 带 owner 的推进。 */
    fun step(owner: String, done: Int) = ScanJobs.step(owner, done)

    /** 清空**自己那一槽**（旧签名）。别的作业的进度不受影响（P2 之前这正是 bug）。 */
    fun clear() = ScanJobs.clear(ScanJobs.LEGACY_OWNER)

    fun clear(owner: String) = ScanJobs.clear(owner)

    fun label(): String? = job?.label()

    fun fraction(): Float? = job?.fraction()
}
