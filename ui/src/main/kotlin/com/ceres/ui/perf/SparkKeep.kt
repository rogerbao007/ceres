package com.ceres.ui.perf


fun keepRefs(
    old: Map<String, List<Double>>,
    next: Map<String, List<Double>>,
): Map<String, List<Double>> {
    if (old.isEmpty() || next.isEmpty()) return next
    var patched: MutableMap<String, List<Double>>? = null
    for ((k, v) in next) {
        val prev = old[k] ?: continue
        if (prev === v) continue
        if (prev == v) {
            if (patched == null) patched = LinkedHashMap(next)
            patched[k] = prev
        }
    }
    return patched ?: next
}

/**
 * [keepRefs] 的泛型版：内容相等就换回旧实例。
 *
 * 1.9.x 起曲线不只带值还带 x 位置（`SparkSeries`），比较不能只看 `List<Double>`；
 * 但语义没变：**引用复用**才是滚动期零重组的关键，`==` 不是。
 */
fun <T> keepRefsSeries(old: Map<String, T>, next: Map<String, T>): Map<String, T> {
    if (old.isEmpty() || next.isEmpty()) return next
    var patched: MutableMap<String, T>? = null
    for ((k, v) in next) {
        val prev = old[k] ?: continue
        if (prev === v) continue
        if (prev == v) {
            if (patched == null) patched = LinkedHashMap(next)
            patched[k] = prev
        }
    }
    return patched ?: next
}
