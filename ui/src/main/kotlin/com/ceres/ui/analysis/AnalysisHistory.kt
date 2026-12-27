package com.ceres.ui.analysis

import com.ceres.ui.theme.DisplayPrefs


object AnalysisHistory {

    /** 单例里最多挂这么多份报告（够 30 份配置的容量用），别无限增长。 */
    private const val HARD_CAP = AnalysisSettings.MAX_HISTORY

    private val items = ArrayDeque<AnalysisReport>()


    fun record(report: AnalysisReport) {
        val cap = AnalysisSettings.keepHistory().coerceIn(0, HARD_CAP)
        // 落盘简报：内存里留整份报告（本进程可复看），磁盘上只留简报（跨启动可翻）。

        AnalysisBriefs.add(AnalysisBriefs.of(report), cap)
        if (cap == 0) {
            items.clear()
            return
        }
        items.addFirst(report)
        while (items.size > cap) items.removeLast()
    }

    /** 最近一次到最早一次；[limit] 只取前几条。 */
    fun recent(limit: Int = HARD_CAP): List<AnalysisReport> =
        items.take(limit.coerceAtLeast(0))

    /** 当前实际留存的条数（界面头部那一行小字用它）。 */
    fun size(): Int = items.size

    /** 清空（设置页「清空缓存」不碰这里，这是分析记录不是缓存；留给界面自己调）。 */
    fun clear() = items.clear()
}
