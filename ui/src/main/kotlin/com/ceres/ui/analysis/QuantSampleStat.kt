package com.ceres.ui.analysis

import com.ceres.data.Bar
import com.ceres.ui.quant.StatCheck
import java.time.Instant
import java.time.ZoneId


object QuantSampleStat {

    /** 回放观察窗：命中后第 5 个交易日（与 `StatCheck.DEFAULT_HORIZON`、短线档 3–5 日一致）。 */
    const val HORIZON: Int = StatCheck.DEFAULT_HORIZON

    /** 暖机根数：MA20 要 20 根，前 20 根不参与判定。 */
    const val WARMUP: Int = 20

    /** 轴的名字（写进报告的那半句；与 `Screening.DERIVED_AXES` 的 `MA20` 列同名同义）。 */
    const val AXIS_LABEL: String = "收盘站上 MA20"

    /**
     * 判定：切片最后一根的收盘价 ≥ 切片内最后 [WARMUP] 根的均价。
     *
     * 只读切片、不看未来；切片不足 20 根时判 false（数据不够就不算命中，
     * 而不是"默认命中"——后者会把胜率抬高）。
     */
    fun hitMa20Above(slice: List<Bar>): Boolean {
        if (slice.size < WARMUP) return false
        val last = slice[slice.size - 1]
        if (last.close <= 0.0) return false
        var sum = 0.0
        var n = 0
        for (i in slice.size - WARMUP until slice.size) {
            val c = slice[i].close
            if (c > 0.0) {
                sum += c
                n++
            }
        }
        if (n < WARMUP) return false
        return last.close >= sum / n
    }

    /**
     * 回放一行「样本口径」文本；返回 null 表示**这条票不该出这句话**（日线太短，回放不出样本）。
     *
     * @param bars 该票的日线（升序；生产是 `repo.bars(secid, 101, 120)`）
     * @param cutDate `"yyyy-MM-dd"`，快照日；空串 = 不切（调用方已确认序列本身就不含未来）
     * @param label 前缀，例如 `"600519 贵州茅台"`；最终形态 `"600519 贵州茅台：5 日跑赢 62%（下界 55%）…"`
     */
    fun lineFor(bars: List<Bar>, cutDate: String, label: String): String? {
        // 至少要有 warmup 一段 + horizon 一段，否则 axisStats 的循环一次都不会进
        if (bars.size < WARMUP + HORIZON + 1) return null
        val sliced = StatCheck.asOf(bars, cutDate)
        if (sliced.size < WARMUP + HORIZON + 1) return null
        val st = StatCheck.axisStats(
            bars = sliced,
            horizon = HORIZON,
            warmup = WARMUP,
            hit = ::hitMa20Above,
        )
        // 一个样本都没跑到（全是停牌/脏价）：不出这句话，别写"近段无命中样本"糊弄
        if (st.scanned <= 0) return null
        return st.line(label)
    }


    fun cutDateOf(snapshotAt: Long): String {
        if (snapshotAt <= 0L) return ""
        return Instant.ofEpochMilli(snapshotAt).atZone(ZoneId.of("Asia/Shanghai"))
            .toLocalDate().toString()
    }

    /** 完整一句（带"样本口径："前缀），供 `notes` 直接加。 */
    fun note(bars: List<Bar>, snapshotAt: Long, name: String): String? {
        val line = lineFor(bars, cutDateOf(snapshotAt), "$name·$AXIS_LABEL") ?: return null
        return "样本口径（回放到快照日）：$line"
    }
}
