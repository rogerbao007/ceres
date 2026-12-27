package com.ceres.ui.quant

import com.ceres.data.Bar
import com.ceres.data.units.Units
import kotlin.math.sqrt


object StatCheck {

    /** 默认观察窗：命中后第 5 个交易日。与短线档「持有 3–5 日」的口径一致。 */
    const val DEFAULT_HORIZON = 5

    /**
     * 出比率的最低样本数。
     *
     * 30 不是拍脑袋：二项分布下 n=30、p=0.5 时 Wilson 95% 区间宽约 ±0.18 ——
     * 也就是"60% 胜率"这个数本身误差就有 18 个百分点，只够回答"是不是明显偏正"，
     * 不够回答"比 55% 好多少"。低于 30 只报次数（`hits=12`），不报百分比。
     */
    const val MIN_SAMPLES = 30

    /** 正态 95% 分位数（双侧）。写成常量而不是 `1.96` 是为了让探针能对着同一个数手算。 */
    const val Z95 = 1.959964

    /**
     * 一条轴的回放结果。
     *
     * @property scanned 实际参与统计的时点数（不含尾部因不足 horizon 而跳过的、不含 warmup 期）
     * @property hitSamples 命中且能算出收益的样本数（**分母**）
     * @property hitWins 这些样本中收益 > 0 的次数
     * @property baseSamples 同期全部时点数（含未命中）
     * @property baseWins 全部时点中收益 > 0 的次数（**基线**）
     * @property hitMedian 命中样本的收益中位数（比例，0.03 = +3%）；无样本时 null
     * @property hitMean 命中样本的收益均值；无样本时 null
     * @property hitWilson 命中胜率的 Wilson 95% 下界；分母为 0 时 null
     * @property baseWilson 基线胜率的 Wilson 95% 下界；分母为 0 时 null
     * @property minSamples 出比率所需的样本门槛
     */
    data class AxisStats(
        val horizon: Int,
        val scanned: Int,
        val hitSamples: Int,
        val hitWins: Int,
        val baseSamples: Int,
        val baseWins: Int,
        val hitMedian: Double?,
        val hitMean: Double?,
        val hitWilson: Double?,
        val baseWilson: Double?,
        val minSamples: Int = MIN_SAMPLES,
    ) {
        /** 样本够不够出比率。false 时界面只许写"历史命中 N 次"，不许写百分比。 */
        val enough: Boolean get() = hitSamples >= minSamples

        /** 命中胜率（未判门槛，除零返回 null）。 */
        val hitRate: Double? get() = if (hitSamples > 0) hitWins.toDouble() / hitSamples else null

        /** 基线胜率（除零返回 null）。 */
        val baseRate: Double? get() = if (baseSamples > 0) baseWins.toDouble() / baseSamples else null

        /**
         * 相对基线的超额胜率（命中 − 基线）。
         *
         * 这是唯一能拿来排"哪条轴更值钱"的数：单独看 62% 分不清"这条轴好"还是"这段行情好"。
         */
        val edge: Double? get() = if (hitRate != null && baseRate != null) hitRate!! - baseRate!! else null

        /** 一行给界面用的交代（样本不足时**不出现百分比**）。 */
        fun line(label: String): String = when {
            hitSamples == 0 -> "$label：近段无命中样本"
            !enough -> "$label：命中 ${hitSamples} 次（样本不足 $minSamples，不出比率）"
            else -> {
                val pct = (hitRate!! * 100.0)
                val lo = hitWilson?.let { (it * 100.0) } ?: pct
                // 统一走 `Units.fmtPct` / `fmtPctBare`（arch-check 的格式门）：
                // 自带 Locale.ROOT（不吃系统语言）、非有限值给破折号、负零按平盘处理。
                // 位数显式写死 2/1/0 —— 这里的位数是**统计量**的位数，

                val med = hitMedian?.let { Units.fmtPct(it, withSign = true, digits = 2) } ?: "—"
                val ed = edge?.let { Units.fmtPctBare(it, digits = 1) + " 个点" } ?: "—"
                "$label：${horizon} 日跑赢 ${Units.fmtPctBare(pct, digits = 0)}%（下界 ${Units.fmtPctBare(lo, digits = 0)}%）" +
                    " · 中位 $med · 超额 $ed · 样本 $hitSamples"
            }
        }
    }

    /**
     * Wilson 95% 区间的**下界**。
     *
     * 为什么不用 `wins / n`：小样本的原始比率会给出 3/3 = 100% 这种"完美轴"，
     * 而 3 次里有 1 次失手就掉到 67%。Wilson 下界回答的是"就算真实胜率偏低，这个样本还会出现"，
     * 因此 10/10 也只能报 72%（= n/(n+z²)）而不是 100%。
     *
     * 公式（标准 Wilson score interval，小样本校正）：
     * `lower = (p + z²/2n − z·sqrt(p(1−p)/n + z²/4n²)) / (1 + z²/n)`
     *
     * @return 下界；`n <= 0` 或 `wins` 越界时 null（**不返回 0**：0 会被读成"胜率 0%"）
     */
    fun wilson95(wins: Int, n: Int, z: Double = Z95): Double? {
        if (n <= 0 || wins < 0 || wins > n) return null
        val p = wins.toDouble() / n
        val zz = z * z
        val denom = 1.0 + zz / n
        val center = p + zz / (2.0 * n)
        val spread = z * sqrt(p * (1.0 - p) / n + zz / (4.0 * n.toDouble() * n))
        return ((center - spread) / denom).coerceIn(0.0, 1.0)
    }

    /**
     * 把一条 K 线序列截到 `cutDate`（含）为止。
     *
     * 回放"当时的判定"必须只看当时的数据；日期是 `"yyyy-MM-dd"` 前缀，字典序即时序
     * （不依赖 `LocalDbFormat` 的整数 day：这里要能对任意来源的 Bar 生效）。
     *
     * @return 切到该日为止的**前段**（可能为空）；`cutDate` 为空时返回原序列
     */
    fun asOf(bars: List<Bar>, cutDate: String): List<Bar> {
        if (cutDate.isBlank()) return bars
        var lo = 0
        var hi = bars.size
        // 二分：Bar 已按日期升序（数据层契约），这里只找"第一个 date > cutDate"的位置
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (bars[mid].date <= cutDate) lo = mid + 1 else hi = mid
        }
        return if (lo >= bars.size) bars else bars.subList(0, lo)
    }

    /**
     * 回放一条判定。
     *
     * 对第 t 根（从 `warmup` 到 `n-1-horizon`）：
     * ① 判定函数拿到 `bars.subList(0, t + 1)` —— **只到当天**；
     * ② 命中则记样本，收益 = `close[t+horizon] / close[t] − 1`；
     * ③ 无论命中与否，都计入基线（`baseSamples` / `baseWins`）。
     *
     * 尾部 `horizon` 根**不参与**：它们没有"之后"，硬算就会用未来数据。
     *
     * @param warmup 前多少根不参与（指标需要暖机，例如 MA20 要 20 根）；默认 20
     * @param hit 判定函数。**只读参数，不许保存引用**（它指向原列表的视图，会被后续循环改变语义）
     */
    fun axisStats(
        bars: List<Bar>,
        horizon: Int = DEFAULT_HORIZON,
        warmup: Int = 20,
        minSamples: Int = MIN_SAMPLES,
        hit: (List<Bar>) -> Boolean,
    ): AxisStats {
        require(horizon >= 1) { "horizon 必须 >= 1" }
        val n = bars.size
        val first = warmup.coerceAtLeast(1)
        val lastT = n - 1 - horizon
        var scanned = 0
        var baseSamples = 0
        var baseWins = 0
        val hitReturns = ArrayList<Double>(64)
        var hitWins = 0

        var t = first
        while (t <= lastT) {
            val close = bars[t].close
            val future = bars[t + horizon].close
            // 价格非正（停牌/脏数据）一律跳过：这种"收益"没有意义，算进去会把胜率拉低
            if (close > 0.0 && future > 0.0) {
                val ret = future / close - 1.0
                if (ret > 0.0) baseWins++
                baseSamples++
                scanned++
                if (hit(bars.subList(0, t + 1))) {
                    hitReturns += ret
                    if (ret > 0.0) hitWins++
                }
            }
            t++
        }

        hitReturns.sort()
        val median = if (hitReturns.isEmpty()) null else {
            val m = hitReturns.size / 2
            if (hitReturns.size % 2 == 1) hitReturns[m]
            else (hitReturns[m - 1] + hitReturns[m]) / 2.0
        }
        return AxisStats(
            horizon = horizon,
            scanned = scanned,
            hitSamples = hitReturns.size,
            hitWins = hitWins,
            baseSamples = baseSamples,
            baseWins = baseWins,
            hitMedian = median,
            hitMean = if (hitReturns.isEmpty()) null else hitReturns.sum() / hitReturns.size,
            hitWilson = wilson95(hitWins, hitReturns.size),
            baseWilson = wilson95(baseWins, baseSamples),
            minSamples = minSamples,
        )
    }
}
