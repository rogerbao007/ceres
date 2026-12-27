package com.ceres.ui.quant

import com.ceres.data.Quote


data class BoardScope(
    /** 板块代码；空串 = 不限板块（不参与过滤）。 */
    val code: String = "",
    val name: String = "",
    /** 成分股 secid 集合。 */
    val secids: Set<String> = emptySet(),
    /** 成分股是否已拿到：false 时**不许**过滤（否则会因"还没来"而全灭）。 */
    val loaded: Boolean = false,
    /** 加载失败的一句话；非空时页面上要显示它，不要静默。 */
    val error: String? = null,
) {
    val active: Boolean get() = code.isNotEmpty()

    companion object {
        val NONE = BoardScope()
    }
}

/** 按板块收窄候选。`scope` 未激活或成分股未就绪时**原样返回**（加载中不做判断）。 */
fun List<Quote>.withinScope(scope: BoardScope): List<Quote> {
    if (!scope.active || !scope.loaded) return this
    return filter { it.secid in scope.secids }
}

/**
 * 板块过滤的交代文案（页面抬头用）。
 *
 * 三种结局必须说成三句话，不能都写"已过滤"：
 * - 没选板块 → null（不占一行）；
 * - 选了但交集为空 → 明说"该板块内没有符合条件的票"，**不许**退回全量；
 * - 有交集 → "板块过滤：白酒（12 只成分股）→ 命中 3 只"。
 */
fun scopeNote(scope: BoardScope, kept: Int, before: Int): String? {
    if (!scope.active) return scope.error?.let { "板块列表不可用：$it" }
    val head = "板块过滤：${scope.name}（${scope.secids.size} 只成分股）"
    return when {
        scope.error != null -> "$head · 成分股取不到：${scope.error}"
        !scope.loaded -> "$head · 成分股加载中，本轮未参与过滤"
        kept == 0 -> "$head · 该板块内没有符合条件的票（不是没有结果）"
        else -> "$head → 命中 $kept 只（过滤前 $before 只）"
    }
}
