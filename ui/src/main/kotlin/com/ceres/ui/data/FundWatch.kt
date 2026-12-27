package com.ceres.ui.data


data class FundWatch(
    val code: String,
    val name: String,
    val type: String = "",
)

object FundWatchStorage {

    private const val KEY = "fund.watch.v1"

    /** 上限：基金自选本来就不会多，40 只是防御值（一行一只、列表也不会难用）。 */
    const val MAX = 40

    /** 预览器/未注入宿主的进程里放内存，保证同一进程内加自选立刻可见。 */
    private var memory: List<FundWatch> = emptyList()

    private val kv: WatchlistKvStore? get() = WatchlistStorage.kv

    fun load(): List<FundWatch> {
        val raw = kv?.let { runCatching { it.get(KEY) }.getOrNull() } ?: return memory
        if (raw.isBlank()) return emptyList()

        return raw.lineSequence().mapNotNull { line ->
            val p = line.split('\t')
            val code = p.getOrNull(0)?.trim().orEmpty()
            if (code.isEmpty()) null
            else FundWatch(code, p.getOrNull(1)?.trim().orEmpty(), p.getOrNull(2)?.trim().orEmpty())
        }.take(MAX).toList()
    }

    fun save(list: List<FundWatch>) {
        val trimmed = list.distinctBy { it.code }.take(MAX)
        memory = trimmed
        kv?.put(KEY, trimmed.joinToString("\n") { "${it.code}\t${it.name}\t${it.type}" })
    }

    /**
     * 预览/探针专用：只填内存，不落盘。
     *
     * 离屏渲染没有宿主注入 kv，`load()` 会返回空 —— 那样「我的基金」这一整块永远不出现在
     * 样张里，"有自选时的版式"就没法核校（和股票自选当初踩的坑一样）。真机不会调到它。
     */
    fun seedForPreview(list: List<FundWatch>) {
        if (kv == null) memory = list
    }

    /** 加入/移除，返回操作后的完整列表（调用方直接拿去刷 UI，不用再 load 一次）。 */
    fun toggle(current: List<FundWatch>, item: FundWatch): List<FundWatch> {
        val next = if (current.any { it.code == item.code }) {
            current.filterNot { it.code == item.code }
        } else {
            (listOf(item) + current).take(MAX)
        }
        save(next)
        return next
    }
}
