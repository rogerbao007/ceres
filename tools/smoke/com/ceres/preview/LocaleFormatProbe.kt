// gate: quick — DefaultLocale 修复的独立回归：把"设备区域"换成 ar_EG / de_DE / fr_FR 后，界面与协议文本必须逐字不变
package com.ceres.preview

import com.ceres.data.LegOrder
import com.ceres.data.Quote
import com.ceres.data.SourceMatrix
import com.ceres.data.SourceMatrixHub
import com.ceres.data.bond.BondRepository
import com.ceres.data.units.Units
import com.ceres.ui.data.MockData
import com.ceres.ui.indicator.fmtValue
import java.io.File
import java.util.Locale
import kotlin.system.exitProcess


private var fail = 0
private var pass = 0

private fun check(label: String, ok: Boolean, detail: String = "") {
    if (ok) {
        pass++
    } else {
        fail++
        println("✗ $label" + if (detail.isBlank()) "" else " · $detail")
    }
}

private fun same(label: String, want: String, got: String) =
    check(label, want == got, "期望「$want」拿到「$got」")


private fun numeric(label: String, s: String) {
    val arabic = s.any { it in '\u0660'..'\u0669' || it in '\u06F0'..'\u06F9' }
    check(label, !arabic, "含阿拉伯-印度数字：$s")
}

/** 会印到界面或写进证据的数字入口（挑的是"每种格式串至少一个"的覆盖，不是全量）。 */
private fun snapshot(): Map<String, String> {
    val q = Quote("1.600519", "600519", "贵州茅台", 1600.25, 1588.1)
    val big = 12_345_678.0
    return mapOf(
        "quote.pctText" to q.pctText,
        "quote.changeText" to q.changeText,
        "fmtValue.123.456" to fmtValue(123.456),
        "fmtValue.12345.678" to fmtValue(big),
        "fmtValue.full" to Units.fmtAmountFull(big),
        "fmtAmount" to Units.fmtAmount(730_000_000.0),
        "units.epoch" to Units.epochSecondsToText(1_766_937_600L),
        "bond.todayKey" to BondRepository.todayKey(1_766_937_600_000L),
        "matrix.describe" to LegOrder.describe(SourceMatrix.Api.QUOTES, listOf("tencent", "sina")),
        "mock.bar.first" to MockData.bars("1.600519", 10).first().date,
        "mock.bar.last" to MockData.bars("1.600519", 10).last().date,
        "mock.bar.close" to fmtValue(MockData.bars("1.600519", 10).first().close),
    )
}

private fun baselineLocale() = Locale("zh", "CN")

private const val EXPECTED_FILE = "build/locale-format-probe.txt"

/** 23 个 lint 命中文件（相对仓库根）：这里是"修完了"的静态判据，不是建议清单。 */
private val SCANNED = listOf(
    "ui/src/main/kotlin/com/ceres/ui/analysis/AnalystsNews.kt",
    "ui/src/main/kotlin/com/ceres/ui/analysis/AnalystsSentiment.kt",
    "ui/src/main/kotlin/com/ceres/ui/analysis/Environment.kt",
    "ui/src/main/kotlin/com/ceres/ui/component/TrendAnalysis.kt",
    "ui/src/main/kotlin/com/ceres/ui/data/MockData.kt",
    "ui/src/main/kotlin/com/ceres/ui/indicator/Indicators.kt",
    "ui/src/main/kotlin/com/ceres/ui/quant/QuantRuns.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/BoardPicker.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/BondScreen.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/DiscoverScreen.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/HeatmapScreen.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/MetricsScreen.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/QuantScreens.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/SettingsScreen.kt",
    "ui/src/main/kotlin/com/ceres/ui/screen/StockScreen.kt",
    "ui/src/main/kotlin/com/ceres/ui/theme/Fonts.kt",
    "data/src/main/kotlin/com/ceres/data/Model.kt",
    "data/src/main/kotlin/com/ceres/data/SourceMatrix.kt",
    "data/src/main/kotlin/com/ceres/data/bond/Bond.kt",
    "data/src/main/kotlin/com/ceres/data/bond/BondSanity.kt",
    "data/src/main/kotlin/com/ceres/data/fund/FundMatch.kt",
    "data/src/main/kotlin/com/ceres/data/markets/GlobalFutures.kt",
    "data/src/main/kotlin/com/ceres/data/units/Units.kt",
)

private fun repoRoot(): File? {
    var d: File? = File(".").absoluteFile
    repeat(6) {
        val cur = d ?: return null
        if (File(cur, "settings.gradle.kts").isFile) return cur
        d = cur.parentFile
    }
    return null
}

/** 注释行里的 `String.format(` 是文档示例，不是调用点：判"是不是注释行"看行首，不看字符。 */
private fun inComment(text: String, at: Int): Boolean {
    val lineStart = text.lastIndexOf('\n', at).let { if (it < 0) 0 else it + 1 }
    val head = text.substring(lineStart, at).trimStart()
    return head.startsWith("//") || head.startsWith("*") || head.startsWith("/*")
}

private fun staticScan(root: File) {
    val needle = "String.format("
    var hitsLeft = 0
    var filesScanned = 0
    for (rel in SCANNED) {
        val f = File(root, rel)
        if (!f.isFile) {
            fail++
            println("✗ 清单里的文件不存在：$rel")
            continue
        }
        filesScanned++
        val text = f.readText()
        var i = text.indexOf(needle)
        while (i >= 0) {
            val after = text.substring(i + needle.length, minOf(text.length, i + needle.length + 60))
            val explicit = after.trimStart().let {
                it.startsWith("Locale.") || it.startsWith("java.util.Locale.")
            }
            if (!explicit && !inComment(text, i)) {
                hitsLeft++
                val line = text.take(i).count { it == '\n' } + 1
                println("✗ 缺 Locale 的 String.format：$rel:$line")
            }
            i = text.indexOf(needle, i + needle.length)
        }
    }
    check("静态·$filesScanned 个文件零缺省 Locale", hitsLeft == 0, "仍有 $hitsLeft 处")
}

fun main() {
    val origin = Locale.getDefault()
    val base = baselineLocale()
    var epochText = ""
    try {
        Locale.setDefault(base)
        val snapshotBase = snapshot()
        epochText = snapshotBase["units.epoch"].orEmpty()
        snapshotBase.forEach { (k, v) -> numeric("基线/$k·数字是 ASCII", v) }

        // 0) 方法自检：换区域必须**真的**改变裸 String.format 的输出，否则下面"逐字相同"就是空断言
        Locale.setDefault(Locale.GERMANY)
        val deRaw = String.format("%.2f", 1.5)
        check("方法自检·de_DE 下裸 format 会变逗号小数", deRaw != "1.50", "拿到「$deRaw」")
        Locale.setDefault(Locale("ar", "EG"))
        val arRaw = String.format("%.2f", 1.5)
        check("方法自检·ar_EG 下裸 format 会出阿拉伯-印度数字", arRaw.any { it in '\u0660'..'\u0669' }, "拿到「$arRaw」")

        // 1) 换成"坏区域"后，每个入口都必须与基线逐字相同
        for (tag in listOf("ar_EG" to Locale("ar", "EG"), "de_DE" to Locale.GERMANY, "fr_FR" to Locale.FRANCE, "ROOT" to Locale.ROOT)) {
            Locale.setDefault(tag.second)
            val got = snapshot()
            for ((k, v) in snapshotBase) {
                same("${tag.first}/$k", v, got[k] ?: "<missing>")
                numeric("${tag.first}/$k·数字是 ASCII", got[k].orEmpty())
            }
        }

        // 2) 协议键：形状 + 字典序可比（退市日判断靠它）
        Locale.setDefault(base)
        val key = BondRepository.todayKey(1_766_937_600_000L)
        check("todayKey·yyyy-MM-dd 定长", Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(key), key)
        check("todayKey·字典序即时间序", key < "2099-01-01" && key > "2000-01-01", key)
        val epoch = Units.epochSecondsToText(1_766_937_600L)
        check("epoch·HH:mm:ss 定长", Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}$").matches(epoch), epoch)

        // 3) mock K 线：日期串必须"同格式定长、字典序即时间序"（图表首末比较依赖它）
        val dates = MockData.bars("1.600519", 30).map { it.date }
        check("mock.bars·非空", dates.isNotEmpty())
        check("mock.bars·严格递增（字典序）", dates == dates.sorted() && dates.distinct().size == dates.size)

        // 4) 静态：23 个 lint 命中文件里不许再有"缺 Locale"
        val root = repoRoot()
        if (root == null) {
            fail++
            println("✗ 找不到仓库根（settings.gradle.kts）")
        } else {
            staticScan(root)
        }
    } finally {
        Locale.setDefault(origin)
    }

    val verdict = if (fail == 0) "通过" else "失败"
    println("· LOCALE_FORMAT=pass=$pass fail=$fail epoch=$epochText file=$EXPECTED_FILE — $verdict")
    File(EXPECTED_FILE).parentFile?.mkdirs()
    File(EXPECTED_FILE).writeText(
        "verdict=$verdict pass=$pass fail=$fail origin=${origin.toLanguageTag()} sample=$epochText\n" +
            "java.vendor=${System.getProperty("java.vendor")} java.version=${System.getProperty("java.version")}\n" +
            "scanned=${SCANNED.size} files\n",
    )
    exitProcess(if (fail > 0) 1 else 0)
}
