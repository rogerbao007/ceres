// gate: full — 资讯详情页「正文区被相关资讯栏压成 0 高」的复现与回归
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.ceres.preview

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import com.ceres.data.NewsItem
import com.ceres.data.news.NewsArticle
import com.ceres.ui.CeresTheme
import com.ceres.ui.screen.NewsScreen
import java.io.File
import javax.imageio.ImageIO
import kotlin.system.exitProcess


private const val W = 1080
private const val H = 2400
private const val DENSITY = 2.75f

/** 正文段落用独有前缀，避免与相关卡标题/顶栏撞串。 */
private const val PARA1 = "【正文第一段】这只票的正文必须能在首屏看到，不能被相关资讯栏挤没。"
private const val PARA2 = "【正文第二段】第二段用来让 LazyColumn 有多项，能看出正文区到底有多少高度。"
private const val PARA3 = "【正文第三段】第三段继续占位。"

private const val URL0 = "https://finance.eastmoney.com/a/202612273965194558.html"

private val ARTICLE = NewsArticle(
    title = "测试正文标题",
    source = "东方财富",
    time = "2026年12月27日 18:19",
    paragraphs = listOf(PARA1, PARA2, PARA3),
    images = emptyList(),
    canonicalUrl = URL0,
)

/** 相关卡标题（每条唯一）：既是"滑到尾部"的锚点，也是"这一栏到底在哪"的测量点。 */
private val REL_TITLES = (1..8).map { "相关资讯标题 $it（这条足够长，占满 220dp 卡片宽度以便量高度）" }

private fun related(n: Int): List<NewsItem> = REL_TITLES.take(n).mapIndexed { i, t ->
    NewsItem(
        id = "rel-${i + 1}",
        title = t,
        summary = "",
        source = "东方财富",
        time = "12-27 17:0${i + 1}",
        url = "https://finance.eastmoney.com/a/20261227396519455$i.html",
    )
}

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

/** 取第一个命中（用 onAllNodes[0]：这个构建里 ComposeUiTestScope 没有 `onNode(matcher)` 扩展）。 */
private fun SkikoComposeUiTest.one(matcher: SemanticsMatcher): SemanticsNodeInteraction =
    onAllNodes(matcher, useUnmergedTree = true)[0]

private fun SkikoComposeUiTest.pump(frames: Int = 16, sleepMs: Long = 45) {
    repeat(frames) {
        runCatching { mainClock.advanceTimeByFrame() }
        Thread.sleep(sleepMs)
    }
}

/** 节点在不在树里 + 几何（不在树里就是 null）。 */
private fun geom(n: SemanticsNodeInteraction): String? = runCatching {
    val b = n.fetchSemanticsNode().boundsInRoot
    "top=${b.top.toInt()} h=${b.height.toInt()} w=${b.width.toInt()}"
}.getOrNull()

private fun height(n: SemanticsNodeInteraction): Float? = runCatching {
    n.fetchSemanticsNode().boundsInRoot.height
}.getOrNull()

/**
 * 把「相关资讯」栏真滑到尾部。锚定方式：**唯一相关卡标题作为后代**的那个可滚动节点
 * （正文那支 LazyColumn 里没有相关卡标题，所以锚定不会错）。
 * 先试 `ScrollToIndex(last)` 一次到位；不行再 `swipeLeft` 连划。返回可读过程说明。
 */
private fun SkikoComposeUiTest.scrollBarToEnd(lastTitle: String, lastIndex: Int): String {
    val notes = StringBuilder()
    val anchorTitle = REL_TITLES.first()
    fun bar(): SemanticsNodeInteraction? = runCatching {
        one(hasScrollToIndexAction() and hasAnyDescendant(hasText(anchorTitle)))
    }.getOrNull()
    fun onScreen(title: String): Boolean = runCatching {
        val b = one(hasText(title)).fetchSemanticsNode().boundsInRoot
        b.top >= 0f && b.top < H.toFloat()
    }.getOrDefault(false)

    notes.append("锚定相关栏=${bar() != null}")
    if (bar() != null) {
        val viaIndex = runCatching {
            bar()!!.performSemanticsAction(SemanticsActions.ScrollToIndex) { invoke -> invoke(lastIndex) }
            true
        }.getOrElse { false }
        notes.append(" ScrollToIndex($lastIndex)=$viaIndex")
        pump(frames = 8, sleepMs = 45)
    }
    notes.append(" → 末张在屏=${onScreen(lastTitle)}")
    var swipes = 0
    while (!onScreen(lastTitle) && swipes < 10) {
        val acted = runCatching {
            bar()!!.performTouchInput { swipeLeft() }
            true
        }.getOrElse { false }
        if (!acted) break
        swipes++
        pump(frames = 6, sleepMs = 45)
    }
    if (swipes > 0) notes.append(" · swipeLeft×$swipes")
    notes.append(" → 末张在屏=${onScreen(lastTitle)}（末张在屏=真滑到尾）")
    return notes.toString()
}

/**
 * 跑一条臂：正文第一段必须**在语义树里**且高度 ≥ 30px（2.75 密度下 16sp 一行 ≈ 44px）；
 * 「节点在但 0 高」也算不显示（0 高的节点仍可能在树里，所以两条都要查）。
 */
private fun arm(name: String, slug: String, rel: List<NewsItem>, scrollBarToEnd: Boolean = false): Boolean {
    val t = SkikoComposeUiTest(width = W, height = H, density = Density(DENSITY))
    var bodyVisible = false
    var detail = ""
    var scrollNote = ""
    t.runTest {
        mainClock.autoAdvance = false
        setContent {
            CeresTheme {
                NewsScreen(
                    url = URL0,
                    title = "列表给的很短的标题",
                    source = "东方财富",
                    timeText = "12-27 18:19",
                    stockName = null,
                    related = rel,
                    article = ARTICLE,
                    loadArticle = null,
                    onBack = {},
                    onOpenRelated = {},
                )
            }
        }
        pump()

        if (scrollBarToEnd && rel.isNotEmpty()) {
            scrollNote = " 滑动: " + scrollBarToEnd(rel.last().title, rel.size - 1)
        }

        val bodyH = height(one(hasText(PARA1)))
        if (bodyH == null) {
            bodyVisible = false
            detail = "正文第一段不在语义树里（正文区被压成 0 高或被裁掉）"
        } else {
            bodyVisible = bodyH >= 30f
            detail = "正文段 h=${bodyH.toInt()}px"
        }
        detail += scrollNote
        // 出图：同一份渲染路径的 PNG，供 read_image 修前/修后对照（出图失败不影响断言）
        runCatching {
            val img = onRoot().captureToImage().toAwtImage()
            File("build").mkdirs()
            ImageIO.write(img, "png", File("build/news-layout-$slug.png"))
        }
        if (rel.isNotEmpty()) {
            val card = geom(one(hasText(rel.first().title)))
            detail += if (card != null) " · 首张相关卡 $card" else " · 首张相关卡不在语义树里（被裁掉）"
        }
    }
    if (bodyVisible) ok(name, detail) else bad(name, detail)
    return bodyVisible
}

fun main() {
    runCatching { installMiSansForPreview() }
    val watchdog = Thread {
        Thread.sleep(240_000)
        System.err.println("[news-layout] WATCHDOG: 240s 未结束，强制退出")
        runCatching { File("build").mkdirs(); File("build/news-layout.txt").writeText(lines.toString()) }
        Runtime.getRuntime().halt(2)
    }
    watchdog.isDaemon = true
    watchdog.start()

    line("=== 资讯详情页「正文被相关资讯栏压成 0 高」复现/回归（2026-12-27）===")
    line("口径：正文第一段必须在语义树里且高度 ≥30px；四臂只改「相关栏装得下/装不下」这一个变量。")
    line("")

    arm("A0 无相关资讯（对照）", "A0", emptyList())
    arm("A1 相关资讯 1 张（装得下，canScrollForward=false）", "A1", related(1))
    arm("A2 相关资讯 8 张（装不下，canScrollForward=true）", "A2", related(8))
    arm("A3 同 A2 但先把栏真滑到尾部（用户口径：滑完就显示）", "A3", related(8), scrollBarToEnd = true)

    line("")
    // 结论行按仓内口径写成 `RESULT pass=N fail=M`（verify.sh / 打包门只认这一形态），
    // 下面保留人话一行。断言与判据未动。
    line("RESULT pass=$pass fail=$fail")
    line("结果：PASS=$pass FAIL=$fail")
    runCatching { File("build").mkdirs(); File("build/news-layout.txt").writeText(lines.toString()) }
    if (fail > 0) exitProcess(1)
}
