package com.ceres.ui.data

import kotlinx.coroutines.delay


data class HithinkCheck(
    val ok: Boolean,
    val message: String,
    val caps: List<CapRow> = emptyList(),
    val error: HithinkError? = null,
    val requestId: String = "",
)


enum class HithinkError {
    /** Key 缺失、拼错、被吊销。 */
    UNAUTH,

    /** Key 有效，但没开通这项数据的权限。 */
    NO_PERMISSION,

    /** Key 有效、权限也有，但服务端该数据集还没准备好（刚发布 / 正在回补）。 */
    NOT_READY,

    /** 触发频率限制。本页不自动体检，正常情况下只有手快点两次才会遇到。 */
    RATE_LIMITED,

    /** 我们这边连不上：DNS / 超时 / 证书。与 Key 无关。 */
    NETWORK,
}


object HithinkErrors {

    fun actionable(error: HithinkError?, raw: String = ""): String = when (error) {
        HithinkError.UNAUTH ->
            "Key 无效：去 fuyao.aicubes.cn/admin 重新复制一次（区分大小写、别带空格），贴进来再点「检查 Key」。"
        HithinkError.NO_PERMISSION ->
            "Key 有效，但这个账号没开通对应数据：在 fuyao 后台给「行情快照 / 历史K线」等数据集申请权限后再试。"
        HithinkError.NOT_READY ->
            "服务端尚未就绪（数据集刚发布或正在回补），不是你的配置问题：过几分钟再点一次「检查 Key」。"
        HithinkError.RATE_LIMITED ->
            "触发频率限制：本页只在你点按钮时发请求，等 1 分钟再点一次。"
        HithinkError.NETWORK ->
            "请求没到同花顺（网络/代理/DNS）：先关掉 VPN 或代理再点一次；服务域名 fuyao.aicubes.cn " +
                "能正常解析时才会通。与 Key 无关，别反复粘贴 Key。"
        null -> raw.ifBlank { "未知错误" }
    }

    /** 从服务端返回的原始错误码字符串（`UNAUTH` / `no_permission` …）解析，容忍大小写与下划线。 */
    fun parse(code: String?): HithinkError? {
        val c = code?.trim()?.uppercase()?.replace('-', '_') ?: return null
        return when {
            c.isEmpty() -> null
            c.contains("UNAUTH") || c.contains("INVALID_KEY") || c.contains("AUTH") -> HithinkError.UNAUTH
            c.contains("PERMISSION") || c.contains("FORBIDDEN") -> HithinkError.NO_PERMISSION
            c.contains("NOT_READY") || c.contains("PENDING") || c.contains("PREPARING") -> HithinkError.NOT_READY
            c.contains("RATE") || c.contains("LIMIT") || c.contains("TOO_MANY") -> HithinkError.RATE_LIMITED
            c.contains("NETWORK") || c.contains("TIMEOUT") || c.contains("UNREACHABLE") -> HithinkError.NETWORK
            else -> null
        }
    }
}


object HithinkCaps {

    val IDS = listOf("snapshot", "kline", "trade_cal", "valuation")

    /** id → 人话名。改文案只改这里。 */
    val LABELS: Map<String, String> = mapOf(
        "snapshot" to "行情快照",
        "kline" to "历史K线",
        "trade_cal" to "交易日历",
        "valuation" to "估值快照",
    )

    fun labelOf(id: String): String = LABELS[id] ?: id

    fun encode(caps: List<CapRow>): String = caps.joinToString(",") { "${it.id}:${it.state.name}" }

    /** 只信 id 与 state，label/note 按当前版本重算（旧版本存的中文不许被固化）。 */
    fun decode(raw: String): List<CapRow> {
        if (raw.isBlank()) return emptyList()
        val states = raw.split(',').mapNotNull { part ->
            val i = part.indexOf(':')
            if (i <= 0) return@mapNotNull null
            val id = part.substring(0, i)
            val st = CapState.entries.firstOrNull { it.name == part.substring(i + 1) } ?: return@mapNotNull null
            id to st
        }.toMap()
        return IDS.filter { it in states }.map { id ->
            val st = states.getValue(id)
            CapRow(id, labelOf(id), st, defaultNote(st))
        }
    }

    fun defaultNote(state: CapState): String = when (state) {
        CapState.LIMITED -> "频率受限"
        CapState.DENIED -> "本 Key 无权限"
        CapState.USABLE -> ""
        CapState.UNTESTED -> "未测"
    }

    /**
     * 设置页「数据源」组那一行 `ActionRow` 的副标题。
     *
     * 三种状态严格对应真实情况：没 Key / 有 Key 但没测过 / 测过（几项可用）。
     */
    fun summaryLine(caps: List<CapRow>, hasKey: Boolean): String = when {
        !hasKey -> "未配置 · 官方 A 股行情与估值，需自取 Key"
        caps.isEmpty() -> "已配置 · 未测（点此检查 Key 与能力）"
        else -> {
            val usable = caps.count { it.state == CapState.USABLE }
            val denied = caps.count { it.state == CapState.DENIED }
            when {
                usable == 0 -> "已配置 · 0 项能力可用（点此查看原因）"
                denied > 0 -> "已配置 · ${usable}/${caps.size} 项可用（$denied 项无权限）"
                else -> "已配置 · ${usable}/${caps.size} 项可用"
            }
        }
    }
}

/**
 * 校验同花顺 Key 的宿主接口（与 [TushareHost]、`BackupHost`、`LocalDbHost` 同一套注入模式）。
 *
 * 为什么 UI 只定义接口：ui 目录不允许 `android.*`，也不该持有任何凭据网络逻辑；
 * 真机由数据层注入实现（`X-api-key` 头怎么拼、走不走代理、怎么解 `request_id` 都是它的事），
 * 预览器注入 [Demo]。
 *
 * 契约（数据层照这个形状适配）：
 * ```kotlin
 * HithinkHosts.install(object : HithinkHost {
 *     override suspend fun check(key: String) = client.checkKey(key)   // → HithinkCheck
 * })
 * ```
 */
interface HithinkHost {

    suspend fun check(key: String): HithinkCheck


    suspend fun diagnose(): String = ""
}

/**
 * 注册表。没有默认实现：数据层没接时 [current] 为 null，界面如实写「数据层未接入校验」，
 * 绝不假装校验通过。
 */
object HithinkHosts {

    private var installed: HithinkHost? = null

    /** 离屏定格用：`hithink-settings` 预览路由先 [installPreview]；也支持环境变量免改路由。 */
    private val previewStage: String? =
        System.getenv("CERES_HITHINK_PREVIEW")?.takeIf { it.isNotBlank() }

    private val demo: HithinkHost? by lazy { previewStage?.let { Demo(it) } }

    /** null = 数据层未接入（界面据此写"未接入"，而不是"Key 无效"）。 */
    val current: HithinkHost? get() = installed ?: demo

    val isPreview: Boolean get() = (installed ?: demo) is Demo

    /** 预览定格：界面初始化就先摆好状态（离屏渲染点不了按钮）。真机恒 null。 */
    val previewInitial: HithinkCheck? get() = (installed ?: demo)?.let { (it as? Demo)?.initial }

    /**
     * 预览样张里要不要摆一个假 Key。
     *
     * 只有"已填 Key"那几张需要（否则"已授权"挂在空输入框上自相矛盾）；
     * 未配置态（`nokey`）必须留空，否则样张会出现「未配置 + ****a7f3 已保存」这种自打脸。
     */
    val previewHasKey: Boolean get() = (installed ?: demo)?.let { (it as? Demo)?.hasKey } ?: false

    fun install(host: HithinkHost?) {
        installed = host
    }

    fun installPreview(stage: String) {
        installed = Demo(stage)
    }

    /**
     * 预览用宿主：只回固定结果，不发任何请求。
     *
     * stage：`ok`（四项全可用）/ `limited`（两项可用、一项限频、一项无权限）/ `err-unauth` /
     * `err-permission` / `err-ready` / `err-rate`。
     */
    private class Demo(val stage: String) : HithinkHost {

        /** 未配置的定格不留假 Key（见 [previewHasKey]）。 */
        val hasKey: Boolean = stage !in setOf("nokey", "empty")

        val initial: HithinkCheck = when (stage) {
            // 未配置态：既不是"通过"也不是"失败"，界面上画成中性（error = null）。

            "nokey", "empty" -> HithinkCheck(
                ok = false,
                // 这句只出现在预览的未配置样张里：真机没 Key 时按钮是灰的，不会走到这里
                message = "还没有填 Key：在下面输入框粘贴后点「检查 Key」，只发一次请求。",
            )
            "err-unauth", "unauth" -> HithinkCheck(
                ok = false,
                message = HithinkErrors.actionable(HithinkError.UNAUTH),
                error = HithinkError.UNAUTH,
                requestId = "req-7f3c19a2b8",
            )
            "err-permission", "permission" -> HithinkCheck(
                ok = false,
                message = HithinkErrors.actionable(HithinkError.NO_PERMISSION),
                error = HithinkError.NO_PERMISSION,
                requestId = "req-2a91de44c0",
            )
            "err-ready", "notready" -> HithinkCheck(
                ok = false,
                message = HithinkErrors.actionable(HithinkError.NOT_READY),
                error = HithinkError.NOT_READY,
                requestId = "req-55bd0c7e11",
            )
            "err-rate", "rate" -> HithinkCheck(
                ok = false,
                message = HithinkErrors.actionable(HithinkError.RATE_LIMITED),
                error = HithinkError.RATE_LIMITED,
                requestId = "req-9c4e77aa35",
            )
            "limited" -> HithinkCheck(
                ok = true,
                message = "接口通了：贵州茅台 1680.00（180ms）· 另 2 项未测",
                caps = listOf(
                    CapRow("snapshot", HithinkCaps.labelOf("snapshot"), CapState.USABLE),
                    CapRow("kline", HithinkCaps.labelOf("kline"), CapState.USABLE),
                    CapRow("trade_cal", HithinkCaps.labelOf("trade_cal"), CapState.LIMITED, "10 次/分钟"),
                    CapRow("valuation", HithinkCaps.labelOf("valuation"), CapState.DENIED, "需开通估值数据集"),
                ),
                requestId = "req-1b6d2c9f04",
            )
            else -> HithinkCheck(
                ok = true,
                message = "接口通了：贵州茅台 1680.00（120ms）· 另 3 项未测",
                caps = HithinkCaps.IDS.map { CapRow(it, HithinkCaps.labelOf(it), CapState.USABLE) },
                requestId = "req-3e8a51b7d2",
            )
        }

        override suspend fun check(key: String): HithinkCheck {
            delay(600)
            return initial
        }
    }
}

/**
 * Key 的展示规则：只露尾 4 位。
 *
 * 与 [maskToken] 分开实现是因为同花顺的 Key 短得多（十几位），
 * 用 tushare 那条"长度 ≤ 4 就 ****"的规矩会把它整条遮掉，反而看不出"粘错了没有"。
 */
fun maskApiKey(key: String): String = when {
    key.isEmpty() -> ""
    key.length <= 6 -> "****"
    else -> "****" + key.takeLast(4)
}
