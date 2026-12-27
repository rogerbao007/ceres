// gate: quick 45
@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.ceres.preview

import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.ceres.ui.AppState
import com.ceres.ui.analysis.AnalysisEngine
import com.ceres.ui.analysis.AnalysisRequest
import com.ceres.ui.analysis.AnalysisScope
import com.ceres.ui.analysis.PreviewAnalysisEngine
import com.ceres.ui.data.MockRepository
import com.ceres.ui.screen.AnalysisScreen
import com.ceres.ui.theme.AppTheme
import com.ceres.ui.theme.DisplayPrefs
import java.io.File

/** 用同一个 AppState 连开两次个股页，记录真正提交给引擎的请求，不调用外部 AI。 */
object AnalysisQueueProbe {
    @JvmStatic fun main(args: Array<String>) {
        runCatching { installMiSansForPreview() }
        val state = AppState(repo = MockRepository())
        val a = "1.600519"
        val b = "0.000001"
        val requests = mutableListOf<AnalysisRequest>()
        var pass = 0
        var fail = 0
        val log = StringBuilder()
        fun expect(label: String, ok: Boolean) {
            if (ok) pass++ else fail++
            log.appendLine("${if (ok) "PASS" else "FAIL"} $label queue=${state.analysisList.toList()} request=${requests.lastOrNull()?.secids}")
        }
        fun page(id: String?, scope: AnalysisScope = AnalysisScope.STOCK,
                 delegate: AnalysisEngine = PreviewAnalysisEngine(), rerun: Boolean = false) {
            if (id != null) state.analyzeStock(id, id)
            val engine = object : AnalysisEngine by delegate {
                override fun analyze(request: AnalysisRequest) = delegate.analyze(request).also { requests += request }
            }
            val count = requests.size
            SkikoComposeUiTest(width = 1080, height = 3000, density = Density(2.75f)).runTest {
                setContent {
                    AppTheme(darkTheme = true, upIsRed = true) {
                        AnalysisScreen(state, engine, {}, autoStart = true, focusSecid = id, initialScope = scope)
                    }
                }
                waitForIdle()
                expect("one launch $scope", requests.size == count + 1)
                if (rerun) {
                    val batch = requests.last().secids
                    expect("success drains queue", state.analysisList.isEmpty())
                    onNode(hasText("重跑") and hasClickAction()).performClick()
                    waitForIdle()
                    expect("explicit rerun uses report snapshot", requests.size == count + 2 && requests.last().secids == batch)
                    onNode(hasText("改设置") and hasClickAction()).performClick()
                    waitForIdle()
                    expect("visible list empty", onAllNodes(hasText("列表是空的", substring = true)).fetchSemanticsNodes().isNotEmpty())
                }
            }
            if (id != null) state.back()
        }
        DisplayPrefs.analysisMaxTargets = 2
        page(a, rerun = true)
        page(b)
        expect("B without A", requests.last().secids == listOf(b) && state.analysisList.isEmpty())
        state.analysisList.clear()
        page(a, delegate = PreviewAnalysisEngine(failAfterStage = 1))
        expect("failure keeps pending", state.analysisList.toList() == listOf(a))
        page(null, AnalysisScope.MARKET)
        expect("market leaves stocks alone", state.analysisList.toList() == listOf(a))
        page(null, delegate = PreviewAnalysisEngine(stopAfterStage = 0))
        expect("no Done keeps pending", state.analysisList.toList() == listOf(a))
        state.addToAnalysis(b)
        val c = "1.601318"
        page(c)
        expect("only submitted batch consumed", requests.last().secids == listOf(c, b) && state.analysisList.toList() == listOf(a))
        log.appendLine("RESULT pass=$pass fail=$fail")
        File("build/analysis-queue.txt").writeText(log.toString())
        print(log)
        ProbeGate.exit(pass, fail)
    }
}
