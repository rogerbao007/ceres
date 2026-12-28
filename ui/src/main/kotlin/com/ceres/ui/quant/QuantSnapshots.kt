package com.ceres.ui.quant


object QuantSnapshots {

    /** 一次真跑的结果：命中几只、是不是全市场、在哪天跑的。 */
    data class Hits(val hits: Int, val scanned: Int, val fullScan: Boolean, val day: String)

    private val map = HashMap<String, Hits>()
    /** 防并发：卡片在组合线程读，回填发生在效应协程里。 */
    private val lock = Any()
    /** 当前交易日（`yyyyMMdd`），由回填方传入；不猜、不从系统时间硬算。 */
    private var day: String = ""

    private var statusKey = ""
    private fun invalidateChangedStatus() {
        val key = com.ceres.data.screen.LocalScreen.statusKey()
        if (key != statusKey) {
            map.clear()
            statusKey = key
        }
    }

    private fun key(mode: QuantMode, strategyId: String?) = "${mode.name}:${strategyId.orEmpty()}"

    /**
     * 回填一次真跑的结果。**只允许由 `loadQuant` 的真实产出调用** ——
     * 任何"估算"写进来都会让卡片重新开始说谎。
     */
    fun record(mode: QuantMode, strategyId: String?, hits: Int, scanned: Int, fullScan: Boolean, today: String) {
        if (hits < 0 || scanned < 0) return
        synchronized(lock) {
            invalidateChangedStatus()
            if (today.isNotBlank() && today != day) {
                // 换日：旧数全部作废（跨日命中数没有意义，行情已经变了）
                map.clear()
                day = today
            }
            map[key(mode, strategyId)] = Hits(hits, scanned, fullScan, day)
        }
    }

    /** 读回填值；没跑过（或跨日已作废）返回 null，调用方必须据此写"点开看"。 */
    fun hitsOf(mode: QuantMode, strategyId: String?): Hits? = synchronized(lock) {
        invalidateChangedStatus()
        map[key(mode, strategyId)]
    }


    fun listForMode(mode: QuantMode): List<Pair<String, Hits>> = synchronized(lock) {
        invalidateChangedStatus()
        map.entries
            .filter { it.key.startsWith(mode.name + ":") }
            .map { it.key.substringAfter(':') to it.value }
            .sortedByDescending { it.second.hits }
    }

    /** 探针用：清空（每次探针开头都要清，否则上一次的数会让断言假绿）。 */
    fun clearForProbe() = synchronized(lock) {
        map.clear()
        day = ""
    }

    /** 诊断/探针用：当前表里有多少条、交易日是什么。 */
    fun stateForProbe(): String = synchronized(lock) {
        "day=$day entries=${map.size} " +
            map.entries.take(6).joinToString(" ") { (k, v) -> "$k=${v.hits}/${v.scanned}" }
    }
}
