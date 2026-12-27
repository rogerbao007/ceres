// gate: full
package com.ceres.preview

import com.ceres.data.Capital
import com.ceres.ui.analysis.MarketEnvironment
import com.ceres.ui.component.NumTier
import com.ceres.ui.component.numTier

/**
 * A 线（r3d-ui A 文件）**纯逻辑**回归：窄屏自适应字号、市场情绪方向与措辞、资金流口径。
 *
 * 跑法（顶层 fun main → 类名带 `Kt`）：
 *   ./tools/gbuild.sh :preview:probe -PprobeMain=com.ceres.preview.UIFixProbeAKt --offline --console=plain -q
 *
 * 为什么这三组必须进探针而不是只看样张：它们是**判据类**缺陷（不是"画得好不好"），
 * 出图只能证明"这一屏此刻的样子"，而它们会在数据一变、字号一变、换一页时重新长出来：
 *  · A-020/021/029/030/033（B-032/033/051）：字号档位必须随"有效宽度"单调降级，
 *    否则 360dp + 125% 又把数字切成省略号；
 *  · A-034/A-035：涨跌家数的**方向**（跌在左）与定性词必须同屏一致；
 *  · B-081/B-015/B-082：资金四档条负数必须画在中心线左侧；报价未知时不许写「股价基本走平」。
 *
 * 输出：`preview/build/ui-fix-a.txt`（结论行 `UI-FIX-A: pass=N fail=M`）。
 */
fun main() {
    var fail = 0
    var pass = 0
    val lines = StringBuilder()
    fun check(name: String, ok: Boolean, detail: String) {
        if (ok) pass++ else fail++
        val s = (if (ok) "PASS " else "FAIL ") + name + " — " + detail
        println(s)
        lines.appendLine(s)
    }

    // ── ① 字号档位（A-020/021/029/030/033）────────────────────────────────────
    // 四格栅格在 360dp×125 时单格 ≈ 73dp@1.25 → 有效 58dp，必须落到 CRAMPED（不许当宽裕）。
    check("numTier(73dp, 1.25x) = CRAMPED",
        numTier(73f, 1.25f) == NumTier.CRAMPED, "实际=" + numTier(73f, 1.25f))
    check("numTier(84dp, 1.0x) = TIGHT",
        numTier(84f, 1.0f) == NumTier.TIGHT, "实际=" + numTier(84f, 1.0f))
    check("numTier(120dp, 1.0x) = ROOMY",
        numTier(120f, 1.0f) == NumTier.ROOMY, "实际=" + numTier(120f, 1.0f))
    // 档位顺序按"越来越宽"排（枚举声明是 ROOMY→CRAMPED，ordinal 方向相反，不能直接比 ordinal）
    val tierRank = listOf(NumTier.CRAMPED, NumTier.TIGHT, NumTier.ROOMY)
    var mono = true
    var prev = -1
    for (w in listOf(40f, 60f, 70f, 90f, 100f, 140f, 200f)) {
        val idx = tierRank.indexOf(numTier(w, 1.0f))
        if (idx < prev) mono = false
        prev = idx
    }
    check("numTier 随宽度单调（40→200dp 不回头）", mono, "末档=" + numTier(200f, 1.0f))

    // ── ② 市场情绪定性词（A-034/A-035）────────────────────────────────────────
    fun mood(up: Int, down: Int) = com.ceres.ui.screen.moodWord(MarketEnvironment(breadthUp = up, breadthDown = down))
    check("moodWord(313 涨 / 5235 跌) = 偏空", mood(313, 5235) == "偏空", "实际=" + mood(313, 5235))
    check("moodWord(2987 涨 / 2134 跌) = 偏多", mood(2987, 2134) == "偏多", "实际=" + mood(2987, 2134))
    check("moodWord(0/0) = 空串（未知不下结论）", mood(0, 0) == "", "实际=" + mood(0, 0))
    check("moodWord(0 涨 / 1200 跌) = 普遍下跌", mood(0, 1200) == "普遍下跌", "实际=" + mood(0, 1200))

    // ── ③ 资金四档条方向（B-081）──────────────────────────────────────────────
    check("bucketIsOutflow(-1.0) = true", com.ceres.ui.component.bucketIsOutflow(-1.0),
        "实际=" + com.ceres.ui.component.bucketIsOutflow(-1.0))
    check("bucketIsOutflow(+1.0/0.0) = false",
        !com.ceres.ui.component.bucketIsOutflow(1.0) && !com.ceres.ui.component.bucketIsOutflow(0.0),
        "实际=+" + com.ceres.ui.component.bucketIsOutflow(1.0) + "/0=" + com.ceres.ui.component.bucketIsOutflow(0.0))
    check("bucketFill(-5, 10) = 0.5",
        kotlin.math.abs(com.ceres.ui.component.bucketFill(-5.0, 10.0) - 0.5f) < 1e-6,
        "实际=" + com.ceres.ui.component.bucketFill(-5.0, 10.0))
    check("bucketFill 下限 0.02", kotlin.math.abs(com.ceres.ui.component.bucketFill(0.0, 10.0) - 0.02f) < 1e-6,
        "实际=" + com.ceres.ui.component.bucketFill(0.0, 10.0))
    check("bucketFill 上限 1.0", kotlin.math.abs(com.ceres.ui.component.bucketFill(30.0, 10.0) - 1.0f) < 1e-6,
        "实际=" + com.ceres.ui.component.bucketFill(30.0, 10.0))
    check("bucketFill(maxAbs=0) 有限，不出 NaN",
        com.ceres.ui.component.bucketFill(0.0, 0.0).isFinite(),
        "实际=" + com.ceres.ui.component.bucketFill(0.0, 0.0))

    // ── ④ 报价未知时的资金解读措辞（B-015/B-082）──────────────────────────────
    val cap = Capital(secid = "1.600519", mainNet = 0.0, superNet = 0.0, largeNet = 0.0,
        mediumNet = 0.0, smallNet = 0.0)
    val unknown = com.ceres.ui.screen.capitalReadout(cap, 0.0, null, priceKnown = false)
    check("报价未知时写「没取到」而不是「走平」",
        unknown.contains("没取到") && !unknown.contains("走平"), "实际=" + unknown)
    check("报价未知时不编方向", unknown.contains("不判多空"), "实际=" + unknown)
    val known = com.ceres.ui.screen.capitalReadout(cap.copy(mainNet = 1.2e8), 2.0, 1.2, priceKnown = true)
    check("报价已知且上涨时给出涨跌", known.contains("+2.00%"), "实际=" + known)
    check("报价已知时不出现「没取到」", !known.contains("没取到"), "实际=" + known)


    // ── ⑤ 第二批（A-009/A-010/A-017/A-026/A-038）──────────────────────────────

    check("humanize: financials() not supported → 人话",
        com.ceres.ui.screen.humanizeFundamentalErr("财报接口: financials() not supported")
            == "该数据源暂未提供财报数据",
        "实际=" + com.ceres.ui.screen.humanizeFundamentalErr("财报接口: financials() not supported"))
    check("humanize: 空原因不印空串",
        com.ceres.ui.screen.humanizeFundamentalErr(null) == "接口没有返回具体原因",
        "实际=" + com.ceres.ui.screen.humanizeFundamentalErr(null))
    check("humanize: 内部方法签名被脱敏，其余措辞保留",
        com.ceres.ui.screen.humanizeFundamentalErr("financials() 超时，2 分钟后重试")
            .let { it.contains("()") && it.contains("2 分钟后重试") }.not(),
        "实际=" + com.ceres.ui.screen.humanizeFundamentalErr("financials() 超时，2 分钟后重试"))
    check("humanize: 中文人话不被改写",
        com.ceres.ui.screen.humanizeFundamentalErr("源限流，2 分钟后重试") == "源限流，2 分钟后重试",
        "实际=" + com.ceres.ui.screen.humanizeFundamentalErr("源限流，2 分钟后重试"))

    // A-017：支撑/阻力价签必须带身份前缀，且价格两位小数不丢
    check("srLabel(支撑 3.4) = 支 3.40",
        com.ceres.ui.chart.srLabel(com.ceres.ui.indicator.SrKind.SUPPORT, 3.4) == "支 3.40",
        "实际=" + com.ceres.ui.chart.srLabel(com.ceres.ui.indicator.SrKind.SUPPORT, 3.4))
    check("srLabel(阻力 3.56) = 阻 3.56",
        com.ceres.ui.chart.srLabel(com.ceres.ui.indicator.SrKind.RESISTANCE, 3.56) == "阻 3.56",
        "实际=" + com.ceres.ui.chart.srLabel(com.ceres.ui.indicator.SrKind.RESISTANCE, 3.56))

    // A-026：半条曲线的判据（起点偏后 = 半条；null/从头开始 = 完整）
    check("sparkStartsLate([0.52…]) = true（半条）",
        com.ceres.ui.screen.sparkStartsLate(listOf(0.52f, 0.6f, 0.9f)),
        "实际=" + com.ceres.ui.screen.sparkStartsLate(listOf(0.52f, 0.6f, 0.9f)))
    check("sparkStartsLate([0.02…]) = false（完整）",
        !com.ceres.ui.screen.sparkStartsLate(listOf(0.02f, 0.4f, 0.9f)),
        "实际=" + com.ceres.ui.screen.sparkStartsLate(listOf(0.02f, 0.4f, 0.9f)))
    check("sparkStartsLate(null) = false（不误报）",
        !com.ceres.ui.screen.sparkStartsLate(null),
        "实际=" + com.ceres.ui.screen.sparkStartsLate(null))

    // A-038：同一个字「轮」不许指两件事 —— 跑分析用「次」，辩论才用「轮」
    check("historyLabel(0,0,0) 用「次」不用「轮」",
        com.ceres.ui.screen.historyLabel(0, 0, 0).let { it.contains("次") && !it.contains("轮") },
        "实际=" + com.ceres.ui.screen.historyLabel(0, 0, 0))
    check("historyLabel(3,2,3) 先报磁盘条数",
        com.ceres.ui.screen.historyLabel(3, 2, 3).startsWith("历史 2 条") &&
            !com.ceres.ui.screen.historyLabel(3, 2, 3).contains("轮"),
        "实际=" + com.ceres.ui.screen.historyLabel(3, 2, 3))


    // 传实际内宽，临界值必须扣除列间距，放大字体时按单格降列。
    for ((width, scale, expected) in listOf(Triple(348f, 1f, 4), Triple(347f, 1f, 3),
        Triple(300f, 1.25f, 2), Triple(300f, 2f, 1), Triple(324f, 2f, 2))) {
        val count = com.ceres.ui.component.statColumns(width, scale)
        check("估值网格 $width dp × $scale", count == expected, "实际=$count")
    }
    check("带币种预留宽度", com.ceres.ui.component.statColumns(300f, 1f, 3) == 2 &&
        com.ceres.ui.component.statColumns(400f, 1f, 3) == 3, "币种不足或超列")


    // ── ⑥ 快批（A-011 / A-027 同型）──────────────────────────────────────────
    // A-011：资讯时刻全站一个格式；源写法（东财 `2026年11月21日 10:42`）不再原样上屏
    check("newsTimeLabel(中文日期) = 11-21 10:42",
        com.ceres.ui.screen.newsTimeLabel("2026年11月21日 10:42") == "11-21 10:42",
        "实际=" + com.ceres.ui.screen.newsTimeLabel("2026年11月21日 10:42"))
    check("newsTimeLabel(ISO) = 11-21 10:42",
        com.ceres.ui.screen.newsTimeLabel("2026-11-21 10:42") == "11-21 10:42",
        "实际=" + com.ceres.ui.screen.newsTimeLabel("2026-11-21 10:42"))
    check("newsTimeLabel(已归一) 不变",
        com.ceres.ui.screen.newsTimeLabel("11-21 15:02") == "11-21 15:02",
        "实际=" + com.ceres.ui.screen.newsTimeLabel("11-21 15:02"))
    check("newsTimeLabel(空) = 空串（不印假时刻）",
        com.ceres.ui.screen.newsTimeLabel("") == "",
        "实际=「" + com.ceres.ui.screen.newsTimeLabel("") + "」")


    // ── ⑦ B-079/B-080 聚合失败带 ─────────────────────────────────────────────
    fun bandText(f: List<String>, n: Int, at: String?) =
        com.ceres.ui.component.failureBandText(f, n, at)
    check("band: 部分失败说清「N 块里 M 块」",
        bandText(listOf("大盘", "板块"), 5, "12:34").startsWith("5 块里 2 块没取到：大盘、板块"),
        "实际=" + bandText(listOf("大盘", "板块"), 5, "12:34"))
    check("band: 部分失败要写「其余照常显示」",
        bandText(listOf("大盘"), 5, null).contains("其余照常显示"),
        "实际=" + bandText(listOf("大盘"), 5, null))
    check("band: 全失败说「全都没取到」",
        bandText(listOf("大盘", "指数走势", "涨跌家数", "板块", "榜单"), 5, null).contains("全都没取到"),
        "实际=" + bandText(listOf("大盘", "指数走势", "涨跌家数", "板块", "榜单"), 5, null))
    check("band: 知道时刻才写「上次成功」",
        bandText(listOf("板块"), 5, "12:34").contains("上次成功 12:34") &&
            !bandText(listOf("板块"), 5, null).contains("上次成功"),
        "实际=" + bandText(listOf("板块"), 5, null))
    check("band: 没有失败就不画（空串）",
        bandText(emptyList(), 5, "12:34") == "",
        "实际=「" + bandText(emptyList(), 5, "12:34") + "」")
    check("bandClockLabel(0/null) = null（不编时间）",
        com.ceres.ui.component.bandClockLabel(0L) == null &&
            com.ceres.ui.component.bandClockLabel(null) == null,
        "实际=" + com.ceres.ui.component.bandClockLabel(0L))

    val f = java.io.File("build/ui-fix-a.txt")
    f.parentFile?.mkdirs()
    val verdict = "UI-FIX-A: pass=$pass fail=$fail"
    println(verdict)
    lines.appendLine(verdict)
    f.writeText(lines.toString())
    ProbeGate.exit(fail)
}
