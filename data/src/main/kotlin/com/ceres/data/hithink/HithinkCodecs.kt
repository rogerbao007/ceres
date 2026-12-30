package com.ceres.data.hithink
import com.ceres.data.units.FastDouble

import com.ceres.data.CacheCodec

/**
 * 同花顺数据的缓存编解码。
 *
 * 为什么放在这里而不是 `Cache.kt`：`Cache.kt` 是 perf 的文件（缓存矩阵由 `tools/cache_check.py` 校验），
 * 我这边只**用**他定的 `CacheKind`（`VALUATION` 6h/1d），不往那个文件里加东西——
 * 编解码与数据形状是同一个作者的事，改一处不会牵动另一处。
 *
 * ## 为什么 `diskSafe` 返回 false 的情况值得特判
 *
 * 估值本来就可能"部分字段为空"（同花顺只给 pe_ttm/pe_mrq/pb_mrq/ps_ttm/pcf_ttm，没有市值/股息率）。
 * 空值到 UI 是「—」，这是**允许**的；但如果一份估值里**五个字段全空**，那多半是接口异常
 * （`3002 数据未准备` 之类），这种结果不该被记住 24 小时 —— 让下一次重新问。
 */
internal object HithinkCodecs {

    /** `Map<secid, Valuation>`；每行 4 段：`secid \t peTtm \t pbMrq \t name`（空串 = null）。 */
    val valuations: CacheCodec<Map<String, HithinkClient.Valuation>> = CacheCodec(
        encode = { map ->
            val sb = StringBuilder()
            for ((secid, v) in map) {
                sb.append(secid).append('\t')
                    .append(v.peTtm?.toString() ?: "").append('\t')
                    .append(v.pbMrq?.toString() ?: "").append('\t')
                    .append(v.name ?: "")
                    .append('\n')
            }
            sb.toString()
        },
        decode = { text ->
            val out = LinkedHashMap<String, HithinkClient.Valuation>()
            for (raw in text.split('\n')) {
                if (raw.isBlank()) continue
                val f = raw.split('\t')
                if (f.size < 4) continue
                val secid = f[0]
                if (secid.isEmpty()) continue
                out[secid] = HithinkClient.Valuation(
                    ticker = secid.substringAfter('.', secid),
                    name = f[3].ifEmpty { null },
                    peTtm = FastDouble.parse(f[1]),
                    peMrq = null,
                    pbMrq = FastDouble.parse(f[2]),
                    psTtm = null,
                    pcfTtm = null,
                )
            }
            out
        },
        // 全空（三列都没数值）不写磁盘：那更像接口异常，不代表"这只票没估值"。
        diskSafe = { map -> map.values.any { it.peTtm != null || it.pbMrq != null } },
    )
}
