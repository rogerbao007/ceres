package com.ceres.ui.data


data class KeyedField(
    /** 落盘用的键名（`apiKey` / `secretKey` …），数据层按它存。 */
    val key: String,
    /** 输入框标签：「API Key」「Secret Key」… */
    val label: String,
    /** 占位提示：从哪复制、什么形状。 */
    val hint: String = "",
    /** true = 遮罩输入、只显尾 4 位。绝大多数是 true。 */
    val secret: Boolean = true,
)


data class KeyedSourceSpec(
    /** 稳定 id：`finnhub` / `ftshare` / `tushare` / `hithink` … */
    val id: String,
    /** 展示名：「Finnhub」/「FTShare」… */
    val name: String,
    /** 免费额度一句话：「免费额度：60 次/分，无需信用卡」。 */
    val freeTierNote: String,
    /** 申请页地址。申请页基本都是 SPA，所以内嵌页必须 `readingMode = false`。 */
    val signupUrl: String,
    /** 测试端点（给人看）。空串表示数据层没写，界面就不显示这一行。 */
    val testEndpoint: String = "",
    /** 这个 Key 能换到什么数据（静态描述，不做真假断言）。 */
    val capabilities: List<String> = emptyList(),
    /** 限速说明：「48 次/分」「1 次/秒」… */
    val rateLimitNote: String = "",
    /** 要填几个字段。绝大多数只有一个 apiKey。 */
    val fields: List<KeyedField> = listOf(KeyedField("apiKey", "API Key", "从申请页复制，粘贴到这里")),
    /** 成功回执里的样例标的（「接口通了：AAPL 214.30（180ms）」）。null 就用源名。 */
    val sample: String? = null,
)

/** 运行期状态：配没配、尾 4 位是什么。由数据层答（只有它知道字段存在哪）。 */
data class KeyedSourceState(
    val configured: Boolean,
    /** 已配置时的遮罩串，例：`****a7f3`。未配置为 null。 */
    val masked: String? = null,
)

/** 一次「检查连接」的结果。 */
data class KeyedCheckResult(
    val ok: Boolean,
    /** 给人看的一句话。成功时形如「接口通了：AAPL 214.30（180ms）」，失败时是可操作中文。 */
    val message: String,
    val ms: Long = 0,
    /** 服务端回执号（有的源有），界面附在末尾小字里。 */
    val requestId: String? = null,
)


data class KeyedLastCheck(val atMs: Long, val ok: Boolean)

/**
 * `keyedCheckLog` 的编解码：`id=毫秒:1;id=毫秒:0;`。
 *
 * 格式刻意做得很笨（不用 JSON）：它只是"谁什么时候查过"，写坏了最多丢一行，
 * 不需要为了它引入一个会抛异常的解析器。
 */
object KeyedCheckLog {

    fun parse(raw: String): Map<String, KeyedLastCheck> {
        if (raw.isBlank()) return emptyMap()
        return raw.split(';').mapNotNull { entry ->
            val eq = entry.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val id = entry.substring(0, eq).trim()
            val rest = entry.substring(eq + 1)
            val colon = rest.indexOf(':')
            val at = (if (colon < 0) rest else rest.substring(0, colon)).trim().toLongOrNull()
            if (id.isEmpty() || at == null) return@mapNotNull null
            val ok = colon >= 0 && rest.substring(colon + 1).trim() == "1"
            id to KeyedLastCheck(at, ok)
        }.toMap()
    }

    /** 写一条（同 id 覆盖旧记录，其余保留），返回新的原始串。 */
    fun record(raw: String, id: String, atMs: Long, ok: Boolean): String {
        val kept = parse(raw).filterKeys { it != id }
        val merged = kept + (id to KeyedLastCheck(atMs, ok))
        return merged.entries.joinToString(";") { "${it.key}=${it.value.atMs}:${if (it.value.ok) 1 else 0}" } + ";"
    }
}

/**
 * 数据层实现这五个方法，UI 一行不改。
 *
 * `save` / `clear` 由数据层决定写哪（SharedPreferences 的哪个键），UI 不碰落盘细节 ——
 * 这样"凭据不进备份"这条规矩只有一处需要保证（数据层的 `PrefSpecs` / `excludedKeys`）。
 */
interface KeyedSourceHost {

    /** 静态表：数据层唯一一份。顺序就是设置页里的展示顺序。 */
    fun specs(): List<KeyedSourceSpec>

    /** 这个源配好了吗、尾 4 位是多少。 */
    fun state(id: String): KeyedSourceState


    fun save(id: String, values: Map<String, String>)

    /** 清空这个源的凭据。 */
    fun clear(id: String)

    /** 只打 [KeyedSourceSpec.testEndpoint] 那条最便宜的请求。不自动调用。 */
    suspend fun check(id: String, values: Map<String, String>): KeyedCheckResult

    /** 上次查过的时间与成败；从未查过返回 null（页面据此写「已保存 · 未检查」）。 */
    fun lastCheck(id: String): KeyedLastCheck? = null

    /** 记一条"什么时候查过、成没成"。**不记"当前是否连得上"**（那是会过期的判断）。 */
    fun recordCheck(id: String, atMs: Long, ok: Boolean) = Unit
}

/**
 * 宿主注册表。数据层没接（[current] == null）时页面仍然可填可存进内存，
 * 但「检查连接」会明说"数据层未接入校验"，**不假装成功**。
 */
/**
 * 真机适配器：把数据层的 `com.ceres.data.keys.KeyedSources` 表 + `KeyStore`/`KeyedCheck`
 * 套成本文件声明的 [KeyedSourceHost]。
 *
 * 为什么适配器在 ui 侧而不是 data 侧：`arch-check.sh` 明令 data 不许 import ui，
 * 所以"数据层定义事实、ui 侧做形状翻译"是唯一不违规的分工（与 tushare/同花顺两页一致）。
 * 这里**不复制任何业务判定**：能不能用问 `KeyStore.has()`，遮罩问 `KeyStore.masked()`，
 * 检查直接调 `KeyedCheck.check()`（它只打 `testEndpoint` 一次，回执文案也是它拼好的）。
 */
object DataKeyedSourceHost : KeyedSourceHost {

    override fun specs(): List<KeyedSourceSpec> =
        runCatching { com.ceres.data.keys.KeyedSources.ALL.map(::toUi) }.getOrDefault(emptyList())

    override fun state(id: String): KeyedSourceState = KeyedSourceState(
        configured = runCatching { com.ceres.data.keys.KeyStore.has(id) }.getOrDefault(false),
        masked = runCatching { com.ceres.data.keys.KeyStore.masked(id) }.getOrNull(),
    )

    override fun save(id: String, values: Map<String, String>) {
        runCatching { com.ceres.data.keys.KeyStore.save(id, values) }
        persistKeyedValues(id)
    }

    override fun clear(id: String) {
        runCatching { com.ceres.data.keys.KeyStore.clear(id) }
        persistKeyedValues(id)
    }


    private fun persistKeyedValues(id: String) {
        val prefs = com.ceres.ui.theme.DisplayPrefs
        prefs.save()
        val spec = runCatching { com.ceres.data.keys.KeyedSources.of(id) }.getOrNull() ?: return
        for (f in spec.fields) {
            val slot = com.ceres.data.keys.KeyedSources.prefKeyOf(id, f.key)
            val want = prefs.keyedValues[slot].orEmpty()
            if (want.isEmpty()) continue
            val got = com.ceres.data.keys.KeyStore.get(id, f.key).orEmpty()
            if (got != want) {
                com.ceres.data.diag.RuntimeLog.warn(
                    "key",
                    "$id 的 Key 写入后读回不一致（槽位 $slot，期望 ${want.length} 字符、读到 ${got.length} 字符）",
                )
            }
        }
    }

    /**
     * 检查连接：`KeyedCheck.check()` 是阻塞的（`HttpURLConnection` + 12s 超时），
     * 挪到 `Dispatchers.IO` 免得把首帧卡住；它不抛异常，一律回 `Result`。
     */
    override suspend fun check(id: String, values: Map<String, String>): KeyedCheckResult =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            when (val res = com.ceres.data.keys.KeyedCheck.check(id, values)) {
                is com.ceres.data.Result.Ok -> KeyedCheckResult(ok = true, message = res.value)
                is com.ceres.data.Result.Err -> KeyedCheckResult(ok = false, message = res.message)
            }
        }

    override fun lastCheck(id: String): KeyedLastCheck? =
        runCatching { KeyedCheckLog.parse(com.ceres.ui.theme.DisplayPrefs.keyedCheckLog)[id] }.getOrNull()

    override fun recordCheck(id: String, atMs: Long, ok: Boolean) {
        val prefs = com.ceres.ui.theme.DisplayPrefs
        prefs.keyedCheckLog = KeyedCheckLog.record(prefs.keyedCheckLog, id, atMs, ok)
        prefs.save()
    }

    private fun toUi(spec: com.ceres.data.keys.KeyedSourceSpec): KeyedSourceSpec = KeyedSourceSpec(
        id = spec.id,
        name = spec.name,
        freeTierNote = spec.freeTierNote,
        signupUrl = spec.signupUrl,
        testEndpoint = spec.testEndpoint,
        capabilities = spec.capabilities,
        rateLimitNote = spec.rateLimitNote.ifBlank { spec.maxQps.toString() + " QPS" },
        fields = spec.fields.map { KeyedField(it.key, it.label, it.hint, it.secret) },
        sample = spec.sample,
    )
}

object KeyedSourceHosts {

    @Volatile
    private var installed: KeyedSourceHost? = null

    /** 预览用：`empty` = 未配置态，`filled` = 已配置态（已填的那个由 [previewFilledId] 决定）。 */
    @Volatile
    private var demo: Demo? = null

    val current: KeyedSourceHost? get() = installed ?: demo

    /** 当前是不是离屏样张（页面末尾要标「⚠ 预览构造」，别让人当真数据）。 */
    val isPreview: Boolean get() = installed == null && demo != null

    fun install(host: KeyedSourceHost?) {
        installed = host
    }

    /**
     * 装一份预览用宿主。
     *
     * [stage]：`empty`（全部未配置）/ `filled`（[filledId] 那个源已配置）/ `err`（检查失败的回执）。
     */
    fun installPreview(stage: String, filledId: String = "ftshare") {
        installed = null
        demo = Demo(stage = stage, filledId = filledId)
    }

    fun clearPreview() {
        demo = null
    }

    /**
     * 预览用的两张 spec。
     *
     * **这些数字只出现在离屏样张里**，页面末尾会标「⚠ 预览构造」；真机上一律用数据层给的表。
     * 之所以仍然写全（额度/限速/端点），是因为样张要看的是"信息密度够不够"，字段缺一半就看不出问题。
     */
    private class Demo(val stage: String, val filledId: String) : KeyedSourceHost {

        // 顺序与 `KeyedSources.ALL` 一致（hithink / ftshare / finnhub / tiingo / twelvedata）：
        // 数量不一致时「已配置 Key（2/5）」这类样张会骗人（lead 2026-11-24 要求补齐）。
        private val specs = listOf(
            KeyedSourceSpec(
                id = "hithink",
                name = "同花顺 fuyao",
                freeTierNote = "配额未公开（官方只说 4001 退避 ≤3 次）；我方按 200 次/分自压（实测 300 次/分内未触发 4001）",
                signupUrl = "https://fuyao.aicubes.cn/admin/",
                testEndpoint = "/prices/snapshot?code=600519",
                capabilities = listOf("A 股行情快照", "日/分钟 K 线", "估值与财务", "资讯与快讯"),
                rateLimitNote = "200 次/分",
                fields = listOf(KeyedField("apiKey", "X-api-key", "在 fuyao 控制台生成，形如 32 位十六进制")),
                sample = "贵州茅台",
            ),
            KeyedSourceSpec(
                id = "ftshare",
                name = "FTShare",
                freeTierNote = "免费额度：每日 1000 次，注册即用",
                signupUrl = "https://ftshare.example.com/register",
                testEndpoint = "/v1/quote?symbol=600519",
                capabilities = listOf("A 股逐笔成交", "港股延迟行情", "指数成分与权重"),
                rateLimitNote = "10 次/秒",
                fields = listOf(
                    KeyedField("apiKey", "API Key", "控制台 → 密钥管理 → 复制"),
                    KeyedField("secretKey", "Secret Key", "创建时只显示一次，务必一起复制"),
                ),
                sample = "600519",
            ),
            KeyedSourceSpec(
                id = "finnhub",
                name = "Finnhub",
                freeTierNote = "免费额度：60 次/分，无需信用卡",
                signupUrl = "https://finnhub.io/register",
                testEndpoint = "/quote?symbol=AAPL",
                capabilities = listOf("美股实时报价（含盘前盘后）", "公司基本资料与财报日历", "新闻情绪分"),
                rateLimitNote = "60 次/分",
                fields = listOf(KeyedField("apiKey", "API Key", "在 Dashboard 首页直接可见，复制粘贴")),
                sample = "AAPL",
            ),
            KeyedSourceSpec(
                id = "tiingo",
                name = "Tiingo",
                freeTierNote = "免费档：日线有限标的 + 每小时 500 次请求；分钟线与基本面付费",
                signupUrl = "https://www.tiingo.com/account/api/token",
                testEndpoint = "/tiingo/daily/aapl/prices?token={key}",
                capabilities = listOf("美股日线（复权）", "公司元数据", "新闻（付费）"),
                rateLimitNote = "50 次/小时·每标的",
                fields = listOf(KeyedField("apiKey", "API Token", "账号页 → API Tokens → 复制")),
                sample = "AAPL",
            ),
            KeyedSourceSpec(
                id = "twelvedata",
                name = "Twelve Data",
                freeTierNote = "免费 8 次/分、800 次/天（按端点计费不同）",
                signupUrl = "https://twelvedata.com/account/api-keys",
                testEndpoint = "/quote?symbol=AAPL&apikey={key}",
                capabilities = listOf("美股/港股实时与延迟报价", "时间序列 K 线", "技术指标端点"),
                rateLimitNote = "8 次/分",
                fields = listOf(KeyedField("apiKey", "API Key", "Dashboard → API Keys")),
                sample = "AAPL",
            ),
        )

        private val saved = linkedMapOf<String, MutableMap<String, String>>()

        init {
            if (stage != "empty") {
                saved[filledId] = linkedMapOf("apiKey" to "demo-preview-key-0000000000a7f3")
            }
        }

        override fun specs(): List<KeyedSourceSpec> = specs

        private val lastChecks = linkedMapOf<String, KeyedLastCheck>()

        init {
            if (stage != "empty") {
                // 样张要演示"已保存 · 上次检查成功（2 小时前）"这一态，而不是"已连接"
                lastChecks[filledId] = KeyedLastCheck(System.currentTimeMillis() - 2 * 60 * 60 * 1000L, true)
            }
        }

        override fun lastCheck(id: String): KeyedLastCheck? = lastChecks[id]

        override fun recordCheck(id: String, atMs: Long, ok: Boolean) {
            lastChecks[id] = KeyedLastCheck(atMs, ok)
        }

        override fun state(id: String): KeyedSourceState {
            val v = saved[id]?.get("apiKey").orEmpty()
            return if (v.isEmpty()) KeyedSourceState(false, null) else KeyedSourceState(true, maskApiKey(v))
        }

        override fun save(id: String, values: Map<String, String>) {
            saved[id] = values.toMutableMap()
        }

        override fun clear(id: String) {
            saved.remove(id)
        }

        override suspend fun check(id: String, values: Map<String, String>): KeyedCheckResult {
            val spec = specs.firstOrNull { it.id == id }
            val sample = spec?.sample ?: spec?.name ?: id
            // 与数据层 `KeyedCheck.check()` 同一口径：没拿到主字段就**不发请求**，回一句提示。

            val primary = spec?.fields?.firstOrNull()?.key ?: "apiKey"
            val filled = values[primary]?.isNotBlank() == true ||
                saved[id]?.get(primary)?.isNotBlank() == true
            if (!filled) {
                return KeyedCheckResult(
                    ok = false,
                    message = "还没填 ${spec?.fields?.firstOrNull()?.label ?: "API Key"}",
                )
            }
            return when (stage) {
                "err" -> KeyedCheckResult(
                    ok = false,
                    message = "Key 无效：去申请页重新复制一次（区分大小写、别带空格），贴进来再点「检查连接」。",
                )
                else -> KeyedCheckResult(
                    ok = true,
                    message = "接口通了：$sample 214.30（180ms）",
                    ms = 180,
                )
            }
        }
    }
}
