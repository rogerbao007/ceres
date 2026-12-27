package com.ceres.data.bond


object BondSanity {

    /** 转股价值允许的相对误差：接口是 4 位小数四舍五入，0.5% 已经足够宽松 */
    private const val CV_TOL = 0.005

    /** 溢价率允许的绝对误差（百分点）：现价 3 位小数，0.05pp 已经能覆盖舍入 */
    private const val PREM_TOL = 0.05

    /** 一次自检的结果，BondCheck / UI / 文档都引用同一份数字 */
    data class Report(
        val checked: Int = 0,
        val droppedRetired: Int = 0,
        val droppedNoPrice: Int = 0,
        val cvFixed: Int = 0,
        val premFixed: Int = 0,
        val remainOverIssue: Int = 0,
        val remainEstimated: Int = 0,
        val purePremiumFilled: Int = 0,
        val samples: List<String> = emptyList(),
    ) {
        fun summary(): String = buildString {
            append("checked=$checked cvFixed=$cvFixed premFixed=$premFixed ")
            append("droppedRetired=$droppedRetired droppedNoPrice=$droppedNoPrice ")
            append("remainOverIssue=$remainOverIssue remainEstimated=$remainEstimated ")
            append("purePremiumFilled=$purePremiumFilled")
        }
    }

    /**
     * 修正/清洗一张转债表。
     *
     * @param raw 数据源返回的原始列表（可能含 40xxxx 退债、含未上市 0 价格行）
     * @return 修好的列表 + 自检报告；修好的列表按成交额降序
     */
    fun repair(raw: List<ConvertibleBond>): Pair<List<ConvertibleBond>, Report> {
        var droppedRetired = 0
        var droppedNoPrice = 0
        var cvFixed = 0
        var premFixed = 0
        var overIssue = 0
        var estimated = 0
        val samples = ArrayList<String>(4)

        val out = ArrayList<ConvertibleBond>(raw.size)
        for (b in raw) {
            // 1) 40xxxx 是老三板退债（搜特退债/普利退债），没有交易所行情，DELIST_DATE 却是空的，
            //    光靠退市日过滤会漏进来：它们没有正股、没有涨跌幅，混在列表里只会干扰研究。
            if (!b.code.startsWith("11") && !b.code.startsWith("12")) {
                droppedRetired++
                continue
            }
            // 2) 没有报价（未上市/停牌/已退市）不进在市列表
            if (b.price <= 0) {
                droppedNoPrice++
                continue
            }

            var convValue = b.convValue
            var convPremium = b.convPremium

            // 3) 转股价值：能用「转股价 + 正股价」自己算就自己算，接口值只当交叉校验
            if (b.convPrice > 0 && b.stockPrice > 0) {
                val calc = 100.0 / b.convPrice * b.stockPrice
                val apiBad = convValue <= 0 || kotlin.math.abs(calc - convValue) / calc > CV_TOL
                if (apiBad) {
                    if (samples.size < 4) {
                        samples.add("${b.code} ${b.name} CV 接口=${fmt(convValue)} 计算=${fmt(calc)}")
                    }
                    convValue = calc
                    cvFixed++
                }
            }

            // 4) 转股溢价率：CV 定了就一定能算，不依赖接口
            if (convValue > 0 && b.price > 0) {
                val calcPrem = (b.price / convValue - 1.0) * 100.0
                if (b.convPremium.isNaN() || kotlin.math.abs(calcPrem - b.convPremium) > PREM_TOL) {
                    if (samples.size < 4) {
                        samples.add("${b.code} ${b.name} 溢价 接口=${fmt(b.convPremium)} 计算=${fmt(calcPrem)}")
                    }
                    convPremium = calcPrem
                    premFixed++
                }
            } else {
                // 算不出来（缺转股价/正股价）就置 NaN，UI 显示 —，不拿 0 冒充
                convPremium = Double.NaN
            }

            // 5) 剩余规模：比发行规模还大说明换手率是脏值（或当日只有零星成交），按发行额截断
            var remain = b.remainSize
            if (b.issueSize > 0 && remain > b.issueSize) {
                overIssue++
                remain = b.issueSize
            }
            if (remain > 0) estimated++

            out.add(
                b.copy(
                    convValue = convValue,
                    convPremium = convPremium,
                    remainSize = remain,
                    remainEstimated = remain > 0,
                )
            )
        }
        out.sortWith(compareByDescending { it.amount })
        return out to Report(
            checked = out.size,
            droppedRetired = droppedRetired,
            droppedNoPrice = droppedNoPrice,
            cvFixed = cvFixed,
            premFixed = premFixed,
            remainOverIssue = overIssue,
            remainEstimated = estimated,
            samples = samples,
        )
    }

    /**
     * 自检样本的数字。**固定 `Locale.ROOT`**：这些样本进 [Report.samples]，会被探针/文档逐字引用，
     * 逗号小数区（de/fr）或 ar 的阿拉伯-印度数字会让"同一份样本"在不同机器上对不上。
     */
    private fun fmt(v: Double): String =
        if (v.isNaN()) "NaN" else String.format(java.util.Locale.ROOT, "%.4f", v)
}
