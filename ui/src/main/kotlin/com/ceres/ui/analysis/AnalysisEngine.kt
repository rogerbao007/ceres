package com.ceres.ui.analysis

import kotlinx.coroutines.flow.Flow


interface AnalysisEngine {
    fun analyze(request: AnalysisRequest): Flow<AnalysisProgress>


    fun cancel()
}

/** 分析师统一签名：拿到备好的数据，返回一份带证据与打分的报告。 */
typealias AnalystFn = (AnalysisContext) -> AnalystReport

/** 缺数据时分析师统一用这句打 caveat，不要各写各的。 */
internal const val NO_DATA = "该数据源未提供，本维度已按中性处理（权重下调）"
