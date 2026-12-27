
//

//   预警编辑器**已经开着**时，从通知栏又点了另一条预警（或个股页再点一次「预警」），
//   旧实现把 `editor = EditorSeed(...)` 直接换掉 —— `AlertEditor` 内部状态是 `remember{}`


//   两种后果都是"数据丢了且没人说"。
//
// 判据（四条，都能被"把实现退回去"弄红）：
//   P  纯策略 `retargetDecision`：同标的→SAME_TARGET / 未改→DIRECT_SWITCH / 改过→CONFIRM，
//      含空请求、认不出标的、带空格、同代码不同市场四个边角；
//   A1 未改过 + 新标的：**直接切**（标的/阈值都换成新票的），且存下去的是界面上那只；
//   A2 改过 + 新标的：先出确认条，**一个字段都不动**；点「保留当前编辑」→ 原输入原样留着；
//   A3 改过 + 新标的：点「切换到 X」→ 编辑器按新标的重建（口径回到默认、阈值取新票现价）；

// 反向对照（写死在断言里）：A1 若退回旧实现，标的会停在 `1.600519`（旧 UI 不改），必红。
//
// 跑法：
// ```
// . tools/env.sh && ./tools/gbuild.sh :preview:probe -PprobeMain=com.ceres.preview.AlertRetargetProbeKt --offline
// ```
// 结果写 `preview/build/alert-retarget.txt`（末行 `RESULT pass=N fail=M`），有 FAIL → exit 1。
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.ceres.preview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.click
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import com.ceres.data.MarketMode
import com.ceres.data.Quote
import com.ceres.data.Result
import com.ceres.ui.AlertKind
import com.ceres.ui.AppState
import com.ceres.ui.PriceAlert
import com.ceres.ui.data.MockRepository
import com.ceres.ui.screen.AlertEditor
import com.ceres.ui.screen.AlertRetarget
import com.ceres.ui.screen.EditorSeed
import com.ceres.ui.screen.retargetDecision
import com.ceres.ui.theme.AppTheme
import com.ceres.ui.theme.DisplayPrefs
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import java.util.Locale
import kotlin.math.abs

private val lines = ArrayList<String>()

private fun log(s: String) {
    lines += s
    println("[probe] $s")
    System.out.flush()

    runCatching { File("build/alert-retarget-progress.txt").writeText(lines.joinToString("\n") + "\n") }
}

private var pass = 0
private var fail = 0

private fun ok(s: String) {
    pass++
    log("PASS  $s")
}

private fun bad(s: String) {
    fail++
    log("FAIL  $s")
}

/** Java 的 `%.2f` 与生产 `fmt2` 同一套舍入：探针算期望值必须用同一个格式化器，不许自己 round。 */
private fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)

// ────────────────────────────────────────────────────────────── 离屏 UI 小工具

private fun SkikoComposeUiTest.frame() {
    runCatching { mainClock.advanceTimeByFrame() }
}

private fun SkikoComposeUiTest.pump(frames: Int = 10, sleepMs: Long = 45) {
    repeat(frames) {
        frame()
        Thread.sleep(sleepMs)
    }
}

private fun SkikoComposeUiTest.has(text: String): Boolean = runCatching {
    onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
}.getOrDefault(false)

/** 两个输入框的当前值（未合并树里的 `EditableText`；`Text` 里没有输入值）。 */
private fun SkikoComposeUiTest.fields(): List<String> = runCatching {
    onAllNodes(
        SemanticsMatcher("editable") { it.config.contains(SemanticsProperties.EditableText) },
        useUnmergedTree = true,
    ).fetchSemanticsNodes().map {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text?.trim() ?: ""
    }
}.getOrElse {
    log("  读输入框失败：${it::class.simpleName}: ${it.message}")
    emptyList()
}

/**
 * 按语义节点中心打一次**真实触摸**（不是 `performClick`）。
 *
 * 为什么：这两类控件的 clickable 挂在 Box/TextButton 上，而文字节点自身没有 click 动作，
 * `performClick` 会抛 "no click action" —— 那会把"按钮没接线"和"测试不会点"混为一谈
 * （`DiagProbe` 踩过）。`performTouchInput` 在节点自己的窗口里注入，弹窗（Dialog）也能点。
 */
private fun SkikoComposeUiTest.tap(text: String): Boolean {
    frame()
    val found = runCatching {
        onAllNodesWithText(text, substring = false, useUnmergedTree = true).fetchSemanticsNodes().size
    }.getOrDefault(0)
    if (found == 0) {
        log("  点击失败：语义树里没有「$text」")
        return false
    }
    val node = onAllNodesWithText(text, substring = false, useUnmergedTree = true).onFirst()

    // 失败再补一次节点中心的真实触摸（clickable 挂在父 Box 上的 chip/按钮走这条）。
    runCatching { node.performClick() }
        .onSuccess { return true }
        .onFailure { log("  语义点击不可用（${it::class.simpleName}），改用真实触摸：「$text」") }
    return runCatching {
        node.performTouchInput { click() }
        true
    }.onFailure { log("  点击失败：「$text」— ${it::class.simpleName}: ${it.message}") }
        .getOrDefault(false)
}

/** 出图：`../shots/alerts-retarget-<tag>.png`（与 `AlertSaveUiProbe` 同一套落盘习惯）。 */
private fun SkikoComposeUiTest.shot(tag: String) {
    runCatching {
        val bmp = captureToImage()
        val bytes = Image.makeFromBitmap(bmp.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!.bytes
        val path = "../shots/alerts-retarget-$tag.png"
        File(path).also { it.parentFile?.mkdirs() }.writeBytes(bytes)
        log("样张  $path (${bmp.width}x${bmp.height}, ${bytes.size} B)")
    }.onFailure { log("FAIL  存图 $tag 失败：${it::class.simpleName}: ${it.message}") }
}

/**
 * 编辑器 + **与生产一致的外壳**（`AlertsScreen.kt` 里那几行：换标的 = 换 seed + `key(seed)` 重建）。
 *
 * 为什么外壳要照抄：被测的是"父层把请求交给编辑器、编辑器决定切/不切"这条链路；
 * 少抄 `key(seed)` 就等于测了个假的（旧实现正是没有 key 才界面不改）。
 */
private class EditorHost(
    initial: EditorSeed,
    val quotes: List<Quote>,
    val app: AppState,
) {
    var seed by mutableStateOf(initial)
    var pending by mutableStateOf<EditorSeed?>(null)
    var switched = 0
    var kept = 0
    var saved: PriceAlert? = null
}

@Composable
private fun EditorUnderTest(h: EditorHost) {
    key(h.seed) {
        AlertEditor(
            state = h.app,
            seed = h.seed,
            quotes = h.quotes,
            watchlist = emptyList(),
            pendingTarget = h.pending,
            onPendingResolved = { apply ->
                val p = h.pending
                h.pending = null
                if (apply && p != null) {
                    h.seed = p
                    h.switched++
                } else if (!apply) {
                    h.kept++
                }
            },
            onDismiss = {},
            onSave = { h.saved = it },
        )
    }
}

private fun newApp(): AppState = AppState(repo = MockRepository { MarketMode.CN })

/** 一个 UI 臂：起场景、跑 [body]，把异常转成 FAIL 而不是整个进程挂掉。 */
private fun arm(name: String, body: SkikoComposeUiTest.(EditorHost, Double, Double) -> Unit) {
    val priceA = mockPrice("1.600519")
    val priceB = mockPrice("0.000001")
    if (priceA <= 0.0 || priceB <= 0.0) {
        bad("[$name] MockRepository 拿不到现价（A=$priceA B=$priceB），用例无法执行")
        return
    }
    val quotes = runBlocking {
        when (val r = MockRepository { MarketMode.CN }.quotes(listOf("1.600519", "0.000001"))) {
            is Result.Ok -> r.value
            is Result.Err -> emptyList()
        }
    }
    val host = EditorHost(EditorSeed("1.600519", "贵州茅台", priceA), quotes, newApp())
    val t = SkikoComposeUiTest(width = 1080, height = 2400, density = Density(2.75f))
    try {
        t.runTest {
            // autoAdvance 必须在 setContent **之前**关：Dialog 首帧有一次测量/布局，
            // 开着自动推进时 `waitForIdle` 会一直等"下一帧"（A11yProbe 踩过整轮静默挂死）。
            mainClock.autoAdvance = false
            setContent { AppTheme(darkTheme = true, upIsRed = true) { EditorUnderTest(host) } }
            pump(frames = 14, sleepMs = 55)
            this.body(host, priceA, priceB)
        }
    } catch (e: Throwable) {
        bad("[$name] 场景异常：${e::class.simpleName}: ${e.message}")
    }
}

private fun mockPrice(secid: String): Double = runBlocking {
    when (val r = MockRepository { MarketMode.CN }.quotes(listOf(secid))) {
        is Result.Ok -> r.value.firstOrNull()?.price ?: 0.0
        is Result.Err -> 0.0
    }
}

// ────────────────────────────────────────────────────────────── 主流程

fun main() {
    // 看门狗：真挂住就落盘再退出（别把共享 Gradle 锁拖死）
    Thread {
        Thread.sleep(240_000)
        log("WATCHDOG 240s 未结束，强制退出（防止拖住 Gradle 锁）")
        writeReport("WATCHDOG")
        Runtime.getRuntime().halt(2)
    }.apply { isDaemon = true; start() }

    DisplayPrefs.disclaimerAccepted = true
    DisplayPrefs.quoteRefreshSeconds = 3600

    // ── P 纯策略（三档 + 四个边角） ─────────────────────────────────────────
    log("=== P 纯策略 retargetDecision（QF-551 的三档口径）===")
    check("P1 同一只标的 + 改过 → 不重置", retargetDecision("1.600519", "1.600519", true), AlertRetarget.SAME_TARGET)
    check("P2 换标的 + 没改过 → 直接切", retargetDecision("1.600519", "0.000001", false), AlertRetarget.DIRECT_SWITCH)
    check("P3 换标的 + 改过 → 先确认", retargetDecision("1.600519", "0.000001", true), AlertRetarget.CONFIRM)
    check("P4 当前认不出标的 + 没改过 → 直接切", retargetDecision(null, "0.000001", false), AlertRetarget.DIRECT_SWITCH)
    check("P5 当前认不出标的 + 改过 → 先确认", retargetDecision(null, "0.000001", true), AlertRetarget.CONFIRM)
    check("P6 请求没带标的 → 什么都不做（不重置）", retargetDecision("1.600519", "  ", true), AlertRetarget.SAME_TARGET)
    check("P7 带空格的同一 secid → 归一成同一只（不重置）", retargetDecision("1.600519", " 1.600519 ", true), AlertRetarget.SAME_TARGET)
    // 防偷懒实现（只比 6 位数字）：同代码不同市场是两只完全不同的票
    check(
        "P8 同代码不同市场（0.600519 vs 1.600519）→ 不是同一只（改过要确认）",
        retargetDecision("1.600519", "0.600519", true),
        AlertRetarget.CONFIRM,
    )

    // ── A1 未改过 + 新标的：直接切 ───────────────────────────────────────────
    log("=== A1 未改过 → 直接切（旧实现在这里必红）===")
    arm("A1") { host, priceA, priceB ->
        val f0 = fields()
        if (f0.size >= 2 && f0[0] == "1.600519") ok("[A1] 起始编辑器标的 = 1.600519")
        else bad("[A1] 起始编辑器标的不是 1.600519（fields=$f0）")
        val defaultA = fmt2(priceA * 1.02)
        if (f0.getOrNull(1) == defaultA) ok("[A1] 默认阈值 = 现价×1.02 = $defaultA")
        else bad("[A1] 默认阈值不是 $defaultA（fields=$f0）")

        host.pending = EditorSeed("0.000001", "平安银行", priceB)
        pump(frames = 12)
        val f1 = fields()
        if (f1.getOrNull(0) == "0.000001") ok("[A1] 直接切：标的 1.600519 → 0.000001（界面上真的换了）")
        else bad("[A1] 直接切失败：标的仍是 ${f1.getOrNull(0)}（旧实现形态：界面停在旧标的）")
        val defaultB = fmt2(priceB * 1.02)
        if (f1.getOrNull(1) == defaultB) ok("[A1] 直接切：阈值按新票现价重建 = $defaultB")
        else bad("[A1] 直接切后阈值 = ${f1.getOrNull(1)}（期望 $defaultB）")
        if (!has("保留当前编辑")) ok("[A1] 没改过时不弹确认条（少点一次）")
        else bad("[A1] 没改过却弹了确认条")
        if (host.switched == 1 && host.pending == null) ok("[A1] 请求被消费并切了一次（switched=${host.switched}）")
        else bad("[A1] 切换计数异常 switched=${host.switched} pending=${host.pending?.secid}")
        shot("a1-direct-switch")

        // 端到端：界面显示的那只 = 存下去的那只
        tap("保存")
        pump(frames = 10)
        val saved = host.saved
        if (saved != null && saved.secid == "0.000001" && abs(saved.threshold - priceB * 1.02) < 0.011) {
            ok("[A1] 保存的 secid=${saved.secid} threshold=${saved.threshold}（与界面一致）")
        } else {
            bad("[A1] 保存内容与界面不一致：${saved?.secid ?: "null"} / ${saved?.threshold}")
        }
    }

    // ── A2 改过 + 新标的：先确认 → 保留当前编辑 ─────────────────────────────
    log("=== A2 改过 → 先确认 → 保留（输入一个字都不许丢）===")
    arm("A2") { host, _, _ ->
        if (!tap("涨幅达到")) bad("[A2] 点不到「涨幅达到」口径 chip")
        pump(frames = 8)
        val editedFields = fields()
        if (editedFields.getOrNull(1) == "5.0") ok("[A2] 已改口径：阈值 = 5.0（% 档默认值）")
        else bad("[A2] 改口径后阈值 = ${editedFields.getOrNull(1)}（期望 5.0）")

        host.pending = EditorSeed("0.000001", "平安银行", 0.0)
        pump(frames = 12)
        if (has("保留当前编辑")) ok("[A2] 改过 → 出了确认条")
        else bad("[A2] 改过却没有确认条（请求被静默处理）")
        if (has("切换到 平安银行")) ok("[A2] 确认条给出了「切换到 平安银行」这个明确出口")
        else bad("[A2] 确认条缺少带新标的名的「切换」按钮")
        val whileAsking = fields()
        if (whileAsking.getOrNull(0) == "1.600519" && whileAsking.getOrNull(1) == "5.0") {
            ok("[A2] 确认条在场时字段未被改动（标的=1.600519 阈值=5.0）")
        } else {
            bad("[A2] 确认条在场时字段被改了：$whileAsking")
        }
        if (host.pending != null) ok("[A2] 用户没答之前请求不判死（pending 仍在）")
        else bad("[A2] 用户没答就消费掉了请求")
        shot("a2-confirm-band")

        if (!tap("保留当前编辑")) bad("[A2] 点不到「保留当前编辑」")
        pump(frames = 10)
        val after = fields()
        if (!has("保留当前编辑")) ok("[A2] 点「保留」后确认条撤掉")
        else bad("[A2] 点「保留」后确认条还在")
        if (after.getOrNull(0) == "1.600519" && after.getOrNull(1) == "5.0") {
            ok("[A2] 保留生效：标的仍是 1.600519、阈值仍是 5.0（用户输入没丢）")
        } else {
            bad("[A2] 保留失败：字段变了 $after")
        }
        if (has("当日涨幅 ≥ 阈值时提醒（如 5 表示 +5%）")) ok("[A2] 保留生效：口径仍是「涨幅达到」")
        else bad("[A2] 保留后口径被重置了")
        if (host.switched == 0 && host.seed.secid == "1.600519" && host.pending == null) {
            ok("[A2] 保留 = 不切换：seed 仍是 1.600519、请求作废")
        } else {
            bad("[A2] 保留后状态异常 seed=${host.seed.secid} switched=${host.switched} pending=${host.pending?.secid}")
        }
        shot("a2-kept")
    }

    // ── A3 改过 + 新标的：确认 → 切换 ───────────────────────────────────────
    log("=== A3 改过 → 确认 → 切换（按新标的重建，丢的是「确认过会丢的」那部分）===")
    arm("A3") { host, _, priceB ->
        if (!tap("涨幅达到")) bad("[A3] 点不到「涨幅达到」口径 chip")
        pump(frames = 8)
        host.pending = EditorSeed("0.000001", "平安银行", priceB)
        pump(frames = 12)
        if (!has("切换到 平安银行")) bad("[A3] 改过后没有出现「切换到 平安银行」")
        if (!tap("切换到 平安银行")) bad("[A3] 点不到「切换到 平安银行」")
        pump(frames = 14)
        val f = fields()
        if (host.seed.secid == "0.000001" && f.getOrNull(0) == "0.000001") {
            ok("[A3] 切换生效：标的 = 0.000001（seed 与界面一致）")
        } else {
            bad("[A3] 切换失败：seed=${host.seed.secid} 界面标的=${f.getOrNull(0)}")
        }
        val defaultB = fmt2(priceB * 1.02)
        if (f.getOrNull(1) == defaultB) ok("[A3] 重建后阈值 = 新票现价×1.02 = $defaultB")
        else bad("[A3] 重建后阈值 = ${f.getOrNull(1)}（期望 $defaultB）")
        if (!has("保留当前编辑")) ok("[A3] 切换后确认条撤掉")
        else bad("[A3] 切换后确认条还在")
        if (has("现价 ≥ 目标价时提醒（是水平判定，不要求刚刚上穿）")) ok("[A3] 重建后口径回到默认「价格达到」")
        else bad("[A3] 重建后口径没有回到默认（用户确认过的丢弃没发生）")
        shot("a3-switched")

        tap("保存")
        pump(frames = 10)
        val saved = host.saved
        if (saved != null && saved.secid == "0.000001" && saved.kind == AlertKind.PRICE_ABOVE &&
            abs(saved.threshold - priceB * 1.02) < 0.011
        ) {
            ok("[A3] 保存的是一条全新口径的新票预警（${saved.condition}）")
        } else {
            bad("[A3] 切换后保存内容不对：${saved?.secid} ${saved?.kind} ${saved?.threshold}")
        }
    }

    // ── A4 同一只标的再来一次：不重置 ───────────────────────────────────────
    log("=== A4 同标的请求 → 不重置（也不打扰）===")
    arm("A4") { host, priceA, _ ->
        if (!tap("价格跌到")) bad("[A4] 点不到「价格跌到」口径 chip")
        pump(frames = 8)
        val before = fields()
        val expectDown = fmt2(priceA * 0.98)
        if (before.getOrNull(1) == expectDown) ok("[A4] 已改口径：阈值 = 现价×0.98 = $expectDown")
        else bad("[A4] 改口径后阈值 = ${before.getOrNull(1)}（期望 $expectDown）")

        host.pending = EditorSeed("1.600519", "贵州茅台", priceA)
        pump(frames = 12)
        val after = fields()
        if (after == before) ok("[A4] 同标的请求：输入逐字不变（${after.joinToString(" / ")}）")
        else bad("[A4] 同标的请求把输入改了：before=$before after=$after")
        if (!has("保留当前编辑")) ok("[A4] 同标的不弹确认条")
        else bad("[A4] 同标的却弹了确认条")
        if (host.switched == 0 && host.pending == null && host.kept >= 1) {
            ok("[A4] 同标的按「不重置」处理（switched=0 kept=${host.kept}）")
        } else {
            bad("[A4] 同标的状态异常 switched=${host.switched} kept=${host.kept} pending=${host.pending?.secid}")
        }
        if (has("现价 ≤ 目标价时提醒（是水平判定，不要求刚刚下破）")) ok("[A4] 口径仍是「价格跌到」（没被重建）")
        else bad("[A4] 口径被重置了")
        shot("a4-same-target")
    }

    writeReport("RUN")
    ProbeGate.exit(pass, fail)
}

/** 纯函数断言：值比较 + 打印期望/实测，红的时候能一眼看出哪个档错。 */
private fun <T> check(name: String, actual: T, expected: T) {
    if (actual == expected) ok("$name（实测 $actual）") else bad("$name：实测 $actual，期望 $expected")
}

private fun writeReport(tag: String) {
    val text = buildString {
        lines.forEach { appendLine(it) }
        appendLine("---- $tag: pass=$pass fail=$fail（AlertRetargetProbe / QF-551）")
        appendLine(if (fail == 0) "RESULT pass=$pass fail=0" else "RESULT pass=$pass fail=$fail")
    }
    runCatching {
        File("build/alert-retarget.txt").also { it.parentFile?.mkdirs() }
            .writeText(text, Charsets.UTF_8)
    }.onFailure { println("[probe] 写报告失败：${it.message}") }
    println("[probe] ---- $tag: pass=$pass fail=$fail")
}
