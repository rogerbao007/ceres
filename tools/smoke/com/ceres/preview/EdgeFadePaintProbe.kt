// gate: quick 40
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.ceres.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ceres.ui.CeresTheme
import com.ceres.ui.component.EdgeFade
import com.ceres.ui.component.EdgeSide
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.system.exitProcess


private const val W = 1080
private const val H = 2400
private const val DENSITY = 2.75f

/** 行高 40dp（2.75 密度 = 110px）；渐隐带取组件默认 28dp。 */
private const val ROW_DP = 40
private const val FADE_DP = 28
private val ROW_H_PX = ROW_DP * DENSITY

/** 行色纯红：用"离红多远"判渐变，与深浅主题的底色无关。 */
private const val ROW_R = 0xE5
private const val ROW_G = 0x39
private const val ROW_B = 0x35
private val ROW_COLOR = Color(0xFFE53935)

/** A3 的"整屏高度"替身。 */
private const val COLUMN_DP = 600

private val lines = StringBuilder()
private var pass = 0
private var fail = 0

private fun line(s: String) {
    lines.append(s).append('\n')
    println(s.replace(Regex("[^\\x20-\\x7E]"), "?"))
}

private fun ok(name: String, detail: String) {
    pass++
    line("PASS  $name  ($detail)")
}

private fun bad(name: String, detail: String) {
    fail++
    line("FAIL  $name  <- $detail")
}

/** 按 `Modifier.testTag` 选节点（本构建里没有 `hasTestTag` 扩展，用 SemanticsProperties 显式匹配）。 */
private fun tagged(tag: String): SemanticsMatcher = SemanticsMatcher("testTag=$tag") { node ->
    runCatching { node.config.getOrNull(SemanticsProperties.TestTag) == tag }.getOrDefault(false)
}

private fun SkikoComposeUiTest.node(tag: String): SemanticsNodeInteraction? = runCatching {
    onAllNodes(tagged(tag), useUnmergedTree = true)[0]
}.getOrNull()

private fun SkikoComposeUiTest.pump(frames: Int = 12, sleepMs: Long = 40) {
    repeat(frames) {
        runCatching { mainClock.advanceTimeByFrame() }
        Thread.sleep(sleepMs)
    }
}

/** 节点几何（px）。0 高节点仍可能在语义树里，所以高度必须单独读。 */
private data class Geom(val top: Float, val h: Float, val w: Float)

private fun geom(n: SemanticsNodeInteraction?): Geom? = n?.let {
    runCatching {
        val b = it.fetchSemanticsNode().boundsInRoot
        Geom(b.top, b.height, b.width)
    }.getOrNull()
}

private fun px(dp: Float): Int = (dp * DENSITY).toInt()

/** 像素与纯红行的距离（R/G/B 绝对差之和）：0 = 完全就是行色。 */
private fun redDistance(img: BufferedImage, x: Int, y: Int): Int {
    val rgb = img.getRGB(x.coerceIn(0, img.width - 1), y.coerceIn(0, img.height - 1))
    val r = (rgb shr 16) and 0xFF
    val g = (rgb shr 8) and 0xFF
    val b = rgb and 0xFF
    return abs(r - ROW_R) + abs(g - ROW_G) + abs(b - ROW_B)
}

/** 一段"横滚行 + 一端渐隐"；父 Box 无界（null）或定高。 */
@Composable
private fun fadeRow(side: EdgeSide, parentHeightDp: Int?) {
    val fadeTag = if (side == EdgeSide.End) "fade-end" else "fade-start"
    Box(
        Modifier
            .fillMaxWidth()
            .then(if (parentHeightDp != null) Modifier.height(parentHeightDp.dp) else Modifier)
            .testTag("fade-box"),
    ) {
        // "行"做成整条纯红：像素判据要的是"这块颜色离行色多远"，
        // 有文字的话左侧渐隐带会压到字形上，白色像素本身就会让"偏离行色"这条假绿。
        Box(
            Modifier
                .fillMaxWidth()
                .height(ROW_DP.dp)
                .background(ROW_COLOR)
                .testTag("chip-row"),
        )
        EdgeFade(
            side,
            Modifier
                .align(if (side == EdgeSide.End) Alignment.CenterEnd else Alignment.CenterStart)
                .testTag(fadeTag),
        )
    }
}

/**
 * 一条臂：同一份"行 + 遮罩"，放进无界 / 有界 / 定高三种父级之一，量几何 + 像素。
 *
 * @param boundedParent A3 形态：`Column(height(600.dp))` + `weight(1f)` 兄弟
 * @param parentHeightDp A4 形态：父 Box 定高（遮罩应铺满父高）
 */
private fun arm(
    name: String,
    slug: String,
    side: EdgeSide,
    boundedParent: Boolean = false,
    parentHeightDp: Int? = null,
) {
    val t = SkikoComposeUiTest(width = W, height = H, density = Density(DENSITY))
    var detail = ""
    var armOk = true
    fun want(label: String, cond: Boolean, why: String) {
        if (!cond) {
            armOk = false
            detail += " · $label 不成立（$why）"
        }
    }

    t.runTest {
        mainClock.autoAdvance = false
        setContent {
            CeresTheme {
                when {
                    // 注意顺序：`fillMaxSize()` 在外层会把高度钉成整屏，再套 `height(600.dp)` 会被
                    // 精确约束吃掉；所以定高写在外层、宽度用 fillMaxWidth。
                    boundedParent -> Column(Modifier.height(COLUMN_DP.dp).fillMaxWidth()) {
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .background(Color(0xFF1565C0))
                                .testTag("sibling"),
                        )
                        fadeRow(side, null)
                    }
                    parentHeightDp != null -> Column(Modifier.fillMaxSize()) { fadeRow(side, parentHeightDp) }
                    else -> LazyColumn(Modifier.fillMaxSize()) { item { fadeRow(side, null) } }
                }
            }
        }
        pump()

        val parent = geom(t.node("fade-box"))
        val row = geom(t.node("chip-row"))
        val fade = geom(t.node(if (side == EdgeSide.End) "fade-end" else "fade-start"))
        val expectFadeH = (parentHeightDp?.toFloat() ?: ROW_DP.toFloat()) * DENSITY

        detail += " 遮罩 h=${fade?.h?.toInt()}px 行 h=${row?.h?.toInt()}px 父 h=${parent?.h?.toInt()}px"

        // ① 几何：遮罩必须跟行一样高（A4 里铺满定高父级），不能是 0
        if (fade == null) {
            armOk = false
            detail += " · 遮罩节点不在语义树里"
        } else {
            want("遮罩高度", abs(fade.h - expectFadeH) <= 2f, "期望 ${expectFadeH.toInt()}px，实得 ${fade.h.toInt()}px")
        }
        // ② 叠层不许参与父级测量
        if (parent != null && parentHeightDp == null && !boundedParent) {
            want(
                "父 Box 高度",
                abs(parent.h - ROW_H_PX.toFloat()) <= 2f,
                "期望行高 ${ROW_H_PX.toInt()}px，实得 ${parent.h.toInt()}px（遮罩把父级撑高了）",
            )
        }
        if (boundedParent) {
            val sib = geom(t.node("sibling"))
            detail += " · 兄弟 h=${sib?.h?.toInt()}px"
            want(
                "weight 兄弟仍吃得到高度",
                sib != null && sib.h > 100f,
                "兄弟 h=${sib?.h?.toInt()}px（遮罩参与测量会把兄弟挤成 0）",
            )
        }

        // ③ 像素：带内必须偏离行色（画了渐变），带外必须仍是行色（没多画）
        runCatching {
            val img = onRoot().captureToImage().toAwtImage()
            File("build").mkdirs()
            ImageIO.write(img, "png", File("build/edge-fade-$slug.png"))
            val y = ((row?.top ?: 0f) + ROW_H_PX.toFloat() / 2f).toInt()
            val xIn = if (side == EdgeSide.End) W - px(8f) else px(8f)
            val xOut = if (side == EdgeSide.End) W - px(FADE_DP.toFloat()) - 40 else W / 2
            val dIn = redDistance(img, xIn, y)
            val dOut = redDistance(img, xOut, y)
            detail += " · 像素 带内(x=$xIn)距行色=$dIn 带外(x=$xOut)距行色=$dOut"
            want("渐变已画（带内偏离行色）", dIn > 90, "带内距行色仅 $dIn（≈0 = 那 28dp 是纯行色，没画渐变）")
            want("带外未多画", dOut < 40, "带外距行色 $dOut（不该被遮罩盖到）")
        }.onFailure {
            armOk = false
            detail += " · 取像素失败：${it::class.simpleName}: ${it.message}"
        }
    }

    if (armOk) ok(name, detail.trim()) else bad(name, detail.trim())
}

fun main() {
    runCatching { installMiSansForPreview() }
    val watchdog = Thread {
        Thread.sleep(180_000)
        System.err.println("[edge-fade] WATCHDOG: 180s 未结束，强制退出")
        runCatching { File("build").mkdirs(); File("build/edge-fade-paint.txt").writeText(lines.toString()) }
        Runtime.getRuntime().halt(2)
    }
    watchdog.isDaemon = true
    watchdog.start()

    line("=== EdgeFade「父级无界 → 渐隐 0 高」几何/叠层/像素实测（2026-12-27）===")
    line("口径：A1/A2 = 发现页热榜、转债快捷筛选的 LazyColumn item 形态；A3 = 资讯页 P1 形态；A4 = 资讯页修法后的对照。")
    line("")

    arm("A1 无界父级 · 右缘", "A1-end", EdgeSide.End)
    arm("A2 无界父级 · 左缘", "A2-start", EdgeSide.Start)
    arm("A3 有界父级(600dp) + weight 兄弟", "A3-weight", EdgeSide.End, boundedParent = true)
    arm("A4 父 Box 定高 96dp（对照）", "A4-fixed96", EdgeSide.End, parentHeightDp = 96)

    line("")
    line("RESULT pass=$pass fail=$fail")
    runCatching { File("build").mkdirs(); File("build/edge-fade-paint.txt").writeText(lines.toString()) }
    if (fail > 0) exitProcess(1)
}
