package com.ceres.data.audit

import com.ceres.data.diag.RuntimeLog


object PriceAudit {

    /** 相对差阈值（百分比）。超过就记一条不一致。 */
    const val TOLERANCE_PCT = 0.5

    /** 一个来源给出的价格样本。 */
    data class Sample(
        /** 来源名：`localdb` / `eastmoney` / `tdx` / `tushare` / `tencent` / `sina` / `ths`。 */
        val source: String,
        val close: Double,
        /** 交易日（`yyyy-MM-dd` 或 `yyyyMMdd` 都行，只用于日志）。 */
        val date: String = "",
        /** 来源自己的口径备注（如 "前复权" / "总市值/累计净利"），写进日志便于判读。 */
        val note: String = "",
    )

    data class Mismatch(
        val secid: String,
        val date: String,
        val a: Sample,
        val b: Sample,
        /** 相对差（百分比），以两者较大值为分母。 */
        val diffPct: Double,
    )

    /**
     * 两两比较，返回所有超阈值的组合（N 个来源最多 C(N,2) 条）。
     *
     * 只比"合法价格"（> 0）：0 或负数意味着"这个源没给"，不是"价格是 0"——
     * 把它算进差异会让 `known=false` 之类的缺失变成假告警。
     */
    fun compare(secid: String, samples: List<Sample>): List<Mismatch> {
        val valid = samples.filter { it.close > 0.0 }
        if (valid.size < 2) return emptyList()
        val out = ArrayList<Mismatch>()
        for (i in 0 until valid.size - 1) {
            for (j in i + 1 until valid.size) {
                val a = valid[i]
                val b = valid[j]
                val denom = maxOf(a.close, b.close)
                if (denom <= 0.0) continue
                val diff = kotlin.math.abs(a.close - b.close) / denom * 100.0
                if (diff > TOLERANCE_PCT) {
                    out.add(Mismatch(secid, a.date.ifEmpty { b.date }, a, b, diff))
                }
            }
        }
        return out.sortedByDescending { it.diffPct }
    }

    /**
     * 比较并**记账**：每条不一致写一行 `RuntimeLog.warn("audit", …)`，
     * 内容形如 `600519 2026-11-20 localdb=1485.75 vs tdx=1470.00 差 1.06%（tdx: 前复权）`。
     *
     * 返回不一致列表，探针/建库任务可以据此决定"要不要重取"。
     */
    fun report(secid: String, samples: List<Sample>): List<Mismatch> {
        val mismatches = compare(secid, samples)
        if (RuntimeLog.enabled) {
            for (m in mismatches) {
                RuntimeLog.warn(
                    "audit",
                    buildString {
                        append(secid)
                        if (m.date.isNotEmpty()) append(' ').append(m.date)
                        append(' ').append(m.a.source).append('=').append(fmt(m.a.close))
                        append(" vs ").append(m.b.source).append('=').append(fmt(m.b.close))
                        append(" 差 ").append(fmt(m.diffPct)).append('%')
                        val notes = listOf(m.a.note, m.b.note).filter { it.isNotEmpty() }
                        if (notes.isNotEmpty()) append("（").append(notes.joinToString("; ")).append('）')
                    },
                )
            }
        }
        return mismatches
    }

    /** 一行摘要，给探针/设置页打印。 */
    fun summary(secid: String, samples: List<Sample>): String {
        val valid = samples.filter { it.close > 0.0 }
        val ms = compare(secid, samples)
        val head = valid.joinToString(" ") { it.source + "=" + fmt(it.close) }
        return if (ms.isEmpty()) {
            "OK   $secid $head（${valid.size} 源，最大差 <${TOLERANCE_PCT}%）"
        } else {
            "DIFF $secid $head（${ms.size} 条超阈，最大 ${fmt(ms.first().diffPct)}%）"
        }
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.2f", v)
}
