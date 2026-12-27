package com.ceres.ui.perf

/**
 * 刷新档位与"多久算新鲜"的唯一定义处（纯 Kotlin，无 android.* 依赖，:preview 里也能跑）。
 *
 * 为什么放在 ui/perf 而不是 theme/DisplayPrefs.kt：DisplayPrefs 是 Lead 的文件，这里只提供常量 +
 * 归一化函数，由 Lead 在设置页接线。**建议字段名**（DisplayPrefs 里已有的同名属性直接复用）：
 *
 *   quoteRefreshSeconds  自选/行情列表  默认 3  [WATCHLIST_STEPS]
 *   detailRefreshSeconds 个股详情      默认 2  [DETAIL_STEPS]
 *   boardRefreshSeconds  榜单/板块      默认 10 [BOARD_STEPS]
 *
 * 这些秒数只是"UI 多久拉一次"，和数据类型自己的 TTL/缓存无关：命中缓存的那次调用是 0–3ms，
 * 所以档位调到 1 秒也不会把请求打到数据源上——真正决定网络频率的是 [com.ceres.data.CacheKind] 的 TTL。
 */
object RefreshPolicy {


    val WATCHLIST_STEPS: List<Int> = listOf(1, 2, 3, 5, 10)


    val DETAIL_STEPS: List<Int> = listOf(1, 2, 3, 5, 10)


    val BOARD_STEPS: List<Int> = listOf(5, 10, 30, 60)

    const val DEFAULT_WATCHLIST_SECONDS = 3
    const val DEFAULT_DETAIL_SECONDS = 2
    const val DEFAULT_BOARD_SECONDS = 10


    const val MIN_SECONDS = 1

    /** 把任意存量值归一到最近的合法档位（老版本可能存过 4 秒之类的值）。 */
    fun sanitize(seconds: Int, steps: List<Int>, fallback: Int): Int {
        if (steps.isEmpty()) return fallback
        if (seconds in steps) return seconds
        if (seconds <= 0) return fallback
        return steps.minByOrNull { kotlin.math.abs(it - seconds) } ?: fallback
    }

    fun watchlistSeconds(stored: Int): Int = sanitize(stored, WATCHLIST_STEPS, DEFAULT_WATCHLIST_SECONDS)

    fun detailSeconds(stored: Int): Int = sanitize(stored, DETAIL_STEPS, DEFAULT_DETAIL_SECONDS)

    fun boardSeconds(stored: Int): Int = sanitize(stored, BOARD_STEPS, DEFAULT_BOARD_SECONDS)

    /** 秒 → 毫秒（UI 传给 rememberLiveData/轮询用）。 */
    fun millis(seconds: Int): Long = (if (seconds < MIN_SECONDS) MIN_SECONDS else seconds) * 1000L

    /** 设置页那一行说明文字。 */
    fun summary(): String =
        "自选/行情 ${WATCHLIST_STEPS.joinToString("/")} 秒（默认 $DEFAULT_WATCHLIST_SECONDS）· " +
            "个股 ${DETAIL_STEPS.joinToString("/")} 秒（默认 $DEFAULT_DETAIL_SECONDS）· " +
            "榜单 ${BOARD_STEPS.joinToString("/")} 秒（默认 $DEFAULT_BOARD_SECONDS）"
}
