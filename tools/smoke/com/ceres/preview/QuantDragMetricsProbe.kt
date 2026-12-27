// gate: full 90
package com.ceres.preview

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import com.ceres.data.clock.MarketClock.Session
import com.ceres.data.hithink.AnomalyList
import com.ceres.ui.CeresTheme
import com.ceres.ui.ScreenContent
import com.ceres.ui.quant.FilterDraft
import com.ceres.ui.screen.*
import com.ceres.ui.theme.DisplayPrefs
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/** 实际面板、模拟数据；用轨道行的主题色像素定位，不钉死文案引起的纵坐标变化。 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    installMiSansForPreview()
    var pass = 0
    var fail = 0
    fun expect(ok: Boolean, why: String) {
        if (ok) pass++ else { fail++; println("FAIL $why") }
    }
    val empty = AnomalyList(requested = 1)
    expect(empty.isNormalMetricsEmpty(), "有效请求空表不报缺口")
    expect(!empty.copy(known = false).isNormalMetricsEmpty() && !empty.copy(notCn = 1).isNormalMetricsEmpty(), "未知或非A股不能报正常空")
    expect(metricsEmptyAnomalyText(Session.PRE_OPEN) != metricsEmptyAnomalyText(Session.NON_TRADE_DAY), "区分盘前和非交易日")
    expect(FilterDraft(minPct = 2f).toFilter().maxPct == null, "不截断涨幅超过11%的股票")
    expect(FilterDraft(maxPct = -2f).toFilter().minPct == null, "不截断跌幅超过11%的股票")
    expect(quantFraction(-5.5f, -11f, 11f) == .25f && quantFraction(15000f, 0f, 20000f) == .75f, "业务量程归一化")
    DisplayPrefs.disclaimerAccepted = true
    val scene = ImageComposeScene(990, 2700, density = Density(2.75f)) { CeresTheme { ScreenContent("quant-panel") } }
    var t = 0L
    fun frame() = scene.render(16_666_667L * ++t)
    fun capture(file: String): java.awt.image.BufferedImage {
        val out = File("build/$file.png")
        frame().use { image -> image.encodeToData(EncodedImageFormat.PNG)!!.use { out.writeBytes(it.bytes) } }
        return ImageIO.read(out)
    }
    try {
        repeat(22) { frame().close(); Thread.sleep(12) }
        val before = capture("quant-drag-default")
        fun blue(c: Int) = (c and 255) > 210 && (c and 255) - ((c shr 16) and 255) > 45
        val lines = (820..2220).filter { y -> (100..890 step 4).count { x -> blue(before.getRGB(x,y)) } > 90 }
        val ys = lines.filter { it - 1 !in lines }.zip(lines.filter { it + 1 !in lines }) { a,b -> (a+b)/2 }.toMutableList()
        expect(ys.size == 5, "评分和四条区间轨道 $ys")
        if (ys.size == 5) {
            ys += ys.last() * 2 - ys[ys.lastIndex - 1]
            // M3 在跨过 touch slop 后才开始拖，首个 Move 的位移不等于业务增量。
            // 以跨过阈值后的稳定位置为基准，验后半程位移是否与手指一致。
            fun drag(y: Int, from: Int, to: Int) {
                fun event(type: PointerEventType, x: Int) {
                    scene.sendPointerEvent(type, Offset(x.toFloat(), y.toFloat()), type = PointerType.Touch, timeMillis = t*17L)
                    frame().close()
                }
                event(PointerEventType.Press, from)
                for (i in 1..3) event(PointerEventType.Move, from+(to-from)*i/6)
                fun center(): Int {
                    val span = if (from > 800) 520..905 else 85..520
                    val dots = frame().use { image ->
                        org.jetbrains.skia.Bitmap.makeFromImage(image).use { bmp ->
                            span.filter { blue(bmp.getColor(it, y-12)) }
                        }
                    }
                    return if (dots.isEmpty()) -1000 else (dots.first()+dots.last())/2
                }
                val mid = if (from != 571) center() else 0
                for (i in 4..6) event(PointerEventType.Move, from+(to-from)*i/6)
                event(PointerEventType.Release, to)
                if (from != 571) expect(abs(center()-mid-(to-from)/2f) < 3, "拖动位移 $y $from")
            }
            drag(ys.first(), 571, 722)
            ys.subList(1,5).forEach { drag(it,116,305); drag(it,874,685) }
            drag(ys.last(),116,495)
            val after = capture("quant-drag-adjusted")
            expect(DisplayPrefs.quantScoreThreshold == 80, "评分拖至80，实际 ${DisplayPrefs.quantScoreThreshold}")
            ys.forEachIndexed { i, y ->
                val centers = when (i) { 0 -> listOf(722); 5 -> listOf(495); else -> listOf(305,685) }
                val dots = (85..905).filter { blue(after.getRGB(it, y-12)) }
                println("slider $i y=$y dots=${dots.firstOrNull()}..${dots.lastOrNull()}")
                val starts = dots.filter { it-1 !in dots }
                val ends = dots.filter { it+1 !in dots }
                val measured = starts.zip(ends) { a,b -> (a+b)/2 }
                expect(measured.size == centers.size && measured.zip(centers).all { (x,target) -> abs(x-target) <= 35 }, "圆点个数与落点 $i")
                if (i in 1..4) expect(!blue(after.getRGB(190,y)) && blue(after.getRGB(495,y)) && !blue(after.getRGB(805,y)), "区间轨道 $i")
            }
        }
    } finally { scene.close() }
    println("RESULT pass=$pass fail=$fail")
    ProbeGate.exit(fail)
}
