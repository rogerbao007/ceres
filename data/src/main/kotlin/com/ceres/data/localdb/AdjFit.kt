package com.ceres.data.localdb

import com.ceres.data.Bar
import com.ceres.data.diag.RuntimeLog


object AdjFit {

    /** 拟合结果。`ok=false` 时调用方必须丢弃这些事件、退回重叠比价启发式。 */
    class Result(
        val events: List<AdjFactors.Event>,
        val maxDev: Double,
        val checked: Int,
        val ok: Boolean,
        val reason: String,
    )

    /**
     * @param raws  源站原始价（`adjust=0`），按日期升序
     * @param qfqs  源站前复权价（`adjust=1`），与 [raws] **同日同长**（调用方负责对齐）
     * @param eventDays 候选除权日（日序号，升序）。来自事件日历（baostock 的 `dividOperateDate`）
     *   或"raw/qfq 比值发生跳变"的检测结果 —— 本函数只负责按给定日期解 (k,b)。
     */
    fun fit(raws: List<Bar>, qfqs: List<Bar>, eventDays: List<Int>): Result {
        if (raws.size != qfqs.size) {
            return Result(emptyList(), Double.MAX_VALUE, 0, false, "raw/qfq 长度不一致：${raws.size} vs ${qfqs.size}")
        }
        if (raws.isEmpty()) return Result(emptyList(), 0.0, 0, false, "没有数据可拟合")
        val days = IntArray(raws.size) { LocalDbFormat.dayOf(raws[it].date) }
        val ev = eventDays.filter { d ->
            // 事件日必须落在数据区间**内部**（最早那根之前的事件无从解、也不影响可见历史）
            days.any { it >= d } && days.any { it < d }
        }.distinct().sorted()
        if (ev.isEmpty()) {
            // 没有事件 → 期望 qfq ≈ raw，偏差就是"这只票根本不需要复权"的证据
            val dev = maxDevOf(days, raws, qfqs, emptyList())
            return Result(emptyList(), dev, raws.size, dev <= AdjFactors.FIT_TOLERANCE,
                if (dev <= AdjFactors.FIT_TOLERANCE) "无除权事件（raw≈qfq）" else "无事件但 raw≠qfq（偏差 $dev）")
        }

        val solved = ArrayList<AdjFactors.Event>(ev.size)
        var accK = 1.0
        var accB = 0.0
        for (j in ev.indices.reversed()) {
            val e = ev[j]
            // 取事件前紧邻的两根（都在 [e_prev, e) 区间内，保证它们身上只叠"之后的事件"）
            val before = (0 until raws.size).filter { days[it] < e }.takeLast(2)
            if (before.isEmpty()) continue
            // 扣掉"之后的事件"（已知 accK/accB）：target = (qfq - accB) / accK
            fun target(i: Int): Double = if (accK == 0.0) qfqs[i].close else (qfqs[i].close - accB) / accK
            val i2 = before.last()
            val i1 = if (before.size >= 2) before.first() else -1
            val r2 = raws[i2].close
            val q2 = target(i2)
            var k = 1.0
            var b = q2 - r2
            if (i1 >= 0) {
                val r1 = raws[i1].close
                val q1 = target(i1)
                if (kotlin.math.abs(r1 - r2) > 1e-6) {
                    k = (q1 - q2) / (r1 - r2)
                    b = q2 - k * r2
                }
            }
            // 防御：k 必须 (0, 1]（送股让价格变低）。解出离谱的 k 说明这段区间里还有未登记事件，
            // 不要硬塞进表里 —— 直接判这只票拟合失败，让调用方退回启发式。
            if (!k.isFinite() || !b.isFinite() || k <= 0.0 || k > 1.0 + 1e-9) {
                return Result(emptyList(), Double.MAX_VALUE, 0, false,
                    "事件 ${LocalDbFormat.dateOf(e)} 解出非法 k=$k b=$b（区间内可能有未登记事件）")
            }
            solved.add(AdjFactors.Event(e, k, b))
            // 更新"之后事件"的复合：新事件在这些 bar 的**外层**，所以 acc = acc ∘ 新事件
            accK *= k
            accB = k * accB + b
        }
        val events = solved.reversed()   // 恢复成升序
        val dev = maxDevOf(days, raws, qfqs, events)
        val ok = dev <= AdjFactors.FIT_TOLERANCE
        return Result(
            events = if (ok) events else emptyList(),
            maxDev = dev,
            checked = raws.size,
            ok = ok,
            reason = if (ok) "拟合通过（${events.size} 个事件，最大偏差 %.4f 元）".format(dev)
            else "拟合失败：最大偏差 %.4f 元 > %.3f".format(dev, AdjFactors.FIT_TOLERANCE),
        )
    }

    /** 用给定事件重算 qfq，返回与源站 qfq 的最大绝对偏差（元）。 */
    fun maxDevOf(days: IntArray, raws: List<Bar>, qfqs: List<Bar>, events: List<AdjFactors.Event>): Double {
        val series = AdjFactors.Series(events)
        var maxDev = 0.0
        for (i in raws.indices) {
            if (days[i] < 0) continue
            val want = qfqs[i].close
            if (want <= 0.0 || raws[i].close <= 0.0) continue
            val dev = kotlin.math.abs(series.applyAt(days[i], raws[i].close) - want)
            if (dev > maxDev) maxDev = dev
        }
        return maxDev
    }

    /**
     * 不依赖外部日历的**事件检测**：`raw - qfq`（或比值）在某一天发生跳变 → 那天就是除权日。
     *
     * 为什么还要这个：B 档（今天刚除权、巡检还没跑）时我们没有事件日历，
     * 但手上这一小段 raw/qfq 已经足够定位"跳变发生了"。
     * 判据用**两段斜率的差**：`qfq - raw` 在事件两侧都是常数（等差口径）或常数比（送股），
     * 差分跳变的绝对值超过 [JUMP_MIN_ABS]（0.01 元）或相对 [JUMP_MIN_REL]（0.1%）才算事件，
     * 避免把"同一天的撮合扰动"当成除权。
     */
    fun detectEvents(raws: List<Bar>, qfqs: List<Bar>): List<Int> {
        if (raws.size != qfqs.size || raws.size < 3) return emptyList()
        val n = raws.size
        val days = IntArray(n) { LocalDbFormat.dayOf(raws[it].date) }
        // 相邻两天的「差值变化量」
        val jump = DoubleArray(n)
        var prev = Double.NaN
        for (i in 0 until n) {
            val r = raws[i].close
            val q = qfqs[i].close
            if (r <= 0.0 || q <= 0.0) { jump[i] = 0.0; continue }
            val diff = r - q
            if (!prev.isNaN()) jump[i] = kotlin.math.abs(diff - prev)
            prev = diff
        }
        // 只取**局部极大**且超过阈值的日子。
        //
        // 为什么必须是局部极大：送股（k<1）时 `raw - qfq` 会随股价一起变大，普通涨跌每天都会
        // 造出 0.1%~1% 的"跳变"，单靠阈值会在送股前几周凭空插出假事件（实测合成样本：
        // 10 送 10 在 01-05 就误判成事件，把整段历史的 k 提前作用了）。而真正的除权日一定是
        // 那一段里的**最大跳变**，所以"局部极大 + 阈值"两条一起用才稳。
        val out = ArrayList<Int>()
        for (i in 1 until n) {
            val j = jump[i]
            if (j <= 0.01) continue
            val rel = j / maxOf(1.0, raws[i].close)
            if (rel <= 0.001) continue
            val left = if (i >= 2) jump[i - 1] else 0.0
            val right = if (i + 1 < n) jump[i + 1] else 0.0
            if (j >= left && j >= right) out.add(days[i])
        }
        return out.sorted()
    }
}
