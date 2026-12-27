package com.ceres.data

import com.ceres.data.gate.LegTier
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 一次页面请求的**溯源收集器**：谁给的数据、是不是缓存、数据时刻。
 *
 * ## 为什么是协程上下文元素
 *
 * `pageBundle` 把每个数据集丢进 `bg.async(io) { … }` 并发取；`CoroutineContext` 是**向下继承**的，
 * 所以在 `pageBundle` 里装上这个元素，子协程（以及它们内部的 `cache.getT`/`run()`）都能读到，
 * 而两个并发页面请求各有各的实例，不会串味。用 `ThreadLocal` 就会串（协程会换线程），
 * 用全局 map 就会在"同一秒两个页面请求"时互相覆盖 —— 这两条都是踩过的坑。
 *
 * ## 谁能往里写
 *
 * - `RepoCache.getT(...)`：写"这次是命中还是真取"，带 `leg`/`tier`/`fetchedAt`（缓存里存着的）。
 * - `HybridRepository.run(...)`：写"这条腿赢了"（赢家分支，含竞速/顺序/绕闸门的本地 socket 腿）。
 * - 骨架命中（`GlobalRepository`）：写"这是骨架里的旧值"，`leg` 用骨架里记的那条（老骨架为空）。
 *
 * 读的是 [HybridRepository.pageBundle]：它把这里的记录 + 自己量的 `ms` 拼成
 * `PageBundle.parts`（见 `PartMeta`）。
 */
class PartsSink : AbstractCoroutineContextElement(PartsSink) {

    companion object Key : CoroutineContext.Key<PartsSink> {
        /** 当前协程的收集器；不在页面级请求里（逐项调用、探针）时为 null。 */
        suspend fun current(): PartsSink? = kotlin.coroutines.coroutineContext[PartsSink]
    }

    /** 某个数据集这一次"到底怎么拿到的"。 */
    data class Served(
        val fromCache: Boolean,
        val leg: String,
        val tier: LegTier?,
        val fetchedAt: Long,
        val at: Long,
        val byCache: Boolean,
        /**
         * 这份值是不是**骨架**顶的（磁盘上的上次一屏）。
         *
         * 骨架与"缓存"是两件不同的事：缓存是"同一份数据在 TTL 内"，骨架是"上次打开时那一屏"，
         * 它可能在条数上不够（港美日 K 的骨架只有上次要的那几条），所以 UI 需要能看出来
         * "这一帧是旧的、后台还在补"，而不是把它当成本次的真实结果。
         */
        val skeleton: Boolean = false,
    )

    private val served = ConcurrentHashMap<String, Served>()

    /**
     * 缓存层报告一次取值。
     *
     * 为什么不覆盖已有的"腿名非空"记录：同一数据集在一个页面里可能被取两次
     * （先命中缓存、随后某条腿又赢了一次），后者信息更全（有真实赢家），故以**后到的缓存报告为准**——
     * 它一定对应这次调用真的返回的那份数据。`byCache=true` 只用来在探针里区分来源，不对外。
     */
    fun onServed(dataset: String, hit: RepoCache.Hit) {
        if (dataset.isEmpty()) return
        // **不许用空腿名覆盖已有的真腿名**（2026-12-04 实测的真实缺陷）：
        // 上面那段 KDoc 一直写着"以缓存报告为准"，但实现是无条件覆盖 —— 于是只要缓存条目的
        // `tag.leg` 是空的（港美仓库走 `cache.get` 时没传腿名 tag），后到的缓存报告就会把
        // `onWinner` 刚记好的赢家擦成 `""`。症状是 `GlobalPartsProbe` 报
        // `HK/HEATMAP/QUOTES leg=（空）` 而同一轮 `BOARDS leg=tencent` 正常 ——
        // 前者走 `cache.get`、后者走纯计算，于是"只有过缓存的那几段丢腿名"。
        // 语义上也该这样：缓存条目是"这份数据在哪存的"，腿名是"谁给的"，后者只有一个来源。
        val prev = served[dataset]
        val leg = hit.leg.ifBlank { prev?.leg.orEmpty() }
        val tier = hit.tier ?: prev?.tier
        served[dataset] = Served(hit.fromCache, leg, tier, hit.fetchedAt, hit.at, byCache = true)
    }

    /**
     * 腿编排报告赢家（`run()` 的每一条赢家分支）。
     *
     * 只补 `leg`/`tier`，不动 `fromCache`/`fetchedAt`：那两项由缓存层与页面层判定。
     * 这条通道存在的理由：绕过闸门/不走 `cache.get` 的腿（tdx 本地 socket、tushare 直连）
     * 只有 `run()` 知道是谁赢的，缓存层看不到。
     */
    fun onWinner(dataset: String, leg: String, tier: LegTier?) {
        if (dataset.isEmpty() || leg.isEmpty()) return
        val prev = served[dataset]
        served[dataset] = Served(
            fromCache = prev?.fromCache ?: false,
            leg = leg,
            tier = tier,
            fetchedAt = prev?.fetchedAt ?: 0L,
            at = System.currentTimeMillis(),
            byCache = prev?.byCache ?: false,
            skeleton = prev?.skeleton ?: false,
        )
    }

    /** 骨架命中：旧值 + 当初那条腿（老骨架拿不到腿名就是空串）。 */
    fun onSkeleton(dataset: String, leg: String, fetchedAt: Long) {
        if (dataset.isEmpty()) return
        served[dataset] = Served(
            fromCache = true, leg = leg, tier = null, fetchedAt = fetchedAt,
            at = System.currentTimeMillis(), byCache = false, skeleton = true,
        )
    }

    fun of(dataset: String): Served? = served[dataset]

    fun snapshot(): Map<String, Served> = served.toMap()
}
