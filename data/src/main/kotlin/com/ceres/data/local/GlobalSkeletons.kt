package com.ceres.data.local

import com.ceres.data.Bar
import com.ceres.data.CacheCodecs
import com.ceres.data.Quote
import com.ceres.data.TrendPoint


object GlobalSkeletons {

    /** 行情（`Quote` 的 `stale/quoteAt` 由 [Skeletons.quotes] 负责打）。 */
    val quotes: SkeletonStore.Codec<List<Quote>> = Skeletons.quotes

    /** 分时。 */
    val trends: SkeletonStore.Codec<List<TrendPoint>> = object : SkeletonStore.Codec<List<TrendPoint>> {
        override fun encode(value: List<TrendPoint>): String = CacheCodecs.trends.encode(value) ?: ""
        override fun decode(text: String, at: Long): List<TrendPoint>? =
            CacheCodecs.trends.decode(text)?.takeIf { it.isNotEmpty() }
    }

    /** 日/多日 K 线。 */
    val bars: SkeletonStore.Codec<List<Bar>> = object : SkeletonStore.Codec<List<Bar>> {
        override fun encode(value: List<Bar>): String = CacheCodecs.bars.encode(value) ?: ""
        override fun decode(text: String, at: Long): List<Bar>? =
            CacheCodecs.bars.decode(text)?.takeIf { it.isNotEmpty() }
    }
}
