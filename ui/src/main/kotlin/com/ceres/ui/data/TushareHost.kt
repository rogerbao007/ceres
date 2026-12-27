package com.ceres.ui.data

import kotlinx.coroutines.delay

/**
 * 单个接口的能力状态：能用 / 能用但被限频 / 没有权限 / 未测（首次使用后自动记录）。
 * 前三种是体检结论，[UNTESTED] 只用于 tushare 登录时故意不探的那 8 个接口（省额度），
 * 必须单列一档——把它塞进「无权限」或「可用」都是假话。
 */
enum class CapState { USABLE, LIMITED, DENIED, UNTESTED }


data class CapRow(val id: String, val label: String, val state: CapState, val note: String = "")


data class TushareCheck(
    val ok: Boolean,
    val message: String,
    val caps: List<CapRow> = emptyList(),
)


object TushareCaps {


    val IDS = listOf(
        "stock_basic", "daily", "daily_basic", "adj_factor",
        "index_daily", "hk_daily", "us_daily", "trade_cal", "stk_limit",
    )

    /** tushare 接口名 → 中文名。改文案只改这里。 */
    val LABELS: Map<String, String> = mapOf(
        "stock_basic" to "股票列表",
        "daily" to "A 股日线",
        "daily_basic" to "A 股估值（PE/股息/市值）",
        "adj_factor" to "复权因子",
        "index_daily" to "指数日线",
        "hk_daily" to "港股日线",
        "us_daily" to "美股日线",
        "trade_cal" to "交易日历",
        "stk_limit" to "涨跌停价",
    )

    fun labelOf(id: String): String = LABELS[id] ?: id

    fun encode(caps: List<CapRow>): String = caps.joinToString(",") { "${it.id}:${it.state.name}" }


    fun decode(raw: String): List<CapRow> {
        if (raw.isBlank()) return emptyList()
        val states = raw.split(',').mapNotNull { part ->
            val i = part.indexOf(':')
            if (i <= 0) return@mapNotNull null
            val id = part.substring(0, i)
            val state = CapState.entries.firstOrNull { it.name == part.substring(i + 1) } ?: return@mapNotNull null
            id to state
        }.toMap()
        return IDS.filter { it in states }.map { id ->
            val state = states.getValue(id)
            CapRow(id, labelOf(id), state, defaultNote(id, state))
        }
    }

    /** 限频 / 无权限时的默认注解（数据层给了更具体的 note 就用它的）。 */
    fun defaultNote(id: String, state: CapState): String = when (state) {
        CapState.LIMITED -> if (id == "trade_cal") "1 次/小时" else "频率受限"
        CapState.DENIED -> "本 token 无权限"
        CapState.USABLE -> ""
        CapState.UNTESTED -> "未测（首次使用后自动记录）"
    }

    /**
     * 一行能力摘要，给设置页那行副标题用。
     *
     * **判据全部来自真实体检结果**：没有体检结果就只说"待体检"，绝不硬写"作主源"——
     * 数据侧到底有没有把它接成主源，不是界面能替它承诺的。
     */
    fun summaryLine(caps: List<CapRow>, hasToken: Boolean): String = when {
        !hasToken -> "未配置 · 补 A 股估值、港美日线"
        caps.isEmpty() -> "已配置 · 待体检（点此检查接口能力）"
        else -> {
            val usable = caps.filter { it.state == CapState.USABLE }.map { it.id }
            val denied = caps.filter { it.state == CapState.DENIED }.map { it.id }
            val head = when {
                "daily" in usable && "daily_basic" in usable -> "已配置 · 可作 A 股日线 / 估值主源"
                "daily" in usable -> "已配置 · 仅 A 股日线可用"
                usable.isEmpty() -> "已配置 · 0 个接口可用"
                else -> "已配置 · ${usable.size} 个接口可用"
            }

            val tail = when {
                denied.isEmpty() -> ""
                denied.size == 1 -> "（${labelOf(denied.first())}无权限）"
                else -> "（${denied.size} 个接口无权限）"
            }
            head + tail
        }
    }
}

/**
 * 校验 tushare token 的宿主接口（与 [LocalDbHost]、`BackupHost` 同一套注入模式）。
 *
 * 为什么 UI 侧只定义接口、不自己发 HTTP：
 * 1、ui 目录禁止 `android.*`，也不该拥有任何凭据网络逻辑；
 * 2、数据层（datascout 的 `TushareClient`）才知道该打哪个域名、要不要走代理、怎么解 tushare 的
 *    `{"code":-2002,"msg":"..."}`；
 * 3、真机由 app 目录注入适配层，预览器注入 [Demo]，两边都不需要 UI 里出现真假分支。
 *
 * 契约（datascout 按这个形状适配即可）：
 * ```kotlin
 * TushareHosts.install(object : TushareHost {
 *     override suspend fun check(token: String) = client.checkToken(token)   // 返回 TushareCheck
 * })
 * ```
 */
interface TushareHost {
    suspend fun check(token: String): TushareCheck
}


object TushareHosts {

    private var installed: TushareHost? = null

    /**
     * 离屏定格用：`tushare-ok` / `tushare-err` 两条预览路由会先 [installPreview]。
     * 另外允许环境变量 `CERES_TUSHARE_PREVIEW=ok|err`，省得为了看一张图去改路由。
     */
    private val previewStage: String? =
        System.getenv("CERES_TUSHARE_PREVIEW")?.takeIf { it.isNotBlank() }

    private val demo: TushareHost? by lazy { previewStage?.let { Demo(it) } }

    /** null = 数据层未接入（界面据此显示"未接入"而不是"无效"）。 */
    val current: TushareHost? get() = installed ?: demo

    /** 当前是不是预览构造的假宿主（界面要打「预览构造」标签）。 */
    val isPreview: Boolean get() = (installed ?: demo) is Demo

    /**
     * 预览定格：界面初始化时就先把状态摆好，免得样张要求"点一下按钮"才能看到成功/失败态
     * （离屏渲染点不了）。真机上这里恒为 null。
     */
    val previewInitial: TushareCheck? get() = (installed ?: demo)?.let { (it as? Demo)?.initial }

    fun install(host: TushareHost?) {
        installed = host
    }

    fun installPreview(stage: String) {
        installed = Demo(stage)
    }

    /**
     * 预览用宿主：只回固定结果，不做任何网络请求。
     * 文案抄的是 tushare 真实返回（403 无权限 / 正常），但界面上会标「预览构造」。
     */
    private class Demo(val stage: String) : TushareHost {
        val initial: TushareCheck =
            if (stage == "err") {
                TushareCheck(false, "抱歉，您没有访问该接口的权限，请确认 token 是否有效或积分是否充足")
            } else {

                TushareCheck(
                    ok = true,
                    message = "校验通过：9 个接口中 6 个可用、1 个限频、2 个无权限",
                    caps = listOf(
                        CapRow("stock_basic", TushareCaps.labelOf("stock_basic"), CapState.USABLE),
                        CapRow("daily", TushareCaps.labelOf("daily"), CapState.USABLE),
                        CapRow("daily_basic", TushareCaps.labelOf("daily_basic"), CapState.USABLE),
                        CapRow("adj_factor", TushareCaps.labelOf("adj_factor"), CapState.USABLE),
                        CapRow("index_daily", TushareCaps.labelOf("index_daily"), CapState.USABLE),
                        CapRow("hk_daily", TushareCaps.labelOf("hk_daily"), CapState.USABLE),
                        CapRow("us_daily", TushareCaps.labelOf("us_daily"), CapState.DENIED, "需要 2000 积分"),
                        CapRow("trade_cal", TushareCaps.labelOf("trade_cal"), CapState.LIMITED, "1 次/小时"),
                        CapRow("stk_limit", TushareCaps.labelOf("stk_limit"), CapState.DENIED, "需要 2000 积分"),
                    ),
                )
            }

        override suspend fun check(token: String): TushareCheck {
            delay(600)
            return initial
        }
    }
}

/**
 * 凭据展示规则：只露尾 4 位。
 *
 * 任何地方（界面、日志、诊断导出、备份）都不许出现完整 token —— 单点实现，避免各写一遍漏掉一处。
 */
fun maskToken(token: String): String = when {
    token.isEmpty() -> ""
    token.length <= 4 -> "****"
    else -> "****" + token.takeLast(4)
}

/** 日志/诊断用的安全写法：`tail ab12`（长度也给，便于判断"是不是粘错了"）。 */
fun tokenSafeTail(token: String): String =
    if (token.isEmpty()) "未配置" else "${maskToken(token)}（${token.length} 位）"
