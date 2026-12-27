package com.ceres.ui.quant

import com.ceres.data.Caller
import com.ceres.data.MarketRepository
import com.ceres.data.PageRequest
import com.ceres.data.Result
import com.ceres.ui.analysis.AnalysisContext
import com.ceres.ui.analysis.technicalReport


object QuantAiScore {

    /** 只对前 N 只算 AI 分：超出的部分**不给分**，界面要写清"前 N 只"。 */
    const val MAX_CODES = 40

    data class Verdict(
        val secid: String,
        /** 0..100；null = 没有 K 线（或取数失败），该族不参与。 */
        val score: Double?,
        /** 每条证据一句话（"MACD 柱转负（-0.42）→ 偏空 8 分"这种形状）。 */
        val points: List<String>,
        /** 数据缺口（引擎自己给的 caveats，原样透出，不许静默吞掉）。 */
        val caveats: List<String> = emptyList(),
    )

    suspend fun compute(
        repo: MarketRepository,
        quotes: List<com.ceres.data.Quote>,
        maxCodes: Int = MAX_CODES,
    ): Map<String, Verdict> {
        if (quotes.isEmpty()) return emptyMap()
        val target = quotes.take(maxCodes)
        val out = HashMap<String, Verdict>(target.size)
        // **一次页面级取数**（`pageBundle` 的 bars 是 Map<secid, List<Bar>>）：
        // 不要逐只 `repo.bars()` —— 架构门会判"UI 绕过 PagePlan 直接取数"（2026-12-13 实测拦下过），
        // 而且 40 只逐只取等于 40 次调度判定的开销。
        val barsById: Map<String, List<com.ceres.data.Bar>> = runCatching {
            val req = PageRequest(
                caller = Caller.QUANT,
                market = com.ceres.ui.theme.DisplayPrefs.marketMode.let { com.ceres.data.MarketMode.fromKey(it) },
                secids = target.map { it.secid },
                reason = "量化 v2 AI 研判（前 ${target.size} 只）",
            )
            val r = repo.pageBundle(req)
            if (r is Result.Ok) r.value.bars else emptyMap()
        }.getOrElse { emptyMap() }
        for (q in target) {
            val bars = barsById[q.secid]
            if (bars == null || bars.size < 30) {
                out[q.secid] = Verdict(q.secid, null, emptyList(), listOf("没有足够的日线（<30 根）"))
                continue
            }
            val report = runCatching {
                technicalReport(AnalysisContext(secid = q.secid, name = q.name, quote = q, bars = bars))
            }.getOrNull()
            if (report == null) {
                out[q.secid] = Verdict(q.secid, null, emptyList(), listOf("技术面引擎未给出结论"))
                continue
            }
            val pts = report.evidences.take(6).map { e -> "${e.title}：${e.detail}" }
            out[q.secid] = Verdict(
                secid = q.secid,
                score = ((report.score + 100.0) / 2.0).coerceIn(0.0, 100.0),
                points = pts,
                caveats = report.caveats,
            )
        }
        return out
    }
}
