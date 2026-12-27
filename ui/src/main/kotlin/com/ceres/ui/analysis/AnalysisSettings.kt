package com.ceres.ui.analysis

import com.ceres.ui.theme.DisplayPrefs


object AnalysisSettings {

    /** 引擎真实支持的单次标的上限（= 设置页「一次最多」的最大档）。 */
    const val MAX_TARGETS = 30

    /** 内存里能留的历史上限（= 设置页「保留历史」的最大档）。 */
    const val MAX_HISTORY = 20

    /** 默认分析范围；未知代号回落 STOCK（与设置页默认档一致）。 */
    fun scope(): AnalysisScope {
        val raw = DisplayPrefs.analysisScope
        return AnalysisScope.entries.firstOrNull { it.name == raw } ?: AnalysisScope.STOCK
    }

    /** 默认分析深度；未知代号回落 STANDARD。 */
    fun depth(): AnalysisDepth {
        val raw = DisplayPrefs.analysisDepth
        return AnalysisDepth.entries.firstOrNull { it.name == raw } ?: AnalysisDepth.STANDARD
    }

    /** 一次最多分析几只，夹到引擎真实支持范围。 */
    fun maxTargets(): Int = DisplayPrefs.analysisMaxTargets.coerceIn(1, MAX_TARGETS)

    /** 本地保留几次结果，夹到 [0, MAX_HISTORY]。 */
    fun keepHistory(): Int = DisplayPrefs.analysisKeepHistory.coerceIn(0, MAX_HISTORY)

    /**
     * 这次润色走哪条路由；`useLlm` 为 false 时 null。
     *  · `analysisLlmSource == "CUSTOM"`：读设置页三格；端点空 → null（调用方据此写"没填端点"）。
     *  · 否则（默认 FREE）：[LlmRoute.Free]，用 [FreeLlmCatalog] 的内置免费模型，免 Key。
     */
    fun llmRoute(): LlmRoute? {
        if (!DisplayPrefs.analysisUseLlm) return null
        if (DisplayPrefs.analysisLlmSource == "CUSTOM") {
            val endpoint = DisplayPrefs.analysisLlmEndpoint.trim()
            if (endpoint.isEmpty()) return null
            return LlmRoute.Custom(
                LlmConfig(
                    endpoint = endpoint,
                    model = DisplayPrefs.analysisLlmModel.trim(),
                    apiKey = DisplayPrefs.analysisLlmApiKey.trim(),
                )
            )
        }
        return LlmRoute.Free
    }

    /** 自定义端点的大模型参数；只认 CUSTOM 来源，其余返回 null。 */
    fun llmConfig(): LlmConfig? = (llmRoute() as? LlmRoute.Custom)?.config

    /** 按设置页的 13 个键拼出一次请求的选项。 */
    fun options(): AnalysisOptions = AnalysisOptions(
        withTechnical = DisplayPrefs.analysisWithTechnical,
        withCapital = DisplayPrefs.analysisWithCapital,
        withSentiment = DisplayPrefs.analysisWithSentiment,
        withFundamental = DisplayPrefs.analysisWithFundamental,
        withNews = DisplayPrefs.analysisWithNews,
        withMarketContext = DisplayPrefs.analysisWithMarketContext,
        depth = depth(),
        useLlm = DisplayPrefs.analysisUseLlm && llmRoute() != null,
    )
}

/**
 * 大模型请求参数。只在 [AnalysisSettings.llmConfig] 里构造，别在别处拼。
 *
 * [endpoint] 是**完整的 chat/completions URL**（OpenAI 兼容），设置页也是这么提示的：
 * 不猜路径、不自动补 `/v1`，因为自建网关的路径千奇百怪。
 */
data class LlmConfig(
    val endpoint: String,
    val model: String,
    val apiKey: String,
)

/** 大模型润色的来源。 */
sealed interface LlmRoute {
    /** 自定义 OpenAI 兼容端点（设置页填的 URL/模型/密钥）。 */
    data class Custom(val config: LlmConfig) : LlmRoute
    /** 内置免费模型（免 Key，来源见 [FreeLlmCatalog]）。 */
    object Free : LlmRoute
}
