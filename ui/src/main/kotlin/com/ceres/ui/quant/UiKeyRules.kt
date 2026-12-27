package com.ceres.ui.quant

/**
 * 第二轮 R2-B 从 Composable 里抽出来的两条纯规则。
 *
 * 为什么单独抽：这两条都藏在 `@Composable` 里（`SearchScreen` 的缓存 key、`AlertsScreen` 的换标的
 * 判定），Composable 没法在纯逻辑探针里断言 —— 而它们的 bug 恰恰是"键/条件选错了"，
 * 属于**能变红的那一类**。抽成纯函数后 `R2bProbe` 可以直接钉住：旧实现必红，新实现必绿。
 */
object UiKeyRules {


    fun watchlistKey(ids: List<String>, retryTick: Int): String =
        "recent${ids.joinToString(",")}$retryTick"


    fun retargetChanged(prevSecid: String?, newSecid: String?): Boolean =
        newSecid != null && newSecid != prevSecid
}
